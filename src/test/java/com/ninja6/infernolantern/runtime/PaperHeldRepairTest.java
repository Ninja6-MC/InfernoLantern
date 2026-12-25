package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.catalog.CatalogCodec;
import com.ninja6.infernolantern.catalog.CatalogConfig;
import com.ninja6.infernolantern.catalog.CatalogYaml;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody.Checkpoint;
import com.ninja6.infernolantern.repository.NativePortableCustody.InterruptedRepair;
import com.ninja6.infernolantern.repository.RepairPayment;
import com.ninja6.infernolantern.repository.RepositoryRecords.*;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class PaperHeldRepairTest {
    @Test
    void requiresExactConnectionGestureReadinessAndCurrentAuthority() throws Exception {
        var serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        var previousServer = serverField.get(null);
        var fixture = new Fixture();
        serverField.set(null, fixture.server);
        try (var sessions = new OverrideSessions(); var held = fixture.route(sessions)) {
            assertFalse(held.admitLogin(fixture.player));
            assertTrue(held.open(fixture.checkpoint, fixture.catalog, "d".repeat(64), fixture.owner, fixture.signals::add));
            var stranger = fixture.player(UUID.randomUUID());
            var staleConnection = fixture.player(fixture.actor);
            assertFalse(held.admitLogin(stranger));
            assertTrue(held.admitLogin(fixture.player));
            assertFalse(held.admitLogin(staleConnection));
            held.join(new PlayerJoinEvent(staleConnection, (Component) null));
            assertFalse(held.permitsOnline(staleConnection));
            sessions.start(List.of(fixture.player));
            held.join(new PlayerJoinEvent(fixture.player, (Component) null));
            assertTrue(held.permitsOnline(fixture.player));

            held.interact(fixture.gesture(EquipmentSlot.HAND));
            assertTrue(fixture.signals.isEmpty());
            fixture.packLoaded = true;
            held.interact(fixture.gesture(EquipmentSlot.OFF_HAND));
            var vetoed = fixture.gesture(EquipmentSlot.HAND);
            vetoed.setUseInteractedBlock(Event.Result.DENY);
            held.interact(vetoed);
            fixture.useAllowed = false;
            held.interact(fixture.gesture(EquipmentSlot.HAND));
            fixture.useAllowed = true;
            fixture.reachable = false;
            held.interact(fixture.gesture(EquipmentSlot.HAND));
            assertTrue(fixture.signals.isEmpty());

            fixture.reachable = true;
            var gesture = fixture.gesture(EquipmentSlot.HAND);
            held.interact(gesture);
            assertTrue(gesture.isCancelled());
            assertEquals(List.of(true), fixture.signals);
            var proof = held.authorized(fixture.checkpoint);
            assertNotNull(proof);
            assertEquals(fixture.checkpoint.interruptedRepair().capturedDebit(), proof.debit().sha256());
            assertSame(proof, held.authorized(fixture.checkpoint));
            held.interact(fixture.gesture(EquipmentSlot.HAND));
            assertEquals(List.of(true), fixture.signals);

            fixture.worldCurrent = false;
            assertNull(held.authorized(fixture.checkpoint));
            fixture.worldCurrent = true;
            fixture.useAllowed = false;
            assertNull(held.authorized(fixture.checkpoint));
            fixture.useAllowed = true;
            fixture.pack.revoke();
            assertNull(held.authorized(fixture.checkpoint));
            held.quit(new PlayerQuitEvent(fixture.player, (Component) null));
            assertThrows(com.ninja6.infernolantern.repository.RepositoryException.CommitRevoked.class,
                    proof.permit()::requireValid);
            assertFalse(held.admitLogin(staleConnection));
        } finally {
            serverField.set(null, previousServer);
        }
    }

    @Test
    void unavailablePackOrDifferentOriginalContributorKeepsLoginClosed() {
        var fixture = new Fixture();
        try (var held = fixture.route(new OverrideSessions())) {
            fixture.packAvailable = false;
            assertFalse(held.open(fixture.checkpoint, fixture.catalog, "d".repeat(64), fixture.owner, fixture.signals::add));
            assertFalse(held.admitLogin(fixture.player));
            fixture.packAvailable = true;
            try (var separate = new PaperHeldRepair(fixture.server, listener -> fail("Unexpected listener"),
                    new OverrideSessions(), saved -> true, id -> fail("Unexpected pack delivery"),
                    (player, models) -> fixture.pack, () -> true, (player, target) -> true)) {
                var differentPayer = fixture.checkpoint(fixture.actor, UUID.randomUUID());
                assertFalse(separate.open(differentPayer, fixture.catalog, "d".repeat(64), fixture.owner, fixture.signals::add));
                assertFalse(separate.admitLogin(fixture.player));
            }
        }
    }

    private static final class Fixture {
        final UUID actor = UUID.randomUUID();
        final UUID worldId = UUID.randomUUID();
        final CommitPermit owner = new CommitPermit();
        final CommitPermit pack = new CommitPermit();
        final List<Boolean> signals = new ArrayList<>();
        boolean useAllowed = true;
        boolean packLoaded;
        boolean packAvailable = true;
        boolean worldCurrent = true;
        boolean reachable = true;
        final WorldBorder border = stub(WorldBorder.class, method -> switch (method) {
            case "isInside" -> true;
            default -> throw new AssertionError(method);
        });
        final World world = stub(World.class, method -> switch (method) {
            case "getUID" -> worldId;
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "isChunkLoaded" -> true;
            case "getWorldBorder" -> border;
            default -> throw new AssertionError(method);
        });
        final ServicesManager services = stub(ServicesManager.class, method -> { throw new AssertionError(method); });
        final Server server = stub(Server.class, method -> switch (method) {
            case "isPrimaryThread" -> true;
            case "getServicesManager" -> services;
            case "getSpawnRadius" -> 0;
            default -> throw new AssertionError(method);
        });
        final Block block = stub(Block.class, method -> switch (method) {
            case "getWorld" -> world;
            case "getX", "getZ" -> 4;
            case "getY" -> 70;
            default -> throw new AssertionError(method);
        });
        final Player player = player(actor);
        final CatalogSnapshot catalog = catalog();
        final Checkpoint checkpoint = checkpoint(actor, actor);

        PaperHeldRepair route(OverrideSessions sessions) {
            var plugin = stub(Plugin.class, method -> switch (method) {
                case "isEnabled" -> true;
                default -> throw new AssertionError(method);
            });
            return new PaperHeldRepair(server, listener -> PlayerInteractEvent.getHandlerList().register(
                    new RegisteredListener(listener, (target, event) -> {}, EventPriority.HIGHEST, plugin, false)),
                    sessions, saved -> true, id -> packAvailable, (player, models) -> packLoaded ? pack : null,
                    () -> worldCurrent, (player, target) -> reachable);
        }

        Player player(UUID id) {
            var inventory = stub(PlayerInventory.class, method -> switch (method) {
                case "getItem" -> null;
                default -> throw new AssertionError(method);
            });
            return stub(Player.class, method -> switch (method) {
                case "getUniqueId" -> id;
                case "getWorld" -> world;
                case "getGameMode" -> GameMode.SURVIVAL;
                case "getInventory" -> inventory;
                case "isConnected", "isOnline" -> true;
                case "hasPermission" -> useAllowed;
                case "sendMessage" -> null;
                default -> throw new AssertionError(method);
            });
        }

        PlayerInteractEvent gesture(EquipmentSlot hand) {
            return new PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, null, block, BlockFace.UP, hand);
        }

        Checkpoint checkpoint(UUID holder, UUID payer) {
            var position = new Position(worldId, 4, 70, 4, "EAST");
            var towerId = UUID.randomUUID();
            var operationId = UUID.randomUUID();
            var damage = new Tower(towerId, "example", 70, 100, Form.EXPANDED, 2, 4, holder, position,
                    false, false, 0, 0);
            var block = new com.ninja6.infernolantern.repository.RepositoryRecords.Component("base", ComponentKind.BLOCK, worldId, 4, 70, 4, "minecraft:air",
                    "minecraft:iron_block", null, null);
            var before = new State(damage, null, List.of(block));
            var healed = new Tower(towerId, "example", 80, 100, Form.EXPANDED, 2, 4, holder, position,
                    false, false, 0, 0);
            var intent = new Intent(operationId, towerId, 4, 2, 4, "repair-payment",
                    new State(healed, null, List.of(block)), new Document(4, "fixture"));
            var operation = new Operation(intent, before, Phase.EFFECTS_APPLIED, 3, "fixture");
            var row = new TowerSnapshot(before, 5, operationId);
            var item = new ResourceBytes(new byte[]{1});
            var empty = new ResourceBytes(new byte[0]);
            var payment = new RepairPayment(payer, UUID.randomUUID(), 0, "minecraft:iron_ingot", 1, item, empty, item);
            var repair = new InterruptedRepair(operation, payment, "a".repeat(64), "b".repeat(64), "c".repeat(64));
            return new Checkpoint(holder, 0, item, row, List.of(), List.of(), List.of(),
                    null, null, null, List.of(), repair, List.of(), null, List.of());
        }

        private static CatalogSnapshot catalog() {
            var candidate = CatalogConfig.parse(CatalogYaml.read("""
                    schema: 1
                    variants:
                      example:
                        player-switches: {light: true, defence: false}
                        light-level: 12
                        maximum-hp: 100
                        expansion-cooldown-ms: 0
                        geometry:
                          compact-model: infernolantern:generic_ember_compact
                          expanded-model: infernolantern:generic_ember_expanded
                          width: 1
                          height: 3
                          depth: 1
                          light-x: 0
                          light-y: 2
                          light-z: 0
                    """));
            var definition = candidate.variants().get("example");
            var variant = new Variant("example", 1, VariantStatus.ACTIVE, CatalogCodec.definition(definition), 0);
            return new CatalogSnapshot(1, CatalogCodec.candidate(candidate), List.of(variant));
        }
    }

    private static <T> T stub(Class<T> type, Function<String, Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> answer.apply(method.getName())));
    }
}
