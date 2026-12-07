package com.ninja6.infernolantern.catalog;

import com.ninja6.infernolantern.health.TowerHealth;
import com.ninja6.infernolantern.repair.RepairQuote;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.*;
import com.ninja6.infernolantern.structure.StructureLifecycle;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import static com.ninja6.infernolantern.catalog.CatalogTestSupport.*;
import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static com.ninja6.infernolantern.repair.RepairService.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;

class ResourceRepairTest {
    @TempDir Path temporary;

    private static final String RESOURCE = "minecraft:iron_ingot";
    private static final String SOURCE_SAVE = "1".repeat(64);
    private static final String DEBIT_SAVE = "2".repeat(64);
    private static final String RESTORED_SAVE = "3".repeat(64);
    private final Owner owner = new Owner();
    private final AtomicLong time = new AtomicLong(1_000);
    private SqliteRepository repository;
    private CatalogService catalog;
    private CatalogService.Snapshot settings;
    private RepairService service;

    @BeforeEach void start() throws Exception {
        repository = get(SqliteRepository.open(databasePath(), 32));
        catalog = new CatalogService(repository, owner, definition -> {}, published -> CompletableFuture.completedFuture(null));
        settings = get(catalog.reload(repairConfig(10, 200))).snapshot();
        service = new RepairService(repository, catalog, owner, time::get);
    }

    @AfterEach void close() throws Exception {
        catalog.close();
        get(repository.closeAsync());
    }

    private Path databasePath() { return temporary.resolve("repair.db"); }

    private static Map<String,Object> repairConfig(double rate, long cooling) {
        return repairConfig(rate, cooling, 100, 50);
    }

    private static Map<String,Object> repairConfig(double rate, long cooling, double maximumHp, double expansionPercent) {
        var variant = variant();
        variant.put("maximum-hp", maximumHp);
        variant.put("expansion-hp-percent", expansionPercent);
        variant.put("repair", Map.of("resources", Map.of(RESOURCE, rate), "cooling-ms", cooling));
        return config(Map.of("test", variant));
    }

    private TowerSnapshot read(TowerSnapshot before) throws Exception {
        return get(repository.tower(before.state().tower().id())).orElseThrow();
    }

    @Test void legacyPayloadStaysVersionOneAndMixedRepairPolicyRoundTrips() {
        var legacy = CatalogConfig.parse(config());
        assertEquals(1, CatalogCodec.candidate(legacy).version());
        assertEquals(legacy, CatalogCodec.candidate(CatalogCodec.candidate(legacy)));
        var legacyDefinition = legacy.variants().get("test");
        assertEquals(1, CatalogCodec.definition(legacyDefinition).version());
        assertNull(CatalogCodec.definition(CatalogCodec.definition(legacyDefinition)).repair());

        var updated = CatalogConfig.parse(repairConfig(10, 200));
        var mixed = new CatalogConfig.Candidate(true, true,
                Map.of("test", updated.variants().get("test"), "legacy", CatalogConfig.parse(config(Map.of("legacy", variant()))).variants().get("legacy")));
        assertEquals(2, CatalogCodec.candidate(mixed).version());
        assertEquals(mixed, CatalogCodec.candidate(CatalogCodec.candidate(mixed)));
        assertEquals(updated.variants().get("test"), CatalogCodec.definition(CatalogCodec.definition(updated.variants().get("test"))));
        assertThrows(IllegalArgumentException.class, () -> CatalogConfig.parse(repairConfig(0, 200)));
        assertThrows(IllegalArgumentException.class, () -> CatalogConfig.parse(repairConfig(Double.NaN, 200)));
        assertThrows(IllegalArgumentException.class, () -> CatalogConfig.parse(repairConfig(10, -1)));
    }

    @Test void deterministicWholeItemQuoteOnlyUsesTheHelpfulAmount() {
        var fractional = RepairQuote.calculate(0.1, 0.3, 0.1, 64).orElseThrow();
        assertEquals(2, fractional.items());
        assertEquals(new BigDecimal("0.2"), fractional.hpGain());
        assertFalse(fractional.partialFinalItem());
        var last = RepairQuote.calculate(95, 100, 10, 64).orElseThrow();
        assertEquals(1, last.items());
        assertEquals(100, last.resultingHp());
        assertEquals(0, last.hpGain().compareTo(BigDecimal.valueOf(5)));
        assertTrue(last.partialFinalItem());
        assertTrue(RepairQuote.calculate(100, 100, 10, 64).isEmpty());
        assertTrue(RepairQuote.calculate(90, 100, Double.MIN_VALUE, 64).isEmpty());
    }

