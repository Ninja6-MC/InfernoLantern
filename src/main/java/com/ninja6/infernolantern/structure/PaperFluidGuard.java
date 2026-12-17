package com.ninja6.infernolantern.structure;

import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.FluidLevelChangeEvent;
import org.bukkit.event.block.SpongeAbsorbEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/** Preserves owned and pending cells while allowing natural fluid updates in stable clearance. */
public final class PaperFluidGuard implements Listener {
    private final Predicate<Cell> reserved;
    private final Predicate<Cell> fluidClearance;
    private final Predicate<Cell> temporaryHold;
    private final Map<Cell, HeldTick> heldTicks = new HashMap<>();

    private record HeldTick(World world, String blockData) {}

    public PaperFluidGuard(Predicate<Cell> reserved) {
        this(reserved, cell -> false, cell -> false);
    }

    public PaperFluidGuard(Predicate<Cell> reserved, Predicate<Cell> fluidClearance, Predicate<Cell> temporaryHold) {
        this.reserved = Objects.requireNonNull(reserved);
        this.fluidClearance = Objects.requireNonNull(fluidClearance);
        this.temporaryHold = Objects.requireNonNull(temporaryHold);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void empty(PlayerBucketEmptyEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void dispense(BlockDispenseEvent event) {
        Block source = event.getBlock();
        if (source.getType() != Material.DISPENSER || !fluidBucket(event.getItem().getType())
                || !(source.getBlockData() instanceof Directional directional)) return;
        var face = directional.getFacing();
        if (reserved.test(new Cell(source.getWorld().getUID(), source.getX() + face.getModX(),
                source.getY() + face.getModY(), source.getZ() + face.getModZ()))) {
            event.setCancelled(true);
        }
    }

    private static boolean fluidBucket(Material type) {
        return switch (type) {
            case BUCKET, WATER_BUCKET, LAVA_BUCKET, POWDER_SNOW_BUCKET, COD_BUCKET, SALMON_BUCKET,
                    TROPICAL_FISH_BUCKET, PUFFERFISH_BUCKET, AXOLOTL_BUCKET, TADPOLE_BUCKET -> true;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        Block destination = event.getToBlock();
        Cell cell = cell(destination);
        if (!reserved.test(cell)) return;
        if (!fluidClearance.test(cell)) {
            event.setCancelled(true);
            return;
        }
        var current = destination.getBlockData();
        if (!openTerrain(current)) {
            event.setCancelled(true);
            return;
        }
        // BlockFromToEvent also carries dragon egg moves.
        var source = event.getBlock().getBlockData();
        var fluid = source instanceof Waterlogged wet && wet.isWaterlogged() ? Material.WATER : fluid(source);
        var present = fluid(current);
        if (fluid == null || present != null && present != fluid) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void level(FluidLevelChangeEvent event) {
        Block block = event.getBlock();
        Cell cell = cell(block);
        if (event.isCancelled() || !reserved.test(cell)) return;
        boolean stable = fluidClearance.test(cell);
        boolean held = !stable && temporaryHold.test(cell);
        if (!stable && !held) {
            event.setCancelled(true);
            return;
        }
        var original = block.getBlockData();
        var present = fluid(original);
        var result = event.getNewData();
        var next = fluid(result);
        boolean ordinaryLevelChange = present != null && openTerrain(result) && (next == null || next == present);
        if (held && ordinaryLevelChange) {
            heldTicks.put(cell, new HeldTick(block.getWorld(), original.getAsString()));
        }
        if (held || !ordinaryLevelChange) event.setCancelled(true);
    }

    /** Retry only this guard's transient level vetoes, once per exact still-loaded fluid. */
    public void retryReleased(Function<UUID, World> worlds) {
        for (Cell cell : List.copyOf(heldTicks.keySet())) {
            if (temporaryHold.test(cell)) continue;
            var held = heldTicks.remove(cell);
            if (held == null || reserved.test(cell) && !fluidClearance.test(cell)) continue;
            var world = worlds.apply(cell.world());
            if (world != held.world() || !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) continue;
            var block = world.getBlockAt(cell.x(), cell.y(), cell.z());
            var actual = block.getBlockData();
            if (fluid(actual) != null && held.blockData().equals(actual.getAsString())) block.fluidTick();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void form(BlockFormEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void absorb(SpongeAbsorbEvent event) {
        if (event.getBlocks().stream().anyMatch(state -> reserved.test(
                new Cell(state.getWorld().getUID(), state.getX(), state.getY(), state.getZ())))) {
            event.setCancelled(true);
        }
    }

    private boolean reserved(Block block) {
        return reserved.test(cell(block));
    }

    private static Cell cell(Block block) {
        return new Cell(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    public static boolean openTerrain(BlockData data) {
        return switch (data.getMaterial()) {
            case AIR, CAVE_AIR, VOID_AIR -> true;
            case WATER, LAVA -> data instanceof Levelled;
            default -> false;
        };
    }

    private static Material fluid(BlockData data) {
        Material material = data.getMaterial();
        return data instanceof Levelled && (material == Material.WATER || material == Material.LAVA)
                ? material : null;
    }
}
