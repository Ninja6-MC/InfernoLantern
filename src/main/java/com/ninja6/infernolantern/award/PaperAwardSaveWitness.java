package com.ninja6.infernolantern.award;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import io.papermc.paper.ServerBuildInfo;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;

/** Independent player slot evidence for the pinned Paper 26.3 build 249 storage layout. */
public final class PaperAwardSaveWitness {
    private static final int DATA_VERSION = 5023;
    private static final int MAX_COMPRESSED = 1024 * 1024;
    private static final int MAX_NBT = 4 * 1024 * 1024;
    private static final int MAX_TAGS = 65_536;
    private static final int MAX_DEPTH = 64;
    private static final int END = 0, BYTE = 1, SHORT = 2, INT = 3, LONG = 4, FLOAT = 5, DOUBLE = 6,
            BYTES = 7, STRING = 8, LIST = 9, COMPOUND = 10, INTS = 11, LONGS = 12;
    private static final byte[] GZIP_HEADER = HexFormat.of().parseHex("1f8b08000000000000ff");
    private static final Path OVERWORLD = Path.of("dimensions", "minecraft", "overworld");

    private final Server server;
    private final OverrideSessions sessions;
    private final Executor owner;
    private final Executor io;
    private final PaperAwardSaveFence fence;

    private record Attempt(Player player, OverrideSessions.Session session, UUID world, Path file, CommitPermit fencePermit) {}
    private record Checkpoint(UUID world, Nbt item, String sha256) {}
    private record Observation(UUID world, byte[] serializedItem, String sha256) {}

    public record SlotCheckpoint(UUID world, String sha256) {}

    public PaperAwardSaveWitness(Server server, OverrideSessions sessions, Executor owner, Executor io,
                                 PaperAwardSaveFence fence) {
        this.server = Objects.requireNonNull(server);
        this.sessions = Objects.requireNonNull(sessions);
        this.owner = Objects.requireNonNull(owner);
        this.io = Objects.requireNonNull(io);
        this.fence = Objects.requireNonNull(fence);
    }

    /**
     * Request Paper's normal save on the owner, then independently read and sync the exact artifact off-owner.
     * A successful acknowledgment releases only this exact delivery's fence.
     */
    public CompletableFuture<Boolean> acknowledge(CampaignAwards awards, CampaignDelivery.AwaitingSave expected) {
        CampaignDelivery delivery = expected.delivery();
        return CompletableFuture.completedFuture(delivery).thenApplyAsync(this::save, owner)
                .thenCompose(attempt -> {
                    if (attempt == null) return CompletableFuture.completedFuture(false);
                    return CompletableFuture.completedFuture(attempt)
                            .thenApplyAsync(value -> observe(value, delivery), io)
                            .thenComposeAsync(saved -> acknowledge(awards, expected, attempt, saved), owner)
                            .whenCompleteAsync((result, failure) -> fence.finishSaveWitness(delivery, attempt.fencePermit(), failure == null && Boolean.TRUE.equals(result)), owner);
                });
    }

    private Attempt save(CampaignDelivery delivery) {
        requireOwner(server);
        Path file = playerDataFile(server, delivery.recipient()).orElse(null);
        Player player = server.getPlayer(delivery.recipient());
        if (file == null || player == null || !exactLiveSlot(player, delivery)) return null;
        var session = sessions.capture(player);
        if (session == null || !delivery.session().equals(session.id())) return null;
        CommitPermit permit = fence.armSaveWitness(player, delivery);
        if (permit == null) return null;
        try {
            UUID world = player.getWorld().getUID();
            player.saveData();
            return new Attempt(player, session, world, file, permit);
        } catch (RuntimeException failure) {
            fence.finishSaveWitness(delivery, permit, false);
            throw failure;
        }
    }

