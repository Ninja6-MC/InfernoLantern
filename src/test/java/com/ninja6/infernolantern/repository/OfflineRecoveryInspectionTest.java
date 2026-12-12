package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.jupiter.api.Assertions.*;

class OfflineRecoveryInspectionTest {
    @TempDir Path root;
    private final UUID actor = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final UUID priorVisual = UUID.randomUUID();
    private final UUID tower = UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();

    @ParameterizedTest
    @EnumSource(value = Phase.class, names = {"INTENT", "EFFECTS_APPLIED", "RECONCILING"})
    void supportsExactPendingJournalWithoutChangingTheCapture(Phase phase) throws Exception {
        var capture = fixture(phase, recipe());
        var database = capture.resolve("lanterns.db");
        var owner = capture.resolve("lanterns.db.owner");
        byte[] originalDatabase = Files.readAllBytes(database);
        byte[] originalOwner = Files.readAllBytes(owner);
        var report = inspect(capture);
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Journal phase: " + phase));
        assertTrue(report.output().contains("Frozen tower row: matches pending journal"));
        assertTrue(report.output().contains("Item-drop recipe: supported"));
        assertTrue(report.output().contains("Minecraft saves: unexamined"));
        assertNoPrivateValues(report);

        report = inspect(capture, "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Player UUID: " + actor));
        assertTrue(report.output().contains("Player slot: 4"));
        assertTrue(report.output().contains("World UUID: " + world));
        assertTrue(report.output().contains("Chunk X: -7"));
        assertTrue(report.output().contains("Chunk Z: 11"));
        assertTrue(report.output().contains("Ground entity UUID: " + entity));
        assertFalse(report.output().contains("AQIDBA=="));
        assertFalse(report.output().contains(session.toString()));
        assertFalse(report.output().contains(tower.toString()));

        assertArrayEquals(originalDatabase, Files.readAllBytes(database));
        assertArrayEquals(originalOwner, Files.readAllBytes(owner));
        try (var paths = Files.list(capture)) {
            assertEquals(List.of("lanterns.db", "lanterns.db.owner"),
                    paths.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Phase.class, names = {"COMPLETE", "ROLLED_BACK"})
    void terminalReceiptsDoNotProvideLocators(Phase phase) throws Exception {
        var report = inspect(fixture(phase, recipe()), "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Journal phase: " + phase));
        assertTrue(report.output().contains("not inspected for terminal receipt"));
        assertNoPrivateValues(report);
    }

