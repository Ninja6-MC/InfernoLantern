package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

import java.util.Collection;
import java.util.Set;

/** Protects held coordinates until the Paper owner installs the gameplay projection. */
public final class PaperHeldReservationGuard implements Listener, AutoCloseable {
    private final Runnable onInterference;
    private Set<Cell> cells = Set.of();
    private boolean closed;

    public PaperHeldReservationGuard() { this(null); }

    PaperHeldReservationGuard(Runnable onInterference) { this.onInterference = onInterference; }

    public boolean publish(Set<Cell> verified) {
        if (closed) return false;
        cells = Set.copyOf(verified);
        return true;
    }

    public boolean reserved(Cell cell) { return cells.contains(cell); }

    boolean protects(Cell cell) {
        if (!reserved(cell)) return false;
        if (onInterference == null) return true;
        onInterference.run();
        return false;
    }

    private boolean reserved(Block block) {
        return !cells.isEmpty() && reserved(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    private boolean reserved(BlockState replaced) {
        return reserved(replaced.getWorld(), replaced.getX(), replaced.getY(), replaced.getZ());
    }

    private boolean reserved(World world, int x, int y, int z) {
        return protects(new Cell(world.getUID(), x, y, z));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (!cells.isEmpty() && (reserved(event.getBlockPlaced())
                || event instanceof BlockMultiPlaceEvent multiple
                    && multiple.getReplacedBlockStates().stream().anyMatch(this::reserved))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityChange(EntityChangeBlockEvent event) {
        if (reserved(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(BlockExplodeEvent event) {
        if (!cells.isEmpty()) event.blockList().removeIf(this::reserved);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(EntityExplodeEvent event) {
        if (!cells.isEmpty()) event.blockList().removeIf(this::reserved);
    }

    void observe(Collection<Block> affected) {
        for (var block : affected) reserved(block);
    }

    @Override public void close() {
        closed = true;
        cells = Set.of();
        HandlerList.unregisterAll(this);
    }
}
