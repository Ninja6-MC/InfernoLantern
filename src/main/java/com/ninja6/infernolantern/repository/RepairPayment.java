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
        nonnegative(catalogRevision);
        return new Document(3, "repair-v3:" + catalogRevision + ":" + binding(escrow, beforeSha256) + ":" + beforeSha256);
    }

    static String witnessedBefore(Document journal, Escrow escrow, long catalogRevision) {
        if (journal.version() != 3 || journal.content().length() < 64) return null;
        String digest = journal.content().substring(journal.content().length() - 64);
        return checkpointDigest(digest) && journal.equals(witnessedJournal(escrow, catalogRevision, digest)) ? digest : null;
    }

    static String witnessedBefore(Document journal, Escrow escrow) {
        if (journal.version() != 3 || !journal.content().startsWith("repair-v3:")) return null;
        int end = journal.content().indexOf(':', "repair-v3:".length());
        if (end < 0) return null;
        long revision = Long.parseLong(journal.content(), "repair-v3:".length(), end, 10);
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

    static boolean nativeTerminalVersion(boolean restored, long version) {
        return version == 2 || restored && version == 3;
    }

    static String nativeReceipt(Operation operation, boolean restored, long version, String checkpoint) throws IOException {
        Intent intent = operation.intent();
        String prefix = "repair-native-save-v1:" + (restored ? "restored:" : "debit:") + checkpoint + ":";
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