    @ParameterizedTest
    @EnumSource(value = Phase.class, names = {"INTENT", "EFFECTS_APPLIED"})
    void pendingExpandedRecoveryShowsOnlyOptInLocatorsWithoutChangingTheCapture(Phase phase) throws Exception {
        var capture = expandedRecovery(phase, adminRecipe(), entity);
        var database = capture.resolve("lanterns.db");
        var owner = capture.resolve("lanterns.db.owner");
        byte[] originalDatabase = Files.readAllBytes(database);
        byte[] originalOwner = Files.readAllBytes(owner);

        var report = inspect(capture);
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Journal phase: " + phase));
        assertTrue(report.output().contains("Frozen tower row: matches pending journal"));
        assertTrue(report.output().contains("Expanded admin recovery recipe: supported"));
        assertTrue(report.output().contains("Minecraft saves: unexamined"));
        assertFalse(report.output().contains("Owned block:"));
        assertNoPrivateValues(report);

        report = inspect(capture, "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("World UUID: " + world));
        assertTrue(report.output().contains("Chunk X: -7"));
        assertTrue(report.output().contains("Chunk Z: 11"));
        assertTrue(report.output().contains("Owned block: -109 70 177"));
        assertFalse(report.output().contains("Owned block: -109 71 177"));
        assertTrue(report.output().contains("Prior visual entity UUID: " + priorVisual));
        assertTrue(report.output().contains("Ground entity UUID: " + entity));
        for (var id : List.of(actor, session, tower, operation)) assertFalse(report.output().contains(id.toString()));
        assertFalse(report.output().contains("private journal evidence"));
        assertFalse(report.output().contains("opaque preparation"));
        assertTrue(report.output().contains("Minecraft saves: unexamined"));
        assertArrayEquals(originalDatabase, Files.readAllBytes(database));
        assertArrayEquals(originalOwner, Files.readAllBytes(owner));
        try (var paths = Files.list(capture)) {
            assertEquals(List.of("lanterns.db", "lanterns.db.owner"),
                    paths.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test void terminalExpandedRecoveryDoesNotProvideLocators() throws Exception {
        var report = inspect(expandedRecovery(Phase.COMPLETE, adminRecipe(), entity), "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Journal phase: COMPLETE"));
        assertTrue(report.output().contains("not inspected for terminal receipt"));
        assertNoPrivateValues(report);
    }

    @Test void forgedExpandedRecoveryRecipeAndCollidingStageDoNotProvideLocators() throws Exception {
        var forged = inspect(expandedRecovery(Phase.INTENT, recipe(), entity), "--locators");
        var collision = inspect(expandedRecovery(Phase.INTENT, adminRecipe(), priorVisual), "--locators");
        for (var report : List.of(forged, collision)) {
            assertEquals(0, report.status());
            assertTrue(report.output().contains("Expanded admin recovery recipe: unsupported or unavailable"));
            assertNoPrivateValues(report);
        }
    }

    @Test void journalMismatchAndLegacyRecipeDoNotProvideLocators() throws Exception {
        var capture = fixture(Phase.INTENT, new Document(1, "legacy"));
        var report = inspect(capture, "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Item-drop recipe: unsupported or unavailable"));
        assertNoPrivateValues(report);

        try (var connection = PrivateSqlite.open(capture.resolve("lanterns.db"));
             var sql = connection.createStatement()) {
            sql.execute("UPDATE towers SET hp=20");
        }
        report = inspect(capture, "--locators");
        assertEquals(0, report.status());
        assertTrue(report.output().contains("Frozen tower row: inconsistent"));
        assertFalse(report.output().contains("Item-drop recipe"));
        assertNoPrivateValues(report);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-wal", "-shm", "-journal"})
    void sidecarsAreRefusedAndPreserved(String suffix) throws Exception {
        var capture = fixture(Phase.INTENT, recipe());
        var sidecar = Files.writeString(capture.resolve("lanterns.db" + suffix), "saved evidence");
        var report = inspect(capture, "--locators");
        assertEquals(1, report.status());
        assertTrue(report.errors().contains("SQLite sidecars"));
        assertEquals("", report.output());
        assertEquals("saved evidence", Files.readString(sidecar));
    }

    @Test void notFoundIsDistinctFromInvalidOrBusyStore() throws Exception {
        var capture = fixture(Phase.INTENT, recipe());
        var missing = inspect(capture, UUID.randomUUID());
        assertEquals(0, missing.status());
        assertTrue(missing.output().contains("operation not found"));

        var owner = capture.resolve("lanterns.db.owner");
        try (var channel = FileChannel.open(owner, WRITE); var lock = channel.lock()) {
            var busy = inspect(capture);
            assertEquals(1, busy.status());
            assertTrue(busy.errors().contains("owner is locked"));
        }

        Files.delete(owner);
        assertEquals(1, inspect(capture).status());
        assertFalse(Files.exists(owner));
    }

    @Test void oversizedDatabaseIsRefusedBeforeSqliteInspection() throws Exception {
        var capture = fixture(Phase.INTENT, recipe());
        var database = capture.resolve("lanterns.db");
        try (var channel = FileChannel.open(database, WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[]{0}), 256L * 1024 * 1024);
        }
        var report = inspect(capture);
        assertEquals(1, report.status());
        assertTrue(report.errors().contains("exceeds 256 MiB"));
        assertEquals(256L * 1024 * 1024 + 1, Files.size(database));
    }

    @Test void invalidArgumentsKeepInputPrivate() {
        var report = run(root.toString(), "invalid-operation", "--locators");
        assertEquals(2, report.status());
        assertEquals("", report.output());
        assertTrue(report.errors().startsWith("Usage:"));
        assertFalse(report.errors().contains("invalid-operation"));
        assertFalse(report.errors().contains(root.toString()));
    }

    @Test void unrecognizedSchemaAndAliasedStoreCannotBeInspected() throws Exception {
        var capture = fixture(Phase.INTENT, recipe());
        var database = capture.resolve("lanterns.db");
        try (var connection = PrivateSqlite.open(database); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE unexpected(value TEXT)");
        }
        var report = inspect(capture);
        assertEquals(1, report.status());
        assertEquals("", report.output());

        Files.move(database, capture.resolve("preserved.db"));
        Files.createSymbolicLink(database, Path.of("preserved.db"));
        assertEquals(1, inspect(capture).status());
        assertTrue(Files.isSymbolicLink(database));
    }

    private Path fixture(Phase phase, Document effects) throws Exception {
        var capture = emptyStore();
        var database = capture.resolve("lanterns.db");
        var before = new State(tower(Form.PORTABLE, 1), null, List.of());
        var after = new State(tower(Form.GROUND, 2),
                new Ground(entity, world, -7, 11, operation, "active"), List.of());
        try (var connection = PrivateSqlite.open(database); var sql = connection.createStatement();
             var row = connection.prepareStatement("INSERT INTO towers VALUES(?,"
                     + "'fixture',25,100,'PORTABLE',1,0,null,null,null,null,null,null,0,1,300,400,1,?)");
             var journal = connection.prepareStatement("INSERT INTO operations VALUES("
                     + "?,?,0,1,0,'item-drop',?,?,?,?,?,0,'private journal evidence')")) {
            sql.execute("INSERT INTO variants VALUES('fixture',0,'ACTIVE',1,'private definition',0)");
            insertTower(row, phase);
            journal.setString(1, operation.toString());
            journal.setString(2, tower.toString());
            journal.setBytes(3, SnapshotCodec.encode(before));
            journal.setBytes(4, SnapshotCodec.encode(after));
            journal.setInt(5, effects.version());
            journal.setString(6, effects.content());
            journal.setString(7, phase.name());
            journal.executeUpdate();
        }
        return capture;
    }

    private Path expandedRecovery(Phase phase, Document effects, UUID drop) throws Exception {
        var capture = emptyStore();
        var beforeTower = new Tower(tower, "fixture", 80, 100, Form.EXPANDED, 2, 5, actor,
                new Position(world, -109, 70, 177, "north"), false, true, 300, 400);
        var before = new State(beforeTower, null, List.of(
                new Component("block", ComponentKind.BLOCK, world, -109, 70, 177,
                        "minecraft:air", "minecraft:iron_block", null, null),
                new Component("clearance", ComponentKind.BLOCK, world, -109, 71, 177,
                        "minecraft:air", "minecraft:air", null, null),
                new Component("visual", ComponentKind.ENTITY, world, -109, 70, 177,
                        null, null, priorVisual, "minecraft:armor_stand")));
        var afterTower = new Tower(tower, "fixture", 80, 100, Form.GROUND, 3, 6, null,
                null, false, true, 300, 400);
        var after = new State(afterTower, new Ground(drop, world, -7, 11, operation, "active"), List.of());
        try (var connection = PrivateSqlite.open(capture.resolve("lanterns.db"));
             var sql = connection.createStatement();
             var row = connection.prepareStatement("INSERT INTO towers VALUES(?,"
                     + "'fixture',80,100,'EXPANDED',2,5,?,?,-109,70,177,'north',0,1,300,400,7,?)");
             var manifest = connection.prepareStatement("INSERT INTO manifest_components VALUES(?,5,?,?,?,?,?,?,?,?,?,?,1)");
             var journal = connection.prepareStatement("INSERT INTO operations VALUES("
                     + "?,?,6,2,5,?,?,?,?,?,?,?,'private journal evidence')")) {
            sql.execute("INSERT INTO variants VALUES('fixture',0,'ACTIVE',1,'private definition',0)");
            row.setString(1, tower.toString());
            row.setString(2, actor.toString());
            row.setString(3, world.toString());
            row.setString(4, phase == Phase.COMPLETE ? null : operation.toString());
            row.executeUpdate();
            for (var component : before.components()) {
                manifest.setString(1, tower.toString());
                manifest.setString(2, component.id());
                manifest.setString(3, component.kind().name());
                manifest.setString(4, world.toString());
                manifest.setInt(5, component.x());
                manifest.setInt(6, component.y());
                manifest.setInt(7, component.z());
                manifest.setString(8, component.originalState());
                manifest.setString(9, component.expectedState());
                manifest.setString(10, component.entity() == null ? null : component.entity().toString());
                manifest.setString(11, component.entityType());
                manifest.executeUpdate();
            }
            journal.setString(1, operation.toString());
            journal.setString(2, tower.toString());
            journal.setString(3, STRUCTURE_EXIT_RECOVER);
            journal.setBytes(4, SnapshotCodec.encode(before));
            journal.setBytes(5, SnapshotCodec.encode(after));
            journal.setInt(6, effects.version());
            journal.setString(7, effects.content());
            journal.setString(8, phase.name());
            journal.setInt(9, phase == Phase.INTENT ? 0 : phase == Phase.EFFECTS_APPLIED ? 1 : 2);
            journal.executeUpdate();
        }
        return capture;
    }

    private Path emptyStore() throws Exception {
        var capture = Files.createTempDirectory(root, "native capture #%");
        var repository = SqliteRepository.openCatalogOnly(capture.resolve("lanterns.db"), 8).get(10, TimeUnit.SECONDS);
        repository.closeAsync().get(10, TimeUnit.SECONDS);
        return capture;
    }

    private void insertTower(PreparedStatement row, Phase phase) throws Exception {
        row.setString(1, tower.toString());
        row.setString(2, phase == Phase.COMPLETE || phase == Phase.ROLLED_BACK ? null : operation.toString());
        row.executeUpdate();
    }

    private Tower tower(Form form, long generation) {
        return new Tower(tower, "fixture", 25, 100, form, generation, 0, null, null,
                false, true, 300, 400);
    }

    private Document recipe() {
        var original = new Document(1, "action=drop;actor=" + actor + ";session=" + session
                + ";slot=4;source=AQIDBA==");
        return RecoveryEnvelope.item("item-drop", new Anchor(world, -7, 11), original);
    }

    private Document adminRecipe() {
        return RecoveryEnvelope.timedStructure(STRUCTURE_EXIT_RECOVER, new Anchor(world, -7, 11),
                new Document(1, "opaque preparation"), 1000);
    }

    private void assertNoPrivateValues(Report report) {
        var all = report.output() + report.errors();
        for (var id : List.of(actor, world, entity, priorVisual, tower, operation, session)) {
            assertFalse(all.contains(id.toString()));
        }
        assertFalse(all.contains(root.toString()));
        assertFalse(all.contains("AQIDBA=="));
        assertFalse(all.contains("private journal evidence"));
    }

    private Report inspect(Path capture, String... options) {
        if (options.length == 0) return inspect(capture, operation);
        return run(capture.toString(), operation.toString(), options[0]);
    }

    private Report inspect(Path capture, UUID id) {
        return run(capture.toString(), id.toString());
    }

    private static Report run(String... args) {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        var status = OfflineRecoveryInspection.run(args,
                new PrintStream(output, false, StandardCharsets.UTF_8),
                new PrintStream(errors, false, StandardCharsets.UTF_8));
        return new Report(status, output.toString(StandardCharsets.UTF_8),
                errors.toString(StandardCharsets.UTF_8));
    }

    private record Report(int status, String output, String errors) {}
}
