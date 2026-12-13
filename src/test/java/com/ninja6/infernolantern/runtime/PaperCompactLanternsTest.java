package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.catalog.CatalogConfig.Geometry;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.structure.PaperStructureEffects.Voxel;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperCompactLanternsTest {
    private static final Geometry GEOMETRY = new Geometry("test:compact", "test:expanded", 2, 2, 3, 0, 0, 0);

    @Test void settledMovementReconcilesPolicyAfterReleasingItsOwnReservations() {
        var tower = UUID.randomUUID();
        var otherTower = UUID.randomUUID();
        var world = UUID.randomUUID();
        var base = new Cell(world, 0, 0, 0);
        var other = new Cell(world, 1, 0, 0);
        var changing = new HashSet<>(Set.of(base, other));
        var moving = new HashSet<>(Set.of(tower, otherTower));
        var reconciled = new ArrayList<Cell>();

        PaperCompactLanterns.finishMovement(changing, moving, Set.of(base), tower, () -> {
            assertEquals(Set.of(other), changing);
            assertEquals(Set.of(otherTower), moving);
            reconciled.add(base);
        });

        assertEquals(List.of(base), reconciled);
    }

    @Test void transitionProtectionCoversNonBaseCellsAndDistinguishesRestoration() {
        UUID worldId = UUID.randomUUID();
        var border = proxy(WorldBorder.class, method -> {
            if (method.equals("isInside")) return true;
            throw new AssertionError(method);
        });
        var world = proxy(World.class, method -> switch (method) {
            case "getUID" -> worldId;
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            case "isChunkLoaded" -> true;
            case "getWorldBorder" -> border;
            default -> throw new AssertionError(method);
        });
        var player = proxy(Player.class, method -> {
            if (method.equals("getWorld")) return world;
            throw new AssertionError(method);
        });
        var base = new Position(worldId, 4, 70, 4, "north");
        var tower = new Tower(UUID.randomUUID(), "generic", 100, 100, Form.COMPACT, 2, 1,
                null, base, false, false, 0, 0);
        var block = new Component("base", ComponentKind.BLOCK, worldId, 4, 70, 4, "minecraft:air",
                "minecraft:iron_block", null, null);
        var state = new State(tower, null, List.of(block));
        var footprint = Set.of(new Cell(worldId, 4, 70, 4), new Cell(worldId, 5, 71, 4));
        var action = PaperNativeAccess.Action.EXPAND;
        var checked = new HashSet<Position>();
        PaperNativeAccess.PhysicalAccess protection = (actor, operation, before, target, restoring) -> {
            assertSame(player, actor);
            assertEquals(action, operation);
            assertEquals(state, before);
            checked.add(target);
            return restoring || target.equals(base);
        };
        var claimed = new Position(worldId, 5, 71, 4, "north");

        assertFalse(PaperCompactLanterns.allowsFootprint(player, action, state, base, false, footprint, protection));
        assertTrue(checked.contains(claimed));
        checked.clear();
        assertTrue(PaperCompactLanterns.allowsFootprint(player, action, state, base, true, footprint, protection));
        assertEquals(Set.of(base, claimed), checked);
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> answer.apply(method.getName())));
    }

    @Test void nonSquareClearanceRotatesAroundTheUnchangedBase() {
        var farCorners = Map.of(
                "NORTH", new Voxel(1, 1, 2, null),
                "east", new Voxel(-2, 1, 1, null),
                "SOUTH", new Voxel(-1, 1, -2, null),
                "WEST", new Voxel(2, 1, -1, null));
        farCorners.forEach((heading, corner) -> {
            var voxels = PaperCompactLanterns.expandedVoxels(heading, GEOMETRY);
            assertEquals(new Voxel(0, 0, 0, "minecraft:iron_block"), voxels.getFirst());
            assertEquals(corner, voxels.getLast());
            assertEquals(12, voxels.stream().distinct().count());
            assertEquals(1, voxels.stream().filter(voxel -> voxel.replacement() != null).count());
        });
        assertThrows(IllegalArgumentException.class, () -> PaperCompactLanterns.expandedVoxels("UP", GEOMETRY));
    }
}
