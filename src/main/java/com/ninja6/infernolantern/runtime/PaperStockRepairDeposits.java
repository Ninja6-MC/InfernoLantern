package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Operation;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.repository.StockRepairDeposit;
import com.ninja6.infernolantern.repository.StockRepairDeposit.Phase;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Moves resources between a Paper player save and a durable, single-stack repair escrow. */
final class PaperStockRepairDeposits {
    private static final NamespacedKey RECEIPT = new NamespacedKey("infernolantern", "repair_deposit_transfer");
    private final JavaPlugin plugin;
    private final SqliteRepository repository;
    private final OverrideSessions sessions;
    private final Executor io;
    private final Executor owner;
    private final HashSet<UUID> busy = new HashSet<>();

    record Permission(CommitPermit permit, RepairService.Access access) {}

    private record Actor(Player player, OverrideSessions.Session session, Path file) {}

    PaperStockRepairDeposits(JavaPlugin plugin, SqliteRepository repository, OverrideSessions sessions, Executor io) {
        this.plugin = plugin;
        this.repository = repository;
        this.sessions = sessions;
        this.io = io;
        owner = task -> plugin.getServer().getScheduler().runTask(plugin, task);
    }

    CompletableFuture<Operation> repair(Player player, int slot, ResourceBytes source, String resource,
            int count, TowerSnapshot target, long catalog, Supplier<Permission> permission) {
        Actor actor = acquire(player);
        if (actor == null) return done(null);
        return release(actor, () -> repository.stockRepairDeposit(actor.session().actor()).thenComposeAsync(found -> {
            if (!current(actor)) return done(null);
            if (found.isPresent()) {
                return resolve(actor, found.get()).thenComposeAsync(deposit ->
                        spend(actor, deposit, resource, count, target, catalog, permission), owner);
            }
            var original = player.getInventory().getItem(slot);
            if (original == null || !source.equals(bytes(original)) || original.getAmount() < count)
                return done(null);
            var owned = original.clone();
            owned.setAmount(count);
            ItemStack remainder = original.getAmount() == count ? null : original.clone();
            if (remainder != null) remainder.setAmount(original.getAmount() - count);
            return clearCompleted(actor).thenComposeAsync(clear -> {
                var permit = clear && current(actor) ? permission.get() : null;
                if (permit == null || !source.equals(bytes(player.getInventory().getItem(slot)))) return done(null);
                return repository.beginStockRepairDeposit(UUID.randomUUID(), actor.session().actor(), resource, count,
                        bytes(owned), permit.permit()).thenComposeAsync(pending -> {
                    var fresh = current(actor) ? permission.get() : null;
                    if (fresh != null && source.equals(bytes(player.getInventory().getItem(slot)))) {
                        fresh.permit().requireValid();
                        apply(actor, pending, slot, remainder);
                    }
                    return resolve(actor, pending).thenComposeAsync(deposit ->
                            spend(actor, deposit, resource, count, target, catalog, permission), owner);
                }, owner);
            }, owner);
        }, owner));
    }

    /** Return the exact held stack; an offline contributor or a full inventory leaves custody durable. */
    CompletableFuture<Boolean> refund(Player player) {
        Actor actor = acquire(player);
        if (actor == null) return done(false);
        return release(actor, () -> repository.stockRepairDeposit(actor.session().actor()).thenComposeAsync(found -> {
            if (!current(actor)) return done(false);
            if (found.isEmpty()) return marker(player) == null ? done(false)
                    : clearCompleted(actor).thenApply(ignored -> false);
            return resolve(actor, found.get()).thenComposeAsync(deposit -> {
                if (deposit == null || !current(actor)) return done(false);
                if (deposit.phase() == Phase.REFUNDED) return clearCompleted(actor).thenApply(ignored -> true);
                if (deposit.phase() != Phase.FUNDED) return done(false);
                return clearCompleted(actor).thenComposeAsync(clear -> {
                    int slot = player.getInventory().firstEmpty();
                    if (!clear || !current(actor) || slot < 0 || slot >= 36) return done(false);
                    ItemStack stack = ItemStack.deserializeBytes(deposit.stack().copy());
                    if (stack.getAmount() != deposit.quantity()
                            || !stack.getType().getKey().toString().equals(deposit.resource())) return done(false);
                    return repository.beginStockRepairRefund(deposit, UUID.randomUUID(),
                            actor.session().connectionPermit()).thenComposeAsync(pending -> {
                        if (!current(actor) || marker(player) != null
                                || bytes(player.getInventory().getItem(slot)).size() != 0)
                            return resolve(actor, pending).thenApply(ignored -> false);
                        return repository.armStockRepairRefund(pending, actor.session().connectionPermit())
                                .thenComposeAsync(armed -> {
                                    if (current(actor) && marker(player) == null
                                            && bytes(player.getInventory().getItem(slot)).size() == 0)
                                        apply(actor, armed, slot, stack);
                                    return resolve(actor, armed).thenComposeAsync(settled -> settled != null
                                            && settled.phase() == Phase.REFUNDED
                                            ? clearCompleted(actor).thenApply(ignored -> true) : done(false), owner);
                                }, owner);
                    }, owner);
                }, owner);
            }, owner);
        }, owner));
    }

