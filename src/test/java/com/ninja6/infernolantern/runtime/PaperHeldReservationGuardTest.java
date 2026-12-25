package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryException;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.structure.PaperFluidGuard;
import com.ninja6.infernolantern.structure.PaperPistonGuard;

import org.bukkit.ExplosionResult;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Levelled;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.FluidLevelChangeEvent;
import org.bukkit.event.block.SpongeAbsorbEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class PaperHeldReservationGuardTest {
    private final UUID world = new UUID(0, 42);
    private final Cell reserved = new Cell(world, 4, 70, 4);
    private final Cell neighbor = new Cell(world, 5, 70, 4);
    private final Player player = proxy(Player.class, name -> { throw new AssertionError(name); });

    @Test void passiveCaptureKeepsStockBlastOrderingAndNeverEditsExplosion() throws Exception {
        var permit = new CommitPermit();
        var witness = new PaperHeldReservationGuard(permit::revoke);
        var explosion = new AtomicReference<RegisteredListener>();
        var plugin = proxy(Plugin.class, name -> {
            if (name.equals("isEnabled")) return true;
            throw new AssertionError(name);
        });
        var manager = (PluginManager) Proxy.newProxyInstance(PluginManager.class.getClassLoader(),
                new Class<?>[]{PluginManager.class}, (ignored, method, args) -> {
                    assertEquals("registerEvent", method.getName());
                    assertEquals(EventPriority.MONITOR, args[2]);
                    if (args[0] == BlockExplodeEvent.class) {
                        explosion.set(new RegisteredListener((Listener) args[1], (EventExecutor) args[3],
                                (EventPriority) args[2], (Plugin) args[4], (boolean) args[5]));
                    }
                    return null;
                });
        try {
            PaperRepairAnchorCapture.registerMutationObservers(manager, plugin, witness,
                    new PaperFluidGuard(witness::protects), new PaperPistonGuard(witness::protects));
            var monitor = explosion.get();
            assertNotNull(monitor);

            var stock = new Listener() {};
            var other = new Listener() {};
            EventExecutor noEffect = (ignored, event) -> {};
            var initial = new RegisteredListener(stock, noEffect, EventPriority.LOWEST, plugin, false);
            var finalMutation = new RegisteredListener(stock, noEffect, EventPriority.HIGHEST, plugin, false);
            var laterVeto = new RegisteredListener(other, noEffect, EventPriority.HIGHEST, plugin, false);

            assertTrue(PaperStockBlast.hasFinalBlockEvidence(
                    new RegisteredListener[]{initial, finalMutation, monitor}, stock));
            assertFalse(PaperStockBlast.hasFinalBlockEvidence(
                    new RegisteredListener[]{initial, finalMutation, laterVeto, monitor}, stock));

            witness.publish(Set.of(reserved));
            var unrelated = List.of(block(neighbor));
            var ordinary = new BlockExplodeEvent(block(neighbor), state(neighbor), unrelated, 1, ExplosionResult.DESTROY);
            monitor.callEvent(ordinary);
            permit.requireValid();
            var affected = List.of(block(reserved));
            var intersects = new BlockExplodeEvent(block(neighbor), state(neighbor), affected, 1, ExplosionResult.DESTROY);
            monitor.callEvent(intersects);
            assertThrows(RepositoryException.CommitRevoked.class, permit::requireValid);
            assertFalse(intersects.isCancelled());
            assertSame(affected, intersects.blockList());
        } finally {
            witness.close();
        }
    }

    @Test void coverageStartsOnlyOnPublicationAndUsesWorldIdentity() {
        var guard = new PaperHeldReservationGuard();
        try {
            var before = new BlockBreakEvent(block(reserved), player);
            guard.breakBlock(before);
            assertFalse(before.isCancelled());

            assertTrue(guard.publish(Set.of(reserved)));
            var protectedBlock = new BlockBreakEvent(block(reserved), player);
            guard.breakBlock(protectedBlock);
            assertTrue(protectedBlock.isCancelled());
            for (Cell other : List.of(neighbor, new Cell(new UUID(0, 43), 4, 70, 4))) {
                var allowed = new BlockBreakEvent(block(other), player);
                guard.breakBlock(allowed);
                assertFalse(allowed.isCancelled());
            }
        } finally {
            guard.close();
        }
        assertFalse(guard.publish(Set.of(reserved)));
        var after = new BlockBreakEvent(block(reserved), player);
        guard.breakBlock(after);
        assertFalse(after.isCancelled());
    }

    @Test void placementChecksEveryChangedCoordinate() {
        var guard = new PaperHeldReservationGuard();
        try {
            guard.publish(Set.of(reserved));
            var single = new BlockPlaceEvent(block(reserved), state(reserved), block(neighbor),
                    null, player, true, EquipmentSlot.HAND);
            guard.place(single);
            assertTrue(single.isCancelled());
            var multiple = new BlockMultiPlaceEvent(List.of(state(neighbor), state(reserved)),
                    block(neighbor), null, player, true, EquipmentSlot.HAND);
            guard.place(multiple);
            assertTrue(multiple.isCancelled());
            var unrelated = new BlockMultiPlaceEvent(List.of(state(neighbor)), block(neighbor), null, player,
                    true, EquipmentSlot.HAND);
            guard.place(unrelated);
            assertFalse(unrelated.isCancelled());
        } finally {
            guard.close();
        }
    }

    @Test void bucketChecksActualTargetInsteadOfClickedBlock() {
        var guard = new PaperHeldReservationGuard();
        var fluids = new PaperFluidGuard(guard::reserved);
        try {
            guard.publish(Set.of(reserved));
            var empty = new PlayerBucketEmptyEvent(player, block(reserved), block(neighbor),
                    BlockFace.WEST, Material.WATER_BUCKET, null, EquipmentSlot.HAND);
            fluids.empty(empty);
            assertTrue(empty.isCancelled());
            var fill = new PlayerBucketFillEvent(player, block(reserved), block(neighbor),
                    BlockFace.WEST, Material.BUCKET, null, EquipmentSlot.HAND);
            fluids.fill(fill);
            assertTrue(fill.isCancelled());

            var other = new PlayerBucketEmptyEvent(player, block(neighbor), block(reserved),
                    BlockFace.EAST, Material.WATER_BUCKET, null, EquipmentSlot.HAND);
            fluids.empty(other);
            assertFalse(other.isCancelled());
        } finally {
            guard.close();
        }
    }

    @Test void fluidEventsUseTheCurrentProjectionAndAllowReleasedClearance() {
        var guard = new PaperHeldReservationGuard();
        var fluids = new PaperFluidGuard(guard::reserved);
        try {
            var otherWorld = new Cell(new UUID(0, 43), reserved.x(), reserved.y(), reserved.z());
            guard.publish(Set.of(reserved));
            assertFluidEvents(fluids, reserved, true);
            assertFluidEvents(fluids, neighbor, false);
            assertFluidEvents(fluids, otherWorld, false);

            guard.publish(Set.of(neighbor));
            assertFluidEvents(fluids, reserved, false);
            assertFluidEvents(fluids, neighbor, true);
            var released = new PlayerBucketEmptyEvent(player, block(reserved), block(neighbor),
                    BlockFace.WEST, Material.WATER_BUCKET, null, EquipmentSlot.OFF_HAND);
            fluids.empty(released);
            assertFalse(released.isCancelled());
        } finally {
            guard.close();
        }
        assertFluidEvents(fluids, neighbor, false);
    }

    @Test void naturalFluidChangesRespectCurrentClearanceAndKeepUnrelatedMovesOut() {
        var held = Set.of(reserved, neighbor);
        var clearance = new HashSet<>(Set.of(reserved));
        var guard = new PaperFluidGuard(held::contains, clearance::contains, cell -> false);
        var outside = new Cell(world, 6, 70, 4);

        var water = fluidBlock(outside, Material.WATER);
        var lava = fluidBlock(outside, Material.LAVA);
        for (var source : List.of(water, lava)) {
            var flow = new BlockFromToEvent(source, fluidBlock(reserved, Material.AIR));
            guard.flow(flow);
            assertFalse(flow.isCancelled());

            var heldFlow = new BlockFromToEvent(source, block(neighbor));
            guard.flow(heldFlow);
            assertTrue(heldFlow.isCancelled());
        }

        var dragonEgg = new BlockFromToEvent(fluidBlock(outside, Material.DRAGON_EGG),
                fluidBlock(reserved, Material.AIR));
        guard.flow(dragonEgg);
        assertTrue(dragonEgg.isCancelled());

        var conflict = new BlockFromToEvent(water, fluidBlock(reserved, Material.STONE));
        guard.flow(conflict);
        assertTrue(conflict.isCancelled());

        var crossover = new BlockFromToEvent(lava, fluidBlock(reserved, Material.WATER));
        guard.flow(crossover);
        assertTrue(crossover.isCancelled());

        var drained = new FluidLevelChangeEvent(fluidBlock(reserved, Material.WATER), data(Material.AIR));
        guard.level(drained);
        assertFalse(drained.isCancelled());
        var replacement = new FluidLevelChangeEvent(fluidBlock(reserved, Material.WATER), data(Material.LAVA));
        guard.level(replacement);
        assertTrue(replacement.isCancelled());
        var solid = new FluidLevelChangeEvent(fluidBlock(reserved, Material.WATER), data(Material.OBSIDIAN));
        guard.level(solid);
        assertTrue(solid.isCancelled());
        var formed = new BlockFormEvent(fluidBlock(reserved, Material.WATER), state(reserved));
        guard.form(formed);
        assertTrue(formed.isCancelled());

        clearance.clear();
        var pending = new BlockFromToEvent(water, block(reserved));
        guard.flow(pending);
        assertTrue(pending.isCancelled());
    }

    @Test void exactTransientFluidVetoRetriesOnceAfterRelease() {
        var owner = new HashSet<>(Set.of(reserved));
        var temporary = new HashSet<>(Set.of(reserved));
        var clearance = new HashSet<Cell>();
        var loaded = new AtomicBoolean(true);
        var liveTerrain = new AtomicReference<>(data(Material.WATER));
        var ticks = new AtomicInteger();
        var reads = new AtomicInteger();
        var block = new AtomicReference<Block>();
        var currentWorld = proxy(World.class, method -> switch (method) {
            case "getUID" -> world;
            case "isChunkLoaded" -> loaded.get();
            case "getBlockAt" -> { reads.incrementAndGet(); yield block.get(); }
            default -> throw new AssertionError(method);
        });
        block.set(proxy(Block.class, method -> switch (method) {
            case "getBlockData" -> liveTerrain.get();
            case "getWorld" -> currentWorld;
            case "fluidTick" -> { ticks.incrementAndGet(); yield null; }
            default -> coordinates(reserved, method);
        }));
        var guard = new PaperFluidGuard(owner::contains, clearance::contains, temporary::contains);
        for (int i = 0; i < 2; i++) {
            var drain = new FluidLevelChangeEvent(block.get(), data(Material.AIR));
            guard.level(drain);
            assertTrue(drain.isCancelled());
        }
        guard.retryReleased(id -> currentWorld);
        assertEquals(0, reads.get());

        temporary.clear();
        clearance.add(reserved);
        guard.retryReleased(id -> currentWorld);
        guard.retryReleased(id -> currentWorld);
        assertEquals(1, ticks.get());
        assertEquals(1, reads.get());

        // A now-owned cell, a changed fluid, an unloaded chunk and an unavailable world
        // must not tick. Each discarded observation must stay discarded on later release.
        for (int caseIndex = 0; caseIndex < 4; caseIndex++) {
            temporary.add(reserved);
            clearance.clear();
            liveTerrain.set(data(Material.WATER));
            var drain = new FluidLevelChangeEvent(block.get(), data(Material.AIR));
            guard.level(drain);
            assertTrue(drain.isCancelled());
            temporary.clear();
            if (caseIndex != 0) clearance.add(reserved);
            if (caseIndex == 1) liveTerrain.set(data(Material.LAVA));
            if (caseIndex == 2) loaded.set(false);
            if (caseIndex == 3) guard.retryReleased(id -> null);
            else guard.retryReleased(id -> currentWorld);
            loaded.set(true);
            clearance.add(reserved);
            liveTerrain.set(data(Material.WATER));
            guard.retryReleased(id -> currentWorld);
            assertEquals(1, ticks.get());
        }
        assertEquals(2, reads.get());

        temporary.add(reserved);
        clearance.clear();
        var vetoed = new FluidLevelChangeEvent(block.get(), data(Material.AIR));
        vetoed.setCancelled(true);
        guard.level(vetoed);
        temporary.clear();
        clearance.add(reserved);
        guard.retryReleased(id -> currentWorld);
        assertEquals(1, ticks.get());
        assertEquals(2, reads.get());
    }

    private static Block fluidBlock(Cell cell, Material material) {
        return proxy(Block.class, name -> name.equals("getBlockData") ? data(material) : coordinates(cell, name));
    }

    private static BlockData data(Material material) {
        var type = material == Material.WATER || material == Material.LAVA ? Levelled.class : BlockData.class;
        return proxy(type, method -> {
            if (method.equals("getMaterial")) return material;
            if (method.equals("getAsString")) return material.getKey().toString();
            throw new AssertionError(method);
        });
    }

    @Test void dispenserBucketsCheckTheFacingCellWhileOrdinaryItemsAreUnaffected() {
        var guard = new PaperHeldReservationGuard();
        var fluids = new PaperFluidGuard(guard::reserved);
        var dispenser = proxy(Block.class, name -> switch (name) {
            case "getType" -> Material.DISPENSER;
            case "getBlockData" -> proxy(Directional.class, method -> {
                if (method.equals("getFacing")) return BlockFace.WEST;
                throw new AssertionError(method);
            });
            default -> coordinates(neighbor, name);
        });
        try {
            guard.publish(Set.of(reserved));
            for (Material type : List.of(Material.BUCKET, Material.WATER_BUCKET, Material.COD_BUCKET)) {
                var event = new BlockDispenseEvent(dispenser, new DispensedStack(type), new Vector());
                fluids.dispense(event);
                assertTrue(event.isCancelled());
            }
            var ordinary = new BlockDispenseEvent(dispenser, new DispensedStack(Material.PAPER), new Vector());
            fluids.dispense(ordinary);
            assertFalse(ordinary.isCancelled());
            guard.publish(Set.of(neighbor));
            var released = new BlockDispenseEvent(dispenser, new DispensedStack(Material.WATER_BUCKET), new Vector());
            fluids.dispense(released);
            assertFalse(released.isCancelled());
        } finally {
            guard.close();
        }
    }

    private static final class DispensedStack extends ItemStack {
        private final Material type;

        DispensedStack(Material type) { this.type = type; }
        @Override public Material getType() { return type; }
        @Override public ItemStack clone() { return new DispensedStack(type); }
    }

    private void assertFluidEvents(PaperFluidGuard fluids, Cell target, boolean cancelled) {
        var exterior = new Cell(world, 6, 70, 4);
        var flow = new BlockFromToEvent(block(exterior), block(target));
        fluids.flow(flow);
        assertEquals(cancelled, flow.isCancelled());
        var level = new FluidLevelChangeEvent(block(target), null);
        fluids.level(level);
        assertEquals(cancelled, level.isCancelled());
        var form = new BlockFormEvent(block(target), state(target));
        fluids.form(form);
        assertEquals(cancelled, form.isCancelled());
        var absorb = new SpongeAbsorbEvent(block(exterior), List.of(state(exterior), state(target)));
        fluids.absorb(absorb);
        assertEquals(cancelled, absorb.isCancelled());
    }

    private static Block block(Cell cell) {
        return proxy(Block.class, name -> coordinates(cell, name));
    }

    private static BlockState state(Cell cell) {
        return proxy(BlockState.class, name -> name.equals("getBlock") ? block(cell) : coordinates(cell, name));
    }

    private static Object coordinates(Cell cell, String name) {
        return switch (name) {
            case "getWorld" -> proxy(World.class, method -> {
                if (method.equals("getUID")) return cell.world();
                throw new AssertionError(method);
            });
            case "getX" -> cell.x();
            case "getY" -> cell.y();
            case "getZ" -> cell.z();
            default -> throw new AssertionError(name);
        };
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> method) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (object, call, args) -> method.apply(call.getName())));
    }
}
