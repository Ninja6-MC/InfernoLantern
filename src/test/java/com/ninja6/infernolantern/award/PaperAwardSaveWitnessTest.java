package com.ninja6.infernolantern.award;

import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PaperAwardSaveWitnessTest {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final UUID WORLD = UUID.randomUUID();
    private static final UUID TOWER = UUID.randomUUID();
    private static final int DATA_VERSION = 5023;
    private static final int SLOT = 4;

    @TempDir Path directory;

    @Test
    void comparesEveryTypedItemFieldInTheSelectedSlot() throws IOException {
        Path file = save(player(PLAYER, DATA_VERSION, SLOT));
        var item = PaperAwardSaveWitness.savedSlot(file, PLAYER, SLOT).orElseThrow();
        assertTrue(PaperAwardSaveWitness.matchesSavedSlot(file, PLAYER, SLOT, item));
        assertTrue(PaperAwardSaveWitness.matchesSavedSlot(file, PLAYER, SLOT, expected("marker", DATA_VERSION)));
        assertFalse(PaperAwardSaveWitness.matchesSavedSlot(file, PLAYER, SLOT, expected("other", DATA_VERSION)));
        assertFalse(PaperAwardSaveWitness.matchesSavedSlot(file, PLAYER, SLOT, expected("marker", DATA_VERSION - 1)));
        assertTrue(PaperAwardSaveWitness.savedSlot(file, PLAYER, SLOT + 1).isEmpty());
    }

    @Test
    void syncedStorageSlotDistinguishesTheExactCountEmptyAndInvalidSaves() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        byte[] data = player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 1);
            slot(out, SLOT);
            storageStack(out, 5);
        });
        Path file = save(data);
        var saved = PaperAwardSaveWitness.syncStorageSlot(file, PLAYER, SLOT, storageBytes(5)).orElseThrow();
        assertEquals(WORLD, saved.world());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)), saved.sha256());
        var empty = new ResourceBytes(new byte[0]);
        assertTrue(PaperAwardSaveWitness.syncStorageSlot(file, PLAYER, SLOT, storageBytes(4)).isEmpty());
        assertTrue(PaperAwardSaveWitness.syncStorageSlot(file, PLAYER, SLOT, empty).isEmpty());
        assertEquals(saved, PaperAwardSaveWitness.syncStorageSlot(file, PLAYER, SLOT + 1, empty).orElseThrow());
        assertTrue(PaperAwardSaveWitness.savedSlot(file, PLAYER, SLOT).isEmpty()); // Lantern witness still requires one.
        assertTrue(PaperAwardSaveWitness.syncStorageSlot(save(player(PLAYER, DATA_VERSION, SLOT, SLOT)),
                PLAYER, SLOT + 1, empty).isEmpty());
        assertTrue(PaperAwardSaveWitness.syncStorageSlot(save(player(UUID.randomUUID(), DATA_VERSION, SLOT)),
                PLAYER, SLOT + 1, empty).isEmpty());
    }

    @Test
    void syncRepairTransferReadsOnlyTheExactPlayerReceipt() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        byte[] data = player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 1);
            slot(out, SLOT);
            storageStack(out, 3);
            name(out, 10, "BukkitValues");
            name(out, 8, "infernolantern:repair_deposit_transfer");
            out.writeUTF("fixture-transfer");
            out.writeByte(0);
        });
        var saved = PaperAwardSaveWitness.syncRepairTransfer(save(data), PLAYER).orElseThrow();
        assertEquals("fixture-transfer", saved.marker());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)), saved.sha256());
        assertTrue(PaperAwardSaveWitness.syncRepairTransfer(save(player(PLAYER, DATA_VERSION, SLOT)), PLAYER)
                .orElseThrow().marker() == null);
        assertTrue(PaperAwardSaveWitness.syncRepairTransfer(save(player(PLAYER, DATA_VERSION, SLOT, SLOT)), PLAYER)
                .isEmpty());
    }

    @Test
    void repairInspectionRequiresExactRemainderAndLanternAbsenceInTheSameSave() throws Exception {
        byte[] data = player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 1);
            slot(out, SLOT);
            storageStack(out, 3);
        });
        var file = save(data);
        var remaining = storageBytes(3);
        var empty = new ResourceBytes(new byte[0]);
        var proof = PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT, remaining, TOWER).orElseThrow();
        assertEquals(WORLD, proof.world());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)), proof.sha256());
        assertEquals(proof, PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT + 1, empty, TOWER).orElseThrow());
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT, empty, TOWER).isEmpty());
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT, storageBytes(4), TOWER).isEmpty());
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT + 1, remaining, TOWER).isEmpty());
        assertTrue(Arrays.equals(data, Files.readAllBytes(file)));

        file = save(player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 1);
            slot(out, SLOT);
            storageStack(out, 3);
            name(out, 10, "equipment");
            name(out, 10, "offhand");
            markedItem(out, TOWER, true);
            out.writeByte(0);
        }));
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT, remaining, TOWER).isEmpty());
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT + 1, empty, TOWER).isEmpty());
        assertTrue(PaperAwardSaveWitness.inspectRepairRemainder(file, PLAYER, SLOT, remaining, UUID.randomUUID()).isPresent());
    }

    @Test
    void holdsDuplicateSlotsWrongIdentityVersionAndExtraGzipData() throws IOException {
        assertTrue(PaperAwardSaveWitness.savedSlot(save(player(PLAYER, DATA_VERSION, SLOT, SLOT)), PLAYER, SLOT).isEmpty());
        assertTrue(PaperAwardSaveWitness.savedSlot(save(player(UUID.randomUUID(), DATA_VERSION, SLOT)), PLAYER, SLOT).isEmpty());
        assertTrue(PaperAwardSaveWitness.savedSlot(save(player(PLAYER, DATA_VERSION - 1, SLOT)), PLAYER, SLOT).isEmpty());
        byte[] valid = player(PLAYER, DATA_VERSION, SLOT);
        assertTrue(PaperAwardSaveWitness.savedSlot(save(Arrays.copyOf(valid, valid.length + 1)), PLAYER, SLOT).isEmpty());
    }

    @Test
    void holdsSameTowerInAnotherSlotEvenWhenStagedOrInAnOffhand() throws IOException {
        Path file = save(markedPlayer(UUID.randomUUID(), false, false));
        var expected = PaperAwardSaveWitness.savedSlot(file, PLAYER, SLOT).orElseThrow();
        assertTrue(PaperAwardSaveWitness.matchesSavedSlot(file, PLAYER, SLOT, expected));

        assertFalse(PaperAwardSaveWitness.matchesSavedSlot(save(markedPlayer(TOWER, false, false)), PLAYER, SLOT, expected));
        assertFalse(PaperAwardSaveWitness.matchesSavedSlot(save(markedPlayer(TOWER, true, false)), PLAYER, SLOT, expected));
        assertTrue(PaperAwardSaveWitness.savedSlot(save(markedPlayer(TOWER, true, true)), PLAYER, SLOT).isEmpty());
    }

    @Test
    void placementSourceRequiresTheUniqueExactPortableItemAndFingerprintsItsSave() throws IOException {
        Path file = save(markedPlayer(UUID.randomUUID(), false, false));
        var expected = PaperAwardSaveWitness.savedSlot(file, PLAYER, SLOT).orElseThrow();
        var saved = PaperAwardSaveWitness.syncPortablePlacementSlot(file, PLAYER, SLOT, expected).orElseThrow();
        assertEquals(WORLD, saved.world());
        assertTrue(saved.sha256().matches("[0-9a-f]{64}"));
        assertTrue(PaperAwardSaveWitness.syncPortablePlacementSlot(file, PLAYER, SLOT + 1, expected).isEmpty());
        assertTrue(PaperAwardSaveWitness.syncPortablePlacementSlot(save(markedPlayer(TOWER, true, true)),
                PLAYER, SLOT, expected).isEmpty());
    }

    @Test
    void provesConsumedSourceOnlyInAValidSaveWithoutTheLantern() throws IOException {
        assertTrue(PaperAwardSaveWitness.matchesSavedAbsence(save(player(PLAYER, DATA_VERSION, out -> {
            name(out, 9, "Inventory");
            out.writeByte(0);
            out.writeInt(0);
        })), PLAYER, TOWER));
        assertTrue(PaperAwardSaveWitness.matchesSavedAbsence(save(player(PLAYER, DATA_VERSION, SLOT)), PLAYER, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedAbsence(save(markedPlayer(UUID.randomUUID(), false, false)),
                PLAYER, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedAbsence(save(player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 0);
            name(out, 10, "equipment");
            name(out, 10, "offhand");
            markedItem(out, TOWER, true);
            out.writeByte(0);
        })), PLAYER, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedAbsence(save(player(PLAYER, DATA_VERSION - 1, SLOT)),
                PLAYER, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedAbsence(save(player(PLAYER, DATA_VERSION, SLOT, SLOT)),
                PLAYER, TOWER));
    }

    @Test
    void provesOnlyTheExactEmptyPickupDestinationInAUniqueActorSave() throws IOException {
        Path file = save(player(PLAYER, DATA_VERSION, SLOT + 1));
        assertTrue(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, SLOT, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, SLOT + 1, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, -1, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, 36, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(
                save(player(UUID.randomUUID(), DATA_VERSION, SLOT + 1)), PLAYER, SLOT, TOWER));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(
                save(player(PLAYER, DATA_VERSION, SLOT + 1, SLOT + 1)), PLAYER, SLOT, TOWER));
    }

    @Test
    void emptyPickupDestinationDoesNotAdmitASecondCopyInInventoryEquipmentOrEnderStorage() throws IOException {
        Path file = save(markedPlayer(UUID.randomUUID(), false, false));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, SLOT - 1, TOWER));

        file = save(player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 0);
            name(out, 10, "equipment");
            name(out, 10, "offhand");
            markedItem(out, TOWER, true);
            out.writeByte(0);
        }));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, SLOT, TOWER));

        file = save(player(PLAYER, DATA_VERSION, out -> {
            inventory(out, 0);
            name(out, 9, "EnderItems");
            out.writeByte(10);
            out.writeInt(1);
            slot(out, SLOT + 1);
            markedItem(out, TOWER, false);
        }));
        assertFalse(PaperAwardSaveWitness.matchesSavedEmptyDestination(file, PLAYER, SLOT, TOWER));
    }

    @Test
    void acceptsOnlyTheUniquePrimarySaveFile() throws IOException {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        byte[] bytes = player(PLAYER, DATA_VERSION, SLOT);
        Path actual = directory.resolve("copy.dat");
        Files.write(actual, bytes);
        assertTrue(PaperAwardSaveWitness.savedSlot(actual, PLAYER, SLOT).isEmpty());
        Path expected = directory.resolve(PLAYER + ".dat");
        Files.createLink(expected, actual);
        assertTrue(PaperAwardSaveWitness.savedSlot(expected, PLAYER, SLOT).isEmpty());
        Files.delete(expected);
        Files.createSymbolicLink(expected, actual);
        assertTrue(PaperAwardSaveWitness.savedSlot(expected, PLAYER, SLOT).isEmpty());
    }

    private Path save(byte[] data) throws IOException {
        Path file = directory.resolve(PLAYER + ".dat");
        return Files.write(file, data);
    }

    private static byte[] player(UUID player, int version, int... slots) throws IOException {
        return player(player, version, out -> {
            inventory(out, slots.length);
            for (int slot : slots) {
                slot(out, slot);
                fields(out, "marker");
                out.writeByte(0);
            }
        });
    }

    private static byte[] markedPlayer(UUID otherTower, boolean staged, boolean offhand) throws IOException {
        return player(PLAYER, DATA_VERSION, out -> {
            inventory(out, offhand ? 1 : 2);
            slot(out, SLOT);
            markedItem(out, TOWER, false);
            if (offhand) {
                name(out, 10, "equipment");
                name(out, 10, "offhand");
                markedItem(out, otherTower, staged);
                out.writeByte(0);
            } else {
                slot(out, SLOT + 1);
                markedItem(out, otherTower, staged);
            }
        });
    }

    private static byte[] player(UUID player, int version, Fields items) throws IOException {
        return compound(out -> {
            name(out, 3, "DataVersion");
            out.writeInt(version);
            name(out, 11, "UUID");
            out.writeInt(4);
            out.writeLong(player.getMostSignificantBits());
            out.writeLong(player.getLeastSignificantBits());
            name(out, 4, "WorldUUIDMost");
            out.writeLong(WORLD.getMostSignificantBits());
            name(out, 4, "WorldUUIDLeast");
            out.writeLong(WORLD.getLeastSignificantBits());
            items.write(out);
        });
    }

    private static void inventory(DataOutputStream out, int count) throws IOException {
        name(out, 9, "Inventory");
        out.writeByte(10);
        out.writeInt(count);
    }

    private static void slot(DataOutputStream out, int slot) throws IOException {
        name(out, 1, "Slot");
        out.writeByte(slot);
    }

    private static void markedItem(DataOutputStream out, UUID tower, boolean staged) throws IOException {
        itemType(out);
        name(out, 10, "minecraft:custom_data");
        name(out, 10, "PublicBukkitValues");
        name(out, 8, "infernolantern:item_tower");
        out.writeUTF(tower.toString());
        if (staged) {
            name(out, 8, "infernolantern:item_delivery");
            out.writeUTF(UUID.randomUUID().toString());
        }
        out.writeInt(0); // Persistent values, custom data, components, and item compound endings.
    }

    private static ResourceBytes expected(String component, int version) throws IOException {
        return new ResourceBytes(compound(out -> {
            name(out, 3, "DataVersion");
            out.writeInt(version);
            fields(out, component);
        }));
    }

    private static ResourceBytes storageBytes(int count) throws IOException {
        return new ResourceBytes(compound(out -> {
            name(out, 3, "DataVersion");
            out.writeInt(DATA_VERSION);
            storageFields(out, count);
        }));
    }

    private static void storageStack(DataOutputStream out, int count) throws IOException {
        storageFields(out, count);
        out.writeByte(0);
    }

    private static void storageFields(DataOutputStream out, int count) throws IOException {
        name(out, 8, "id");
        out.writeUTF("minecraft:iron_ingot");
        name(out, 3, "count");
        out.writeInt(count);
    }

    private static void fields(DataOutputStream out, String component) throws IOException {
        itemType(out);
        name(out, 8, "named");
        out.writeUTF(component);
        out.writeByte(0);
    }

    private static void itemType(DataOutputStream out) throws IOException {
        name(out, 8, "id");
        out.writeUTF("minecraft:lantern");
        name(out, 3, "count");
        out.writeInt(1);
        name(out, 10, "components");
    }

    private static byte[] compound(Fields fields) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            name(out, 10, "");
            fields.write(out);
            out.writeByte(0);
        }
        return buffer.toByteArray();
    }

    private static void name(DataOutputStream out, int type, String key) throws IOException {
        out.writeByte(type);
        out.writeUTF(key);
    }

    @FunctionalInterface
    private interface Fields {
        void write(DataOutputStream out) throws IOException;
    }
}