    @Test void configuredSubResolutionRateProducesAQuoteAtALargerOffer() throws Exception {
        var definition = CatalogConfig.parse(repairConfig(1e-15, 0)).variants().get("test");
        var tower = placed(repository, Form.COMPACT, 4, 80, 100).state().tower();
        assertTrue(RepairService.quote(definition, tower, RESOURCE, 1).isEmpty());
        assertTrue(RepairService.quote(definition, tower, RESOURCE, 7).isEmpty());
        var details = RepairService.quote(definition, tower, RESOURCE, 8).orElseThrow();
        assertEquals(8, details.items());
        assertEquals(Math.nextUp(80.0), details.resultingHp());
    }

    @Test void fractionalDamageRequiresOnlyOneItemForTheDurableMaximum() throws Exception {
        settings = get(catalog.reload(repairConfig(0.1, 0, 0.3, 50))).snapshot();
        var deployed = placed(repository, Form.EXPANDED, 4, 0.3, 0.3);
        var structures = new StructureLifecycle(repository, owner, time::get);
        try {
            var health = new TowerHealth(repository, catalog, owner, structures, time::get);
            var result = owner.drain(health.damage(settings, deployed, new TowerHealth.Damage(0.1, 0),
                    row -> new TowerHealth.Admission(null), UUID.randomUUID(), row -> fail("Deployed health stays positive")));
            var damaged = result.settled();
            assertEquals(0.3 - 0.1, damaged.state().tower().hp());

            var inventory = new Inventory(3);
            var attempt = UUID.randomUUID();
            var excess = new RepairPayment(inventory.actor, inventory.session, 0, RESOURCE, 2,
                    inventory.bytes(3), inventory.bytes(1), inventory.bytes(2));
            assertThrows(ExecutionException.class, () -> get(repository.beginRepair(attempt, damaged,
                    settings.revision(), excess, time.get(), new CommitPermit())));
            assertTrue(get(repository.escrow(attempt)).isEmpty());

            var quote = quote(damaged, inventory);
            assertEquals(1, quote.details().items());
            assertEquals(0.3, quote.details().resultingHp());
            assertEquals(COMMITTED, owner.drain(quote.confirm()));
            assertEquals(2, inventory.quantity);
            assertEquals(0.3, read(damaged).state().tower().hp());
        } finally {
            structures.close();
        }
    }

    @Test void decimalExpansionPreviewAndActualGateAgreeAtTheConfiguredBoundary() throws Exception {
        settings = get(catalog.reload(repairConfig(0.1, 0, 100, 0.9))).snapshot();
        var exact = placed(repository, Form.COMPACT, 4, 0.9, 100);
        var below = placed(repository, Form.COMPACT, 5, Math.nextDown(0.9), 100);
        var exactQuote = quote(exact, new Inventory(1));
        var belowQuote = quote(below, new Inventory(1));
        assertEquals(0, exactQuote.details().hpToExpansion().signum());
        assertTrue(StructureLifecycle.hasExpansionHealth(exact.state().tower(), 0.9));
        assertTrue(belowQuote.details().hpToExpansion().signum() > 0);
        assertFalse(StructureLifecycle.hasExpansionHealth(below.state().tower(), 0.9));
        var zero = placed(repository, Form.COMPACT, 6, 0, 100).state().tower();
        assertFalse(StructureLifecycle.hasExpansionHealth(zero, Double.MIN_VALUE));
        exactQuote.cancel();
        belowQuote.cancel();
    }

    @Test void maximalConfiguredCoolingCannotRejectPositiveDamageOrAttackCooling() throws Exception {
        settings = get(catalog.reload(repairConfig(10, Long.MAX_VALUE))).snapshot();
        var hit = placed(repository, Form.EXPANDED, 4);
        var attacking = placed(repository, Form.EXPANDED, 5);
        var structures = new StructureLifecycle(repository, owner, time::get);
        try {
            var health = new TowerHealth(repository, catalog, owner, structures, time::get);
            var result = owner.drain(health.damage(settings, hit, new TowerHealth.Damage(10, 0),
                    row -> new TowerHealth.Admission(null), UUID.randomUUID(), row -> fail("Deployed health stays positive")));
            assertEquals(65, result.settled().state().tower().hp());
            assertEquals(Long.MAX_VALUE, read(hit).state().tower().repairAfter());
            assertEquals(Long.MAX_VALUE, get(repository.recordRepairCooling(
                    settings.revision(), attacking, time.get(), null)).state().tower().repairAfter());
        } finally {
            structures.close();
        }
    }

