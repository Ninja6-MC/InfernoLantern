package com.ninja6.infernolantern.structure;

import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import org.bukkit.event.Event;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.MAX_COMPONENTS;

/** Named integration for complete, single-invocation Paper blast evidence. */
@FunctionalInterface
public interface PaperBlastProvider {
    /**
     * Invoked on the Paper owner at the final block or entity explosion callback.
     * A provider must independently correlate the complete native exposure, including
     * components removed from an event list by protection. Use the same explosion ID
     * for all callbacks of one invocation and distinct IDs for independent invocations.
     * Return null when complete evidence or an explicit damage policy is unavailable.
     * The callback is observational and must not mutate the event or retain it for later use.
     */
    Hit capture(Event explosion, Target target);

    record Target(UUID tower, long deploymentRevision, Cell base, Set<Cell> footprint) {
        public Target {
            Objects.requireNonNull(tower);
            Objects.requireNonNull(base);
            footprint = Set.copyOf(footprint);
        }
    }

    /** Supply only exact observed tower components. Unchanged clearance cannot contribute. */
    record Hit(UUID explosion, Set<Cell> exposedBlocks, Set<UUID> exposedEntities, double damage,
               double multiplier, boolean respectProtection, Authority authority) {
        public Hit {
            Objects.requireNonNull(explosion);
            exposedBlocks = Set.copyOf(exposedBlocks);
            exposedEntities = Set.copyOf(exposedEntities);
            Objects.requireNonNull(authority);
            long count = (long) exposedBlocks.size() + exposedEntities.size();
            if (count == 0 || count > MAX_COMPONENTS || !Double.isFinite(damage) || damage < 0
                    || !Double.isFinite(multiplier) || multiplier < 0) {
                throw new IllegalArgumentException("Blast proof bounds");
            }
        }
    }

    interface Authority {
        /** Final same-invocation component protection decision, revalidated on the owner. */
        BlastImpact.Decision protection(State before, Component affected);

        /** Independent permission to remove or restore the exact owned physical effects. */
        boolean mayMutate(State before, boolean restoring);

        /** Provider revokes this when the registered claim or its source decisions cease to be current. */
        CommitPermit permit();
    }
}
