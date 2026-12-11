package com.ninja6.infernolantern.structure;

import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Directional;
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

import java.util.Objects;
import java.util.function.Predicate;

/** Preserves the block state of currently reserved cells during Paper fluid events. */
public final class PaperFluidGuard implements Listener {
    private final Predicate<Cell> reserved;

    public PaperFluidGuard(Predicate<Cell> reserved) {
        this.reserved = Objects.requireNonNull(reserved);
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
        if (reserved(event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void level(FluidLevelChangeEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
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
        return reserved.test(new Cell(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ()));
    }
}