    private CompletableFuture<Boolean> acknowledge(CampaignAwards awards, CampaignDelivery.AwaitingSave expected,
                                                    Attempt attempt, Observation saved) {
        requireOwner(server);
        var delivery = expected.delivery();
        var player = attempt.player();
        if (saved == null || !attempt.world().equals(saved.world()) || !player.isConnected()
                || !attempt.world().equals(player.getWorld().getUID())
                || !attempt.session().id().equals(sessions.currentSession(player))
                || !exactLiveSlot(player, delivery)) {
            return CompletableFuture.completedFuture(false);
        }
        var canonical = new ResourceBytes(ItemStack.deserializeBytes(saved.serializedItem()).serializeAsBytes());
        if (!canonical.equals(delivery.active())) return CompletableFuture.completedFuture(false);
        var evidence = new CampaignDelivery.SaveEvidence(expected, Coverage.MATCHED_COMPLETE, saved.sha256(),
                delivery.recipient(), delivery.slot(), canonical);
        return awards.acknowledgeSaved(evidence, CommitPermit.allOf(attempt.session().connectionPermit(), attempt.fencePermit()))
                .thenApply(progress -> true);
    }

    private static Observation observe(Attempt attempt, CampaignDelivery delivery) {
        Checkpoint saved = observe(attempt.file(), delivery.recipient(), delivery.slot(), true);
        return saved != null && matches(saved, delivery.active())
                ? new Observation(saved.world(), serialize(saved.item()), saved.sha256()) : null;
    }

    /** Fixed primary-player data path on the supported build. Obtain it on the owner before offline inspection. */
    public static Optional<Path> playerDataFile(Server server, UUID player) {
        requireOwner(server);
        var build = ServerBuildInfo.buildInfo();
        if (!ServerBuildInfo.BRAND_PAPER_ID.equals(build.brandId()) || !"26.3".equals(build.minecraftVersionId())
                || build.buildNumber().orElse(-1) != 249) return Optional.empty();
        var world = server.getWorld(NamespacedKey.minecraft("overworld"));
        if (world == null) return Optional.empty();
        Path dimension = world.getWorldPath().toAbsolutePath().normalize();
        if (!dimension.endsWith(OVERWORLD) || dimension.getNameCount() <= OVERWORLD.getNameCount())
            return Optional.empty();
        Path level = dimension.subpath(0, dimension.getNameCount() - OVERWORLD.getNameCount());
        return Optional.of(dimension.getRoot().resolve(level).resolve("players/data").resolve(player + ".dat"));
    }

    /** Derive a Paper serialization envelope from a stopped player's exact selected slot. */
    public static Optional<ResourceBytes> savedSlot(Path file, UUID player, int slot) {
        Checkpoint saved = observe(file, player, slot, false);
        if (saved == null) return Optional.empty();
        byte[] serialized = serialize(saved.item());
        return serialized.length > MAX_COMPRESSED ? Optional.empty() : Optional.of(new ResourceBytes(serialized));
    }

    /** Compare exact NBT types and values independently of the order of compound fields. */
    public static boolean matchesSavedSlot(Path file, UUID player, int slot, ResourceBytes expected) {
        Checkpoint saved = observe(file, player, slot, false);
        return saved != null && matches(saved, expected);
    }

    /** Sync an exact, unique marked-item source with its enclosing player-save fingerprint. */
    public static Optional<SlotCheckpoint> syncPortablePlacementSlot(Path file, UUID player, int slot,
            ResourceBytes expected) {
        return matchStorageSlot(observe(file, player, slot, true), expected);
    }

    static Optional<SlotCheckpoint> syncAwardRecoverySlot(Path file, CampaignDelivery delivery, ResourceBytes bytes) {
        boolean empty = bytes.size() == 0;
        var saved = observe(file, delivery.recipient(), delivery.slot(), true, !empty, empty ? delivery.tower() : null);
        return matchStorageSlot(saved, bytes);
    }

    /** Sync and prove a counted storage slot. Zero expected bytes require an absent slot in a valid save. */
    public static Optional<SlotCheckpoint> syncStorageSlot(Path file, UUID player, int slot, ResourceBytes expected) {
        return matchStorageSlot(observe(file, player, slot, true, false, null), expected);
    }

