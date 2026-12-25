package com.ninja6.infernolantern.repair;

import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.catalog.CatalogConfig.Definition;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepairPayment;
import com.ninja6.infernolantern.repository.RepairPayment.SaveEvidence;
import com.ninja6.infernolantern.repository.RepairPayment.SaveStage;
import com.ninja6.infernolantern.repository.RepositoryException;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import com.ninja6.infernolantern.structure.StructureLifecycle;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Revision-bound repair quotes and one journaled, owner-thread inventory debit. */
public final class RepairService {
    public enum Outcome { REJECTED, COMMITTED, RESTORED, QUARANTINED }

    /** All methods except committed run on the owner. Require current permissions and a revocable idle-combat proof. */
    @FunctionalInterface
    public interface Access {
        Authorization authorize(TowerSnapshot observed, long now);
        default void committed(Operation receipt) {}
    }

    public record Authorization(UUID actor, UUID session, CommitPermit permit) {
        public Authorization {
            Objects.requireNonNull(actor);
            Objects.requireNonNull(session);
            Objects.requireNonNull(permit);
        }

        boolean owns(RepairPayment payment) {
            return actor.equals(payment.contributor()) && session.equals(payment.session());
        }
    }

    /** A single captured slot. Inspect and change on the owner; release is thread-safe and touches no native state. */
    public interface Inventory {
        String resource();
        int offered();
        RepairPayment quote(int items);
        boolean sourceMatches(RepairPayment payment);
        CommitPermit slotPermit();
        boolean debit(RepairPayment payment);
        boolean debitMatches(RepairPayment payment);
        boolean restore(RepairPayment payment);
        default boolean requiresPlayerSave() { return false; }
        /** Called on the owner. Return independent saved-slot provenance, or empty if unavailable. */
        default CompletableFuture<Optional<String>> save(RepairPayment payment, SaveStage stage) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        void release();
    }

    @FunctionalInterface
    public interface AnchorCapture {
        CompletableFuture<AnchorLease> retain(Operation unarmed);
    }

    public interface AnchorLease extends AutoCloseable {
        CompletableFuture<AnchorEvidence> recheck();
        @Override void close();
    }

    public record AnchorEvidence(String sha256, CommitPermit permit) {
        public AnchorEvidence {
            Objects.requireNonNull(sha256);
            Objects.requireNonNull(permit);
        }
    }

    public record Details(String resource, int items, double currentHp, double maximumHp, double resultingHp,
                          BigDecimal hpGain, boolean partialFinalItem, double expansionPercent,
                          BigDecimal hpToExpansion, Map<String,Double> rates) {}

    /** Calculate display values without taking inventory authority or reserving an operation. */
    public static Optional<Details> quote(Definition definition, Tower tower, String resource, int offered) {
        if (!definition.id().equals(tower.variantId()) || definition.repair() == null) return Optional.empty();
        var rates = definition.repair().resources();
        Double rate = rates.get(resource);
        if (rate == null) return Optional.empty();
        BigDecimal remaining = StructureLifecycle.expansionHealthShortfall(tower, definition.expansionPercent());
        return RepairQuote.calculate(tower.hp(), tower.maximumHp(), rate, offered)
                .map(quote -> new Details(resource, quote.items(), tower.hp(), tower.maximumHp(), quote.resultingHp(),
                        quote.hpGain(), quote.partialFinalItem(), definition.expansionPercent(), remaining, rates));
    }

    public final class Preview {
        private final UUID operation = UUID.randomUUID();
        private final CatalogService.Snapshot settings;
        private final TowerSnapshot observed;
        private final Inventory inventory;
        private final Access access;
        private final RepairPayment payment;
        private final boolean witnessed;
        private final Details details;
        private final CommitPermit menuPermit = new CommitPermit();
        private AnchorLease anchors;
        private final AtomicBoolean decided = new AtomicBoolean();
        private final CompletableFuture<Outcome> completion = new CompletableFuture<>();

