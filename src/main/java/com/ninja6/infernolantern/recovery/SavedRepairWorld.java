package com.ninja6.infernolantern.recovery;

import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

import static com.ninja6.infernolantern.recovery.SavedNbt.*;

/** Independent retained-anchor artifacts for a repair on pinned Paper 26.3 build 249. */
public final class SavedRepairWorld {
    private static final int DATA_VERSION = 5023;
    private static final int SECTOR = 4096;
    private static final int MAX_NBT = 4 * 1024 * 1024;
    private static final int HEADER_SECTORS = 2;
    private static final Nbt TRUE = new Nbt(BYTE, (byte) 1);

    private SavedRepairWorld() {}

    public record Visual(Component component, long revision, UUID operation, ResourceBytes helmet) {
        public Visual {
            Objects.requireNonNull(component);
            Objects.requireNonNull(operation);
            Objects.requireNonNull(helmet);
        }
    }

    public record Target(Path dimension, Anchor anchor, Map<Cell, String> blocks, Visual visual,
                         UUID tower, Set<UUID> obsolete) {
        public Target {
            dimension = dimension.toAbsolutePath().normalize();
            Objects.requireNonNull(anchor);
            blocks = Map.copyOf(blocks);
            Objects.requireNonNull(tower);
            obsolete = Set.copyOf(obsolete);
            if (blocks.isEmpty() && visual == null && obsolete.isEmpty())
                throw new IllegalArgumentException("Empty saved repair anchor");
        }
    }

    /**
     * Digests of two checked chunk records. This partial scope says nothing about other
     * entities, storage or captures outside the anchor, or about current authorization.
     */
    public record Evidence(String terrainSha256, String entitiesSha256) {}

    public static Optional<String> capture(List<Target> targets, boolean sync) {
        if (targets.isEmpty()) return Optional.empty();
        var canonical = new StringBuilder("InfernoLantern/repair-anchor/v1\n");
        var ordered = targets.stream().sorted(java.util.Comparator
                .comparing((Target target) -> target.anchor().world())
                .thenComparingInt(target -> target.anchor().chunkX())
                .thenComparingInt(target -> target.anchor().chunkZ())).toList();
        Anchor previous = null;
        for (var target : ordered) {
            var at = target.anchor();
            if (at.equals(previous)) return Optional.empty();
            previous = at;
            var proof = observe(target, sync);
            if (proof.isEmpty()) return Optional.empty();
            canonical.append(at.world()).append(':').append(at.chunkX()).append(':').append(at.chunkZ()).append(':')
                    .append(proof.get().terrainSha256()).append(':').append(proof.get().entitiesSha256()).append('\n');
        }
        return Optional.of(digest(canonical.toString().getBytes(StandardCharsets.US_ASCII)));
    }

    public static Optional<Evidence> observe(Target target) { return observe(target, false); }