    /** Inspect a stopped player's remainder and lantern absence in one read, without syncing the save. */
    public static Optional<SlotCheckpoint> inspectRepairRemainder(Path file, UUID player, int slot,
                                                                  ResourceBytes remainder, UUID tower) {
        return matchStorageSlot(observe(file, player, slot, false, false, Objects.requireNonNull(tower)), remainder);
    }

    private static Optional<SlotCheckpoint> matchStorageSlot(Checkpoint saved, ResourceBytes expected) {
        if (saved == null || (expected.size() == 0 ? saved.item() != null : !matches(saved, expected))) {
            return Optional.empty();
        }
        return Optional.of(new SlotCheckpoint(saved.world(), saved.sha256()));
    }

    /** Prove that the stopped placer no longer carries any copy of the placed lantern. */
    public static boolean matchesSavedAbsence(Path file, UUID player, UUID tower) {
        return matchesSavedAbsence(file, player, tower, -1);
    }

    /** Prove the interrupted pickup's exact destination is empty and no copy is in the player's save. */
    public static boolean matchesSavedEmptyDestination(Path file, UUID player, int slot, UUID tower) {
        return slot >= 0 && slot < 36 && matchesSavedAbsence(file, player, tower, slot);
    }

    private static boolean matchesSavedAbsence(Path file, UUID player, UUID tower, int emptySlot) {
        byte[] bytes = readPlayerSave(file, player, false);
        if (bytes == null) return false;
        try {
            Nbt saved = readRoot(bytes);
            Map<String, Nbt> root = saved.compound();
            var items = inventory(root);
            if (!validPlayer(root, player) || items == null || containsTower(saved, tower)) return false;
            return emptySlot < 0 || items.entries().stream().noneMatch(stack -> slotIndex(stack.compound()) == emptySlot);
        } catch (IOException | DataFormatException unavailable) {
            return false;
        }
    }

    private static boolean matches(Checkpoint saved, ResourceBytes expected) {
        try {
            return saved.item() != null && saved.item().equals(readRoot(expected.copy()));
        } catch (IOException | DataFormatException unavailable) {
            return false;
        }
    }

    private static boolean exactLiveSlot(Player player, CampaignDelivery delivery) {
        ItemStack item = player.getInventory().getItem(delivery.slot());
        return item != null && !item.isEmpty() && Arrays.equals(item.serializeAsBytes(), delivery.active().copy());
    }

    private static void requireOwner(Server server) {
        if (!server.isPrimaryThread()) throw new IllegalStateException("Paper owner thread required");
    }

    private static Checkpoint observe(Path file, UUID player, int slot, boolean sync) {
        return observe(file, player, slot, sync, true, null);
    }

    private static Checkpoint observe(Path file, UUID player, int slot, boolean sync, boolean lantern, UUID absentTower) {
        if (slot < 0 || slot >= 36) return null;
        byte[] saved = readPlayerSave(file, player, sync);
        if (saved == null) return null;
        try {
            return checkpoint(saved, player, slot, lantern, absentTower);
        } catch (IOException | DataFormatException unavailable) {
            return null;
        }
    }

    private static byte[] readPlayerSave(Path file, UUID player, boolean sync) {
        if (!Path.of(player + ".dat").equals(file.getFileName())) return null;
        try {
            Path absolute = file.toAbsolutePath().normalize();
            try (var opened = Files.newDirectoryStream(absolute.getRoot())) {
                if (!(opened instanceof SecureDirectoryStream<Path> secure)) return null;
                return readStable(secure, absolute, 0, sync);
            }
        } catch (IOException | UnsupportedOperationException unavailable) {
            return null;
        }
    }