        private Preview(CatalogService.Snapshot settings, TowerSnapshot observed, Inventory inventory,
                        Access access, RepairPayment payment, Details details) {
            this.settings = settings;
            this.observed = observed;
            this.inventory = inventory;
            this.access = access;
            this.payment = payment;
            this.witnessed = inventory.requiresPlayerSave();
            this.details = details;
        }

        public UUID operation() { return operation; }
        public Details details() { return details; }

        /** Confirm this exact, displayed cost and gain. One callback can admit an operation. */
        public CompletableFuture<Outcome> confirm() {
            if (!decided.compareAndSet(false,true)) return done(Outcome.REJECTED);
            CompletableFuture.completedFuture(this).thenCompose(RepairService.this::confirmPreview)
                    .whenComplete((result, failure) -> {
                        if (anchors != null) anchors.close();
                        inventory.release();
                    })
                    .whenComplete((result, failure) -> {
                        if (failure != null) completion.completeExceptionally(failure);
                        else completion.complete(result);
                    });
            return completion.copy();
        }

        /** Close/revoke this menu, including one awaiting database admission. */
        public void cancel() {
            menuPermit.revoke();
            if (decided.compareAndSet(false,true)) {
                inventory.release();
                completion.complete(Outcome.REJECTED);
            }
        }

        /** Both the original ready row and its exact reservation address this confirmation. */
        public boolean addresses(TowerSnapshot row) {
            return observed.equals(row) || operation.equals(row.activeOperation())
                    && row.rowVersion() == Math.incrementExact(observed.rowVersion()) && observed.state().equals(row.state());
        }

        /** The owner already authorized the hit. Wait for this escrow before returning its exact ready row. */
        public CompletableFuture<TowerSnapshot> interruptForDamage(TowerSnapshot addressed) {
            if (!addresses(addressed)) return damageConflict();
            cancel();
            long terminalVersion = Math.addExact(observed.rowVersion(), 2);
            return completion.thenCompose(outcome -> switch (outcome) {
                case REJECTED -> readyForDamage(observed);
                case RESTORED -> readyForDamage(new TowerSnapshot(observed.state(), terminalVersion, null));
                case COMMITTED -> repository.operation(operation).thenCompose(found -> {
                    var receipt = found.orElse(null);
                    return receipt != null && receipt.phase() == Phase.COMPLETE
                            && receipt.intent().expectedRowVersion() == observed.rowVersion()
                            && receipt.before().equals(observed.state())
                            ? readyForDamage(new TowerSnapshot(receipt.intent().after(), terminalVersion, null))
                            : damageConflict();
                });
                case QUARANTINED -> damageConflict();
            });
        }

        private CompletableFuture<TowerSnapshot> readyForDamage(TowerSnapshot expected) {
            return repository.tower(expected.state().tower().id()).thenCompose(found ->
                    found.filter(expected::equals).map(CompletableFuture::completedFuture)
                            .orElseGet(RepairService::damageConflict));
        }
    }

    private static <T> CompletableFuture<T> damageConflict() {
        return CompletableFuture.failedFuture(new RepositoryException.Conflict("Repair did not release the exact damage target"));
    }

    private final SqliteRepository repository;
    private final CatalogService catalog;
    private final WorldScheduler scheduler;
    private final LongSupplier clock;

    private final AnchorCapture anchorCapture;

    public RepairService(SqliteRepository repository, CatalogService catalog, WorldScheduler scheduler, LongSupplier clock) {
        this(repository, catalog, scheduler, clock, operation -> CompletableFuture.completedFuture(null));
    }

    public RepairService(SqliteRepository repository, CatalogService catalog, WorldScheduler scheduler, LongSupplier clock,
                         AnchorCapture anchorCapture) {
        this.anchorCapture = Objects.requireNonNull(anchorCapture);
        this.repository = Objects.requireNonNull(repository);
        this.catalog = Objects.requireNonNull(catalog);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.clock = Objects.requireNonNull(clock);
    }