    @Test void confirmedFinalPartialItemSettlesExactDebitAndDurableHpOnce() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var inventory = new Inventory(8);
        var definition = settings.entries().get(before.state().tower().variantId()).definition();
        var display = RepairService.quote(definition, before.state().tower(), RESOURCE, 8).orElseThrow();
        assertTrue(RepairService.quote(definition, before.state().tower(), "minecraft:stone", 8).isEmpty());
        assertEquals(before, read(before));
        var preview = quote(before, inventory);
        assertEquals(display, preview.details());
        assertEquals(3, preview.details().items());
        assertEquals(0, preview.details().hpGain().compareTo(BigDecimal.valueOf(25)));
        assertTrue(preview.details().partialFinalItem());
        assertEquals(8, inventory.quantity);
        assertTrue(get(repository.escrow(preview.operation())).isEmpty());

        assertEquals(COMMITTED, owner.drain(preview.confirm()));
        assertEquals(REJECTED, get(preview.confirm()));
        owner.run();
        assertEquals(5, inventory.quantity);
        assertEquals(1, inventory.debits);
        assertTrue(inventory.released);
        var escrow = get(repository.escrow(preview.operation())).orElseThrow();
        assertEquals(PaymentPhase.COMMITTED, escrow.payment());
        assertEquals(HpPhase.APPLIED, escrow.hpPhase());
        var completed = get(repository.operation(preview.operation())).orElseThrow();
        assertEquals(Phase.COMPLETE, completed.phase());
        assertEquals(2, completed.intent().effects().version());
        var row = read(before);
        assertEquals(100, row.state().tower().hp());
        assertEquals(before.state().tower().expandAfter(), row.state().tower().expandAfter());
        assertEquals(before.state().tower().repairAfter(), row.state().tower().repairAfter());
        assertTrue(row.mutationReady());
        var more = new Inventory(3);
        assertTrue(owner.drain(service.preview(settings, row, more, more.access())).isEmpty());
        assertEquals(3, more.quantity);
        assertTrue(more.released);
    }

    @Test void exactSlotIsBoundAndRemovingEscrowCannotUseGenericCompletion() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var operation = acceptOneItem(before);
        var id = operation.intent().id();
        var escrow = get(repository.escrow(id)).orElseThrow();
        byte[] differentSlot = escrow.resources().copy();
        // The two session longs precede the storage slot in the resource envelope.
        ByteBuffer.wrap(differentSlot).putInt(2 * Long.BYTES, 1);
        changeEscrow(id, differentSlot);
        assertSettlementRejected(operation, before);

        try (var writer = SqliteTestConnections.open(databasePath());
             var remove = writer.prepareStatement("DELETE FROM repair_escrows WHERE operation_id=?")) {
            remove.setString(1, id.toString());
            assertEquals(1, remove.executeUpdate());
        }
        assertSettlementRejected(operation, before);
        var generic = assertThrows(ExecutionException.class, () -> get(repository.completeOperation(id,
                operation.rowVersion(), "Generic completion must deny repair")));
        assertInstanceOf(RepositoryException.Conflict.class, generic.getCause());
        assertEquals(before.state(), read(before).state());
        assertEquals(id, read(before).activeOperation());
    }

    @Test void witnessedRepairRequiresBothExactSlotSavesAndRecordsTheCheckpointWithHp() throws Exception {
        var tower = placed(repository, Form.COMPACT);
        var inventory = new Inventory(3);
        inventory.requireSave = true;
        var unavailable = quote(tower, inventory);
        assertEquals(REJECTED, owner.drain(unavailable.confirm()));
        assertEquals(0, inventory.debits);
        assertTrue(get(repository.operation(unavailable.operation())).isEmpty());

        var paid = new Inventory(3);
        paid.requireSave = true;
        paid.saves.put(RepairPayment.SaveStage.BEFORE, SOURCE_SAVE);
        paid.saves.put(RepairPayment.SaveStage.DEBIT, DEBIT_SAVE);
        var ready = quote(tower, paid);
        assertEquals(COMMITTED, owner.drain(ready.confirm()));
        assertEquals(0, paid.quantity);
        assertEquals(100, read(tower).state().tower().hp());
        var complete = get(repository.operation(ready.operation())).orElseThrow();
        assertEquals(3, complete.intent().effects().version());
        assertTrue(complete.intent().effects().content().endsWith(":" + SOURCE_SAVE));
        assertEquals("repair-save-v1:debit:" + DEBIT_SAVE, complete.evidence());
    }

    @Test void missingDebitOrRestoredSaveHoldsEscrowWithoutHealingOrReportingRefund() throws Exception {
        var tower = placed(repository, Form.COMPACT);
        var inventory = new Inventory(4);
        inventory.requireSave = true;
        inventory.saves.put(RepairPayment.SaveStage.BEFORE, SOURCE_SAVE);
        var preview = quote(tower, inventory);
        assertEquals(QUARANTINED, owner.drain(preview.confirm()));
        assertEquals(1, inventory.quantity);
        assertEquals(75, read(tower).state().tower().hp());
        assertEquals(Phase.RECONCILING, get(repository.operation(preview.operation())).orElseThrow().phase());
        assertEquals(PaymentPhase.RESERVED, get(repository.escrow(preview.operation())).orElseThrow().payment());

        assertWitnessedRestoration(false, QUARANTINED, PaymentPhase.RESERVED, Phase.RECONCILING);
    }

    @Test void policyRevocationAllowsOnlyIndependentlyProvedRestoration() throws Exception {
        assertWitnessedRestoration(true, RESTORED, PaymentPhase.REFUNDED, Phase.ROLLED_BACK);
    }

    private void assertWitnessedRestoration(boolean saved, RepairService.Outcome expected, PaymentPhase payment, Phase phase)
            throws Exception {
        var tower = placed(repository, Form.COMPACT, 5);
        var inventory = new Inventory(4);
        inventory.requireSave = true;
        inventory.saves.put(RepairPayment.SaveStage.BEFORE, SOURCE_SAVE);
        inventory.saves.put(RepairPayment.SaveStage.DEBIT, DEBIT_SAVE);
        if (saved) inventory.saves.put(RepairPayment.SaveStage.RESTORED, RESTORED_SAVE);
        inventory.afterDebitWitness = inventory.access::revoke;
        var preview = quote(tower, inventory);
        assertEquals(expected, owner.drain(preview.confirm()));
        assertEquals(4, inventory.quantity);
        assertEquals(75, read(tower).state().tower().hp());
        assertEquals(payment, get(repository.escrow(preview.operation())).orElseThrow().payment());
        var operation = get(repository.operation(preview.operation())).orElseThrow();
        assertEquals(phase, operation.phase());
        if (saved) assertEquals("repair-save-v1:restored:" + RESTORED_SAVE, operation.evidence());
    }

    @Test void witnessedAdmissionRejectsUnboundStaleOrReusedSettlementEvidence() throws Exception {
        var tower = placed(repository, Form.COMPACT);
        var inventory = new Inventory(4);
        var payment = new RepairPayment(inventory.actor, inventory.session, 0, RESOURCE, 1,
                inventory.bytes(4), inventory.bytes(3), inventory.bytes(1));
        var id = UUID.randomUUID();
        var source = new RepairPayment.SaveEvidence(id, 0, payment, RepairPayment.SaveStage.BEFORE, SOURCE_SAVE);
        var admitted = get(repository.beginWitnessedRepair(id, tower, settings.revision(), payment, time.get(),
                new CommitPermit(), source));
        var observed = get(repository.advanceOperation(id, admitted.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED,
                "Fixture observed exact debit"));
        assertSettlementRejected(observed, tower);
        var version = observed.rowVersion();
        var mismatched = new RepairPayment(inventory.actor, inventory.session, 1, RESOURCE, 1,
                inventory.bytes(4), inventory.bytes(3), inventory.bytes(1));
        for (var invalid : List.of(
                new RepairPayment.SaveEvidence(id, version, payment, RepairPayment.SaveStage.RESTORED, DEBIT_SAVE),
                new RepairPayment.SaveEvidence(id, version, payment, RepairPayment.SaveStage.DEBIT, SOURCE_SAVE),
                new RepairPayment.SaveEvidence(id, version - 1, payment, RepairPayment.SaveStage.DEBIT, DEBIT_SAVE),
                new RepairPayment.SaveEvidence(id, version, mismatched, RepairPayment.SaveStage.DEBIT, DEBIT_SAVE),
                new RepairPayment.SaveEvidence(UUID.randomUUID(), version, payment, RepairPayment.SaveStage.DEBIT, DEBIT_SAVE))) {
            var rejected = assertThrows(ExecutionException.class, () -> get(repository.settleWitnessedRepair(id,
                    version, settings.revision(), false, time::get, new CommitPermit(), invalid)));
            assertInstanceOf(RepositoryException.Conflict.class, rejected.getCause());
        }
        var debit = new RepairPayment.SaveEvidence(id, version, payment, RepairPayment.SaveStage.DEBIT, DEBIT_SAVE);
        var revoked = new CommitPermit();
        revoked.revoke();
        assertInstanceOf(RepositoryException.CommitRevoked.class,
                assertThrows(ExecutionException.class, () -> get(repository.settleWitnessedRepair(id, version,
                        settings.revision(), false, time::get, revoked, debit))).getCause());
        assertSettlementRejected(observed, tower);
        assertEquals(Phase.COMPLETE, get(repository.settleWitnessedRepair(id, version, settings.revision(),
                false, time::get, new CommitPermit(), debit)).phase());
    }

    @Test void alteredRepairHpIsRejectedEvenWithOriginalBoundPayment() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var operation = acceptOneItem(before);
        var id = operation.intent().id();
        try (var writer = SqliteTestConnections.open(databasePath());
             var read = writer.prepareStatement("SELECT after_state FROM operations WHERE id=?");
             var alter = writer.prepareStatement("UPDATE operations SET after_state=? WHERE id=?")) {
            read.setString(1, id.toString());
            byte[] after;
            try (var row = read.executeQuery()) {
                assertTrue(row.next());
                after = row.getBytes(1);
            }
            // A version word and tower UUID precede a length-prefixed variant ID, then current HP.
            ByteBuffer state = ByteBuffer.wrap(after).position(Integer.BYTES + 2 * Long.BYTES);
            int variantLength = state.getInt();
            state.position(state.position() + variantLength).putDouble(95);
            alter.setBytes(1, after);
            alter.setString(2, id.toString());
            assertEquals(1, alter.executeUpdate());
        }
        assertSettlementRejected(operation, before);
        assertEquals(PaymentPhase.RESERVED, get(repository.escrow(id)).orElseThrow().payment());
    }

    @Test void legacyPendingRepairCanStillSettleWithCanonicalEscrow() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var operation = acceptOneItem(before);
        var id = operation.intent().id();
        try (var writer = SqliteTestConnections.open(databasePath());
             var legacy = writer.prepareStatement("UPDATE operations SET effects_version=1,effects=? WHERE id=?")) {
            legacy.setString(1, "repair-v1:" + settings.revision());
            legacy.setString(2, id.toString());
            assertEquals(1, legacy.executeUpdate());
        }
        byte[] canonical = get(repository.escrow(id)).orElseThrow().resources().copy();
        changeEscrow(id, Arrays.copyOf(canonical, canonical.length + 1));
        assertSettlementRejected(operation, before);
        changeEscrow(id, canonical);
        assertEquals(Phase.COMPLETE, get(repository.settleRepair(id, operation.rowVersion(), settings.revision(),
                false, time::get, new CommitPermit())).phase());
        assertEquals(85, read(before).state().tower().hp());
        assertEquals(PaymentPhase.COMMITTED, get(repository.escrow(id)).orElseThrow().payment());
    }

    @Test void authorizedExactRestorationStillSettlesAfterTheCatalogChanges() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var operation = acceptOneItem(before);
        var id = operation.intent().id();
        long admittedCatalog = settings.revision();
        long currentCatalog = get(catalog.reload(repairConfig(12, 200))).snapshot().revision();
        assertNotEquals(admittedCatalog, currentCatalog);
        var rejected = assertThrows(ExecutionException.class, () -> get(repository.settleRepair(id,
                operation.rowVersion(), admittedCatalog, false, time::get, new CommitPermit())));
        assertInstanceOf(RepositoryException.CatalogSuperseded.class, rejected.getCause());
        var restored = get(repository.advanceOperation(id, operation.rowVersion(), Phase.EFFECTS_APPLIED,
                Phase.RECONCILING, "Fixture observed exact source restoration"));
        assertEquals(Phase.ROLLED_BACK, get(repository.settleRepair(id, restored.rowVersion(), admittedCatalog,
                true, null, null)).phase());
        assertEquals(before.state(), read(before).state());
        assertTrue(read(before).mutationReady());
        var refunded = get(repository.escrow(id)).orElseThrow();
        assertEquals(PaymentPhase.REFUNDED, refunded.payment());
        assertEquals(HpPhase.NOT_APPLIED, refunded.hpPhase());
    }

    private Operation acceptOneItem(TowerSnapshot before) throws Exception {
        var inventory = new Inventory(4);
        var payment = new RepairPayment(inventory.actor, inventory.session, 0, RESOURCE, 1,
                inventory.bytes(4), inventory.bytes(3), inventory.bytes(1));
        var id = UUID.randomUUID();
        var operation = get(repository.beginRepair(id, before, settings.revision(), payment, time.get(),
                new CommitPermit()));
        return get(repository.advanceOperation(id, operation.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED,
                "Fixture observed exact debit"));
    }

    private void changeEscrow(UUID id, byte[] evidence) throws Exception {
        try (var writer = SqliteTestConnections.open(databasePath());
             var alter = writer.prepareStatement("UPDATE repair_escrows SET resources=? WHERE operation_id=?")) {
            alter.setBytes(1, evidence);
            alter.setString(2, id.toString());
            assertEquals(1, alter.executeUpdate());
        }
    }

    private void assertSettlementRejected(Operation operation, TowerSnapshot before) throws Exception {
        UUID id = operation.intent().id();
        var invalid = assertThrows(ExecutionException.class, () -> get(repository.settleRepair(id, operation.rowVersion(),
                settings.revision(), false, time::get, new CommitPermit())));
        assertInstanceOf(RepositoryException.Conflict.class, invalid.getCause());
        assertEquals(before.state(), read(before).state());
        assertEquals(id, read(before).activeOperation());
        assertEquals(Phase.EFFECTS_APPLIED, get(repository.operation(id)).orElseThrow().phase());
    }

    @Test void staleCatalogAndMenuCloseLeaveTheOriginalItemsUntouched() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var first = new Inventory(4);
        var closed = quote(before, first);
        closed.cancel();
        owner.run();
        assertEquals(REJECTED, get(closed.confirm()));
        assertTrue(first.released);
        assertEquals(4, first.quantity);

        var second = new Inventory(4);
        var stale = quote(before, second);
        get(catalog.reload(repairConfig(12, 200)));
        assertEquals(REJECTED, owner.drain(stale.confirm()));
        assertEquals(4, second.quantity);
        assertEquals(0, second.debits);
        assertTrue(get(repository.operation(stale.operation())).isEmpty());
    }

    @Test void twoViewersCannotPayForTheSameTowerAndContributorCannotPayForBothAtOnce() throws Exception {
        var tower = placed(repository, Form.COMPACT);
        var otherTower = placed(repository, Form.COMPACT, 5);
        var first = new Inventory(4);
        var contender = new Inventory(4);
        var sameContributor = new Inventory(4, first.actor, first.session);
        var winner = quote(tower, first);
        var competing = quote(tower, contender);
        var crossTower = quote(otherTower, sameContributor);
        var a = winner.confirm();
        owner.run();
        owner.await(); // The first SQLite admission queued its owner debit. Leave it pending.
        assertTrue(get(repository.escrow(winner.operation())).isPresent());
        var b = competing.confirm();
        var c = crossTower.confirm();
        owner.run(); // first debit
        owner.run(); // competing authorization
        owner.run(); // cross-tower authorization
        assertEquals(REJECTED, get(b));
        assertEquals(REJECTED, get(c));
        assertEquals(COMMITTED, owner.drain(a));
        assertEquals(4, contender.quantity);
        assertEquals(4, sameContributor.quantity);
        assertEquals(1, first.quantity);
    }

    @Test void menuRevokedAfterFinalOwnerProofCannotCommitQueuedPaymentOrHp() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var inventory = new Inventory(4);
        var preview = quote(before, inventory);
        var result = preview.confirm();
        owner.run();
        owner.await();
        owner.run();
        owner.await(); // EFFECTS_APPLIED and final owner proof queued.
        assertEquals(1, inventory.quantity);
        try (var writer = SqliteTestConnections.open(databasePath())) {
            writer.setAutoCommit(false);
            owner.run();
            preview.cancel();
            writer.rollback();
        }
        assertEquals(RESTORED, owner.drain(result));
        assertEquals(4, inventory.quantity);
        assertEquals(75, read(before).state().tower().hp());
        assertEquals(Phase.ROLLED_BACK, get(repository.operation(preview.operation())).orElseThrow().phase());
        assertEquals(PaymentPhase.REFUNDED, get(repository.escrow(preview.operation())).orElseThrow().payment());
        assertEquals(0, inventory.receipts);
    }

    @Test void disconnectedOrCombatInvalidatedPayerCannotCommitWhileTheWriterWaits() throws Exception {
        var before = placed(repository, Form.EXPANDED);
        var inventory = new Inventory(4);
        var preview = quote(before, inventory);
        var result = preview.confirm();
        owner.run();
        owner.await();
        owner.run();
        owner.await();
        try (var writer = SqliteTestConnections.open(databasePath())) {
            writer.setAutoCommit(false);
            owner.run();
            inventory.access.revoke();
            writer.rollback();
        }
        assertEquals(RESTORED, owner.drain(result));
        assertEquals(4, inventory.quantity);
        assertEquals(75, read(before).state().tower().hp());
        assertEquals(0, inventory.receipts);
    }

    @Test void changedDeploymentRejectsAnEarlierMenuEvenForTheSameController() throws Exception {
        var before = placed(repository, Form.EXPANDED);
        var source = new Inventory(4);
        var stale = quote(before, source);
        var tower = before.state().tower();
        var newer = new Tower(tower.id(), tower.variantId(), tower.hp(), tower.maximumHp(), tower.form(),
                tower.generation(), tower.deploymentRevision() + 2, tower.controller(), tower.position(), tower.light(),
                tower.defence(), tower.expandAfter(), tower.repairAfter());
        var id = UUID.randomUUID();
        var intent = new Intent(id, tower.id(), before.rowVersion(), tower.generation(), tower.deploymentRevision(),
                "fixture-redeployed", new State(newer, null, before.state().components()), new Document(1, "Fixture redeployed"));
        var operation = get(repository.beginCatalogIntent(intent, settings.revision()));
        var applied = get(repository.advanceOperation(id, operation.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED, "Fixture verified"));
        get(repository.completeOperation(id, applied.rowVersion(), "Fixture deployed again"));
        assertEquals(REJECTED, owner.drain(stale.confirm()));
        assertEquals(4, source.quantity);
        assertEquals(0, source.debits);
        assertTrue(get(repository.escrow(stale.operation())).isEmpty());
    }

    @Test void missingSlotProofAfterDebitQuarantinesWithoutRefundOrHealing() throws Exception {
        var before = placed(repository, Form.COMPACT);
        var inventory = new Inventory(4);
        var preview = quote(before, inventory);
        var result = preview.confirm();
        owner.run();
        owner.await();
        owner.run();
        owner.await();
        inventory.lease.revoke();
        inventory.restoreAllowed = false;
        assertEquals(QUARANTINED, owner.drain(result));
        assertEquals(1, inventory.quantity);
        var row = read(before);
        assertEquals(75, row.state().tower().hp());
        assertEquals(preview.operation(), row.activeOperation());
        assertEquals(Phase.RECONCILING, get(repository.operation(preview.operation())).orElseThrow().phase());
        assertEquals(PaymentPhase.RESERVED, get(repository.escrow(preview.operation())).orElseThrow().payment());
    }

    @Test void sqlFailureAfterDebitDoesNotSplitPaymentAndHpOrReplayOnReopen() throws Exception {
        var before = placed(repository, Form.COMPACT);
        try (var writer = SqliteTestConnections.open(databasePath()); var statement = writer.createStatement()) {
            statement.execute("CREATE TRIGGER reject_repair BEFORE UPDATE ON repair_escrows WHEN NEW.hp_phase='APPLIED' "
                    + "BEGIN SELECT RAISE(ABORT,'fixture settlement failure'); END");
            var inventory = new Inventory(4);
            var preview = quote(before, inventory);
            assertEquals(QUARANTINED, owner.drain(preview.confirm()));
            assertEquals(1, inventory.quantity);
            assertEquals(75, read(before).state().tower().hp());
            assertEquals(PaymentPhase.RESERVED, get(repository.escrow(preview.operation())).orElseThrow().payment());
            statement.execute("DROP TRIGGER reject_repair");
            get(repository.closeAsync());
            repository = get(SqliteRepository.open(databasePath(), 32));
            assertEquals(Phase.RECONCILING, get(repository.operation(preview.operation())).orElseThrow().phase());
            assertEquals(HpPhase.NOT_APPLIED, get(repository.escrow(preview.operation())).orElseThrow().hpPhase());
            assertEquals(75, read(before).state().tower().hp());
        }
    }

    @Test void damageAndAttackCannotRaceAnAdmittedRepairAndCoolingInvalidatesOldQuotes() throws Exception {
        var before = placed(repository, Form.EXPANDED);
        var inventory = new Inventory(3);
        var preview = quote(before, inventory);
        var pending = preview.confirm();
        owner.run();
        owner.await();
        assertThrows(ExecutionException.class, () -> get(repository.recordRepairCooling(settings.revision(), before, time.get(), null)));
        assertThrows(ExecutionException.class, () -> get(repository.damageTower(settings.revision(), before.state().tower().id(),
                before.rowVersion(), before.state().tower().generation(), before.state().tower().deploymentRevision(), 10, 1_200, null)));
        preview.cancel();
        assertEquals(RESTORED, owner.drain(pending));
        assertEquals(3, inventory.quantity);
        var ready = read(before);
        var quote = quote(ready, new Inventory(3));
        var cooled = get(repository.recordRepairCooling(settings.revision(), ready, time.get(), null));
        assertEquals(1_200, cooled.state().tower().repairAfter());
        assertEquals(REJECTED, owner.drain(quote.confirm()));
        assertTrue(owner.drain(service.preview(settings, cooled, new Inventory(3), inventory.access())).isEmpty());
        assertEquals(75, cooled.state().tower().hp());

        time.set(1_300);
        var structures = new StructureLifecycle(repository, owner, time::get);
        try {
            var health = new TowerHealth(repository, catalog, owner, structures, time::get);
            var injured = owner.drain(health.damage(settings, cooled, new TowerHealth.Damage(10, 0),
                    row -> new TowerHealth.Admission(null), UUID.randomUUID(), row -> fail("Positive health remains deployed")));
            assertEquals(1_500, injured.settled().state().tower().repairAfter());
        } finally {
            structures.close();
        }
    }

    @Test void mismatchedContributorSessionFullOrExpandedZeroDoesNotAcquireAnEscrow() throws Exception {
        var before = placed(repository, Form.EXPANDED);
        var source = new Inventory(5);
        assertTrue(owner.drain(service.preview(settings, before, source, new Inventory(5).access())).isEmpty());
        assertTrue(source.released);
        var defeated = get(repository.damageTower(settings.revision(), before.state().tower().id(), before.rowVersion(),
                before.state().tower().generation(), before.state().tower().deploymentRevision(), 100, 0, null));
        var refused = new Inventory(5);
        assertTrue(owner.drain(service.preview(settings, defeated, refused, refused.access())).isEmpty());
        assertEquals(5, refused.quantity);
        assertTrue(get(repository.pendingOperations(null, 10)).isEmpty());
    }

    private RepairService.Preview quote(TowerSnapshot row, Inventory inventory) throws Exception {
        return owner.drain(service.preview(settings, row, inventory, inventory.access())).orElseThrow();
    }

    private final class Inventory implements RepairService.Inventory {
        final UUID actor;
        final UUID session;
        final CommitPermit access = new CommitPermit();
        final CommitPermit lease = new CommitPermit();
        int quantity;
        int before;
        int debits;
        int receipts;
        boolean released;
        boolean restoreAllowed = true;
        boolean requireSave;
        final Map<RepairPayment.SaveStage, String> saves = new EnumMap<>(RepairPayment.SaveStage.class);
        Runnable afterDebitWitness = () -> {};

        Inventory(int quantity) { this(quantity, UUID.randomUUID(), UUID.randomUUID()); }

        Inventory(int quantity, UUID actor, UUID session) {
            this.quantity = quantity;
            this.actor = actor;
            this.session = session;
        }

        RepairService.Access access() {
            return new RepairService.Access() {
                @Override public RepairService.Authorization authorize(TowerSnapshot observed, long now) {
                    owner.assertOwner();
                    return new RepairService.Authorization(actor, session, access);
                }

                @Override public void committed(Operation receipt) { receipts++; }
            };
        }

        @Override public String resource() { owner.assertOwner(); return RESOURCE; }

        @Override public int offered() { owner.assertOwner(); return quantity; }

        @Override public RepairPayment quote(int items) {
            owner.assertOwner();
            before = quantity;
            return new RepairPayment(actor, session, 0, RESOURCE, items, bytes(quantity), bytes(quantity - items), bytes(items));
        }

        @Override public boolean sourceMatches(RepairPayment payment) { owner.assertOwner(); return quantity == before; }

        @Override public CommitPermit slotPermit() { owner.assertOwner(); return lease; }

        @Override public boolean debit(RepairPayment payment) {
            owner.assertOwner();
            if (!sourceMatches(payment)) return false;
            quantity -= payment.items();
            debits++;
            return true;
        }

        @Override public boolean debitMatches(RepairPayment payment) {
            owner.assertOwner();
            return quantity == before - payment.items();
        }

        @Override public boolean restore(RepairPayment payment) {
            owner.assertOwner();
            if (!restoreAllowed) return false;
            if (debits == 0) return true;
            if (!debitMatches(payment)) return false;
            quantity = before;
            return true;
        }

        @Override public boolean requiresPlayerSave() { return requireSave; }

        @Override public CompletableFuture<Optional<String>> save(RepairPayment payment, RepairPayment.SaveStage stage) {
            owner.assertOwner();
            if (stage == RepairPayment.SaveStage.DEBIT) {
                assertTrue(debitMatches(payment));
                afterDebitWitness.run();
            } else {
                assertTrue(sourceMatches(payment));
            }
            return CompletableFuture.completedFuture(Optional.ofNullable(saves.get(stage)));
        }

        @Override public void release() { released = true; lease.revoke(); }

        private ResourceBytes bytes(int count) {
            return new ResourceBytes(count == 0 ? new byte[0] : new byte[]{(byte)count});
        }
    }
}
