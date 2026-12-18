package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.recovery.RecoveryEnvelope;

import java.io.IOException;
import java.sql.Connection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Orders exact terrain releases inside the same transaction that releases their reservations. */
final class TerrainSettlement {
    private static final String PREFIX = "native-terrain-v1:";
    private static final int ORDER_WIDTH = 19;
    private static final Set<String> KINDS = Set.of("structure-place", "structure-break", "structure-expand",
            STRUCTURE_EXIT_COMPACT, STRUCTURE_EXIT_RECOVER, STRUCTURE_DEFEAT, STRUCTURE_BLAST, STRUCTURE_EXIT_BLAST);

    private TerrainSettlement() {}

    private record Receipt(long order, String proof) {}
    private record Release(long order, String original) {}

    static String stamp(Connection connection, Operation terminal) throws Exception {
        if (released(terminal).isEmpty()) return terminal.evidence();
        long order = 0;
        try (var query = connection.prepareStatement("SELECT evidence FROM operations WHERE evidence GLOB ?"
                + " ORDER BY evidence DESC LIMIT 1")) {
            query.setString(1, PREFIX + "*");
            try (var result = query.executeQuery()) {
                if (result.next()) order = decode(result.getString(1)).order();
            }
        }
        return PREFIX + String.format(Locale.ROOT, "%019d", Math.incrementExact(order)) + "\n" + terminal.evidence();
    }

    static String proof(String stored) throws IOException { return decode(stored).proof(); }

    private static Receipt decode(String stored) throws IOException {
        if (!stored.startsWith(PREFIX)) return new Receipt(0, stored);
        int end = PREFIX.length() + ORDER_WIDTH;
        if (stored.length() <= end || stored.charAt(end) != '\n') throw new IOException("Invalid terrain settlement receipt");
        String sequence = stored.substring(PREFIX.length(), end);
        if (!sequence.matches("[0-9]{19}")) throw new IOException("Invalid terrain settlement order");
        try {
            long order = Long.parseLong(sequence);
            if (order < 1) throw new IOException("Invalid terrain settlement order");
            return new Receipt(order, stored.substring(end + 1));
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid terrain settlement order", invalid);
        }
    }

    static Map<Cell, String> finalRestorations(Connection connection, Set<Cell> currentCells) throws Exception {
        var lastByCell = new HashMap<Cell, Map<UUID, Release>>();
        var orders = new HashSet<Long>();
        var towerOrders = new HashMap<UUID, Long>();
        long highest = 0;
        try (var query = connection.prepareStatement("""
                SELECT id,evidence FROM operations
                WHERE ((phase='COMPLETE' AND evidence=?)
                          OR (phase='ROLLED_BACK' AND evidence=?)
                          OR evidence GLOB ?)
                ORDER BY tower_id,expected_version
                """)) {
            query.setString(1, NativePortableCustody.VERIFIED_STRUCTURE);
            query.setString(2, NativePortableCustody.COMPENSATED);
            query.setString(3, PREFIX + "*");
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var receipt = decode(rows.getString("evidence"));
                    var operation = SqliteRepository.loadOperation(connection, UUID.fromString(rows.getString("id")));
                    var released = released(operation);
                    UUID tower = operation.intent().towerId();
                    if (receipt.order() != 0) {
                        if (released.isEmpty() || !orders.add(receipt.order())
                                || receipt.order() <= towerOrders.getOrDefault(tower, 0L)) {
                            throw new IOException("Unverified terrain settlement order");
                        }
                        highest = Math.max(highest, receipt.order());
                        towerOrders.put(tower, receipt.order());
                    }
                    for (var entry : released.entrySet()) {
                        if (!currentCells.contains(entry.getKey())) {
                            lastByCell.computeIfAbsent(entry.getKey(), ignored -> new HashMap<>())
                                    .put(tower, new Release(receipt.order(), entry.getValue()));
                        }
                    }
                }
            }
        }
        if (orders.size() != highest) throw new IOException("Terrain settlement order is incomplete");

        var result = new HashMap<Cell, String>();
        for (var entry : lastByCell.entrySet()) {
            // A tower's own historical playback already orders its operations.
            if (entry.getValue().size() < 2) continue;
            Release latest = null;
            for (var candidate : entry.getValue().values()) {
                if (latest == null || candidate.order() > latest.order()) latest = candidate;
            }
            for (var candidate : entry.getValue().values()) {
                if (candidate.order() == 0 && !candidate.original().equals(latest.original()))
                    throw new IOException("Conflicting legacy terrain restorations lack settlement order");
            }
            result.put(entry.getKey(), latest.original());
        }
        return Map.copyOf(result);
    }

    private static Map<Cell, String> released(Operation terminal) throws IOException {
        String kind = terminal.intent().kind();
        boolean completed = terminal.phase() == Phase.COMPLETE
                && NativePortableCustody.VERIFIED_STRUCTURE.equals(terminal.evidence());
        boolean compensated = terminal.phase() == Phase.ROLLED_BACK
                && NativePortableCustody.COMPENSATED.equals(terminal.evidence());
        if (!KINDS.contains(kind) || !completed && !compensated) return Map.of();

        State departing = completed ? terminal.before() : terminal.intent().after();
        State retained = completed ? terminal.intent().after() : terminal.before();
        var retainedCells = SqliteRepository.cells(List.of(retained));
        var restored = new LinkedHashMap<Cell, String>();
        for (var component : departing.components()) {
            if (component.kind() != ComponentKind.BLOCK || component.originalState().equals(component.expectedState())) continue;
            var cell = new Cell(component.world(), component.x(), component.y(), component.z());
            if (retainedCells.contains(cell)) continue;
            if (restored.putIfAbsent(cell, component.originalState()) != null)
                throw new IOException("Duplicate released terrain cell");
        }
        if (!restored.isEmpty()) {
            var context = RecoveryEnvelope.decode(terminal.intent().effects())
                    .orElseThrow(() -> new IOException("Missing terrain release recipe"));
            var provisional = NativePortableCustody.provisionalExit(terminal, context, completed);
            if (!RecoveryEnvelope.supports(provisional, context)) throw new IOException("Unverified terrain release recipe");
        }
        return restored;
    }
}
