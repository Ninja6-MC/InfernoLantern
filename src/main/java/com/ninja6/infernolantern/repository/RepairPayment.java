package com.ninja6.infernolantern.repository;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Exact native slot evidence. Empty remainder has zero bytes. */
public record RepairPayment(UUID contributor, UUID session, int slot, String resource, int items,
                            ResourceBytes before, ResourceBytes remainder, ResourceBytes debit) {
    static final String KIND = "repair-payment";
    static final int FENCED_VERSION = 4;
    static final String UNARMED = "Native repair recorded before debit admission";
    static final String ARMED = "Native repair debit admitted";
    static final String DEBIT_OBSERVED = "Exact inventory debit observed; player save remains independent";
    private static final String CAPTURED_WORLD_DEBIT = "repair-native-debit-checkpoint-v2:";
    private static final String CAPTURED_DEBIT = "repair-native-debit-checkpoint-v1:";
    private static final String STARTUP_ROLLBACK = "repair-native-unarmed-v1:";
    static final int RESOURCE_FORMAT = 1;
    private static final int HEADER_BYTES = 2 * Long.BYTES + 5 * Integer.BYTES + Short.BYTES;

    public enum SaveStage { BEFORE, DEBIT, RESTORED }

    /** Provenance from an independent, exact player-file read under the original slot lease. */
    public record SaveEvidence(UUID operation, long operationVersion, RepairPayment payment, SaveStage stage,
                               String sha256) {
        public SaveEvidence {
            Objects.requireNonNull(operation);
            Objects.requireNonNull(payment);
            Objects.requireNonNull(stage);
            nonnegative(operationVersion);
            if (!checkpointDigest(sha256)) throw new IllegalArgumentException("Invalid repair checkpoint digest");
        }

        boolean matches(UUID id, long rowVersion, RepairPayment expected, SaveStage expectedStage) {
            return operation.equals(id) && operationVersion == rowVersion && payment.equals(expected) && stage == expectedStage;
        }
    }

    public RepairPayment {
        Objects.requireNonNull(contributor);
        Objects.requireNonNull(session);
        identifier(resource);
        Objects.requireNonNull(before);
        Objects.requireNonNull(remainder);
        Objects.requireNonNull(debit);
        if (items < 1 || slot < 0 || slot >= 36 || before.equals(remainder)
                || before.size() == 0 || debit.size() == 0
                || before.size() + remainder.size() + debit.size() + resource.length() + HEADER_BYTES > MAX_PAYLOAD) {
            throw new IllegalArgumentException("Exact repair payment required");
        }
    }

    Escrow escrow(UUID operation, UUID tower, long deploymentRevision) {
        return new Escrow(operation, tower, deploymentRevision, contributor, RESOURCE_FORMAT, encode(),
                PaymentPhase.RESERVED, HpPhase.NOT_APPLIED, 0);
    }

    static Document journal(Escrow escrow, long catalogRevision) {
        nonnegative(catalogRevision);
        return new Document(2, "repair-v2:" + catalogRevision + ":" + binding(escrow, ""));
    }

    private static String binding(Escrow escrow, String sourceCheckpoint) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(escrow.operation().toString().getBytes(StandardCharsets.US_ASCII));
            digest.update(escrow.contributor().toString().getBytes(StandardCharsets.US_ASCII));
            digest.update(sourceCheckpoint.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest.digest(escrow.resources().copy()));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    static Document witnessedJournal(Escrow escrow, long catalogRevision, String beforeSha256) {
        return witnessedJournal(escrow, catalogRevision, beforeSha256, 3);
    }

    static Document fencedJournal(Escrow escrow, long catalogRevision, String beforeSha256) {
        return witnessedJournal(escrow, catalogRevision, beforeSha256, FENCED_VERSION);
    }

    private static Document witnessedJournal(Escrow escrow, long catalogRevision, String beforeSha256, int version) {
        nonnegative(catalogRevision);
        return new Document(version, "repair-v" + version + ":" + catalogRevision + ":"
                + binding(escrow, beforeSha256) + ":" + beforeSha256);
    }

    static String witnessedBefore(Document journal, Escrow escrow, long catalogRevision) {
        int version = journal.version();
        if ((version != 3 && version != FENCED_VERSION) || journal.content().length() < 64) return null;
        String digest = journal.content().substring(journal.content().length() - 64);
        return checkpointDigest(digest) && journal.equals(witnessedJournal(escrow, catalogRevision, digest, version))
                ? digest : null;
    }

    static String witnessedBefore(Document journal, Escrow escrow) {
        String prefix = "repair-v" + journal.version() + ":";
        if (!journal.content().startsWith(prefix)) return null;
        int end = journal.content().indexOf(':', prefix.length());
        if (end < 0) return null;
        long revision = Long.parseLong(journal.content(), prefix.length(), end, 10);
        return revision > 0 ? witnessedBefore(journal, escrow, revision) : null;
    }

    static boolean changesOnlyHp(State before, State after) {
        double hp = after.tower().hp();
        return hp > before.tower().hp() && hp <= before.tower().maximumHp() && healed(before, hp).equals(after);
    }

    static State healed(State before, double hp) {
        Tower t = before.tower();
        Tower healed = new Tower(t.id(), t.variantId(), hp, t.maximumHp(), t.form(), t.generation(),
                t.deploymentRevision(), t.controller(), t.position(), t.light(), t.defence(), t.expandAfter(), t.repairAfter());
        return new State(healed, before.ground(), before.components());
    }

    static boolean nativeTerminalVersion(Operation operation, boolean restored, long version) {
        if (operation.intent().effects().version() == FENCED_VERSION) {
            return restored ? version >= 2 && version <= 5 : version == 3 || version == 4;
        }
        return version == 2 || restored && version == 3;
    }

    record CapturedDebit(String playerSha256, String anchorsSha256) {}

    static String capturedDebit(Operation operation, String checkpoint, String anchors) throws IOException {
        if (anchors != null && !checkpointDigest(anchors)) throw new IllegalArgumentException("Invalid repair anchor digest");
        String prefix = anchors == null ? CAPTURED_DEBIT + checkpoint + ":"
                : CAPTURED_WORLD_DEBIT + checkpoint + ":" + anchors + ":";
        return boundReceipt(operation, 3, prefix);
    }

    static CapturedDebit capturedDebitProof(Operation operation) throws IOException {
        String receipt = operation.evidence();
        if (operation.phase() != Phase.EFFECTS_APPLIED || operation.rowVersion() != 3) return null;
        boolean world = receipt.startsWith(CAPTURED_WORLD_DEBIT);
        String prefix = world ? CAPTURED_WORLD_DEBIT : CAPTURED_DEBIT;
        if (!receipt.startsWith(prefix) || receipt.length() != prefix.length() + (world ? 194 : 129)) return null;
        int start = prefix.length();
        String checkpoint = receipt.substring(start, start + 64);
        String anchors = world ? receipt.substring(start + 65, start + 129) : null;
        return checkpointDigest(checkpoint) && (!world || checkpointDigest(anchors))
                && receipt.equals(capturedDebit(operation, checkpoint, anchors)) ? new CapturedDebit(checkpoint, anchors) : null;
    }

    static String capturedDebitHash(Operation operation) throws IOException {
        var proof = capturedDebitProof(operation);
        return proof == null ? null : proof.playerSha256();
    }

    static String nativeReceipt(Operation operation, boolean restored, long version, String checkpoint) throws IOException {
        String prefix = "repair-native-save-v1:" + (restored ? "restored:" : "debit:") + checkpoint + ":";
        return boundReceipt(operation, version, prefix);
    }

    static String startupRollback(Operation operation, String sourceCheckpoint) throws IOException {
        return boundReceipt(operation, 2, STARTUP_ROLLBACK + sourceCheckpoint + ":");
    }

    private static String boundReceipt(Operation operation, long version, String prefix) throws IOException {
        Intent intent = operation.intent();
        String header = prefix + intent.id() + ":" + intent.towerId() + ":" + intent.expectedRowVersion() + ":"
                + intent.expectedGeneration() + ":" + intent.expectedDeploymentRevision() + ":" + version + ":"
                + intent.effects().content() + "\n";
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(header.getBytes(StandardCharsets.US_ASCII));
            // Fixed-length hashes delimit the two exact snapshots.
            var snapshotDigest = MessageDigest.getInstance("SHA-256");
            digest.update(snapshotDigest.digest(SnapshotCodec.encode(operation.before())));
            digest.update(snapshotDigest.digest(SnapshotCodec.encode(intent.after())));
            return prefix + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    static boolean matchesNativeReceipt(Operation operation, boolean restored, String sourceCheckpoint) throws IOException {
        String receipt = operation.evidence();
        if (receipt.startsWith(STARTUP_ROLLBACK)) {
            return restored && operation.rowVersion() == 2 && operation.intent().effects().version() == FENCED_VERSION
                    && receipt.equals(startupRollback(operation, sourceCheckpoint));
        }
        String prefix = "repair-native-save-v1:" + (restored ? "restored:" : "debit:");
        if (!receipt.startsWith(prefix) || receipt.length() != prefix.length() + 129) return false;
        String checkpoint = receipt.substring(prefix.length(), prefix.length() + 64);
        return checkpointDigest(checkpoint) && (restored || !checkpoint.equals(sourceCheckpoint))
                && receipt.equals(nativeReceipt(operation, restored, operation.rowVersion(), checkpoint));
    }

    private static boolean checkpointDigest(String sha256) {
        return sha256 != null && sha256.matches("[0-9a-f]{64}");
    }

    static RepairPayment decode(Escrow escrow) {
        if (escrow.resourceFormat() != RESOURCE_FORMAT) throw new IllegalArgumentException("Unknown repair resource format");
        try (var input = new DataInputStream(new ByteArrayInputStream(escrow.resources().copy()))) {
            UUID session = new UUID(input.readLong(), input.readLong());
            int slot = input.readInt();
            String resource = input.readUTF();
            int items = input.readInt();
            var payment = new RepairPayment(escrow.contributor(), session, slot, resource, items, read(input),
                    read(input), read(input));
            if (input.available() != 0 || !payment.encode().equals(escrow.resources()))
                throw new IllegalArgumentException("Noncanonical repair resource evidence");
            return payment;
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid repair resource evidence", invalid);
        }
    }

    private ResourceBytes encode() {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeLong(session.getMostSignificantBits());
                out.writeLong(session.getLeastSignificantBits());
                out.writeInt(slot);
                out.writeUTF(resource);
                out.writeInt(items);
                write(out, before);
                write(out, remainder);
                write(out, debit);
            }
            return new ResourceBytes(bytes.toByteArray());
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void write(DataOutputStream out, ResourceBytes resource) throws IOException {
        byte[] bytes = resource.copy();
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static ResourceBytes read(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > input.available()) throw new IOException("Invalid repair resource size");
        return new ResourceBytes(input.readNBytes(length));
    }
}
