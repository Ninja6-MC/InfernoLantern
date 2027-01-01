package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.catalog.CatalogCodec;
import com.ninja6.infernolantern.catalog.CatalogConfig.Definition;
import com.ninja6.infernolantern.catalog.LightReconciler;
import com.ninja6.infernolantern.recovery.PaperRecoveryPort.CoverageProof;
import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.StructureLifecycle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Read-only custody verification for the native award and structure journal. */
public final class NativePortableCustody {
    private static final List<String> COMPACT_CYCLE = List.of("structure-place", "structure-break", "item-pickup");
    /** Maximum total registered units supported by startup and the award save fence. */
    public static final int MAX_AWARD_ITEMS = MAX_PAGE;
    private static final int MAX_COMPENSATED_PLACEMENTS = 16;
    private static final int MAX_PHYSICAL_HISTORY = 1 + COMPACT_CYCLE.size() + MAX_COMPENSATED_PLACEMENTS;
    private static final int MAX_EXPANSION_ATTEMPTS = 8;
    private static final String EXPAND = "structure-expand";
    static final String SWITCH_KIND = "catalog-switch";
    static final Document SWITCH_CAPTURE = new Document(1, "Atomic native player preference update");
    static final String SWITCH_EVIDENCE = "Exact native player preference committed without world effects";
    static final String DAMAGE_KIND = "catalog-damage";
    static final String REPAIR_COOLING_KIND = "catalog-repair-cooling";
    static final String MAXIMUM_KIND = "catalog-maximum-hp";
    static final String HEALTH_CAPTURE = "Atomic native tower health update";
    static final String DEPOSIT_REPAIR = "stock-deposit-repair";
    static final String DEPOSIT_SPENT = "Exact repair deposit and HP committed";
    static final String HEALTH_EVIDENCE = "Exact native tower health committed without world effects";
    // A journal operation can hold two MAX_PAYLOAD states and a MAX_PAYLOAD recipe.
    // Leave room first for damage and fresh exits, then for already admitted settlement
    // and its exact review hold (two additional snapshots if activation is uncertain).
    static final long OPTIONAL_DB_BYTES = NativeReservationSnapshot.MAX_DATABASE_BYTES - 32L * MAX_PAYLOAD;
    static final long HEALTH_DB_BYTES = NativeReservationSnapshot.MAX_DATABASE_BYTES - 16L * MAX_PAYLOAD;
    private static final long FRESH_EXIT_DB_BYTES = NativeReservationSnapshot.MAX_DATABASE_BYTES - 8L * MAX_PAYLOAD;
    private static final long REVIEW_DB_BYTES = NativeReservationSnapshot.MAX_DATABASE_BYTES - 4L * MAX_PAYLOAD;
    private static final Set<String> EXPANDED_TRANSITIONS =
            Set.of(EXPAND, STRUCTURE_EXIT_COMPACT, STRUCTURE_EXIT_RECOVER, STRUCTURE_DEFEAT);
    private static final String NO_WRITE = "Dormant award identity retained";
    static final String COMPENSATED = "Owner proved source and original structure restored; only owned effects compensated";
    static final String PLACEMENT_INTENT = "Detached native placement recorded before effect admission";
    static final String PLACEMENT_ARMED = "Detached native placement effects admitted";
    static final String PLACEMENT_APPLIED = "Detached native placement effects verified";
    static final String PLACEMENT_ROLLBACK = "Startup verified the untouched native placement and exact saved source";
    static final String PLACEMENT_COMPLETE = "Verified detached native placement effects";
    static final String VERIFIED_STRUCTURE = "Verified structure effects, not an atomic Minecraft save";
    static final String ITEM_PICKUP = "item-pickup";
    static final String PICKUP_INTENT = "Native pickup recorded before effect admission";
    static final String PICKUP_ARMED = "Native pickup effects admitted";
    static final String PICKUP_EFFECTS_APPLIED = "Native pickup effects verified by the owner";
    static final String SAVED_PICKUP = "Native pickup saved sha256=";
    static final String PICKUP_COMPLETE = "Native pickup committed after verified effects";
    static final String PICKUP_ROLLBACK = "Startup verified the original drop and empty pickup destination";
    private static final String ITEM_LOSS = "item-loss";
    private static final Set<String> GROUND_LOSS_CAUSES = Set.of(
            "despawn", "damage-FIRE", "damage-FIRE_TICK", "damage-LAVA", "damage-HOT_FLOOR");
    private static final Set<String> BLAST_GROUND_LOSS_CAUSES = Set.of(
            "damage-BLOCK_EXPLOSION", "damage-ENTITY_EXPLOSION");
    private static final Set<String> NATIVE_PLACEMENT_TERRAIN = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air");

    private NativePortableCustody() {}

    /** The completed compact transitions and their captured inventory evidence. */
    public record Cycle(Operation placement, Operation breaking, Operation pickup,
                        RecoveryEnvelope.Inventory placementSource, RecoveryEnvelope.Inventory pickupSource) {}

    /** The final completed placement, its consumed item, and its staged stand helmet. */
    public record Placed(Operation placement, RecoveryEnvelope.Inventory source, ResourceBytes helmet,
                         Operation current, ResourceBytes compactHelmet) {
        Placed(Operation placement, RecoveryEnvelope.Inventory source, ResourceBytes helmet) {
            this(placement, source, helmet, placement, helmet);
        }
    }

    /** The final completed break and the compact placement that it restored. */
    public record SettledDrop(Placed placement, Operation breaking) {}

    /** The pickup operation and the recorded player's destination slot and ground source bytes. */
    public record InterruptedPickup(Operation operation, RecoveryEnvelope.Inventory destination) {}

    /** Only an unarmed intent can roll back. An observed debit is evidence for inspection only. */
    /** Exact saved debit under current authorization retained through startup settlement. */
    public record AuthorizedRepair(long catalogRevision, RepairPayment.SaveEvidence debit, CoverageProof coverage,
                                   CommitPermit permit, String anchorsSha256) {
        public AuthorizedRepair(long catalogRevision, RepairPayment.SaveEvidence debit, CoverageProof coverage,
                                CommitPermit permit) {
            this(catalogRevision, debit, coverage, permit, null);
        }

        public AuthorizedRepair {
            if (catalogRevision < 0) throw new IllegalArgumentException("Catalog revision");
            Objects.requireNonNull(debit);
            Objects.requireNonNull(coverage);
            Objects.requireNonNull(permit);
        }

        boolean matches(InterruptedRepair repair) {
            return coverage.coverage() == Coverage.MATCHED_COMPLETE && repair.debitObserved()
                    && debit.matches(repair.operation().intent().id(), repair.operation().rowVersion(),
                            repair.payment(), RepairPayment.SaveStage.DEBIT)
                    && !debit.sha256().equals(repair.sourceCheckpoint())
                    && (repair.capturedDebit() == null || repair.capturedDebit().equals(debit.sha256()))
                    && (repair.capturedAnchors() == null || repair.capturedAnchors().equals(anchorsSha256));
        }
    }

    public record InterruptedRepair(Operation operation, RepairPayment payment, String sourceCheckpoint,
                                    String capturedDebit, String capturedAnchors) {
        public InterruptedRepair(Operation operation, RepairPayment payment, String sourceCheckpoint, String capturedDebit) {
            this(operation, payment, sourceCheckpoint, capturedDebit, null);
        }
        public boolean debitObserved() { return operation.phase() == Phase.EFFECTS_APPLIED; }
    }

    /**
     * The journal provides exact active award bytes, or source ground bytes for a pickup.
     * A pickup witness must derive the resulting portable item from the source and final generation.
     * A later compensated placement in that generation records the newest holder and slot.
     * At a placed or dropped checkpoint the holder and slot identify the consumed placement source.
     * The physical history omits validated repair rows. The current tower includes their committed HP.
     */
    public record Checkpoint(UUID holder, int slot, ResourceBytes item, TowerSnapshot tower,
                             List<Operation> history, List<Operation> rollbacks, List<Cycle> cycles,
                             Placed placed, SettledDrop dropped, InterruptedPickup interruptedPickup,
                             List<InterruptedPickup> pickupRollbacks, InterruptedRepair interruptedRepair,
                             List<Operation> expandedHistory, Placed interruptedPlacement,
                             List<Operation> untouchedPlacements) {
        public Checkpoint {
            history = List.copyOf(history);
            rollbacks = List.copyOf(rollbacks);
            cycles = List.copyOf(cycles);
            pickupRollbacks = List.copyOf(pickupRollbacks);
            expandedHistory = List.copyOf(expandedHistory);
            untouchedPlacements = List.copyOf(untouchedPlacements);
        }

        boolean interrupted() {
            return interruptedPickup != null || interruptedRepair != null || interruptedPlacement != null;
        }

        /** An exact saved handoff is valid only until the next physical placement attempt. */
        public boolean confirmedPickup() {
            if (cycles.isEmpty() || tower.state().tower().form() != Form.PORTABLE || interrupted()) return false;
            Operation pickup = cycles.getLast().pickup();
            return pickup.rowVersion() == 4 && pickup.evidence().matches(SAVED_PICKUP + "[0-9a-f]{64}")
                    && pickup.intent().after().tower().generation() == tower.state().tower().generation()
                    && rollbacks.stream().noneMatch(op -> op.intent().expectedRowVersion() > pickup.intent().expectedRowVersion());
        }

        public boolean retrieved() {
            return !cycles.isEmpty();
        }

        /** A verified initial award handoff with no later inventory or world operation. */
        public boolean confirmedInitialAward() {
            var value = tower.state().tower();
            return value.form() == Form.PORTABLE && value.generation() == 1 && history.size() == 1
                    && rollbacks.isEmpty() && expandedHistory.isEmpty() && interruptedPlacement == null;
        }
    }

    /** Runs on the repository worker under the owner lock. The caller independently matches durable Paper saves. */
    @FunctionalInterface
    public interface Witness {
        boolean matches(Checkpoint checkpoint) throws Exception;

        /** Match against the fingerprint of the exact read-only database inspection. */
        default boolean matches(Checkpoint checkpoint, String databaseSha256) throws Exception {
            return matches(checkpoint);
        }

        /** Verify the saved slots and authoritative shared terrain under one retained startup fence. */
        default boolean matchesSettledAwards(List<Checkpoint> checkpoints, Map<Cell, String> restoredTerrain)
                throws Exception { return false; }

        /** Match settled custody while retaining the unresolved recipients through the award fence handoff. */
        default boolean matchesAwardCustody(List<Checkpoint> checkpoints, Map<Cell, String> restoredTerrain,
                List<CampaignDelivery> heldDeliveries) throws Exception {
            return heldDeliveries.isEmpty() && matchesSettledAwards(checkpoints, restoredTerrain);
        }

        default boolean matchesAwardCustody(List<Checkpoint> checkpoints, Map<Cell, String> restoredTerrain,
                List<CampaignDelivery> heldDeliveries, String databaseSha256) throws Exception {
            return matchesAwardCustody(checkpoints, restoredTerrain, heldDeliveries);
        }

        /** Opt into proving current locations instead of requiring unique historical slots. */
        default boolean permitsRelocatedPortableAwards() { return false; }

        /** Whether this portable checkpoint claims its historical player slot at startup. */
        default boolean requiresRecordedPortableSlot(Checkpoint checkpoint) {
            return !permitsRelocatedPortableAwards();
        }

        /** Retain native startup ownership until the owner accepts the provider handoff. */
        default boolean hasAdditionalCustody() { return false; }

        default boolean recheckInterruptedPickup(Checkpoint checkpoint) throws Exception { return false; }

        default boolean recheckInterruptedRepair(Checkpoint checkpoint) throws Exception { return false; }

        /**
         * Retain the complete independently matched saves and exact authorization for this repair.
         * Return the same evidence and permit on recheck, or null when anything changed.
         * Revoke the permit before losing coverage, changing authorization or releasing a fence.
         */
        default AuthorizedRepair authorizedRepair(Checkpoint checkpoint) throws Exception { return null; }

        /** A read-only capability check. It must not admit a player or open an authority route. */
        default boolean offersRepairAuthority(Checkpoint checkpoint, CatalogSnapshot catalog) { return false; }

