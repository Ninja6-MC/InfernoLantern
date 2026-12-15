package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.PaperNamedProtection.BlastObservation;
import com.ninja6.infernolantern.access.PaperNamedProtection.StockBlastAccess;
import com.ninja6.infernolantern.catalog.CatalogConfig.BlastPolicy;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.BlastImpact.Decision;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.ExplosionResult;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PaperStockBlastTest {
    private final UUID world = UUID.randomUUID();
    private final UUID explosion = UUID.randomUUID();
    private final Cell base = new Cell(world, 2, 64, 2);
    private final Cell upper = new Cell(world, 2, 65, 2);
    private final Cell terrain = new Cell(world, 3, 64, 2);
    private final Component iron = block("base", base, "minecraft:air", "minecraft:iron_block");
    private final Component light = block("light", upper, "minecraft:air", "minecraft:light[level=15]");
    private final Component unchanged = block("terrain", terrain, "minecraft:stone", "minecraft:stone");

    private final StockBlastAccess stockOnly = new StockBlastAccess(state -> new PaperBlastProvider.Authority() {
        private final CommitPermit permit = new CommitPermit();
        @Override public Decision protection(State before, Component component) { return Decision.ALLOW; }
        @Override public boolean mayMutate(State before, boolean restoring) { return true; }
        @Override public CommitPermit permit() { return permit; }
    }, () -> true, new CommitPermit());

    @Test void oneBaseDamageForEitherFormRegardlessOfHowManyOwnedBlocksAreExposed() {
        var compact = tower(Form.COMPACT, iron);
        var expanded = tower(Form.EXPANDED, iron, light, unchanged);
        var baseOnly = Map.of(base, iron.expectedState());
        var entireList = Map.of(base, iron.expectedState(), upper, light.expectedState(), terrain, unchanged.expectedState());
        var compactProof = proof(compact, baseOnly, baseOnly, BlastPolicy.DEFAULT).hit();
        var expandedProof = proof(expanded, entireList, entireList, new BlastPolicy(2.5, true)).hit();

        assertEquals(explosion, compactProof.explosion());
        assertEquals(explosion, expandedProof.explosion());
        assertEquals(Set.of(base), compactProof.exposedBlocks());
        assertEquals(Set.of(base, upper), expandedProof.exposedBlocks());
        assertEquals(Set.of(), expandedProof.exposedEntities());
        assertEquals(1, compactProof.damage());
        assertEquals(1, expandedProof.damage());
        var impact = BlastImpact.respectingProtection(explosion, world, Set.of("base", "light"),
                expandedProof.damage(), expandedProof.multiplier(), true, 0, 0);
        assertTrue(impact.matches(expanded));
        assertEquals(17.5, impact.remainingHp(20));
    }

    @Test void filteredComponentDeniesWholeLanternByDefaultAndStaysExplicitUnderOverride() {
        var expanded = tower(Form.EXPANDED, iron, light);
        var initial = Map.of(base, iron.expectedState(), upper, light.expectedState());
        var filtered = Map.of(base, iron.expectedState());
        var standard = proof(expanded, initial, filtered, BlastPolicy.DEFAULT).hit();
        var override = proof(expanded, initial, filtered, new BlastPolicy(1, false)).hit();

        assertTrue(standard.respectProtection());
        assertFalse(override.respectProtection());
        for (var hit : List.of(standard, override)) {
            assertEquals(Set.of(base, upper), hit.exposedBlocks());
            assertEquals(Decision.ALLOW, hit.authority().protection(expanded, iron));
            assertEquals(Decision.DENY, hit.authority().protection(expanded, light));
        }
    }

    @Test void noStockProofForMissingFinalOwnedBlockUnchangedTerrainOrAmbiguousBlockState() {
        var state = tower(Form.EXPANDED, iron, light, unchanged);
        var exact = Map.of(base, iron.expectedState());
        var terrainOnly = Map.of(terrain, unchanged.expectedState());
        assertNull(proof(state, Map.of(), Map.of(), BlastPolicy.DEFAULT));
        assertNull(proof(state, exact, Map.of(), new BlastPolicy(1, false)));
        assertNull(proof(state, terrainOnly, terrainOnly, BlastPolicy.DEFAULT));
        assertNull(proof(state, terrainOnly, exact, BlastPolicy.DEFAULT));
        assertNull(proof(state, exact, Map.of(base, "minecraft:stone"), BlastPolicy.DEFAULT));
        assertNull(proof(state, Map.of(base, "minecraft:stone"), exact, BlastPolicy.DEFAULT));
    }

    @Test void revocationAndUnknownNamedDecisionsCannotBecomeAnOverride() {
        var state = tower(Form.COMPACT, iron);
        var cells = Map.of(base, iron.expectedState());
        var exposure = new PaperStockBlast.Exposure(explosion, cells, cells);
        var registration = new CommitPermit();
        var claim = new CommitPermit();
        var access = new StockBlastAccess(ignored -> new PaperBlastProvider.Authority() {
            @Override public Decision protection(State before, Component component) { return Decision.UNKNOWN; }
            @Override public boolean mayMutate(State before, boolean restoring) { return restoring; }
            @Override public CommitPermit permit() { return claim; }
        }, () -> true, registration);
        var proof = PaperStockBlast.proof(exposure, access, state, new BlastPolicy(1, false));
        assertEquals(Decision.UNKNOWN, proof.hit().authority().protection(state, iron));
        assertFalse(proof.hit().authority().mayMutate(state, false));
        assertTrue(proof.hit().authority().mayMutate(state, true));
        assertSame(registration, proof.registrationPermit());
        assertSame(claim, proof.hit().authority().permit());
        assertNull(PaperStockBlast.proof(exposure, new StockBlastAccess(ignored -> null, () -> true, registration),
                state, BlastPolicy.DEFAULT));
        assertNull(PaperStockBlast.proof(exposure, new StockBlastAccess(null, () -> false, registration),
                state, BlastPolicy.DEFAULT));
    }

    @Test void acceptsOnlyBlockDestructionAndFullyOrderedMutationListeners() {
        Listener lantern = new Listener() {};
        Listener other = new Listener() {};
        var initial = listener(lantern, EventPriority.LOWEST);
        var earlyFilter = listener(other, EventPriority.LOWEST);
        var lateFilter = listener(other, EventPriority.HIGHEST);
        var guard = listener(lantern, EventPriority.HIGHEST);
        var monitor = listener(other, EventPriority.MONITOR);

        assertTrue(PaperStockBlast.hasFinalBlockEvidence(
                new RegisteredListener[]{initial, earlyFilter, lateFilter, guard, monitor}, lantern));
        assertFalse(PaperStockBlast.hasFinalBlockEvidence(
                new RegisteredListener[]{earlyFilter, initial, guard}, lantern));
        assertFalse(PaperStockBlast.hasFinalBlockEvidence(
                new RegisteredListener[]{initial, guard, lateFilter}, lantern));
        assertFalse(PaperStockBlast.hasFinalBlockEvidence(new RegisteredListener[]{initial}, lantern));
        assertTrue(PaperStockBlast.destroysBlocks(ExplosionResult.DESTROY));
        assertTrue(PaperStockBlast.destroysBlocks(ExplosionResult.DESTROY_WITH_DECAY));
        assertFalse(PaperStockBlast.destroysBlocks(ExplosionResult.KEEP));
        assertFalse(PaperStockBlast.destroysBlocks(ExplosionResult.TRIGGER_BLOCK));
    }

    private Component block(String id, Cell cell, String original, String expected) {
        return new Component(id, ComponentKind.BLOCK, world, cell.x(), cell.y(), cell.z(),
                original, expected, null, null);
    }

    private State tower(Form form, Component... blocks) {
        var position = new Position(world, base.x(), base.y(), base.z(), "north");
        var tower = new Tower(UUID.randomUUID(), "fixture", 20, 100, form, 1, 2,
                form == Form.EXPANDED ? UUID.randomUUID() : null, position, true, false, 0, 0);
        return new State(tower, null, List.of(blocks));
    }

    private BlastObservation proof(
            State state, Map<Cell, String> initial, Map<Cell, String> finalBlocks, BlastPolicy policy) {
        return PaperStockBlast.proof(new PaperStockBlast.Exposure(explosion, initial, finalBlocks),
                stockOnly, state, policy);
    }

    private static RegisteredListener listener(Listener listener, EventPriority priority) {
        var plugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (ignored, method, args) -> {
                    if (method.getName().equals("isEnabled")) return true;
                    throw new AssertionError(method);
                });
        return new RegisteredListener(listener, (ignored, event) -> {}, priority, plugin, false);
    }
}
