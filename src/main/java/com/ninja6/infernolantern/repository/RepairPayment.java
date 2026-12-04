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
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(escrow.operation().toString().getBytes(StandardCharsets.US_ASCII));
            digest.update(escrow.contributor().toString().getBytes(StandardCharsets.US_ASCII));
            byte[] hash = digest.digest(escrow.resources().copy());
            return new Document(2, "repair-v2:" + catalogRevision + ":" + HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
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
