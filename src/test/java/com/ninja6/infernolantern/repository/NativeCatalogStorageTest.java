package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.repository.RepositoryException.NativeStartupHold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeCatalogStorageTest {
    @TempDir Path data;

    @Test void capacityCheckSeesUncheckpointedPagesAndRetainsAnExitReserve() throws Exception {
        var file = data.resolve("native-budget.db");
        try (var connection = PrivateSqlite.open(file); var sql = connection.createStatement()) {
            sql.execute("PRAGMA journal_mode=WAL");
            sql.execute("PRAGMA wal_autocheckpoint=0");
            sql.execute("CREATE TABLE fixture (payload BLOB)");
            sql.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            long originalBytes = Files.size(file);
            long optionalLimit = originalBytes + 8 * 1024;
            long healthLimit = originalBytes + 48 * 1024;
            long startupLimit = originalBytes + 128 * 1024;

            sql.execute("BEGIN IMMEDIATE");
            sql.execute("INSERT INTO fixture VALUES (zeroblob(24576))");
            assertEquals(originalBytes, Files.size(file));
            assertFalse(NativePortableCustody.withinFileBudget(connection, optionalLimit));
            assertTrue(NativePortableCustody.withinFileBudget(connection, healthLimit));
            sql.execute("ROLLBACK");
            assertTrue(NativePortableCustody.withinFileBudget(connection, optionalLimit));

            sql.execute("INSERT INTO fixture VALUES (zeroblob(24576))");
            sql.execute("INSERT INTO fixture VALUES (zeroblob(65536))");
            assertEquals(originalBytes, Files.size(file));
            assertFalse(NativePortableCustody.withinFileBudget(connection, healthLimit));
            assertTrue(NativePortableCustody.withinFileBudget(connection, startupLimit));
            sql.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            assertTrue(Files.size(file) > healthLimit);
            assertTrue(Files.size(file) <= startupLimit);
        }
    }

    @Test void compensatedExitsStopAtTheFreshLimitAndLeaveRoomForAnExactReview() throws Exception {
        UUID world = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        var position = new Position(world, 4, 70, 4, "north");
        var base = new Component("cell.0", ComponentKind.BLOCK, world, 4, 70, 4,
                "minecraft:air", "minecraft:iron_block", null, null);
        var expanded = new State(new Tower(id, "test", 0, 100, Form.EXPANDED, 2, 3, UUID.randomUUID(),
                position, true, true, 0, 500), null, java.util.List.of(base));
        var compact = new State(new Tower(id, "test", 0, 100, Form.COMPACT, 2, 4, null,
                position, true, true, 0, 500), null, java.util.List.of(base));
        var exit = new Intent(UUID.randomUUID(), id, 5, 2, 3, STRUCTURE_DEFEAT, compact, new Document(1, "fixture"));
        var review = new Intent(UUID.randomUUID(), id, 7, 2, 4, "structure-activation-review", compact,
                new Document(1, "fixture"));
        long exitBudget = NativePortableCustody.admissionBudget(exit, expanded);
        long reviewBudget = NativePortableCustody.admissionBudget(review, compact);
        assertEquals(248L * MAX_PAYLOAD, exitBudget);
        assertEquals(252L * MAX_PAYLOAD, reviewBudget);
        for (String kind : java.util.List.of(STRUCTURE_EXIT_COMPACT, STRUCTURE_EXIT_RECOVER, "structure-break",
                "item-pickup", "item-loss")) {
            var attempt = new Intent(UUID.randomUUID(), id, 5, 2, 3, kind, compact, new Document(1, "fixture"));
            assertEquals(exitBudget, NativePortableCustody.admissionBudget(attempt, expanded));
        }

        var file = data.resolve("compensated-exits.db");
        try (var connection = PrivateSqlite.open(file); var sql = connection.createStatement()) {
            sql.execute("PRAGMA journal_mode=WAL");
            sql.execute("PRAGMA wal_autocheckpoint=0");
            sql.execute("CREATE TABLE fixture (payload BLOB, phase TEXT NOT NULL)");
            sql.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            long originalBytes = Files.size(file);
            long scaledExit = originalBytes + (exitBudget - 224L * MAX_PAYLOAD) / 512;
            long scaledReview = originalBytes + (reviewBudget - 224L * MAX_PAYLOAD) / 512;
            long scaledStartup = originalBytes + (NativeReservationSnapshot.MAX_DATABASE_BYTES - 224L * MAX_PAYLOAD) / 512;
            int compensated = 0;
            for (int attempt = 0; attempt < 16; attempt++) {
                sql.execute("BEGIN IMMEDIATE");
                sql.execute("INSERT INTO fixture VALUES (zeroblob(8192), 'INTENT')");
                try {
                    NativePortableCustody.requireFileBudget(connection, scaledExit);
                } catch (RepositoryException.NativeCapacity full) {
                    sql.execute("ROLLBACK");
                    break;
                }
                sql.execute("UPDATE fixture SET phase='ROLLED_BACK' WHERE phase='INTENT'");
                sql.execute("COMMIT");
                compensated++;
            }
            assertTrue(compensated >= 2 && compensated < 16);

            for (int retry = 0; retry < 2; retry++) {
                sql.execute("BEGIN IMMEDIATE");
                sql.execute("INSERT INTO fixture VALUES (zeroblob(8192), 'INTENT')");
                var hold = assertThrows(RepositoryException.NativeCapacity.class,
                        () -> NativePortableCustody.requireFileBudget(connection, scaledExit));
                assertTrue(hold.getMessage().contains("Preserve the database"));
                sql.execute("ROLLBACK");
            }
            assertEquals(originalBytes, Files.size(file));
            sql.execute("BEGIN IMMEDIATE");
            sql.execute("INSERT INTO fixture VALUES (zeroblob(4096), 'RECONCILING')");
            NativePortableCustody.requireFileBudget(connection, scaledReview);
            sql.execute("COMMIT");
            try (var count = sql.executeQuery("SELECT count(*) FROM fixture WHERE phase='ROLLED_BACK'")) {
                assertTrue(count.next());
                assertEquals(compensated, count.getInt(1));
            }
            sql.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            assertTrue(Files.size(file) <= scaledStartup);
        }
    }

    @Test void nativeStoreHasOneOwnerAndRefusesLegacyOpen() throws Exception {
        var file = data.resolve("lanterns.db");
        var nativeStore = get(SqliteRepository.openCatalogOnly(file, 8));
        try {
            assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(file, 8)));
            assertThrows(ExecutionException.class, () -> get(SqliteRepository.open(file, 8)));
            assertThrows(ExecutionException.class, () -> get(nativeStore.createVariant(legacyVariant())));
            assertTrue(get(nativeStore.variant("legacy")).isEmpty());
        } finally {
            get(nativeStore.closeAsync());
        }
        try (var connection = PrivateSqlite.open(file)) {
            assertEquals(Schema.NATIVE_APPLICATION_ID, Schema.pragma(connection, "application_id"));
        }
        get(get(SqliteRepository.openCatalogOnly(file, 8)).closeAsync());
    }

    @Test void copiedPrototypeCannotBeAdoptedAndRemainsUsable() throws Exception {
        var held = data.resolve("item-prototype.db");
        var prototype = get(SqliteRepository.open(held, 8));
        try {
            get(prototype.createVariant(legacyVariant()));
        } finally {
            get(prototype.closeAsync());
        }
        var nativePath = Files.copy(held, data.resolve("lanterns.db"));
        byte[] saved = Files.readAllBytes(held);
        assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(nativePath, 8)));
        assertArrayEquals(saved, Files.readAllBytes(nativePath));
        assertArrayEquals(saved, Files.readAllBytes(held));
        var resumed = get(SqliteRepository.open(held, 8));
        try {
            assertEquals(legacyVariant(), get(resumed.variant("legacy")).orElseThrow());
        } finally {
            get(resumed.closeAsync());
        }
    }

    @Test void nativeInspectorOpensReadOnlyWithoutSidecarsInPathWithSpaces() throws Exception {
        var directory = Files.createDirectory(data.resolve("native catalog #%"));
        var file = directory.resolve("lanterns.db");
        initializeNative(file);
        byte[] saved = Files.readAllBytes(file);
        try (var inspection = PrivateSqlite.inspectNative(file); var sql = inspection.createStatement()) {
            assertTrue(inspection.isReadOnly());
            assertThrows(SQLException.class, () -> sql.execute("DELETE FROM schema_migrations"));
            assertNoSidecars(file);
        }
        assertArrayEquals(saved, Files.readAllBytes(file));
        initializeNative(file);
    }

    @ParameterizedTest
    @EnumSource(Phase.class)
    void nativePhasesHoldWithoutChangingEvidence(Phase phase) throws Exception {
        var file = data.resolve("lanterns.db");
        initializeNative(file);
        try (var connection = PrivateSqlite.open(file); var sql = connection.createStatement()) {
            insertTower(sql);
            try (var insert = connection.prepareStatement("INSERT INTO operations VALUES("
                    + "'00000000-0000-0000-0000-000000000002','00000000-0000-0000-0000-000000000001',"
                    + "0,1,0,'test',X'00',X'00',1,'held recipe',?,0,'held evidence')")){
                insert.setString(1, phase.name());
                insert.executeUpdate();
            }
        }
        var expected = switch (phase) {
            case INTENT, EFFECTS_APPLIED, RECONCILING -> NativeStartupHold.Reason.PENDING_OPERATIONS;
            case COMPLETE, ROLLED_BACK -> NativeStartupHold.Reason.RECORDED_STATE;
        };
        assertHeld(file, expected);
    }

    @Test void heldRecordsDoNotFinishInterruptedPublicationLink() throws Exception {
        var file = data.resolve("lanterns.db");
        var stage = UUID.randomUUID();
        var stageDir = Files.createDirectory(data.resolve("lanterns.db.initializing-" + stage));
        var stageFile = stageDir.resolve(file.getFileName());
        try (var connection = PrivateSqlite.open(stageFile); var sql = connection.createStatement()) {
            Schema.initialize(connection, Schema.NATIVE_APPLICATION_ID);
            insertTower(sql);
        }
        Files.writeString(owner(file), "native-stage-v1:" + stage);
        Files.createLink(file, stageFile);
        assertHeld(file, NativeStartupHold.Reason.RECORDED_STATE);
        assertTrue(Files.isSameFile(file, stageFile));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-wal", "-shm", "-journal"})
    void sidecarsArePreservedWithoutAttemptingReadOrRecovery(String suffix) throws Exception {
        var file = data.resolve("lanterns.db");
        initializeNative(file);
        var sidecar = Files.writeString(data.resolve("lanterns.db" + suffix), "unexamined test bytes");
        byte[] main = Files.readAllBytes(file);
        byte[] ownerBytes = Files.readAllBytes(owner(file));
        var failure = assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(file, 8)));
        assertEquals(NativeStartupHold.Reason.SIDECARS,
                assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
        assertArrayEquals(main, Files.readAllBytes(file));
        assertArrayEquals(ownerBytes, Files.readAllBytes(owner(file)));
        assertEquals("unexamined test bytes", Files.readString(sidecar));
    }

    @Test void nativeHeaderAloneCannotClassifyJournalWithUnknownMigration() throws Exception {
        var file = data.resolve("lanterns.db");
        initializeNative(file);
        try (var connection = PrivateSqlite.open(file); var sql = connection.createStatement()) {
            insertTower(sql);
            sql.execute("UPDATE schema_migrations SET checksum='unrecognized' WHERE version=5");
        }
        assertUnavailablePreserving(file);
    }

    @Test void corruptFreelistCannotFinishInterruptedPublicationLink() throws Exception {
        var file = data.resolve("lanterns.db");
        var stage = UUID.randomUUID();
        var stageDir = Files.createDirectory(data.resolve("lanterns.db.initializing-" + stage));
        var stageFile = stageDir.resolve(file.getFileName());
        try (var connection = PrivateSqlite.open(stageFile)) {
            Schema.initialize(connection, Schema.NATIVE_APPLICATION_ID);
        }
        byte[] evidence = Files.readAllBytes(stageFile);
        // The header claims one freelist page while the freelist head is zero.
        assertEquals(0, ByteBuffer.wrap(evidence).getInt(32));
        ByteBuffer.wrap(evidence).putInt(36, 1);
        Files.write(stageFile, evidence);
        String marker = "native-stage-v1:" + stage;
        Files.writeString(owner(file), marker);
        Files.createLink(file, stageFile);

        assertUnavailablePreserving(file);
        assertTrue(Files.isSameFile(file, stageFile));
        assertArrayEquals(evidence, Files.readAllBytes(stageFile));
        assertEquals(marker, Files.readString(owner(file)));
    }

    @Test void sqliteLookalikeTableCannotPassNativeSchemaInspection() throws Exception {
        var file = data.resolve("lanterns.db");
        initializeNative(file);
        try (var connection = PrivateSqlite.open(file); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE sqliteX_recovery(value TEXT)");
            sql.execute("INSERT INTO sqliteX_recovery VALUES('held evidence')");
        }
        assertUnavailablePreserving(file);
    }

    @Test void existingNativeDataWithoutRecognizedOwnerIsNotAdopted() throws Exception {
        var file = data.resolve("lanterns.db");
        initializeNative(file);
        Files.delete(owner(file));
        assertUnavailablePreserving(file);
        assertFalse(Files.exists(owner(file)));
        Files.writeString(owner(file), "unrecognized owner");
        assertUnavailablePreserving(file);
        assertEquals("unrecognized owner", Files.readString(owner(file)));
    }

    private static void insertTower(java.sql.Statement sql) throws Exception {
        sql.execute("INSERT INTO variants VALUES('legacy',0,'ACTIVE',1,'held definition',0)");
        sql.execute("INSERT INTO towers VALUES('00000000-0000-0000-0000-000000000001',"
                + "'legacy',0,100,'PORTABLE',1,0,null,null,null,null,null,null,0,0,0,0,0,null)");
    }

    private static void initializeNative(Path file) throws Exception {
        get(get(SqliteRepository.openCatalogOnly(file, 8)).closeAsync());
    }

    private static Path owner(Path file) {
        return file.resolveSibling(file.getFileName() + ".owner");
    }

    private static void assertHeld(Path file, NativeStartupHold.Reason expected) throws Exception {
        byte[] saved = Files.readAllBytes(file);
        byte[] ownerBytes = Files.readAllBytes(owner(file));
        var failure = assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(file, 8)));
        assertEquals(expected, assertInstanceOf(NativeStartupHold.class, failure.getCause()).reason());
        assertArrayEquals(saved, Files.readAllBytes(file));
        assertArrayEquals(ownerBytes, Files.readAllBytes(owner(file)));
        assertNoSidecars(file);
    }

    private static void assertUnavailablePreserving(Path file) throws Exception {
        byte[] saved = Files.readAllBytes(file);
        var failure = assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(file, 8)));
        assertFalse(failure.getCause() instanceof NativeStartupHold);
        assertArrayEquals(saved, Files.readAllBytes(file));
        assertNoSidecars(file);
    }

    private static void assertNoSidecars(Path file) {
        for (String suffix : new String[]{"-wal", "-shm", "-journal"}) {
            assertFalse(Files.exists(file.resolveSibling(file.getFileName() + suffix)));
        }
    }

    @Test void nativeFileAliasesAndJournalWithoutDatabaseStayUntouched() throws Exception {
        var held = Files.writeString(data.resolve("held"), "preserve this");
        var file = data.resolve("lanterns.db");
        var alias = Files.createSymbolicLink(file, held);
        assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(alias, 8)));
        assertTrue(Files.isSymbolicLink(alias));
        assertEquals("preserve this", Files.readString(held));

        if (file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            var owned = data.resolve("owned.db");
            get(get(SqliteRepository.openCatalogOnly(owned, 8)).closeAsync());
            byte[] original = Files.readAllBytes(owned);
            var linked = Files.createLink(data.resolve("hardlink.db"), owned);
            assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(linked, 8)));
            assertArrayEquals(original, Files.readAllBytes(owned));
            assertArrayEquals(original, Files.readAllBytes(linked));
        }

        var journal = Files.writeString(data.resolve("absent.db-wal"), "held journal");
        assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(data.resolve("absent.db"), 8)));
        assertEquals("held journal", Files.readString(journal));
        assertFalse(Files.exists(data.resolve("absent.db")));
    }

    @Test void interruptedFirstOpenLeavesOnlyAnIsolatedStageAndCanRetry() throws Exception {
        var file = data.resolve("lanterns.db");
        var log = data.resolve("halt.log");
        String compiledTests = Path.of(InterruptedInitializer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String classPath = System.getProperty("pluginJar") + java.io.File.pathSeparator + compiledTests;
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--class-path", classPath, InterruptedInitializer.class.getName(), file.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        boolean finished = process.waitFor(20, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        assertTrue(finished);
        assertEquals(23, process.exitValue(), Files.readString(log));
        assertFalse(Files.exists(file));
        Path abandoned;
        try (var children = Files.list(data)) {
            abandoned = children.filter(Files::isDirectory).findFirst().orElseThrow().resolve(file.getFileName());
        }
        byte[] evidence = Files.readAllBytes(abandoned);
        var runtime = get(SqliteRepository.openCatalogOnly(file, 8));
        try {
            assertEquals(0, get(runtime.catalog()).revision());
        } finally {
            get(runtime.closeAsync());
        }
        assertArrayEquals(evidence, Files.readAllBytes(abandoned));
    }

    @Test void interruptedPublicationFinishesOnlyTheExactStageLink() throws Exception {
        var file = data.resolve("lanterns.db");
        var stage = UUID.randomUUID();
        var stageDir = Files.createDirectory(data.resolve("lanterns.db.initializing-" + stage));
        var stageFile = stageDir.resolve(file.getFileName());
        try (var connection = PrivateSqlite.open(stageFile)) {
            Schema.initialize(connection, Schema.NATIVE_APPLICATION_ID);
        }
        var other = Files.writeString(stageDir.resolve("evidence"), "preserve this evidence");
        Files.writeString(data.resolve("lanterns.db.owner"), "native-stage-v1:" + stage);
        Files.createLink(file, stageFile);
        var runtime = get(SqliteRepository.openCatalogOnly(file, 8));
        try {
            assertEquals(0, get(runtime.catalog()).revision());
            assertFalse(Files.exists(stageFile));
            assertEquals("preserve this evidence", Files.readString(other));
        } finally {
            get(runtime.closeAsync());
        }
    }

    @Test void newPublishCannotReplaceAnUnexpectedDestination() throws Exception {
        var file = data.resolve("lanterns.db");
        var ownerFile = data.resolve("lanterns.db.owner");
        try (var owner = FileChannel.open(ownerFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                StandardOpenOption.WRITE); var lock = owner.lock()) {
            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> NativeStoreFiles.prepare(file, owner, candidate -> {
                try (var connection = PrivateSqlite.open(candidate)) {
                    Schema.initialize(connection, Schema.NATIVE_APPLICATION_ID);
                }
                Files.createFile(file);
            }));
        }
        assertEquals(0, Files.size(file));
        assertThrows(ExecutionException.class, () -> get(SqliteRepository.openCatalogOnly(file, 8)));
        assertEquals(0, Files.size(file));
    }

    public static final class InterruptedInitializer {
        public static void main(String[] args) throws Exception {
            Path file = Path.of(args[0]);
            try (var owner = FileChannel.open(file.resolveSibling("lanterns.db.owner"), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ, StandardOpenOption.WRITE); var lock = owner.lock()) {
                NativeStoreFiles.prepare(file, owner, candidate -> {
                    try (var connection = PrivateSqlite.open(candidate)) {
                        Runtime.getRuntime().halt(23);
                    }
                });
            }
        }
    }

    private static Variant legacyVariant() {
        return new Variant("legacy", 0, VariantStatus.ACTIVE, new Document(1, "held definition"), 0);
    }

    private static <T> T get(CompletableFuture<T> operation) throws Exception {
        return operation.get(10, TimeUnit.SECONDS);
    }
}
