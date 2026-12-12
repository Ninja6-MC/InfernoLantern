package com.ninja6.infernolantern.recovery;

import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Operation;
import com.ninja6.infernolantern.repository.RepositoryRecords.Phase;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

import static com.ninja6.infernolantern.repository.RepositoryRecords.STRUCTURE_EXIT_RECOVER;

/** Explicit recovery of one verified staged expanded administrator exit while gameplay is held. */
public final class PaperStructureRecoveryCoordinator implements AutoCloseable {
    public enum Outcome { PUBLISHED, HELD, TERMINAL }

    /**
     * Current catalog and ground policy under a revocable lease. The integration must keep
     * gameplay and competing custody writers held throughout recovery. Revoke before any
     * change to scope, authorization, policy or exclusive recovery ownership.
     */
    public record Authorization(long catalogRevision, GroundPolicy groundPolicy, CommitPermit permit) {
        public Authorization {
            if (catalogRevision < 0) throw new IllegalArgumentException("Catalog revision");
            Objects.requireNonNull(groundPolicy);
            Objects.requireNonNull(permit);
        }
    }

    private record Attempt(PaperStructureRecoveryVerifier verifier, PaperStructureRecoveryVerifier.Observation proof,
                           Authorization authorization, CommitPermit permit) {}

    private final SqliteRepository repository;
    private final WorldScheduler scheduler;
    private final PaperStructureRecoveryVerifier.Witness witness;
    private final BiFunction<Operation, TowerSnapshot, Authorization> authorization;
    private final LongSupplier exitClock;
    private final CommitPermit lifetime = new CommitPermit();

    /**
     * Callbacks run on the Paper owner thread without blocking I/O. Authorization supplies
     * the same lease across rechecks for the exact frozen operation, including after commit.
     * The clock runs on the repository worker.
     */
    public PaperStructureRecoveryCoordinator(SqliteRepository repository, WorldScheduler scheduler,
            PaperStructureRecoveryVerifier.Witness witness, BiFunction<Operation, TowerSnapshot, Authorization> authorization,
            LongSupplier exitClock) {
        this.repository = Objects.requireNonNull(repository);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.witness = Objects.requireNonNull(witness);
        this.authorization = Objects.requireNonNull(authorization);
        this.exitClock = Objects.requireNonNull(exitClock);
    }

    /** Only the caller that receives the fresh commit can publish an item. */
    public CompletableFuture<Outcome> recover(UUID operationId) {
        Objects.requireNonNull(operationId);
        return repository.operation(operationId).thenCompose(found -> {
            var operation = found.orElse(null);
            if (operation == null) return done(Outcome.HELD);
            if (!operation.pending()) return done(Outcome.TERMINAL);
            if (operation.phase() != Phase.EFFECTS_APPLIED || !STRUCTURE_EXIT_RECOVER.equals(operation.intent().kind())) {
                return done(Outcome.HELD);
            }
            var context = RecoveryEnvelope.decode(operation.intent().effects()).orElse(null);
            if (context == null) return done(Outcome.HELD);
            return repository.tower(operation.intent().towerId()).thenCompose(frozen -> frozen.isEmpty()
                    ? done(Outcome.HELD) : recover(operation, frozen.get(), context.anchor()));
        }).exceptionally(failure -> Outcome.HELD);
    }

    private CompletableFuture<Outcome> recover(Operation operation, TowerSnapshot frozen, WorldScheduler.Anchor anchor) {
        return scheduler.supply(anchor, () -> prepare(operation, frozen)).thenCompose(attempt -> {
            if (attempt == null) return done(Outcome.HELD);
            return repository.recoverStructureExit(operation, frozen, attempt.authorization().catalogRevision(),
                    attempt.permit(), exitClock).thenCompose(completed -> publish(operation, frozen, anchor, attempt, completed));
        });
    }

    private Attempt prepare(Operation operation, TowerSnapshot frozen) {
        lifetime.requireValid();
        var lease = authorization.apply(operation, frozen);
        if (lease == null) return null;
        var permit = CommitPermit.allOf(lifetime, lease.permit());
        permit.requireValid();
        var verifier = new PaperStructureRecoveryVerifier(witness, (currentOperation, currentTower) -> {
            if (!lease.equals(authorization.apply(currentOperation, currentTower))) return false;
            permit.requireValid();
            return true;
        });
        var proof = verifier.quarantine(operation, frozen, lease.groundPolicy(), permit);
        return proof == null ? null : new Attempt(verifier, proof, lease, permit);
    }

    private CompletableFuture<Outcome> publish(Operation operation, TowerSnapshot frozen, WorldScheduler.Anchor anchor,
                                               Attempt attempt, Operation completed) {
        return repository.tower(operation.intent().towerId()).thenCompose(resolved -> {
            if (resolved.isEmpty() || !resolved.get().equals(new TowerSnapshot(
                    completed.intent().after(), operation.intent().expectedRowVersion() + 2, null))) {
                return CompletableFuture.completedFuture(false);
            }
            return scheduler.supply(anchor, () -> attempt.verifier().publish(
                    attempt.proof(), operation, frozen, attempt.authorization().groundPolicy(), attempt.permit()));
        }).handle((published, failure) -> failure == null && Boolean.TRUE.equals(published)).thenCompose(published -> {
            if (published) return done(Outcome.PUBLISHED);
            return repository.holdNativeExpandedRecovery(completed).handle((review, failure) -> Outcome.HELD);
        });
    }

    private static CompletableFuture<Outcome> done(Outcome outcome) {
        return CompletableFuture.completedFuture(outcome);
    }

    @Override public void close() { lifetime.revoke(); }
}
