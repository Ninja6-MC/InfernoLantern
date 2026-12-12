package com.ninja6.infernolantern.recovery;

import com.ninja6.infernolantern.catalog.CatalogCodec;
import com.ninja6.infernolantern.catalog.CatalogConfig;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemToken;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.recovery.PaperRecoveryPort.CoverageProof;
import com.ninja6.infernolantern.recovery.PaperStructureRecoveryVerifier.Expected;
import com.ninja6.infernolantern.recovery.PaperStructureRecoveryVerifier.Observation;
import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Document;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Ground;
import com.ninja6.infernolantern.repository.RepositoryRecords.Intent;
import com.ninja6.infernolantern.repository.RepositoryRecords.Operation;
import com.ninja6.infernolantern.repository.RepositoryRecords.Phase;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import com.ninja6.infernolantern.structure.StructureLifecycle.Policy;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.ninja6.infernolantern.recovery.PaperRecoveryPortTest.proxy;
import static com.ninja6.infernolantern.repository.RepositoryRecords.STRUCTURE_EXIT_RECOVER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperStructureRecoveryVerifierTest {
    private static final String AIR = "minecraft:air";
    private static final String IRON = "minecraft:iron_block";
    private static final NamespacedKey STRUCTURE_TOWER = key("structure_tower");
    private static final NamespacedKey STRUCTURE_REVISION = key("structure_revision");
    private static final NamespacedKey STRUCTURE_OPERATION = key("structure_operation");
    private static final NamespacedKey STAGED = key("item_staged");

    private final UUID worldId = UUID.randomUUID();
    private final UUID towerId = UUID.randomUUID();
    private final UUID operationId = UUID.randomUUID();
    private final UUID priorOperation = UUID.randomUUID();
    private final UUID standId = UUID.randomUUID();
    private final UUID stageId = UUID.randomUUID();
    private final UUID controller = UUID.randomUUID();
    private final Anchor anchor = new Anchor(worldId, 0, 0);
    private final Position base = new Position(worldId, 4, 81, 4, "NORTH");
    private final Map<Cell, String> blocks = new HashMap<>();
    private final List<Entity> entities = new ArrayList<>();
    private final Map<NamespacedKey, Object> visualTags = new HashMap<>();
    private final Map<NamespacedKey, Object> stageTags = new HashMap<>();
    private final PaperItemIdentity identity = new PaperItemIdentity();
    private final PaperRecoveryPortTest.Stack helmet = new PaperRecoveryPortTest.Stack();
    private final ItemStack originalStack = identity.create(new PaperRecoveryPortTest.Stack(),
            new ItemToken(1, "fixture", towerId, 3), GroundPolicy.DEFAULT);
    private final ResourceBytes expectedHelmet = new ResourceBytes(helmet.serializeAsBytes());
    private final ResourceBytes expectedStage = new ResourceBytes(originalStack.serializeAsBytes());

    @TempDir Path directory;
    private SqliteRepository repository;
    private final ReconciliationServiceTest.Owner owner = new ReconciliationServiceTest.Owner();
    private Runnable onVisualRemoval = () -> {};
    private int pickupDelay;
    private World world;
    private Chunk chunk;
    private Field serverField;
    private Object priorServer;
    private ItemStack stageStack = originalStack;
    private ItemStack equipped = helmet;
    private boolean worldAvailable = true;
    private boolean loaded = true;
    private boolean entityDataLoaded = true;
    private boolean pickup;
    private boolean mobPickup;
    private boolean gravity;
    private boolean invulnerable = true;
    private boolean unlimited = true;
    private UUID itemOwner;
    private UUID thrower;
    private Vector velocity = new Vector();
    private double stageY = 82.5;
    private int ticksLived = 29;
    private int savedTicksLived = 29;
    private int chunkAccesses;
    private int entityReads;
    private int witnessCalls;
    private int authorizationCalls;
    private boolean authorized = true;
    private Coverage coverage = Coverage.MATCHED_COMPLETE;
    private String provenance = "independent structure save set";

    @BeforeEach
    void installReadOnlyPaper() throws ReflectiveOperationException {
        world = proxy(World.class, (method, args) -> switch (method.getName()) {
            case "getUID" -> worldId;
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "isChunkLoaded" -> loaded;
            case "getChunkAt" -> {
                assertTrue(loaded, "Verifier must not activate an unloaded chunk");
                assertEquals(0, args[0]);
                assertEquals(0, args[1]);
                chunkAccesses++;
                yield chunk;
            }
            case "getBlockAt" -> block(new Cell(worldId, (int) args[0], (int) args[1], (int) args[2]));
            default -> throw unexpected(method.getName());
        });
        chunk = proxy(Chunk.class, (method, args) -> switch (method.getName()) {
            case "getX", "getZ" -> 0;
            case "getWorld" -> world;
            case "isLoaded" -> loaded;
            case "isEntitiesLoaded" -> entityDataLoaded;
            case "getEntities" -> {
                assertTrue(entityDataLoaded, "Verifier must not activate unloaded entities");
                entityReads++;
                yield entities.toArray(Entity[]::new);
            }
            case "getBlock" -> block(new Cell(worldId, (int) args[0], (int) args[1], (int) args[2]));
            default -> throw unexpected(method.getName());
        });
        var server = proxy(Server.class, (method, args) -> switch (method.getName()) {
            case "isPrimaryThread" -> true;
            case "getWorld" -> worldAvailable && worldId.equals(args[0]) ? world : null;
            default -> throw unexpected(method.getName());
        });
        serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        priorServer = serverField.get(null);
        serverField.set(null, server);

        visualTags.put(STRUCTURE_TOWER, towerId.toString());
        visualTags.put(STRUCTURE_REVISION, 2L);
        visualTags.put(STRUCTURE_OPERATION, priorOperation.toString());
        stageTags.put(PaperItemIdentity.OPERATION, operationId.toString());
        stageTags.put(STAGED, (byte) 1);
        entities.add(stand(standId, visualTags));
        entities.add(stagedItem());
        blocks.put(cell(81), IRON);
        blocks.put(cell(82), AIR);
        blocks.put(cell(83), AIR);
    }

    @AfterEach
    void restorePaper() throws Exception {
        if (serverField != null) serverField.set(null, priorServer);
        if (repository != null) result(repository.closeAsync());
    }

    @Test
    void classifiesBothNamedStagesAndRequiresIndependentCoverageAndAuthority() {
        var intent = recovery(Phase.INTENT);
        var inspectedBefore = observe(intent);
        assertEquals("BEFORE_WITH_STAGE", inspectedBefore.physical().name());
        assertFalse(inspectedBefore.candidate());

        applyWorldEffects();
        var applied = recovery(Phase.EFFECTS_APPLIED);
        var inspectedAfter = observe(applied);
        assertEquals("AFTER_WITH_STAGE", inspectedAfter.physical().name());
        assertEquals(Coverage.MATCHED_COMPLETE, inspectedAfter.coverage());
        assertTrue(inspectedAfter.authorized());
        assertTrue(inspectedAfter.candidate());
        var earlyAfter = observe(intent);
        assertEquals("AFTER_WITH_STAGE", earlyAfter.physical().name());
        assertFalse(earlyAfter.candidate(), "Physical changes alone cannot advance the intent");

        coverage = Coverage.INCOMPLETE;
        var incomplete = observe(applied);
        assertEquals("AFTER_WITH_STAGE", incomplete.physical().name());
        assertEquals(Coverage.INCOMPLETE, incomplete.coverage());
        assertFalse(incomplete.candidate());

        coverage = Coverage.MATCHED_COMPLETE;
        authorized = false;
        var denied = observe(applied);
        assertEquals("AFTER_WITH_STAGE", denied.physical().name());
        assertFalse(denied.authorized());
        assertFalse(denied.candidate());
    }

    @Test
    void changedFootprintEquipmentOrUnexpectedSameTowerIdentityPreventsCandidacy() {
        var operation = recovery(Phase.EFFECTS_APPLIED);
        applyWorldEffects();

        blocks.put(cell(83), "minecraft:stone");
        assertMixed(operation);
        blocks.put(cell(83), AIR);
        blocks.put(cell(82), "minecraft:water[level=0]");
        assertMixed(operation);
        blocks.put(cell(82), AIR);
        equipped = helmet;
        assertMixed(operation);
        equipped = null;
        visualTags.put(STRUCTURE_OPERATION, UUID.randomUUID().toString());
        assertMixed(operation);
        visualTags.put(STRUCTURE_OPERATION, priorOperation.toString());

        entities.add(stand(UUID.randomUUID(), visualTags));
        assertMixed(operation);
        entities.removeLast();

        var foreignVisual = Map.<NamespacedKey, Object>of(STRUCTURE_TOWER, UUID.randomUUID().toString());
        entities.add(stand(UUID.randomUUID(), foreignVisual));
        assertTrue(observe(operation).candidate(), "Unrelated entities do not change this tower's evidence");
    }

    @Test
    void rejectsDifferentExactStackMovedStageAndEachUnpublishedFlagMismatch() {
        applyWorldEffects();
        var operation = recovery(Phase.EFFECTS_APPLIED);

        var alternate = (PaperRecoveryPortTest.Stack) originalStack.clone();
        alternate.fire = !alternate.fire;
        stageStack = alternate;
        assertMixed(operation);
        stageStack = originalStack;
        stageY += 0.1;
        assertMixed(operation);
        stageY = 82.5;

        pickup = true;
        assertMixed(operation);
        pickup = false;
        mobPickup = true;
        assertMixed(operation);
        mobPickup = false;
        invulnerable = false;
        assertMixed(operation);
        invulnerable = true;
        unlimited = false;
        assertMixed(operation);
        unlimited = true;
        gravity = true;
        assertMixed(operation);
        gravity = false;
        stageTags.put(STAGED, (byte) 2);
        assertMixed(operation);
        stageTags.put(STAGED, (byte) 1);
        stageTags.put(PaperItemIdentity.OPERATION, UUID.randomUUID().toString());
        assertMixed(operation);
        stageTags.put(PaperItemIdentity.OPERATION, operationId.toString());
        itemOwner = UUID.randomUUID();
        assertMixed(operation);
        itemOwner = null;
        thrower = UUID.randomUUID();
        assertMixed(operation);
        thrower = null;
        velocity = new Vector(.1, 0, 0);
        assertMixed(operation);
        velocity = new Vector();
        assertTrue(observe(operation).candidate());
    }

    @Test
    void holdsMissingStageAndAStageWhoseTokenOnlyMatchesTheWitnessBytes() {
        applyWorldEffects();
        var operation = recovery(Phase.EFFECTS_APPLIED);
        entities.removeLast();
        assertFalse(observe(operation).candidate());
        entities.add(stagedItem());

        stageStack = identity.create(new PaperRecoveryPortTest.Stack(),
                new ItemToken(1, "fixture", towerId, 2), GroundPolicy.DEFAULT);
        var witnessOfDifferentGeneration = new PaperStructureRecoveryVerifier((ignored, row) ->
                new Expected(priorOperation, expectedHelmet, new ResourceBytes(stageStack.serializeAsBytes()), savedTicksLived,
                        new CoverageProof(coverage, provenance)), (ignored, row) -> true);
        var wrongGeneration = witnessOfDifferentGeneration.observe(operation, row(operation));
        assertEquals("MIXED", wrongGeneration.physical().name());
        assertFalse(wrongGeneration.candidate());
    }

    @Test
    void stagedOperationTagOnAnotherItemPreventsCandidacy() {
        applyWorldEffects();
        var operation = recovery(Phase.EFFECTS_APPLIED);
        UUID duplicate = UUID.randomUUID();
        var unrelatedStack = new PaperRecoveryPortTest.Stack();
        entities.add(proxy(Item.class, (method, args) -> switch (method.getName()) {
            case "getUniqueId" -> duplicate;
            case "getItemStack" -> unrelatedStack;
            case "getPersistentDataContainer" -> data(Map.of(PaperItemIdentity.OPERATION, operationId.toString()));
            default -> throw unexpected(method.getName());
        }));
        assertMixed(operation);
    }

    @Test
    void unavailableChunksAndEntityDataStayUnknownWithoutLoading() {
        var operation = recovery(Phase.INTENT);
        worldAvailable = false;
        assertEquals("UNKNOWN", observe(operation).physical().name());
        assertEquals(0, chunkAccesses);
        assertEquals(0, entityReads);

        worldAvailable = true;
        loaded = false;
        assertEquals("UNKNOWN", observe(operation).physical().name());
        assertEquals(0, chunkAccesses);
        assertEquals(0, entityReads);

        loaded = true;
        entityDataLoaded = false;
        assertEquals("UNKNOWN", observe(operation).physical().name());
        assertEquals(1, chunkAccesses);
        assertEquals(0, entityReads);
    }

    @Test
    void initialReadingMustMatchOrAdvanceTheIndependentlySavedStageAge() {
        applyWorldEffects();
        var operation = recovery(Phase.EFFECTS_APPLIED);
        ticksLived = 0;
        assertMixed(operation);
        ticksLived = 28;
        assertMixed(operation);
        ticksLived = 29;
        assertTrue(observe(operation).candidate());
        ticksLived = 30;
        assertTrue(observe(operation).candidate());
    }

    @Test
    void recheckAcceptsAdvancingTicksAndRejectsChangedProofAuthorityOrSnapshot() {
        applyWorldEffects();
        var operation = recovery(Phase.EFFECTS_APPLIED);
        var snapshot = row(operation);
        var verifier = verifier();
        var observation = verifier.observe(operation, snapshot);
        assertTrue(observation.candidate());

        ticksLived += 2;
        assertTrue(verifier.recheck(observation, operation, snapshot));
        savedTicksLived++;
        assertFalse(verifier.recheck(observation, operation, snapshot));
        savedTicksLived--;
        ticksLived = 28;
        assertFalse(verifier.recheck(observation, operation, snapshot));
        ticksLived = 31;
        provenance = "different independently matched save set";
        assertFalse(verifier.recheck(observation, operation, snapshot));
        provenance = "independent structure save set";
        authorized = false;
        assertFalse(verifier.recheck(observation, operation, snapshot));
        authorized = true;

        var changedRow = new TowerSnapshot(operation.before(), snapshot.rowVersion() + 1, operationId);
        assertFalse(verifier.recheck(observation, operation, changedRow));
        blocks.put(cell(83), "minecraft:stone");
        assertFalse(verifier.recheck(observation, operation, snapshot));
    }

    @Test
    void terminalReceiptNeverEntersWorldWitnessOrAuthorization() {
        applyWorldEffects();
        var operation = recovery(Phase.COMPLETE);
        var observation = verifier().observe(operation, new TowerSnapshot(operation.intent().after(), 10, null));
        assertEquals("TERMINAL", observation.physical().name());
        assertFalse(observation.candidate());
        assertEquals(0, witnessCalls);
        assertEquals(0, authorizationCalls);
        assertEquals(0, chunkAccesses);
    }

    @Test
    void coordinatorPublishesOnlyTheFreshExactReceiptAndTerminalRetryLeavesItUntouched() throws Exception {
        long revision = appliedRepository();
        applyWorldEffects();
        mobPickup = true;
        try (var coordinator = coordinator(revision, new CommitPermit(), () -> 100)) {
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.PUBLISHED,
                    drain(coordinator.recover(operationId)));
            assertEquals(1, entities.size());
            assertEquals(stageId, entities.getFirst().getUniqueId());
            assertFalse(stageTags.containsKey(STAGED));
            assertEquals(operationId.toString(), stageTags.get(PaperItemIdentity.OPERATION));
            assertTrue(pickup);
            assertFalse(mobPickup);
            assertTrue(gravity);
            assertFalse(invulnerable);
            assertFalse(unlimited);
            assertEquals(20, pickupDelay);
            assertEquals(29, ticksLived);

            var completed = result(repository.operation(operationId)).orElseThrow();
            assertEquals(Phase.COMPLETE, completed.phase());
            assertEquals(60_100, completed.intent().after().tower().expandAfter());
            assertEquals(stageId, completed.intent().after().ground().entity());
            int priorWitnessCalls = witnessCalls;
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.TERMINAL,
                    drain(coordinator.recover(operationId)));
            assertEquals(priorWitnessCalls, witnessCalls);
            assertEquals(1, entities.size());
            assertTrue(result(repository.pendingOperations(null, 10)).isEmpty());
        }
    }

    @Test
    void revokedCommitPermitLeavesPendingExitAndTheIdentifiedStageFenced() throws Exception {
        long revision = appliedRepository();
        applyWorldEffects();
        mobPickup = true;
        var permit = new CommitPermit();
        try (var coordinator = coordinator(revision, permit, () -> {
            permit.revoke();
            return 100;
        })) {
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.HELD,
                    drain(coordinator.recover(operationId)));
            assertEquals(Phase.EFFECTS_APPLIED, result(repository.operation(operationId)).orElseThrow().phase());
            assertEquals(2, entities.size());
            assertTrue(stageTags.containsKey(STAGED));
            assertFalse(mobPickup);
            assertFalse(pickup);
        }
    }

    @Test
    void changedProofDuringVisualRemovalKeepsTheStageAndRecordsThePublicationHold() throws Exception {
        long revision = appliedRepository();
        applyWorldEffects();
        onVisualRemoval = () -> provenance = "replacement independent save set";
        try (var coordinator = coordinator(revision, new CommitPermit(), () -> 100)) {
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.HELD,
                    drain(coordinator.recover(operationId)));
            assertEquals(1, entities.size());
            assertEquals(stageId, entities.getFirst().getUniqueId());
            assertTrue(stageTags.containsKey(STAGED));
            assertFalse(pickup);
            assertFalse(gravity);
            assertTrue(invulnerable);
            assertTrue(unlimited);
            assertEquals(Phase.COMPLETE, result(repository.operation(operationId)).orElseThrow().phase());
            var pending = result(repository.pendingOperations(null, 10));
            assertEquals(1, pending.size());
            assertEquals("structure-activation-review", pending.getFirst().intent().kind());
            assertEquals(Phase.RECONCILING, pending.getFirst().phase());
        }
    }

    @Test
    void ageRegressionDuringVisualRemovalHoldsEvenAboveTheOriginalSample() throws Exception {
        long revision = appliedRepository();
        applyWorldEffects();
        onVisualRemoval = () -> ticksLived = 40;
        try (var coordinator = coordinator(revision, new CommitPermit(), () -> {
            ticksLived = 100;
            return 100;
        })) {
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.HELD,
                    drain(coordinator.recover(operationId)));
            assertEquals(40, ticksLived);
            assertEquals(1, entities.size());
            assertEquals(stageId, entities.getFirst().getUniqueId());
            assertTrue(stageTags.containsKey(STAGED));
            assertFalse(pickup);
            assertTrue(unlimited);
            assertEquals(Phase.COMPLETE, result(repository.operation(operationId)).orElseThrow().phase());
            var pending = result(repository.pendingOperations(null, 10));
            assertEquals(1, pending.size());
            assertEquals("structure-activation-review", pending.getFirst().intent().kind());
        }
    }

    @Test
    void incompleteCoverageNeverQuarantinesAnOtherwiseIdenticalLoadedStage() throws Exception {
        long revision = appliedRepository();
        applyWorldEffects();
        coverage = Coverage.INCOMPLETE;
        mobPickup = true;
        try (var coordinator = coordinator(revision, new CommitPermit(), () -> 100)) {
            assertEquals(PaperStructureRecoveryCoordinator.Outcome.HELD,
                    drain(coordinator.recover(operationId)));
            assertTrue(mobPickup);
            assertEquals(2, entities.size());
            assertEquals(Phase.EFFECTS_APPLIED, result(repository.operation(operationId)).orElseThrow().phase());
        }
    }

    private long appliedRepository() throws Exception {
        repository = result(SqliteRepository.open(directory.resolve("coordinator.db"), 8));
        var variant = Map.of("light-level", 15, "maximum-hp", 100, "expansion-cooldown-ms", 60_000,
                "player-switches", Map.of("light", false, "defence", false),
                "geometry", Map.of("compact-model", "fixture:compact", "expanded-model", "fixture:expanded",
                        "width", 1, "height", 3, "depth", 1, "light-x", 0, "light-y", 1, "light-z", 0));
        var config = CatalogConfig.parse(Map.of("schema", 1, "variants", Map.of("fixture", variant)));
        var catalog = result(repository.publishCatalog(result(repository.catalog()), CatalogCodec.candidate(config),
                Map.of("fixture", CatalogCodec.definition(config.variants().get("fixture"))), Set.of()));
        var exit = recovery(Phase.EFFECTS_APPLIED, 2);
        result(repository.createTower(new Tower(towerId, "fixture", 80, 100, Form.PORTABLE, 1, 1,
                null, null, false, false, 0, 0)));
        result(repository.beginCatalogIntent(new Intent(priorOperation, towerId, 0, 1, 1, "fixture-placement", exit.before(),
                new Document(1, "Expanded tower fixture")), catalog.revision()));
        result(repository.advanceOperation(priorOperation, 0, Phase.INTENT, Phase.EFFECTS_APPLIED,
                "Expanded tower fixture"));
        result(repository.completeOperation(priorOperation, 1, "Expanded tower fixture"));
        result(repository.beginStructureIntent(exit.intent(), catalog.revision()));
        result(repository.advanceOperation(operationId, 0, Phase.INTENT, exit.phase(), exit.evidence()));
        return catalog.revision();
    }

    private PaperStructureRecoveryCoordinator coordinator(long revision, CommitPermit permit, LongSupplier clock) {
        var lease = new PaperStructureRecoveryCoordinator.Authorization(revision, GroundPolicy.DEFAULT, permit);
        return new PaperStructureRecoveryCoordinator(repository, owner, (operation, snapshot) -> {
            owner.assertOwner();
            witnessCalls++;
            return new Expected(priorOperation, expectedHelmet, expectedStage, savedTicksLived,
                    new CoverageProof(coverage, provenance));
        }, (operation, snapshot) -> {
            owner.assertOwner();
            return authorized ? lease : null;
        }, clock);
    }

    private <T> T drain(CompletableFuture<T> future) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!future.isDone() && System.nanoTime() < limit) {
            owner.run();
            if (!future.isDone()) Thread.sleep(1);
        }
        return result(future);
    }

    private static <T> T result(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    private void applyWorldEffects() {
        blocks.put(cell(81), AIR);
        equipped = null;
    }

    private void assertMixed(Operation operation) {
        var observation = observe(operation);
        assertEquals("MIXED", observation.physical().name());
        assertFalse(observation.candidate());
    }

    private Observation observe(Operation operation) {
        return verifier().observe(operation, row(operation));
    }

    private PaperStructureRecoveryVerifier verifier() {
        return new PaperStructureRecoveryVerifier((operation, snapshot) -> {
            witnessCalls++;
            return new Expected(priorOperation, expectedHelmet, expectedStage, savedTicksLived,
                    new CoverageProof(coverage, provenance));
        }, (operation, snapshot) -> {
            authorizationCalls++;
            return authorized;
        });
    }

    private TowerSnapshot row(Operation operation) {
        return new TowerSnapshot(operation.before(), 9, operationId);
    }

    private Operation recovery(Phase phase) { return recovery(phase, 8); }

    private Operation recovery(Phase phase, long version) {
        var prior = new Tower(towerId, "fixture", 80, 100, Form.EXPANDED, 2, 2, controller, base,
                false, false, 0, 0);
        var recovered = new Tower(towerId, "fixture", 80, 100, Form.GROUND, 3, 3, null, null,
                false, false, phase == Phase.COMPLETE ? 60_100 : 0, 0);
        var before = new State(prior, null, List.of(
                blockComponent(0, 81, IRON), blockComponent(1, 82, AIR), blockComponent(2, 83, AIR),
                new Component("visual.0", ComponentKind.ENTITY, worldId, 4, 81, 4,
                        null, null, standId, "minecraft:armor_stand")));
        var after = new State(recovered, new Ground(stageId, worldId, 0, 0, operationId, "active"), List.of());
        var captured = new LinkedHashMap<Cell, String>();
        captured.put(cell(81), IRON);
        String caller = "Request[operation=" + operationId + ", tower=" + towerId + ", rowVersion=" + version
                + ", generation=2, revision=2, actor=" + controller + ", session=" + UUID.randomUUID()
                + ", action=ADMIN_RECOVER, base=" + base + ", policy=" + new Policy(1, 50, 60_000, 90, true)
                + "]\nSource=none;captured=" + captured + ";blocks=[];visualTemplates=[];beforeVisuals=["
                + standId + ":" + Base64.getEncoder().encodeToString(expectedHelmet.copy())
                + "];stagedVisuals=[];stagedGround=" + stageId;
        var effects = RecoveryEnvelope.timedStructure(STRUCTURE_EXIT_RECOVER, anchor, new Document(1, caller), 60_000);
        var intent = new Intent(operationId, towerId, version, 2, 2, STRUCTURE_EXIT_RECOVER, after, effects);
        long phaseRevision = switch (phase) {
            case INTENT -> 0;
            case EFFECTS_APPLIED -> 1;
            default -> 2;
        };
        var phaseEvidence = switch (phase) {
            case INTENT -> "Intent recorded; world effects unverified";
            case EFFECTS_APPLIED -> "Owner verified named structure effects; world/player saves remain independent";
            default -> "Verified structure effects, not an atomic Minecraft save";
        };
        return new Operation(intent, before, phase, phaseRevision, phaseEvidence);
    }

    private Component blockComponent(int index, int y, String expected) {
        return new Component("cell." + index, ComponentKind.BLOCK, worldId, 4, y, 4,
                AIR, expected, null, null);
    }

    private Cell cell(int y) {
        return new Cell(worldId, 4, y, 4);
    }

    private Block block(Cell cell) {
        assertTrue(loaded, "Verifier must not read world blocks in an unloaded chunk");
        assertTrue(blocks.containsKey(cell), "Unexpected block coordinate");
        return proxy(Block.class, (method, args) -> switch (method.getName()) {
            case "getBlockData" -> proxy(BlockData.class, (nested, ignored) -> switch (nested.getName()) {
                case "getAsString" -> blocks.get(cell);
                default -> throw unexpected(nested.getName());
            });
            default -> throw unexpected(method.getName());
        });
    }

    private ArmorStand stand(UUID id, Map<NamespacedKey, Object> tags) {
        var equipment = proxy(EntityEquipment.class, (method, args) -> switch (method.getName()) {
            case "getHelmet" -> equipped;
            default -> throw unexpected(method.getName());
        });
        return proxy(ArmorStand.class, (method, args) -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getWorld" -> world;
            case "getLocation" -> new Location(world, 4.5, 81, 4.5);
            case "isMarker", "isInvisible", "isInvulnerable", "isPersistent", "isValid" -> true;
            case "hasGravity" -> false;
            case "getEquipment" -> equipment;
            case "remove" -> {
                owner.assertOwner();
                entities.removeIf(entity -> entity.getUniqueId().equals(id));
                onVisualRemoval.run();
                yield null;
            }
            case "getPersistentDataContainer" -> data(tags);
            default -> throw unexpected(method.getName());
        });
    }

    private Item stagedItem() {
        return proxy(Item.class, (method, args) -> switch (method.getName()) {
            case "getUniqueId" -> stageId;
            case "getWorld" -> world;
            case "getLocation" -> new Location(world, 4.5, stageY, 4.5);
            case "getVelocity" -> velocity;
            case "getOwner" -> itemOwner;
            case "getThrower" -> thrower;
            case "isValid", "isPersistent" -> true;
            case "canPlayerPickup" -> pickup;
            case "canMobPickup" -> mobPickup;
            case "isInvulnerable" -> invulnerable;
            case "isUnlimitedLifetime" -> unlimited;
            case "hasGravity" -> gravity;
            case "getTicksLived" -> ticksLived;
            case "setCanPlayerPickup", "setCanMobPickup", "setInvulnerable", "setGravity", "setUnlimitedLifetime",
                    "setPickupDelay" -> {
                owner.assertOwner();
                switch (method.getName()) {
                    case "setCanPlayerPickup" -> pickup = (boolean) args[0];
                    case "setCanMobPickup" -> mobPickup = (boolean) args[0];
                    case "setInvulnerable" -> invulnerable = (boolean) args[0];
                    case "setGravity" -> gravity = (boolean) args[0];
                    case "setUnlimitedLifetime" -> unlimited = (boolean) args[0];
                    case "setPickupDelay" -> pickupDelay = (int) args[0];
                    default -> throw unexpected(method.getName());
                }
                yield null;
            }
            case "getItemStack" -> stageStack;
            case "getPersistentDataContainer" -> data(stageTags);
            default -> throw unexpected(method.getName());
        });
    }

    private PersistentDataContainer data(Map<NamespacedKey, Object> tags) {
        return proxy(PersistentDataContainer.class, (method, args) -> switch (method.getName()) {
            case "get" -> tags.get(args[0]);
            case "has" -> tags.containsKey(args[0]);
            case "remove" -> {
                owner.assertOwner();
                tags.remove(args[0]);
                yield null;
            }
            default -> throw unexpected(method.getName());
        });
    }

    private static AssertionError unexpected(String method) {
        return new AssertionError("Unexpected Paper API call " + method);
    }

    private static NamespacedKey key(String value) {
        return new NamespacedKey("infernolantern", value);
    }
}
