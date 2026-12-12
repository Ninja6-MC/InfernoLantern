package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.catalog.CatalogCodec;
import com.ninja6.infernolantern.catalog.CatalogConfig;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeExpandedRecoveryCommitTest {
    private static final String VARIANT = "test";
    private static final String VERIFIED_EFFECTS =
            "Owner verified named structure effects; world/player saves remain independent";
    private static final long COOLDOWN = 60_000;
    private static final Position BASE = new Position(new UUID(0, 101), 4, 70, 4, "NORTH");
    private static final UUID ACTOR = new UUID(0, 102);
    @TempDir Path directory;
    private SqliteRepository repository;

    @AfterEach
    void close() throws Exception {
        if (repository != null) result(repository.closeAsync());
    }

    @Test
    void exactFreshCommitStampsCooldownAndRetainsTheGroundIdentityForOneWinner() throws Exception {
        Fixture fixture = fixture(true);
        var first = recover(fixture.operation(), fixture.held(), fixture.revision(), new CommitPermit(), () -> 10_000);
        var second = recover(fixture.operation(), fixture.held(), fixture.revision(), new CommitPermit(), () -> 20_000);
        Operation completed = result(first);
        expectFailure(RepositoryException.Conflict.class, second);
        assertEquals(Phase.COMPLETE, completed.phase());
        assertEquals(2, completed.rowVersion());
        assertEquals(NativePortableCustody.VERIFIED_STRUCTURE, completed.evidence());
        assertEquals(70_000, completed.intent().after().tower().expandAfter());
        assertEquals(fixture.operation().intent().after().ground(), completed.intent().after().ground());
        var current = result(repository.tower(fixture.held().state().tower().id())).orElseThrow();
        assertEquals(new TowerSnapshot(completed.intent().after(), fixture.held().rowVersion() + 1, null), current);
        assertTrue(result(repository.structureCells(current.state().tower().id())).isEmpty());
        expectFailure(RepositoryException.Conflict.class,
                recover(completed, current, fixture.revision(), new CommitPermit(), () -> 21_000));
        assertEquals(completed, result(repository.operation(completed.intent().id())).orElseThrow());
    }

    @Test
    void staleCatalogChangedSnapshotsAndCommitRevocationPreserveTheOriginalHold() throws Exception {
        Fixture fixture = fixture(true);
        Operation original = fixture.operation();
        TowerSnapshot held = fixture.held();
        var cells = result(repository.structureCells(held.state().tower().id()));
        assertFalse(cells.isEmpty());
        expectFailure(RepositoryException.CatalogSuperseded.class,
                recover(original, held, fixture.revision() + 1, new CommitPermit(), () -> 10_000));
        expectFailure(RepositoryException.Conflict.class,
                recover(original, new TowerSnapshot(held.state(), held.rowVersion() + 1, held.activeOperation()),
                        fixture.revision(), new CommitPermit(), () -> 10_000));
        var modifiedIntent = new Intent(original.intent().id(), original.intent().towerId(),
                original.intent().expectedRowVersion(), original.intent().expectedGeneration(),
                original.intent().expectedDeploymentRevision(), original.intent().kind(), original.intent().after(),
                RecoveryEnvelope.timedStructure(STRUCTURE_EXIT_RECOVER, new Anchor(BASE.world(), 0, 0),
                        new Document(1, "Changed captured effects"), COOLDOWN));
        var modified = new Operation(modifiedIntent, original.before(), original.phase(),
                original.rowVersion(), original.evidence());
        expectFailure(RepositoryException.Conflict.class,
                recover(modified, held, fixture.revision(), new CommitPermit(), () -> 10_000));
        var permit = new CommitPermit();
        expectFailure(RepositoryException.CommitRevoked.class,
                recover(original, held, fixture.revision(), permit, () -> {
                    permit.revoke();
                    return 10_000;
                }));
        assertEquals(original, result(repository.operation(original.intent().id())).orElseThrow());
        assertEquals(held, result(repository.tower(held.state().tower().id())).orElseThrow());
        assertEquals(cells, result(repository.structureCells(held.state().tower().id())));
    }

    @Test
    void unmanagedTowerCannotUseTheCoordinatorCommit() throws Exception {
        Fixture fixture = fixture(false);
        expectFailure(RepositoryException.Conflict.class, recover(fixture.operation(), fixture.held(),
                fixture.revision(), new CommitPermit(), () -> 10_000));
        assertEquals(fixture.operation(), result(repository.operation(fixture.operation().intent().id())).orElseThrow());
    }

    @Test
    void missingReservationPreventsCommitEvenWhenTheJournalAndTowerMatch() throws Exception {
        Fixture fixture = fixture(true);
        try (var connection = SqliteTestConnections.open(directory.resolve("recovery.db"));
             var statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("DELETE FROM structure_cells"));
        }
        expectFailure(RepositoryException.Conflict.class, recover(fixture.operation(), fixture.held(),
                fixture.revision(), new CommitPermit(), () -> 10_000));
        assertEquals(fixture.operation(), result(repository.operation(fixture.operation().intent().id())).orElseThrow());
        assertEquals(fixture.held(), result(repository.tower(fixture.held().state().tower().id())).orElseThrow());
    }

    @Test
    void publicationHoldIsAtomicIdempotentAndDoesNotRewriteTheTerminalReceipt() throws Exception {
        Fixture fixture = fixture(true);
        Operation completed = result(recover(fixture.operation(), fixture.held(), fixture.revision(),
                new CommitPermit(), () -> 10_000));
        Operation hold = result(repository.holdNativeExpandedRecovery(completed));
        assertEquals("structure-activation-review", hold.intent().kind());
        assertEquals(Phase.RECONCILING, hold.phase());
        assertEquals(completed.intent().after(), hold.before());
        assertEquals(hold.before(), hold.intent().after());
        assertEquals(hold, result(repository.holdNativeExpandedRecovery(completed)));
        assertEquals(completed, result(repository.operation(completed.intent().id())).orElseThrow());
        var frozen = result(repository.tower(hold.intent().towerId())).orElseThrow();
        assertEquals(hold.intent().id(), frozen.activeOperation());
        assertEquals(hold.before(), frozen.state());
        assertEquals(List.of(hold), result(repository.pendingOperations(null, 10)));
    }

    @Test
    void publicationHoldDoesNotFreezeANewerOwner() throws Exception {
        Fixture fixture = fixture(true);
        Operation completed = result(recover(fixture.operation(), fixture.held(), fixture.revision(),
                new CommitPermit(), () -> 10_000));
        var state = completed.intent().after();
        var tower = state.tower();
        var newer = result(repository.beginNewIntent(new Intent(UUID.randomUUID(), tower.id(),
                fixture.held().rowVersion() + 1, tower.generation(), tower.deploymentRevision(),
                "newer-owner", state, new Document(1, "Later owner state"))));
        expectFailure(RepositoryException.Conflict.class, repository.holdNativeExpandedRecovery(completed));
        assertEquals(List.of(newer), result(repository.pendingOperations(null, 10)));
    }

    private record Fixture(Operation operation, TowerSnapshot held, long revision) {}

    private Fixture fixture(boolean managed) throws Exception {
        repository = result(SqliteRepository.open(directory.resolve("recovery.db"), 8));
        CatalogSnapshot catalog = result(repository.catalog());
        if (managed) {
            var variant = Map.of("light-level", 15, "maximum-hp", 100, "expansion-cooldown-ms", COOLDOWN,
                    "player-switches", Map.of("light", false, "defence", false),
                    "geometry", Map.of("compact-model", "fixture:compact", "expanded-model", "fixture:expanded",
                            "width", 1, "height", 2, "depth", 1, "light-x", 0, "light-y", 1, "light-z", 0));
            var candidate = CatalogConfig.parse(Map.of("schema", 1, "variants", Map.of(VARIANT, variant)));
            catalog = result(repository.publishCatalog(catalog, CatalogCodec.candidate(candidate),
                    Map.of(VARIANT, CatalogCodec.definition(candidate.variants().get(VARIANT))), Set.of()));
        } else {
            result(repository.createVariant(new Variant(VARIANT, 0, VariantStatus.ACTIVE,
                    new Document(1, "Unmanaged fixture"), 0)));
        }
        UUID towerId = UUID.randomUUID();
        var portable = new Tower(towerId, VARIANT, 75, 100, Form.PORTABLE, 1, 0,
                null, null, false, false, 170, 230);
        result(repository.createTower(portable));
        var expanded = new Tower(towerId, VARIANT, 75, 100, Form.EXPANDED, 2, 1,
                ACTOR, BASE, false, false, 170, 230);
        var expandedState = new State(expanded, null,
                List.of(new Component("cell.0", ComponentKind.BLOCK, BASE.world(), BASE.x(), BASE.y(),
                        BASE.z(), "minecraft:air", "minecraft:iron_block", null, null)));
        UUID placement = UUID.randomUUID();
        result(repository.beginCatalogIntent(new Intent(placement, towerId, 0, 1, 0, "fixture-placement",
                expandedState, new Document(1, "Synthetic fixture placement")), catalog.revision()));
        var applied = result(repository.advanceOperation(placement, 0, Phase.INTENT, Phase.EFFECTS_APPLIED,
                "Synthetic fixture placement verified"));
        result(repository.completeOperation(placement, applied.rowVersion(), "Synthetic fixture placement completed"));
        UUID recovery = UUID.randomUUID();
        var ground = new Tower(towerId, VARIANT, 75, 100, Form.GROUND, 3, 2,
                null, null, false, false, 170, 230);
        var intent = new Intent(recovery, towerId, 2, 2, 1, STRUCTURE_EXIT_RECOVER,
                new State(ground, new Ground(UUID.randomUUID(), BASE.world(), 0, 0, recovery, "active"), List.of()),
                RecoveryEnvelope.timedStructure(STRUCTURE_EXIT_RECOVER, new Anchor(BASE.world(), 0, 0),
                        new Document(1, "Synthetic captured effects"), COOLDOWN));
        result(repository.beginStructureIntent(intent, catalog.revision()));
        var operation = result(repository.advanceOperation(recovery, 0, Phase.INTENT, Phase.EFFECTS_APPLIED,
                VERIFIED_EFFECTS));
        return new Fixture(operation, result(repository.tower(towerId)).orElseThrow(), catalog.revision());
    }

    private CompletableFuture<Operation> recover(Operation operation, TowerSnapshot held, long revision,
            CommitPermit permit, LongSupplier clock) {
        return repository.recoverStructureExit(operation, held, revision, permit, clock);
    }

    private static <T> T result(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    private static void expectFailure(Class<? extends Throwable> type, CompletableFuture<?> future) {
        assertInstanceOf(type, assertThrows(ExecutionException.class, () -> result(future)).getCause());
    }
}