    private static byte[] readStable(SecureDirectoryStream<Path> directory, Path file, int depth, boolean sync)
            throws IOException {
        if (depth + 1 < file.getNameCount()) {
            try (var child = directory.newDirectoryStream(file.getName(depth), LinkOption.NOFOLLOW_LINKS)) {
                return readStable(child, file, depth + 1, sync);
            }
        }
        Path leaf = file.getFileName();
        var view = directory.getFileAttributeView(leaf, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes before = view.readAttributes();
        if (!before.isRegularFile() || before.fileKey() == null || before.size() > MAX_COMPRESSED
                || !uniqueNamedFile(file, before)) throw new IOException("Player save file unavailable");
        var options = sync ? Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                : Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        byte[] bytes;
        try (var channel = directory.newByteChannel(leaf, options); var input = Channels.newInputStream(channel)) {
            bytes = input.readNBytes(MAX_COMPRESSED + 1);
            if (sync) force(channel);
        }
        if (sync) {
            try (var channel = directory.newByteChannel(Path.of("."), Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                force(channel);
            }
        }
        BasicFileAttributes after = view.readAttributes();
        if (!after.isRegularFile() || !before.fileKey().equals(after.fileKey()) || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || before.size() != bytes.length || after.size() != bytes.length || !uniqueNamedFile(file, after)) {
            throw new IOException("Player save file changed");
        }
        return bytes;
    }

    private static boolean uniqueNamedFile(Path file, BasicFileAttributes opened) throws IOException {
        Map<String, Object> named = Files.readAttributes(file, "unix:fileKey,nlink", LinkOption.NOFOLLOW_LINKS);
        return opened.fileKey().equals(named.get("fileKey")) && Integer.valueOf(1).equals(named.get("nlink"));
    }

    private static void force(SeekableByteChannel channel) throws IOException {
        if (!(channel instanceof FileChannel file)) throw new IOException("Cannot sync player save");
        file.force(true);
    }

    private static Checkpoint checkpoint(byte[] bytes, UUID player, int slot, boolean lantern, UUID absentTower)
            throws IOException, DataFormatException {
        Nbt saved = readRoot(bytes);
        if (absentTower != null && containsTower(saved, absentTower)) return null;
        Map<String, Nbt> root = saved.compound();
        if (!validPlayer(root, player)) return null;
        var items = inventory(root);
        if (items == null || !lantern && items.entries().stream().anyMatch(stack -> slotIndex(stack.compound()) >= 36)) {
            return null;
        }
        UUID world = new UUID((Long) root.get("WorldUUIDMost").value(), (Long) root.get("WorldUUIDLeast").value());
        for (Nbt stack : items.entries()) {
            var selected = stack.compound();
            if (slotIndex(selected) != slot) continue;
            var item = new LinkedHashMap<>(selected);
            item.remove("Slot");
            if (!validStack(item, lantern) || lantern && duplicateTower(root, items, selected)) return null;
            item.put("DataVersion", new Nbt(INT, DATA_VERSION));
            return new Checkpoint(world, new Nbt(COMPOUND, item), sha256(bytes));
        }
        return lantern ? null : new Checkpoint(world, null, sha256(bytes));
    }

    private static boolean validPlayer(Map<String, Nbt> root, UUID player) {
        var most = root.get("WorldUUIDMost");
        var least = root.get("WorldUUIDLeast");
        return new Nbt(INT, DATA_VERSION).equals(root.get("DataVersion")) && player.equals(playerId(root))
                && most != null && most.type() == LONG && least != null && least.type() == LONG;
    }

    private static NbtList inventory(Map<String, Nbt> root) {
        var inventory = root.get("Inventory");
        if (inventory == null || !(inventory.value() instanceof NbtList items) || items.entries().size() > 41
                || items.type() != COMPOUND && (items.type() != END || !items.entries().isEmpty())) return null;
        var seen = new BitSet(256);
        for (Nbt stack : items.entries()) {
            int position = slotIndex(stack.compound());
            if (position < 0 || seen.get(position)) return null;
            seen.set(position);
        }
        return items;
    }

    private static int slotIndex(Map<String, Nbt> fields) {
        Nbt index = fields.get("Slot");
        return index != null && index.type() == BYTE ? Byte.toUnsignedInt((Byte) index.value()) : -1;
    }

    private static boolean duplicateTower(Map<String, Nbt> player, NbtList inventory, Map<String, Nbt> selected) {
        UUID tower = towerMarker(selected);
        if (tower == null) return false;
        for (Nbt stack : inventory.entries()) {
            if (stack.compound() != selected && containsTower(stack, tower)) return true;
        }
        // The pinned player save stores equipment (including offhand) and ender storage separately.
        return containsTower(player.get("equipment"), tower) || containsTower(player.get("EnderItems"), tower);
    }

    private static boolean containsTower(Nbt tag, UUID tower) {
        if (tag == null) return false;
        if (tag.type() == COMPOUND) {
            Map<String, Nbt> fields = tag.compound();
            if (tower.equals(towerMarker(fields))) return true;
            for (Nbt child : fields.values()) {
                if (containsTower(child, tower)) return true;
            }
        } else if (tag.value() instanceof NbtList list) {
            for (Nbt child : list.entries()) {
                if (containsTower(child, tower)) return true;
            }
        }
        return false;
    }

    private static UUID towerMarker(Map<String, Nbt> stack) {
        Nbt components = stack.get("components");
        Nbt custom = child(components, "minecraft:custom_data");
        Nbt persistent = child(custom, "PublicBukkitValues");
        Nbt marker = child(persistent, "infernolantern:item_tower");
        if (marker == null || marker.type() != STRING) return null;
        try {
            return UUID.fromString((String) marker.value());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static Nbt child(Nbt tag, String key) {
        return tag != null && tag.type() == COMPOUND ? tag.compound().get(key) : null;
    }

    private static boolean validStack(Map<String, Nbt> item, boolean lantern) {
        var id = item.get("id");
        var count = item.get("count");
        var components = item.get("components");
        return id != null && id.type() == STRING && count != null && count.type() == INT
                && (lantern ? (Integer) count.value() == 1 : (Integer) count.value() > 0)
                && item.size() == (components == null ? 2 : 3)
                && (components == null || components.type() == COMPOUND);
    }

    private static UUID playerId(Map<String, Nbt> root) {
        var player = root.get("UUID");
        if (player == null || player.type() != INTS || ((ByteBuffer) player.value()).remaining() != 16) return null;
        var data = ((ByteBuffer) player.value()).asReadOnlyBuffer();
        return new UUID(data.getLong(), data.getLong());
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] inflate(byte[] input) throws IOException, DataFormatException {
        int dataSize = input.length - GZIP_HEADER.length - 8;
        if (input.length > MAX_COMPRESSED || dataSize <= 0
                || !Arrays.equals(input, 0, GZIP_HEADER.length, GZIP_HEADER, 0, GZIP_HEADER.length)) {
            throw new IOException("Unexpected player save compression");
        }
        var inflater = new Inflater(true);
        try (var output = new ByteArrayOutputStream()) {
            inflater.setInput(input, GZIP_HEADER.length, dataSize);
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0 && !inflater.finished() || output.size() + count > MAX_NBT)
                    throw new IOException("Incomplete or oversized player save");
                output.write(buffer, 0, count);
            }
            if (inflater.getBytesRead() != dataSize) throw new IOException("Extra compressed player data");
            byte[] bytes = output.toByteArray();
            var crc = new CRC32();
            crc.update(bytes);
            var trailer = ByteBuffer.wrap(input, input.length - 8, 8).order(ByteOrder.LITTLE_ENDIAN);
            if (trailer.getInt() != (int) crc.getValue() || trailer.getInt() != bytes.length)
                throw new IOException("Invalid player save checksum");
            return bytes;
        } finally {
            inflater.end();
        }
    }

    private static Nbt readRoot(byte[] compressed) throws IOException, DataFormatException {
        try (var input = new NbtInput(inflate(compressed))) {
            if (input.readUnsignedByte() != COMPOUND || !input.readUTF().isEmpty())
                throw new IOException("Expected unnamed NBT compound");
            Nbt root = input.tag(COMPOUND, 0);
            if (input.read() != -1) throw new IOException("Extra player save NBT");
            return root;
        }
    }

    private record NbtList(int type, List<Nbt> entries) {}
    private record Nbt(int type, Object value) {
        @SuppressWarnings("unchecked")
        Map<String, Nbt> compound() { return (Map<String, Nbt>) value; }

        private void write(DataOutputStream output) throws IOException {
            switch (type) {
                case BYTE -> output.writeByte((Byte) value);
                case SHORT -> output.writeShort((Short) value);
                case INT, FLOAT -> output.writeInt((Integer) value);
                case LONG, DOUBLE -> output.writeLong((Long) value);
                case STRING -> output.writeUTF((String) value);
                case COMPOUND -> {
                    for (var field : compound().entrySet()) {
                        output.writeByte(field.getValue().type());
                        output.writeUTF(field.getKey());
                        field.getValue().write(output);
                    }
                    output.writeByte(END);
                }
                case LIST -> {
                    var list = (NbtList) value;
                    output.writeByte(list.type());
                    output.writeInt(list.entries().size());
                    for (var entry : list.entries()) entry.write(output);
                }
                case BYTES, INTS, LONGS -> {
                    ByteBuffer raw = ((ByteBuffer) value).asReadOnlyBuffer();
                    output.writeInt(raw.remaining() / width(type));
                    while (raw.hasRemaining()) output.writeByte(raw.get());
                }
                default -> throw new IOException("Unexpected NBT tag");
            }
        }
    }

    private static int width(int type) {
        return switch (type) {
            case BYTES -> Byte.BYTES;
            case INTS -> Integer.BYTES;
            case LONGS -> Long.BYTES;
            default -> throw new IllegalArgumentException("Unexpected NBT array type");
        };
    }

    private static final class NbtInput extends DataInputStream {
        private int remainingTags = MAX_TAGS;

        NbtInput(byte[] bytes) { super(new ByteArrayInputStream(bytes)); }

        Nbt tag(int type, int depth) throws IOException {
            if (depth > MAX_DEPTH || --remainingTags < 0) throw new IOException("Oversized NBT tree");
            Object value = switch (type) {
                case BYTE -> readByte();
                case SHORT -> readShort();
                case INT, FLOAT -> readInt();
                case LONG, DOUBLE -> readLong();
                case STRING -> readUTF();
                case COMPOUND -> compound(depth);
                case LIST -> list(depth);
                case BYTES, INTS, LONGS -> readArray(width(type));
                default -> throw new IOException("Unexpected NBT tag");
            };
            return new Nbt(type, value);
        }

        private Map<String, Nbt> compound(int depth) throws IOException {
            var fields = new LinkedHashMap<String, Nbt>();
            for (int type = readUnsignedByte(); type != END; type = readUnsignedByte()) {
                String key = readUTF();
                if (fields.putIfAbsent(key, tag(type, depth + 1)) != null) throw new IOException("Duplicate NBT key");
            }
            return fields;
        }

        private NbtList list(int depth) throws IOException {
            int type = readUnsignedByte();
            int count = readInt();
            if (type > LONGS || count < 0 || count > remainingTags || type == END && count != 0)
                throw new IOException("Invalid NBT list");
            var values = new ArrayList<Nbt>(count);
            for (int index = 0; index < count; index++) values.add(tag(type, depth + 1));
            return new NbtList(type, values);
        }

        private ByteBuffer readArray(int width) throws IOException {
            int count = readInt();
            if (count < 0 || count > available() / width) throw new IOException("Invalid NBT array");
            return ByteBuffer.wrap(readNBytes(count * width)).asReadOnlyBuffer();
        }
    }

    private static byte[] serialize(Nbt item) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new GZIPOutputStream(bytes))) {
            output.writeByte(COMPOUND);
            output.writeUTF("");
            item.write(output);
        } catch (IOException impossible) {
            throw new IllegalStateException("Could not encode inspected item", impossible);
        }
        return bytes.toByteArray();
    }
}
