package com.ninja6.infernolantern.structure;

import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockCanBuildEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

/** Standard Paper vetoes for a stock-mode lantern placement. */
public final class PaperStockPlacement {
    private static final ThreadLocal<BlockPlaceEvent> ACTIVE_PROBE = new ThreadLocal<>();

    private PaperStockPlacement() {}

    public static boolean isProbe(BlockPlaceEvent event) {
        return event == ACTIVE_PROBE.get();
    }

    static boolean canBuild(Player player, Block target, BlockData proposed) {
        var event = new BlockCanBuildEvent(target, player, proposed, true, EquipmentSlot.HAND);
        player.getServer().getPluginManager().callEvent(event);
        return event.isBuildable();
    }

    static boolean permits(Player player, Block placed, BlockState before, Block against, ItemStack held) {
        var event = new BlockPlaceEvent(placed, before, against, held.clone(), player, true, EquipmentSlot.HAND);
        var previous = ACTIVE_PROBE.get();
        ACTIVE_PROBE.set(event);
        try {
            player.getServer().getPluginManager().callEvent(event);
            return !event.isCancelled() && event.canBuild();
        } finally {
            if (previous == null) ACTIVE_PROBE.remove();
            else ACTIVE_PROBE.set(previous);
        }
    }
}