    private static Optional<Evidence> observe(Target target, boolean sync) {
        try {
            var anchor = target.anchor();
            var terrain = target.dimension().resolve("region").resolve(regionName(anchor));
            var entities = target.dimension().resolve("entities").resolve(regionName(anchor));
            byte[] firstTerrain = readRecord(terrain, anchor, sync);
            byte[] firstEntities = readRecord(entities, anchor, sync);
            if (!matchesTerrain(root(firstTerrain), target) || !matchesEntities(root(firstEntities), target)
                    || !Arrays.equals(firstTerrain, readRecord(terrain, anchor, false))
                    || !Arrays.equals(firstEntities, readRecord(entities, anchor, false))) return Optional.empty();
            return Optional.of(new Evidence(digest(firstTerrain), digest(firstEntities)));
        } catch (IOException | DataFormatException | RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static String regionName(Anchor anchor) {
        return "r." + (anchor.chunkX() >> 5) + "." + (anchor.chunkZ() >> 5) + ".mca";
    }

    private static byte[] readRecord(Path file, Anchor anchor, boolean sync) throws IOException {
        if (file.getNameCount() > 64) throw new IOException("Region path is too deep");
        try (var stream = Files.newDirectoryStream(file.getRoot())) {
            if (!(stream instanceof SecureDirectoryStream<Path> secure)) throw new IOException("Unsafe region path");
            return readRecord(secure, file, 0, anchor, sync);
        }
    }

    private static byte[] readRecord(SecureDirectoryStream<Path> directory, Path file, int depth, Anchor anchor, boolean sync)
            throws IOException {
        if (depth + 1 < file.getNameCount()) {
            try (var child = directory.newDirectoryStream(file.getName(depth), LinkOption.NOFOLLOW_LINKS)) {
                return readRecord(child, file, depth + 1, anchor, sync);
            }
        }
        Path leaf = file.getFileName();
        var view = directory.getFileAttributeView(leaf, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        var before = view.readAttributes();
        if (!before.isRegularFile() || before.fileKey() == null || !uniqueFile(file, before.fileKey()))
            throw new IOException("Unsafe region file");
        var options = sync ? Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                : Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try (var channel = directory.newByteChannel(leaf, options)) {
            long size = channel.size();
            if (size != before.size() || size % SECTOR != 0 || size < (long) HEADER_SECTORS * SECTOR)
                throw new IOException("Unsupported region size");
            var headers = read(channel, SECTOR * HEADER_SECTORS);
            int wanted = ((anchor.chunkZ() & 31) * 32 + (anchor.chunkX() & 31)) * Integer.BYTES;
            int location = headers.getInt(wanted);
            validateLocations(headers, size / SECTOR);
            int sectors = location & 255;
            if (sectors == 0) throw new IOException("The requested chunk is not saved");
            channel.position((long) (location >>> 8) * SECTOR);
            int length = read(channel, Integer.BYTES).getInt();
            if (length < 2 || length > sectors * SECTOR - Integer.BYTES)
                throw new IOException("Invalid region record size");
            byte[] record = read(channel, length).array();
            if (sync) {
                force(channel);
                try (var parent = directory.newByteChannel(Path.of("."), Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                    force(parent);
                }
            }
            var after = view.readAttributes();
            if (!Objects.equals(before.fileKey(), after.fileKey()) || size != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime()) || !uniqueFile(file, after.fileKey()))
                throw new IOException("Region file changed while reading");
            return record;
        }
    }

    private static void force(SeekableByteChannel channel) throws IOException {
        if (!(channel instanceof FileChannel file)) throw new IOException("Region sync unavailable");
        file.force(true);
    }

    private static boolean uniqueFile(Path path, Object key) throws IOException {
        var named = Files.readAttributes(path, "unix:fileKey,nlink", LinkOption.NOFOLLOW_LINKS);
        return key.equals(named.get("fileKey")) && Integer.valueOf(1).equals(named.get("nlink"));
    }

    private static void validateLocations(ByteBuffer header, long size) throws IOException {
        var occupied = new BitSet();
        for (int at = 0; at < SECTOR; at += Integer.BYTES) {
            int location = header.getInt(at);
            if (location == 0) continue;
            int first = location >>> 8;
            int count = location & 255;
            int used = occupied.nextSetBit(first);
            if (first < HEADER_SECTORS || count == 0 || first + count > size || used >= 0 && used < first + count)
                throw new IOException("Invalid or overlapping region locations");
            occupied.set(first, first + count);
        }
    }

    private static ByteBuffer read(SeekableByteChannel channel, int size) throws IOException {
        var bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) {
            if (channel.read(bytes) <= 0) throw new IOException("Short region record");
        }
        return bytes.flip();
    }

    private static Map<String, Nbt> root(byte[] compressed) throws IOException, DataFormatException {
        // The pinned server uses internal zlib records. External chunks and other codecs remain unknown.
        if (compressed[0] != 2) throw new IOException("Unsupported region compression");
        var inflater = new Inflater();
        try (var output = new ByteArrayOutputStream()) {
            inflater.setInput(compressed, 1, compressed.length - 1);
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0 && !inflater.finished() || output.size() + count > MAX_NBT)
                    throw new IOException("Incomplete or oversized region record");
                output.write(buffer, 0, count);
            }
            if (inflater.getRemaining() != 0) throw new IOException("Extra compressed region bytes");
            return SavedNbt.readRoot(output.toByteArray()).compound();
        } finally {
            inflater.end();
        }
    }

