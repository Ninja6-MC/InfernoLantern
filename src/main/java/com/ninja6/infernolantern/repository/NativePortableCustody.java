package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.recovery.RecoveryEnvelope;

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
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Read-only expectation for the single-award compact lifecycle. */
public final class NativePortableCustody {
    private static final List<String> RETRIEVAL = List.of(CampaignDelivery.KIND, "structure-place", "structure-break", "item-pickup");
    private static final int MAX_COMPENSATED_PLACEMENTS = 16;
    private static final int MAX_HISTORY = RETRIEVAL.size() + MAX_COMPENSATED_PLACEMENTS;
    private static final String COMPENSATED = "Owner proved source and original structure restored; only owned effects compensated";
    private static final List<String> EMPTY_TABLES = List.of("ground_representations", "manifest_components",
            "structure_cells", "repair_escrows", "catalog_award_holds");

    private NativePortableCustody() {}

    /**
     * The journal provides exact active award bytes, or source ground bytes for a pickup.
     * A pickup witness must derive the resulting portable item from the source and final generation.
     */
    public record Checkpoint(UUID holder, int slot, ResourceBytes item, TowerSnapshot tower,
                             List<Operation> history, List<Operation> rollbacks) {
        public Checkpoint {
            history = List.copyOf(history);
            rollbacks = List.copyOf(rollbacks);
        }

        public boolean retrieved() {
            return history.size() == RETRIEVAL.size();
        }
    }

    /** Runs on the repository worker under the owner lock. The caller independently matches durable Paper saves. */
    @FunctionalInterface
    public interface Witness {
        boolean matches(Checkpoint checkpoint) throws Exception;
    }

    static boolean matches(Path file, Connection connection, Witness witness) {
        try {
            byte[] before = fingerprint(file);
            var checkpoint = read(connection);
            return (checkpoint.isEmpty() || witness.matches(checkpoint.get())) && Arrays.equals(before, fingerprint(file));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception unavailable) {
            return false;
        }
    }

    static boolean admits(Intent intent, State before) {
        if (intent.kind().equals("structure-activation-review")) return intent.after().equals(before);
        long generation = before.tower().generation();
        if (generation < 1 || generation >= RETRIEVAL.size()
                || !RETRIEVAL.get((int) generation).equals(intent.kind())) return false;
        var recipe = RecoveryEnvelope.decode(intent.effects()).orElse(null);
        var shape = new Operation(intent, before, Phase.INTENT, 0, "Native portable admission");
        return recipe != null && RecoveryEnvelope.supports(shape, recipe);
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

    private static Optional<Checkpoint> read(Connection connection) throws Exception {
        try (var query = connection.createStatement()) {
            for (String table : EMPTY_TABLES) {
                try (var rows = query.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                    require(!rows.next());
                }
            }
            try (var rows = query.executeQuery("PRAGMA foreign_key_check")) {
                require(!rows.next());
            }
            try (var rows = query.executeQuery("SELECT 1 FROM variants v WHERE NOT EXISTS ("
                    + "SELECT 1 FROM catalog_managed_variants m WHERE m.variant_id=v.id) LIMIT 1")) {
                require(!rows.next());
            }
        }

        UUID towerId;
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM towers LIMIT 2")) {
            if (!row.next()) {
                verifyUnstartedAward(connection);
                return Optional.empty();
            }
            towerId = uuid(row, "id");
            require("PORTABLE".equals(row.getObject("form")) && row.getObject("active_operation") == null
                    && row.getObject("hp") instanceof Number && row.getObject("maximum_hp") instanceof Number);
            for (String field : List.of("generation", "deployment_revision", "light", "defence",
                    "expand_after", "repair_after", "row_version")) integer(row, field);
            require(!row.next());
        }
        var tower = SqliteRepository.loadTower(connection, towerId);
        require(tower != null && tower.mutationReady());
        var award = readAward(connection, tower.state().tower());
        var journal = readHistory(connection, tower);
        var history = journal.completed();
        var delivery = verifyAward(history.getFirst(), award, towerId);
        for (Operation rollback : journal.rollbacks()) verifyPlacementRollback(rollback, delivery);
        if (history.size() == 1) {
            return Optional.of(new Checkpoint(delivery.recipient(), delivery.slot(), delivery.active(), tower,
                    history, journal.rollbacks()));
        }

        var place = shape(history.get(1));
        var broken = shape(history.get(2));
        var pickup = shape(history.get(3));
        require(place.inventory() != null && place.inventory().slot() < 36
                && place.inventory().bytes().equals(delivery.active()) && place.anchor().equals(broken.anchor())
                && pickup.inventory() != null && pickup.inventory().slot() < 36);
        return Optional.of(new Checkpoint(pickup.inventory().actor(), pickup.inventory().slot(),
                pickup.inventory().bytes(), tower, history, journal.rollbacks()));
    }

