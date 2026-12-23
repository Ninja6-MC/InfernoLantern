package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import org.bukkit.Chunk;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.IntFunction;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperPortableStartupTest {
    @Test
    void restoredFootprintRequiresOriginalTerrainAndAbsentStagedVisual() {
        UUID world = UUID.randomUUID();
        UUID visual = UUID.randomUUID();
        var footprints = List.of(new PaperPortableStartup.Footprint(2,
                placed(world, UUID.randomUUID(), visual, "minecraft:air"), null));
        assertTrue(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:air")));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:iron_block")));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:air", entity(visual))));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(UUID.randomUUID(), "minecraft:air")));
    }

    @Test
    void unarmedPlacementRequiresOriginalTerrainAndNoStagedOrTaggedVisual() {
        UUID world = UUID.randomUUID();
        UUID tower = UUID.randomUUID();
        UUID visual = UUID.randomUUID();
        var footprint = new PaperPortableStartup.Footprint(2, placed(world, tower, visual, "minecraft:air"), null);
        assertTrue(PaperPortableStartup.matchesUnarmedPlacement(footprint, chunk(world, "minecraft:air")));
        assertFalse(PaperPortableStartup.matchesUnarmedPlacement(footprint, chunk(world, "minecraft:iron_block")));
        assertFalse(PaperPortableStartup.matchesUnarmedPlacement(footprint, chunk(world, "minecraft:air", entity(visual))));
        assertFalse(PaperPortableStartup.matchesUnarmedPlacement(footprint,
                chunk(world, "minecraft:air", entity(UUID.randomUUID(), tower))));
    }

    @Test
    void reusedCellUsesLatestTerrainAndChecksEntitiesFromBothCycles() {
        UUID world = UUID.randomUUID();
        UUID tower = UUID.randomUUID();
        UUID firstVisual = UUID.randomUUID();
        UUID secondVisual = UUID.randomUUID();
        UUID firstDrop = UUID.randomUUID();
        UUID secondDrop = UUID.randomUUID();
        var footprints = List.of(
                new PaperPortableStartup.Footprint(2, placed(world, tower, firstVisual, "minecraft:air"),
                        new Ground(firstDrop, world, 0, 0, UUID.randomUUID(), "active")),
                new PaperPortableStartup.Footprint(8, placed(world, tower, secondVisual, "minecraft:cave_air"),
                        new Ground(secondDrop, world, 0, 0, UUID.randomUUID(), "active")));
        assertTrue(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:cave_air")));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:air")));
        for (var leftover : List.of(firstVisual, secondVisual, firstDrop, secondDrop)) {
            assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:cave_air", entity(leftover))));
        }
    }

    @Test
    void orderedSharedRestorationReplacesOldBaselineButStillRejectsStaleEntities() {
        UUID world = UUID.randomUUID();
        UUID visual = UUID.randomUUID();
        var historical = placed(world, UUID.randomUUID(), visual, "minecraft:air");
        var base = historical.tower().position();
        var cell = new Cell(world, base.x(), base.y(), base.z());
        var footprints = List.of(new PaperPortableStartup.Footprint(2, historical, null));
        var ordered = Map.of(cell, "minecraft:cave_air");
        assertTrue(PaperPortableStartup.matchesFootprints(footprints, null, null, null, null,
                chunk(world, "minecraft:cave_air"), GroundPolicy.DEFAULT, Set.of(), ordered));
        assertFalse(PaperPortableStartup.matchesFootprints(footprints, null, null, null, null,
                chunk(world, "minecraft:air"), GroundPolicy.DEFAULT, Set.of(), ordered));
        assertFalse(PaperPortableStartup.matchesFootprints(footprints, null, null, null, null,
                chunk(world, "minecraft:cave_air", entity(visual)), GroundPolicy.DEFAULT, Set.of(), ordered));
    }

    @Test
    void releasedUnchangedClearanceCanBeEditedWhileRestoredBlocksAndVisualsRemainChecked() {
        UUID world = UUID.randomUUID();
        UUID tower = UUID.randomUUID();
        UUID visual = UUID.randomUUID();
        var compact = placed(world, tower, visual, "minecraft:air");
        var before = compact.tower();
        var expanded = new Tower(tower, "test", 50, 100, Form.EXPANDED, before.generation(), 2, UUID.randomUUID(),
                before.position(), false, false, 0, 0);
        var unchanged = new Component("clearance", ComponentKind.BLOCK, world, 4, 71, 5,
                "minecraft:air", "minecraft:air", null, null);
        var footprint = new State(expanded, null, List.of(compact.components().getFirst(), unchanged,
                compact.components().getLast()));
        var footprints = List.of(new PaperPortableStartup.Footprint(4, footprint, null));

        assertTrue(PaperPortableStartup.restored(footprints,
                chunk(world, y -> y == 70 ? "minecraft:air" : "minecraft:stone")));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:stone")));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:air", entity(visual))));
        assertFalse(PaperPortableStartup.restored(footprints, chunk(world, "minecraft:air", entity(UUID.randomUUID(), tower))));
    }

    @Test
    void earlierChunkStaysLoadedUntilValidationAndOnlyTransferredTicketSurvives() {
        var inspection = new PaperPortableStartup.ChunkInspection(plugin());
        UUID world = UUID.randomUUID();
        var earlier = new LoadedChunk(world, 0);
        var later = new LoadedChunk(world, 1);
        var first = inspection.load(earlier.world, earlier.anchor);
        var second = inspection.load(later.world, later.anchor);
        var verification = inspection.verify(List.of(first, second), () -> {
            assertTrue(first.join().isLoaded());
            assertTrue(second.join().isLoaded());
            inspection.transfer(Set.of(later.anchor));
            return true;
        }, inspection::close);

        earlier.loading.complete(earlier.chunk);
        earlier.tryUnload();
        assertFalse(verification.isDone());
        assertTrue(earlier.ticket);
        later.loading.complete(later.chunk);

        assertTrue(verification.join());
        assertFalse(earlier.ticket);
        assertEquals(1, earlier.removals);
        assertTrue(later.ticket);
        assertEquals(0, later.removals);
    }

    @Test
    void secondCustodyCheckReusesRetainedTicketForSharedChunk() {
        var shared = new HashMap<Anchor, Chunk>();
        var plugin = plugin();
        var chunk = new LoadedChunk(UUID.randomUUID(), 0);
        try (var first = new PaperPortableStartup.ChunkInspection(plugin, shared)) {
            var loaded = first.load(chunk.world, chunk.anchor);
            chunk.loading.complete(chunk.chunk);
            assertSame(chunk.chunk, loaded.join());
            first.transfer(Set.of(chunk.anchor));
        }
        try (var second = new PaperPortableStartup.ChunkInspection(plugin, shared)) {
            assertSame(chunk.chunk, second.load(chunk.world, chunk.anchor).join());
            second.transfer(Set.of(chunk.anchor));
        }
        assertTrue(chunk.ticket);
        assertEquals(1, chunk.additions);
        assertEquals(0, chunk.removals);
        assertSame(chunk.chunk, shared.remove(chunk.anchor));
        chunk.chunk.removePluginChunkTicket(plugin);
        assertEquals(1, chunk.removals);
    }

    @Test
    void unavailableAndExceptionalLoadsReleaseTheEarlierTicket() {
        for (boolean exceptional : List.of(false, true)) {
            var inspection = new PaperPortableStartup.ChunkInspection(plugin());
            UUID world = UUID.randomUUID();
            var earlier = new LoadedChunk(world, 0);
            var later = new LoadedChunk(world, 1);
            var first = inspection.load(earlier.world, earlier.anchor);
            var second = inspection.load(later.world, later.anchor);
            var verification = inspection.verify(List.of(first, second), second::join, inspection::close);
            earlier.loading.complete(earlier.chunk);
            assertTrue(earlier.ticket);

            if (exceptional) {
                later.loading.completeExceptionally(new IllegalStateException("Chunk load failed"));
                assertThrows(CompletionException.class, verification::join);
            } else {
                later.loading.complete(null);
                assertNull(verification.join());
            }
            assertFalse(earlier.ticket);
            assertEquals(1, earlier.removals);
        }
    }

    @Test
    void closeReleasesOwnedTicketAndPreventsLateAcquisition() {
        var inspection = new PaperPortableStartup.ChunkInspection(plugin());
        UUID world = UUID.randomUUID();
        var earlier = new LoadedChunk(world, 0);
        var later = new LoadedChunk(world, 1);
        var first = inspection.load(earlier.world, earlier.anchor);
        var second = inspection.load(later.world, later.anchor);
        var verification = inspection.verify(List.of(first, second), () -> {
            throw new AssertionError("Closed inspection ran validation");
        }, inspection::close);
        earlier.loading.complete(earlier.chunk);
        inspection.close();
        later.loading.complete(later.chunk);

        assertNull(verification.join());
        assertEquals(1, earlier.removals);
        assertEquals(0, later.additions);
    }

    private static Plugin plugin() {
        var server = proxy(Server.class, method -> switch (method) {
            case "isPrimaryThread" -> true;
            default -> throw new AssertionError(method);
        });
        return proxy(Plugin.class, method -> switch (method) {
            case "getServer" -> server;
            default -> throw new AssertionError(method);
        });
    }

    private static final class LoadedChunk {
        private final Anchor anchor;
        private final CompletableFuture<Chunk> loading = new CompletableFuture<>();
        private final World world;
        private final Chunk chunk;
        private boolean loaded = true;
        private boolean ticket;
        private int additions;
        private int removals;

        LoadedChunk(UUID id, int x) {
            anchor = new Anchor(id, x, 0);
            world = World.class.cast(Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                    (instance, method, args) -> switch (method.getName()) {
                        case "getUID" -> id;
                        case "getChunkAtAsync" -> {
                            assertEquals(List.of(x, 0, false), List.of(args));
                            yield loading;
                        }
                        default -> throw new AssertionError(method.getName());
                    }));
            chunk = proxy(Chunk.class, method -> switch (method) {
                case "getX" -> x;
                case "getZ" -> 0;
                case "getWorld" -> world;
                case "isLoaded" -> loaded;
                case "addPluginChunkTicket" -> {
                    assertTrue(loaded);
                    assertFalse(ticket);
                    additions++;
                    ticket = true;
                    yield true;
                }
                case "removePluginChunkTicket" -> {
                    assertTrue(ticket);
                    removals++;
                    ticket = false;
                    yield true;
                }
                default -> throw new AssertionError(method);
            });
        }

        void tryUnload() {
            if (!ticket) loaded = false;
        }
    }

    private static State placed(UUID world, UUID tower, UUID visual, String terrain) {
        var base = new Position(world, 4, 70, 5, "north");
        return new State(new Tower(tower, "test", 0, 100, Form.COMPACT, 2, 1, null,
                base, false, false, 0, 0), null, List.of(
                new Component("base", ComponentKind.BLOCK, world, 4, 70, 5,
                        terrain, "minecraft:iron_block", null, null),
                new Component("visual", ComponentKind.ENTITY, world, 4, 70, 5,
                        null, null, visual, "minecraft:armor_stand")));
    }

    private static Chunk chunk(UUID world, String state, Entity... entities) {
        return chunk(world, y -> state, entities);
    }

    private static Chunk chunk(UUID world, IntFunction<String> state, Entity... entities) {
        var bukkitWorld = World.class.cast(Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (instance, method, args) -> switch (method.getName()) {
                    case "getUID" -> world;
                    case "getEntity" -> java.util.Arrays.stream(entities)
                            .filter(entity -> entity.getUniqueId().equals(args[0])).findFirst().orElse(null);
                    default -> throw new AssertionError(method.getName());
                }));
        return Chunk.class.cast(Proxy.newProxyInstance(Chunk.class.getClassLoader(), new Class<?>[]{Chunk.class},
                (instance, method, args) -> switch (method.getName()) {
                    case "isLoaded", "isEntitiesLoaded" -> true;
                    case "getX", "getZ" -> 0;
                    case "getBlock" -> block(state.apply((int) args[1]));
                    case "getEntities" -> entities;
                    case "getWorld" -> bukkitWorld;
                    default -> throw new AssertionError(method.getName());
                }));
    }

    private static Block block(String state) {
        var blockData = proxy(BlockData.class, method -> switch (method) {
            case "getAsString" -> state;
            default -> throw new AssertionError(method);
        });
        return proxy(Block.class, method -> switch (method) {
            case "getBlockData" -> blockData;
            default -> throw new AssertionError(method);
        });
    }

    private static Entity entity(UUID id) {
        return entity(id, null);
    }

    private static Entity entity(UUID id, UUID tower) {
        var data = proxy(PersistentDataContainer.class, method -> switch (method) {
            case "get" -> tower == null ? null : tower.toString();
            default -> throw new AssertionError(method);
        });
        return proxy(Entity.class, method -> switch (method) {
            case "getUniqueId" -> id;
            case "getPersistentDataContainer" -> data;
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> methods) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> methods.apply(method.getName())));
    }
}