    public CompletableFuture<Optional<Preview>> preview(CatalogService.Snapshot settings, TowerSnapshot observed,
                                                         Inventory inventory, Access access) {
        var tower = observed.state().tower();
        if (tower.position() == null) {
            inventory.release();
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return repository.tower(tower.id()).thenCompose(current -> scheduler.<Optional<Preview>>supply(anchor(tower), () -> {
            if (current.isEmpty() || !observed.equals(current.get())) return Optional.empty();
            long now = clock.getAsLong();
            if (!eligible(settings, observed, now)) return Optional.empty();
            Authorization authorization = access.authorize(observed, now);
            if (authorization == null) return Optional.empty();
            var definition = settings.entries().get(tower.variantId()).definition();
            String resource = inventory.resource();
            var details = quote(definition, tower, resource, inventory.offered()).orElse(null);
            if (details == null) return Optional.empty();
            var payment = inventory.quote(details.items());
            if (payment == null || !authorization.owns(payment) || payment.items() != details.items() || !payment.resource().equals(resource)
                    || !inventory.sourceMatches(payment) || inventory.slotPermit() == null
                    || !catalog.isPublished(settings)) return Optional.empty();
            return Optional.of(new Preview(settings, observed, inventory, access, payment, details));
        })).whenComplete((preview, failure) -> {
            if (failure != null || preview.isEmpty()) inventory.release();
        });
    }

    private record Admission(long now, CommitPermit permit) {}

    private CompletableFuture<Outcome> confirmPreview(Preview p) {
        return witness(p, 0, SaveStage.BEFORE).thenCompose(saved -> p.witnessed && saved == null
                ? done(Outcome.REJECTED) : admit(p, saved));
    }

    private CompletableFuture<Outcome> admit(Preview p, SaveEvidence saved) {
        return scheduler.supply(anchor(p.observed.state().tower()), () -> authorize(p, false))
                .handle((admission,failure) -> failure == null ? admission : null)
                .thenCompose(admission -> admission == null ? done(Outcome.REJECTED)
                        : (p.witnessed ? repository.beginWitnessedRepair(p.operation, p.observed, p.settings.revision(),
                                p.payment, admission.now(), admission.permit(), saved)
                                : repository.beginRepair(p.operation, p.observed, p.settings.revision(), p.payment,
                                        admission.now(), admission.permit()))
                        .handle((operation,failure) -> {
                            if (failure == null) return prepareAnchors(p, operation);
                            return knownRejection(failure) ? done(Outcome.REJECTED) : quarantine(p.operation);
                        }).thenCompose(result -> result));
    }

    private CompletableFuture<Outcome> prepareAnchors(Preview p, Operation operation) {
        if (!repository.requiresNativeRepairDebitFence()) return armDebit(p, operation);
        return CompletableFuture.completedFuture(operation).thenCompose(anchorCapture::retain)
                .handle((lease, failure) -> failure == null ? lease : null).thenCompose(lease -> {
                    p.anchors = lease;
                    return armDebit(p, operation);
                });
    }

    private CompletableFuture<Outcome> armDebit(Preview p, Operation operation) {
        if (!repository.requiresNativeRepairDebitFence()) return debit(p, operation);
        return scheduler.supply(anchor(p.observed.state().tower()), () -> authorize(p, false))
                .thenCompose(admission -> admission == null ? restore(p, operation)
                        : repository.armNativeRepairDebit(operation, admission.permit())
                                .handle((armed, failure) -> {
                                    if (failure == null) return debit(p, armed);
                                    // Only a proven pre-commit revocation leaves this intent safe to restore.
                                    return rejectedBeforeArm(failure) ? restore(p, operation) : quarantine(p.operation);
                                }).thenCompose(result -> result))
                .exceptionallyCompose(failure -> quarantine(p.operation));
    }

    private CompletableFuture<Outcome> debit(Preview p, Operation operation) {
        return scheduler.supply(anchor(p.observed.state().tower()), () -> {
            Admission admission = authorize(p, false);
            if (admission == null) return false;
            admission.permit().requireValid();
            return p.inventory.debit(p.payment) && p.inventory.debitMatches(p.payment);
        }).handle((applied,failure) -> failure == null && Boolean.TRUE.equals(applied))
                .thenCompose(applied -> applied
                        ? repository.advanceOperation(p.operation, operation.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED,
                                "Exact inventory debit observed; player save remains independent")
                            .thenCompose(verified -> witness(p, verified.rowVersion(), SaveStage.DEBIT)
                                    .thenCompose(saved -> p.witnessed && saved == null ? quarantine(p.operation)
                                            : commit(p, verified, saved)))
                        : restore(p, operation))
                .exceptionallyCompose(failure -> quarantine(p.operation));
    }

    private CompletableFuture<Outcome> commit(Preview p, Operation operation, SaveEvidence saved) {
        if (p.anchors == null || operation.rowVersion() != 2) return commit(p, operation, saved, null);
        return CompletableFuture.completedFuture(p.anchors).thenCompose(AnchorLease::recheck)
                .handle((proof, failure) -> failure == null ? proof : null)
                .thenCompose(proof -> commit(p, operation, saved, proof));
    }

    private CompletableFuture<Outcome> commit(Preview p, Operation operation, SaveEvidence saved, AnchorEvidence anchors) {
        return scheduler.supply(anchor(p.observed.state().tower()), () -> authorize(p, true))
                .handle((admission,failure) -> failure == null ? admission : null)
                .thenCompose(admission -> {
                    if (admission == null) return restore(p, operation);
                    if (repository.requiresNativeRepairDebitFence() && operation.rowVersion() == 2) {
                        var permit = anchors == null ? admission.permit() : CommitPermit.allOf(admission.permit(), anchors.permit());
                        return repository.recordNativeRepairDebitSave(operation, saved, permit,
                                        anchors == null ? null : anchors.sha256())
                                .handle((captured, failure) -> {
                                    if (anchors != null && rejectedBeforeArm(failure) && anchorRevoked(anchors)) {
                                        return commit(p, operation, saved, null);
                                    }
                                    if (failure != null) return knownRejection(failure)
                                            ? restore(p, operation) : quarantine(p.operation);
                                    var bound = new SaveEvidence(p.operation, captured.rowVersion(), p.payment,
                                            SaveStage.DEBIT, saved.sha256());
                                    return commit(p, captured, bound);
                                }).thenCompose(result -> result);
                    }
                    return settle(p, operation, false, admission.permit(), saved)
                            .handle((receipt,failure) -> {
                                if (failure != null) return knownRejection(failure)
                                        ? restore(p, operation) : quarantine(p.operation);
                                try {
                                    p.access.committed(receipt);
                                } catch (RuntimeException unavailable) {
                                    // The operation is already durable. A receipt callback cannot change its outcome.
                                }
                                return done(Outcome.COMMITTED);
                            }).thenCompose(result -> result);
                });
    }

    private CompletableFuture<Outcome> restore(Preview p, Operation operation) {
        return repository.advanceOperation(p.operation, operation.rowVersion(), operation.phase(), Phase.RECONCILING,
                "Repair needs exact owner-side restoration proof").thenCompose(pending ->
                scheduler.supply(anchor(p.observed.state().tower()), () -> p.inventory.restore(p.payment))
                        .thenCompose(restored -> restored ? refund(p, pending) : done(Outcome.QUARANTINED)))
                .exceptionallyCompose(failure -> quarantine(p.operation));
    }

    private CompletableFuture<Outcome> refund(Preview p, Operation operation) {
        if (!p.witnessed) return settle(p, operation, true, null, null).thenApply(ignored -> Outcome.RESTORED);
        return witness(p, operation.rowVersion(), SaveStage.RESTORED).thenCompose(saved -> {
            if (saved == null) return done(Outcome.QUARANTINED);
            return scheduler.supply(anchor(p.observed.state().tower()), () -> p.inventory.sourceMatches(p.payment)
                    ? p.inventory.slotPermit() : null).thenCompose(permit -> permit == null ? done(Outcome.QUARANTINED)
                            : settle(p, operation, true, permit, saved).thenApply(ignored -> Outcome.RESTORED));
        });
    }

    private CompletableFuture<SaveEvidence> witness(Preview p, long operationVersion, SaveStage stage) {
        if (!p.witnessed) return CompletableFuture.completedFuture(null);
        return scheduler.supply(anchor(p.observed.state().tower()), () -> {
                    if (stage == SaveStage.BEFORE) {
                        Admission admission = authorize(p, false);
                        if (admission == null) return CompletableFuture.completedFuture(Optional.<String>empty());
                        admission.permit().requireValid();
                    }
                    return p.inventory.save(p.payment, stage);
                })
                .thenCompose(result -> result)
                .thenApply(saved -> saved.map(hash -> new SaveEvidence(p.operation, operationVersion, p.payment, stage, hash))
                        .orElse(null)).exceptionally(failure -> null);
    }

    private CompletableFuture<Operation> settle(Preview p, Operation operation, boolean restored, CommitPermit permit,
                                                SaveEvidence saved) {
        return p.witnessed ? repository.settleWitnessedRepair(p.operation, operation.rowVersion(), p.settings.revision(),
                restored, clock, permit, saved) : repository.settleRepair(p.operation, operation.rowVersion(),
                p.settings.revision(), restored, clock, permit);
    }

    private CompletableFuture<Outcome> quarantine(UUID operation) {
        return repository.operation(operation).thenCompose(found -> {
            Operation row = found.orElse(null);
            if (row == null || !row.pending() || row.phase() == Phase.RECONCILING) return done(Outcome.QUARANTINED);
            return repository.advanceOperation(operation, row.rowVersion(), row.phase(), Phase.RECONCILING,
                    "Repair save/effect outcome unproved").thenApply(ignored -> Outcome.QUARANTINED);
        }).exceptionally(failure -> Outcome.QUARANTINED);
    }

    private Admission authorize(Preview p, boolean debited) {
        long now = clock.getAsLong();
        if (!eligible(p.settings, p.observed, now)) return null;
        Authorization access = p.access.authorize(p.observed, now);
        CommitPermit slot = p.inventory.slotPermit();
        if (access == null || !access.owns(p.payment) || slot == null || (!debited && !p.inventory.sourceMatches(p.payment))
                || (debited && !p.inventory.debitMatches(p.payment)) || !catalog.isPublished(p.settings)) return null;
        return new Admission(now, CommitPermit.allOf(access.permit(), slot, p.menuPermit));
    }

    private boolean eligible(CatalogService.Snapshot settings, TowerSnapshot observed, long now) {
        Tower t = observed.state().tower();
        var entry = settings.entries().get(t.variantId());
        return now >= 0 && now >= t.repairAfter() && observed.mutationReady()
                && (t.form() == Form.COMPACT || t.form() == Form.EXPANDED && t.hp() > 0)
                && t.hp() < t.maximumHp() && entry != null && entry.status() == VariantStatus.ACTIVE
                && entry.definition().repair() != null && catalog.isPublished(settings);
    }

    private static boolean anchorRevoked(AnchorEvidence evidence) {
        try { evidence.permit().requireValid(); return false; }
        catch (RepositoryException.CommitRevoked revoked) { return true; }
    }

    private static boolean rejectedBeforeArm(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure instanceof RepositoryException.CommitRevoked && failure.getSuppressed().length == 0;
    }

    private static boolean knownRejection(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure.getSuppressed().length == 0 && (failure instanceof RepositoryException.Conflict
                || failure instanceof RepositoryException.CatalogSuperseded
                || failure instanceof RepositoryException.CommitRevoked);
    }

    private static CompletableFuture<Outcome> done(Outcome result) {
        return CompletableFuture.completedFuture(result);
    }

    private static WorldScheduler.Anchor anchor(Tower tower) {
        Position position = tower.position();
        return new WorldScheduler.Anchor(position.world(), position.x() >> 4, position.z() >> 4);
    }
}