    private static boolean matchesTerrain(Map<String, Nbt> root, Target target) {
        var anchor = target.anchor();
        if (!version(root) || !new Nbt(INT, anchor.chunkX()).equals(root.get("xPos"))
                || !new Nbt(INT, anchor.chunkZ()).equals(root.get("zPos"))
                || !new Nbt(STRING, "minecraft:full").equals(root.get("Status"))) return false;
        var sections = list(root.get("sections"), COMPOUND);
        if (sections == null) return false;
        var byY = new HashMap<Integer, Map<String, Nbt>>();
        for (Nbt section : sections.entries()) {
            var fields = section.compound();
            Nbt height = fields.get("Y");
            if (height == null || height.type() != BYTE
                    || byY.putIfAbsent((int) (Byte) height.value(), fields) != null) return false;
        }
        for (var entry : target.blocks().entrySet()) {
            Cell at = entry.getKey();
            if (!anchor.world().equals(at.world()) || at.x() >> 4 != anchor.chunkX() || at.z() >> 4 != anchor.chunkZ()
                    || !canonicalState(entry.getValue()).equals(blockAt(byY.get(at.y() >> 4), at))) return false;
        }
        return true;
    }

    private static String blockAt(Map<String, Nbt> section, Cell at) {
        if (section == null) return null;
        Nbt states = section.get("block_states");
        if (states == null || states.type() != COMPOUND) return null;
        var palette = list(states.compound().get("palette"), STRING);
        if (palette == null || palette.entries().isEmpty() || palette.entries().size() > 4096) return null;
        Nbt data = states.compound().get("data");
        if (palette.entries().size() == 1) {
            return data == null ? canonicalState((String) palette.entries().getFirst().value()) : null;
        }
        if (data == null || data.type() != LONGS) return null;
        int bits = Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(palette.entries().size() - 1));
        int perLong = Long.SIZE / bits;
        int index = (at.y() & 15) * 256 + (at.z() & 15) * 16 + (at.x() & 15);
        var packed = ((ByteBuffer) data.value()).asReadOnlyBuffer();
        if (packed.remaining() != Math.ceilDiv(4096, perLong) * Long.BYTES) return null;
        long value = packed.getLong(index / perLong * Long.BYTES);
        int paletteIndex = (int) ((value >>> (index % perLong * bits)) & ((1L << bits) - 1));
        return paletteIndex < palette.entries().size() ? canonicalState((String) palette.entries().get(paletteIndex).value()) : null;
    }

    private static String canonicalState(String value) {
        int start = value.indexOf('[');
        if (start < 0 || !value.endsWith("]")) return value;
        var properties = value.substring(start + 1, value.length() - 1).split(",");
        Arrays.sort(properties);
        return value.substring(0, start + 1) + String.join(",", properties) + "]";
    }

    private static boolean matchesEntities(Map<String, Nbt> root, Target target) {
        var anchor = target.anchor();
        if (!version(root) || !new Nbt(INTS, ByteBuffer.allocate(8)
                .putInt(anchor.chunkX()).putInt(anchor.chunkZ()).flip()).equals(root.get("Position"))) return false;
        var entries = list(root.get("Entities"), COMPOUND);
        if (entries == null) return false;
        var expected = target.visual();
        var visual = expected == null ? null : expected.component();
        if (visual != null && (!anchor.world().equals(visual.world()) || visual.x() >> 4 != anchor.chunkX()
                || visual.z() >> 4 != anchor.chunkZ())) return false;
        Nbt id = visual == null ? null : uuid(visual.entity());
        Set<Nbt> obsolete = target.obsolete().stream().map(SavedRepairWorld::uuid)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Nbt expectedTower = new Nbt(STRING, target.tower().toString());
        boolean found = false;
        for (Nbt entry : entries.entries()) {
            var fields = entry.compound();
            if (id == null || !id.equals(fields.get("UUID"))) {
                if (containsCustody(entry, obsolete, expectedTower)) return false;
                continue;
            }
            var tags = fields.get("BukkitValues");
            if (found || obsolete.contains(id) || tags == null || tags.type() != COMPOUND
                    || !expectedTower.equals(tags.compound().get("infernolantern:structure_tower"))
                    || !new Nbt(STRING, visual.entityType()).equals(fields.get("id"))
                    || !new Nbt(LONG, expected.revision()).equals(tags.compound().get("infernolantern:structure_revision"))
                    || !new Nbt(STRING, expected.operation().toString()).equals(tags.compound().get("infernolantern:structure_operation"))
                    || !new Nbt(LONG, anchor.world().getMostSignificantBits()).equals(fields.get("WorldUUIDMost"))
                    || !new Nbt(LONG, anchor.world().getLeastSignificantBits()).equals(fields.get("WorldUUIDLeast"))
                    || !TRUE.equals(fields.get("Marker")) || !TRUE.equals(fields.get("Invisible"))
                    || !TRUE.equals(fields.get("Invulnerable")) || !TRUE.equals(fields.get("NoGravity"))
                    || !matchesPosition(fields.get("Pos"), visual) || !matchesHelmet(fields.get("equipment"), expected.helmet())
                    || containsCustody(fields.get("Passengers"), obsolete, expectedTower)) return false;
            found = true;
        }
        return visual == null || found;
    }

    private static boolean containsCustody(Nbt entry, Set<Nbt> obsolete, Nbt tower) {
        if (entry == null) return false;
        if (entry.type() == COMPOUND) {
            var fields = entry.compound();
            return fields.containsKey("UUID") && obsolete.contains(fields.get("UUID"))
                    || tower.equals(fields.get("infernolantern:structure_tower"))
                    || tower.equals(fields.get("infernolantern:item_tower"))
                    || fields.values().stream().anyMatch(child -> containsCustody(child, obsolete, tower));
        }
        return entry.value() instanceof NbtList list
                && list.entries().stream().anyMatch(child -> containsCustody(child, obsolete, tower));
    }

    private static boolean matchesHelmet(Nbt equipment, ResourceBytes expected) {
        if (equipment == null || equipment.type() != COMPOUND || expected.size() == 0) return false;
        var saved = equipment.compound().get("head");
        if (saved == null || saved.type() != COMPOUND) return false;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(expected.copy()))) {
            byte[] bytes = gzip.readNBytes(MAX_NBT + 1);
            if (bytes.length > MAX_NBT) return false;
            var fields = new HashMap<>(SavedNbt.readRoot(bytes).compound());
            return new Nbt(INT, DATA_VERSION).equals(fields.remove("DataVersion"))
                    && fields.equals(saved.compound());
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static boolean matchesPosition(Nbt pos, Component visual) {
        var coordinates = list(pos, DOUBLE);
        if (coordinates == null || coordinates.entries().size() != 3) return false;
        return coordinate(coordinates, 0) == visual.x() + .5
                && coordinate(coordinates, 1) == visual.y() && coordinate(coordinates, 2) == visual.z() + .5;
    }

    private static double coordinate(NbtList coordinates, int index) {
        return Double.longBitsToDouble((Long) coordinates.entries().get(index).value());
    }

    private static boolean version(Map<String, Nbt> fields) {
        return new Nbt(INT, DATA_VERSION).equals(fields.get("DataVersion"));
    }

    private static NbtList list(Nbt tag, int type) {
        return tag != null && tag.value() instanceof NbtList entries && entries.type() == type ? entries : null;
    }

    private static Nbt uuid(UUID id) {
        return new Nbt(INTS, ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).flip());
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
