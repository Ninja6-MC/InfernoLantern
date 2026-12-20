package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.recovery.MatchedItemSaves.Source;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Paper service for an independently captured, complete scope of settled portable award custody. */
public interface PaperPortableAwardProvider {
    enum Domain { PLAYER_INVENTORIES, ENDER_STORAGE, WORLD_CONTAINERS, WORLD_ENTITIES }

    record Expected(TowerSnapshot tower, ResourceBytes item) {
        public Expected {
            Objects.requireNonNull(tower);
            Objects.requireNonNull(item);
        }
    }

    record Request(String databaseSha256, List<Expected> awards) {
        public Request {
            if (databaseSha256 == null || !databaseSha256.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Expected native database SHA-256");
            awards = List.copyOf(awards);
        }
    }

    /**
     * Stable location within the captured scope. Owner is a player UUID for player and
     * ender storage, or a world UUID for world storage and entities. The provider must
     * normalize references to the same physical slot, including nested storage.
     */
    record Location(Domain domain, UUID owner, String slot) {
        public Location {
            Objects.requireNonNull(domain);
            Objects.requireNonNull(owner);
            if (slot == null || slot.isBlank() || slot.length() > 512)
                throw new IllegalArgumentException("Expected canonical custody slot");
        }
    }

    record Found(Expected item, Location location) {
        public Found {
            Objects.requireNonNull(item);
            Objects.requireNonNull(location);
        }
    }

    /**
     * Scope entries attest independent, complete scans or equivalent authoritative
     * accounts of those domains. Include every match by tower identity, including stale
     * generations and damaged bytes. Never discard duplicates or collapse them into a map.
     */
    record Capture(Source database, Map<Domain, Source> completeScopes, List<Found> matches) {
        public Capture {
            Objects.requireNonNull(database);
            completeScopes = Map.copyOf(completeScopes);
            matches = List.copyOf(matches);
        }
    }

    interface Lease extends AutoCloseable {
        Capture capture();

        /** True only while the captured storage boundaries remain fenced and unchanged. */
        boolean current();

        @Override void close();
    }

    /**
     * Called on the Paper owner thread. Supply only preloaded evidence matched to the
     * request, without owner-thread I/O. Keep all captured locations fenced until close,
     * and return empty if any scope cannot be established or protected through handoff.
     */
    Optional<Lease> acquire(Request request);
}