        /**
         * Called for the exact held repair after guards are installed. Signal true to request
         * the usual exact recheck, or false to leave the startup hold. The signal conveys no
         * authority. The retained owner permit is revoked if the hold closes.
         */
        default void requestRepairAuthority(Checkpoint checkpoint, CatalogSnapshot catalog, CommitPermit retainedOwner,
                Consumer<Boolean> complete) { complete.accept(false); }

        default boolean recheckInterruptedPlacement(Checkpoint checkpoint) throws Exception { return false; }

        default boolean recheckInterruptedCustody(List<Checkpoint> checkpoints) throws Exception {
            for (var checkpoint : checkpoints) {
                boolean matched = checkpoint.interruptedRepair() != null ? recheckInterruptedRepair(checkpoint)
                        : checkpoint.interruptedPlacement() != null ? recheckInterruptedPlacement(checkpoint)
                        : recheckInterruptedPickup(checkpoint);
                if (!matched) return false;
            }
            return true;
        }
    }

    record Match(Checkpoint checkpoint, boolean worldCustody, AwardCohort cohort, Path file, String databaseSha256) {
        List<Checkpoint> recoveries() {
            if (cohort != null) return cohort.checkpoints().stream().filter(Checkpoint::interrupted).toList();
            return checkpoint != null && checkpoint.interrupted() ? List.of(checkpoint) : List.of();
        }

        boolean recheck(Connection connection, Witness witness) throws Exception {
            if (checkpoint != null && checkpoint.interruptedRepair() != null && checkpoint.interruptedRepair().debitObserved()
                    && !databaseSha256.equals(java.util.HexFormat.of().formatHex(fingerprint(file)))) return false;
            return cohort == null ? read(connection, true).filter(checkpoint::equals).isPresent()
                    : cohort.equals(readAwardCohort(connection, witness, true));
        }
    }

    private static boolean hasWorldCustody(Checkpoint checkpoint) {
        return checkpoint.placed() != null || checkpoint.dropped() != null || checkpoint.interruptedPlacement() != null
                || !checkpoint.expandedHistory().isEmpty();
    }

    static Optional<Match> match(Path file, Connection connection, Witness witness, boolean pendingRecovery) {
        try {
            byte[] before = fingerprint(file);
            String databaseSha256 = java.util.HexFormat.of().formatHex(before);
            if (hasOutstandingAwards(connection) || hasMultipleAwardItems(connection)) {
                var cohort = readAwardCohort(connection, witness, pendingRecovery);
                var checkpoints = cohort.checkpoints();
                if (witness.matchesAwardCustody(checkpoints, cohort.restoredTerrain(), cohort.heldDeliveries(), databaseSha256)
                        && Arrays.equals(before, fingerprint(file))) {
                    boolean worldCustody = checkpoints.stream().anyMatch(checkpoint -> hasWorldCustody(checkpoint)
                            || !checkpoint.cycles().isEmpty() || !checkpoint.rollbacks().isEmpty());
                    return Optional.of(new Match(null, worldCustody || witness.hasAdditionalCustody(), cohort, file, databaseSha256));
                }
                return Optional.empty();
            }
            var checkpoint = read(connection, pendingRecovery).orElse(null);
            if (checkpoint != null) {
                if (!witness.matches(checkpoint, databaseSha256)) return Optional.empty();
                // A remainder match alone never authorizes the writer.
                var repair = checkpoint.interruptedRepair();
                if (repair != null && repair.debitObserved() && !witness.recheckInterruptedRepair(checkpoint))
                    return Optional.empty();
            }
            if (Arrays.equals(before, fingerprint(file)))
                return Optional.of(new Match(checkpoint, checkpoint != null && (hasWorldCustody(checkpoint)
                        || witness.hasAdditionalCustody()), null, file, databaseSha256));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) { /* Preserve an unrecognized or unavailable checkpoint. */ }
        return Optional.empty();
    }

    static boolean admits(Connection connection, Intent intent, State before) throws Exception {
        if (intent.kind().equals("structure-activation-review") || intent.kind().equals(LightReconciler.REVIEW_KIND)) {
            return intent.after().equals(before);
        }
        if (intent.kind().equals(LightReconciler.KIND)) {
            var definition = managedDefinition(connection, before.tower().variantId());
            return validLightAdjustment(intent, before, definition);
        }
        long generation = before.tower().generation();
        if (generation == 0) return false;
        int step = (int) ((generation - 1) % COMPACT_CYCLE.size());
        boolean loss = step == COMPACT_CYCLE.size() - 1 && ITEM_LOSS.equals(intent.kind());
        boolean expandedTurn = EXPANDED_TRANSITIONS.contains(intent.kind());
        if (isBlast(intent.kind())) {
            if (step != 1 || blastKind(before.tower().form()) == null
                    || !intent.kind().equals(blastKind(before.tower().form()))) return false;
        } else if (before.tower().form() == Form.EXPANDED && !expandedTurn
                || !expandedTurn && !loss && !COMPACT_CYCLE.get(step).equals(intent.kind())) return false;
        var recipe = RecoveryEnvelope.decode(intent.effects()).orElse(null);
        var shape = new Operation(intent, before, Phase.INTENT, 0, "Native portable admission");
        return recipe != null && RecoveryEnvelope.supports(shape, recipe)
                && (!loss || admitsGroundLoss(connection, intent, before, recipe))
                && (!EXPAND.equals(intent.kind()) || hasExpansionRoom(connection, before.tower().id()))
                && hasPhysicalRoom(connection, before.tower().id(), step);
    }

    /** Keep the original custody recipe interpretable under a changed capability policy. */
    static boolean compatibleCatalog(Definition original, Definition changed) {
        return changed == null || original.geometry().equals(changed.geometry())
                && original.defaultLight() == changed.defaultLight()
                && original.defaultDefence() == changed.defaultDefence();
    }

    private static boolean validPreferenceChange(Intent intent, State before) {
        var tower = before.tower();
        var after = intent.after().tower();
        boolean changed = tower.light() != after.light() || tower.defence() != after.defence();
        return tower.form() == Form.EXPANDED && changed && intent.effects().equals(SWITCH_CAPTURE)
                && intent.after().equals(new State(new Tower(tower.id(), tower.variantId(), tower.hp(),
                        tower.maximumHp(), tower.form(), tower.generation(), tower.deploymentRevision(),
                        tower.controller(), tower.position(), after.light(), after.defence(),
                        tower.expandAfter(), tower.repairAfter()), null, before.components()));
    }

    static long admissionBudget(Intent intent, State before) {
        return switch (intent.kind()) {
            case EXPAND, "structure-place", RepairPayment.KIND, CampaignDelivery.KIND -> OPTIONAL_DB_BYTES;
            case LightReconciler.KIND -> intent.after().components().stream().anyMatch(component ->
                    component.kind() == ComponentKind.BLOCK && !component.originalState().equals(component.expectedState())
                            && !before.components().contains(component)) ? OPTIONAL_DB_BYTES : FRESH_EXIT_DB_BYTES;
            case "structure-activation-review", LightReconciler.REVIEW_KIND -> REVIEW_DB_BYTES;
            default -> FRESH_EXIT_DB_BYTES;
        };
    }

    static void requireFileBudget(Connection connection, long maximum) throws SQLException {
        if (!withinFileBudget(connection, maximum)) throw new RepositoryException.NativeCapacity();
    }