    private static Award readAward(Connection connection) throws Exception {
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM awards LIMIT 2")) {
            require(row.next());
            var award = new Award(uuid(row, "id"), text(row, "source_key"), uuid(row, "recipient"),
                    text(row, "variant_id"), integer(row, "quantity"),
                    AwardStatus.valueOf(text(row, "status")), integer(row, "row_version"));
            require(integer(row, "payload_version") == 1 && !row.next());
            require(award.quantity() == 1 && CampaignDelivery.matches(award));
            return award;
        }
    }

    private static void verifyUnstartedAward(Connection connection) throws Exception {
        var award = readAward(connection);
        require(award.status() == AwardStatus.PENDING && award.rowVersion() == 0);
        try (var query = connection.createStatement()) {
            for (String table : List.of("operations", "award_towers")) {
                try (var rows = query.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                    require(!rows.next());
                }
            }
        }
        verifyProgress(connection, award, 0);
    }

    private static Award readAward(Connection connection, Tower tower) throws Exception {
        var award = readAward(connection);
        require(award.status() == AwardStatus.DELIVERED && tower.variantId().equals(award.variantId())
                && tower.id().equals(CampaignDelivery.towerId(award.id(), 0)));
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM award_towers LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id())
                    && uuid(row, "tower_id").equals(tower.id()) && !row.next());
        }
        verifyProgress(connection, award, 1);
        return award;
    }

    private static void verifyProgress(Connection connection, Award award, int delivered) throws Exception {
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM campaign_progress LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id()) && integer(row, "delivered") == delivered
                    && row.getObject("next_tower") == null && row.getObject("operation_id") == null && !row.next());
        }
        try (var query = connection.prepareStatement("SELECT 1 FROM variants v JOIN catalog_managed_variants m"
                + " ON v.id=m.variant_id WHERE v.id=? AND v.status='ACTIVE'")) {
            query.setString(1, award.variantId());
            try (var row = query.executeQuery()) {
                require(row.next());
            }
        }
    }

    private record History(List<Operation> completed, List<Operation> rollbacks) {}

    private static History readHistory(Connection connection, TowerSnapshot tower) throws Exception {
        var operations = new ArrayList<Operation>(RETRIEVAL.size());
        var rollbacks = new ArrayList<Operation>();
        State state = null;
        long expectedVersion = 0;
        try (var query = connection.prepareStatement("SELECT id,tower_id,kind,phase,expected_version,expected_generation,"
                     + "expected_revision,row_version,effects_version,typeof(before_state) AS before_type,"
                     + "typeof(after_state) AS after_type,typeof(effects) AS effects_type,typeof(evidence) AS evidence_type,"
                     + "length(before_state) AS before_size,length(after_state) AS after_size,"
                     + "length(CAST(effects AS BLOB)) AS effects_size,length(CAST(evidence AS BLOB)) AS evidence_size"
                     + " FROM operations ORDER BY expected_version LIMIT ?")) {
            query.setInt(1, MAX_HISTORY + 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    int index = operations.size();
                    require(index + rollbacks.size() < MAX_HISTORY && index < RETRIEVAL.size()
                            && RETRIEVAL.get(index).equals(rows.getObject("kind"))
                            && tower.state().tower().id().equals(uuid(rows, "tower_id")));
                    boolean compensated = "ROLLED_BACK".equals(rows.getObject("phase"));
                    long receiptVersion = integer(rows, "row_version");
                    if (compensated) {
                        require(index == 1 && rollbacks.size() < MAX_COMPENSATED_PLACEMENTS
                                && (receiptVersion == 2 || receiptVersion == 3));
                    } else {
                        require("COMPLETE".equals(rows.getObject("phase")) && receiptVersion == (index == 0 ? 3 : 2));
                    }
                    var op = readOperation(connection, rows, index, expectedVersion);
                    require(state == null || state.equals(op.before()));
                    if (compensated) {
                        rollbacks.add(op);
                    } else {
                        operations.add(op);
                        state = op.intent().after();
                    }
                    expectedVersion = Math.addExact(expectedVersion, 2);
                }
            }
        }
        require(operations.size() == 1 || operations.size() == RETRIEVAL.size());
        require(tower.state().equals(state) && expectedVersion == tower.rowVersion());
        return new History(operations, rollbacks);
    }

    private static Operation readOperation(Connection connection, ResultSet rows, int index, long expectedVersion) throws Exception {
        require("blob".equals(rows.getObject("before_type")) && "blob".equals(rows.getObject("after_type"))
                && "text".equals(rows.getObject("effects_type")) && "text".equals(rows.getObject("evidence_type")));
        require(integer(rows, "expected_version") == expectedVersion
                && integer(rows, "effects_version") == (index == 0 ? 1 : 2));
        for (String field : List.of("before_size", "after_size", "effects_size", "evidence_size")) {
            long size = integer(rows, field);
            require(size > 0 && size <= MAX_PAYLOAD);
        }
        var op = SqliteRepository.loadOperation(connection, uuid(rows, "id"));
        require(integer(rows, "expected_generation") == op.before().tower().generation()
                && integer(rows, "expected_revision") == op.before().tower().deploymentRevision());
        return op;
    }

    private static void verifyPlacementRollback(Operation rollback, CampaignDelivery delivery) throws IOException {
        require(COMPENSATED.equals(rollback.evidence()));
        var source = shape(rollback).inventory();
        require(source != null && source.actor().equals(delivery.recipient()) && source.slot() == delivery.slot()
                && source.bytes().equals(delivery.active()) && source.deliveryOperation() == null);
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
    }

    private static CampaignDelivery verifyAward(Operation op, Award award, UUID tower) throws IOException {
        Tower before = op.before().tower(), after = op.intent().after().tower();
        CampaignDelivery delivery = CampaignDelivery.decode(op.intent().effects());
        require(delivery.award().equals(award.id()) && delivery.tower().equals(tower)
                && delivery.operation().equals(op.intent().id()) && delivery.recipient().equals(award.recipient())
                && before.form() == Form.LOST && before.generation() == 0 && after.form() == Form.PORTABLE
                && after.generation() == 1 && after.deploymentRevision() == 0 && before.deploymentRevision() == 0
                && before.variantId().equals(award.variantId()) && after.variantId().equals(award.variantId())
                && before.hp() == 0 && after.hp() == 0 && before.maximumHp() == after.maximumHp()
                && before.light() == after.light() && before.defence() == after.defence()
                && before.expandAfter() == 0 && after.expandAfter() == 0
                && before.repairAfter() == 0 && after.repairAfter() == 0
                && op.evidence().matches("Exact active item in matched player checkpoint [0-9a-f]{64}"));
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
