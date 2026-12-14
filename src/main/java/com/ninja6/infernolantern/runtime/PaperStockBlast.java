package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.PaperNamedProtection.BlastObservation;
import com.ninja6.infernolantern.access.PaperNamedProtection.StockBlastAccess;
import com.ninja6.infernolantern.catalog.CatalogConfig.BlastPolicy;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.BlastImpact.Decision;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.ExplosionResult;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.RegisteredListener;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** Stock Paper proves block exposure and event protection within one native callback. */
final class PaperStockBlast {
    private static final double BASE_DAMAGE = 1;

    record Exposure(UUID id, Map<Cell, String> initial, Map<Cell, String> finalBlocks) {}

    private PaperStockBlast() {}

    static boolean destroysBlocks(ExplosionResult result) {
        return result == ExplosionResult.DESTROY || result == ExplosionResult.DESTROY_WITH_DECAY;
    }

    /**
     * Our LOWEST observer needs the unfiltered list. Our HIGHEST guard must run
     * after other mutating listeners; MONITOR remains read-only.
     */
    static boolean hasFinalBlockEvidence(RegisteredListener[] listeners, Listener guard) {
        boolean observedInitial = false;
        boolean guarded = false;
        for (var listener : listeners) {
            if (!listener.getPlugin().isEnabled()) continue;
            if (listener.getPriority() == EventPriority.LOWEST) {
                if (listener.getListener() == guard) observedInitial = true;
                else if (!observedInitial) return false;
            }
            if (listener.getPriority() == EventPriority.HIGHEST) {
                if (listener.getListener() == guard) guarded = true;
                else if (guarded) return false;
            }
        }
        return observedInitial && guarded;
    }

    static Map<Cell, String> reservedBlocks(World world, List<Block> blocks, Predicate<Cell> reserved) {
        var positions = new HashMap<Cell, String>();
        for (var block : blocks) {
            if (block.getWorld() != world) continue;
            var cell = new Cell(world.getUID(), block.getX(), block.getY(), block.getZ());
            if (reserved.test(cell) && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) {
                positions.put(cell, block.getBlockData().getAsString());
            }
        }
        return Map.copyOf(positions);
    }

    static BlastObservation proof(Exposure exposure, StockBlastAccess access, State state, BlastPolicy policy) {
        if (!access.current().getAsBoolean()) return null;
        var candidates = new HashMap<Cell, Decision>();
        boolean witnessed = false;
        for (var component : state.components()) {
            if (component.kind() != ComponentKind.BLOCK || !BlastImpact.physicalComponent(component)) continue;
            var cell = cell(component);
            String initial = exposure.initial().get(cell);
            String afterProtection = exposure.finalBlocks().get(cell);
            if (initial == null && afterProtection == null) continue;
            if (!component.expectedState().equals(initial)
                    || afterProtection != null && !component.expectedState().equals(afterProtection)) return null;
            candidates.put(cell, afterProtection == null ? Decision.DENY : Decision.ALLOW);
            witnessed |= afterProtection != null;
        }
        if (!witnessed) return null;

        PaperBlastProvider.Authority named = access.authority() == null ? null : access.authority().apply(state);
        if (access.authority() != null && named == null) return null;
        var namedPermit = named == null ? access.permit() : named.permit();
        if (namedPermit == null || !access.current().getAsBoolean()) return null;
        var authority = new PaperBlastProvider.Authority() {
            @Override public Decision protection(State before, Component affected) {
                Decision nativeDecision = candidates.getOrDefault(cell(affected), Decision.UNKNOWN);
                if (named == null) return nativeDecision;
                Decision namedDecision = named.protection(before, affected);
                if (nativeDecision == Decision.UNKNOWN || namedDecision == null
                        || namedDecision == Decision.UNKNOWN) return Decision.UNKNOWN;
                return nativeDecision == Decision.DENY || namedDecision == Decision.DENY
                        ? Decision.DENY : Decision.ALLOW;
            }

            @Override public boolean mayMutate(State before, boolean restoring) {
                return named == null || named.mayMutate(before, restoring);
            }

            @Override public CommitPermit permit() {
                return namedPermit;
            }
        };
        var hit = new PaperBlastProvider.Hit(exposure.id(), candidates.keySet(), Set.of(),
                BASE_DAMAGE, policy.damageMultiplier(), policy.respectProtection(), authority);
        return new BlastObservation(hit, access.current(), access.permit());
    }

    private static Cell cell(Component block) {
        return new Cell(block.world(), block.x(), block.y(), block.z());
    }
}