    static boolean withinFileBudget(Connection connection, long maximum) throws SQLException {
        // The writer sees allocated logical pages even while they are still in WAL.
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT page_count * page_size FROM pragma_page_count(), pragma_page_size()")) {
            return rows.next() && rows.getLong(1) <= maximum;
        }
    }

    static long healthReceiptEnd(long expectedVersion, long receiptVersion) {
        return Math.addExact(Math.addExact(expectedVersion, receiptVersion), 1);
    }

    static boolean validHealthChange(String kind, State before, State after) {
        Tower t = before.tower();
        Tower changed = after.tower();
        if (DAMAGE_KIND.equals(kind)) {
            if (t.form() != Form.EXPANDED || t.hp() <= 0 || changed.hp() > t.hp()
                    || changed.maximumHp() != t.maximumHp() || changed.repairAfter() < t.repairAfter()) return false;
        } else if (REPAIR_COOLING_KIND.equals(kind)) {
            if (t.form() != Form.EXPANDED || t.hp() <= 0 || changed.hp() != t.hp()
                    || changed.maximumHp() != t.maximumHp() || changed.repairAfter() <= t.repairAfter()) return false;
        } else {
            if (!MAXIMUM_KIND.equals(kind) || (t.form() == Form.LOST && t.generation() != 0)
                    || changed.maximumHp() == t.maximumHp() || changed.hp() != Math.min(t.hp(), changed.maximumHp())
                    || changed.repairAfter() != t.repairAfter()) return false;
        }
        return after.equals(new State(new Tower(t.id(), t.variantId(), changed.hp(), changed.maximumHp(),
                t.form(), t.generation(), t.deploymentRevision(), t.controller(), t.position(), t.light(), t.defence(),
                t.expandAfter(), changed.repairAfter()), before.ground(), before.components()));
    }

    private static boolean validLightAdjustment(Intent intent, State before, Definition definition) {
        var after = intent.after();
        if (before.tower().form() != Form.EXPANDED || !before.tower().equals(after.tower())) return false;
        var snapshot = new TowerSnapshot(before, intent.expectedRowVersion(), null);
        var oldCell = LightReconciler.lightCell(snapshot, definition.geometry());
        var newCell = LightReconciler.lightCell(new TowerSnapshot(after, intent.expectedRowVersion(), null),
                definition.geometry());
        boolean recaptured = !oldCell.originalState().equals(newCell.originalState());
        if (oldCell.equals(newCell) || !LightReconciler.permitsCellUpdate(oldCell, newCell)
                || !intent.effects().equals(LightReconciler.capture(oldCell, newCell))
                || !validLightBlock(newCell) || !recaptured && !validLightBlock(oldCell)) return false;
        var expected = new ArrayList<>(before.components());
        expected.replaceAll(component -> component.equals(oldCell) ? newCell : component);
        return after.components().equals(expected);
    }

    private static boolean validLightBlock(Component cell) {
        boolean water = "minecraft:water[level=0]".equals(cell.originalState());
        if (!water && !NATIVE_PLACEMENT_TERRAIN.contains(cell.originalState())) return false;
        if (cell.originalState().equals(cell.expectedState())) return true;
        for (int level = 1; level <= 15; level++) {
            if (cell.expectedState().equals("minecraft:light[level=" + level + ",waterlogged=" + water + "]")) return true;
        }
        return false;
    }

    /** Called only inside witnessed repair admission, before the matching escrow is inserted. */
    static boolean admitsRepair(Intent intent, State before, Escrow escrow) {
        return RepairPayment.KIND.equals(intent.kind()) && repairForm(before.tower())
                && before.tower().generation() > 0
                && (before.tower().generation() - 1) % COMPACT_CYCLE.size() == 1
                && RepairPayment.changesOnlyHp(before, intent.after())
                && intent.effects().version() == RepairPayment.FENCED_VERSION
                && RepairPayment.witnessedBefore(intent.effects(), escrow) != null;
    }

    private static boolean repairForm(Tower tower) {
        return tower.form() == Form.COMPACT || tower.form() == Form.EXPANDED && tower.hp() > 0;
    }

    private static long countRepairEscrows(Connection connection) throws SQLException, IOException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT COUNT(*) FROM repair_escrows")) {
            require(rows.next());
            return rows.getLong(1);
        }
    }

    private static long countRepairEscrows(Connection connection, UUID tower) throws SQLException, IOException {
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM repair_escrows WHERE tower_id=?")) {
            query.setString(1, tower.toString());
            try (var rows = query.executeQuery()) {
                require(rows.next());
                return rows.getLong(1);
            }
        }
    }

    public enum GroundLossPolicy {
        GENERIC, NATIVE_STRUCTURE, NATIVE_BLAST;

        public boolean permits(String cause) {
            return switch (this) {
                case GENERIC -> cause.equals("despawn") || cause.matches("damage-[A-Z_]+");
                case NATIVE_STRUCTURE -> GROUND_LOSS_CAUSES.contains(cause);
                case NATIVE_BLAST -> GROUND_LOSS_CAUSES.contains(cause) || BLAST_GROUND_LOSS_CAUSES.contains(cause);
            };
        }
    }

    private static boolean admitsGroundLoss(Connection connection, Intent intent, State before,
                                            RecoveryEnvelope.Context recipe) throws Exception {
        var cause = recipe.original();
        return cause.version() == 1 && intent.effects().equals(RecoveryEnvelope.item(ITEM_LOSS, recipe.anchor(), cause))
                && groundLossPolicy(connection, before, intent.expectedRowVersion())
                        .filter(policy -> policy.permits(cause.content())).isPresent();
    }

    static Optional<GroundLossPolicy> groundLossPolicy(Connection connection, State before, long rowVersion)
            throws Exception {
        var ground = before.ground();
        if (ground == null || !"active".equals(ground.status())) return Optional.empty();
        var breaking = SqliteRepository.loadOperation(connection, ground.deliveryOperation());
        if (breaking == null || breaking.phase() != Phase.COMPLETE || breaking.rowVersion() != 2
                || !isGroundExit(breaking.intent().kind()) || !VERIFIED_STRUCTURE.equals(breaking.evidence())) return Optional.empty();
        var delivered = breaking.intent().after();
        var context = RecoveryEnvelope.decode(breaking.intent().effects()).orElse(null);
        if (!ground.equals(delivered.ground()) || !delivered.tower().id().equals(before.tower().id())
                || context == null || !RecoveryEnvelope.supports(provisionalExit(breaking, context, true), context)
                || !matchesGroundHistory(connection, breaking, before, rowVersion)) return Optional.empty();
        return Optional.of(isBlast(breaking.intent().kind()) ? GroundLossPolicy.NATIVE_BLAST : GroundLossPolicy.NATIVE_STRUCTURE);
    }

    /** The original delivery stays authoritative through proved HP-only migrations and untouched pickups. */
    private static boolean matchesGroundHistory(Connection connection, Operation delivery, State current, long rowVersion)
            throws Exception {
        long version = Math.addExact(delivery.intent().expectedRowVersion(), 2);
        State state = delivery.intent().after();
        if (version >= rowVersion) return version == rowVersion && state.equals(current);
        try (var query = connection.prepareStatement("""
                SELECT id FROM operations WHERE tower_id=? AND expected_version>=? AND expected_version<?
                ORDER BY expected_version
                """)) {
            query.setString(1, current.tower().id().toString());
            query.setLong(2, version);
            query.setLong(3, rowVersion);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var operation = SqliteRepository.loadOperation(connection, uuid(rows, "id"));
                    if (operation == null || operation.intent().expectedRowVersion() != version
                            || !state.equals(operation.before())) return false;
                    var intent = operation.intent();
                    if (MAXIMUM_KIND.equals(intent.kind()) && operation.phase() == Phase.COMPLETE && operation.rowVersion() == 0
                            && HEALTH_EVIDENCE.equals(operation.evidence()) && intent.effects().equals(new Document(1, HEALTH_CAPTURE))
                            && validHealthChange(MAXIMUM_KIND, state, intent.after())) {
                        state = intent.after();
                        version = healthReceiptEnd(version, operation.rowVersion());
                    } else if (ITEM_PICKUP.equals(intent.kind()) && operation.phase() == Phase.ROLLED_BACK && operation.rowVersion() == 2
                            && PICKUP_ROLLBACK.equals(operation.evidence())) {
                        verifyPickupAttempt(operation, PICKUP_ROLLBACK);
                        version = Math.addExact(version, 2);
                    } else return false;
                }
            }
        }
        return version == rowVersion && state.equals(current);
    }

    private static boolean isGroundExit(String kind) {
        return "structure-break".equals(kind) || STRUCTURE_EXIT_RECOVER.equals(kind) || isBlast(kind);
    }

    private static boolean isBlast(String kind) {
        return STRUCTURE_BLAST.equals(kind) || STRUCTURE_EXIT_BLAST.equals(kind);
    }

    private static String blastKind(Form form) {
        return switch (form) {
            case COMPACT -> STRUCTURE_BLAST;
            case EXPANDED -> STRUCTURE_EXIT_BLAST;
            default -> null;
        };
    }

    private static boolean hasExpansionRoom(Connection connection, UUID tower) throws SQLException {
        // Every completed expansion can retain one completed exit. Compensated exits
        // consume neither this budget nor the budget for physical custody changes.
        try (var query = connection.prepareStatement("""
                SELECT count(*) FROM (SELECT 1 FROM operations WHERE tower_id=? AND kind=? LIMIT ?)
                """)) {
            query.setString(1, tower.toString());
            query.setString(2, EXPAND);
            query.setInt(3, MAX_EXPANSION_ATTEMPTS);
            try (var rows = query.executeQuery()) {
                return rows.next() && rows.getInt(1) < MAX_EXPANSION_ATTEMPTS;
            }
        }
    }

    /** Reserve room for all remaining physical steps before changing custody. */
    private static boolean hasPhysicalRoom(Connection connection, UUID tower, int step) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT COUNT(*), COUNT(CASE WHEN kind='structure-place' AND phase='ROLLED_BACK' THEN 1 END)
                FROM (SELECT kind,phase FROM operations
                      WHERE tower_id=? AND kind NOT IN (?,?,?,?,?,?,?,?,?)
                        AND NOT (phase='ROLLED_BACK' AND (kind IN (?,?,?,?) OR (kind=? AND evidence=?))) LIMIT ?)
                """)) {
            query.setString(1, tower.toString());
            query.setString(2, RepairPayment.KIND);
            query.setString(3, EXPAND);
            query.setString(4, STRUCTURE_EXIT_COMPACT);
            query.setString(5, SWITCH_KIND);
            query.setString(6, LightReconciler.KIND);
            query.setString(7, DAMAGE_KIND);
            query.setString(8, MAXIMUM_KIND);
            query.setString(9, STRUCTURE_DEFEAT);
            query.setString(10, REPAIR_COOLING_KIND);
            query.setString(11, CampaignDelivery.KIND);
            query.setString(12, STRUCTURE_EXIT_RECOVER);
            query.setString(13, STRUCTURE_BLAST);
            query.setString(14, STRUCTURE_EXIT_BLAST);
            query.setString(15, ITEM_PICKUP);
            query.setString(16, PICKUP_ROLLBACK);
            query.setInt(17, MAX_PHYSICAL_HISTORY);
            try (var result = query.executeQuery()) {
                return result.next() && result.getInt(1) <= MAX_PHYSICAL_HISTORY - (COMPACT_CYCLE.size() - step)
                        && (step != 0 || result.getInt(2) < MAX_COMPENSATED_PLACEMENTS);
            }
        }
    }

    private static byte[] fingerprint(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            for (int n; (n = input.read(buffer)) != -1;) {
                total += n;
                require(total <= NativeReservationSnapshot.MAX_DATABASE_BYTES);
                digest.update(buffer, 0, n);
            }
        }
        return digest.digest();
    }

    private static boolean hasOutstandingAwards(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT 1 FROM campaign_progress WHERE operation_id IS NOT NULL LIMIT 1")) {
            return rows.next();
        }
    }

    private static boolean hasMultipleAwardItems(Connection connection) throws SQLException, IOException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT quantity FROM awards LIMIT 2")) {
            return rows.next() && (integer(rows, "quantity") > 1 || rows.next());
        }
    }

    /** Project each custody history under the same validated native database snapshot. */
    record AwardCohort(List<Checkpoint> checkpoints, Map<Cell, String> restoredTerrain,
                       List<CampaignDelivery> heldDeliveries, List<Operation> heldOperations,
                       Set<Cell> reservations) {}

    private static AwardCohort readAwardCohort(Connection connection, Witness witness, boolean pendingRecovery)
            throws Exception {
        verifyManagedVariants(connection);
        var actualReservations = NativeReservationSnapshot.inspect(connection).orElseThrow(IOException::new);
        var expectedReservations = new HashSet<Cell>();
        var currentTerrain = new HashSet<Cell>();

        var checkpoints = new ArrayList<Checkpoint>();
        var heldDeliveries = new ArrayList<CampaignDelivery>();
        var heldOperations = new ArrayList<Operation>();
        var heldSlots = new HashSet<SavedSlot>();
        var allocated = new HashSet<UUID>();
        var occupiedSlots = new HashSet<SavedSlot>();
        var currentEntities = new HashSet<UUID>();
        int configuredItems = 0;
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT * FROM awards ORDER BY id LIMIT " + (MAX_AWARD_ITEMS + 1))) {
            while (rows.next()) {
                var award = campaignAward(rows);
                configuredItems = Math.addExact(configuredItems, Math.toIntExact(award.quantity()));
                require(configuredItems <= MAX_AWARD_ITEMS);
                verifyAwardHold(connection, award);
                var progress = settledProgress(connection, award);
                long cancellations = 0;
                var definition = managedDefinition(connection, award.variantId());
                for (long index = 0; index < progress.delivered(); index++) {
                    UUID id = CampaignDelivery.towerId(award.id(), index);
                    var verified = verifyAwardTower(connection, award, definition, id, false, pendingRecovery);
                    require(allocated.add(id));
                    var checkpoint = verified.checkpoint();
                    require(addEntityIds(currentEntities, checkpoint.tower().state()));
                    if (checkpoint.placed() == null && checkpoint.dropped() == null
                            && witness.requiresRecordedPortableSlot(checkpoint))
                        require(occupiedSlots.add(new SavedSlot(checkpoint.holder(), checkpoint.slot())));
                    for (Cell cell : settledReservations(checkpoint))
                        require(expectedReservations.add(cell));
                    if (checkpoint.placed() != null) {
                        for (var component : checkpoint.tower().state().components()) {
                            if (component.kind() == ComponentKind.BLOCK)
                                currentTerrain.add(new Cell(component.world(), component.x(), component.y(), component.z()));
                        }
                    }
                    checkpoints.add(checkpoint);
                    cancellations = Math.addExact(cancellations, verified.cancellations());
                }
                if (progress.nextTower() != null) {
                    UUID id = progress.nextTower();
                    require(allocated.add(id));
                    if (progress.operation() == null) {
                        var verified = verifyAwardTower(connection, award, definition, id, true, false);
                        cancellations = Math.addExact(cancellations, verified.cancellations());
                    } else {
                        var tower = SqliteRepository.loadTower(connection, id);
                        verifyGroundRow(connection, tower, id);
                        var history = readTowerHistory(connection, tower, award, definition, false,
                                countRepairEscrows(connection, id), false, progress.operation());
                        var delivery = CampaignDelivery.decode(history.heldAward().intent().effects());
                        require(heldSlots.add(new SavedSlot(delivery.recipient(), delivery.slot())));
                        heldDeliveries.add(delivery);
                        heldOperations.add(history.heldAward());
                        cancellations = Math.addExact(cancellations, history.cancellations());
                    }
                }
                long minimum = Math.multiplyExact(2, Math.addExact(cancellations, progress.delivered()));
                requireAwardVersion(award, Math.addExact(minimum, progress.operation() == null ? 0 : 1));
            }
        }
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT id FROM towers LIMIT " + (MAX_AWARD_ITEMS + 1))) {
            while (rows.next()) require(allocated.remove(uuid(rows, "id")));
        }
        boolean pendingAward = heldOperations.stream().anyMatch(operation -> operation.phase() != Phase.COMPLETE);
        boolean pendingCustody = checkpoints.stream().anyMatch(Checkpoint::interrupted);
        require(allocated.isEmpty() && actualReservations.equals(expectedReservations)
                && pendingRecovery == (pendingCustody || pendingAward));
        return new AwardCohort(List.copyOf(checkpoints), TerrainSettlement.finalRestorations(connection, currentTerrain),
                List.copyOf(heldDeliveries), List.copyOf(heldOperations), actualReservations);
    }

    private record SavedSlot(UUID holder, int slot) {}

    private static CampaignProgress settledProgress(Connection connection, Award award) throws Exception {
        var id = award.id().toString();
        try (var progress = connection.prepareStatement("SELECT * FROM campaign_progress WHERE award_id=?");
             var links = connection.prepareStatement("SELECT count(*) FROM award_towers WHERE award_id=?")) {
            progress.setString(1, id);
            links.setString(1, id);
            try (var row = progress.executeQuery(); var linked = links.executeQuery()) {
                require(row.next() && linked.next());
                Object next = row.getObject("next_tower");
                Object operation = row.getObject("operation_id");
                var receipt = new CampaignProgress(award, integer(row, "delivered"),
                        next == null ? null : uuid(row, "next_tower"), operation == null ? null : uuid(row, "operation_id"));
                require(receipt.nextTower() == null || receipt.nextTower()
                        .equals(CampaignDelivery.towerId(award.id(), receipt.delivered())));
                require(linked.getLong(1) == receipt.delivered() + (next == null ? 0 : 1));
                return receipt;
            }
        }
    }

    private record SettledAwardTower(Checkpoint checkpoint, long cancellations) {}

    private static SettledAwardTower verifyAwardTower(Connection connection, Award award, Definition definition,
            UUID towerId, boolean dormant, boolean allowRecovery) throws Exception {
        try (var link = connection.prepareStatement("SELECT 1 FROM award_towers WHERE award_id=? AND tower_id=?")) {
            link.setString(1, award.id().toString());
            link.setString(2, towerId.toString());
            try (var row = link.executeQuery()) { require(row.next()); }
        }
        var tower = SqliteRepository.loadTower(connection, towerId);
        require(tower != null && tower.state().tower().variantId().equals(award.variantId())
                && (tower.state().tower().form() == Form.LOST) == dormant);
        boolean recovering = !tower.mutationReady();
        var state = tower.state().tower();
        require(!recovering || allowRecovery && (state.form() == Form.GROUND || state.form() == Form.PORTABLE || repairForm(state)));
        verifyGroundRow(connection, tower, towerId);
        var history = readTowerHistory(connection, tower, award, definition, recovering,
                countRepairEscrows(connection, towerId), dormant);
        var repair = history.interruptedRepair();
        require(!recovering || history.interruptedPickup() != null || history.interruptedPlacement() != null
                || repair != null && !repair.debitObserved());
        var checkpoint = dormant ? null : settledCheckpoint(tower, award, history);
        return new SettledAwardTower(checkpoint, history.cancellations());
    }


    static Optional<Checkpoint> read(Connection connection, boolean pendingRecovery) throws Exception {
        long repairEscrows = countRepairEscrows(connection);
        try (var query = connection.createStatement()) {
            try (var rows = query.executeQuery("SELECT 1 FROM catalog_award_holds LIMIT 1")) {
                require(!rows.next());
            }
            try (var rows = query.executeQuery("PRAGMA foreign_key_check")) {
                require(!rows.next());
            }
        }
        verifyManagedVariants(connection);

        UUID towerId;
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM towers LIMIT 2")) {
            if (!row.next()) {
                require(!pendingRecovery && repairEscrows == 0);
                requireNoSpatialState(connection);
                verifyGroundRow(connection, null);
                verifyUnstartedAward(connection);
                return Optional.empty();
            }
            towerId = uuid(row, "id");
            Object form = row.getObject("form");
            if (pendingRecovery) {
                require("GROUND".equals(form) || "COMPACT".equals(form) || "EXPANDED".equals(form) || "PORTABLE".equals(form));
                uuid(row, "active_operation");
            } else {
                require(("PORTABLE".equals(form) || "LOST".equals(form) || "COMPACT".equals(form) || "EXPANDED".equals(form) || "GROUND".equals(form))
                        && row.getObject("active_operation") == null);
            }
            require(row.getObject("hp") instanceof Number && row.getObject("maximum_hp") instanceof Number);
            for (String field : List.of("generation", "deployment_revision", "light", "defence",
                    "expand_after", "repair_after", "row_version")) integer(row, field);
            require(!row.next());
        }
        var tower = SqliteRepository.loadTower(connection, towerId);
        require(tower != null && tower.mutationReady() != pendingRecovery);
        boolean compact = tower.state().tower().form() == Form.COMPACT;
        boolean expanded = tower.state().tower().form() == Form.EXPANDED;
        boolean grounded = tower.state().tower().form() == Form.GROUND;
        if (!compact && !expanded && !(pendingRecovery && tower.state().tower().form() == Form.PORTABLE))
            requireNoSpatialState(connection);
        verifyGroundRow(connection, tower);
        var award = readAward(connection);
        boolean pending = tower.state().tower().form() == Form.LOST;
        require((pending ? award.status() == AwardStatus.PENDING || award.status() == AwardStatus.PAUSED
                : award.status() == AwardStatus.DELIVERED)
                && tower.state().tower().variantId().equals(award.variantId())
                && towerId.equals(CampaignDelivery.towerId(award.id(), 0)));
        verifyAwardLink(connection, award, towerId);
        var definition = verifyProgress(connection, award, pending ? 0 : 1, pending ? towerId : null);
        var journal = readTowerHistory(connection, tower, award, definition, pendingRecovery, repairEscrows, pending);
        requireAwardVersion(award, Math.addExact(Math.multiplyExact(2, journal.cancellations()), pending ? 0 : 2));
        if (pending) return Optional.empty();

        var checkpoint = settledCheckpoint(tower, award, journal);
        if (checkpoint.placed() != null || checkpoint.interruptedPlacement() != null) {
            require(NativeReservationSnapshot.inspect(connection).orElseThrow(IOException::new)
                    .equals(settledReservations(checkpoint)));
        }
        return Optional.of(checkpoint);
    }

    private static Set<Cell> settledReservations(Checkpoint checkpoint) throws IOException {
        if (checkpoint.interruptedPlacement() != null)
            return Set.copyOf(blocks(checkpoint.interruptedPlacement().placement().intent().after()).keySet());
        if (checkpoint.placed() == null) return Set.of();
        var tower = checkpoint.tower().state();
        // A compact manifest owns the base. An expanded-history manifest owns every blocked or clear cell.
        if (!checkpoint.expandedHistory().isEmpty()) return Set.copyOf(blocks(tower).keySet());
        var position = tower.tower().position();
        return Set.of(new Cell(position.world(), position.x(), position.y(), position.z()));
    }

    private static Checkpoint settledCheckpoint(TowerSnapshot tower, Award award, History journal) throws Exception {
        boolean compact = tower.state().tower().form() == Form.COMPACT;
        boolean grounded = tower.state().tower().form() == Form.GROUND;
        if (!journal.expandedHistory().isEmpty() || journal.completed().stream().anyMatch(op -> isBlast(op.intent().kind()))) {
            return verifyExpandedHistory(tower, journal, award);
        }

        var history = journal.completed();
        var delivery = verifyCampaignTransition(history.getFirst(), award, history.getFirst().before());
        require(history.getFirst().evidence().matches("Exact active item in matched player checkpoint [0-9a-f]{64}"));
        int trailing = grounded ? 2 : compact ? 1 : 0;
        var cycles = verifyCycles(history.subList(0, history.size() - trailing), delivery);
        var pickup = cycles.isEmpty() ? null : cycles.getLast().pickupSource();
        UUID holder = pickup == null ? delivery.recipient() : pickup.actor();
        int slot = pickup == null ? delivery.slot() : pickup.slot();
        for (Operation rollback : journal.rollbacks()) {
            var source = verifyPlacementRollback(rollback, delivery);
            if (rollback.before().tower().generation() == tower.state().tower().generation()) {
                holder = source.actor();
                slot = source.slot();
            }
        }
        ResourceBytes item = pickup == null ? delivery.active() : pickup.bytes();
        Placed placed = null;
        SettledDrop dropped = null;
        if (trailing != 0) {
            var placement = verifySettledPlacement(history.get(history.size() - trailing));
            if (pickup == null) require(placement.source().bytes().equals(item));
            holder = placement.source().actor();
            slot = placement.source().slot();
            if (compact) {
                placed = placement;
            } else {
                var breaking = history.getLast();
                verifySettledBreak(breaking, placement);
                UUID entity = breaking.intent().after().ground().entity();
                for (var cycle : cycles) {
                    require(!entity.equals(cycle.breaking().intent().after().ground().entity()));
                    require(!includesEntity(cycle.placement().intent().after(), entity));
                }
                for (var rollback : journal.rollbacks()) {
                    require(!includesEntity(rollback.intent().after(), entity));
                }
                dropped = new SettledDrop(placement, breaking);
            }
        }
        var interruptedPlacement = journal.interruptedPlacement();
        if (interruptedPlacement != null) {
            holder = interruptedPlacement.source().actor();
            slot = interruptedPlacement.source().slot();
        }
        return new Checkpoint(holder, slot, item, tower, history, journal.rollbacks(), cycles, placed, dropped,
                journal.interruptedPickup(), journal.pickupRollbacks(), journal.interruptedRepair(), List.of(),
                interruptedPlacement, journal.untouchedPlacements());
    }

    private static History readTowerHistory(Connection connection, TowerSnapshot tower, Award award, Definition definition,
            boolean pendingRecovery, long repairEscrows, boolean dormantTower) throws Exception {
        return readTowerHistory(connection, tower, award, definition, pendingRecovery, repairEscrows, dormantTower, null);
    }

    private static History readTowerHistory(Connection connection, TowerSnapshot tower, Award award, Definition definition,
            boolean pendingRecovery, long repairEscrows, boolean dormantTower, UUID heldAward) throws Exception {
        require(tower != null && tower.state().tower().variantId().equals(award.variantId()));
        var towerId = tower.state().tower().id();
        double initialMaximum;
        try (var query = connection.prepareStatement("""
                SELECT before_state FROM operations
                WHERE tower_id=? AND expected_version=0 AND kind=? AND typeof(before_state)='blob'
                    AND length(before_state) BETWEEN 1 AND ? LIMIT 2
                """)) {
            query.setString(1, towerId.toString());
            query.setString(2, CampaignDelivery.KIND);
            query.setInt(3, MAX_PAYLOAD);
            try (var rows = query.executeQuery()) {
                require(rows.next());
                initialMaximum = SnapshotCodec.decode(rows.getBytes("before_state")).tower().maximumHp();
                require(!rows.next());
            }
        }
        require(tower.state().tower().form() == Form.LOST || tower.state().tower().maximumHp() == definition.maximumHp());
        var dormant = new State(new Tower(towerId, definition.id(), 0, initialMaximum, Form.LOST,
                0, 0, null, null, definition.defaultLight(), definition.defaultDefence(), 0, 0), null, List.of());
        return readHistory(connection, tower, award, dormant, pendingRecovery, repairEscrows, definition, dormantTower, heldAward);
    }

    private static boolean includesEntity(State state, UUID entity) {
        return state.components().stream().anyMatch(component -> entity.equals(component.entity()));
    }

    private static void verifyManagedVariants(Connection connection) throws SQLException, IOException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT 1 FROM variants v WHERE NOT EXISTS ("
                     + "SELECT 1 FROM catalog_managed_variants m WHERE m.variant_id=v.id) LIMIT 1")) {
            require(!rows.next());
        }
    }

    private static void requireNoSpatialState(Connection connection) throws SQLException, IOException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT 1 FROM manifest_components UNION ALL SELECT 1 FROM structure_cells LIMIT 1")) {
            require(!rows.next());
        }
    }

    private static void verifyGroundRow(Connection connection, TowerSnapshot tower) throws SQLException, IOException {
        verifyGroundRow(connection, tower, null);
    }

    private static void verifyGroundRow(Connection connection, TowerSnapshot tower, UUID id) throws SQLException, IOException {
        var where = id == null ? "" : " WHERE tower_id=?";
        try (var query = connection.prepareStatement("SELECT * FROM ground_representations" + where + " LIMIT 2")) {
            if (id != null) query.setString(1, id.toString());
            try (var row = query.executeQuery()) {
                verifyGroundRow(row, tower);
            }
        }
    }

    private static void verifyGroundRow(ResultSet row, TowerSnapshot tower) throws SQLException, IOException {
        Ground ground = tower == null ? null : tower.state().ground();
        if (ground == null) {
            require(!row.next());
            return;
        }
        require(row.next() && uuid(row, "tower_id").equals(tower.state().tower().id())
                && integer(row, "generation") == tower.state().tower().generation()
                && uuid(row, "entity_id").equals(ground.entity()) && uuid(row, "world").equals(ground.world())
                && integer(row, "chunk_x") == ground.chunkX() && integer(row, "chunk_z") == ground.chunkZ()
                && uuid(row, "delivery_operation").equals(ground.deliveryOperation())
                && "active".equals(text(row, "status")) && integer(row, "payload_version") == 1 && !row.next());
    }

    private static Placed verifySettledPlacement(Operation placement) throws IOException {
        require(placement.rowVersion() == 2 && VERIFIED_STRUCTURE.equals(placement.evidence())
                || placement.rowVersion() == 3 && PLACEMENT_COMPLETE.equals(placement.evidence()));
        return verifyPlacementShape(placement);
    }

    private static Placed verifyPlacementShape(Operation placement) throws IOException {
        var context = shape(placement);
        var source = context.inventory();
        require(source != null && source.slot() < 36 && source.deliveryOperation() == null);
        var state = placement.intent().after();
        var base = state.tower().position();
        var cell = new Cell(base.world(), base.x(), base.y(), base.z());
        var components = state.components();
        require(components.size() == 2 && components.stream().allMatch(component ->
                cell.equals(new Cell(component.world(), component.x(), component.y(), component.z()))));
        var block = components.getFirst();
        var stand = components.getLast();
        require(block.kind() == ComponentKind.BLOCK && "cell.0".equals(block.id())
                && "minecraft:iron_block".equals(block.expectedState())
                && NATIVE_PLACEMENT_TERRAIN.contains(block.originalState())
                && stand.kind() == ComponentKind.ENTITY && "visual.0".equals(stand.id())
                && "minecraft:armor_stand".equals(stand.entityType()));
        String original = context.original().content();
        int evidenceAt = original.indexOf('\n');
        require(evidenceAt > 0);
        require(source.actor().equals(verifyStructureRequest(original.substring(0, evidenceAt),
                placement.intent(), "PLACE", base)));
        var encoder = Base64.getEncoder();
        String physical = original.substring(evidenceAt + 1);
        String prefix = "Source=" + encoder.encodeToString(source.bytes().copy()) + ";captured={" + cell + "="
                + block.originalState() + "};blocks=[" + block + "];visualTemplates=[";
        String suffix = "];beforeVisuals=[];stagedVisuals=[" + stand.entity() + "];stagedGround=none";
        require(physical.startsWith(prefix) && physical.endsWith(suffix)
                && physical.length() > prefix.length() + suffix.length());
        String encoded = physical.substring(prefix.length(), physical.length() - suffix.length());
        byte[] helmet = Base64.getDecoder().decode(encoded);
        require(encoder.encodeToString(helmet).equals(encoded));
        return new Placed(placement, source, new ResourceBytes(helmet));
    }

    private static void verifySettledBreak(Operation breaking, Placed placement) throws IOException {
        require(VERIFIED_STRUCTURE.equals(breaking.evidence()));
        var context = shape(breaking);
        require(context.inventory() == null);
        var compact = placement.placement().intent().after();
        // The preceding history has already proved every intervening repair as HP-only.
        require(RepairPayment.healed(compact, breaking.before().tower().hp()).equals(breaking.before()));
        var base = compact.tower().position();
        var cell = new Cell(base.world(), base.x(), base.y(), base.z());
        var block = compact.components().getFirst();
        var stand = compact.components().getLast();
        var ground = breaking.intent().after().ground();
        require(!ground.entity().equals(stand.entity()));
        String original = context.original().content();
        int evidenceAt = original.indexOf('\n');
        require(evidenceAt > 0);
        verifyStructureRequest(original.substring(0, evidenceAt), breaking.intent(), "BREAK", base);
        String helmet = Base64.getEncoder().encodeToString(placement.helmet().copy());
        String evidence = "Source=none;captured={" + cell + "=" + block.expectedState()
                + "};blocks=[];visualTemplates=[];beforeVisuals=[" + stand.entity() + ":" + helmet
                + "];stagedVisuals=[];stagedGround=" + ground.entity();
        require(original.substring(evidenceAt + 1).equals(evidence));
    }

    private static UUID verifyStructureRequest(String request, Intent intent, String action, Position base) throws IOException {
        String prefix = "Request[operation=" + intent.id() + ", tower=" + intent.towerId()
                + ", rowVersion=" + intent.expectedRowVersion() + ", generation=" + intent.expectedGeneration()
                + ", revision=" + intent.expectedDeploymentRevision() + ", actor=";
        String separator = ", session=";
        if ("DEFEAT".equals(action)) {
            require(request.startsWith(prefix + "null, session=null, action=DEFEAT, base=" + base + ", policy=Policy[")
                    && request.endsWith("]]"));
            return null;
        }
        int actorEnd = prefix.length() + 36;
        int sessionStart = actorEnd + separator.length();
        int sessionEnd = sessionStart + 36;
        require(request.startsWith(prefix) && request.length() >= sessionEnd && request.startsWith(separator, actorEnd));
        String actor = request.substring(prefix.length(), actorEnd);
        var parsedActor = UUID.fromString(actor);
        require(parsedActor.toString().equals(actor));
        String session = request.substring(sessionStart, sessionEnd);
        require(UUID.fromString(session).toString().equals(session));
        String suffix = request.substring(sessionEnd);
        require(suffix.startsWith(", action=" + action + ", base=" + base + ", policy=Policy[") && suffix.endsWith("]]"));
        return parsedActor;
    }

    private static List<Cycle> verifyCycles(List<Operation> history, CampaignDelivery delivery) throws IOException {
        var cycles = new ArrayList<Cycle>();
        for (int at = 1; at < history.size(); at += COMPACT_CYCLE.size()) {
            var placement = history.get(at);
            var breaking = history.get(at + 1);
            var pickup = history.get(at + 2);
            var place = shape(placement);
            var broken = shape(breaking);
            var picked = shape(pickup);
            require(place.inventory() != null && place.inventory().slot() < 36
                    && picked.inventory() != null && picked.inventory().slot() < 36
                    && place.anchor().equals(broken.anchor()) && place.anchor().equals(picked.anchor()));
            if (at == 1) require(place.inventory().bytes().equals(delivery.active()));
            // For later placements, the Paper witness reconstructs the preceding pickup's exact
            // portable item from its captured ground item before comparing these source bytes.
            cycles.add(new Cycle(placement, breaking, pickup, place.inventory(), picked.inventory()));
        }
        return List.copyOf(cycles);
    }

    private static Checkpoint verifyExpandedHistory(TowerSnapshot tower, History journal, Award award) throws Exception {
        var history = journal.completed();
        var delivery = verifyCampaignTransition(history.getFirst(), award, history.getFirst().before());
        require(history.getFirst().evidence().matches("Exact active item in matched player checkpoint [0-9a-f]{64}"));
        var ordered = new ArrayList<>(history.subList(1, history.size()));
        for (var operation : journal.expandedHistory()) {
            if (operation.phase() != Phase.COMPLETE || !STRUCTURE_EXIT_RECOVER.equals(operation.intent().kind()))
                ordered.add(operation);
        }
        ordered.sort(Comparator.comparingLong(op -> op.intent().expectedRowVersion()));

        var cycles = new ArrayList<Cycle>();
        var seenEntities = new HashSet<UUID>();
        Placed placed = null;
        State placedState = null;
        Operation broken = null;
        for (var op : ordered) {
            switch (op.intent().kind()) {
                case "structure-place" -> {
                    require(placed == null);
                    placed = verifySettledPlacement(op);
                    placedState = op.intent().after();
                    require(addEntityIds(seenEntities, op.intent().after()));
                    if (cycles.isEmpty()) require(placed.source().bytes().equals(delivery.active()));
                }
                case LightReconciler.KIND -> {
                    require(placed != null && broken == null && placedState.components().equals(op.before().components()));
                    placedState = op.intent().after();
                }
                case EXPAND, STRUCTURE_EXIT_COMPACT, STRUCTURE_EXIT_RECOVER, STRUCTURE_DEFEAT,
                        STRUCTURE_BLAST, STRUCTURE_EXIT_BLAST, "structure-break" -> {
                    require(placed != null && broken == null);
                    var visual = verifyStructureChange(op, placedState, placed.helmet());
                    require(addEntityIds(seenEntities, op.intent().after()));
                    if (op.phase() == Phase.COMPLETE) {
                        if (visual == null) {
                            broken = op;
                        } else {
                            placed = new Placed(placed.placement(), placed.source(), visual, op, placed.compactHelmet());
                            placedState = op.intent().after();
                        }
                    }
                }
                case ITEM_PICKUP -> {
                    require(placed != null && broken != null);
                    var pick = shape(op);
                    var drop = broken.intent().after().ground();
                    require(pick.inventory() != null && pick.inventory().slot() < 36
                            && pick.anchor().equals(new Anchor(
                                    drop.world(), drop.chunkX(), drop.chunkZ())));
                    cycles.add(new Cycle(placed.placement(), broken, op, placed.source(), pick.inventory()));
                    placed = null;
                    broken = null;
                }
                default -> throw new IOException("Unsupported native operation");
            }
        }

        var pickup = cycles.isEmpty() ? null : cycles.getLast().pickupSource();
        UUID holder = pickup == null ? delivery.recipient() : pickup.actor();
        int slot = pickup == null ? delivery.slot() : pickup.slot();
        for (var rollback : journal.rollbacks()) {
            require(addEntityIds(seenEntities, rollback.intent().after()));
            var source = verifyPlacementRollback(rollback, delivery);
            if (rollback.before().tower().generation() == tower.state().tower().generation()) {
                holder = source.actor();
                slot = source.slot();
            }
        }
        if (placed != null) {
            holder = placed.source().actor();
            slot = placed.source().slot();
        }
        boolean isPlaced = tower.state().tower().position() != null;
        require(isPlaced == (placed != null && broken == null)
                && (tower.state().ground() != null) == (broken != null));
        var dropped = broken == null ? null : new SettledDrop(placed, broken);
        return new Checkpoint(holder, slot, pickup == null ? delivery.active() : pickup.bytes(), tower, history,
                journal.rollbacks(), List.copyOf(cycles), isPlaced ? placed : null, dropped, journal.interruptedPickup(),
                journal.pickupRollbacks(), journal.interruptedRepair(), journal.expandedHistory(),
                null, journal.untouchedPlacements());
    }

    private static boolean addEntityIds(Set<UUID> seen, State state) {
        return state.components().stream().filter(c -> c.kind() == ComponentKind.ENTITY)
                .allMatch(c -> seen.add(c.entity())) && (state.ground() == null || seen.add(state.ground().entity()));
    }

    /** Compare the recorded capture against the exact manifest and previously vouched visual. */
    private static ResourceBytes verifyStructureChange(Operation op, State original, ResourceBytes previousHelmet)
            throws IOException {
        var after = op.intent().after();
        var before = op.before();
        var base = before.tower().position();
        require(base != null && original.components().equals(before.components()));
        var context = RecoveryEnvelope.decode(op.intent().effects()).orElseThrow(IOException::new);
        boolean complete = op.phase() == Phase.COMPLETE;
        require((complete ? VERIFIED_STRUCTURE : COMPENSATED).equals(op.evidence()) && context.inventory() == null);
        String kind = op.intent().kind();
        require(RecoveryEnvelope.supports(provisionalExit(op, context, complete), context));
        String evidence = context.original().content();
        int separator = evidence.indexOf('\n');
        require(separator > 0);
        String request = evidence.substring(0, separator);
        int physicalStart = separator + 1;
        if (isBlast(kind)) {
            physicalStart = evidence.indexOf('\n', physicalStart) + 1;
            require(physicalStart > separator);
            verifyBlastRequest(op.intent(), context, request);
        } else {
            verifyNonBlastRequest(op, context, base, kind, request);
        }

        var priorBlocks = blocks(before);
        var captured = new LinkedHashMap<Cell, String>();
        priorBlocks.forEach((cell, component) -> {
            if (!component.originalState().equals(component.expectedState()))
                captured.put(cell, component.expectedState());
        });
        var oldVisual = visual(before, base);
        String oldHelmet = Base64.getEncoder().encodeToString(previousHelmet.copy());
        var now = blocks(after);
        Component newVisual = null;
        if (after.ground() == null) {
            require(base.equals(after.tower().position()));
            newVisual = visual(after, base);
            var anchor = new Cell(base.world(), base.x(), base.y(), base.z());
            require(now.containsKey(anchor) && now.get(anchor).equals(priorBlocks.get(anchor)));
            if (after.tower().form() == Form.EXPANDED) verifyExpandedBox(base, now.keySet());
            else require(now.size() == 1);
            for (var entry : now.entrySet()) {
                var next = entry.getValue();
                var old = priorBlocks.get(entry.getKey());
                if (!entry.getKey().equals(anchor)) {
                    require(next.originalState().equals(next.expectedState())
                            && openClearanceState(next.originalState()));
                }
                captured.put(entry.getKey(), old != null && !old.originalState().equals(old.expectedState())
                        ? old.expectedState() : next.originalState());
            }
        }
        String prefix = "Source=none;captured=" + captured + ";blocks=" + now.values().stream().toList()
                + ";visualTemplates=[";
        String suffix = "];beforeVisuals=[" + oldVisual.entity() + ":" + oldHelmet + "];stagedVisuals="
                + (newVisual == null ? "[];stagedGround=" + after.ground().entity()
                                    : "[" + newVisual.entity() + "];stagedGround=none");
        String physical = evidence.substring(physicalStart);
        require(physical.startsWith(prefix) && physical.endsWith(suffix)
                && physical.length() >= prefix.length() + suffix.length());
        String encoded = physical.substring(prefix.length(), physical.length() - suffix.length());
        if (newVisual == null) {
            require(encoded.isEmpty());
            return null;
        }
        return decodeHelmet(encoded);
    }

    private static void verifyBlastRequest(Intent intent, RecoveryEnvelope.Context context, String request)
            throws IOException {
        String prefix = "blast-request:" + intent.id() + ":" + intent.towerId() + ":" + intent.expectedRowVersion()
                + ":" + intent.expectedGeneration() + ":" + intent.expectedDeploymentRevision() + ":";
        require(request.startsWith(prefix));
        String[] policy = request.substring(prefix.length()).split(":", -1);
        require(policy.length == 2);
        for (String value : policy) {
            long number = Long.parseLong(value);
            require(number >= 0 && value.equals(Long.toString(number)));
        }
        require(context.exitCooldownMillis() == null
                || context.exitCooldownMillis() == Long.parseLong(policy[1]));
        require(BlastImpact.fromJournal(context.original().content()).operation(intent.towerId()).equals(intent.id()));
    }

    private static void verifyNonBlastRequest(Operation op, RecoveryEnvelope.Context context, Position base,
                                              String kind, String request) throws IOException {
        String action = switch (kind) {
            case EXPAND -> "EXPAND";
            case STRUCTURE_EXIT_COMPACT -> "COMPACT";
            case STRUCTURE_EXIT_RECOVER -> "ADMIN_RECOVER";
            case STRUCTURE_DEFEAT -> "DEFEAT";
            case "structure-break" -> "BREAK";
            default -> throw new IOException("Unsupported structure transition");
        };
        var before = op.before();
        var after = op.intent().after();
        UUID actor = verifyStructureRequest(request, op.intent(), action, base);
        var policy = STRUCTURE_POLICY.matcher(request.substring(request.indexOf(", policy=Policy[")));
        require(policy.matches());
        long duration = Long.parseLong(policy.group(2));
        boolean override = Boolean.parseBoolean(policy.group(4));
        if (EXPAND.equals(kind)) {
            double percent = Double.parseDouble(policy.group(1));
            require(actor.equals(after.tower().controller()) && Double.isFinite(percent) && percent > 0 && percent <= 100
                    && StructureLifecycle.hasExpansionHealth(before.tower(), percent)
                    && (override || Long.parseLong(policy.group(3)) >= before.tower().expandAfter()));
        }
        if (timedStructureExit(kind)) {
            require(context.exitCooldownMillis() != null && context.exitCooldownMillis() == duration);
            require(switch (kind) {
                case STRUCTURE_EXIT_RECOVER -> override;
                case STRUCTURE_DEFEAT -> !override && before.tower().hp() == 0 && "0".equals(policy.group(3));
                default -> override || actor.equals(before.tower().controller());
            });
        }
    }

    private static ResourceBytes decodeHelmet(String encoded) throws IOException {
        require(!encoded.isEmpty());
        byte[] helmet = Base64.getDecoder().decode(encoded);
        require(Base64.getEncoder().encodeToString(helmet).equals(encoded));
        return new ResourceBytes(helmet);
    }

    private static ResourceBytes expandedHelmet(Operation expansion) throws IOException {
        var context = shape(expansion);
        var captured = context.original().content();
        String marker = ";visualTemplates=[";
        int start = captured.indexOf(marker);
        require(start >= 0);
        start += marker.length();
        int end = captured.indexOf("];beforeVisuals=[", start);
        require(end > start);
        return decodeHelmet(captured.substring(start, end));
    }

    private static final Pattern STRUCTURE_POLICY = Pattern.compile(
            ", policy=Policy\\[revision=[0-9]+, expansionPercent=([^,]+), cooldownMillis=([0-9]+), now=([0-9]+), explicitOverride=(true|false)\\]\\]");

    static Operation provisionalExit(Operation op, RecoveryEnvelope.Context context, boolean complete)
            throws IOException {
        if (!timedStructureExit(op.intent().kind()) || !complete) return op;
        var intent = op.intent();
        var after = intent.after();
        var tower = after.tower();
        Long duration = context.exitCooldownMillis();
        require(duration != null && (duration == 0 ? tower.expandAfter() == 0 : tower.expandAfter() >= duration));
        var provisional = new Tower(tower.id(), tower.variantId(), tower.hp(), tower.maximumHp(), tower.form(),
                tower.generation(), tower.deploymentRevision(), tower.controller(), tower.position(), tower.light(),
                tower.defence(), op.before().tower().expandAfter(), tower.repairAfter());
        var pending = new Intent(intent.id(), intent.towerId(), intent.expectedRowVersion(), intent.expectedGeneration(),
                intent.expectedDeploymentRevision(), intent.kind(), new State(provisional, after.ground(), after.components()),
                intent.effects());
        return new Operation(pending, op.before(), op.phase(), op.rowVersion(), op.evidence());
    }

    private static Map<Cell, Component> blocks(State state) throws IOException {
        var components = state.components().stream().filter(c -> c.kind() == ComponentKind.BLOCK).toList();
        var byCell = new LinkedHashMap<Cell, Component>();
        var byId = components.stream().collect(Collectors.toMap(Component::id, component -> component));
        for (int i = 0; i < components.size(); i++) {
            var block = byId.get("cell." + i);
            require(block != null && byCell.put(new Cell(block.world(), block.x(), block.y(), block.z()), block) == null);
        }
        return byCell;
    }

    private static Component visual(State state, Position base) throws IOException {
        var entities = state.components().stream().filter(c -> c.kind() == ComponentKind.ENTITY).toList();
        require(entities.size() == 1);
        var visual = entities.getFirst();
        require("visual.0".equals(visual.id()) && "minecraft:armor_stand".equals(visual.entityType())
                && visual.world().equals(base.world()) && visual.x() == base.x() && visual.y() == base.y()
                && visual.z() == base.z());
        return visual;
    }

    private static void verifyExpandedBox(Position base, Set<Cell> cells) throws IOException {
        long width = cells.stream().mapToInt(Cell::x).max().orElseThrow() - (long) cells.stream().mapToInt(Cell::x).min().orElseThrow() + 1;
        long height = cells.stream().mapToInt(Cell::y).max().orElseThrow() - (long) base.y() + 1;
        long depth = cells.stream().mapToInt(Cell::z).max().orElseThrow() - (long) cells.stream().mapToInt(Cell::z).min().orElseThrow() + 1;
        require(width <= 16 && depth <= 16 && height > 0 && height <= MAX_COMPONENTS
                && height * width * depth == cells.size());
        for (Cell cell : cells) {
            require(cell.world().equals(base.world()) && cell.y() >= base.y()
                    && cell.x() >> 4 == base.x() >> 4 && cell.z() >> 4 == base.z() >> 4);
            require(switch (base.orientation()) {
                case "NORTH" -> cell.x() >= base.x() && cell.z() >= base.z();
                case "EAST" -> cell.x() <= base.x() && cell.z() >= base.z();
                case "SOUTH" -> cell.x() <= base.x() && cell.z() <= base.z();
                case "WEST" -> cell.x() >= base.x() && cell.z() <= base.z();
                default -> false;
            });
        }
    }

    private static Award readAward(Connection connection) throws Exception {
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM awards LIMIT 2")) {
            require(row.next());
            var award = campaignAward(row);
            require(award.quantity() == 1 && !row.next());
            verifyAwardHold(connection, award);
            return award;
        }
    }

    private static Award campaignAward(ResultSet row) throws SQLException, IOException {
        var award = new Award(uuid(row, "id"), text(row, "source_key"), uuid(row, "recipient"),
                text(row, "variant_id"), integer(row, "quantity"),
                AwardStatus.valueOf(text(row, "status")), integer(row, "row_version"));
        require(integer(row, "payload_version") == 1 && CampaignDelivery.matches(award));
        return award;
    }

    private static void verifyAwardHold(Connection connection, Award award) throws SQLException, IOException {
        try (var holds = connection.prepareStatement("SELECT 1 FROM catalog_award_holds WHERE award_id=?")) {
            holds.setString(1, award.id().toString());
            try (var hold = holds.executeQuery()) {
                require(hold.next() == (award.status() == AwardStatus.PAUSED));
            }
        }
    }

    private static void verifyUnstartedAward(Connection connection) throws Exception {
        var award = readAward(connection);
        require(award.status() == AwardStatus.PENDING || award.status() == AwardStatus.PAUSED);
        requireAwardVersion(award, 0);
        try (var query = connection.createStatement()) {
            for (String table : List.of("operations", "award_towers")) {
                try (var rows = query.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                    require(!rows.next());
                }
            }
        }
        verifyProgress(connection, award, 0, null);
    }

    private static void verifyAwardLink(Connection connection, Award award, UUID tower) throws Exception {
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM award_towers LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id())
                    && uuid(row, "tower_id").equals(tower) && !row.next());
        }
    }

    private static Definition verifyProgress(Connection connection, Award award, int delivered, UUID nextTower) throws Exception {
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM campaign_progress LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id()) && integer(row, "delivered") == delivered
                    && (nextTower == null ? row.getObject("next_tower") == null : uuid(row, "next_tower").equals(nextTower))
                    && row.getObject("operation_id") == null && !row.next());
        }
        return managedDefinition(connection, award.variantId());
    }

    private static Definition managedDefinition(Connection connection, String variant) throws Exception {
        try (var query = connection.prepareStatement("SELECT v.payload_version, v.definition FROM variants v JOIN catalog_managed_variants m"
                + " ON v.id=m.variant_id WHERE v.id=?")) {
            query.setString(1, variant);
            try (var row = query.executeQuery()) {
                require(row.next());
                var definition = CatalogCodec.definition(new Document(Math.toIntExact(integer(row, "payload_version")),
                        text(row, "definition")));
                require(definition.id().equals(variant));
                return definition;
            }
        }
    }

    private record History(List<Operation> completed, List<Operation> rollbacks, InterruptedPickup interruptedPickup,
                           List<InterruptedPickup> pickupRollbacks, InterruptedRepair interruptedRepair,
                           List<Operation> expandedHistory, long cancellations, Operation heldAward,
                           Placed interruptedPlacement, List<Operation> untouchedPlacements) {}

    private static History readHistory(Connection connection, TowerSnapshot tower, Award award, State dormant,
                                       boolean pendingRecovery, long repairEscrows, Definition definition, boolean dormantTower, UUID heldAwardId)
            throws Exception {
        var operations = new ArrayList<Operation>();
        var rollbacks = new ArrayList<Operation>();
        var expandedHistory = new ArrayList<Operation>();
        var pickupRollbacks = new ArrayList<InterruptedPickup>();
        var pickupRollbackGenerations = new HashSet<Long>();
        InterruptedPickup interrupted = null;
        InterruptedRepair interruptedRepair = null;
        Placed interruptedPlacement = null;
        var untouchedPlacements = new ArrayList<Operation>();
        Operation heldAward = null;
        long cancellations = 0;
        long repairs = 0;
        int expansionAttempts = 0;
        Operation activeExpansion = null;
        ResourceBytes activeHelmet = null;
        ResourceBytes compactHelmet = null;
        Operation compactPlacement = null;
        State state = dormant;
        long expectedVersion = 0;
        try (var query = connection.prepareStatement("SELECT id,tower_id,kind,phase,expected_version,expected_generation,"
                     + "expected_revision,row_version,effects_version,typeof(before_state) AS before_type,"
                     + "typeof(after_state) AS after_type,typeof(effects) AS effects_type,typeof(evidence) AS evidence_type,"
                     + "length(before_state) AS before_size,length(after_state) AS after_size,"
                     + "length(CAST(effects AS BLOB)) AS effects_size,length(CAST(evidence AS BLOB)) AS evidence_size"
                     + " FROM operations WHERE tower_id=? ORDER BY expected_version")) {
            query.setString(1, tower.state().tower().id().toString());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    require(interrupted == null && interruptedRepair == null && interruptedPlacement == null && heldAward == null);
                    if (heldAwardId != null && heldAwardId.equals(uuid(rows, "id"))) {
                        require(operations.isEmpty() && state.tower().form() == Form.LOST);
                        var operation = readOperation(connection, rows, 1, expectedVersion);
                        verifyCampaignTransition(operation, award, state);
                        require(CampaignDelivery.KIND.equals(operation.intent().kind())
                                && SqliteRepository.recoverableAwardOperation(operation));
                        boolean committed = operation.phase() == Phase.COMPLETE;
                        require(committed ? tower.mutationReady() : heldAwardId.equals(tower.activeOperation()));
                        if (committed) state = operation.intent().after();
                        expectedVersion = Math.addExact(expectedVersion, committed ? 2 : 1);
                        heldAward = operation;
                        continue;
                    }
                    int index = operations.size();
                    int step = (int) ((state.tower().generation() - 1) % COMPACT_CYCLE.size());
                    long receiptVersion = integer(rows, "row_version");
                    if (RepairPayment.KIND.equals(rows.getObject("kind"))) {
                        require(step == 1 && repairForm(state.tower())
                                && (state.tower().form() == Form.COMPACT || activeExpansion != null)
                                && ++repairs <= repairEscrows
                                && tower.state().tower().id().equals(uuid(rows, "tower_id")));
                        int effectsVersion = Math.toIntExact(integer(rows, "effects_version"));
                        require(effectsVersion == RepairPayment.FENCED_VERSION
                                || effectsVersion == 3 && state.tower().form() == Form.COMPACT);
                        var repair = readOperation(connection, rows, effectsVersion, expectedVersion);
                        require(repair.rowVersion() == receiptVersion && state.equals(repair.before()));
                        if (pendingRecovery && repair.pending()) {
                            require(repair.intent().id().equals(tower.activeOperation()));
                            interruptedRepair = verifyInterruptedRepair(connection, repair);
                            expectedVersion = Math.addExact(expectedVersion, 1);
                        } else {
                            if (verifySettledRepair(connection, repair)) state = repair.intent().after();
                            expectedVersion = Math.addExact(expectedVersion, 2);
                        }
                        continue;
                    }
                    String actualKind = text(rows, "kind");
                    if (DEPOSIT_REPAIR.equals(actualKind)) {
                        var repair = readOperation(connection, rows, 1, expectedVersion);
                        var deposit = SqliteRepository.readStockDeposit(connection,
                                UUID.fromString(repair.intent().effects().content()));
                        require(step == 1 && repairForm(state.tower())
                                && (state.tower().form() == Form.COMPACT || activeExpansion != null)
                                && deposit != null && deposit.phase() == StockRepairDeposit.Phase.SPENT
                                && repair.intent().id().equals(deposit.spentOperation())
                                && state.equals(repair.before()) && repair.phase() == Phase.COMPLETE
                                && receiptVersion == 0 && DEPOSIT_SPENT.equals(repair.evidence())
                                && repair.intent().towerId().equals(tower.state().tower().id())
                                && RepairPayment.changesOnlyHp(state, repair.intent().after()));
                        state = repair.intent().after();
                        expectedVersion = Math.incrementExact(expectedVersion);
                        continue;
                    }
                    if (DAMAGE_KIND.equals(actualKind) || REPAIR_COOLING_KIND.equals(actualKind)
                            || MAXIMUM_KIND.equals(actualKind)) {
                        var op = readOperation(connection, rows, 1, expectedVersion);
                        boolean expandedHealth = !MAXIMUM_KIND.equals(actualKind);
                        require(state.equals(op.before()) && op.phase() == Phase.COMPLETE
                                && op.rowVersion() == receiptVersion && HEALTH_EVIDENCE.equals(op.evidence())
                                && op.intent().towerId().equals(tower.state().tower().id())
                                && (expandedHealth ? activeExpansion != null : receiptVersion == 0)
                                && op.intent().effects().equals(new Document(1, HEALTH_CAPTURE))
                                && validHealthChange(actualKind, state, op.intent().after()));
                        state = op.intent().after();
                        expectedVersion = healthReceiptEnd(expectedVersion, receiptVersion);
                        continue;
                    }
                    if (SWITCH_KIND.equals(actualKind) || LightReconciler.KIND.equals(actualKind)) {
                        var op = readOperation(connection, rows, 1, expectedVersion);
                        require(state.equals(op.before()) && op.rowVersion() == receiptVersion && activeExpansion != null
                                && op.intent().towerId().equals(tower.state().tower().id()));
                        if (SWITCH_KIND.equals(actualKind)) {
                            require(op.phase() == Phase.COMPLETE && receiptVersion == 0 && SWITCH_EVIDENCE.equals(op.evidence())
                                    && validPreferenceChange(op.intent(), state));
                            state = op.intent().after();
                            expectedVersion = Math.addExact(expectedVersion, 1);
                        } else {
                            boolean complete = op.phase() == Phase.COMPLETE && receiptVersion == 2
                                    && LightReconciler.COMPLETE_EVIDENCE.equals(op.evidence());
                            require(validLightAdjustment(op.intent(), state, definition)
                                    && (complete || op.phase() == Phase.ROLLED_BACK && receiptVersion >= 2
                                            && receiptVersion <= 3 && LightReconciler.ROLLBACK_EVIDENCE.equals(op.evidence())));
                            if (complete) {
                                state = op.intent().after();
                                expandedHistory.add(op);
                            }
                            expectedVersion = Math.addExact(expectedVersion, 2);
                        }
                        continue;
                    }
                    if (isBlast(actualKind)) {
                        var op = readOperation(connection, rows, timedStructureExit(actualKind) ? 3 : 2, expectedVersion);
                        boolean complete = op.phase() == Phase.COMPLETE;
                        boolean expanded = state.tower().form() == Form.EXPANDED;
                        require(step == 1 && actualKind.equals(blastKind(state.tower().form()))
                                && state.equals(op.before()) && expanded == (activeExpansion != null)
                                && (complete && receiptVersion == 2
                                    || op.phase() == Phase.ROLLED_BACK && (receiptVersion == 2 || receiptVersion == 3)));
                        var helmet = expanded ? activeHelmet : compactHelmet;
                        if (!expanded && helmet == null && compactPlacement != null) {
                            helmet = verifySettledPlacement(compactPlacement).helmet();
                        }
                        require(helmet != null);
                        verifyStructureChange(op, state, helmet);
                        if (complete) {
                            require(index + rollbacks.size() < MAX_PHYSICAL_HISTORY);
                            operations.add(op);
                            state = op.intent().after();
                            activeExpansion = null;
                            activeHelmet = null;
                            compactHelmet = null;
                            compactPlacement = null;
                        }
                        expectedVersion = Math.addExact(expectedVersion, 2);
                        continue;
                    }
                    if (EXPANDED_TRANSITIONS.contains(actualKind)) {
                        boolean expanding = EXPAND.equals(actualKind);
                        var op = readOperation(connection, rows, expanding ? 2 : 3, expectedVersion);
                        boolean complete = op.phase() == Phase.COMPLETE;
                        require(state.equals(op.before()) && op.rowVersion() == receiptVersion
                                && (complete && receiptVersion == 2
                                    || op.phase() == Phase.ROLLED_BACK && (receiptVersion == 2 || receiptVersion == 3)));
                        if (expanding) {
                            require(activeExpansion == null && ++expansionAttempts <= MAX_EXPANSION_ATTEMPTS);
                            expandedHistory.add(op);
                            if (complete) {
                                activeExpansion = op;
                                activeHelmet = expandedHelmet(op);
                            }
                        } else {
                            require(activeExpansion != null);
                            if (complete) {
                                expandedHistory.add(op);
                                if (op.intent().after().tower().form() == Form.COMPACT) {
                                    compactHelmet = verifyStructureChange(op, state, activeHelmet);
                                }
                                if (STRUCTURE_EXIT_RECOVER.equals(actualKind)) {
                                    require(index + rollbacks.size() < MAX_PHYSICAL_HISTORY);
                                    operations.add(op);
                                }
                                activeExpansion = null;
                                activeHelmet = null;
                            } else {
                                // The same published expansion remains authoritative. Validate
                                // each compensation without retaining a new footprint per attempt.
                                // The anchor scan rejects any surviving tower-tagged stage.
                                verifyStructureChange(op, state, activeHelmet);
                            }
                        }
                        if (complete) state = op.intent().after();
                        expectedVersion = Math.addExact(expectedVersion, 2);
                        continue;
                    }
                    String kind = index == 0 ? CampaignDelivery.KIND : COMPACT_CYCLE.get(step);
                    require(state.tower().form() != Form.EXPANDED);
                    boolean rolledBack = "ROLLED_BACK".equals(rows.getObject("phase"));
                    boolean noWrite = index == 0 && rolledBack;
                    boolean pickupRollback = ITEM_PICKUP.equals(kind) && rolledBack;
                    boolean pickupIntent = pendingRecovery && ITEM_PICKUP.equals(kind) && "INTENT".equals(rows.getObject("phase"));
                    boolean placementIntent = pendingRecovery && "structure-place".equals(kind)
                            && "INTENT".equals(rows.getObject("phase"));
                    if ("structure-place".equals(kind) && (placementIntent || rolledBack && receiptVersion == 2)) {
                        var attempt = readOperation(connection, rows, 2, expectedVersion);
                        if (placementIntent || PLACEMENT_ROLLBACK.equals(attempt.evidence())) {
                            require("structure-place".equals(attempt.intent().kind()) && state.equals(attempt.before())
                                    && index == 1 && step == 0 && rollbacks.isEmpty()
                                    && untouchedPlacements.size() < MAX_COMPENSATED_PLACEMENTS
                                    && operations.getFirst().evidence().matches("Exact active item in matched player checkpoint [0-9a-f]{64}")
                                    && receiptVersion == (placementIntent ? 0 : 2)
                                    && (!placementIntent || PLACEMENT_INTENT.equals(attempt.evidence())
                                            && attempt.intent().id().equals(tower.activeOperation())));
                            var placed = verifyPlacementShape(attempt);
                            require(placed.source().bytes().equals(CampaignDelivery.decode(
                                    operations.getFirst().intent().effects()).active()));
                            if (placementIntent) interruptedPlacement = placed;
                            else untouchedPlacements.add(attempt);
                            expectedVersion = Math.addExact(expectedVersion, placementIntent ? 1 : 2);
                            continue;
                        }
                    }
                    require((noWrite || pickupRollback || index + rollbacks.size() < MAX_PHYSICAL_HISTORY)
                            && kind.equals(rows.getObject("kind"))
                            && tower.state().tower().id().equals(uuid(rows, "tower_id")));
                    boolean savedPickup = ITEM_PICKUP.equals(kind) && receiptVersion == 4 && !pickupRollback;
                    boolean armedPickupReceipt = ITEM_PICKUP.equals(kind) && receiptVersion == 3 && !pickupRollback;
                    if (pickupRollback || pickupIntent) {
                        require(receiptVersion == (pickupIntent ? 0 : 2));
                    } else if (rolledBack) {
                        require(noWrite ? receiptVersion == 2
                                : step == 0 && rollbacks.size() + untouchedPlacements.size() < MAX_COMPENSATED_PLACEMENTS
                                        && (receiptVersion == 2 || receiptVersion == 3 || receiptVersion == 4));
                    } else {
                        require("COMPLETE".equals(rows.getObject("phase"))
                                && (savedPickup || armedPickupReceipt || (index == 0 ? receiptVersion == 3 || receiptVersion == 4
                                            : receiptVersion == 2 || "structure-place".equals(kind) && receiptVersion == 3)));
                    }
                    var op = readOperation(connection, rows, index == 0 ? 1 : 2, expectedVersion);
                    require(state.equals(op.before()));
                    if (pickupIntent || pickupRollback) {
                        require(pickupRollbackGenerations.add(state.tower().generation()));
                        var attempt = verifyPickupAttempt(op, pickupIntent ? PICKUP_INTENT : PICKUP_ROLLBACK);
                        if (pickupIntent) {
                            require(op.intent().id().equals(tower.activeOperation()));
                            interrupted = attempt;
                        } else {
                            pickupRollbacks.add(attempt);
                        }
                    } else if (noWrite) {
                        // Verify the no-write prefix without retaining its rows in the physical history.
                        require(NO_WRITE.equals(op.evidence()) || SqliteRepository.recoveredEmptyAward(op.evidence()));
                        verifyCampaignTransition(op, award, state);
                        cancellations++;
                    } else if (rolledBack) {
                        rollbacks.add(op);
                    } else {
                        if (savedPickup) {
                            require(op.evidence().matches(SAVED_PICKUP + "[0-9a-f]{64}"));
                            verifyPickupAttempt(op, op.evidence());
                        }
                        if (armedPickupReceipt) verifyPickupAttempt(op, PICKUP_COMPLETE);
                        operations.add(op);
                        if ("structure-place".equals(kind)) {
                            compactPlacement = op;
                            compactHelmet = null;
                        }
                        state = op.intent().after();
                    }
                    expectedVersion = Math.addExact(expectedVersion, pickupIntent ? 1 : 2);
                }
            }
        }
        int finalStep = switch (tower.state().tower().form()) {
            case COMPACT, EXPANDED -> 1;
            case GROUND -> 2;
            default -> 0;
        };
        if (heldAwardId != null) require(heldAward != null);
        else if (dormantTower) require(cancellations > 0 && operations.isEmpty());
        else require(!operations.isEmpty() && (operations.size() - 1) % COMPACT_CYCLE.size() == finalStep);
        require(tower.state().equals(state) && expectedVersion == tower.rowVersion()
                && pendingRecovery == (interrupted != null || interruptedRepair != null || interruptedPlacement != null)
                && repairs == repairEscrows);
        return new History(operations, rollbacks, interrupted, pickupRollbacks, interruptedRepair, expandedHistory,
                cancellations, heldAward, interruptedPlacement, untouchedPlacements);
    }

    private static void requireAwardVersion(Award award, long minimum) throws IOException {
        // Retire/reactivate pairs each add two versions. A still-held award has one extra pause.
        long current = award.rowVersion();
        require(current >= minimum && (current - minimum) % 2 == (award.status() == AwardStatus.PAUSED ? 1 : 0));
    }

    /** Payment was independently witnessed at settlement. Later valid inventory movement does not change that receipt. */
    private static boolean verifySettledRepair(Connection connection, Operation repair) throws Exception {
        boolean restored = repair.phase() == Phase.ROLLED_BACK;
        require((restored || repair.phase() == Phase.COMPLETE)
                && RepairPayment.nativeTerminalVersion(repair, restored, repair.rowVersion()));
        var escrow = verifiedRepairEscrow(connection, repair, 1, restored ? PaymentPhase.REFUNDED : PaymentPhase.COMMITTED,
                restored ? HpPhase.NOT_APPLIED : HpPhase.APPLIED);
        RepairPayment.decode(escrow);
        String sourceCheckpoint = RepairPayment.witnessedBefore(repair.intent().effects(), escrow);
        require(sourceCheckpoint != null && RepairPayment.matchesNativeReceipt(repair, restored, sourceCheckpoint));
        return !restored;
    }

    private static InterruptedRepair verifyInterruptedRepair(Connection connection, Operation repair) throws Exception {
        require(repair.intent().effects().version() == RepairPayment.FENCED_VERSION);
        var capture = RepairPayment.capturedDebitProof(repair);
        String capturedDebit = capture == null ? null : capture.playerSha256();
        require(switch (repair.phase()) {
            case INTENT -> repair.rowVersion() == 0 && RepairPayment.UNARMED.equals(repair.evidence());
            case EFFECTS_APPLIED -> repair.rowVersion() == 2 && RepairPayment.DEBIT_OBSERVED.equals(repair.evidence())
                    || capturedDebit != null;
            default -> false;
        });
        var escrow = verifiedRepairEscrow(connection, repair, 0, PaymentPhase.RESERVED, HpPhase.NOT_APPLIED);
        var payment = RepairPayment.decode(escrow);
        String checkpoint = RepairPayment.witnessedBefore(repair.intent().effects(), escrow);
        require(checkpoint != null && !checkpoint.equals(capturedDebit));
        return new InterruptedRepair(repair, payment, checkpoint, capturedDebit, capture == null ? null : capture.anchorsSha256());
    }

    private static Escrow verifiedRepairEscrow(Connection connection, Operation repair, long version,
                                                PaymentPhase payment, HpPhase hpPhase) throws Exception {
        var intent = repair.intent();
        var tower = repair.before().tower();
        require(repairForm(tower) && RepairPayment.changesOnlyHp(repair.before(), intent.after()));
        try (var query = connection.prepareStatement("SELECT operation_id,tower_id,deployment_revision,contributor,"
                + "resource_format,payment,hp_phase,row_version,payload_version,typeof(resources) AS resource_type,"
                + "length(resources) AS resource_size,CASE WHEN typeof(resources)='blob' AND length(resources) BETWEEN 1 AND ?"
                + " THEN resources END AS bounded_resources FROM repair_escrows WHERE operation_id=?")) {
            query.setInt(1, MAX_PAYLOAD);
            query.setString(2, intent.id().toString());
            try (var row = query.executeQuery()) {
                require(row.next() && "blob".equals(row.getObject("resource_type"))
                        && integer(row, "resource_size") > 0 && integer(row, "resource_size") <= MAX_PAYLOAD
                        && integer(row, "payload_version") == 1 && integer(row, "row_version") == version
                        && integer(row, "resource_format") == RepairPayment.RESOURCE_FORMAT);
                var escrow = new Escrow(uuid(row, "operation_id"), uuid(row, "tower_id"), integer(row, "deployment_revision"),
                        uuid(row, "contributor"), RepairPayment.RESOURCE_FORMAT, new ResourceBytes(row.getBytes("bounded_resources")),
                        PaymentPhase.valueOf(text(row, "payment")), HpPhase.valueOf(text(row, "hp_phase")), version);
                require(escrow.operation().equals(intent.id()) && escrow.towerId().equals(tower.id())
                        && escrow.deploymentRevision() == tower.deploymentRevision()
                        && escrow.payment() == payment && escrow.hpPhase() == hpPhase);
                return escrow;
            }
        }
    }

    private static InterruptedPickup verifyPickupAttempt(Operation operation, String evidence) throws IOException {
        require(evidence.equals(operation.evidence()));
        var recipe = shape(operation);
        var destination = recipe.inventory();
        require(destination != null && destination.slot() < 36 && destination.deliveryOperation() == null);
        String prefix = "action=pickup;actor=" + destination.actor() + ";session=";
        String text = recipe.original().content();
        int sessionEnd = prefix.length() + 36;
        require(text.startsWith(prefix) && text.length() >= sessionEnd);
        String session = text.substring(prefix.length(), sessionEnd);
        require(UUID.fromString(session).toString().equals(session));
        String suffix = ";slot=" + destination.slot() + ";source="
                + Base64.getEncoder().encodeToString(destination.bytes().copy());
        var exact = RecoveryEnvelope.item(ITEM_PICKUP, recipe.anchor(), new Document(1, prefix + session + suffix));
        require(exact.equals(operation.intent().effects()));
        return new InterruptedPickup(operation, destination);
    }

    private static Operation readOperation(Connection connection, ResultSet rows, int effectsVersion, long expectedVersion) throws Exception {
        require("blob".equals(rows.getObject("before_type")) && "blob".equals(rows.getObject("after_type"))
                && "text".equals(rows.getObject("effects_type")) && "text".equals(rows.getObject("evidence_type")));
        require(integer(rows, "expected_version") == expectedVersion
                && integer(rows, "effects_version") == effectsVersion);
        for (String field : List.of("before_size", "after_size", "effects_size", "evidence_size")) {
            long size = integer(rows, field);
            require(size > 0 && size <= MAX_PAYLOAD);
        }
        var op = SqliteRepository.loadOperation(connection, uuid(rows, "id"));
        require(integer(rows, "expected_generation") == op.before().tower().generation()
                && integer(rows, "expected_revision") == op.before().tower().deploymentRevision());
        return op;
    }

    private static RecoveryEnvelope.Inventory verifyPlacementRollback(Operation rollback, CampaignDelivery delivery)
            throws IOException {
        require(COMPENSATED.equals(rollback.evidence()));
        var source = shape(rollback).inventory();
        require(source != null && source.slot() < 36 && source.deliveryOperation() == null);
        if (rollback.before().tower().generation() == 1) require(source.bytes().equals(delivery.active()));
        // The Paper witness compares a later rollback's source bytes to the exact item
        // reconstructed from the previous pickup. The portable item may have moved in between.
        var placed = rollback.intent().after();
        var base = placed.tower().position();
        var components = placed.components();
        require(components.size() == 2 && components.stream().allMatch(component ->
                base.world().equals(component.world()) && base.x() == component.x()
                        && base.y() == component.y() && base.z() == component.z()));
        require(components.stream().filter(component -> component.kind() == ComponentKind.BLOCK
                && !component.originalState().equals(component.expectedState())).count() == 1
                && components.stream().filter(component -> component.kind() == ComponentKind.ENTITY
                && "minecraft:armor_stand".equals(component.entityType())).count() == 1);
        return source;
    }

    private static CampaignDelivery verifyCampaignTransition(Operation op, Award award, State dormant) throws IOException {
        Tower before = dormant.tower();
        var issued = new Tower(before.id(), before.variantId(), 0, before.maximumHp(), Form.PORTABLE, 1, 0,
                null, null, before.light(), before.defence(), 0, 0);
        CampaignDelivery delivery = CampaignDelivery.decode(op.intent().effects());
        require(delivery.award().equals(award.id()) && delivery.tower().equals(before.id())
                && delivery.operation().equals(op.intent().id()) && delivery.recipient().equals(award.recipient())
                && op.before().equals(dormant) && op.intent().after().equals(new State(issued, null, List.of())));
        return delivery;
    }

    private static RecoveryEnvelope.Context shape(Operation op) throws IOException {
        var context = RecoveryEnvelope.decode(op.intent().effects()).orElseThrow(IOException::new);
        require(RecoveryEnvelope.supports(op, context));
        return context;
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException, IOException {
        String value = text(row, column);
        UUID parsed = UUID.fromString(value);
        require(parsed.toString().equals(value));
        return parsed;
    }

    private static String text(ResultSet row, String column) throws SQLException, IOException {
        Object value = row.getObject(column);
        if (value instanceof String exact) return exact;
        throw new IOException("Invalid portable custody text");
    }

    private static long integer(ResultSet row, String column) throws SQLException, IOException {
        Object value = row.getObject(column);
        if (value instanceof Integer exact) return exact;
        if (value instanceof Long wide) return wide;
        throw new IOException("Invalid portable custody integer");
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) throw new IOException("Unsupported portable custody state");
    }
}
