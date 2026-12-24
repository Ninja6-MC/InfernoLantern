package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.recovery.SavedRepairWorld;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody.Checkpoint;
import com.ninja6.infernolantern.repository.RepositoryRecords.Operation;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.structure.PaperFluidGuard;
import com.ninja6.infernolantern.structure.PaperPistonGuard;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Passive saved-world capture for the stationary native repair path. */
final class PaperRepairAnchorCapture implements RepairService.AnchorCapture, AutoCloseable {
    private final JavaPlugin plugin;
    private final SqliteRepository repository;
    private final GroundPolicy policy;
    private final Executor io;
    private final Set<Lease> active = new HashSet<>();
    private boolean closed;

    PaperRepairAnchorCapture(JavaPlugin plugin, SqliteRepository repository, GroundPolicy policy, Executor io) {
        this.plugin = plugin;
        this.repository = repository;
        this.policy = policy;
        this.io = io;
    }

    @Override
    public CompletableFuture<RepairService.AnchorLease> retain(Operation unarmed) {
        return repository.inspectNativeRepair(unarmed).thenCompose(checkpoint -> checkpoint.isEmpty()
                ? CompletableFuture.completedFuture(null) : owner(() -> begin(checkpoint.get())).thenCompose(result -> result));
    }

    private CompletableFuture<RepairService.AnchorLease> begin(Checkpoint checkpoint) {
        if (closed) return CompletableFuture.completedFuture(null);
        var lease = new Lease(checkpoint);
        active.add(lease);
        try {
            var manager = plugin.getServer().getPluginManager();
            manager.registerEvents(lease.guard, plugin);
            manager.registerEvents(lease.fluids, plugin);
            manager.registerEvents(lease.pistons, plugin);
            manager.registerEvents(lease.custody, plugin);
            return lease.custody.retainLiveRepair(checkpoint).thenCompose(targets -> {
                lease.targets = targets;
                return lease.read().thenCompose(hash -> owner(() -> {
                    if (hash == null || !lease.current()) return null;
                    lease.before = hash;
                    return (RepairService.AnchorLease) lease;
                }));
            }).whenComplete((result, failure) -> {
                if (failure != null || result == null) lease.close();
            });
        } catch (RuntimeException unavailable) {
            lease.close();
            return CompletableFuture.completedFuture(null);
        }
    }

    private <T> CompletableFuture<T> owner(Supplier<T> action) {
        var result = new CompletableFuture<T>();
        Runnable run = () -> {
            try { result.complete(action.get()); }
            catch (RuntimeException unavailable) { result.completeExceptionally(unavailable); }
        };
        if (plugin.getServer().isPrimaryThread()) run.run();
        else {
            try { plugin.getServer().getScheduler().runTask(plugin, run); }
            catch (RuntimeException unavailable) { result.completeExceptionally(unavailable); }
        }
        return result;
    }

    @Override public void close() {
        closed = true;
        for (var lease : Set.copyOf(active)) lease.close();
    }

    private final class Lease implements RepairService.AnchorLease {
        private final Checkpoint checkpoint;
        private final CommitPermit permit = new CommitPermit();
        private final PaperHeldReservationGuard guard = new PaperHeldReservationGuard(permit::revoke);
        private final PaperFluidGuard fluids = new PaperFluidGuard(guard::protects);
        private final PaperPistonGuard pistons = new PaperPistonGuard(guard::protects);
        private final PaperPortableStartup custody = new PaperPortableStartup(plugin, guard, policy);
        private List<SavedRepairWorld.Target> targets = List.of();
        private String before;

        private Lease(Checkpoint checkpoint) { this.checkpoint = checkpoint; }

        private boolean current() {
            try { permit.requireValid(); }
            catch (com.ninja6.infernolantern.repository.RepositoryException.CommitRevoked revoked) { return false; }
            return active.contains(this) && custody.recheckLiveRepair(targets, checkpoint.tower().state().tower().id());
        }

        private CompletableFuture<String> read() {
            return CompletableFuture.supplyAsync(() -> SavedRepairWorld.capture(targets, true).orElse(null), io);
        }

        @Override public CompletableFuture<RepairService.AnchorEvidence> recheck() {
            return owner(this::current).thenCompose(valid -> valid ? read() : CompletableFuture.completedFuture(null))
                    .thenCompose(hash -> owner(() -> hash != null && hash.equals(before) && current()
                            ? new RepairService.AnchorEvidence(hash, permit) : null));
        }

        @Override public void close() {
            permit.revoke();
            owner(() -> {
                if (active.remove(this)) {
                    custody.close();
                    guard.close();
                    HandlerList.unregisterAll(fluids);
                    HandlerList.unregisterAll(pistons);
                }
                return null;
            });
        }
    }
}
