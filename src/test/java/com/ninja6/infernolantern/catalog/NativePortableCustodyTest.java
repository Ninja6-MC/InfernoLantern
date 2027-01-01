package com.ninja6.infernolantern.catalog;

import com.ninja6.infernolantern.health.TowerHealth;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.prototype.PrototypeLedger.CleanupInspection;
import com.ninja6.infernolantern.recovery.PaperRecoveryPort.CoverageProof;
import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.NativePortableCustody.GroundLossPolicy;
import com.ninja6.infernolantern.repository.RepairPayment;
import com.ninja6.infernolantern.repository.RepairPayment.SaveEvidence;
import com.ninja6.infernolantern.repository.RepairPayment.SaveStage;
import com.ninja6.infernolantern.repository.RepositoryException;
import com.ninja6.infernolantern.repository.RepositoryException.NativeStartupHold;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.repository.StockRepairDeposit;
import com.ninja6.infernolantern.repository.SqliteTestConnections;
import com.ninja6.infernolantern.runtime.NativeCatalogRuntime;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.StructureLifecycle;
import com.ninja6.infernolantern.structure.StructureLifecycle.Policy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.ninja6.infernolantern.catalog.CatalogTestSupport.*;
import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class NativePortableCustodyTest {
    private static final ResourceBytes ACTIVE = new ResourceBytes(new byte[]{2});
    private static final ResourceBytes GROUND = new ResourceBytes(new byte[]{3});
    private static final ResourceBytes HELMET = new ResourceBytes(new byte[]{5});
    private static final Anchor ANCHOR = new Anchor(WORLD, 0, 0);
    private static final UUID SESSION = UUID.randomUUID();
    private static final String COMPENSATED = "Owner proved source and original structure restored; only owned effects compensated";
    private static final String VERIFIED_STRUCTURE = "Verified structure effects, not an atomic Minecraft save";
    private static final String REPAIR_BEFORE = "1".repeat(64);
    private static final String REPAIR_DEBIT = "2".repeat(64);
    private static final RepairPayment PAYMENT = new RepairPayment(ACTOR, SESSION, 8, "minecraft:iron_ingot", 1,
            new ResourceBytes(new byte[]{1, 1}), new ResourceBytes(new byte[]{1}), new ResourceBytes(new byte[]{1}));
    @TempDir Path directory;

    @Test
    void startupMatchesAllSettledInitialAwardSlotsAndPreservesPendingRegistrations() throws Exception {
        UUID other = UUID.randomUUID();
        var file = initialAwardCohort("initial-awards.db", other, 1);
        assertPreservedHold(file, checkpoint -> fail("A per-item witness cannot admit a cohort"));

        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var reopened = open(file, cohortWitness(observed, true));
        try {
            assertEquals(Set.of(ACTOR, other), observed.stream()
                    .map(NativePortableCustody.Checkpoint::holder).collect(java.util.stream.Collectors.toSet()));
            assertEquals(3, observed.size());
            assertEquals(Set.of(0, 1), observed.stream().filter(value -> ACTOR.equals(value.holder()))
                    .map(NativePortableCustody.Checkpoint::slot).collect(java.util.stream.Collectors.toSet()));
            var pending = get(reopened.campaignAward("later", ACTOR)).orElseThrow();
            assertEquals(AwardStatus.PENDING, pending.award().status());
            assertEquals(0, pending.delivered());
            assertNotNull(pending.nextTower());
            assertNull(pending.operation());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void startupHoldsCohortWhenOneSavedSlotCannotBeProved() throws Exception {
        var file = initialAwardCohort("missing-award-slot.db", UUID.randomUUID(), 1);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        assertPreservedHold(file, cohortWitness(observed, false));
        assertEquals(3, observed.size());
    }

    @Test
    void startupRejectsTwoIdentitiesInOnePlayerSlotBeforeWitnessing() throws Exception {
        var file = initialAwardCohort("duplicate-award-slot.db", UUID.randomUUID(), 0);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        assertPreservedHold(file, cohortWitness(observed, true));
        assertTrue(observed.isEmpty());
    }

    @Test
    void portableLocationWitnessReceivesTheDatabaseDigestAndCanResolveHistoricalSlotReuse() throws Exception {
        var file = initialAwardCohort("relocated-award-slot.db", UUID.randomUUID(), 0);
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        var witness = new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return fail("Expected one matched capture for the cohort");
            }
            @Override public boolean permitsRelocatedPortableAwards() { return true; }
            @Override public boolean hasAdditionalCustody() { return true; }
            @Override public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
                    Map<Cell, String> restored, List<CampaignDelivery> held, String databaseSha256) {
                assertEquals(digest, databaseSha256);
                assertEquals(3, checkpoints.size());
                assertEquals(2, checkpoints.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0).count());
                return true;
            }
        };
        var reopened = open(file, witness);
        try {
            assertTrue(reopened.resumedWorldCustody());
            reopened.holdResumedWorldCustody();
            assertThrows(ExecutionException.class, () -> get(reopened.catalog()));
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void confirmedAwardSurvivesHandoffWithoutClaimingItsHistoricalSlotAgain() throws Exception {
        var file = directory.resolve("confirmed-award-handoff.db");
        var created = open(file, checkpoint -> fail("Expected an empty native store"));
        CampaignDelivery delivery;
        try {
            delivery = deliver(created, register(created), true);
        } finally {
            get(created.closeAsync());
        }

        var receivedBy = UUID.randomUUID();
        var base = new Position(WORLD, 4, 70, 4, "north");
        var reopened = open(file, checkpoint -> {
            assertTrue(checkpoint.confirmedInitialAward());
            assertEquals(delivery.active(), checkpoint.item());
            return true;
        });
        try {
            var retry = get(reopened.recordCampaignAward("welcome", ACTOR, "test", 1,
                    get(reopened.catalog()).revision(), permit()));
            assertEquals(delivery.award(), retry.award().id());
            assertEquals(1, retry.delivered());
            assertNull(retry.nextTower());
            assertTrue(get(reopened.pendingCampaignRecovery(delivery.award())).isEmpty());
            assertEquals(List.of(delivery.tower()), get(reopened.awardTowerIds(delivery.award(), null, 2)));

            var placement = nativePlacementIntent(reopened, delivery.tower(), base, ACTIVE, receivedBy, 2);
            var duplicate = nativePlacementIntent(reopened, delivery.tower(), base, ACTIVE, ACTOR, 0);
            completeNativeStructure(reopened, placement);
            assertThrows(ExecutionException.class, () -> get(reopened.beginStructureIntent(duplicate, 1)));
            assertEquals(2, get(reopened.tower(delivery.tower())).orElseThrow().state().tower().generation());
        } finally {
            get(reopened.closeAsync());
        }

        var placed = open(file, checkpoint -> {
            assertFalse(checkpoint.confirmedInitialAward());
            assertEquals(receivedBy, checkpoint.holder());
            assertEquals(2, checkpoint.slot());
            assertNotNull(checkpoint.placed());
            return true;
        });
        get(placed.closeAsync());
    }

    @Test
    void confirmedAwardsCanShareHistoricalSlotsWhenTheWitnessDoesNotClaimThem() throws Exception {
        var file = initialAwardCohort("confirmed-awards-share-old-slot.db", UUID.randomUUID(), 0);
        var admitted = new AtomicInteger();
        var witness = new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return fail("Expected one matched cohort");
            }

            @Override public boolean requiresRecordedPortableSlot(NativePortableCustody.Checkpoint checkpoint) {
                return !checkpoint.confirmedInitialAward();
            }

            @Override public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
                    Map<Cell, String> restored, List<CampaignDelivery> held) {
                assertEquals(3, checkpoints.size());
                assertTrue(held.isEmpty());
                for (var checkpoint : checkpoints) assertTrue(checkpoint.confirmedInitialAward());
                admitted.set(checkpoints.size());
                return true;
            }
        };
        get(open(file, witness).closeAsync());
        assertEquals(3, admitted.get());
    }

    @Test
    void cohortCatalogRetiresAndReactivatesWithoutChangingTowerOrAwardCustody() throws Exception {
        var file = initialAwardCohort("cohort-catalog-retirement.db", UUID.randomUUID(), 1, "other");
        var checkpoints = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(checkpoints, true));
        Map<UUID, TowerSnapshot> towers = new LinkedHashMap<>();
        CampaignProgress pending;
        try (var catalog = cohortCatalog(repo)) {
            for (var checkpoint : checkpoints) {
                var row = checkpoint.tower();
                towers.put(row.state().tower().id(), row);
            }
            pending = get(repo.campaignAward("later", ACTOR)).orElseThrow();
            var published = get(catalog.reload(config(Map.of("other", variant())))).snapshot();
            assertEquals(VariantStatus.RETIRED, published.entries().get("test").status());
            assertEquals(VariantStatus.ACTIVE, published.entries().get("other").status());
            var held = get(repo.campaignAward("later", ACTOR)).orElseThrow();
            assertEquals(AwardStatus.PAUSED, held.award().status());
            assertEquals(pending.nextTower(), held.nextTower());
            assertEquals(pending.delivered(), held.delivered());
            assertNull(held.operation());
            assertEquals(towers.values().stream().filter(row -> row.state().tower().variantId().equals("test")).count(),
                    get(repo.campaignAward("welcome", ACTOR)).orElseThrow().delivered());
        } finally {
            get(repo.closeAsync());
        }

        var reopened = open(file, cohortWitness(new ArrayList<>(), true));
        try (var catalog = cohortCatalog(reopened)) {
            assertEquals(AwardStatus.PAUSED, get(reopened.campaignAward("later", ACTOR)).orElseThrow().award().status());
            var published = get(catalog.reload(config(Map.of("test", variant(), "other", variant())))).snapshot();
            assertEquals(VariantStatus.ACTIVE, published.entries().get("test").status());
            var resumed = get(reopened.campaignAward("later", ACTOR)).orElseThrow();
            assertEquals(AwardStatus.PENDING, resumed.award().status());
            assertEquals(pending.award().id(), resumed.award().id());
            assertEquals(pending.nextTower(), resumed.nextTower());
            assertEquals(pending.delivered(), resumed.delivered());
            assertNull(resumed.operation());
            for (var entry : towers.entrySet())
                assertEquals(entry.getValue(), get(reopened.tower(entry.getKey())).orElseThrow());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void cohortCatalogRejectsUnsafeOrRevokedPublicationAndJournalsEveryHpChange() throws Exception {
        UUID other = UUID.randomUUID();
        var file = initialAwardCohort("cohort-catalog-compatibility.db", other, 1, "other");
        var checkpoints = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(checkpoints, true));
        Map<UUID, TowerSnapshot> migrated = new LinkedHashMap<>();
        try (var catalog = cohortCatalog(repo)) {
            var active = config(Map.of("test", variant(), "other", variant()));
            var original = get(catalog.reload(active)).snapshot();
            var stored = get(repo.catalog());
            var pending = get(repo.campaignAward("later", ACTOR)).orElseThrow();

            var invalid = variant();
            invalid.put("maximum-hp", -1);
            assertInstanceOf(IllegalArgumentException.class, assertThrows(ExecutionException.class,
                    () -> get(catalog.reload(config(Map.of("other", invalid))))).getCause());
            var incompatible = variant();
            incompatible.put("player-switches", Map.of("light", false, "defence", true));
            assertInstanceOf(RepositoryException.Conflict.class, assertThrows(ExecutionException.class,
                    () -> get(catalog.reload(config(Map.of("other", incompatible))))).getCause());
            var revoked = permit();
            revoked.revoke();
            assertInstanceOf(RepositoryException.CommitRevoked.class, assertThrows(ExecutionException.class,
                    () -> get(catalog.reloadYaml("schema: 1\nvariants: {}\n", revoked))).getCause());
            assertEquals(stored, get(repo.catalog()));
            assertEquals(original, catalog.current().orElseThrow());
            assertEquals(pending, get(repo.campaignAward("later", ACTOR)).orElseThrow());
            for (var checkpoint : checkpoints) {
                var row = checkpoint.tower();
                assertEquals(row, get(repo.tower(row.state().tower().id())).orElseThrow());
            }

            var adjusted = variant();
            adjusted.put("maximum-hp", 200);
            var change = config(Map.of("test", adjusted, "other", variant()));
            var delivery = delivery(pending, 2);
            get(repo.beginCampaignDelivery(pending, delivery, stored.revision(), permit()));
            get(repo.completeCampaignDelivery(delivery, stored.revision(), permit()));
            assertInstanceOf(RepositoryException.Conflict.class, assertThrows(ExecutionException.class,
                    () -> get(catalog.reload(change))).getCause());
            assertEquals(stored, get(repo.catalog()));
            assertEquals(original, catalog.current().orElseThrow());
            var saved = get(repo.awaitingCampaignSave(pending.award().id())).orElseThrow();
            get(repo.acknowledgeSavedCampaignDelivery(new CampaignDelivery.SaveEvidence(saved, Coverage.MATCHED_COMPLETE,
                    "e".repeat(64), ACTOR, delivery.slot(), delivery.active()), permit()));
            var resumed = get(repo.campaignAward("later", ACTOR)).orElseThrow();
            assertEquals(1, resumed.delivered());

            get(catalog.reload(change));
            for (var checkpoint : checkpoints) {
                var prior = checkpoint.tower();
                var id = prior.state().tower().id();
                var updated = get(repo.tower(id)).orElseThrow();
                if (checkpoint.holder().equals(other)) {
                    assertEquals(prior, updated);
                } else {
                    var tower = updated.state().tower();
                    assertEquals(prior.rowVersion() + 1, updated.rowVersion());
                    assertEquals(200, tower.maximumHp());
                    assertEquals(prior.state().tower().hp(), tower.hp());
                    assertEquals(prior.state().tower().generation(), tower.generation());
                }
                migrated.put(id, updated);
            }
            assertEquals(resumed, get(repo.campaignAward("later", ACTOR)).orElseThrow());
            var added = get(repo.tower(delivery.tower())).orElseThrow();
            assertEquals(200, added.state().tower().maximumHp());
            migrated.put(delivery.tower(), added);
        } finally {
            get(repo.closeAsync());
        }

        checkpoints.clear();
        var reopened = open(file, cohortWitness(checkpoints, true));
        try {
            assertEquals(4, checkpoints.size());
            for (var checkpoint : checkpoints) {
                var row = checkpoint.tower();
                assertEquals(migrated.get(row.state().tower().id()), row);
            }
        } finally {
            get(reopened.closeAsync());
        }
    }

    private static CatalogService cohortCatalog(SqliteRepository repo) {
        return new CatalogService(repo, new Owner(), definition -> {}, snapshot -> CompletableFuture.completedFuture(null));
    }

    @Test
    void settledAwardCohortReopensAfterNativePlacementAndBreak() throws Exception {
        var file = initialAwardCohort("world-awards.db", UUID.randomUUID(), 1);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        try {
            var first = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            var second = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, first,
                    new Position(WORLD, 4, 70, 4, "north"), ACTIVE, ACTOR, 0));
            completeNativeStructure(repo, nativePlacementIntent(repo, second,
                    new Position(WORLD, 8, 70, 8, "north"), ACTIVE, ACTOR, 1));
            completeNativeStructure(repo, nativeBreakIntent(repo, second));
        } finally {
            get(repo.closeAsync());
        }

        observed.clear();
        var reopened = open(file, cohortWitness(observed, true));
        try {
            assertEquals(Set.of(Form.COMPACT, Form.GROUND, Form.PORTABLE), observed.stream()
                    .map(value -> value.tower().state().tower().form()).collect(java.util.stream.Collectors.toSet()));
            assertEquals(1, observed.stream().filter(value -> value.dropped() != null).count());
            assertEquals(1, observed.stream().filter(value -> value.placed() != null).count());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void interruptedCohortPickupRechecksAndKeepsOtherTowerReservations() throws Exception {
        var file = initialAwardCohort("interrupted-cohort-pickup.db", UUID.randomUUID(), 1);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        var base = new Position(WORLD, 4, 70, 4, "north");
        var kept = new Position(WORLD, 24, 70, 24, "north");
        var picker = UUID.randomUUID();
        Operation pending;
        TowerSnapshot retained;
        try {
            UUID source = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            UUID other = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, source, base, ACTIVE, ACTOR, 0));
            completeNativeStructure(repo, nativeBreakIntent(repo, source));
            completeNativeStructure(repo, nativePlacementIntent(repo, other, kept, ACTIVE, ACTOR, 1));
            retained = get(repo.tower(other)).orElseThrow();
            pending = get(repo.beginIntent(pickupIntent(repo, source, base, GROUND, picker, 4)));
        } finally {
            get(repo.closeAsync());
        }

        byte[] before = Files.readAllBytes(file);
        for (boolean release : List.of(false, true)) {
            var first = new AtomicReference<NativePortableCustody.Checkpoint>();
            var hold = new AtomicReference<SqliteRepository.HeldReservations>();
            var witness = new NativePortableCustody.Witness() {
                @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                    return fail("Expected complete cohort");
                }
                @Override public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
                        Map<Cell, String> terrain) {
                    assertEquals(3, checkpoints.size());
                    assertTrue(checkpoints.stream().anyMatch(value -> retained.equals(value.tower())));
                    var recovery = checkpoints.stream().filter(value -> value.interruptedPickup() != null)
                            .findFirst().orElseThrow();
                    assertEquals(pending, recovery.interruptedPickup().operation());
                    assertEquals(picker, recovery.interruptedPickup().destination().actor());
                    first.set(recovery);
                    return true;
                }
                @Override public boolean recheckInterruptedPickup(NativePortableCustody.Checkpoint checkpoint) {
                    assertSame(first.get(), checkpoint);
                    return release;
                }
            };
            if (!release) {
                var failure = assertThrows(ExecutionException.class,
                        () -> get(SqliteRepository.openNativePortable(file, 8, hold::set, witness)));
                assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                        assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
                try {
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, kept.x(), kept.y(), kept.z())));
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, base.x(), base.y(), base.z())));
                    assertArrayEquals(before, Files.readAllBytes(file));
                } finally {
                    get(hold.get().closeAsync());
                }
            } else {
                var recovered = open(file, witness);
                try {
                    assertTrue(recovered.resumedWorldCustody());
                    assertEquals(retained, get(recovered.tower(retained.state().tower().id())).orElseThrow());
                    var source = get(recovered.tower(pending.before().tower().id())).orElseThrow();
                    assertEquals(pending.before(), source.state());
                    assertTrue(source.mutationReady());
                    assertEquals(Phase.ROLLED_BACK, get(recovered.operation(pending.intent().id())).orElseThrow().phase());
                } finally {
                    get(recovered.closeAsync());
                }
            }
        }
        get(open(file, cohortWitness(new ArrayList<>(), true)).closeAsync());
    }

    @Test
    void unarmedCohortRepairRequiresTheSameSaveAndPreservesOtherReservations() throws Exception {
        var repairVariant = variant();
        repairVariant.put("repair", Map.of("resources", Map.of("minecraft:iron_ingot", 3), "cooling-ms", 0));
        var file = initialAwardCohort("interrupted-cohort-repair.db", UUID.randomUUID(), 1, "test", repairVariant);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        var base = new Position(WORLD, 4, 70, 4, "north");
        var kept = new Position(WORLD, 24, 70, 24, "north");
        var placer = UUID.randomUUID();
        Operation pending;
        TowerSnapshot retained;
        try {
            UUID repaired = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            UUID other = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, repaired, base, ACTIVE, placer, 0));
            completeNativeStructure(repo, nativePlacementIntent(repo, other, kept, ACTIVE, ACTOR, 1));
            retained = get(repo.tower(other)).orElseThrow();
            pending = beginRepair(repo, repaired);
        } finally {
            get(repo.closeAsync());
        }

        byte[] before = Files.readAllBytes(file);
        for (boolean finalSaveMatches : List.of(false, true)) {
            var first = new AtomicReference<NativePortableCustody.Checkpoint>();
            var hold = new AtomicReference<SqliteRepository.HeldReservations>();
            var rechecked = new AtomicBoolean();
            var witness = new NativePortableCustody.Witness() {
                @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                    return fail("Expected complete cohort");
                }
                @Override public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
                        Map<Cell, String> terrain) {
                    assertEquals(3, checkpoints.size());
                    assertTrue(checkpoints.stream().anyMatch(value -> retained.equals(value.tower())));
                    var recovery = checkpoints.stream().filter(value -> value.interruptedRepair() != null)
                            .findFirst().orElseThrow();
                    assertEquals(new NativePortableCustody.InterruptedRepair(pending, PAYMENT, REPAIR_BEFORE, null),
                            recovery.interruptedRepair());
                    assertEquals(placer, recovery.holder());
                    first.set(recovery);
                    return true;
                }
                @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) {
                    assertSame(first.get(), checkpoint);
                    assertTrue(rechecked.compareAndSet(false, true));
                    return finalSaveMatches;
                }
            };
            if (!finalSaveMatches) {
                var failure = assertThrows(ExecutionException.class,
                        () -> get(SqliteRepository.openNativePortable(file, 8, hold::set, witness)));
                assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                        assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
                try {
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, kept.x(), kept.y(), kept.z())));
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, base.x(), base.y(), base.z())));
                    assertArrayEquals(before, Files.readAllBytes(file));
                } finally {
                    get(hold.get().closeAsync());
                }
            } else {
                var recovered = open(file, witness);
                try {
                    assertTrue(recovered.resumedWorldCustody());
                    assertEquals(retained, get(recovered.tower(retained.state().tower().id())).orElseThrow());
                    var tower = get(recovered.tower(pending.intent().towerId())).orElseThrow();
                    assertEquals(pending.before(), tower.state());
                    assertTrue(tower.mutationReady());
                    var id = pending.intent().id();
                    assertEquals(Phase.ROLLED_BACK, get(recovered.operation(id)).orElseThrow().phase());
                    var escrow = get(recovered.escrow(id)).orElseThrow();
                    assertEquals(PaymentPhase.REFUNDED, escrow.payment());
                    assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
                } finally {
                    get(recovered.closeAsync());
                }
            }
            assertTrue(rechecked.get());
        }
        get(open(file, cohortWitness(new ArrayList<>(), true)).closeAsync());
    }

    @Test
    void mixedCohortRecoveryRechecksEveryOperationBeforeWritingAnyRollback() throws Exception {
        var repairVariant = variant();
        repairVariant.put("repair", Map.of("resources", Map.of("minecraft:iron_ingot", 3), "cooling-ms", 0));
        var file = initialAwardCohort("mixed-custody-recovery.db", UUID.randomUUID(), 1, "test", repairVariant);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        var dropped = new Position(WORLD, 4, 70, 4, "north");
        var placed = new Position(WORLD, 24, 70, 24, "north");
        var picker = UUID.randomUUID();
        Operation pickup;
        Operation repair;
        try {
            UUID source = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            UUID other = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, source, dropped, ACTIVE, ACTOR, 0));
            completeNativeStructure(repo, nativeBreakIntent(repo, source));
            completeNativeStructure(repo, nativePlacementIntent(repo, other, placed, ACTIVE, ACTOR, 1));
            pickup = get(repo.beginIntent(pickupIntent(repo, source, dropped, GROUND, picker, 4)));
            repair = beginRepair(repo, other);
        } finally {
            get(repo.closeAsync());
        }

        byte[] before = Files.readAllBytes(file);
        for (boolean finalGroupMatches : List.of(false, true)) {
            var initial = new ArrayList<NativePortableCustody.Checkpoint>();
            var hold = new AtomicReference<SqliteRepository.HeldReservations>();
            var checked = new HashSet<UUID>();
            var witness = new NativePortableCustody.Witness() {
                @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                    return fail("Expected complete cohort");
                }
                @Override public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
                        Map<Cell, String> terrain) {
                    assertEquals(3, checkpoints.size());
                    initial.addAll(checkpoints);
                    return true;
                }
                @Override public boolean recheckInterruptedPickup(NativePortableCustody.Checkpoint checkpoint) {
                    assertTrue(initial.stream().anyMatch(row -> row == checkpoint));
                    assertEquals(pickup, checkpoint.interruptedPickup().operation());
                    assertEquals(picker, checkpoint.interruptedPickup().destination().actor());
                    assertTrue(checked.add(pickup.intent().id()));
                    return checked.size() == 1 || finalGroupMatches;
                }
                @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) {
                    assertTrue(initial.stream().anyMatch(row -> row == checkpoint));
                    assertEquals(new NativePortableCustody.InterruptedRepair(repair, PAYMENT, REPAIR_BEFORE, null),
                            checkpoint.interruptedRepair());
                    assertTrue(checked.add(repair.intent().id()));
                    return checked.size() == 1 || finalGroupMatches;
                }
            };
            if (!finalGroupMatches) {
                var failure = assertThrows(ExecutionException.class,
                        () -> get(SqliteRepository.openNativePortable(file, 8, hold::set, witness)));
                assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                        assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
                try {
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, placed.x(), placed.y(), placed.z())));
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, dropped.x(), dropped.y(), dropped.z())));
                    assertArrayEquals(before, Files.readAllBytes(file));
                } finally {
                    get(hold.get().closeAsync());
                }
            } else {
                var recovered = open(file, witness);
                try {
                    assertTrue(recovered.resumedWorldCustody());
                    for (var operation : List.of(pickup, repair)) {
                        var tower = get(recovered.tower(operation.intent().towerId())).orElseThrow();
                        assertEquals(operation.before(), tower.state());
                        assertTrue(tower.mutationReady());
                        assertEquals(Phase.ROLLED_BACK,
                                get(recovered.operation(operation.intent().id())).orElseThrow().phase());
                    }
                    var escrow = get(recovered.escrow(repair.intent().id())).orElseThrow();
                    assertEquals(PaymentPhase.REFUNDED, escrow.payment());
                    assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
                } finally {
                    get(recovered.closeAsync());
                }
            }
            assertEquals(Set.of(pickup.intent().id(), repair.intent().id()), checked);
        }
        get(open(file, cohortWitness(new ArrayList<>(), true)).closeAsync());
    }

    @Test
    void detachedPlacementRequiresFreshArmAndReopensWithItsTerminalReceipt() throws Exception {
        var file = directory.resolve("detached-placement.db");
        var repo = open(file, checkpoint -> fail("Empty native database"));
        Operation completed;
        try {
            var delivery = award(repo, true);
            var position = new Position(WORLD, 4, 70, 4, "north");
            var intent = nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0);
            var pending = get(repo.beginDetachedPlacementIntent(intent, 1));
            assertEquals(Phase.INTENT, pending.phase());
            assertEquals(0, pending.rowVersion());
            assertThrows(ExecutionException.class, () -> get(repo.advanceOperation(intent.id(), 0,
                    Phase.INTENT, Phase.EFFECTS_APPLIED, "No effect authority")));
            assertEquals(pending, get(repo.operation(intent.id())).orElseThrow());
            var armed = get(repo.armDetachedPlacement(pending));
            assertEquals(1, armed.rowVersion());
            assertThrows(ExecutionException.class, () -> get(repo.armDetachedPlacement(pending)));
            var applied = get(repo.advanceOperation(intent.id(), armed.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Owner verified placement"));
            completed = get(repo.completeStructureOperation(intent.id(), applied.rowVersion(), 1,
                    "Verified structure effects, not an atomic Minecraft save", permit()));
            assertEquals(3, completed.rowVersion());
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, checkpoint -> {
            assertEquals(completed, checkpoint.placed().placement());
            return true;
        });
        get(reopened.closeAsync());
    }

    @Test
    void armedDetachedPlacementAndLegacyIntentStayHeld() throws Exception {
        for (boolean detached : List.of(false, true)) {
            var file = directory.resolve("pending-place-" + detached + ".db");
            var repo = open(file, checkpoint -> fail("Empty native database"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                var intent = nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0);
                if (detached) {
                    var pending = get(repo.beginDetachedPlacementIntent(intent, 1));
                    get(repo.armDetachedPlacement(pending));
                } else {
                    var pending = get(repo.beginStructureIntent(intent, 1));
                    assertThrows(ExecutionException.class, () -> get(repo.armDetachedPlacement(pending)));
                }
            } finally {
                get(repo.closeAsync());
            }
            assertPreservedHold(file, checkpoint -> fail("Unproved placement must stay held"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }
    }

    @Test
    void unarmedPlacementRecoveryMatchesGiftedSourceAndReleasesOnlyItsReservation() throws Exception {
        var file = initialAwardCohort("unarmed-place-cohort.db", UUID.randomUUID(), 1);
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        var target = new Position(WORLD, 4, 70, 4, "north");
        var occupied = new Position(WORLD, 24, 70, 24, "north");
        var holder = UUID.randomUUID();
        Operation pending;
        TowerSnapshot retained;
        try {
            UUID gifted = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            UUID other = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, other, occupied, ACTIVE, ACTOR, 1));
            retained = get(repo.tower(other)).orElseThrow();
            pending = get(repo.beginDetachedPlacementIntent(
                    nativePlacementIntent(repo, gifted, target, ACTIVE, holder, 3), 1));
        } finally {
            get(repo.closeAsync());
        }

        byte[] bytes = Files.readAllBytes(file);
        for (boolean proofMatches : List.of(false, true)) {
            var hold = new AtomicReference<SqliteRepository.HeldReservations>();
            var observedPlacement = new AtomicReference<NativePortableCustody.Checkpoint>();
            var witness = new NativePortableCustody.Witness() {
                @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                    return fail("Expected complete cohort");
                }
                @Override public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
                        Map<Cell, String> terrain) {
                    assertEquals(3, checkpoints.size());
                    assertTrue(checkpoints.stream().anyMatch(value -> retained.equals(value.tower())));
                    var row = checkpoints.stream().filter(value -> value.interruptedPlacement() != null)
                            .findFirst().orElseThrow();
                    assertEquals(pending, row.interruptedPlacement().placement());
                    assertEquals(holder, row.holder());
                    assertEquals(3, row.slot());
                    assertEquals(ACTIVE, row.item());
                    assertFalse(row.confirmedInitialAward());
                    observedPlacement.set(row);
                    return true;
                }
                @Override public boolean recheckInterruptedPlacement(NativePortableCustody.Checkpoint checkpoint) {
                    assertSame(observedPlacement.get(), checkpoint);
                    return proofMatches;
                }
            };
            if (!proofMatches) {
                var failed = assertThrows(ExecutionException.class,
                        () -> get(SqliteRepository.openNativePortable(file, 8, hold::set, witness)));
                assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                        assertInstanceOf(NativeStartupHold.class, failed.getCause()).reason());
                try {
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, occupied.x(), occupied.y(), occupied.z())));
                    assertTrue(hold.get().cells().contains(new Cell(WORLD, target.x(), target.y(), target.z())));
                    assertArrayEquals(bytes, Files.readAllBytes(file));
                } finally {
                    get(hold.get().closeAsync());
                }
                continue;
            }

            var recovered = open(file, witness);
            try {
                assertEquals(retained, get(recovered.tower(retained.state().tower().id())).orElseThrow());
                var tower = get(recovered.tower(pending.intent().towerId())).orElseThrow();
                assertEquals(pending.before(), tower.state());
                assertTrue(tower.mutationReady());
                assertEquals(Phase.ROLLED_BACK, get(recovered.operation(pending.intent().id())).orElseThrow().phase());
            } finally {
                get(recovered.closeAsync());
            }
        }
        observed.clear();
        var giftedAgain = open(file, cohortWitness(observed, true));
        try {
            var portable = observed.stream().filter(value -> pending.intent().towerId().equals(value.tower().state().tower().id()))
                    .findFirst().orElseThrow();
            assertTrue(portable.confirmedInitialAward());
            assertEquals(List.of(pending.intent().id()), portable.untouchedPlacements().stream()
                    .map(attempt -> attempt.intent().id()).toList());
            completeNativeStructure(giftedAgain, nativePlacementIntent(giftedAgain, pending.intent().towerId(),
                    target, ACTIVE, UUID.randomUUID(), 5));
        } finally {
            get(giftedAgain.closeAsync());
        }
        get(open(file, cohortWitness(new ArrayList<>(), true)).closeAsync());
    }

    @Test
    void reusedCohortCellUsesTheLatestCommittedTerrainRestoration() throws Exception {
        var file = initialAwardCohort("reused-award-cell.db", UUID.randomUUID(), 1);
        var position = recordSharedTerrainHistory(file);
        var cell = new Cell(position.world(), position.x(), position.y(), position.z());
        var terrain = new AtomicReference<Map<Cell, String>>();
        var reopened = open(file, cohortWitness(new ArrayList<>(), true, terrain));
        try {
            assertEquals(Map.of(cell, "minecraft:cave_air"), terrain.get());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void completedCompensationSuppliesTheLaterRestorationWithoutRetainingItsReservation() throws Exception {
        var file = initialAwardCohort("compensated-award-cell.db", UUID.randomUUID(), 1);
        var position = recordSharedTerrainHistory(file);
        var cell = new Cell(position.world(), position.x(), position.y(), position.z());
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        try {
            var portable = observed.stream().filter(value -> value.tower().state().tower().form() == Form.PORTABLE)
                    .findFirst().orElseThrow();
            UUID id = portable.tower().state().tower().id();
            var pending = nativePlacementIntent(repo, id, position, ACTIVE, portable.holder(), portable.slot(),
                    "minecraft:void_air");
            var admitted = get(repo.beginStructureIntent(pending, 1));
            var applied = get(repo.advanceOperation(pending.id(), admitted.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Effect verified"));
            var reconciling = get(repo.advanceOperation(pending.id(), applied.rowVersion(), Phase.EFFECTS_APPLIED,
                    Phase.RECONCILING, "Compensating"));
            get(repo.resolveRollback(pending.id(), reconciling.rowVersion(), COMPENSATED));
            assertTrue(get(repo.structureCells(id)).isEmpty());
            assertEquals(Form.PORTABLE, get(repo.tower(id)).orElseThrow().state().tower().form());
        } finally {
            get(repo.closeAsync());
        }

        var terrain = new AtomicReference<Map<Cell, String>>();
        var reopened = open(file, cohortWitness(new ArrayList<>(), true, terrain));
        try {
            assertEquals(Map.of(cell, "minecraft:void_air"), terrain.get());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void conflictingLegacyRestorationsHoldBeforeCallingTheWitness() throws Exception {
        var file = initialAwardCohort("legacy-reused-award-cell.db", UUID.randomUUID(), 1);
        recordSharedTerrainHistory(file);
        try (var database = SqliteTestConnections.open(file); var statement = database.createStatement()) {
            assertEquals(2, statement.executeUpdate("""
                    UPDATE operations SET evidence=substr(evidence,instr(evidence,char(10))+1)
                    WHERE evidence GLOB 'native-terrain-v1:*'
                    """));
        }
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        assertPreservedHold(file, cohortWitness(observed, true));
        assertTrue(observed.isEmpty());
    }

    private Position recordSharedTerrainHistory(Path file) throws Exception {
        var observed = new ArrayList<NativePortableCustody.Checkpoint>();
        var repo = open(file, cohortWitness(observed, true));
        var position = new Position(WORLD, 4, 70, 4, "north");
        try {
            var first = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 0)
                    .findFirst().orElseThrow().tower().state().tower().id();
            var second = observed.stream().filter(value -> ACTOR.equals(value.holder()) && value.slot() == 1)
                    .findFirst().orElseThrow().tower().state().tower().id();
            completeNativeStructure(repo, nativePlacementIntent(repo, first, position, ACTIVE, ACTOR, 0));
            completeNativeStructure(repo, nativeBreakIntent(repo, first));
            completeNativeStructure(repo, nativePlacementIntent(repo, second, position, ACTIVE, ACTOR, 1, "minecraft:cave_air"));
            var breaking = nativeBreakIntent(repo, second);
            var admitted = get(repo.beginStructureIntent(breaking, 1));
            var applied = get(repo.advanceOperation(breaking.id(), admitted.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Effect verified"));
            var denied = permit();
            denied.revoke();
            assertThrows(ExecutionException.class,
                    () -> get(repo.completeStructureOperation(breaking.id(), applied.rowVersion(), 1, VERIFIED_STRUCTURE, denied)));
            assertEquals(applied, get(repo.operation(breaking.id())).orElseThrow());
            get(repo.completeStructureOperation(breaking.id(), applied.rowVersion(), 1, VERIFIED_STRUCTURE, permit()));
        } finally {
            get(repo.closeAsync());
        }
        return position;
    }

    @Test
    void heldPrecommitAwardCanReturnOnlyItsProvedEmptyIdentityForRetry() throws Exception {
        var file = directory.resolve("empty-award-restart.db");
        var created = open(file, checkpoint -> fail("Expected an empty native store"));
        CampaignDelivery proof;
        try {
            var progress = register(created);
            proof = delivery(progress, 0);
            get(created.beginCampaignDelivery(progress, proof, 1, permit()));
        } finally {
            get(created.closeAsync());
        }

        var resumed = open(file, heldAwardWitness(proof));
        try {
            var expected = get(resumed.pendingCampaignRecovery(proof.award())).orElseThrow();
            assertEquals(Phase.INTENT, expected.phase());
            var empty = new CampaignDelivery.RecoveryEvidence(expected, "a".repeat(64), new ResourceBytes(new byte[0]));
            var revoked = permit();
            revoked.revoke();
            assertThrows(ExecutionException.class, () -> get(resumed.recoverEmptyCampaignDelivery(empty, revoked)));
            assertEquals(expected, get(resumed.pendingCampaignRecovery(proof.award())).orElseThrow());
            var result = get(resumed.recoverEmptyCampaignDelivery(empty, permit()));
            assertEquals(0, result.delivered());
            assertEquals(proof.tower(), result.nextTower());
            assertNull(result.operation());
            assertEquals(Form.LOST, get(resumed.tower(proof.tower())).orElseThrow().state().tower().form());
        } finally {
            get(resumed.closeAsync());
        }
        var next = open(file, checkpoint -> fail("Proved empty award must remain dormant"));
        try {
            var pending = get(next.campaignAward(proof.award())).orElseThrow();
            var retried = deliver(next, pending, true);
            assertEquals(proof.tower(), retried.tower());
            assertNotEquals(proof.operation(), retried.operation());
        } finally {
            get(next.closeAsync());
        }
    }

    @Test
    void interruptedStageCommitsOnlyItsExactReceiptAndReopensAfterAcknowledgment() throws Exception {
        var file = directory.resolve("staged-award-restart.db");
        var created = open(file, checkpoint -> fail("Expected an empty native store"));
        CampaignDelivery proof;
        try {
            var progress = register(created);
            proof = delivery(progress, 2);
            get(created.beginCampaignDelivery(progress, proof, 1, permit()));
            get(created.advanceOperation(proof.operation(), 0, Phase.INTENT, Phase.RECONCILING,
                    "Inventory evidence uncertain; no replay or replacement"));
        } finally {
            get(created.closeAsync());
        }

        var resumed = open(file, heldAwardWitness(proof));
        try {
            var expected = get(resumed.pendingCampaignRecovery(proof.award())).orElseThrow();
            assertEquals(Phase.RECONCILING, expected.phase());
            var wrong = new CampaignDelivery.RecoveryEvidence(expected, "b".repeat(64), proof.active());
            assertThrows(ExecutionException.class, () -> get(resumed.recoverStagedCampaignDelivery(wrong, 1, permit())));
            var staged = new CampaignDelivery.RecoveryEvidence(expected, "b".repeat(64), proof.staged());
            var awaiting = get(resumed.recoverStagedCampaignDelivery(staged, 1, permit()));
            assertEquals(proof, awaiting.delivery());
            assertEquals(0, get(resumed.campaignAward(proof.award())).orElseThrow().delivered());
            assertThrows(ExecutionException.class, () -> get(resumed.recoverStagedCampaignDelivery(staged, 1, permit())));
        } finally {
            get(resumed.closeAsync());
        }
        var committed = open(file, heldAwardWitness(proof));
        try {
            var expected = get(committed.pendingCampaignRecovery(proof.award())).orElseThrow();
            assertEquals(Phase.COMPLETE, expected.phase());
            var empty = new CampaignDelivery.RecoveryEvidence(expected, "c".repeat(64), new ResourceBytes(new byte[0]));
            assertThrows(ExecutionException.class, () -> get(committed.recoverEmptyCampaignDelivery(empty, permit())));
            assertEquals(expected, get(committed.pendingCampaignRecovery(proof.award())).orElseThrow());
            var saved = new CampaignDelivery.SaveEvidence(expected.awaitingSave(), Coverage.MATCHED_COMPLETE,
                    "d".repeat(64), ACTOR, proof.slot(), proof.active());
            var receipt = get(committed.acknowledgeSavedCampaignDelivery(saved, permit()));
            assertEquals(AwardStatus.DELIVERED, receipt.award().status());
            assertEquals(1, receipt.delivered());
            assertTrue(get(committed.pendingCampaignRecovery(proof.award())).isEmpty());
            assertEquals(java.util.List.of(proof.tower()), get(committed.awardTowerIds(proof.award(), null, 2)));
        } finally {
            get(committed.closeAsync());
        }
        var observed = new AtomicReference<NativePortableCustody.Checkpoint>();
        var settled = open(file, checkpoint -> { observed.set(checkpoint); return true; });
        try {
            assertEquals(proof.tower(), observed.get().tower().state().tower().id());
            assertTrue(observed.get().confirmedInitialAward());
        } finally {
            get(settled.closeAsync());
        }
    }

    private static NativePortableCustody.Witness heldAwardWitness(CampaignDelivery expected) {
        return new NativePortableCustody.Witness() {
            @Override
            public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return fail("Held award cannot be projected as settled inventory");
            }

            @Override
            public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
                    Map<Cell, String> restoredTerrain, List<CampaignDelivery> heldDeliveries) {
                assertTrue(checkpoints.isEmpty());
                assertTrue(restoredTerrain.isEmpty());
                assertEquals(List.of(expected), heldDeliveries);
                return true;
            }
        };
    }

    private Path initialAwardCohort(String name, UUID other, int secondSlot) throws Exception {
        return initialAwardCohort(name, other, secondSlot, "test");
    }

    private Path initialAwardCohort(String name, UUID other, int secondSlot, String otherVariant) throws Exception {
        return initialAwardCohort(name, other, secondSlot, otherVariant, variant());
    }

    private Path initialAwardCohort(String name, UUID other, int secondSlot, String otherVariant,
            Map<String, Object> firstVariant) throws Exception {
        var file = directory.resolve(name);
        var nativeStore = open(file, checkpoint -> fail("Expected empty native storage"));
        get(nativeStore.closeAsync());
        int nativeApplication;
        try (var database = SqliteTestConnections.open(file);
             var statement = database.createStatement();
             var row = statement.executeQuery("PRAGMA application_id")) {
            assertTrue(row.next());
            nativeApplication = row.getInt(1);
        }

        var synthetic = directory.resolve(name + ".fixture");
        var repo = get(SqliteRepository.open(synthetic, 8));
        try {
            var variants = new LinkedHashMap<String, Map<String, Object>>();
            variants.put("test", firstVariant);
            variants.putIfAbsent(otherVariant, variant());
            var candidate = CatalogConfig.parse(config(variants));
            var definitions = new LinkedHashMap<String, Document>();
            candidate.variants().forEach((id, definition) -> definitions.put(id, CatalogCodec.definition(definition)));
            long revision = get(repo.publishCatalog(get(repo.catalog()), CatalogCodec.candidate(candidate),
                    definitions, Set.of())).revision();
            var pair = get(repo.recordCampaignAward("welcome", ACTOR, "test", 2, revision, permit()));
            deliver(repo, pair, true, 0);
            deliver(repo, get(repo.campaignAward(pair.award().id())).orElseThrow(), true, secondSlot);
            deliver(repo, get(repo.recordCampaignAward("welcome", other, otherVariant, 1, revision, permit())), true, 0);
            cancel(repo, get(repo.recordCampaignAward("later", ACTOR, "test", 2, revision, permit())));
        } finally {
            get(repo.closeAsync());
        }
        try (var database = SqliteTestConnections.open(synthetic); var statement = database.createStatement()) {
            statement.execute("PRAGMA application_id=" + nativeApplication);
        }
        Files.copy(synthetic, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return file;
    }

    private static NativePortableCustody.Witness cohortWitness(List<NativePortableCustody.Checkpoint> observed,
            boolean matched) {
        return cohortWitness(observed, matched, new AtomicReference<>());
    }

    private static NativePortableCustody.Witness cohortWitness(List<NativePortableCustody.Checkpoint> observed,
            boolean matched, AtomicReference<Map<Cell, String>> terrain) {
        return new NativePortableCustody.Witness() {
            @Override
            public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return fail("Expected a single cohort witness");
            }

            @Override
            public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
                    Map<Cell, String> restoredTerrain) {
                observed.addAll(checkpoints);
                terrain.set(restoredTerrain);
                return matched;
            }
        };
    }

    @Test
    void nativeSwitchesAndExactLightReceiptsSurviveRestartAndRetirement() throws Exception {
        var file = directory.resolve("capabilities.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        UUID towerId;
        Operation expanded;
        var created = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            towerId = awardForRepair(created, 1).tower();
            completeNativeStructure(created, nativePlacementIntent(created, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(created, towerId, false, true);
            expanded = completeNativeStructure(created, expandedIntent(created, towerId, "EXPAND", false));
            var row = get(created.tower(towerId)).orElseThrow();
            var forged = lightIntent(row, row.state().components().getFirst(), "minecraft:light[level=15,waterlogged=false]");
            assertThrows(ExecutionException.class, () -> get(created.beginCatalogIntent(forged, 1)));
        } finally {
            get(created.closeAsync());
        }

        State expected = expanded.intent().after();
        for (int bits = 0; bits < 4; bits++) {
            boolean light = (bits & 1) != 0;
            boolean defence = (bits & 2) != 0;
            var observed = new CompletableFuture<NativePortableCustody.Checkpoint>();
            var repo = open(file, observed::complete);
            try {
                var saved = get(observed);
                assertEquals(expected, saved.tower().state());
                assertEquals(expanded, saved.placed().current());
                var row = get(repo.saveSwitches(1, towerId, saved.tower().rowVersion(),
                        expected.tower().deploymentRevision(), light, defence));
                assertEquals(light, row.state().tower().light());
                assertEquals(defence, row.state().tower().defence());
                var cell = LightReconciler.lightCell(row, CatalogConfig.parse(config()).variants().get("test").geometry());
                String target = light ? "minecraft:light[level=15,waterlogged=false]" : cell.originalState();
                if (!target.equals(cell.expectedState())) {
                    var intent = lightIntent(row, cell, target);
                    var begun = get(repo.beginCatalogIntent(intent, 1));
                    var applied = get(repo.advanceOperation(intent.id(), begun.rowVersion(), Phase.INTENT,
                            Phase.EFFECTS_APPLIED, "Owner verified the fixture light"));
                    get(repo.completeCatalogOperation(intent.id(), applied.rowVersion(), 1, LightReconciler.COMPLETE_EVIDENCE));
                }
                expected = get(repo.tower(towerId)).orElseThrow().state();
            } finally {
                get(repo.closeAsync());
            }
        }

        var retired = open(file, checkpoint -> true);
        try {
            var catalog = new CatalogService(retired, new Owner(), definition -> {},
                    snapshot -> CompletableFuture.completedFuture(null));
            get(catalog.resumeNativeYaml("schema: 1\nvariants: {}\n", permit()));
            var entry = catalog.current().orElseThrow().entries().get("test");
            assertEquals(VariantStatus.RETIRED, entry.status());
            assertEquals(expected, get(retired.tower(towerId)).orElseThrow().state());
        } finally {
            get(retired.closeAsync());
        }
        var finalCheckpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var restarted = open(file, finalCheckpoint::complete);
        try {
            assertEquals(expected, get(finalCheckpoint).tower().state());
        } finally {
            get(restarted.closeAsync());
        }
    }

    @Test void nativeDamageMaximumChangesAndDefeatSurviveSeparateRestarts() throws Exception {
        var file = directory.resolve("health.db");
        UUID towerId;
        TowerSnapshot defeated;
        var repo = open(file, checkpoint -> fail("Empty store"));
        try (var catalog = new CatalogService(repo, new Owner(), definition -> {},
                snapshot -> CompletableFuture.completedFuture(null))) {
            towerId = expandAwardForRecovery(repo);
            var expanded = get(repo.tower(towerId)).orElseThrow();
            var injured = get(repo.damageTower(1, towerId, expanded.rowVersion(), 2, 2, 1, 700, permit()));
            for (int hit = 0; hit < 900; hit++) {
                injured = get(repo.damageTower(1, towerId, injured.rowVersion(), 2, 2, 1.0 / 1024, 700, permit()));
            }
            assertEquals(2 - 900.0 / 1024, injured.state().tower().hp());
            assertEquals(expanded.rowVersion() + 901, injured.rowVersion());
            assertEquals(ACTOR, injured.state().tower().controller());
            assertEquals(0, injured.state().tower().expandAfter());
            assertEquals(700, injured.state().tower().repairAfter());

            var settings = variant();
            settings.put("expansion-hp-percent", 1);
            settings.put("repair", Map.of("resources", Map.of("minecraft:iron_ingot", 3), "cooling-ms", 0));
            settings.put("maximum-hp", 1);
            get(catalog.reload(config(Map.of("test", settings))));
            var clamped = get(repo.tower(towerId)).orElseThrow();
            assertEquals(1, clamped.state().tower().hp());
            assertEquals(1, clamped.state().tower().maximumHp());
            settings.put("maximum-hp", 200);
            var raisedCatalog = get(catalog.reload(config(Map.of("test", settings)))).snapshot();
            var raised = get(repo.tower(towerId)).orElseThrow();
            assertEquals(1, raised.state().tower().hp());
            assertEquals(200, raised.state().tower().maximumHp());
            assertEquals(injured.state().components(), raised.state().components());
            assertEquals(700, raised.state().tower().repairAfter());

            var light = LightReconciler.lightCell(raised, raisedCatalog.entries().get("test").definition().geometry());
            var illuminate = lightIntent(raised, light, "minecraft:light[level=15,waterlogged=false]");
            var admitted = get(repo.beginCatalogIntent(illuminate, raisedCatalog.revision()));
            settings.put("maximum-hp", 300);
            assertThrows(ExecutionException.class, () -> get(catalog.reload(config(Map.of("test", settings)))));
            var applied = get(repo.advanceOperation(illuminate.id(), admitted.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Owner verified the fixture light"));
            get(repo.completeCatalogOperation(illuminate.id(), applied.rowVersion(), raisedCatalog.revision(),
                    LightReconciler.COMPLETE_EVIDENCE));
            var lit = get(repo.tower(towerId)).orElseThrow();
            var tower = lit.state().tower();
            defeated = get(repo.damageTower(raisedCatalog.revision(), towerId, lit.rowVersion(), tower.generation(),
                    tower.deploymentRevision(), 1, 800, permit()));
            assertEquals(0, defeated.state().tower().hp());
            assertEquals(Form.EXPANDED, defeated.state().tower().form());
            assertEquals(ACTOR, defeated.state().tower().controller());
            assertEquals(800, defeated.state().tower().repairAfter());
        } finally {
            get(repo.closeAsync());
        }

        try (var reader = SqliteTestConnections.open(file); var sql = reader.createStatement();
             var rows = sql.executeQuery("SELECT row_version FROM operations WHERE kind='catalog-damage' ORDER BY expected_version")) {
            assertTrue(rows.next());
            assertEquals(900, rows.getLong(1));
            assertTrue(rows.next());
            assertEquals(0, rows.getLong(1));
            assertFalse(rows.next());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var resumed = open(file, checkpoint::complete);
        State compact;
        try {
            assertEquals(defeated, get(checkpoint).tower());
            var exit = completeNativeStructure(resumed, expandedIntent(resumed, towerId, "DEFEAT", false));
            compact = exit.intent().after();
            assertEquals(Form.COMPACT, compact.tower().form());
            assertEquals(0, compact.tower().hp());
            assertNull(compact.tower().controller());
            assertEquals(60_100, compact.tower().expandAfter());
            assertEquals(800, compact.tower().repairAfter());
            assertEquals(2, compact.components().size());
            assertTrue(compact.tower().light());
            assertTrue(compact.tower().defence());
        } finally {
            get(resumed.closeAsync());
        }

        var compactCheckpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var picked = open(file, compactCheckpoint::complete);
        try {
            assertEquals(compact, get(compactCheckpoint).tower().state());
            var position = compact.tower().position();
            completeNativeStructure(picked, nativeBreakIntent(picked, towerId));
            pickUp(picked, towerId, position, GROUND, 4);
            var portable = get(picked.tower(towerId)).orElseThrow().state().tower();
            assertEquals(Form.PORTABLE, portable.form());
            assertEquals(60_100, portable.expandAfter());
            assertEquals(800, portable.repairAfter());
            assertEquals(0, portable.hp());
        } finally {
            get(picked.closeAsync());
        }
    }

    @Test void nativeFlowingClearanceAndRecapturedLightBaselineSurviveReopen() throws Exception {
        var file = directory.resolve("ambient-light.db");
        UUID towerId;
        State expected;
        var repo = open(file, checkpoint -> fail("Empty store"));
        try {
            towerId = awardForRepair(repo, 1).tower();
            var position = new Position(WORLD, 4, 70, 4, "NORTH");
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false, 1,
                    "minecraft:water[level=4]"));
            var row = get(repo.tower(towerId)).orElseThrow();
            var cell = LightReconciler.lightCell(row, CatalogConfig.parse(config()).variants().get("test").geometry());
            assertEquals("minecraft:water[level=4]", cell.originalState());
            var next = new Component(cell.id(), cell.kind(), cell.world(), cell.x(), cell.y(), cell.z(),
                    "minecraft:air", "minecraft:light[level=15,waterlogged=false]", null, null);
            var components = row.state().components().stream().map(c -> c.equals(cell) ? next : c).toList();
            expected = new State(row.state().tower(), null, components);
            var tower = row.state().tower();
            var legacyForgery = new Intent(UUID.randomUUID(), towerId, row.rowVersion(), tower.generation(),
                    tower.deploymentRevision(), LightReconciler.KIND, expected, LightReconciler.CAPTURE);
            assertThrows(ExecutionException.class, () -> get(repo.beginCatalogIntent(legacyForgery, 1)));

            var capture = new Intent(UUID.randomUUID(), towerId, row.rowVersion(), tower.generation(),
                    tower.deploymentRevision(), LightReconciler.KIND, expected, LightReconciler.capture(cell, next));
            var begun = get(repo.beginCatalogIntent(capture, 1));
            var applied = get(repo.advanceOperation(capture.id(), begun.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Owner verified the fixture light"));
            get(repo.completeCatalogOperation(capture.id(), applied.rowVersion(), 1, LightReconciler.COMPLETE_EVIDENCE));
        } finally {
            get(repo.closeAsync());
        }
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var opened = open(file, checkpoint::complete);
        try {
            assertEquals(expected, get(checkpoint).tower().state());
        } finally {
            get(opened.closeAsync());
        }
    }

    private static Intent lightIntent(TowerSnapshot row, Component cell, String target) {
        var tower = row.state().tower();
        var replacement = new Component(cell.id(), cell.kind(), cell.world(), cell.x(), cell.y(), cell.z(),
                cell.originalState(), target, null, null);
        var components = row.state().components().stream().map(c -> c.equals(cell) ? replacement : c).toList();
        return new Intent(UUID.randomUUID(), tower.id(), row.rowVersion(), tower.generation(), tower.deploymentRevision(),
                LightReconciler.KIND, new State(tower, null, components), LightReconciler.CAPTURE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settledExpandedHistoryMatchesAfterEveryReopen(boolean adminRecovery) throws Exception {
        var file = directory.resolve("lanterns.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        UUID towerId;
        Operation placement, expanded;
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            towerId = awardForRepair(repo, 1).tower();
            placement = completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            expanded = completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false));
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(placement, saved.placed().placement());
            assertEquals(expanded, saved.placed().current());
            assertEquals(expanded.intent().after(), saved.tower().state());
            assertEquals(3, get(reopened.structureCells(towerId)).size());
            var exit = completeNativeStructure(reopened,
                    expandedIntent(reopened, towerId, adminRecovery ? "ADMIN_RECOVER" : "COMPACT", false));
            assertEquals(60_100, exit.intent().after().tower().expandAfter());
            assertNull(exit.intent().after().tower().controller());
            assertEquals(3, exit.intent().after().tower().hp());
        } finally {
            get(reopened.closeAsync());
        }

        var afterExit = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var exited = open(file, afterExit::complete);
        try {
            var saved = get(afterExit);
            assertEquals(2, saved.expandedHistory().size());
            if (adminRecovery) {
                assertNull(saved.placed());
                assertEquals(expanded, saved.dropped().placement().current());
                assertEquals(STRUCTURE_EXIT_RECOVER, saved.dropped().breaking().intent().kind());
                assertEquals(0, get(exited.structureCells(towerId)).size());
            } else {
                assertEquals(STRUCTURE_EXIT_COMPACT, saved.placed().current().intent().kind());
                assertNull(saved.dropped());
                assertEquals(1, get(exited.structureCells(towerId)).size());
                completeNativeStructure(exited, nativeBreakIntent(exited, towerId));
            }
            pickUp(exited, towerId, position, GROUND, 4);
        } finally {
            get(exited.closeAsync());
        }
        var portable = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var retrieved = open(file, portable::complete);
        try {
            var saved = get(portable);
            assertTrue(retrieved.resumedWorldCustody());
            assertTrue(saved.retrieved());
            assertEquals(4, saved.slot());
            assertEquals(4, saved.tower().state().tower().generation());
            assertEquals(60_100, saved.tower().state().tower().expandAfter());
            assertEquals(towerId, saved.tower().state().tower().id());
        } finally {
            get(retrieved.closeAsync());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedBlastCompensationThenGroundCustodySurvivesCleanRestart(boolean expanded) throws Exception {
        var file = directory.resolve("blast.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        UUID towerId;
        Operation blast;
        var repo = open(file, checkpoint -> fail("Empty store"));
        try {
            towerId = awardForRepair(repo, 1, 500).tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            if (expanded) completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false));
            var before = get(repo.tower(towerId)).orElseThrow();
            var rolled = nativeBlastIntent(repo, before);
            var admitted = get(repo.beginStructureIntent(rolled, 1));
            var reconciling = get(repo.advanceOperation(rolled.id(), admitted.rowVersion(), Phase.INTENT,
                    Phase.RECONCILING, "Exact original structure restored"));
            get(repo.resolveRollback(rolled.id(), reconciling.rowVersion(), COMPENSATED));
            var restored = get(repo.tower(towerId)).orElseThrow();
            assertEquals(before.state(), restored.state());
            blast = completeNativeStructure(repo, nativeBlastIntent(repo, restored));
            assertEquals(1, blast.intent().after().tower().hp());
            assertEquals(expanded ? 60_100 : 0, blast.intent().after().tower().expandAfter());
            assertEquals(1_500, blast.intent().after().tower().repairAfter());
            assertNull(blast.intent().after().tower().controller());
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(blast, saved.dropped().breaking());
            assertNull(saved.placed());
            assertTrue(get(reopened.structureCells(towerId)).isEmpty());
            pickUp(reopened, towerId, position, GROUND, 4);
        } finally {
            get(reopened.closeAsync());
        }

        var portable = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var retrieved = open(file, portable::complete);
        try {
            var saved = get(portable);
            assertTrue(saved.retrieved());
            assertEquals(blast, saved.cycles().getFirst().breaking());
            assertEquals(1, saved.tower().state().tower().hp());
            assertEquals(towerId, saved.tower().state().tower().id());
        } finally {
            get(retrieved.closeAsync());
        }
    }

    @Test
    void laterBlastCanConsumeTheExactDropAfterMaximumHpMigrationWithoutAnotherTower() throws Exception {
        var file = directory.resolve("chained-blast.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        var owner = new Owner();
        var repo = open(file, checkpoint -> fail("Empty store"));
        try (var items = new ItemLifecycle(repo, owner);
             var catalog = new CatalogService(repo, owner, definition -> {}, snapshot -> CompletableFuture.completedFuture(null))) {
            var delivered = awardForRepair(repo, 1, 500);
            UUID towerId = delivered.tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            completeNativeStructure(repo, nativeBlastIntent(repo, get(repo.tower(towerId)).orElseThrow()));
            var original = get(repo.groundDamage(towerId)).orElseThrow();
            assertEquals(GroundLossPolicy.NATIVE_BLAST, original.policy());
            var settings = variant();
            settings.put("expansion-hp-percent", 1);
            settings.put("repair", Map.of("resources", Map.of("minecraft:iron_ingot", 3), "cooling-ms", 500));
            settings.put("maximum-hp", 0.5);
            owner.drain(catalog.reload(config(Map.of("test", settings))));
            var clamped = get(repo.groundDamage(towerId)).orElseThrow();
            assertEquals(original.tower().state().ground(), clamped.tower().state().ground());
            assertEquals(0.5, clamped.tower().state().tower().hp());

            settings.put("maximum-hp", 200);
            var publication = owner.drain(catalog.reload(config(Map.of("test", settings)))).snapshot();
            var custody = get(repo.groundDamage(towerId)).orElseThrow();
            assertEquals(GroundLossPolicy.NATIVE_BLAST, custody.policy());
            var ground = custody.tower().state();
            assertEquals(original.tower().state().ground(), ground.ground());
            assertEquals(0.5, ground.tower().hp());
            assertEquals(200, ground.tower().maximumHp());
            assertEquals(original.tower().rowVersion() + 2, custody.tower().rowVersion());
            var present = new AtomicBoolean(true);
            var loss = lossRequest(ground.tower(), ground.ground().entity(), anchor(position), "damage-ENTITY_EXPLOSION");
            var effects = new ItemLifecycle.Effects() {
                @Override
                public boolean apply(ItemLifecycle.Claim claim) {
                    return present.compareAndSet(true, false);
                }

                @Override
                public boolean verify(ItemLifecycle.Claim claim) {
                    return !present.get();
                }
            };
            try (var reader = SqliteTestConnections.open(file);
                 var change = reader.prepareStatement("UPDATE operations SET evidence=? WHERE kind='catalog-maximum-hp' AND expected_version=?")) {
                change.setString(1, "Unproved maximum HP change");
                change.setLong(2, original.tower().rowVersion());
                assertEquals(1, change.executeUpdate());
                assertTrue(get(repo.groundDamage(towerId)).isEmpty());
                assertEquals(ItemLifecycle.Outcome.REJECTED, owner.drain(items.execute(loss, effects)).outcome());
                assertTrue(present.get());
                change.setString(1, "Exact native tower health committed without world effects");
                assertEquals(1, change.executeUpdate());
            }
            assertEquals(ItemLifecycle.Outcome.COMMITTED, owner.drain(items.execute(loss, effects)).outcome());
            assertEquals(ItemLifecycle.Outcome.COMMITTED, owner.drain(items.execute(loss, effects)).outcome());
            var lost = get(repo.tower(towerId)).orElseThrow().state();
            assertEquals(Form.LOST, lost.tower().form());
            assertNull(lost.ground());
            assertFalse(present.get());
            var award = get(repo.recordCampaignAward("welcome", ACTOR, "test", 1, publication.revision(), permit()));
            assertEquals(AwardStatus.DELIVERED, award.award().status());
            assertEquals(List.of(towerId), get(repo.awardTowerIds(award.award().id(), null, 5)));
        } finally {
            get(repo.closeAsync());
        }
    }

    private static Intent nativeBlastIntent(SqliteRepository repo, TowerSnapshot row) throws Exception {
        var before = row.state();
        var tower = before.tower();
        var anchor = anchor(tower.position());
        boolean expanded = tower.form() == Form.EXPANDED;
        String kind = expanded ? STRUCTURE_EXIT_BLAST : STRUCTURE_BLAST;
        var impact = BlastImpact.respectingProtection(UUID.randomUUID(), anchor.world(), Set.of("cell.0"),
                2, 1, expanded, 1_000, 500);
        UUID id = impact.operation(tower.id());
        var ground = new Ground(UUID.randomUUID(), anchor.world(), anchor.chunkX(), anchor.chunkZ(), id, "active");
        var dropped = new Tower(tower.id(), tower.variantId(), impact.remainingHp(tower.hp()), tower.maximumHp(),
                Form.GROUND, tower.generation() + 1, tower.deploymentRevision() + 1, null, null, tower.light(),
                tower.defence(), tower.expandAfter(), impact.repairAfter(tower));
        var captured = new LinkedHashMap<Cell, String>();
        for (var component : before.components()) {
            if (component.kind() == ComponentKind.BLOCK && !component.originalState().equals(component.expectedState())) {
                captured.put(new Cell(component.world(), component.x(), component.y(), component.z()), component.expectedState());
            }
        }
        var stand = before.components().stream().filter(component -> component.kind() == ComponentKind.ENTITY)
                .findFirst().orElseThrow();
        long revision = get(repo.catalog()).revision();
        var evidence = new Document(1, "blast-request:" + id + ":" + tower.id() + ":" + row.rowVersion()
                + ":" + tower.generation() + ":" + tower.deploymentRevision() + ":" + revision + ":60000\n"
                + impact.encode() + "\nSource=none;captured=" + captured + ";blocks=[];visualTemplates=[];beforeVisuals=["
                + stand.entity() + ":" + Base64.getEncoder().encodeToString(HELMET.copy())
                + "];stagedVisuals=[];stagedGround=" + ground.entity());
        var effects = expanded ? RecoveryEnvelope.timedStructure(kind, anchor, evidence, 60_000)
                : RecoveryEnvelope.structure(kind, anchor, evidence, null);
        return new Intent(id, tower.id(), row.rowVersion(), tower.generation(), tower.deploymentRevision(), kind,
                new State(dropped, ground, List.of()), effects);
    }

    @Test void repeatedCompensatedExitsKeepTheTowerEligibleToRecoverAfterRestart() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        UUID towerId;
        Operation expanded;
        try {
            towerId = awardForRepair(repo, 1).tower();
            var position = new Position(WORLD, 4, 70, 4, "NORTH");
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            expanded = completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false));
            for (int i = 0; i < 20; i++) {
                var intent = expandedIntent(repo, towerId, i % 2 == 0 ? "ADMIN_RECOVER" : "COMPACT", false);
                var admitted = get(repo.beginStructureIntent(intent, 1));
                var reconciling = get(repo.advanceOperation(intent.id(), admitted.rowVersion(), Phase.INTENT,
                        Phase.RECONCILING, "Verified unchanged structure"));
                get(repo.resolveRollback(intent.id(), reconciling.rowVersion(), COMPENSATED));
            }
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        Operation exit;
        try {
            var saved = get(checkpoint);
            assertEquals(List.of(expanded), saved.expandedHistory());
            assertEquals(expanded.intent().after(), saved.tower().state());
            exit = completeNativeStructure(reopened, expandedIntent(reopened, towerId, "ADMIN_RECOVER", false));
        } finally {
            get(reopened.closeAsync());
        }

        var recovered = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var grounded = open(file, recovered::complete);
        try {
            var saved = get(recovered);
            assertEquals(List.of(expanded, exit), saved.expandedHistory());
            assertEquals(exit, saved.dropped().breaking());
        } finally {
            get(grounded.closeAsync());
        }
    }

    @Test void mismatchedExpandedVisualLineageHoldsBeforePaperInspection() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            var towerId = awardForRepair(repo, 1).tower();
            var position = new Position(WORLD, 4, 70, 4, "NORTH");
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, true);
            completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", true));
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, saved -> fail("The mismatched visual must not reach the witness"));
    }

    @ParameterizedTest
    @EnumSource(value = Phase.class, names = {"INTENT", "EFFECTS_APPLIED"})
    void interruptedExpandedRecoveryKeepsEveryReservationAndTheOriginalJournal(Phase cut) throws Exception {
        var file = directory.resolve("interrupted-recovery.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        Operation exit;
        try {
            var towerId = expandAwardForRecovery(repo);
            var intent = expandedIntent(repo, towerId, "ADMIN_RECOVER", false);
            exit = get(repo.beginStructureIntent(intent, 1));
            if (cut == Phase.EFFECTS_APPLIED) {
                exit = get(repo.advanceOperation(intent.id(), exit.rowVersion(), Phase.INTENT, cut,
                        "Owner verified named structure effects; world/player saves remain independent"));
            }
            assertEquals(cut, exit.phase());
            assertEquals(intent.id(), get(repo.tower(towerId)).orElseThrow().activeOperation());
            assertEquals(Form.EXPANDED, get(repo.tower(towerId)).orElseThrow().state().tower().form());
        } finally {
            get(repo.closeAsync());
        }

        var expectedCells = Set.of(new Cell(WORLD, 4, 70, 4), new Cell(WORLD, 4, 71, 4),
                new Cell(WORLD, 4, 72, 4));
        byte[] bytes = Files.readAllBytes(file);
        for (int restart = 0; restart < 2; restart++) {
            var projection = new AtomicReference<SqliteRepository.HeldReservations>();
            var failure = assertThrows(ExecutionException.class, () -> get(SqliteRepository.openNativePortable(
                    file, 8, projection::set, saved -> fail("An interrupted structure exit has no startup replay"))));
            assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                    assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
            var held = projection.get();
            assertNotNull(held);
            try {
                assertEquals(expectedCells, held.cells());
                assertArrayEquals(bytes, Files.readAllBytes(file));
            } finally {
                get(held.closeAsync());
            }
        }
    }

    @Test void completedExpandedRecoveryHoldsIfTheExactGroundPublicationCannotBeProved() throws Exception {
        var file = directory.resolve("unpublished-expanded-recovery.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        Operation exit;
        try {
            var towerId = expandAwardForRecovery(repo);
            exit = completeNativeStructure(repo, expandedIntent(repo, towerId, "ADMIN_RECOVER", false));
            var row = get(repo.tower(towerId)).orElseThrow();
            assertEquals(Form.GROUND, row.state().tower().form());
            assertEquals(exit.intent().after().ground(), row.state().ground());
            assertEquals(60_100, row.state().tower().expandAfter());
        } finally {
            get(repo.closeAsync());
        }
        for (int restart = 0; restart < 2; restart++) {
            var checked = new AtomicBoolean();
            assertPreservedHold(file, saved -> {
                assertEquals(exit, saved.dropped().breaking());
                assertEquals(exit.intent().after().ground(), saved.tower().state().ground());
                checked.set(true);
                return false;
            });
            assertTrue(checked.get());
        }
    }

    private static UUID expandAwardForRecovery(SqliteRepository repo) throws Exception {
        var towerId = awardForRepair(repo, 1).tower();
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
        finishRepair(repo, towerId, false, true);
        completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false));
        return towerId;
    }

    private static Intent expandedIntent(SqliteRepository repo, UUID towerId, String action, boolean corruptVisual)
            throws Exception {
        return expandedIntent(repo, towerId, action, corruptVisual, 1);
    }

    private static Intent expandedIntent(SqliteRepository repo, UUID towerId, String action, boolean corruptVisual,
                                         int threshold) throws Exception {
        return expandedIntent(repo, towerId, action, corruptVisual, threshold, "minecraft:air");
    }

    private static Intent expandedIntent(SqliteRepository repo, UUID towerId, String action, boolean corruptVisual,
                                         int threshold, String headTerrain) throws Exception {
        var before = get(repo.tower(towerId)).orElseThrow();
        var current = before.state().tower();
        var base = current.position();
        var baseBlock = before.state().components().getFirst();
        var priorVisual = before.state().components().getLast();
        var operation = UUID.randomUUID();
        boolean expand = action.equals("EXPAND");
        boolean drop = action.equals("ADMIN_RECOVER");
        boolean timed = !expand;
        boolean defeat = action.equals("DEFEAT");
        String kind = expand ? "structure-expand" : drop ? STRUCTURE_EXIT_RECOVER
                : defeat ? STRUCTURE_DEFEAT : STRUCTURE_EXIT_COMPACT;
        var form = expand ? Form.EXPANDED : drop ? Form.GROUND : Form.COMPACT;
        var tower = new Tower(towerId, current.variantId(), current.hp(), current.maximumHp(),
                form, current.generation() + (drop ? 1 : 0), current.deploymentRevision() + 1, expand ? ACTOR : null,
                drop ? null : base, current.light(), current.defence(), current.expandAfter(), current.repairAfter());
        var nextVisual = new Component("visual.0", ComponentKind.ENTITY, base.world(), base.x(), base.y(), base.z(),
                null, null, UUID.randomUUID(), "minecraft:armor_stand");
        var expected = new ArrayList<Component>();
        var captured = new LinkedHashMap<Cell, String>();
        before.state().components().stream().filter(c -> c.kind() == ComponentKind.BLOCK
                        && !c.originalState().equals(c.expectedState()))
                .forEach(c -> captured.put(new Cell(c.world(), c.x(), c.y(), c.z()), c.expectedState()));
        if (!drop) expected.add(baseBlock);
        if (expand) {
            for (int offset = 1; offset <= 2; offset++) {
                var clearance = new Cell(base.world(), base.x(), base.y() + offset, base.z());
                String terrain = offset == 2 ? headTerrain : "minecraft:air";
                expected.add(new Component("cell." + offset, ComponentKind.BLOCK, clearance.world(),
                        clearance.x(), clearance.y(), clearance.z(), terrain, terrain, null, null));
                captured.put(clearance, terrain);
            }
        }
        var anchor = anchor(base);
        var ground = drop ? new Ground(UUID.randomUUID(), anchor.world(), anchor.chunkX(), anchor.chunkZ(), operation, "active") : null;
        var helmet = Base64.getEncoder().encodeToString(HELMET.copy());
        var policy = new Policy(get(repo.catalog()).revision(), threshold, 60_000, defeat ? 0 : 90, drop);
        String priorHelmet = corruptVisual ? "AA==" : helmet;
        var original = new Document(1, "Request[operation=" + operation + ", tower=" + towerId + ", rowVersion="
                + before.rowVersion() + ", generation=" + current.generation() + ", revision=" + current.deploymentRevision()
                + ", actor=" + (defeat ? null : ACTOR) + ", session=" + (defeat ? null : SESSION) + ", action=" + action + ", base=" + base + ", policy=" + policy
                + "]\nSource=none;captured=" + captured + ";blocks=" + expected + ";visualTemplates="
                + (drop ? List.of() : List.of(helmet)) + ";beforeVisuals=[" + priorVisual.entity() + ":" + priorHelmet
                + "];stagedVisuals=" + (drop ? List.of() : List.of(nextVisual.entity()))
                + ";stagedGround=" + (drop ? ground.entity() : "none"));
        if (!drop) expected.add(nextVisual);
        var effects = timed ? RecoveryEnvelope.timedStructure(kind, anchor, original, 60_000)
                : RecoveryEnvelope.structure(kind, anchor, original, null);
        return new Intent(operation, towerId, before.rowVersion(), current.generation(), current.deploymentRevision(),
                kind, new State(tower, ground, expected), effects);
    }

    @Test
    void nativeAwardsShareOneAtomicCapacityWithoutChargingRetries() throws Exception {
        var file = directory.resolve("award-capacity.db");
        var repo = open(file, checkpoint -> fail("Empty native database"));
        var first = UUID.randomUUID();
        var recipientA = UUID.randomUUID();
        var recipientB = UUID.randomUUID();
        CampaignProgress existing;
        try {
            register(repo);
            var capacity = NativePortableCustody.MAX_AWARD_ITEMS;
            assertThrows(ExecutionException.class,
                    () -> get(repo.recordCampaignAward("oversize", first, "test", capacity + 1, 1, permit())));
            existing = get(repo.recordCampaignAward("bulk", first, "test", capacity - 2, 1, permit()));
            var a = repo.recordCampaignAward("final", recipientA, "test", 1, 1, permit());
            var b = repo.recordCampaignAward("final", recipientB, "test", 1, 1, permit());
            assertTrue(get(a.handle((value, error) -> value != null)) ^ get(b.handle((value, error) -> value != null)));
            assertEquals(existing, get(repo.recordCampaignAward("bulk", first, "test", capacity, 1, permit())));
            assertThrows(ExecutionException.class,
                    () -> get(repo.recordCampaignAward("too-late", first, "test", 1, 1, permit())));
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, cohortWitness(new ArrayList<>(), true));
        try {
            assertEquals(existing, get(reopened.campaignAward("bulk", first)).orElseThrow());
            assertEquals(0, existing.delivered());
            assertTrue(get(reopened.awardTowerIds(existing.award().id(), null, 2)).isEmpty());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test
    void nativeQuantityAndSecondRecipientKeepTheirExactPendingReceiptsAcrossRestart() throws Exception {
        var file = directory.resolve("native-award-quantity.db");
        var other = UUID.randomUUID();
        var repo = open(file, checkpoint -> fail("Empty native database"));
        CampaignProgress first;
        CampaignProgress second;
        CampaignDelivery firstItem;
        CampaignDelivery held;
        try {
            register(repo);
            first = get(repo.recordCampaignAward("pair", ACTOR, "test", 2, 1, permit()));
            second = get(repo.recordCampaignAward("pair", other, "test", 2, 1, permit()));
            assertEquals(AwardStatus.PENDING, second.award().status());
            assertTrue(get(repo.awardTowerIds(second.award().id(), null, 3)).isEmpty());
            firstItem = deliver(repo, first, true, 0);
            held = deliver(repo, get(repo.campaignAward(first.award().id())).orElseThrow(), false, 1);
            var conflict = get(repo.recordCampaignAward("later", ACTOR, "test", 1, 1, permit()));
            var conflicting = delivery(conflict, held.slot());
            assertThrows(ExecutionException.class,
                    () -> get(repo.beginCampaignDelivery(conflict, conflicting, 1, permit())));
        } finally {
            get(repo.closeAsync());
        }

        var reopened = open(file, new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return fail("Expected complete award cohort");
            }
            @Override public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
                    Map<Cell, String> terrain, List<CampaignDelivery> pending) {
                assertEquals(List.of(held), pending);
                assertEquals(firstItem.tower(), checkpoints.getFirst().tower().state().tower().id());
                return true;
            }
        });
        try {
            var retry = get(reopened.recordCampaignAward("pair", ACTOR, "test", 1, 1, permit()));
            assertEquals(first.award().id(), retry.award().id());
            assertEquals(2, retry.award().quantity());
            assertEquals(1, retry.delivered());
            assertEquals(held.operation(), retry.operation());
            var awaiting = get(reopened.awaitingCampaignSave(first.award().id())).orElseThrow();
            var wrong = new CampaignDelivery.SaveEvidence(awaiting, Coverage.MATCHED_COMPLETE,
                    "b".repeat(64), ACTOR, 3, ACTIVE);
            assertThrows(ExecutionException.class,
                    () -> get(reopened.acknowledgeSavedCampaignDelivery(wrong, permit())));
            var done = get(reopened.acknowledgeSavedCampaignDelivery(new CampaignDelivery.SaveEvidence(awaiting,
                    Coverage.MATCHED_COMPLETE, "b".repeat(64), ACTOR, held.slot(), ACTIVE), permit()));
            assertEquals(AwardStatus.DELIVERED, done.award().status());
            assertEquals(Set.of(firstItem.tower(), held.tower()),
                    Set.copyOf(get(reopened.awardTowerIds(first.award().id(), null, 3))));
            var otherItem = deliver(reopened, second, true, 0);
            assertNotEquals(firstItem.tower(), otherItem.tower());
            assertEquals(1, get(reopened.campaignAward(second.award().id())).orElseThrow().delivered());
        } finally {
            get(reopened.closeAsync());
        }
        get(open(file, cohortWitness(new ArrayList<>(), true)).closeAsync());
    }

    @Test void reopensAwardOnlyAndPreservesIdempotence() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        CampaignDelivery delivery;
        try {
            delivery = award(repo, true);
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertFalse(saved.retrieved());
            assertEquals(ACTOR, saved.holder());
            assertEquals(0, saved.slot());
            assertEquals(ACTIVE, saved.item());
            assertEquals(delivery.tower(), saved.tower().state().tower().id());
            var retry = get(reopened.recordCampaignAward("welcome", ACTOR, "test", 1, 1, permit()));
            assertEquals(AwardStatus.DELIVERED, retry.award().status());
            assertEquals(List.of(delivery.tower()), get(reopened.awardTowerIds(delivery.award(), null, 5)));
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void matchesFinalPortableCustodyFromTheExactPickupSlotAndChain() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        CampaignDelivery delivery;
        try {
            delivery = award(repo, true);
            retrieve(repo, delivery.tower());
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertTrue(saved.retrieved());
            assertEquals(ACTOR, saved.holder());
            assertEquals(4, saved.slot());
            assertEquals(GROUND, saved.item());
            assertEquals(4, saved.tower().state().tower().generation());
            assertEquals(delivery.tower(), saved.tower().state().tower().id());
            assertEquals(List.of(CampaignDelivery.KIND, "structure-place", "structure-break", "item-pickup"),
                    saved.history().stream().map(op -> op.intent().kind()).toList());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void repeatsTheCompactCycleAfterReopeningAndKeepsTheExactPickupSources() throws Exception {
        var file = directory.resolve("lanterns.db");
        var first = open(file, checkpoint -> fail("An empty store has no portable witness"));
        CampaignDelivery delivery;
        try {
            delivery = award(first, true);
            retrieve(first, delivery.tower());
        } finally {
            get(first.closeAsync());
        }

        var secondActive = new ResourceBytes(new byte[]{4});
        var secondGround = new ResourceBytes(new byte[]{6});
        var secondPosition = new Position(WORLD, 20, 70, 4, "north");
        var second = open(file, checkpoint -> checkpoint.tower().state().tower().generation() == 4);
        try {
            retrieve(second, delivery.tower(), secondPosition, secondActive, 4, secondGround, 5);
        } finally {
            get(second.closeAsync());
        }

        assertPreservedHold(file, checkpoint -> false);
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(delivery.tower(), saved.tower().state().tower().id());
            assertEquals(7, saved.tower().state().tower().generation());
            assertEquals(14, saved.tower().rowVersion());
            assertEquals(secondGround, saved.item());
            assertEquals(5, saved.slot());
            assertEquals(7, saved.history().size());
            assertEquals(2, saved.cycles().size());
            assertEquals(GROUND, saved.cycles().getFirst().pickupSource().bytes());
            var cycle = saved.cycles().getLast();
            assertEquals(secondActive, cycle.placementSource().bytes());
            assertEquals(secondPosition, cycle.placement().intent().after().tower().position());
            assertEquals(cycle.breaking().intent().after(), cycle.pickup().before());
            var retry = get(reopened.recordCampaignAward("welcome", ACTOR, "test", 1, 1, permit()));
            assertEquals(AwardStatus.DELIVERED, retry.award().status());
            assertEquals(List.of(delivery.tower()), get(reopened.awardTowerIds(delivery.award(), null, 5)));
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void reopensASettledPlacementAndFinishesRetrieval() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        var position = new Position(WORLD, 20, 70, 4, "north");
        var newActor = UUID.randomUUID();
        Operation placement;
        try {
            var delivery = award(repo, true);
            placement = completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, newActor, 7));
        } finally {
            get(repo.closeAsync());
        }

        assertPreservedHold(file, checkpoint -> {
            assertEquals(placement, checkpoint.placed().placement());
            return false;
        });
        byte[] settled = Files.readAllBytes(file);
        var inspected = open(file, saved -> saved.placed() != null);
        assertTrue(inspected.resumedWorldCustody());
        try {
            get(inspected.catalog());
            inspected.holdResumedWorldCustody();
            assertThrows(ExecutionException.class, () -> get(inspected.catalog()));
            assertThrows(ExecutionException.class, () -> open(file, saved -> saved.placed() != null));
        } finally {
            get(inspected.closeAsync());
        }
        assertArrayEquals(settled, Files.readAllBytes(file));

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertFalse(saved.retrieved());
            assertEquals(2, saved.history().size());
            assertEquals(placement, saved.placed().placement());
            assertEquals(placement.intent().after(), saved.tower().state());
            assertEquals(newActor, saved.holder());
            assertEquals(7, saved.slot());
            assertEquals(ACTIVE, saved.item());
            assertEquals(new RecoveryEnvelope.Inventory(newActor, 7, ACTIVE, null), saved.placed().source());
            assertEquals(HELMET, saved.placed().helmet());
            retrievePlaced(reopened, placement.intent().towerId(), GROUND, 4);
        } finally {
            get(reopened.closeAsync());
        }
        get(open(file, saved -> saved.retrieved() && saved.placed() == null && GROUND.equals(saved.item())).closeAsync());
    }

    @Test void replaysCommittedAndRestoredRepairsThroughTheOriginalCustodyCycle() throws Exception {
        var file = directory.resolve("repair.db");
        var initialRepo = open(file, checkpoint -> fail("Empty store"));
        var position = new Position(WORLD, 20, 70, 4, "north");
        CampaignDelivery delivery;
        Operation placement;
        try {
            delivery = awardForRepair(initialRepo);
            var portable = get(initialRepo.tower(delivery.tower())).orElseThrow();
            UUID early = UUID.randomUUID();
            assertThrows(ExecutionException.class, () -> get(initialRepo.beginWitnessedRepair(early, portable, 1, PAYMENT, 1,
                    permit(), new SaveEvidence(early, 0, PAYMENT, SaveStage.BEFORE, REPAIR_BEFORE))));
            placement = completeNativeStructure(initialRepo,
                    nativePlacementIntent(initialRepo, delivery.tower(), position, ACTIVE, ACTOR, 0));
            var compact = get(initialRepo.tower(delivery.tower())).orElseThrow();
            assertThrows(ExecutionException.class,
                    () -> get(initialRepo.beginRepair(UUID.randomUUID(), compact, 1, PAYMENT, 1, permit())));
            assertEquals(PaymentPhase.COMMITTED, finishRepair(initialRepo, delivery.tower(), false, false).payment());
            assertEquals(PaymentPhase.REFUNDED, finishRepair(initialRepo, delivery.tower(), true, false).payment());
            assertEquals(PaymentPhase.REFUNDED, finishRepair(initialRepo, delivery.tower(), true, true).payment());
            assertEquals(PaymentPhase.COMMITTED, finishRepair(initialRepo, delivery.tower(), false, false).payment());
        } finally {
            get(initialRepo.closeAsync());
        }

        var witness = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var repo = open(file, witness::complete);
        try {
            var saved = get(witness);
            assertEquals(placement, saved.placed().placement());
            assertEquals(6, saved.tower().state().tower().hp());
            assertEquals(placement.intent().after().components(), saved.tower().state().components());
            assertEquals(12, saved.tower().rowVersion());
            completeNativeStructure(repo, nativeBreakIntent(repo, delivery.tower()));
        } finally {
            get(repo.closeAsync());
        }
        repo = open(file, saved -> saved.dropped() != null && saved.tower().state().tower().hp() == 6);
        try {
            pickUp(repo, delivery.tower(), position, GROUND, 4);
            var sameCatalog = get(repo.catalog());
            var kept = sameCatalog.variants().getFirst().lastValidDefinition();
            assertEquals(2, get(repo.publishCatalog(sameCatalog, sameCatalog.configuration(), Map.of("test", kept), Set.of())).revision());
        } finally {
            get(repo.closeAsync());
        }
        get(open(file, saved -> saved.retrieved() && saved.tower().state().tower().hp() == 6
                && saved.item().equals(GROUND) && saved.slot() == 4 && saved.history().size() == 4
                && saved.tower().state().tower().id().equals(delivery.tower())).closeAsync());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void terminalRepairSurvivesLostAcknowledgementAndDuplicateSettlement(boolean restored) throws Exception {
        var file = directory.resolve("unacknowledged-repair.db");
        var initial = open(file, checkpoint -> fail("Empty store"));
        var deferred = new AtomicReference<Runnable>();
        Operation pending;
        Escrow reserved;
        SaveEvidence saved;
        CompletableFuture<Void> acknowledgement;
        try {
            var armed = get(initial.armNativeRepairDebit(placedRepair(initial), permit()));
            var id = armed.intent().id();
            var debit = get(initial.advanceOperation(id, armed.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED,
                    "Observed debit"));
            var captured = get(initial.recordNativeRepairDebitSave(debit,
                    new SaveEvidence(id, debit.rowVersion(), PAYMENT, SaveStage.DEBIT, REPAIR_DEBIT), permit()));
            pending = restored ? get(initial.advanceOperation(id, captured.rowVersion(), Phase.EFFECTS_APPLIED,
                    Phase.RECONCILING, "Observed restoration")) : captured;
            reserved = get(initial.escrow(id)).orElseThrow();
            saved = new SaveEvidence(id, pending.rowVersion(), PAYMENT, restored ? SaveStage.RESTORED : SaveStage.DEBIT,
                    restored ? REPAIR_BEFORE : REPAIR_DEBIT);
            // Drain the accepted write without delivering its result to the caller.
            acknowledgement = initial.settleWitnessedRepair(id, pending.rowVersion(), 1, restored, () -> 1, permit(), saved)
                    .thenAcceptAsync(receipt -> fail("Acknowledgement was lost"), deferred::set);
        } finally {
            get(initial.closeAsync());
        }
        assertNotNull(deferred.get());
        assertFalse(acknowledgement.isDone());

        var intent = pending.intent();
        var tower = new TowerSnapshot(restored ? pending.before() : intent.after(), intent.expectedRowVersion() + 2, null);
        var escrow = new Escrow(intent.id(), intent.towerId(), reserved.deploymentRevision(), reserved.contributor(),
                reserved.resourceFormat(), reserved.resources(), restored ? PaymentPhase.REFUNDED : PaymentPhase.COMMITTED,
                restored ? HpPhase.NOT_APPLIED : HpPhase.APPLIED, 1);
        var cells = List.of(new Reservation(new Cell(WORLD, 4, 70, 4), intent.towerId(), null));
        Operation terminal = null;
        for (int restart = 0; restart < 2; restart++) {
            var repo = open(file, checkpoint -> checkpoint.tower().equals(tower) && checkpoint.interruptedRepair() == null);
            try {
                var receipt = get(repo.operation(intent.id())).orElseThrow();
                if (restart == 0) {
                    assertEquals(intent, receipt.intent());
                    assertEquals(pending.before(), receipt.before());
                    assertEquals(restored ? Phase.ROLLED_BACK : Phase.COMPLETE, receipt.phase());
                    assertEquals(restored ? 5 : 4, receipt.rowVersion());
                    assertTrue(receipt.evidence().startsWith("repair-native-save-v1:"
                            + (restored ? "restored:" : "debit:") + saved.sha256() + ":"));
                    terminal = receipt;
                } else {
                    assertEquals(terminal, receipt);
                }
                var duplicate = assertThrows(ExecutionException.class, () -> get(repo.settleWitnessedRepair(
                        intent.id(), pending.rowVersion(), 1, restored, () -> 1, permit(), saved)));
                assertInstanceOf(RepositoryException.Conflict.class, duplicate.getCause());
                assertEquals(terminal, get(repo.operation(intent.id())).orElseThrow());
                assertEquals(escrow, get(repo.escrow(intent.id())).orElseThrow());
                assertEquals(tower, get(repo.tower(intent.towerId())).orElseThrow());
                assertEquals(cells, get(repo.structureCells(intent.towerId())));
            } finally {
                get(repo.closeAsync());
            }
        }
        assertFalse(acknowledgement.isDone());
    }

    @Test void repairPastSixteenReceiptsReachesThresholdAndPreservesPhysicalCustody() throws Exception {
        var file = directory.resolve("repair-history.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        UUID towerId;
        try {
            towerId = awardForRepair(repo).tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            for (int i = 0; i < 16; i++)
                assertEquals(PaymentPhase.COMMITTED, finishRepair(repo, towerId, false, false).payment());
            assertEquals(PaymentPhase.REFUNDED, finishRepair(repo, towerId, true, true).payment());
        } finally {
            get(repo.closeAsync());
        }

        var beforeThreshold = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var compact = open(file, beforeThreshold::complete);
        try {
            assertEquals(48, get(beforeThreshold).tower().state().tower().hp());
            assertEquals(PaymentPhase.COMMITTED, finishRepair(compact, towerId, false, false).payment());
            completeNativeStructure(compact, expandedIntent(compact, towerId, "EXPAND", false, 50));
        } finally {
            get(compact.closeAsync());
        }

        var deployed = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var expanded = open(file, deployed::complete);
        try {
            var saved = get(deployed);
            assertEquals(51, saved.tower().state().tower().hp());
            assertEquals(Form.EXPANDED, saved.tower().state().tower().form());
            completeNativeStructure(expanded, expandedIntent(expanded, towerId, "COMPACT", false, 50));
            completeNativeStructure(expanded, nativeBreakIntent(expanded, towerId));
            pickUp(expanded, towerId, position, GROUND, 4);
        } finally {
            get(expanded.closeAsync());
        }

        var retrieved = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var portable = open(file, retrieved::complete);
        try {
            var saved = get(retrieved);
            assertTrue(saved.retrieved());
            assertEquals(towerId, saved.tower().state().tower().id());
            assertEquals(51, saved.tower().state().tower().hp());
            assertEquals(4, saved.tower().state().tower().generation());
            assertEquals(4, saved.slot());
            assertEquals(GROUND, saved.item());
        } finally {
            get(portable.closeAsync());
        }
    }

    @Test void expandedRepairAndAttackCoolingSurviveRestartAndTransfer() throws Exception {
        var file = directory.resolve("expanded-repair.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        var repo = open(file, checkpoint -> fail("Empty store"));
        UUID towerId;
        TowerSnapshot repaired;
        try {
            towerId = awardForRepair(repo, 1, 20).tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, towerId, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, towerId, false, false);
            completeNativeStructure(repo, expandedIntent(repo, towerId, "EXPAND", false));
            var deployed = get(repo.tower(towerId)).orElseThrow();
            var cooled = get(repo.recordRepairCooling(1, deployed, 10, permit()));
            var extended = get(repo.recordRepairCooling(1, cooled, 12, permit()));
            assertEquals(32, extended.state().tower().repairAfter());
            assertEquals(deployed.rowVersion() + 2, extended.rowVersion());

            assertThrows(ExecutionException.class, () -> beginRepair(repo, towerId, 31));
            assertEquals(PaymentPhase.COMMITTED, finishRepair(repo, towerId, false, false, 32).payment());
            assertEquals(PaymentPhase.REFUNDED, finishRepair(repo, towerId, true, true, 33).payment());
            repaired = get(repo.tower(towerId)).orElseThrow();
            assertEquals(6, repaired.state().tower().hp());
            assertEquals(ACTOR, repaired.state().tower().controller());
            assertEquals(32, repaired.state().tower().repairAfter());
            assertEquals(deployed.state().components(), repaired.state().components());
        } finally {
            get(repo.closeAsync());
        }
        try (var reader = SqliteTestConnections.open(file); var sql = reader.createStatement();
             var rows = sql.executeQuery("SELECT row_version FROM operations WHERE kind='catalog-repair-cooling'")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getLong(1));
            assertFalse(rows.next());
        }

        var resumed = open(file, saved -> saved.tower().equals(repaired) && saved.placed() != null);
        try {
            completeNativeStructure(resumed, expandedIntent(resumed, towerId, "COMPACT", false));
            completeNativeStructure(resumed, nativeBreakIntent(resumed, towerId));
            pickUp(resumed, towerId, position, GROUND, 4);
        } finally {
            get(resumed.closeAsync());
        }
        get(open(file, saved -> {
            var tower = saved.tower().state().tower();
            return saved.retrieved() && tower.form() == Form.PORTABLE && tower.hp() == 6
                    && tower.repairAfter() == 32 && tower.expandAfter() == 60_100;
        }).closeAsync());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expandedRepairRestartOnlyReleasesAnIndependentlyMatchedUnarmedIntent(boolean debited) throws Exception {
        var file = directory.resolve("expanded-interrupted-repair.db");
        var position = new Position(WORLD, 4, 70, 4, "NORTH");
        var repo = open(file, checkpoint -> fail("Empty store"));
        Operation pending;
        try {
            var tower = awardForRepair(repo, 1).tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, tower, position, ACTIVE, ACTOR, 0));
            finishRepair(repo, tower, false, false);
            completeNativeStructure(repo, expandedIntent(repo, tower, "EXPAND", false));
            var unarmed = beginRepair(repo, tower);
            if (debited) {
                var armed = get(repo.armNativeRepairDebit(unarmed, permit()));
                pending = get(repo.advanceOperation(armed.intent().id(), armed.rowVersion(), Phase.INTENT,
                        Phase.EFFECTS_APPLIED, "Observed debit"));
            } else {
                pending = unarmed;
            }
        } finally {
            get(repo.closeAsync());
        }

        var checked = new AtomicBoolean();
        var witness = new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint saved) {
                assertEquals(pending, saved.interruptedRepair().operation());
                assertEquals(debited, saved.interruptedRepair().debitObserved());
                assertEquals(pending.before(), saved.tower().state());
                assertEquals(Form.EXPANDED, saved.placed().current().intent().after().tower().form());
                return true;
            }

            @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint saved) {
                return checked.compareAndSet(false, true);
            }
        };
        if (debited) {
            assertPreservedHold(file, witness, NativeStartupHold.Reason.REPAIR_REMAINDER_MATCHED);
        } else {
            var recovered = open(file, witness);
            try {
                var rollback = get(recovered.operation(pending.intent().id())).orElseThrow();
                assertEquals(Phase.ROLLED_BACK, rollback.phase());
                assertEquals(PaymentPhase.REFUNDED, get(recovered.escrow(pending.intent().id())).orElseThrow().payment());
                var saved = get(recovered.tower(pending.intent().towerId())).orElseThrow();
                assertEquals(pending.before(), saved.state());
                assertTrue(saved.mutationReady());
            } finally {
                get(recovered.closeAsync());
            }
            get(open(file, saved -> saved.interruptedRepair() == null && saved.tower().state().equals(pending.before()))
                    .closeAsync());
        }
        assertTrue(checked.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void observedRepairDebitRequiresCompleteRetainedAuthorityAndSettlesExactlyOnce(boolean captured) throws Exception {
        var file = directory.resolve("authorized-interrupted-repair.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        Operation pending;
        String anchors = captured ? "d".repeat(64) : null;
        try {
            var tower = awardForRepair(repo, 1).tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, tower, new Position(WORLD, 4, 70, 4, "NORTH"),
                    ACTIVE, ACTOR, 0));
            finishRepair(repo, tower, false, false);
            completeNativeStructure(repo, expandedIntent(repo, tower, "EXPAND", false));
            var unarmed = beginRepair(repo, tower);
            assertEquals(unarmed, get(repo.inspectNativeRepair(unarmed)).orElseThrow().interruptedRepair().operation());
            var armed = get(repo.armNativeRepairDebit(unarmed, permit()));
            var observed = get(repo.advanceOperation(armed.intent().id(), armed.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Observed debit"));
            if (captured) {
                var saved = new SaveEvidence(observed.intent().id(), observed.rowVersion(), PAYMENT, SaveStage.DEBIT,
                        REPAIR_DEBIT);
                var unchanged = new SaveEvidence(observed.intent().id(), observed.rowVersion(), PAYMENT, SaveStage.DEBIT,
                        REPAIR_BEFORE);
                var revoked = permit();
                revoked.revoke();
                assertThrows(ExecutionException.class, () -> get(repo.recordNativeRepairDebitSave(observed, saved, revoked)));
                assertThrows(ExecutionException.class, () -> get(repo.recordNativeRepairDebitSave(observed, unchanged, permit())));
                assertEquals(observed, get(repo.operation(observed.intent().id())).orElseThrow());
                assertTrue(get(repo.inspectNativeRepair(unarmed)).isEmpty());
                pending = get(repo.recordNativeRepairDebitSave(observed, saved, permit(), anchors));
                assertEquals(Phase.EFFECTS_APPLIED, pending.phase());
                assertEquals(3, pending.rowVersion());
                assertEquals(PaymentPhase.RESERVED, get(repo.escrow(pending.intent().id())).orElseThrow().payment());
                assertEquals(observed.before(), get(repo.tower(pending.intent().towerId())).orElseThrow().state());
                assertThrows(ExecutionException.class, () -> get(repo.recordNativeRepairDebitSave(observed, saved, permit())));
            } else {
                pending = observed;
            }
        } finally {
            get(repo.closeAsync());
        }

        var complete = new CoverageProof(
                Coverage.MATCHED_COMPLETE, "matched-repair-save");
        var incomplete = new CoverageProof(
                Coverage.INCOMPLETE, "partial-repair-save");
        var debit = new SaveEvidence(pending.intent().id(), pending.rowVersion(), PAYMENT, SaveStage.DEBIT, REPAIR_DEBIT);
        var wrongDebit = new SaveEvidence(pending.intent().id(), pending.rowVersion(), PAYMENT, SaveStage.DEBIT,
                captured ? "c".repeat(64) : REPAIR_BEFORE);
        var authorized = new NativePortableCustody.AuthorizedRepair(1, debit, complete, permit(), anchors);

        for (var unproved : List.of(new NativePortableCustody.AuthorizedRepair(1, debit, incomplete, permit(), anchors),
                new NativePortableCustody.AuthorizedRepair(1, wrongDebit, complete, permit(), anchors),
                new NativePortableCustody.AuthorizedRepair(2, debit, complete, permit(), anchors))) {
            assertPreservedHold(file, authorizedRepairWitness(pending, () -> unproved),
                    NativeStartupHold.Reason.REPAIR_REMAINDER_MATCHED);
        }

        if (captured) {
            var wrongAnchors = new NativePortableCustody.AuthorizedRepair(1, debit, complete, permit(), "e".repeat(64));
            assertPreservedHold(file, authorizedRepairWitness(pending, () -> wrongAnchors),
                    NativeStartupHold.Reason.REPAIR_REMAINDER_MATCHED);
        }

        var changed = new NativePortableCustody.AuthorizedRepair(1, debit,
                new CoverageProof(Coverage.MATCHED_COMPLETE, "different-repair-save"), authorized.permit(), anchors);
        var rechecked = new AtomicBoolean();
        assertPreservedHold(file, authorizedRepairWitness(pending,
                () -> rechecked.getAndSet(true) ? changed : authorized), NativeStartupHold.Reason.PENDING_OPERATIONS);

        var lost = new NativePortableCustody.AuthorizedRepair(1, debit, complete, permit(), anchors);
        var sawRepair = new AtomicBoolean();
        assertPreservedHold(file, authorizedRepairWitness(pending, () -> {
            if (sawRepair.getAndSet(true)) lost.permit().revoke();
            return lost;
        }), NativeStartupHold.Reason.PENDING_OPERATIONS);

        var recovered = open(file, authorizedRepairWitness(pending, () -> authorized));
        try {
            var operation = get(recovered.operation(pending.intent().id())).orElseThrow();
            assertEquals(Phase.COMPLETE, operation.phase());
            assertEquals(captured ? 4 : 3, operation.rowVersion());
            var escrow = get(recovered.escrow(pending.intent().id())).orElseThrow();
            assertEquals(PaymentPhase.COMMITTED, escrow.payment());
            assertEquals(HpPhase.APPLIED, escrow.hpPhase());
            var tower = get(recovered.tower(pending.intent().towerId())).orElseThrow();
            assertEquals(pending.intent().after(), tower.state());
            assertTrue(tower.mutationReady());
        } finally {
            get(recovered.closeAsync());
        }
        get(open(file, saved -> saved.interruptedRepair() == null && saved.tower().state().equals(pending.intent().after()))
                .closeAsync());
    }

    private enum DeferredRepairCase { ACCEPT, GUARDED_REFUSAL, REVOKED, CLOSED }

    @ParameterizedTest
    @EnumSource(DeferredRepairCase.class)
    void deferredRepairKeepsSameOwnerAndWaitsForInstalledGuards(DeferredRepairCase scenario) throws Exception {
        var file = directory.resolve("deferred-repair.db");
        var initial = open(file, checkpoint -> fail("Empty store"));
        var anchors = "d".repeat(64);
        Operation pending;
        try {
            var tower = awardForRepair(initial, 1).tower();
            completeNativeStructure(initial, nativePlacementIntent(initial, tower, new Position(WORLD, 4, 70, 4, "NORTH"),
                    ACTIVE, ACTOR, 0));
            finishRepair(initial, tower, false, false);
            completeNativeStructure(initial, expandedIntent(initial, tower, "EXPAND", false));
            var intent = beginRepair(initial, tower);
            var armed = get(initial.armNativeRepairDebit(intent, permit()));
            var observed = get(initial.advanceOperation(armed.intent().id(), armed.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Observed debit"));
            pending = get(initial.recordNativeRepairDebitSave(observed,
                    new SaveEvidence(observed.intent().id(), 2, PAYMENT, SaveStage.DEBIT, REPAIR_DEBIT), permit(), anchors));
        } finally {
            get(initial.closeAsync());
        }

        byte[] bytes = Files.readAllBytes(file);
        var installed = new AtomicBoolean();
        var request = new CompletableFuture<java.util.function.Consumer<Boolean>>();
        var current = new AtomicReference<NativePortableCustody.AuthorizedRepair>();
        var heldFuture = new CompletableFuture<SqliteRepository.HeldReservations>();
        var witness = new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                return checkpoint.interruptedRepair().operation().equals(pending);
            }

            @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) {
                return matches(checkpoint);
            }

            @Override public NativePortableCustody.AuthorizedRepair authorizedRepair(NativePortableCustody.Checkpoint checkpoint) {
                return matches(checkpoint) ? current.get() : null;
            }

            @Override public boolean offersRepairAuthority(NativePortableCustody.Checkpoint checkpoint, CatalogSnapshot catalog) {
                assertTrue(matches(checkpoint));
                assertEquals(anchors, checkpoint.interruptedRepair().capturedAnchors());
                assertEquals(1, catalog.revision());
                return true;
            }

            @Override public void requestRepairAuthority(NativePortableCustody.Checkpoint checkpoint, CatalogSnapshot catalog,
                    CommitPermit retainedOwner, java.util.function.Consumer<Boolean> complete) {
                assertTrue(installed.get());
                assertTrue(matches(checkpoint));
                assertEquals(1, catalog.revision());
                retainedOwner.requireValid();
                request.complete(complete);
            }
        };

        var opening = SqliteRepository.openNativePortable(file, 8, heldFuture::complete, witness);
        var held = get(heldFuture);
        assertTrue(held.repairAuthorityPending());
        assertTrue(held.cells().contains(new Cell(WORLD, 4, 70, 4)));
        assertFalse(opening.isDone());
        var guardCallback = new AtomicReference<Runnable>();
        var published = CompletableFuture.completedFuture(scenario != DeferredRepairCase.GUARDED_REFUSAL);
        var installation = published.thenAcceptAsync(success -> {
            installed.set(success);
            held.confirmGuardInstallation(success);
        }, guardCallback::set);
        assertTrue(published.isDone());
        assertFalse(installation.isDone());
        assertFalse(request.isDone());
        var competingOpen = SqliteRepository.openNativePortable(file, 8, null, witness);
        assertThrows(ExecutionException.class, () -> get(competingOpen));
        assertArrayEquals(bytes, Files.readAllBytes(file));

        if (scenario == DeferredRepairCase.CLOSED) {
            get(held.closeAsync());
            assertThrows(ExecutionException.class, () -> get(opening));
            assertArrayEquals(bytes, Files.readAllBytes(file));
            return;
        }

        var authorization = new NativePortableCustody.AuthorizedRepair(1,
                new SaveEvidence(pending.intent().id(), 3, PAYMENT, SaveStage.DEBIT, REPAIR_DEBIT),
                new CoverageProof(Coverage.MATCHED_COMPLETE, "retained-anchored-repair"), permit(), anchors);
        current.set(authorization);
        guardCallback.get().run();
        get(installation);
        if (scenario != DeferredRepairCase.GUARDED_REFUSAL) {
            var finish = get(request);
            if (scenario == DeferredRepairCase.REVOKED) authorization.permit().revoke();
            finish.accept(true);
        }

        if (scenario != DeferredRepairCase.ACCEPT) {
            var failure = assertThrows(ExecutionException.class, () -> get(opening));
            assertEquals(NativeStartupHold.Reason.REPAIR_REMAINDER_MATCHED,
                    assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
            assertArrayEquals(bytes, Files.readAllBytes(file));
            if (scenario == DeferredRepairCase.GUARDED_REFUSAL) assertFalse(request.isDone());
            get(held.closeAsync());
            return;
        }

        var resumed = get(opening);
        try {
            assertEquals(Phase.COMPLETE, get(resumed.operation(pending.intent().id())).orElseThrow().phase());
            assertEquals(PaymentPhase.COMMITTED, get(resumed.escrow(pending.intent().id())).orElseThrow().payment());
            assertEquals(pending.intent().after(), get(resumed.tower(pending.intent().towerId())).orElseThrow().state());
        } finally {
            get(resumed.closeAsync());
        }
        get(open(file, checkpoint->checkpoint.interruptedRepair()==null
                &&checkpoint.tower().state().equals(pending.intent().after())).closeAsync());
    }

    private static NativePortableCustody.Witness authorizedRepairWitness(Operation pending,
            Supplier<NativePortableCustody.AuthorizedRepair> authorization) {
        return new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint saved) {
                return saved.interruptedRepair().operation().equals(pending);
            }

            @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint saved) {
                return matches(saved);
            }

            @Override public NativePortableCustody.AuthorizedRepair authorizedRepair(NativePortableCustody.Checkpoint saved) {
                return matches(saved) ? authorization.get() : null;
            }
        };
    }

    private static final class RepairSlot implements RepairService.Inventory {
        private final Owner owner;
        private final CommitPermit slot = permit();
        private final List<SaveStage> saves = new ArrayList<>();
        private final CompletableFuture<Optional<String>> debitCheckpoint;
        private ResourceBytes live = PAYMENT.before();
        private ResourceBytes saved;
        private int debits;

        RepairSlot(Owner owner) { this(owner, null); }

        RepairSlot(Owner owner, CompletableFuture<Optional<String>> debitCheckpoint) {
            this.owner = owner;
            this.debitCheckpoint = debitCheckpoint;
        }

        @Override public String resource() { return PAYMENT.resource(); }
        @Override public int offered() { return PAYMENT.items(); }
        @Override public RepairPayment quote(int items) { return PAYMENT; }
        @Override public boolean sourceMatches(RepairPayment payment) { return live.equals(payment.before()); }
        @Override public CommitPermit slotPermit() { return slot; }
        @Override public boolean debit(RepairPayment payment) {
            owner.assertOwner();
            debits++;
            if (!sourceMatches(payment)) return false;
            live = payment.remainder();
            return true;
        }
        @Override public boolean debitMatches(RepairPayment payment) { return live.equals(payment.remainder()); }
        @Override public boolean restore(RepairPayment payment) {
            owner.assertOwner();
            if (debitMatches(payment)) live = payment.before();
            return sourceMatches(payment);
        }
        @Override public boolean requiresPlayerSave() { return true; }
        @Override public CompletableFuture<Optional<String>> save(RepairPayment payment, SaveStage stage) {
            owner.assertOwner();
            saves.add(stage);
            saved = live;
            if (stage == SaveStage.DEBIT && debitCheckpoint != null) return debitCheckpoint;
            return CompletableFuture.completedFuture(Optional.of(debitMatches(payment) ? REPAIR_DEBIT : REPAIR_BEFORE));
        }
        @Override public void release() { slot.revoke(); }
    }

    private static TowerSnapshot placeRepairTarget(SqliteRepository repo, CatalogService catalog) throws Exception {
        return placeRepairTarget(repo, catalog, 50, 0);
    }

    private static TowerSnapshot placeRepairTarget(SqliteRepository repo, CatalogService catalog, int threshold,
                                                    int cooling) throws Exception {
        var variant = variant();
        variant.put("expansion-hp-percent", threshold);
        variant.put("repair", Map.of("resources", Map.of(PAYMENT.resource(), 3), "cooling-ms", cooling));
        var settings = get(catalog.reload(config(Map.of("test", variant)))).snapshot();
        var progress = get(repo.recordCampaignAward("welcome", ACTOR, "test", 1, settings.revision(), permit()));
        var tower = deliver(repo, progress, true).tower();
        completeNativeStructure(repo,
                nativePlacementIntent(repo, tower, new Position(WORLD, 4, 70, 4, "NORTH"), ACTIVE, ACTOR, 0));
        return get(repo.tower(tower)).orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authorizedDamageWaitsForTheExactRepairWhenTheDebitSaveIsPaused(boolean witnessed) throws Exception {
        var file = directory.resolve("damage-during-repair.db");
        var owner = new Owner();
        var repo = open(file, saved -> fail("Initial store"));
        var catalog = new CatalogService(repo, owner, definition -> {}, published -> CompletableFuture.completedFuture(null));
        var debitCheckpoint = new CompletableFuture<Optional<String>>();
        var inventory = new RepairSlot(owner, debitCheckpoint);
        TowerSnapshot settled = null;
        try {
            var compact = placeRepairTarget(repo, catalog, 1, 20);
            var tower = compact.state().tower().id();
            finishRepair(repo, tower, false, false);
            completeNativeStructure(repo, expandedIntent(repo, tower, "EXPAND", false));
            var before = get(repo.tower(tower)).orElseThrow();
            var settings = catalog.current().orElseThrow();
            var repair = new RepairService(repo, catalog, owner, () -> 1);
            var preview = owner.drain(repair.preview(settings, before, inventory,
                    (observed, now) -> new RepairService.Authorization(ACTOR, SESSION, permit()))).orElseThrow();
            var confirmation = preview.confirm();
            while (!inventory.saves.contains(SaveStage.DEBIT)) {
                owner.await();
                owner.run();
            }

            var row = get(repo.tower(tower)).orElseThrow();
            assertEquals(preview.operation(), row.activeOperation());
            assertEquals(Phase.EFFECTS_APPLIED, get(repo.operation(preview.operation())).orElseThrow().phase());
            assertFalse(preview.addresses(new TowerSnapshot(row.state(), row.rowVersion(), UUID.randomUUID())));
            assertTrue(preview.addresses(row));
            assertTrue(preview.addresses(before));
            var health = new TowerHealth(repo, catalog, owner, new StructureLifecycle(repo, owner), () -> 1_000);
            var hit = preview.interruptForDamage(row).thenCompose(ready -> health.damageAt(settings, ready,
                    new TowerHealth.Damage(1, 0), exact -> new TowerHealth.Admission(permit()), UUID.randomUUID(),
                    zero -> fail("A nonlethal hit should not compact"), 40));
            assertFalse(hit.isDone());
            assertEquals(PAYMENT.remainder(), inventory.live);
            assertEquals(PAYMENT.remainder(), inventory.saved);
            assertEquals(row, get(repo.tower(tower)).orElseThrow());

            debitCheckpoint.complete(witnessed ? Optional.of(REPAIR_DEBIT) : Optional.empty());
            var outcome = owner.drain(confirmation);
            if (witnessed) {
                assertEquals(RepairService.Outcome.RESTORED, outcome);
                settled = owner.drain(hit).settled();
                assertEquals(before.rowVersion() + 3, settled.rowVersion());
                assertEquals(2, settled.state().tower().hp());
                assertEquals(60, settled.state().tower().repairAfter());
                assertEquals(PaymentPhase.REFUNDED, get(repo.escrow(preview.operation())).orElseThrow().payment());
                assertEquals(PAYMENT.before(), inventory.live);
                assertEquals(PAYMENT.before(), inventory.saved);
                assertEquals(List.of(SaveStage.BEFORE, SaveStage.DEBIT, SaveStage.RESTORED), inventory.saves);
            } else {
                assertEquals(RepairService.Outcome.QUARANTINED, outcome);
                assertInstanceOf(RepositoryException.Conflict.class,
                        assertThrows(ExecutionException.class, () -> owner.drain(hit)).getCause());
                assertEquals(row, get(repo.tower(tower)).orElseThrow());
                assertEquals(PaymentPhase.RESERVED, get(repo.escrow(preview.operation())).orElseThrow().payment());
                assertEquals(PAYMENT.remainder(), inventory.live);
                assertEquals(PAYMENT.remainder(), inventory.saved);
            }
            assertEquals(1, inventory.debits);
        } finally {
            catalog.close();
            get(repo.closeAsync());
        }
        if (witnessed) {
            var exact = settled;
            get(open(file, saved -> saved.tower().equals(exact)).closeAsync());
        } else {
            assertPreservedHold(file, saved -> fail("Unproved debit and restoration remain held"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }
    }

    @Test void menuCancellationAfterReservationRestoresWithoutDispatchingNativeDebit() throws Exception {
        var file = directory.resolve("cancel-before-arm.db");
        var owner = new Owner();
        var repo = open(file, checkpoint -> fail("Empty store"));
        var catalog = new CatalogService(repo, owner, definition -> {}, published -> CompletableFuture.completedFuture(null));
        TowerSnapshot released;
        Operation rollback;
        try {
            var before = placeRepairTarget(repo, catalog);
            var tower = before.state().tower().id();
            var settings = catalog.current().orElseThrow();
            var inventory = new RepairSlot(owner);
            var service = new RepairService(repo, catalog, owner, () -> 1);
            var preview = owner.drain(service.preview(settings, before, inventory,
                    (observed, now) -> new RepairService.Authorization(ACTOR, SESSION, permit()))).orElseThrow();
            var result = preview.confirm();
            owner.run(); // Witness the source.
            owner.run(); // Authorize the reservation.
            owner.await(); // SQLite committed, owner authorization for the debit is queued.
            var id = preview.operation();
            assertEquals(PaymentPhase.RESERVED, get(repo.escrow(id)).orElseThrow().payment());
            assertEquals(0, get(repo.operation(id)).orElseThrow().rowVersion());
            preview.cancel();
            assertEquals(RepairService.Outcome.RESTORED, owner.drain(result));
            assertEquals(0, inventory.debits);
            assertEquals(List.of(SaveStage.BEFORE, SaveStage.RESTORED), inventory.saves);
            var escrow = get(repo.escrow(id)).orElseThrow();
            assertEquals(PaymentPhase.REFUNDED, escrow.payment());
            assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
            rollback = get(repo.operation(id)).orElseThrow();
            assertEquals(Phase.ROLLED_BACK, rollback.phase());
            assertEquals(2, rollback.rowVersion());
            released = get(repo.tower(tower)).orElseThrow();
            assertTrue(released.mutationReady());
            assertEquals(before.state(), released.state());
        } finally {
            catalog.close();
            get(repo.closeAsync());
        }
        var reopened = open(file, saved -> saved.tower().equals(released) && saved.interruptedRepair() == null);
        try {
            assertEquals(rollback, get(reopened.operation(rollback.intent().id())).orElseThrow());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableOrRevokedAnchorEvidenceLeavesNormalRepairIntact(boolean revoked) throws Exception {
        var file = directory.resolve("passive-anchor-fallback.db");
        var owner = new Owner();
        var repo = open(file, checkpoint -> fail("Empty store"));
        var catalog = new CatalogService(repo, owner, definition -> {}, published -> CompletableFuture.completedFuture(null));
        var released = new AtomicBoolean();
        try {
            var before = placeRepairTarget(repo, catalog);
            var inventory = new RepairSlot(owner);
            var anchorPermit = permit();
            if (revoked) anchorPermit.revoke();
            var service = new RepairService(repo, catalog, owner, () -> 1, operation ->
                    CompletableFuture.completedFuture(new RepairService.AnchorLease() {
                        @Override public CompletableFuture<RepairService.AnchorEvidence> recheck() {
                            return CompletableFuture.completedFuture(revoked
                                    ? new RepairService.AnchorEvidence("d".repeat(64), anchorPermit) : null);
                        }
                        @Override public void close() { released.set(true); }
                    }));
            var preview = owner.drain(service.preview(catalog.current().orElseThrow(), before, inventory,
                    (observed, now) -> new RepairService.Authorization(ACTOR, SESSION, permit()))).orElseThrow();
            assertEquals(RepairService.Outcome.COMMITTED, owner.drain(preview.confirm()));
            assertEquals(1, inventory.debits);
            assertEquals(List.of(SaveStage.BEFORE, SaveStage.DEBIT), inventory.saves);
            assertEquals(PaymentPhase.COMMITTED, get(repo.escrow(preview.operation())).orElseThrow().payment());
            assertTrue(released.get());
        } finally {
            catalog.close();
            get(repo.closeAsync());
        }
        get(open(file, saved -> saved.interruptedRepair() == null).closeAsync());
    }

    private enum RestorationCut { BEFORE_RESTORE, BEFORE_SAVE, AFTER_SAVE, SETTLED }

    @ParameterizedTest
    @EnumSource(RestorationCut.class)
    void interruptedRestorationKeepsTheTowerReservedUntilRefundSettlement(RestorationCut cut) throws Exception {
        var file = directory.resolve("restoration.db");
        var owner = new Owner();
        var repo = open(file, checkpoint -> fail("Empty store"));
        var catalog = new CatalogService(repo, owner, definition -> {}, published -> CompletableFuture.completedFuture(null));
        var inventory = new RepairSlot(owner);
        TowerSnapshot before;
        try {
            before = placeRepairTarget(repo, catalog);
            var tower = before.state().tower().id();
            var service = new RepairService(repo, catalog, owner, () -> 1);
            var preview = owner.drain(service.preview(catalog.current().orElseThrow(), before, inventory,
                    (observed, now) -> inventory.debits == 0
                            ? new RepairService.Authorization(ACTOR, SESSION, permit()) : null)).orElseThrow();
            var result = preview.confirm();
            while (!inventory.saves.contains(SaveStage.DEBIT)) {
                owner.await();
                owner.run();
            }
            owner.await();
            owner.run(); // Revalidation denies settlement after the witnessed debit.
            owner.await(); // RECONCILING committed, restore queued.
            if (cut != RestorationCut.BEFORE_RESTORE) owner.run();
            if (cut == RestorationCut.AFTER_SAVE || cut == RestorationCut.SETTLED) {
                owner.await(); // The writer may still be attaching the restoration continuation.
                owner.run();
            }
            boolean settled = cut == RestorationCut.SETTLED;
            if (settled) assertEquals(RepairService.Outcome.RESTORED, owner.drain(result));
            else {
                owner.await();
                assertFalse(result.isDone());
            }

            assertEquals(1, inventory.debits);
            assertEquals(cut == RestorationCut.BEFORE_RESTORE ? PAYMENT.remainder() : PAYMENT.before(), inventory.live);
            boolean saved = cut == RestorationCut.AFTER_SAVE || settled;
            assertEquals(saved ? PAYMENT.before() : PAYMENT.remainder(), inventory.saved);
            assertEquals(saved ? List.of(SaveStage.BEFORE, SaveStage.DEBIT, SaveStage.RESTORED)
                    : List.of(SaveStage.BEFORE, SaveStage.DEBIT), inventory.saves);
            var id = preview.operation();
            var operation = get(repo.operation(id)).orElseThrow();
            assertEquals(settled ? Phase.ROLLED_BACK : Phase.RECONCILING, operation.phase());
            assertEquals(settled ? 4 : 3, operation.rowVersion());
            var escrow = get(repo.escrow(id)).orElseThrow();
            assertEquals(settled ? PaymentPhase.REFUNDED : PaymentPhase.RESERVED, escrow.payment());
            assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
            assertEquals(settled ? 1 : 0, escrow.rowVersion());
            var current = get(repo.tower(tower)).orElseThrow();
            assertEquals(settled ? null : id, current.activeOperation());
            assertEquals(before.state(), current.state());
        } finally {
            catalog.close();
            get(repo.closeAsync());
        }
        if (cut == RestorationCut.SETTLED) {
            get(open(file, checkpoint -> checkpoint.tower().mutationReady()
                    && checkpoint.tower().state().equals(before.state())).closeAsync());
        } else {
            assertPreservedHold(file, checkpoint -> fail("Restoration cannot use the observed-debit witness"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }
    }

    @Test void onlyTheFirstAuthorizedArmCanEnableNativeDebit() throws Exception {
        var file = directory.resolve("armed-repair.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        try {
            var pending = placedRepair(repo);
            var id = pending.intent().id();
            assertEquals(4, pending.intent().effects().version());
            assertEquals(0, pending.rowVersion());
            assertThrows(ExecutionException.class, () -> get(repo.advanceOperation(id, 0,
                    Phase.INTENT, Phase.EFFECTS_APPLIED, "Skipped debit authorization")));
            var revoked = permit();
            revoked.revoke();
            assertThrows(ExecutionException.class, () -> get(repo.armNativeRepairDebit(pending, revoked)));
            assertEquals(pending, get(repo.operation(id)).orElseThrow());
            var armed = get(repo.armNativeRepairDebit(pending, permit()));
            assertEquals(Phase.INTENT, armed.phase());
            assertEquals(1, armed.rowVersion());
            assertEquals(pending.intent(), armed.intent());
            assertNotEquals(pending.evidence(), armed.evidence());
            assertThrows(ExecutionException.class, () -> get(repo.armNativeRepairDebit(pending, permit())));
            assertThrows(ExecutionException.class, () -> get(repo.armNativeRepairDebit(armed, permit())));
            assertEquals(armed, get(repo.operation(id)).orElseThrow());
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, saved -> fail("An armed debit might already have run"),
                NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    @Test void matchingSavedRemainderIsDiagnosticOnlyAndRetainsTheReservation() throws Exception {
        var file = Files.createDirectory(directory.resolve("native-runtime")).resolve("lanterns.db");
        var debit = observedDebit(file);
        byte[] before = Files.readAllBytes(file);
        var initial = new AtomicReference<NativePortableCustody.Checkpoint>();
        var checked = new AtomicBoolean();
        var witness = new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                assertTrue(initial.compareAndSet(null, checkpoint));
                assertEquals(new NativePortableCustody.InterruptedRepair(debit, PAYMENT, REPAIR_BEFORE, null),
                        checkpoint.interruptedRepair());
                assertTrue(checkpoint.interruptedRepair().debitObserved());
                assertEquals(debit.before(), checkpoint.tower().state());
                assertEquals(debit.intent().id(), checkpoint.tower().activeOperation());
                assertNotNull(checkpoint.placed());
                return true;
            }

            @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) {
                assertSame(initial.get(), checkpoint);
                return checked.compareAndSet(false, true);
            }
        };
        var cells = new CompletableFuture<Set<Cell>>();
        var runtime = new NativeCatalogRuntime(directory, new CleanupInspection(true, true, Set.of()),
                Runnable::run, new Owner(), false, reserved -> {
                    cells.complete(reserved);
                    return CompletableFuture.completedFuture(true);
                }, witness);
        try {
            assertEquals(NativeCatalogRuntime.Result.UNAVAILABLE, get(runtime.startup()));
            assertTrue(checked.get());
            assertNull(runtime.owner());
            assertTrue(get(cells).contains(new Cell(WORLD, 4, 70, 4)));
            String status = runtime.status(true);
            assertTrue(status.contains("saved slot matches the expected repair remainder"), status);
            assertTrue(status.contains("recorded native cells guarded"));
            assertTrue(status.contains("native gameplay unavailable"));
            assertFalse(status.contains(PAYMENT.contributor().toString()));
            assertThrows(ExecutionException.class, () -> open(file, saved -> fail("Owner lease is retained")));
            assertArrayEquals(before, Files.readAllBytes(file));
        } finally {
            get(runtime.stop());
        }
        assertArrayEquals(before, Files.readAllBytes(file));
        assertPreservedHold(file, saved -> false, NativeStartupHold.Reason.PENDING_OPERATIONS);
        assertPreservedHold(file, saved -> true, NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE operations SET effects_version=3,effects=replace(effects,'repair-v4:','repair-v3:'),row_version=1 WHERE kind='repair-payment'",
            "UPDATE operations SET row_version=1 WHERE kind='repair-payment'",
            "UPDATE operations SET evidence='Observed debit' WHERE kind='repair-payment'",
            "UPDATE operations SET phase='RECONCILING' WHERE kind='repair-payment'",
            "UPDATE operations SET effects=substr(effects,1,length(effects)-1)||'0' WHERE kind='repair-payment'",
            "UPDATE repair_escrows SET contributor='00000000-0000-0000-0000-000000000003'",
            "UPDATE repair_escrows SET payment='REFUNDED'",
            "UPDATE repair_escrows SET row_version=1",
            "DELETE FROM repair_escrows"
    })
    void invalidOrLegacyDebitCannotReachTheRemainderWitness(String update) throws Exception {
        var file = directory.resolve("ambiguous-debit.db");
        observedDebit(file);
        try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
            assertEquals(1, sql.executeUpdate(update));
        }
        assertPreservedHold(file, saved -> fail("Unverified debit"), NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    private static Operation observedDebit(Path file) throws Exception {
        var repo = open(file, saved -> fail("Empty store"));
        try {
            var armed = get(repo.armNativeRepairDebit(placedRepair(repo), permit()));
            var id = armed.intent().id();
            var debit = get(repo.advanceOperation(id, armed.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED, "Observed debit"));
            assertEquals(2, debit.rowVersion());
            assertEquals(0, debit.before().tower().hp());
            var escrow = get(repo.escrow(id)).orElseThrow();
            assertEquals(PaymentPhase.RESERVED, escrow.payment());
            assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
            return debit;
        } finally {
            get(repo.closeAsync());
        }
    }

    @Test void unarmedRepairRequiresTwoMatchingProofsAndRollsBackExactlyOnce() throws Exception {
        var file = directory.resolve("unarmed-repair.db");
        var pending = interruptedRepair(file);
        var id = pending.intent().id();
        var tower = pending.intent().towerId();
        assertPreservedHold(file, saved -> false, NativeStartupHold.Reason.PENDING_OPERATIONS);
        assertPreservedHold(file, saved -> true, NativeStartupHold.Reason.PENDING_OPERATIONS);
        var initial = new AtomicReference<NativePortableCustody.Checkpoint>();
        var finalCheck = new AtomicBoolean();
        var repo = open(file, new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) {
                assertTrue(initial.compareAndSet(null, checkpoint));
                assertEquals(new NativePortableCustody.InterruptedRepair(pending, PAYMENT, REPAIR_BEFORE, null),
                        checkpoint.interruptedRepair());
                assertFalse(checkpoint.interruptedRepair().debitObserved());
                assertEquals(pending.before(), checkpoint.tower().state());
                assertEquals(id, checkpoint.tower().activeOperation());
                assertNotNull(checkpoint.placed());
                assertNull(checkpoint.interruptedPickup());
                return true;
            }

            @Override public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) {
                assertSame(initial.get(), checkpoint);
                return finalCheck.compareAndSet(false, true);
            }
        });
        Operation rollback;
        TowerSnapshot released;
        Escrow escrow;
        try {
            assertTrue(finalCheck.get());
            assertTrue(repo.resumedWorldCustody());
            released = get(repo.tower(tower)).orElseThrow();
            assertEquals(pending.before(), released.state());
            assertTrue(released.mutationReady());
            assertEquals(pending.intent().expectedRowVersion() + 2, released.rowVersion());
            rollback = get(repo.operation(id)).orElseThrow();
            assertEquals(pending.intent(), rollback.intent());
            assertEquals(Phase.ROLLED_BACK, rollback.phase());
            assertEquals(2, rollback.rowVersion());
            assertTrue(rollback.evidence().startsWith("repair-native-unarmed-v1:" + REPAIR_BEFORE + ":"));
            escrow = get(repo.escrow(id)).orElseThrow();
            assertEquals(PaymentPhase.REFUNDED, escrow.payment());
            assertEquals(HpPhase.NOT_APPLIED, escrow.hpPhase());
            assertEquals(1, escrow.rowVersion());
            assertThrows(ExecutionException.class, () -> get(repo.armNativeRepairDebit(pending, permit())));
        } finally {
            get(repo.closeAsync());
        }
        var retry = open(file, saved -> saved.interruptedRepair() == null && saved.tower().equals(released));
        try {
            assertEquals(rollback, get(retry.operation(id)).orElseThrow());
            assertEquals(escrow, get(retry.escrow(id)).orElseThrow());
            assertEquals(PaymentPhase.COMMITTED, finishRepair(retry, tower, false, false).payment());
        } finally {
            get(retry.closeAsync());
        }
        get(open(file, saved -> saved.tower().state().tower().hp() == 3).closeAsync());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE operations SET effects_version=3,effects=replace(effects,'repair-v4:','repair-v3:') WHERE kind='repair-payment'",
            "UPDATE operations SET evidence='Intent recorded; world effects unverified' WHERE kind='repair-payment'",
            "UPDATE operations SET phase='RECONCILING',row_version=1 WHERE kind='repair-payment'",
            "UPDATE operations SET effects=substr(effects,1,length(effects)-1)||'0' WHERE kind='repair-payment'",
            "UPDATE repair_escrows SET row_version=1",
            "UPDATE repair_escrows SET payment='REFUNDED'",
            "DELETE FROM repair_escrows"
    })
    void ambiguousRepairCannotReachTheStartupWitness(String update) throws Exception {
        var file = directory.resolve("ambiguous-repair.db");
        interruptedRepair(file);
        try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
            assertEquals(1, sql.executeUpdate(update));
        }
        assertPreservedHold(file, saved -> fail("Ambiguous debit evidence"), NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    private static Operation interruptedRepair(Path file) throws Exception {
        var repo = open(file, saved -> fail("Empty store"));
        try {
            return placedRepair(repo);
        } finally {
            get(repo.closeAsync());
        }
    }

    @Test void matchedVersionFiveNativeStoreMigratesWithoutReplayingPlacement() throws Exception {
        var file = directory.resolve("stock-migration.db");
        var old = open(file, checkpoint -> fail("Empty store"));
        TowerSnapshot repaired;
        Escrow escrow;
        try {
            var delivery = awardForRepair(old);
            completeNativeStructure(old, nativePlacementIntent(old, delivery.tower(),
                    new Position(WORLD, 4, 70, 4, "north"), ACTIVE, ACTOR, 0));
            escrow = finishRepair(old, delivery.tower(), false, true);
            repaired = get(old.tower(delivery.tower())).orElseThrow();
        } finally {
            get(old.closeAsync());
        }
        try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
            sql.execute("DROP TABLE stock_repair_deposits");
            sql.execute("DELETE FROM schema_migrations WHERE version=6");
            sql.execute("PRAGMA user_version=5");
        }
        var migrated = open(file, checkpoint -> checkpoint.placed() != null);
        try {
            assertEquals(repaired, get(migrated.tower(repaired.state().tower().id())).orElseThrow());
            assertEquals(escrow, get(migrated.escrow(escrow.operation())).orElseThrow());
            assertTrue(get(migrated.stockRepairDeposit(ACTOR)).isEmpty());
        } finally {
            get(migrated.closeAsync());
        }
        var reopened = open(file, checkpoint -> checkpoint.placed() != null);
        try {
            assertEquals(repaired, get(reopened.tower(repaired.state().tower().id())).orElseThrow());
            assertEquals(escrow, get(reopened.escrow(escrow.operation())).orElseThrow());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void stockDepositRepairsOnceAndArmedRefundNeverRepeatsWithoutProof() throws Exception {
        var file = directory.resolve("stock-deposit.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        var stack = new ResourceBytes(new byte[]{1, 2, 3});
        String hash = "b".repeat(64);
        UUID tower;
        StockRepairDeposit armed;
        try {
            var delivery = awardForRepair(repo);
            tower = delivery.tower();
            completeNativeStructure(repo, nativePlacementIntent(repo, tower,
                    new Position(WORLD, 4, 70, 4, "north"), ACTIVE, ACTOR, 0));
            var before = get(repo.tower(tower)).orElseThrow();
            var pending = get(repo.beginStockRepairDeposit(UUID.randomUUID(), ACTOR, "minecraft:iron_ingot",
                    2, stack, new CommitPermit()));
            assertThrows(ExecutionException.class, () -> get(repo.beginStockRepairDeposit(UUID.randomUUID(), ACTOR,
                    "minecraft:iron_ingot", 2, stack, new CommitPermit())));
            assertThrows(ExecutionException.class, () -> get(repo.spendStockRepairDeposit(pending, before,
                    1, 10_000, new CommitPermit())));
            var funded = get(repo.settleStockRepairTransfer(pending,
                    new StockRepairDeposit.TransferEvidence(ACTOR, pending.marker(), hash), new CommitPermit()));
            var stalePermit = new CommitPermit();
            stalePermit.revoke();
            assertThrows(ExecutionException.class, () -> get(repo.spendStockRepairDeposit(funded, before,
                    1, 10_000, stalePermit)));
            var receipt = get(repo.spendStockRepairDeposit(funded, before, 1, 10_000, new CommitPermit()));
            var repaired = get(repo.tower(tower)).orElseThrow();
            assertEquals(receipt.intent().after(), repaired.state());
            assertTrue(repaired.state().tower().hp() > before.state().tower().hp());
            assertThrows(ExecutionException.class, () -> get(repo.spendStockRepairDeposit(funded, repaired,
                    1, 10_000, new CommitPermit())));
            assertEquals(repaired, get(repo.tower(tower)).orElseThrow());
            var next = get(repo.beginStockRepairDeposit(UUID.randomUUID(), ACTOR, "minecraft:iron_ingot",
                    1, stack, new CommitPermit()));
            var held = get(repo.settleStockRepairTransfer(next,
                    new StockRepairDeposit.TransferEvidence(ACTOR, next.marker(), hash), new CommitPermit()));
            var refund = get(repo.beginStockRepairRefund(held, UUID.randomUUID(), new CommitPermit()));
            armed = get(repo.armStockRepairRefund(refund, new CommitPermit()));
        } finally {
            get(repo.closeAsync());
        }
        var after = open(file, verified -> {
            assertNotNull(verified.placed());
            return true;
        });
        try {
            assertEquals(armed, get(after.stockRepairDeposit(ACTOR)).orElseThrow());
            var absent = new StockRepairDeposit.TransferEvidence(ACTOR, null, hash);
            assertThrows(ExecutionException.class, () -> get(after.settleStockRepairTransfer(armed, absent, new CommitPermit())));
            var saved = new StockRepairDeposit.TransferEvidence(ACTOR, armed.marker(), hash);
            assertEquals(StockRepairDeposit.Phase.REFUNDED,
                    get(after.settleStockRepairTransfer(armed, saved, new CommitPermit())).phase());
            assertThrows(ExecutionException.class, () -> get(after.settleStockRepairTransfer(armed, saved, new CommitPermit())));
            assertTrue(get(after.stockRepairDeposit(ACTOR)).isEmpty());
        } finally {
            get(after.closeAsync());
        }
    }

    private static Operation placedRepair(SqliteRepository repo) throws Exception {
        var delivery = awardForRepair(repo);
        completeNativeStructure(repo,
                nativePlacementIntent(repo, delivery.tower(), new Position(WORLD, 4, 70, 4, "north"), ACTIVE, ACTOR, 0));
        return beginRepair(repo, delivery.tower());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE operations SET evidence='repair-save-v1:debit:'||substr(evidence,29,64) WHERE kind='repair-payment'",
            "UPDATE operations SET evidence=substr(evidence,1,length(evidence)-1)||CASE substr(evidence,-1) WHEN '0' THEN '1' ELSE '0' END WHERE kind='repair-payment'",
            "UPDATE operations SET row_version=2.5 WHERE kind='repair-payment'",
            "UPDATE repair_escrows SET contributor='00000000-0000-0000-0000-000000000003'",
            "UPDATE repair_escrows SET payment='REFUNDED',hp_phase='NOT_APPLIED'",
            "DELETE FROM repair_escrows",
            "INSERT INTO repair_escrows SELECT p.id,e.tower_id,e.deployment_revision,e.contributor,e.resource_format,e.resources,e.payment,e.hp_phase,e.row_version,e.payload_version FROM repair_escrows e,operations p WHERE p.kind='structure-place'"
    })
    void mismatchedNativeRepairReceiptOrEscrowHoldsBeforePaperInspection(String update) throws Exception {
        var file = directory.resolve("repair-mismatch.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        try {
            var delivery = awardForRepair(repo);
            completeNativeStructure(repo,
                    nativePlacementIntent(repo, delivery.tower(), new Position(WORLD, 4, 70, 4, "north"), ACTIVE, ACTOR, 0));
            finishRepair(repo, delivery.tower(), false, false);
        } finally {
            get(repo.closeAsync());
        }
        try (var writer = SqliteTestConnections.open(file); var sql = writer.createStatement()) {
            assertEquals(1, sql.executeUpdate(update));
        }
        assertPreservedHold(file, saved -> fail("Inconsistent terminal repair must remain on hold"));
    }

    @Test void aCoherentButUnboundHpEditCannotReplayACompletedRepair() throws Exception {
        var file = directory.resolve("repair-hp-edit.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        try {
            var delivery = awardForRepair(repo);
            var position = new Position(WORLD, 4, 70, 4, "north");
            var intent = nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0);
            var placement = get(repo.beginStructureIntent(intent, 1));
            var unbound = new Escrow(intent.id(), intent.towerId(), 0, ACTOR, 1, PAYMENT.debit(),
                    PaymentPhase.RESERVED, HpPhase.NOT_APPLIED, 0);
            assertThrows(ExecutionException.class, () -> get(repo.saveEscrow(unbound, -1, placement.rowVersion())));
            var applied = get(repo.advanceOperation(intent.id(), placement.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Effect verified"));
            get(repo.completeStructureOperation(intent.id(), applied.rowVersion(), 1, VERIFIED_STRUCTURE, permit()));
            finishRepair(repo, delivery.tower(), false, false);
        } finally {
            get(repo.closeAsync());
        }
        try (var writer = SqliteTestConnections.open(file); var sql = writer.createStatement()) {
            var snapshot = sql.executeQuery("SELECT after_state FROM operations WHERE kind='repair-payment'");
            assertTrue(snapshot.next());
            var after = ByteBuffer.wrap(snapshot.getBytes(1));
            snapshot.close();
            // Snapshot header, UUID, and length-prefixed variant precede the HP double.
            int hp = 4 + 16 + 4 + after.getInt(20);
            assertEquals(3.0, after.getDouble(hp));
            after.putDouble(hp, 4.0);
            try (var update = writer.prepareStatement("UPDATE operations SET after_state=? WHERE kind='repair-payment'")) {
                update.setBytes(1, after.array());
                assertEquals(1, update.executeUpdate());
            }
            assertEquals(1, sql.executeUpdate("UPDATE towers SET hp=4"));
        }
        assertPreservedHold(file, saved -> fail("The terminal receipt binds the exact quoted HP"));
    }

    @Test void placedCheckpointAfterRetrievalKeepsBothInventorySources() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        var position = new Position(WORLD, 20, 70, 4, "north");
        var secondActive = new ResourceBytes(new byte[]{4});
        try {
            var delivery = award(repo, true);
            retrieve(repo, delivery.tower());
            completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, secondActive, ACTOR, 8));
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(5, saved.history().size());
            assertEquals(1, saved.cycles().size());
            assertEquals(GROUND, saved.item());
            assertEquals(4, saved.cycles().getLast().pickupSource().slot());
            assertEquals(secondActive, saved.placed().source().bytes());
            assertEquals(8, saved.placed().source().slot());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void reopensTheExactSettledGroundDropAndFinishesPickup() throws Exception {
        var file = directory.resolve("settled-drop.db");
        var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
        var position = new Position(WORLD, 20, 70, 4, "north");
        UUID placer = UUID.randomUUID();
        Operation placement;
        Operation breaking;
        try {
            var delivery = award(repo, true);
            placement = completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, placer, 7));
            breaking = completeNativeStructure(repo, nativeBreakIntent(repo, delivery.tower()));
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> checkpoint.dropped() == null);
        byte[] settled = Files.readAllBytes(file);
        var inspected = open(file, checkpoint -> checkpoint.dropped() != null);
        try {
            assertTrue(inspected.resumedWorldCustody());
            get(inspected.catalog());
        } finally {
            get(inspected.closeAsync());
        }
        assertArrayEquals(settled, Files.readAllBytes(file));

        var observed = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, observed::complete);
        try {
            var saved = get(observed);
            assertEquals(3, saved.history().size());
            assertFalse(saved.retrieved());
            assertNull(saved.placed());
            assertEquals(placement, saved.dropped().placement().placement());
            assertEquals(HELMET, saved.dropped().placement().helmet());
            assertEquals(breaking, saved.dropped().breaking());
            assertEquals(breaking.intent().after(), saved.tower().state());
            assertEquals(placer, saved.holder());
            assertEquals(7, saved.slot());
            assertEquals(ACTIVE, saved.item());
            pickUp(reopened, breaking.intent().towerId(), position, GROUND, 4);
        } finally {
            get(reopened.closeAsync());
        }
        get(open(file, saved -> saved.retrieved() && saved.dropped() == null && GROUND.equals(saved.item())).closeAsync());
    }

    @ParameterizedTest
    @ValueSource(strings = {"despawn", "damage-FIRE", "damage-FIRE_TICK", "damage-LAVA", "damage-HOT_FLOOR"})
    void commitsIntentionalLossOfAResumedDropOnceWithoutReissuingTheAward(String cause) throws Exception {
        var file = directory.resolve("loss.db");
        var position = new Position(WORLD, 20, 70, 4, "north");
        var created = open(file, checkpoint -> fail("An empty store has no native custody"));
        CampaignDelivery delivery;
        try {
            delivery = award(created, true);
            completeNativeStructure(created, nativePlacementIntent(created, delivery.tower(), position, ACTIVE, ACTOR, 0));
            completeNativeStructure(created, nativeBreakIntent(created, delivery.tower()));
        } finally {
            get(created.closeAsync());
        }
        var repo = open(file, checkpoint -> checkpoint.dropped() != null);
        var owner = new Owner();
        try (var lifecycle = new ItemLifecycle(repo, owner)) {
            var custody = get(repo.groundDamage(delivery.tower())).orElseThrow();
            assertEquals(GroundLossPolicy.NATIVE_STRUCTURE, custody.policy());
            var settled = custody.tower();
            var tower = settled.state().tower();
            UUID drop = settled.state().ground().entity();
            var present = new AtomicBoolean(true);
            var effects = new ItemLifecycle.Effects() {
                @Override public boolean apply(ItemLifecycle.Claim claim) {
                    owner.assertOwner();
                    assertEquals(drop, claim.operation().before().ground().entity());
                    assertTrue(present.compareAndSet(true, false), "The physical drop must be removed only once");
                    return true;
                }

                @Override public boolean verify(ItemLifecycle.Claim claim) {
                    owner.assertOwner();
                    return !present.get();
                }
            };
            for (String reason : List.of("damage-VOID", "damage-BLOCK_EXPLOSION", "damage-fire", "external-removal-DESPAWN", "Despawn")) {
                var rejected = lossRequest(tower, drop, anchor(position), reason);
                assertEquals(ItemLifecycle.Outcome.REJECTED, owner.drain(lifecycle.execute(rejected, effects)).outcome());
                assertTrue(get(repo.operation(rejected.operation())).isEmpty());
            }
            var wrongChunk = lossRequest(tower, drop, ANCHOR, cause);
            assertEquals(ItemLifecycle.Outcome.REJECTED, owner.drain(lifecycle.execute(wrongChunk, effects)).outcome());
            assertTrue(get(repo.operation(wrongChunk.operation())).isEmpty());
            var wrongDrop = lossRequest(tower, UUID.randomUUID(), anchor(position), cause);
            assertEquals(ItemLifecycle.Outcome.REJECTED, owner.drain(lifecycle.execute(wrongDrop, effects)).outcome());
            assertTrue(get(repo.operation(wrongDrop.operation())).isEmpty());
            assertEquals(settled, get(repo.tower(delivery.tower())).orElseThrow());
            assertTrue(present.get());

            var request = lossRequest(tower, drop, anchor(position), cause);
            var committed = owner.drain(lifecycle.execute(request, effects));
            assertEquals(ItemLifecycle.Outcome.COMMITTED, committed.outcome());
            assertEquals(committed, owner.drain(lifecycle.execute(request, effects)));
            var stale = lossRequest(tower, drop, anchor(position), cause);
            assertEquals(ItemLifecycle.Outcome.REJECTED, owner.drain(lifecycle.execute(stale, effects)).outcome());
            assertFalse(present.get());
            assertTrue(get(repo.operation(stale.operation())).isEmpty());
            var lost = get(repo.tower(delivery.tower())).orElseThrow();
            assertEquals(Form.LOST, lost.state().tower().form());
            assertEquals(tower.id(), lost.state().tower().id());
            assertEquals(tower.generation() + 1, lost.state().tower().generation());
            assertEquals(tower.deploymentRevision(), lost.state().tower().deploymentRevision());
            assertNull(lost.state().ground());
            assertTrue(lost.mutationReady());
            var receipt = get(repo.operation(request.operation())).orElseThrow();
            assertEquals(Phase.COMPLETE, receipt.phase());
            assertEquals(new Document(1, cause), RecoveryEnvelope.decode(receipt.intent().effects()).orElseThrow().original());
            assertEquals(lost.state(), receipt.intent().after());
            var award = get(repo.recordCampaignAward("welcome", ACTOR, "test", 1, 1, permit()));
            assertEquals(AwardStatus.DELIVERED, award.award().status());
            assertEquals(List.of(delivery.tower()), get(repo.awardTowerIds(delivery.award(), null, 5)));
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("Terminal loss is not a resumable checkpoint"));
    }

    @Test void recoversAnUntouchedPickupAndStillHasRoomForTheFreshPickup() throws Exception {
        var file = directory.resolve("pickup-at-capacity.db");
        var position = new Position(WORLD, 4, 70, 4, "north");
        UUID picker = UUID.randomUUID();
        var fixture = interruptedPickup(file, position, picker, 5, Phase.INTENT);
        var pending = fixture.operation();
        var initial = new AtomicReference<NativePortableCustody.Checkpoint>();
        var finalCheck = new AtomicBoolean();
        assertPreservedHold(file, checkpoint -> true, NativeStartupHold.Reason.PENDING_OPERATIONS);
        var reopened = open(file, pickupRecovery(checkpoint -> {
            assertTrue(initial.compareAndSet(null, checkpoint));
            assertEquals(pending, checkpoint.interruptedPickup().operation());
            assertEquals(new RecoveryEnvelope.Inventory(picker, 4, GROUND, null),
                    checkpoint.interruptedPickup().destination());
            assertEquals(ACTOR, checkpoint.holder());
            assertEquals(pending.before(), checkpoint.tower().state());
            assertEquals(pending.intent().id(), checkpoint.tower().activeOperation());
            assertEquals(5, checkpoint.cycles().size());
            assertEquals(1, checkpoint.rollbacks().size());
            assertTrue(checkpoint.pickupRollbacks().isEmpty());
            return true;
        }, checkpoint -> {
            assertTrue(finalCheck.compareAndSet(false, true));
            assertSame(initial.get(), checkpoint);
            return true;
        }));
        Operation rollback;
        try {
            assertTrue(finalCheck.get());
            assertTrue(reopened.resumedWorldCustody());
            var saved = get(reopened.tower(fixture.delivery().tower())).orElseThrow();
            assertEquals(pending.before(), saved.state());
            assertEquals(pending.intent().expectedRowVersion() + 2, saved.rowVersion());
            assertTrue(saved.mutationReady());
            rollback = get(reopened.operation(pending.intent().id())).orElseThrow();
            assertEquals(Phase.ROLLED_BACK, rollback.phase());
            assertEquals(2, rollback.rowVersion());
            assertEquals(pending.intent(), rollback.intent());
        } finally {
            get(reopened.closeAsync());
        }
        var retry = open(file, checkpoint -> {
            assertNull(checkpoint.interruptedPickup());
            assertEquals(List.of(rollback), checkpoint.pickupRollbacks().stream()
                    .map(NativePortableCustody.InterruptedPickup::operation).toList());
            return true;
        });
        try {
            pickUp(retry, fixture.delivery().tower(), position, GROUND, 4);
        } finally {
            get(retry.closeAsync());
        }
        var portable = open(file, checkpoint -> {
            assertTrue(checkpoint.retrieved());
            assertEquals(19, checkpoint.tower().state().tower().generation());
            assertEquals(rollback, checkpoint.pickupRollbacks().getFirst().operation());
            return true;
        });
        get(portable.closeAsync());
    }

    @Test void failedFinalPickupCheckPreservesBytesAndOwnerLease() throws Exception {
        var file = directory.resolve("pickup-second-witness.db");
        fixturePickup(file, Phase.INTENT);
        byte[] before = Files.readAllBytes(file);
        var hold = new AtomicReference<SqliteRepository.HeldReservations>();
        var sawFinal = new AtomicBoolean();
        var witness = pickupRecovery(checkpoint -> true, checkpoint -> {
            sawFinal.set(true);
            throw new java.util.concurrent.TimeoutException("Final save witness unavailable");
        });
        var failure = assertThrows(ExecutionException.class,
                () -> get(SqliteRepository.openNativePortable(file, 8, hold::set, witness)));
        assertEquals(NativeStartupHold.Reason.PENDING_OPERATIONS,
                assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
        assertTrue(sawFinal.get());
        assertNotNull(hold.get());
        assertFalse(hold.get().cells().isEmpty());
        try {
            assertThrows(ExecutionException.class, () -> open(file, checkpoint -> fail("Owner lease is retained")));
            assertArrayEquals(before, Files.readAllBytes(file));
        } finally {
            get(hold.get().closeAsync());
        }
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test void nonIntentAndRepeatedInterruptedPickupsStayHeld() throws Exception {
        for (Phase phase : List.of(Phase.EFFECTS_APPLIED, Phase.RECONCILING)) {
            var file = directory.resolve("pickup-" + phase + ".db");
            fixturePickup(file, phase);
            assertPreservedHold(file, checkpoint -> fail("Physical effects may already have started"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }

        var file = directory.resolve("pickup-interrupted-again.db");
        var fixture = fixturePickup(file, Phase.INTENT);
        var reopened = open(file, pickupRecovery(checkpoint -> true, checkpoint -> true));
        try {
            get(reopened.beginIntent(pickupIntent(reopened, fixture.delivery().tower(),
                    new Position(WORLD, 4, 70, 4, "north"), GROUND, ACTOR, 4)));
        } finally {
            get(reopened.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("This ground generation already used startup rollback"),
                NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    @Test void legacyAndArmedPickupIntentsStayHeldBeforeTheWitness() throws Exception {
        for (boolean armed : List.of(false, true)) {
            var file = directory.resolve("pickup-fence-hold-" + armed + ".db");
            var position = new Position(WORLD, 4, 70, 4, "north");
            var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
            try {
                var drop = createGround(repo, position);
                var pickup = get(repo.beginIntent(pickupIntent(repo, drop.tower(), position, GROUND, ACTOR, 4)));
                if (armed) {
                    assertThrows(ExecutionException.class, () -> get(repo.advanceOperation(pickup.intent().id(), 0,
                            Phase.INTENT, Phase.EFFECTS_APPLIED, "No owner proof")));
                    var admitted = get(repo.armNativePickupEffects(pickup));
                    assertEquals(Phase.INTENT, admitted.phase());
                    assertEquals(1, admitted.rowVersion());
                    assertEquals(pickup.intent(), admitted.intent());
                    assertThrows(ExecutionException.class, () -> get(repo.armNativePickupEffects(pickup)));
                    assertThrows(ExecutionException.class, () -> get(repo.armNativePickupEffects(admitted)));
                    assertEquals(admitted, get(repo.operation(pickup.intent().id())).orElseThrow());
                    assertEquals(3, get(repo.tower(drop.tower())).orElseThrow().state().tower().generation());
                }
            } finally {
                get(repo.closeAsync());
            }
            if (!armed) {
                try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
                    assertEquals(1, sql.executeUpdate("UPDATE operations SET evidence='Intent recorded; world effects unverified'"
                            + " WHERE kind='item-pickup'"));
                }
            }
            assertPreservedHold(file, checkpoint -> fail("Pickup has no proof that effects never started"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }
    }

    @Test void savedPickupCanMoveWithoutDroppingItsWorldHistory() throws Exception {
        var file = directory.resolve("pickup-handoff.db");
        var position = new Position(WORLD, 4, 70, 4, "north");
        var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
        UUID tower;
        try {
            var drop = createGround(repo, position);
            tower = drop.tower();
            var intent = pickupIntent(repo, drop.tower(), position, GROUND, ACTOR, 4);
            var armed = get(repo.armNativePickupEffects(get(repo.beginIntent(intent))));
            var applied = get(repo.advanceOperation(intent.id(), armed.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Effect verified"));
            get(repo.completeOperation(intent.id(), applied.rowVersion(), "Effect completed"));
            String hash = "a".repeat(64);
            assertThrows(ExecutionException.class, () -> get(repo.acknowledgePickupSave(intent.id(), ACTOR, 5, hash)));
            get(repo.acknowledgePickupSave(intent.id(), ACTOR, 4, hash));
            assertThrows(ExecutionException.class, () -> get(repo.acknowledgePickupSave(intent.id(), ACTOR, 4, hash)));
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, checkpoint -> {
            assertTrue(checkpoint.confirmedPickup());
            assertEquals(1, checkpoint.cycles().size());
            return true;
        });
        UUID recipient = UUID.randomUUID();
        try {
            var target = new Position(WORLD, 7, 70, 4, "north");
            var placement = nativePlacementIntent(reopened, tower, target, GROUND, recipient, 2);
            var stale = nativePlacementIntent(reopened, tower, target, GROUND, ACTOR, 4);
            completeNativeStructure(reopened, placement);
            assertThrows(ExecutionException.class, () -> get(reopened.beginStructureIntent(stale, 1)));
        } finally {
            get(reopened.closeAsync());
        }
        var placed = open(file, checkpoint -> {
            assertFalse(checkpoint.confirmedPickup());
            assertEquals(recipient, checkpoint.holder());
            assertEquals(2, checkpoint.slot());
            assertNotNull(checkpoint.placed());
            return true;
        });
        get(placed.closeAsync());
        try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE operations SET evidence='invalid' WHERE kind='item-pickup'"));
        }
        assertPreservedHold(file, checkpoint -> fail("Malformed save receipt must not authorize a handoff"));
    }

    @Test void completedLegacyAndArmedPickupsRetainPortableRestartAdmission() throws Exception {
        for (boolean legacy : List.of(false, true)) {
            var file = directory.resolve("pickup-completed-" + legacy + ".db");
            var position = new Position(WORLD, 4, 70, 4, "north");
            var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
            CampaignDelivery drop;
            try {
                drop = createGround(repo, position);
                pickUp(repo, drop.tower(), position, GROUND, 4);
            } finally {
                get(repo.closeAsync());
            }
            if (legacy) {
                try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
                    assertEquals(1, sql.executeUpdate("UPDATE operations SET row_version=2,"
                            + " evidence='Item effect verification complete; not a player/chunk save transaction'"
                            + " WHERE kind='item-pickup'"));
                }
            }
            var reopened = open(file, checkpoint -> {
                assertEquals(Form.PORTABLE, checkpoint.tower().state().tower().form());
                assertEquals(drop.tower(), checkpoint.tower().state().tower().id());
                assertFalse(checkpoint.confirmedPickup());
                assertEquals(legacy ? 2 : 3, checkpoint.cycles().getFirst().pickup().rowVersion());
                return true;
            });
            get(reopened.closeAsync());
            if (!legacy) {
                try (var raw = SqliteTestConnections.open(file); var sql = raw.createStatement()) {
                    assertEquals(1, sql.executeUpdate("UPDATE operations SET evidence='Unrecognized pickup receipt'"
                            + " WHERE kind='item-pickup'"));
                }
                assertPreservedHold(file, checkpoint -> fail("Armed completion requires its exact receipt"));
            }
        }
    }

    private static CampaignDelivery createGround(SqliteRepository repo, Position position) throws Exception {
        var delivery = award(repo, true);
        completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0));
        completeNativeStructure(repo, nativeBreakIntent(repo, delivery.tower()));
        return delivery;
    }

    private record PickupFixture(CampaignDelivery delivery, Operation operation) {}

    private static PickupFixture fixturePickup(Path file, Phase phase) throws Exception {
        return interruptedPickup(file, new Position(WORLD, 4, 70, 4, "north"), ACTOR, 0, phase);
    }

    private static PickupFixture interruptedPickup(Path file, Position position, UUID picker,
                                                   int completedCycles, Phase phase) throws Exception {
        var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
        try {
            var delivery = award(repo, true);
            if (completedCycles > 0) rollbackPlacement(repo, delivery.tower(), COMPENSATED, false);
            for (int at = 0; at < completedCycles; at++) retrieve(repo, delivery.tower());
            completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0));
            completeNativeStructure(repo, nativeBreakIntent(repo, delivery.tower()));
            var intent = pickupIntent(repo, delivery.tower(), position, GROUND, picker, 4);
            var operation = get(repo.beginIntent(intent));
            if (phase != Phase.INTENT) {
                if (phase == Phase.EFFECTS_APPLIED) operation = get(repo.armNativePickupEffects(operation));
                operation = get(repo.advanceOperation(intent.id(), operation.rowVersion(), Phase.INTENT, phase, "Unsettled pickup"));
            }
            return new PickupFixture(delivery, operation);
        } finally {
            get(repo.closeAsync());
        }
    }

    private static NativePortableCustody.Witness pickupRecovery(NativePortableCustody.Witness first,
                                                                 NativePortableCustody.Witness last) {
        return new NativePortableCustody.Witness() {
            @Override public boolean matches(NativePortableCustody.Checkpoint checkpoint) throws Exception {
                return first.matches(checkpoint);
            }

            @Override public boolean recheckInterruptedPickup(NativePortableCustody.Checkpoint checkpoint) throws Exception {
                return last.matches(checkpoint);
            }
        };
    }

    private static ItemLifecycle.Request lossRequest(Tower tower, UUID drop, Anchor anchor, String reason) {
        return new ItemLifecycle.Request(UUID.randomUUID(), ItemLifecycle.Action.LOSS, ItemLifecycle.token(tower),
                1, drop, anchor, null, new Document(1, reason));
    }

    @Test void refusesGroundWithChangedReceiptOrStoredRepresentation() throws Exception {
        var corruptions = List.of(
                "UPDATE operations SET evidence='Unverified break' WHERE kind='structure-break'",
                "UPDATE ground_representations SET status='staged'",
                "UPDATE ground_representations SET chunk_x=chunk_x+1",
                "UPDATE ground_representations SET entity_id='00000000-0000-0000-0000-000000000001'",
                "UPDATE ground_representations SET delivery_operation=(SELECT id FROM operations WHERE kind='structure-place')");
        for (int i = 0; i < corruptions.size(); i++) {
            var file = directory.resolve("ground-corrupt-" + i + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0));
                completeNativeStructure(repo, nativeBreakIntent(repo, delivery.tower()));
            } finally {
                get(repo.closeAsync());
            }
            try (var database = SqliteTestConnections.open(file); var change = database.createStatement()) {
                assertEquals(1, change.executeUpdate(corruptions.get(i)));
            }
            assertPreservedHold(file, checkpoint -> fail("Conflicting saved ground evidence must not reach the witness"));
        }
    }

    @Test void retainsPriorCycleSourceAndRejectsItsReusedDropIdentity() throws Exception {
        var first = new Position(WORLD, 4, 70, 4, "north");
        var second = new Position(WORLD, 20, 70, 4, "north");
        var secondSource = new ResourceBytes(new byte[]{6});
        for (boolean reuseEntity : List.of(false, true)) {
            var file = directory.resolve("second-ground-" + reuseEntity + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
            try {
                var delivery = award(repo, true);
                UUID tower = delivery.tower();
                completeNativeStructure(repo, nativePlacementIntent(repo, tower, first, ACTIVE, ACTOR, 0));
                var firstBreak = completeNativeStructure(repo, nativeBreakIntent(repo, tower));
                pickUp(repo, tower, first, GROUND, 4);
                completeNativeStructure(repo, nativePlacementIntent(repo, tower, second, secondSource, ACTOR, 4));
                UUID entity = reuseEntity ? firstBreak.intent().after().ground().entity() : UUID.randomUUID();
                completeNativeStructure(repo, nativeBreakIntent(repo, tower, entity));
            } finally {
                get(repo.closeAsync());
            }
            if (reuseEntity) {
                assertPreservedHold(file, checkpoint -> fail("Reused historical drop identity must not reach the witness"));
            } else {
                get(open(file, checkpoint -> {
                    assertEquals(1, checkpoint.cycles().size());
                    assertEquals(GROUND, checkpoint.item());
                    assertEquals(secondSource, checkpoint.dropped().placement().source().bytes());
                    assertEquals(second, checkpoint.dropped().breaking().before().tower().position());
                    return true;
                }).closeAsync());
            }
        }
    }

    @Test void refusesGroundWithChangedBreakPreimageOrDropReceipt() throws Exception {
        var corruptions = Map.of("base", Map.entry("=minecraft:iron_block};", "=minecraft:stone};"),
                "helmet", Map.entry(":BQ==]", ":Aw==]"),
                "drop", Map.entry(";stagedGround=", ";stagedGround=00000000-0000-0000-0000-000000000001-"));
        for (var corruption : corruptions.entrySet()) {
            var file = directory.resolve("break-" + corruption.getKey() + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no native custody"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0));
                var expected = nativeBreakIntent(repo, delivery.tower());
                var context = RecoveryEnvelope.decode(expected.effects()).orElseThrow();
                var change = corruption.getValue();
                String altered = context.original().content().replace(change.getKey(), change.getValue());
                assertNotEquals(altered, context.original().content());
                var effects = RecoveryEnvelope.structure(expected.kind(), context.anchor(), new Document(1, altered), null);
                completeNativeStructure(repo, new Intent(expected.id(), expected.towerId(), expected.expectedRowVersion(),
                        expected.expectedGeneration(), expected.expectedDeploymentRevision(), expected.kind(), expected.after(), effects));
            } finally {
                get(repo.closeAsync());
            }
            assertPreservedHold(file, checkpoint -> fail("Conflicting break receipt must not reach the witness"));
        }
    }

    @Test void incompleteStructureTransitionsStayHeld() throws Exception {
        for (var phase : List.of(Phase.INTENT, Phase.EFFECTS_APPLIED, Phase.RECONCILING)) {
            var file = directory.resolve(phase.name() + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                var intent = nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0);
                var placement = get(repo.beginStructureIntent(intent, 1));
                if (phase != Phase.INTENT) {
                    get(repo.advanceOperation(intent.id(), placement.rowVersion(), Phase.INTENT, phase, "Unsettled placement"));
                }
            } finally {
                get(repo.closeAsync());
            }
            assertPreservedHold(file, checkpoint -> fail("Incomplete placement must not reach the witness"),
                    NativeStartupHold.Reason.PENDING_OPERATIONS);
        }

        var file = directory.resolve("ground.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            var delivery = award(repo, true);
            retrieve(repo, delivery.tower());
            place(repo, delivery.tower(), new Position(WORLD, 4, 70, 4, "north"), new ResourceBytes(new byte[]{4}), 4);
            breakCompact(repo, delivery.tower());
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("Ground custody without exact native evidence must not reach the witness"));
    }

    @Test void invalidPlacementReceiptManifestOrReservationCannotReachTheWitness() throws Exception {
        var corruptions = List.of(
                "UPDATE operations SET evidence='Unverified placement' WHERE kind='structure-place'",
                "UPDATE manifest_components SET entity_id='00000000-0000-0000-0000-000000000001' WHERE kind='ENTITY'",
                "DELETE FROM structure_cells",
                "UPDATE structure_cells SET x=x+1",
                "UPDATE structure_cells SET operation_id=(SELECT id FROM operations WHERE kind='structure-place')");
        for (int i = 0; i < corruptions.size(); i++) {
            var file = directory.resolve("corrupt-" + i + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                completeNativeStructure(repo, nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0));
            } finally {
                get(repo.closeAsync());
            }
            try (var database = SqliteTestConnections.open(file); var change = database.createStatement()) {
                assertEquals(1, change.executeUpdate(corruptions.get(i)));
            }
            assertPreservedHold(file, checkpoint -> fail("Corrupt settled placement must not reach the witness"),
                    NativeStartupHold.Reason.RECORDED_STATE, i < 2);
        }
    }

    @Test void conflictingPlacementEvidenceCannotReachTheWitness() throws Exception {
        var corruptions = Map.of("source", Map.entry("Source=Ag==", "Source=Aw=="),
                "receipt", Map.entry("Request[operation=", "Request[other="),
                "block", Map.entry(";captured={", ";captured={other="),
                "visual", Map.entry(";stagedVisuals=[", ";stagedVisuals=[00000000-0000-0000-0000-000000000001, "),
                "helmet", Map.entry("visualTemplates=[BQ==]", "visualTemplates=[]"));
        for (var corruption : corruptions.entrySet()) {
            var file = directory.resolve(corruption.getKey() + ".db");
            var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
            try {
                var delivery = award(repo, true);
                var position = new Position(WORLD, 4, 70, 4, "north");
                var exact = nativePlacementIntent(repo, delivery.tower(), position, ACTIVE, ACTOR, 0);
                var context = RecoveryEnvelope.decode(exact.effects()).orElseThrow();
                var change = corruption.getValue();
                var text = context.original().content().replace(change.getKey(), change.getValue());
                assertNotEquals(text, context.original().content());
                var altered = RecoveryEnvelope.structure(exact.kind(), context.anchor(), new Document(1, text), context.inventory());
                completeNativeStructure(repo, new Intent(exact.id(), exact.towerId(), exact.expectedRowVersion(),
                        exact.expectedGeneration(), exact.expectedDeploymentRevision(), exact.kind(), exact.after(), altered));
            } finally {
                get(repo.closeAsync());
            }
            assertPreservedHold(file, checkpoint -> fail("Conflicting placement evidence must not reach the witness"));
        }
    }

    @Test void refusesToStartAnotherPlacementWhenTheRemainingJournalCannotFitRetrieval() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            var delivery = award(repo, true);
            for (int cycle = 0; cycle < 6; cycle++) retrieve(repo, delivery.tower());
            var before = get(repo.tower(delivery.tower())).orElseThrow();
            assertEquals(19, before.state().tower().generation());
            assertThrows(ExecutionException.class, () -> place(repo, delivery.tower(),
                    new Position(WORLD, 4, 70, 4, "north"), ACTIVE, 0));
            assertEquals(before, get(repo.tower(delivery.tower())).orElseThrow());
        } finally {
            get(repo.closeAsync());
        }
        get(open(file, checkpoint -> checkpoint.cycles().size() == 6).closeAsync());
    }

    @Test void unobservedSavePreservesACompletedStoreWithoutOpeningIt() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            award(repo, true);
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> false);
    }

    @Test void unacknowledgedDeliveryCannotReachTheStartupWitness() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        try {
            award(repo, false);
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("Unsettled campaign must not ask for portable admission"));
    }

    @Test void registeredAwardWithoutPhysicalAdmissionReopensAsTheSamePendingReceipt() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        CampaignProgress pending;
        try {
            pending = register(repo);
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, checkpoint -> fail("A registered receipt has no physical custody"));
        try {
            assertEquals(AwardStatus.PENDING, pending.award().status());
            assertEquals(pending, get(reopened.recordCampaignAward("welcome", ACTOR, "test", 1, 1, permit())));
            assertTrue(get(reopened.awardTowerIds(pending.award().id(), null, 5)).isEmpty());
            var delivery = deliver(reopened, pending, true);
            assertEquals(List.of(delivery.tower()), get(reopened.awardTowerIds(pending.award().id(), null, 5)));
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void noWriteCancellationReopensWithTheSameDormantIdentity() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        CampaignProgress cancelled;
        try {
            cancelled = cancel(repo, register(repo));
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, checkpoint -> fail("A no-write cancellation has no physical custody"));
        try {
            assertEquals(AwardStatus.PENDING, cancelled.award().status());
            assertNull(cancelled.operation());
            assertEquals(cancelled, get(reopened.recordCampaignAward("welcome", ACTOR, "test", 1, 1, permit())));
            assertEquals(cancelled.nextTower(), get(reopened.tower(cancelled.nextTower())).orElseThrow().state().tower().id());
            var delivery = deliver(reopened, cancelled, true);
            assertEquals(cancelled.nextTower(), delivery.tower());
            assertEquals(List.of(delivery.tower()), get(reopened.awardTowerIds(delivery.award(), null, 5)));
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void nativeAwardRetriesAtTheNewMaximumWithoutLosingItsDormantIdentity() throws Exception {
        var file = directory.resolve("dormant-cap.db");
        var repo = open(file, checkpoint -> fail("Empty store"));
        UUID tower;
        try (var catalog = new CatalogService(repo, new Owner(), definition -> {},
                snapshot -> CompletableFuture.completedFuture(null))) {
            var cancelled = cancel(repo, register(repo));
            tower = cancelled.nextTower();
            var settings = variant();
            settings.put("maximum-hp", 200);
            get(catalog.reload(config(Map.of("test", settings))));
            var retry = cancel(repo, cancelled);
            assertEquals(tower, retry.nextTower());
            assertEquals(tower, deliver(repo, retry, true).tower());
        } finally {
            get(repo.closeAsync());
        }

        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var restarted = open(file, checkpoint::complete);
        try {
            var issued = get(checkpoint).tower().state().tower();
            assertEquals(tower, issued.id());
            assertEquals(200, issued.maximumHp());
            assertEquals(0, issued.hp());
        } finally {
            get(restarted.closeAsync());
        }
    }

    @Test void successfulRetryBeforeRestartRequiresTheExactSavedSlot() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        CampaignDelivery delivery;
        try {
            var cancelled = cancel(repo, cancel(repo, register(repo)));
            delivery = deliver(repo, cancelled, true, 4);
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> {
            assertEquals(4, checkpoint.slot());
            return false;
        });
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(delivery.tower(), saved.tower().state().tower().id());
            assertEquals(6, saved.tower().rowVersion());
            assertEquals(List.of(delivery.operation()), saved.history().stream().map(op -> op.intent().id()).toList());
            assertEquals(4, saved.slot());
            assertEquals(ACTIVE, saved.item());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void noWriteCancellationsDoNotBlockADormantAwardOrUsePhysicalHistoryCapacity() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        CampaignProgress cancelled;
        try {
            var pending = register(repo);
            for (int attempt = 0; attempt < 16; attempt++) pending = cancel(repo, pending);
            cancelled = pending;
        } finally {
            get(repo.closeAsync());
        }
        var reopened = open(file, checkpoint -> fail("A cancelled delivery must not create physical custody"));
        CampaignProgress later;
        try {
            var pending = get(reopened.campaignAward(cancelled.award().id())).orElseThrow();
            assertEquals(cancelled, pending);
            for (int attempt = 16; attempt < 32; attempt++) pending = cancel(reopened, pending);
            later = pending;
        } finally {
            get(reopened.closeAsync());
        }
        var retried = open(file, checkpoint -> fail("A cancelled delivery must not create physical custody"));
        CampaignDelivery delivered;
        try {
            assertEquals(later, get(retried.campaignAward(later.award().id())).orElseThrow());
            delivered = deliver(retried, later, true);
            assertEquals(cancelled.nextTower(), delivered.tower());
            retrieve(retried, delivered.tower());
            retrieve(retried, delivered.tower());
        } finally {
            get(retried.closeAsync());
        }
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var portable = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(delivered.tower(), saved.tower().state().tower().id());
            assertEquals(7, saved.tower().state().tower().generation());
            assertEquals(78, saved.tower().rowVersion());
            assertEquals(7, saved.history().size());
            assertEquals(2, saved.cycles().size());
        } finally {
            get(portable.closeAsync());
        }
    }

    @Test void malformedTailOfNoWriteHistoryCannotReachTheWitness() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        UUID last;
        try {
            var pending = register(repo);
            for (int attempt = 0; attempt < 16; attempt++) pending = cancel(repo, pending);
            var proof = delivery(pending, 0);
            get(repo.beginCampaignDelivery(pending, proof, 1, permit()));
            get(repo.cancelCampaignDelivery(proof));
            last = proof.operation();
        } finally {
            get(repo.closeAsync());
        }
        try (var database = SqliteTestConnections.open(file);
             var edit = database.prepareStatement("UPDATE operations SET evidence=? WHERE id=?")) {
            edit.setString(1, "Unrecognized cancellation evidence");
            edit.setString(2, last.toString());
            assertEquals(1, edit.executeUpdate());
        }
        assertPreservedHold(file, checkpoint -> fail("Unrecognized cancellation must not reach the witness"));
    }

    @Test void uncertainRetryAfterNoWriteCancellationRemainsHeld() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        try {
            var pending = cancel(repo, register(repo));
            var proof = delivery(pending, 4);
            var admitted = get(repo.beginCampaignDelivery(pending, proof, 1, permit()));
            get(repo.advanceOperation(proof.operation(), admitted.rowVersion(), Phase.INTENT,
                    Phase.RECONCILING, "Inventory evidence uncertain"));
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("Uncertain retry must not ask for portable admission"),
                NativeStartupHold.Reason.PENDING_OPERATIONS);
    }

    @Test void compensatedPlacementReopensOnlyIfThePortableWitnessMatches() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        Operation rollback;
        try {
            var delivery = award(repo, true);
            rollback = rollbackPlacement(repo, delivery.tower(), COMPENSATED, true);
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> false);
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(ACTIVE, saved.item());
            assertEquals(4, saved.tower().rowVersion());
            assertEquals(1, saved.history().size());
            assertEquals(List.of(rollback), saved.rollbacks());
            assertEquals(rollback, get(reopened.operation(rollback.intent().id())).orElseThrow());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void completedRetryUsesTheExactChainAfterCompensatedPlacement() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        try {
            var delivery = award(repo, true);
            rollbackPlacement(repo, delivery.tower(), COMPENSATED, false);
            retrieve(repo, delivery.tower());
        } finally {
            get(repo.closeAsync());
        }
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertTrue(saved.retrieved());
            assertEquals(10, saved.tower().rowVersion());
            assertEquals(4, saved.history().size());
            assertEquals(1, saved.rollbacks().size());
        } finally {
            get(reopened.closeAsync());
        }
    }

    @Test void compensatedPlacementUsesTheLatestExactMovedSourceUntilTheNextPickup() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        var secondActive = new ResourceBytes(new byte[]{4});
        var newHolder = UUID.randomUUID();
        Operation priorRollback;
        Operation rollback;
        CampaignDelivery delivery;
        try {
            delivery = award(repo, true);
            retrieve(repo, delivery.tower());
            priorRollback = rollbackPlacement(repo, delivery.tower(), COMPENSATED, false, secondActive, ACTOR, 5);
            rollback = rollbackPlacement(repo, delivery.tower(), COMPENSATED, false, secondActive, newHolder, 6);
        } finally {
            get(repo.closeAsync());
        }
        var checkpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var reopened = open(file, checkpoint::complete);
        try {
            var saved = get(checkpoint);
            assertEquals(4, saved.tower().state().tower().generation());
            assertEquals(newHolder, saved.holder());
            assertEquals(6, saved.slot());
            assertEquals(GROUND, saved.item());
            assertEquals(List.of(priorRollback, rollback), saved.rollbacks());
            assertEquals(secondActive, RecoveryEnvelope.decode(rollback.intent().effects())
                    .orElseThrow().inventory().bytes());
            retrieve(reopened, delivery.tower(), new Position(WORLD, 4, 70, 4, "north"), secondActive, 6, GROUND, 7);
        } finally {
            get(reopened.closeAsync());
        }
        var secondCheckpoint = new CompletableFuture<NativePortableCustody.Checkpoint>();
        var completed = open(file, secondCheckpoint::complete);
        try {
            var saved = get(secondCheckpoint);
            assertEquals(7, saved.tower().state().tower().generation());
            assertEquals(ACTOR, saved.holder());
            assertEquals(7, saved.slot());
            assertEquals(List.of(priorRollback, rollback), saved.rollbacks());
        } finally {
            get(completed.closeAsync());
        }
    }

    @Test void unsupportedRollbackEvidenceStillHoldsBeforeTheWitness() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        try {
            var delivery = award(repo, true);
            rollbackPlacement(repo, delivery.tower(), "Unrecognized rollback evidence", false);
        } finally {
            get(repo.closeAsync());
        }
        assertPreservedHold(file, checkpoint -> fail("Unverified rollback must not reach the witness"));
    }

    @Test void legacyCompensationOverflowCannotReachTheWitness() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        Operation last;
        try {
            var delivery = deliver(repo, cancel(repo, register(repo)), true);
            for (int attempt = 0; attempt < 15; attempt++) {
                rollbackPlacement(repo, delivery.tower(), COMPENSATED, false);
            }
            last = rollbackPlacement(repo, delivery.tower(), COMPENSATED, false);
            assertThrows(ExecutionException.class, () -> rollbackPlacement(repo, delivery.tower(), COMPENSATED, false));
        } finally {
            get(repo.closeAsync());
        }
        // A previous build could write more retry receipts than it could inspect on reopening.
        try (var database = SqliteTestConnections.open(file);
             var add = database.prepareStatement("""
                     INSERT INTO operations
                     SELECT ?,tower_id,expected_version+2,expected_generation,expected_revision,kind,
                            before_state,after_state,effects_version,effects,phase,row_version,evidence
                     FROM operations WHERE id=?
                     """);
             var state = database.prepareStatement("UPDATE towers SET row_version=row_version+2 WHERE id=?")) {
            add.setString(1, UUID.randomUUID().toString());
            add.setString(2, last.intent().id().toString());
            assertEquals(1, add.executeUpdate());
            state.setString(1, last.intent().towerId().toString());
            assertEquals(1, state.executeUpdate());
        }
        assertPreservedHold(file, checkpoint -> fail("Oversized history must not reach the witness"));
    }

    private static SqliteRepository open(Path file, NativePortableCustody.Witness witness) throws Exception {
        return get(SqliteRepository.openNativePortable(file, 8, null, witness));
    }

    private static void assertPreservedHold(Path file, NativePortableCustody.Witness witness) throws Exception {
        assertPreservedHold(file, witness, NativeStartupHold.Reason.RECORDED_STATE);
    }

    private static void assertPreservedHold(Path file, NativePortableCustody.Witness witness,
            NativeStartupHold.Reason reason) throws Exception {
        assertPreservedHold(file, witness, reason, true);
    }

    private static void assertPreservedHold(Path file, NativePortableCustody.Witness witness,
            NativeStartupHold.Reason reason, boolean projectsReservations) throws Exception {
        byte[] before = Files.readAllBytes(file);
        var projection = new AtomicReference<SqliteRepository.HeldReservations>();
        var failure = assertThrows(ExecutionException.class,
                () -> get(SqliteRepository.openNativePortable(file, 8, projection::set, witness)));
        assertEquals(reason, assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
        if (projectsReservations) {
            assertNotNull(projection.get());
            get(projection.get().closeAsync());
        } else {
            assertNull(projection.get());
        }
        assertArrayEquals(before, Files.readAllBytes(file));
        for (String suffix : List.of("-wal", "-shm", "-journal")) {
            assertFalse(Files.exists(file.resolveSibling(file.getFileName() + suffix)));
        }
    }

    private static CommitPermit permit() {
        return new CommitPermit();
    }

    private static CampaignDelivery award(SqliteRepository repo, boolean acknowledge) throws Exception {
        return deliver(repo, register(repo), acknowledge);
    }

    private static CampaignDelivery awardForRepair(SqliteRepository repo) throws Exception {
        return awardForRepair(repo, 50);
    }

    private static CampaignDelivery awardForRepair(SqliteRepository repo, int threshold) throws Exception {
        return awardForRepair(repo, threshold, 0);
    }

    private static CampaignDelivery awardForRepair(SqliteRepository repo, int threshold, int cooling) throws Exception {
        var variant = variant();
        variant.put("expansion-hp-percent", threshold);
        variant.put("repair", Map.of("resources", Map.of("minecraft:iron_ingot", 3), "cooling-ms", cooling));
        var candidate = CatalogConfig.parse(config(Map.of("test", variant)));
        var definition = CatalogCodec.definition(candidate.variants().get("test"));
        var catalog = get(repo.publishCatalog(get(repo.catalog()), CatalogCodec.candidate(candidate),
                Map.of("test", definition), Set.of()));
        return deliver(repo, get(repo.recordCampaignAward("welcome", ACTOR, "test", 1, catalog.revision(), permit())), true);
    }

    private static Operation beginRepair(SqliteRepository repo, UUID towerId) throws Exception {
        return beginRepair(repo, towerId, 1);
    }

    private static Operation beginRepair(SqliteRepository repo, UUID towerId, long now) throws Exception {
        var tower = get(repo.tower(towerId)).orElseThrow();
        var id = UUID.randomUUID();
        var witness = new SaveEvidence(id, 0, PAYMENT, SaveStage.BEFORE, REPAIR_BEFORE);
        return get(repo.beginWitnessedRepair(id, tower, 1, PAYMENT, now, permit(), witness));
    }

    private static Escrow finishRepair(SqliteRepository repo, UUID towerId, boolean restored, boolean debited) throws Exception {
        return finishRepair(repo, towerId, restored, debited, 1);
    }

    private static Escrow finishRepair(SqliteRepository repo, UUID towerId, boolean restored, boolean debited, long now)
            throws Exception {
        var op = beginRepair(repo, towerId, now);
        var id = op.intent().id();
        if (!restored || debited) {
            op = get(repo.armNativeRepairDebit(op, permit()));
            op = get(repo.advanceOperation(id, op.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED, "Observed debit"));
        }
        if (restored) {
            op = get(repo.advanceOperation(id, op.rowVersion(), op.phase(), Phase.RECONCILING, "Observed restoration"));
        }
        var pending = op;
        assertThrows(ExecutionException.class,
                () -> get(repo.settleRepair(id, pending.rowVersion(), 1, restored, () -> 1, permit())));
        var witness = new SaveEvidence(id, op.rowVersion(), PAYMENT, restored ? SaveStage.RESTORED : SaveStage.DEBIT,
                restored ? REPAIR_BEFORE : REPAIR_DEBIT);
        var terminal = get(repo.settleWitnessedRepair(id, op.rowVersion(), 1, restored, () -> now, permit(), witness));
        assertTrue(terminal.evidence().startsWith(restored ? "repair-native-save-v1:restored:" : "repair-native-save-v1:debit:"));
        return get(repo.escrow(id)).orElseThrow();
    }

    private static CampaignProgress register(SqliteRepository repo) throws Exception {
        var candidate = CatalogConfig.parse(config());
        var definition = CatalogCodec.definition(candidate.variants().get("test"));
        var catalog = get(repo.publishCatalog(get(repo.catalog()), CatalogCodec.candidate(candidate),
                Map.of("test", definition), Set.of()));
        return get(repo.recordCampaignAward("welcome", ACTOR, "test", 1, catalog.revision(), permit()));
    }

    private static CampaignDelivery deliver(SqliteRepository repo, CampaignProgress progress, boolean acknowledge) throws Exception {
        return deliver(repo, progress, acknowledge, 0);
    }

    private static CampaignProgress cancel(SqliteRepository repo, CampaignProgress progress) throws Exception {
        var proof = delivery(progress, 0);
        get(repo.beginCampaignDelivery(progress, proof, get(repo.catalog()).revision(), permit()));
        return get(repo.cancelCampaignDelivery(proof));
    }

    private static CampaignDelivery delivery(CampaignProgress progress, int slot) {
        return new CampaignDelivery(progress.award().id(), progress.plannedTower(), UUID.randomUUID(),
                progress.award().recipient(), SESSION, slot, new ResourceBytes(new byte[]{1}), ACTIVE);
    }

    private static CampaignDelivery deliver(SqliteRepository repo, CampaignProgress progress,
            boolean acknowledge, int slot) throws Exception {
        long revision = get(repo.catalog()).revision();
        var delivery = delivery(progress, slot);
        get(repo.beginCampaignDelivery(progress, delivery, revision, permit()));
        get(repo.completeCampaignDelivery(delivery, revision, permit()));
        if (acknowledge) {
            var awaiting = get(repo.awaitingCampaignSave(progress.award().id())).orElseThrow();
            get(repo.acknowledgeSavedCampaignDelivery(new CampaignDelivery.SaveEvidence(awaiting,
                    Coverage.MATCHED_COMPLETE, "a".repeat(64), progress.award().recipient(), slot, ACTIVE), permit()));
        }
        return delivery;
    }

    private static Operation rollbackPlacement(SqliteRepository repo, UUID towerId,
            String evidence, boolean applied) throws Exception {
        return rollbackPlacement(repo, towerId, evidence, applied, ACTIVE, ACTOR, 0);
    }

    private static Operation rollbackPlacement(SqliteRepository repo, UUID towerId,
            String evidence, boolean applied, ResourceBytes sourceBytes, UUID sourceActor, int sourceSlot) throws Exception {
        var before = get(repo.tower(towerId)).orElseThrow();
        var tower = before.state().tower();
        var position = new Position(WORLD, 4, 70, 4, "north");
        var block = new Component("base", ComponentKind.BLOCK, WORLD, 4, 70, 4,
                "minecraft:air", "minecraft:stone", null, null);
        var visual = new Component("visual", ComponentKind.ENTITY, WORLD, 4, 70, 4,
                null, null, UUID.randomUUID(), "minecraft:armor_stand");
        var after = new State(tower(tower, Form.COMPACT, tower.generation() + 1,
                tower.deploymentRevision() + 1, position), null,
                List.of(block, visual));
        var source = new RecoveryEnvelope.Inventory(sourceActor, sourceSlot, sourceBytes, null);
        var effects = RecoveryEnvelope.structure("structure-place", ANCHOR, new Document(1, "place"), source);
        var id = UUID.randomUUID();
        var intent = new Intent(id, towerId, before.rowVersion(), tower.generation(), tower.deploymentRevision(),
                "structure-place", after, effects);
        var operation = get(repo.beginCatalogIntent(intent, 1));
        if (applied) {
            operation = get(repo.advanceOperation(id, operation.rowVersion(), Phase.INTENT,
                    Phase.EFFECTS_APPLIED, "Effect verified"));
        }
        var reconciling = get(repo.advanceOperation(id, operation.rowVersion(), operation.phase(),
                Phase.RECONCILING, "Rollback requested"));
        return get(repo.resolveRollback(id, reconciling.rowVersion(), evidence));
    }

    private static void retrieve(SqliteRepository repo, UUID towerId) throws Exception {
        retrieve(repo, towerId, new Position(WORLD, 4, 70, 4, "north"), ACTIVE, 0, GROUND, 4);
    }

    private static void retrieve(SqliteRepository repo, UUID towerId, Position position, ResourceBytes placeSource,
            int placeSlot, ResourceBytes groundSource, int pickupSlot) throws Exception {
        place(repo, towerId, position, placeSource, placeSlot);
        retrievePlaced(repo, towerId, groundSource, pickupSlot);
    }

    private static void retrievePlaced(SqliteRepository repo, UUID towerId, ResourceBytes groundSource, int pickupSlot)
            throws Exception {
        var position = get(repo.tower(towerId)).orElseThrow().state().tower().position();
        breakCompact(repo, towerId);
        pickUp(repo, towerId, position, groundSource, pickupSlot);
    }

    private static void pickUp(SqliteRepository repo, UUID towerId, Position position, ResourceBytes groundSource,
                               int pickupSlot) throws Exception {
        var intent = pickupIntent(repo, towerId, position, groundSource, ACTOR, pickupSlot);
        var admitted = get(repo.beginIntent(intent));
        admitted = get(repo.armNativePickupEffects(admitted));
        var applied = get(repo.advanceOperation(intent.id(), admitted.rowVersion(), Phase.INTENT,
                Phase.EFFECTS_APPLIED, "Effect verified"));
        get(repo.completeOperation(intent.id(), applied.rowVersion(), "Effect completed"));
    }

    private static Intent pickupIntent(SqliteRepository repo, UUID towerId, Position position, ResourceBytes groundSource,
                                       UUID actor, int pickupSlot) throws Exception {
        var grounded = get(repo.tower(towerId)).orElseThrow();
        var tower = grounded.state().tower();
        var pickup = new Document(1, "action=pickup;actor=" + actor + ";session=" + SESSION
                + ";slot=" + pickupSlot + ";source=" + Base64.getEncoder().encodeToString(groundSource.copy()));
        return new Intent(UUID.randomUUID(), towerId, grounded.rowVersion(), tower.generation(), tower.deploymentRevision(),
                "item-pickup",
                new State(tower(tower, Form.PORTABLE, tower.generation() + 1, tower.deploymentRevision(), null), null, List.of()),
                RecoveryEnvelope.item("item-pickup", anchor(position), pickup));
    }

    private static Intent nativePlacementIntent(SqliteRepository repo, UUID towerId, Position position,
            ResourceBytes source, UUID actor, int slot) throws Exception {
        return nativePlacementIntent(repo, towerId, position, source, actor, slot, "minecraft:air");
    }

    private static Intent nativePlacementIntent(SqliteRepository repo, UUID towerId, Position position,
            ResourceBytes source, UUID actor, int slot, String terrain) throws Exception {
        var before = get(repo.tower(towerId)).orElseThrow();
        var issued = before.state().tower();
        var cell = new Cell(position.world(), position.x(), position.y(), position.z());
        var block = new Component("cell.0", ComponentKind.BLOCK, cell.world(), cell.x(), cell.y(), cell.z(),
                terrain, "minecraft:iron_block", null, null);
        var stand = new Component("visual.0", ComponentKind.ENTITY, cell.world(), cell.x(), cell.y(), cell.z(),
                null, null, UUID.randomUUID(), "minecraft:armor_stand");
        var after = new State(tower(issued, Form.COMPACT, issued.generation() + 1, issued.deploymentRevision() + 1, position),
                null, List.of(block, stand));
        var operation = UUID.randomUUID();
        var inventory = new RecoveryEnvelope.Inventory(actor, slot, source, null);
        var policy = new Policy(1, 50, 0, 0, false);
        var encoder = Base64.getEncoder();
        var original = new Document(1, "Request[operation=" + operation + ", tower=" + towerId
                + ", rowVersion=" + before.rowVersion() + ", generation=" + issued.generation()
                + ", revision=" + issued.deploymentRevision() + ", actor=" + actor + ", session=" + SESSION
                + ", action=PLACE, base=" + position + ", policy=" + policy + "]\nSource="
                + encoder.encodeToString(source.copy()) + ";captured=" + Map.of(cell, block.originalState())
                + ";blocks=" + List.of(block) + ";visualTemplates=" + List.of(encoder.encodeToString(HELMET.copy()))
                + ";beforeVisuals=[];stagedVisuals=" + List.of(stand.entity()) + ";stagedGround=none");
        var effects = RecoveryEnvelope.structure("structure-place", anchor(position), original, inventory);
        return new Intent(operation, towerId, before.rowVersion(), issued.generation(), issued.deploymentRevision(),
                "structure-place", after, effects);
    }

    private static Intent nativeBreakIntent(SqliteRepository repo, UUID towerId) throws Exception {
        return nativeBreakIntent(repo, towerId, UUID.randomUUID());
    }

    private static Intent nativeBreakIntent(SqliteRepository repo, UUID towerId, UUID groundEntity) throws Exception {
        var before = get(repo.tower(towerId)).orElseThrow();
        var tower = before.state().tower();
        var position = tower.position();
        var cell = new Cell(position.world(), position.x(), position.y(), position.z());
        var anchor = anchor(position);
        var block = before.state().components().getFirst();
        var stand = before.state().components().getLast();
        var operation = UUID.randomUUID();
        var ground = new Ground(groundEntity, anchor.world(), anchor.chunkX(), anchor.chunkZ(), operation, "active");
        var after = new State(tower(tower, Form.GROUND, tower.generation() + 1, tower.deploymentRevision() + 1, null),
                ground, List.of());
        var policy = new Policy(1, 50, 0, 0, false);
        var original = new Document(1, "Request[operation=" + operation + ", tower=" + towerId
                + ", rowVersion=" + before.rowVersion() + ", generation=" + tower.generation()
                + ", revision=" + tower.deploymentRevision() + ", actor=" + ACTOR + ", session=" + SESSION
                + ", action=BREAK, base=" + position + ", policy=" + policy + "]\nSource=none;captured="
                + Map.of(cell, block.expectedState()) + ";blocks=[];visualTemplates=[];beforeVisuals=["
                + stand.entity() + ":" + Base64.getEncoder().encodeToString(HELMET.copy())
                + "];stagedVisuals=[];stagedGround=" + ground.entity());
        var effects = RecoveryEnvelope.structure("structure-break", anchor, original, null);
        return new Intent(operation, towerId, before.rowVersion(), tower.generation(), tower.deploymentRevision(),
                "structure-break", after, effects);
    }

    private static Operation completeNativeStructure(SqliteRepository repo, Intent intent) throws Exception {
        long revision = get(repo.catalog()).revision();
        var admitted = get(repo.beginStructureIntent(intent, revision));
        var applied = get(repo.advanceOperation(intent.id(), admitted.rowVersion(), Phase.INTENT,
                Phase.EFFECTS_APPLIED, "Effect verified"));
        return timedStructureExit(intent.kind())
                ? get(repo.completeStructureExit(intent.id(), applied.rowVersion(), revision, VERIFIED_STRUCTURE, permit(), () -> 100))
                : get(repo.completeStructureOperation(intent.id(), applied.rowVersion(), revision, VERIFIED_STRUCTURE, permit()));
    }

    private static void place(SqliteRepository repo, UUID towerId, Position position, ResourceBytes source, int slot) throws Exception {
        var issuedSnapshot = get(repo.tower(towerId)).orElseThrow();
        var issued = issuedSnapshot.state().tower();
        var block = new Component("base", ComponentKind.BLOCK, position.world(), position.x(), position.y(), position.z(),
                "minecraft:air", "minecraft:stone", null, null);
        var placeSource = new RecoveryEnvelope.Inventory(ACTOR, slot, source, null);
        transition(repo, issued, issuedSnapshot.rowVersion(), UUID.randomUUID(),
                new State(tower(issued, Form.COMPACT, issued.generation() + 1, issued.deploymentRevision() + 1, position),
                        null, List.of(block)),
                RecoveryEnvelope.structure("structure-place", anchor(position), new Document(1, "place"), placeSource),
                "structure-place");
    }

    private static void breakCompact(SqliteRepository repo, UUID towerId) throws Exception {
        var placed = get(repo.tower(towerId)).orElseThrow();
        var tower = placed.state().tower();
        var anchor = anchor(tower.position());
        UUID breaking = UUID.randomUUID();
        var ground = new Ground(UUID.randomUUID(), anchor.world(), anchor.chunkX(), anchor.chunkZ(), breaking, "active");
        transition(repo, tower, placed.rowVersion(), breaking,
                new State(tower(tower, Form.GROUND, tower.generation() + 1, tower.deploymentRevision() + 1, null), ground, List.of()),
                RecoveryEnvelope.structure("structure-break", anchor, new Document(1, "break"), null),
                "structure-break");
    }

    private static Anchor anchor(Position position) {
        return new Anchor(position.world(), position.x() >> 4, position.z() >> 4);
    }

    private static Tower tower(Tower issued, Form form, long generation, long revision, Position position) {
        return new Tower(issued.id(), issued.variantId(), issued.hp(), issued.maximumHp(), form, generation,
                revision, null, position, issued.light(), issued.defence(), issued.expandAfter(), issued.repairAfter());
    }

    private static void transition(SqliteRepository repo, Tower before, long rowVersion, UUID operation,
            State after, Document effects, String kind) throws Exception {
        var intent = new Intent(operation, before.id(), rowVersion, before.generation(),
                before.deploymentRevision(), kind, after, effects);
        var admitted = get(repo.beginCatalogIntent(intent, 1));
        var applied = get(repo.advanceOperation(operation, admitted.rowVersion(), Phase.INTENT,
                Phase.EFFECTS_APPLIED, "Effect verified"));
        get(repo.completeCatalogOperation(operation, applied.rowVersion(), 1, "Effect completed"));
    }
}