    private CompletableFuture<Operation> spend(Actor actor, StockRepairDeposit deposit, String resource, int count,
            TowerSnapshot target, long catalog, Supplier<Permission> permission) {
        var permit = current(actor) ? permission.get() : null;
        if (permit == null || deposit == null || deposit.phase() != Phase.FUNDED
                || !deposit.resource().equals(resource) || deposit.quantity() != count) return done(null);
        return repository.spendStockRepairDeposit(deposit, target, catalog, System.currentTimeMillis(), permit.permit())
                .thenComposeAsync(saved -> {
                    try {
                        permit.access().committed(saved);
                    } catch (RuntimeException unavailable) {
                        // The committed repair is independent of the audit callback.
                    }
                    return clearCompleted(actor).handle((ignored, failure) -> saved);
                }, owner);
    }

    private void apply(Actor actor, StockRepairDeposit pending, int slot, ItemStack item) {
        if (!current(actor) || marker(actor.player()) != null) return;
        var player = actor.player();
        var data = player.getPersistentDataContainer();
        // Stock Paper serializes all these changes on the owner before writing one player artifact.
        data.set(RECEIPT, PersistentDataType.STRING, "uncertain:" + pending.marker());
        player.getInventory().setItem(slot, item);
        if (bytes(item).equals(bytes(player.getInventory().getItem(slot))))
            data.set(RECEIPT, PersistentDataType.STRING, pending.marker());
    }

    private CompletableFuture<StockRepairDeposit> resolve(Actor actor, StockRepairDeposit pending) {
        if (!pending.awaitingSave()) return done(pending);
        return save(actor).thenComposeAsync(proof -> {
            if (proof == null || proof.marker() != null && !pending.marker().equals(proof.marker())) return done(null);
            // A refund could leave the inventory for separately saved world state. An absent receipt
            // on reconnect cannot prove that no refund was ever exposed. Never retry that refund.
            if (proof.marker() == null && pending.phase() == Phase.REFUND_ARMED)
                return done(null);
            return repository.settleStockRepairTransfer(pending, proof, actor.session().connectionPermit());
        }, owner);
    }

    private CompletableFuture<Boolean> clearCompleted(Actor actor) {
        if (!current(actor)) return done(false);
        String marker = marker(actor.player());
        if (marker == null) return save(actor).thenApply(saved -> saved != null && saved.marker() == null);
        return repository.completedStockRepairMarker(actor.session().actor(), marker).thenComposeAsync(completed -> {
            if (!completed || !current(actor) || !marker.equals(marker(actor.player()))) return done(false);
            actor.player().getPersistentDataContainer().remove(RECEIPT);
            return save(actor).thenApply(saved -> saved != null && saved.marker() == null);
        }, owner);
    }

    private CompletableFuture<StockRepairDeposit.TransferEvidence> save(Actor actor) {
        if (!current(actor)) return done(null);
        String expected = marker(actor.player());
        actor.player().saveData();
        return CompletableFuture.supplyAsync(() ->
                PaperAwardSaveWitness.syncRepairTransfer(actor.file(), actor.session().actor()).orElse(null), io)
                .thenApplyAsync(proof -> proof != null && current(actor)
                        && Objects.equals(expected, marker(actor.player())) && Objects.equals(expected, proof.marker())
                        ? proof : null, owner);
    }

    private Actor acquire(Player player) {
        var session = sessions.capture(player);
        var file = PaperAwardSaveWitness.playerDataFile(plugin.getServer(), player.getUniqueId()).orElse(null);
        return session == null || file == null || !busy.add(session.actor()) ? null : new Actor(player, session, file);
    }

    private <T> CompletableFuture<T> release(Actor actor, Supplier<CompletableFuture<T>> work) {
        return done(actor).thenCompose(ignored -> work.get()).whenCompleteAsync((value, failure) ->
                busy.remove(actor.session().actor()), owner);
    }

    private boolean current(Actor actor) {
        return actor.player().isConnected() && actor.session().id().equals(sessions.currentSession(actor.player()));
    }

    private static String marker(Player player) {
        var data = player.getPersistentDataContainer();
        if (!data.has(RECEIPT)) return null;
        return data.has(RECEIPT, PersistentDataType.STRING) ? data.get(RECEIPT, PersistentDataType.STRING) : "invalid";
    }

    private static ResourceBytes bytes(ItemStack stack) {
        return new ResourceBytes(stack == null || stack.isEmpty() ? new byte[0] : stack.serializeAsBytes());
    }

    private static <T> CompletableFuture<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }
}
