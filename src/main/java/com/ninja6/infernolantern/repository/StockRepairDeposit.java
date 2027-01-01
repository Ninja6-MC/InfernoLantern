package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;

import java.util.Objects;
import java.util.UUID;

/** An exact stack held for one contributor until it is spent or independently returned. */
public record StockRepairDeposit(UUID id, UUID contributor, String resource, int quantity, ResourceBytes stack,
                                 Phase phase, UUID transfer, String depositSave, String refundSave, UUID spentOperation) {
    public enum Phase { DEPOSIT_PENDING, FUNDED, REFUND_PENDING, REFUND_ARMED, SPENT, REFUNDED, CANCELLED }

    public StockRepairDeposit {
        Objects.requireNonNull(id);
        Objects.requireNonNull(contributor);
        Objects.requireNonNull(resource);
        Objects.requireNonNull(stack);
        Objects.requireNonNull(phase);
        Objects.requireNonNull(transfer);
        if (quantity < 1 || quantity > 99 || stack.size() == 0 || resource.length() > 256
                || !resource.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("Invalid repair deposit stack");
        }
        if ((phase != Phase.DEPOSIT_PENDING && phase != Phase.CANCELLED) != (depositSave != null)
                || (phase == Phase.REFUNDED) != (refundSave != null) || (phase == Phase.SPENT) != (spentOperation != null)
                || depositSave != null && !validHash(depositSave) || refundSave != null && !validHash(refundSave)) {
            throw new IllegalArgumentException("Invalid repair deposit state");
        }
    }

    public boolean awaitingSave() {
        return phase == Phase.DEPOSIT_PENDING || phase == Phase.REFUND_PENDING || phase == Phase.REFUND_ARMED;
    }

    public String marker() {
        if (!awaitingSave()) throw new IllegalStateException("Deposit transfer is not pending");
        return id + ":" + transfer + ":" + phase;
    }

    /** One primary player save contains the independently observed receipt, or has no receipt. */
    public record TransferEvidence(UUID contributor, String marker, String sha256) {
        public TransferEvidence {
            Objects.requireNonNull(contributor);
            if (!validHash(sha256)) throw new IllegalArgumentException("Invalid deposit save hash");
        }
    }

    private static boolean validHash(String hash) {
        return hash != null && hash.matches("[a-f0-9]{64}");
    }
}
