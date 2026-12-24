package com.ninja6.infernolantern.recovery;

import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static com.ninja6.infernolantern.recovery.SavedNbt.*;
import static org.junit.jupiter.api.Assertions.*;

class SavedRepairWorldTest {
    private static final UUID WORLD = UUID.randomUUID(), TOWER = UUID.randomUUID(), VISUAL = UUID.randomUUID(),
            OPERATION = UUID.randomUUID();
    private static final Anchor ANCHOR = new Anchor(WORLD, -1, 0);
    private static final Cell BASE = new Cell(WORLD, -12, 70, 4);
    private static final Component STAND = new Component("visual.0", ComponentKind.ENTITY, WORLD, -12, 70, 4,
            null, null, VISUAL, "minecraft:armor_stand");
    private static final int SECTOR = 4096;
    private static final Nbt HELMET = compound(Map.of("id", new Nbt(STRING, "minecraft:iron_nugget"),
            "count", new Nbt(INT, 1)));

    @TempDir Path dimension;

    @Test
    void rechecksExactTerrainAndOwnedEntityInOnePinnedRegionRecord() throws Exception {
        var target = new SavedRepairWorld.Target(dimension, ANCHOR, Map.of(BASE, "minecraft:iron_block"),
                new SavedRepairWorld.Visual(STAND, 2, OPERATION, helmetBytes()), TOWER, Set.of());
        write("region", terrain(-1, "minecraft:iron_block"), false, 2);
        write("entities", entities(2, false, HELMET), false, 2);
        var matched = SavedRepairWorld.observe(target).orElseThrow();
        assertEquals(matched, SavedRepairWorld.observe(target).orElseThrow());
        var passive = SavedRepairWorld.capture(List.of(target), true).orElseThrow();
        assertEquals(passive, SavedRepairWorld.capture(List.of(target), false).orElseThrow());
        assertTrue(SavedRepairWorld.capture(List.of(target, target), false).isEmpty());

        write("region", terrain(-1, "minecraft:gold_block"), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        assertTrue(SavedRepairWorld.capture(List.of(target), true).isEmpty());
        write("region", terrain(0, "minecraft:iron_block"), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("region", terrain(-1, "minecraft:iron_block"), false, 2);

        write("entities", entities(3, false, HELMET), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("entities", entities(2, true, HELMET), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("entities", entities(2, false, HELMET), true, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("entities", entities(2, false, HELMET), false, 130);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("entities", entities(2, false, compound(Map.of("id", new Nbt(STRING, "minecraft:gold_nugget"),
                "count", new Nbt(INT, 1)))), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
    }

    private static Nbt terrain(int chunkX, String material) {
        int index = (BASE.y() & 15) * 256 + (BASE.z() & 15) * 16 + (BASE.x() & 15);
        var data = ByteBuffer.allocate(256 * Long.BYTES);
        data.putLong(index / 16 * Long.BYTES, 1L << (index % 16 * 4));
        var states = "minecraft:air".equals(material) ? compound(Map.of("palette",
                list(STRING, List.of(new Nbt(STRING, "minecraft:air"))))) : compound(Map.of("palette", list(STRING, List.of(new Nbt(STRING, "minecraft:air"),
                new Nbt(STRING, material))), "data", new Nbt(LONGS, data)));
        var section = compound(Map.of("Y", new Nbt(BYTE, (byte) 4), "block_states", states));
        return compound(Map.of("xPos", new Nbt(INT, chunkX), "zPos", new Nbt(INT, 0), "DataVersion", new Nbt(INT, 5023),
                "Status", new Nbt(STRING, "minecraft:full"), "sections", list(COMPOUND, List.of(section))));
    }

    private static Nbt entities(long revision, boolean duplicate, Nbt helmet) {
        var tags = compound(Map.of("infernolantern:structure_tower", new Nbt(STRING, TOWER.toString()),
                "infernolantern:structure_revision", new Nbt(LONG, revision),
                "infernolantern:structure_operation", new Nbt(STRING, OPERATION.toString())));
        var entity = compound(Map.ofEntries(Map.entry("UUID", new Nbt(INTS,
                        ByteBuffer.allocate(16).putLong(VISUAL.getMostSignificantBits()).putLong(VISUAL.getLeastSignificantBits()).flip())),
                Map.entry("id", new Nbt(STRING, "minecraft:armor_stand")), Map.entry("BukkitValues", tags),
                Map.entry("WorldUUIDMost", new Nbt(LONG, WORLD.getMostSignificantBits())),
                Map.entry("WorldUUIDLeast", new Nbt(LONG, WORLD.getLeastSignificantBits())),
                Map.entry("Marker", new Nbt(BYTE, (byte) 1)), Map.entry("Invisible", new Nbt(BYTE, (byte) 1)),
                Map.entry("Invulnerable", new Nbt(BYTE, (byte) 1)), Map.entry("NoGravity", new Nbt(BYTE, (byte) 1)),
                Map.entry("equipment", compound(Map.of("head", helmet))),
                Map.entry("Pos", list(DOUBLE, List.of(coordinate(-11.5), coordinate(70), coordinate(4.5))))));
        return entityChunk(duplicate ? List.of(entity, entity) : List.of(entity));
    }

    @Test
    void historicalAnchorRequiresRestoredTerrainAndAbsenceOfObsoleteEntity() throws Exception {
        var target = new SavedRepairWorld.Target(dimension, ANCHOR, Map.of(BASE, "minecraft:air"), null,
                TOWER, Set.of(VISUAL));
        write("region", terrain(-1, "minecraft:air"), false, 2);
        var otherEntity = compound(Map.of("UUID", new Nbt(INTS, ByteBuffer.allocate(16)), "id", new Nbt(STRING, "minecraft:pig")));
        write("entities", entityChunk(List.of(otherEntity)), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isPresent());
        write("entities", entities(2, false, HELMET), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
        write("entities", entityChunk(List.of(otherEntity)), false, 2);
        write("region", terrain(-1, "minecraft:iron_block"), false, 2);
        assertTrue(SavedRepairWorld.observe(target).isEmpty());
    }

    private static Nbt entityChunk(List<Nbt> entities) {
        return compound(Map.of("DataVersion", new Nbt(INT, 5023),
                "Position", new Nbt(INTS, ByteBuffer.allocate(8).putInt(-1).putInt(0).flip()),
                "Entities", list(COMPOUND, entities)));
    }

    private static ResourceBytes helmetBytes() throws Exception {
        var fields = new java.util.HashMap<>(HELMET.compound());
        fields.put("DataVersion", new Nbt(INT, 5023));
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new GZIPOutputStream(bytes))) {
            output.writeByte(COMPOUND);
            output.writeUTF("");
            compound(fields).write(output);
        }
        return new ResourceBytes(bytes.toByteArray());
    }

    private static Nbt coordinate(double value) {
        return new Nbt(DOUBLE, Double.doubleToLongBits(value));
    }

    private static Nbt compound(Map<String, Nbt> fields) {
        return new Nbt(COMPOUND, fields);
    }

    private static Nbt list(int type, List<Nbt> entries) {
        return new Nbt(LIST, new NbtList(type, entries));
    }

    private void write(String folder, Nbt root, boolean overlap, int codec) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var stream = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            stream.writeByte(COMPOUND);
            stream.writeUTF("");
            root.write(stream);
        }
        var region = ByteBuffer.allocate(SECTOR * 3);
        region.putInt(31 * Integer.BYTES, 0x201);
        if (overlap) region.putInt(0, 0x201);
        region.position(SECTOR * 2).putInt(bytes.size() + 1).put((byte) codec).put(bytes.toByteArray());
        Files.write(Files.createDirectories(dimension.resolve(folder)).resolve("r.-1.0.mca"), region.array());
    }
}
