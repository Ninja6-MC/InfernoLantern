package com.ninja6.infernolantern.catalog;

import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.RepositoryException.NativeStartupHold;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static com.ninja6.infernolantern.catalog.CatalogTestSupport.*;
import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class NativePortableCustodyTest {
    private static final ResourceBytes ACTIVE = new ResourceBytes(new byte[]{2});
    private static final ResourceBytes GROUND = new ResourceBytes(new byte[]{3});
    private static final Anchor ANCHOR = new Anchor(WORLD, 0, 0);
    private static final UUID SESSION = UUID.randomUUID();
    private static final String COMPENSATED = "Owner proved source and original structure restored; only owned effects compensated";
    @TempDir Path directory;

    @Test void reopensAwardOnlyAndPreservesIdempotence() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("An empty store has no portable witness"));
        CampaignDelivery delivery;
        try {
            delivery = award(repo, true);
            assertThrows(ExecutionException.class,
                    () -> get(repo.recordCampaignAward("welcome", UUID.randomUUID(), "test", 1, 1, permit())));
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

    @Test void truncatedCompensationHistoryCannotReachTheWitness() throws Exception {
        var file = directory.resolve("lanterns.db");
        var repo = open(file, checkpoint -> fail("A fresh store has no physical custody"));
        try {
            var delivery = deliver(repo, cancel(repo, register(repo)), true);
            for (int attempt = 0; attempt < 16; attempt++) {
                rollbackPlacement(repo, delivery.tower(), COMPENSATED, false);
            }
        } finally {
            get(repo.closeAsync());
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
        byte[] before = Files.readAllBytes(file);
        var projection = new CompletableFuture<SqliteRepository.HeldReservations>();
        var failure = assertThrows(ExecutionException.class,
                () -> get(SqliteRepository.openNativePortable(file, 8, projection::complete, witness)));
        assertEquals(reason, assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
        get(get(projection).closeAsync());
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
                ACTOR, SESSION, slot, new ResourceBytes(new byte[]{1}), ACTIVE);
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
                    Coverage.MATCHED_COMPLETE, "a".repeat(64), ACTOR, slot, ACTIVE), permit()));
        }
        return delivery;
    }

    private static Operation rollbackPlacement(SqliteRepository repo, UUID towerId,
            String evidence, boolean applied) throws Exception {
        var before = get(repo.tower(towerId)).orElseThrow();
        var position = new Position(WORLD, 4, 70, 4, "north");
        var block = new Component("base", ComponentKind.BLOCK, WORLD, 4, 70, 4,
                "minecraft:air", "minecraft:stone", null, null);
        var visual = new Component("visual", ComponentKind.ENTITY, WORLD, 4, 70, 4,
                null, null, UUID.randomUUID(), "minecraft:armor_stand");
        var after = new State(tower(before.state().tower(), Form.COMPACT, 2, 1, position), null,
                List.of(block, visual));
        var source = new RecoveryEnvelope.Inventory(ACTOR, 0, ACTIVE, null);
        var effects = RecoveryEnvelope.structure("structure-place", ANCHOR, new Document(1, "place"), source);
        var id = UUID.randomUUID();
        var intent = new Intent(id, towerId, before.rowVersion(), 1, 0, "structure-place", after, effects);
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
        var issuedSnapshot = get(repo.tower(towerId)).orElseThrow();
        var issued = issuedSnapshot.state().tower();
        var position = new Position(WORLD, 4, 70, 4, "north");
        var block = new Component("base", ComponentKind.BLOCK, WORLD, 4, 70, 4,
                "minecraft:air", "minecraft:stone", null, null);
        var placeSource = new RecoveryEnvelope.Inventory(ACTOR, 0, ACTIVE, null);
        transition(repo, issued, issuedSnapshot.rowVersion(), UUID.randomUUID(),
                new State(tower(issued, Form.COMPACT, 2, 1, position), null, List.of(block)),
                RecoveryEnvelope.structure("structure-place", ANCHOR, new Document(1, "place"), placeSource),
                "structure-place");
        var placed = get(repo.tower(towerId)).orElseThrow();
        UUID breaking = UUID.randomUUID();
        var ground = new Ground(UUID.randomUUID(), WORLD, 0, 0, breaking, "active");
        transition(repo, placed.state().tower(), placed.rowVersion(), breaking,
                new State(tower(issued, Form.GROUND, 3, 2, null), ground, List.of()),
                RecoveryEnvelope.structure("structure-break", ANCHOR, new Document(1, "break"), null),
                "structure-break");
        var grounded = get(repo.tower(towerId)).orElseThrow();
        var pickup = new Document(1, "action=pickup;actor=" + ACTOR + ";session=" + SESSION
                + ";slot=4;source=" + Base64.getEncoder().encodeToString(GROUND.copy()));
        transition(repo, grounded.state().tower(), grounded.rowVersion(), UUID.randomUUID(),
                new State(tower(issued, Form.PORTABLE, 4, 2, null), null, List.of()),
                RecoveryEnvelope.item("item-pickup", ANCHOR, pickup), "item-pickup");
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
