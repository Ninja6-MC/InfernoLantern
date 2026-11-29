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
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Read-only expectation for the single-award compact lifecycle. */
public final class NativePortableCustody {
    private static final List<String> RETRIEVAL = List.of(CampaignDelivery.KIND, "structure-place", "structure-break", "item-pickup");
    private static final List<String> EMPTY_TABLES = List.of("ground_representations", "manifest_components",
            "structure_cells", "repair_escrows", "catalog_award_holds");

    private NativePortableCustody() {}

    /**
     * The journal provides exact active award bytes, or source ground bytes for a pickup.
     * A pickup witness must derive the resulting portable item from the source and final generation.
     */
    public record Checkpoint(UUID holder, int slot, ResourceBytes item, TowerSnapshot tower, List<Operation> history) {
        public Checkpoint {
            history = List.copyOf(history);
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
            Checkpoint checkpoint = read(connection);
            return witness.matches(checkpoint) && Arrays.equals(before, fingerprint(file));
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

    private static Checkpoint read(Connection connection) throws Exception {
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
            require(row.next());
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
        var history = readHistory(connection, tower);
        var delivery = verifyAward(history.getFirst(), award, towerId);
        if (history.size() == 1) {
            return new Checkpoint(delivery.recipient(), delivery.slot(), delivery.active(), tower, history);
        }

        var place = shape(history.get(1));
        var broken = shape(history.get(2));
        var pickup = shape(history.get(3));
        require(place.inventory() != null && place.inventory().slot() < 36
                && place.inventory().bytes().equals(delivery.active()) && place.anchor().equals(broken.anchor())
                && pickup.inventory() != null && pickup.inventory().slot() < 36);
        return new Checkpoint(pickup.inventory().actor(), pickup.inventory().slot(), pickup.inventory().bytes(),
                tower, history);
    }

    private static Award readAward(Connection connection, Tower tower) throws Exception {
        Award award;
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM awards LIMIT 2")) {
            require(row.next());
            award = new Award(uuid(row, "id"), text(row, "source_key"), uuid(row, "recipient"),
                    text(row, "variant_id"), integer(row, "quantity"),
                    AwardStatus.valueOf(text(row, "status")), integer(row, "row_version"));
            require(integer(row, "payload_version") == 1 && !row.next());
        }
        require(award.quantity() == 1 && award.status() == AwardStatus.DELIVERED
                && CampaignDelivery.matches(award) && tower.variantId().equals(award.variantId())
                && tower.id().equals(CampaignDelivery.towerId(award.id(), 0)));
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM award_towers LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id())
                    && uuid(row, "tower_id").equals(tower.id()) && !row.next());
        }
        try (var query = connection.createStatement();
             var row = query.executeQuery("SELECT * FROM campaign_progress LIMIT 2")) {
            require(row.next() && uuid(row, "award_id").equals(award.id()) && integer(row, "delivered") == 1
                    && row.getObject("next_tower") == null && row.getObject("operation_id") == null && !row.next());
        }
        try (var query = connection.prepareStatement("SELECT 1 FROM variants WHERE id=? AND status='ACTIVE'")) {
            query.setString(1, award.variantId());
            try (var row = query.executeQuery()) {
                require(row.next());
            }
        }
        return award;
    }

    private static List<Operation> readHistory(Connection connection, TowerSnapshot tower) throws Exception {
        var operations = new ArrayList<Operation>(RETRIEVAL.size());
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT id,tower_id,kind,phase,expected_version,expected_generation,"
                     + "expected_revision,row_version,effects_version,typeof(before_state) AS before_type,"
                     + "typeof(after_state) AS after_type,typeof(effects) AS effects_type,typeof(evidence) AS evidence_type,"
                     + "length(before_state) AS before_size,length(after_state) AS after_size,"
                     + "length(CAST(effects AS BLOB)) AS effects_size,length(CAST(evidence AS BLOB)) AS evidence_size"
                     + " FROM operations ORDER BY expected_version LIMIT 5")) {
            while (rows.next()) {
                int index = operations.size();
                require(index < RETRIEVAL.size() && RETRIEVAL.get(index).equals(rows.getObject("kind"))
                        && "COMPLETE".equals(rows.getObject("phase"))
                        && tower.state().tower().id().equals(uuid(rows, "tower_id")));
                require("blob".equals(rows.getObject("before_type")) && "blob".equals(rows.getObject("after_type"))
                        && "text".equals(rows.getObject("effects_type")) && "text".equals(rows.getObject("evidence_type")));
                for (String field : List.of("expected_version", "expected_generation", "expected_revision")) {
                    integer(rows, field);
                }
                require(integer(rows, "row_version") == (index == 0 ? 3 : 2)
                        && integer(rows, "effects_version") == (index == 0 ? 1 : 2));
                for (String field : List.of("before_size", "after_size", "effects_size", "evidence_size")) {
                    require(integer(rows, field) > 0 && integer(rows, field) <= MAX_PAYLOAD);
                }
                Operation op = SqliteRepository.loadOperation(connection, uuid(rows, "id"));
                if (index != 0) {
                    Operation previous = operations.getLast();
                    require(previous.intent().after().equals(op.before())
                            && op.intent().expectedRowVersion() == previous.intent().expectedRowVersion() + 2);
                }
                operations.add(op);
            }
        }
        require(operations.size() == 1 || operations.size() == RETRIEVAL.size());
        Operation last = operations.getLast();
        require(last.intent().after().equals(tower.state())
                && last.intent().expectedRowVersion() + 2 == tower.rowVersion());
        return List.copyOf(operations);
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
