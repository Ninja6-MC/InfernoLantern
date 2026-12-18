package com.ninja6.infernolantern.repository;

/** A failed request never implies that a Minecraft effect was committed. */
public class RepositoryException extends RuntimeException {
    public RepositoryException(String message) { super(message); }
    public RepositoryException(String message, Throwable cause) { super(message, cause); }
    /** A catalog guard rejected this transaction before any writes; physical compensation still needs proof. */
    public static final class CatalogSuperseded extends RepositoryException {
        public CatalogSuperseded(){super("Catalog changed before completion");}
    }
    /** A revocable authorization fence rejected admission. No durable commit was attempted. */
    public static final class CommitRevoked extends RepositoryException {
        public CommitRevoked() { super("Session authorization revoked before commit"); }
    }
    /** Startup stopped before opening the native database for writes. */
    public static final class NativeStartupHold extends RepositoryException {
        public enum Reason { SIDECARS, PENDING_OPERATIONS, REPAIR_REMAINDER_MATCHED, SETTLED_AWARD_SLOTS_MATCHED, RECORDED_STATE }

        private final Reason reason;

        NativeStartupHold(Reason reason) {
            super("Native storage evidence needs inspection");
            this.reason = reason;
        }

        public Reason reason() { return reason; }
    }
    public static class Conflict extends RepositoryException {
        public Conflict(String message) { super(message); }
    }
    /** A native write exceeded the storage ceiling for its admission category and was refused. */
    public static final class NativeCapacity extends Conflict {
        public static final String MESSAGE =
                "Lantern journal capacity reached. Preserve the database and review storage before retrying.";

        public NativeCapacity() {
            super(MESSAGE);
        }
    }
}
