package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.catalog.CatalogConfig.Geometry;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import com.ninja6.infernolantern.structure.PaperStructureEffects.Voxel;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperCompactLanternsTest {
    @Test
    void separateBlastObservationsWaitInOrderAndExpireWhileDuplicatesStaySuppressed() {
        var queue = new NativeBlastQueue<String>();
        var denied = UUID.randomUUID();
        var allowed = UUID.randomUUID();
        var stale = UUID.randomUUID();
        long now = 42;
        assertTrue(queue.offer(denied, "denied A", now));
        assertEquals("denied A", queue.poll(now).evidence());

        // While A is awaiting its result, a separate event remains queued.
        assertTrue(queue.offer(allowed, "allowed B", now + 1));
        assertFalse(queue.offer(denied, "duplicate A", now + 2));
        assertFalse(queue.offer(allowed, "duplicate B", now + 3));
        var retained = queue.poll(now + 4);
        assertEquals("allowed B", retained.evidence());
        assertFalse(retained.fresh(now + 1 + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)));
        assertNull(queue.poll(now + 5));

        assertTrue(queue.offer(stale, "waiting old proof", now + 6));
        long expiry = now + 6 + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        assertNull(queue.poll(expiry));
        assertTrue(queue.offer(UUID.randomUUID(), "fresh proof", expiry));
        assertEquals("fresh proof", queue.poll(expiry).evidence());
    }


    private static final Geometry GEOMETRY = new Geometry("test:compact", "test:expanded", 2, 2, 3, 0, 0, 0);

    @Test void repairControlAllowsOnlyAnUncancelledPlainLeftClick() {
        for (ClickType click : ClickType.values()) {
            assertEquals(click == ClickType.LEFT, PaperCompactRepairView.controlClick(false, click), click.name());
            assertFalse(PaperCompactRepairView.controlClick(true, click), click.name());
        }
    }

    @Test void healthTargetCanIntersectUpperFootprintButDoesNotSeeThroughBlocks() {
        UUID world = UUID.randomUUID();
        var eye = new org.bukkit.util.Vector(2.5, 71.5, 4.5);
        var east = new org.bukkit.util.Vector(1, 0, 0);
        var footprint = Set.of(new Cell(world, 4, 70, 4), new Cell(world, 4, 71, 4));
        assertEquals(2.25, PaperTargetHealth.intersection(eye, east, footprint, 25));
        assertEquals(Double.POSITIVE_INFINITY, PaperTargetHealth.intersection(eye, east, footprint, 1));
        assertEquals(Double.POSITIVE_INFINITY, PaperTargetHealth.intersection(eye, east.clone().multiply(-1), footprint, 25));
    }

    @Test void healthTargetUsesTheNearHitBeforeAnUnloadedNeighbor() {
        UUID worldId = UUID.randomUUID();
        var world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (self, method, args) -> switch (method.getName()) {
                    case "isChunkLoaded" -> (int) args[0] == 0;
                    case "rayTraceBlocks" -> {
                        assertEquals(0.5, args[2]);
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
        var eye = new org.bukkit.Location(world, 14.5, 71.5, 4.5);
        var east = new org.bukkit.util.Vector(1, 0, 0);
        var footprint = Set.of(new Cell(worldId, 15, 71, 4));
        double distance = Math.sqrt(PaperTargetHealth.intersection(eye.toVector(), east, footprint, 25));
        assertTrue(PaperTargetHealth.visible(world, eye, east, distance, footprint));
    }

    @Test void healthTargetDoesNotTraceThroughUnloadedChunks() {
        var world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (self, method, args) -> {
                    if ("isChunkLoaded".equals(method.getName())) return (int) args[0] == 0;
                    throw new AssertionError(method);
                });
        var eye = new org.bukkit.util.Vector(14, 70, 4);
        assertTrue(PaperTargetHealth.loadedRay(world, eye, new org.bukkit.util.Vector(15, 71, 6)));
        assertFalse(PaperTargetHealth.loadedRay(world, eye, new org.bukkit.util.Vector(16, 71, 6)));
    }

    @Test void settledMovementReconcilesPolicyAfterReleasingItsOwnReservations() {
        var tower = UUID.randomUUID();
        var otherTower = UUID.randomUUID();
        var world = UUID.randomUUID();
        var base = new Cell(world, 0, 0, 0);
        var other = new Cell(world, 1, 0, 0);
        var changing = new HashSet<>(Set.of(base, other));
        var moving = new HashSet<>(Set.of(tower, otherTower));
        var reconciled = new ArrayList<Cell>();

        PaperCompactLanterns.finishMovement(changing, moving, Set.of(base), tower, () -> {
            assertEquals(Set.of(other), changing);
            assertEquals(Set.of(otherTower), moving);
            reconciled.add(base);
        });

        assertEquals(List.of(base), reconciled);
    }

    @Test void expandControlHonorsRotatedProtectionAndCurrentFluidPolicy(@TempDir Path temp) throws Exception {
        UUID worldId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        var border = proxy(WorldBorder.class, method -> switch (method) {
            case "isInside" -> true;
            default -> throw new AssertionError(method);
        });
        var material = new AtomicReference<>(Material.AIR);
        var clear = proxy(Block.class, method -> switch (method) {
            case "isEmpty" -> material.get() == Material.AIR;
            case "getBlockData" -> terrain(material.get());
            default -> throw new AssertionError(method);
        });
        var world = proxy(World.class, method -> switch (method) {
            case "getUID" -> worldId;
            case "getName" -> "fixture";
            case "getEnvironment" -> World.Environment.NORMAL;
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "isChunkLoaded" -> true;
            case "getWorldBorder" -> border;
            case "getBlockAt" -> clear;
            default -> throw new AssertionError(method);
        });
        var player = proxy(Player.class, method -> switch (method) {
            case "getUniqueId" -> playerId;
            case "getWorld" -> world;
            case "isOnline", "hasPermission" -> true;
            default -> throw new AssertionError(method);
        });
        var base = new Position(worldId, 4, 70, 4, "east");
        var tower = new Tower(UUID.randomUUID(), "generic", 100, 100, Form.COMPACT, 2, 1,
                null, base, false, false, 0, 0);
        var block = new Component("base", ComponentKind.BLOCK, worldId, 4, 70, 4, "minecraft:air",
                "minecraft:iron_block", null, null);
        var state = new State(tower, null, List.of(block));
        var row = new TowerSnapshot(state, 0, null);
        var baseCell = new Cell(worldId, 4, 70, 4);
        var claimed = new Position(worldId, 3, 71, 4, "east");
        var denied = new HashSet<>(Set.of(claimed));
        var checked = new HashSet<Position>();
        PaperNativeAccess.PhysicalAccess protection = (actor, operation, before, target, restoring) -> {
            assertSame(player, actor);
            assertEquals(PaperNativeAccess.Action.EXPAND, operation);
            assertEquals(state, before);
            assertFalse(restoring);
            checked.add(target);
            return !denied.contains(target);
        };
        var bukkit = Bukkit.class.getDeclaredField("server");
        bukkit.setAccessible(true);
        Object previousServer = bukkit.get(null);
        bukkit.set(null, proxy(Server.class, method -> switch (method) {
            case "isPrimaryThread" -> true;
            default -> throw new AssertionError(method);
        }));
        var scheduler = new WorldScheduler() {
            @Override public <T> CompletableFuture<T> supply(Anchor anchor, Supplier<T> action) {
                throw new AssertionError("Menu eligibility must run on its existing owner thread");
            }
        };
        try (var sessions = new OverrideSessions()) {
            var repository = SqliteRepository.open(temp.resolve("native-controls.db"), 64).get(10, TimeUnit.SECONDS);
            try (var catalog = new CatalogService(repository, scheduler, definition -> {},
                    snapshot -> CompletableFuture.completedFuture(null))) {
                String yaml = """
                        schema: 1
                        variants:
                          generic:
                            player-switches: {light: false, defence: false}
                            light-level: 15
                            maximum-hp: 100
                            expansion-cooldown-ms: 0
                            geometry:
                              compact-model: test:compact
                              expanded-model: test:expanded
                              width: 1
                              height: 2
                              depth: 2
                              light-x: 0
                              light-y: 1
                              light-z: 0
                        """;
                var settings = catalog.reloadYaml(yaml).get(10, TimeUnit.SECONDS).snapshot();
                sessions.start(List.of(player));
                var actor = sessions.capture(player);
                var access = new PaperNativeAccess(sessions, catalog, Logger.getAnonymousLogger());

                assertFalse(PaperCompactLanterns.allowsTransitionControl(actor, settings, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
                assertTrue(checked.contains(claimed));

                denied.clear();
                checked.clear();
                assertTrue(PaperCompactLanterns.allowsTransitionControl(actor, settings, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
                assertTrue(checked.containsAll(Set.of(base, claimed)));

                material.set(Material.WATER);
                assertTrue(PaperCompactLanterns.allowsTransitionControl(actor, settings, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
                material.set(Material.LAVA);
                assertFalse(PaperCompactLanterns.allowsTransitionControl(actor, settings, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));

                var inverted = catalog.reloadYaml(yaml.replace("    light-level: 15",
                        "    light-level: 15\n    fluids: {water: {expand: false}, lava: {expand: true}}"))
                        .get(10, TimeUnit.SECONDS).snapshot();
                assertTrue(PaperCompactLanterns.allowsTransitionControl(actor, inverted, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
                material.set(Material.WATER);
                assertFalse(PaperCompactLanterns.allowsTransitionControl(actor, inverted, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
                material.set(Material.STONE);
                assertFalse(PaperCompactLanterns.allowsTransitionControl(actor, inverted, row, baseCell,
                        Set.of(baseCell), cell -> false, viewer -> true, access, protection));
            } finally {
                repository.closeAsync().get(10, TimeUnit.SECONDS);
            }
        } finally {
            bukkit.set(null, previousServer);
        }
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> answer.apply(method.getName())));
    }

    @Test void ambientFluidCanChangeInClearanceButOwnedComponentsStillRequireExactTerrain() {
        UUID world = UUID.randomUUID();
        var head = new Component("head", ComponentKind.BLOCK, world, 4, 72, 4, "minecraft:air",
                "minecraft:air", null, null);
        var litHead = new Component("head", ComponentKind.BLOCK, world, 4, 72, 4, "minecraft:air",
                "minecraft:light[level=5,waterlogged=false]", null, null);
        assertTrue(PaperCompactLanterns.matchesTerrain(head, terrain(Material.AIR)));
        assertTrue(PaperCompactLanterns.matchesTerrain(head, terrain(Material.WATER)));
        assertTrue(PaperCompactLanterns.matchesTerrain(head, terrain(Material.LAVA)));
        assertFalse(PaperCompactLanterns.matchesTerrain(head, terrain(Material.STONE)));
        assertFalse(PaperCompactLanterns.matchesTerrain(litHead, terrain(Material.WATER)));
        var owned = proxy(BlockData.class, method -> {
            if (method.equals("getAsString")) return litHead.expectedState();
            throw new AssertionError(method);
        });
        assertTrue(PaperCompactLanterns.matchesTerrain(litHead, owned));
    }

    private static BlockData terrain(Material material) {
        var type = material == Material.WATER || material == Material.LAVA ? Levelled.class : BlockData.class;
        return proxy(type, method -> switch (method) {
            case "getMaterial" -> material;
            case "getLevel" -> 4;
            case "getAsString" -> material == Material.WATER ? "minecraft:water[level=4]"
                    : material == Material.LAVA ? "minecraft:lava[level=4]" : material.getKey().toString();
            default -> throw new AssertionError(method);
        });
    }

    @Test void nonSquareClearanceRotatesAroundTheUnchangedBase() {
        var farCorners = Map.of(
                "NORTH", new Voxel(1, 1, 2, null),
                "east", new Voxel(-2, 1, 1, null),
                "SOUTH", new Voxel(-1, 1, -2, null),
                "WEST", new Voxel(2, 1, -1, null));
        farCorners.forEach((heading, corner) -> {
            var voxels = PaperCompactLanterns.expandedVoxels(heading, GEOMETRY);
            assertEquals(new Voxel(0, 0, 0, "minecraft:iron_block"), voxels.getFirst());
            assertEquals(corner, voxels.getLast());
            assertEquals(12, voxels.stream().distinct().count());
            assertEquals(1, voxels.stream().filter(voxel -> voxel.replacement() != null).count());
        });
        assertThrows(IllegalArgumentException.class, () -> PaperCompactLanterns.expandedVoxels("UP", GEOMETRY));
    }
}
