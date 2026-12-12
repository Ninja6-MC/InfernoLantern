package com.ninja6.infernolantern.repair;

import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Trusted Paper service for payment from an exact player storage slot. Register it from
 * the configured protection plugin. Vanilla and every other writer must respect the
 * lease during admission, debit, independent save verification, settlement and rollback.
 * A provider that cannot fence every writer must refuse acquisition.
 */
@FunctionalInterface
public interface PaperRepairSlotProvider {
    /**
     * Acquire on the primary thread for the exact connection and slot, or return null.
     * The permit must be revoked before writer coverage or exclusive ownership ends,
     * including on provider shutdown or service removal. The repair adapter alone may
     * write the slot while leased. Release must be safe from any thread.
     */
    PaperRepairInventory.SlotLease acquire(Player player, UUID session, int slot);
}
