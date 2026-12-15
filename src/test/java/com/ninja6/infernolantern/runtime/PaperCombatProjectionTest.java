package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.combat.ZombieCombat.Controller;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class PaperCombatProjectionTest {
    private final UUID worldId = UUID.randomUUID();
    private final UUID controller = UUID.randomUUID();
    private final Tower tower = new Tower(UUID.randomUUID(), "fixture", 2, 10, Form.EXPANDED, 4, 5, controller,
            new Position(worldId, 3, 70, 3, "north"), false, true, 0, 0);

    @Test void proxyAndFluidProofUseOnlyTheTwoManifestedCellsAboveTheBase() {
        boolean[] passable = {true};
        var block = stub(Block.class, (self, method, args) -> passable[0]);
        var world = stub(World.class, (self, method, args) -> switch (method.getName()) {
            case "getUID" -> worldId;
            case "getBlockAt" -> {
                assertEquals(3, args[0]);
                assertEquals(3, args[2]);
                assertTrue((int) args[1] == 71 || (int) args[1] == 72);
                yield block;
            }
            case "getNearbyEntities" -> List.of();
            default -> throw new AssertionError(method);
        });
        var feet = voxel("feet", 71);
        var head = voxel("head", 72);
        var row = new TowerSnapshot(new State(tower, null, List.of(voxel("base", 70), feet, head)), 3, null);
        var origin = new Location(world, 3.5, 71, 3.5);
        assertEquals(head, PaperCombatProjection.head(row).voxel());
        assertEquals(5, PaperCombatProjection.head(row).deploymentRevision());
        assertTrue(PaperCombatProjection.proxyFits(row, origin));
        passable[0] = false;
        assertFalse(PaperCombatProjection.proxyFits(row, origin));

        var shorter = new TowerSnapshot(new State(tower, null, List.of(voxel("base", 70), feet)), 3, null);
        assertNull(PaperCombatProjection.head(shorter));
        assertFalse(PaperCombatProjection.proxyFits(shorter, origin));
    }

    @Test void aKnownControllerDenialCannotTurnIntoOfflinePermissionForTheSameTower() {
        Player[] player = {null};
        boolean[] allowed = {false};
        var server = stub(Server.class, (self, method, args) -> player[0]);
        var observer = new PaperCombatProjection(server);
        assertEquals(Controller.OFFLINE, observer.controller(tower, "fixture.use"));
        var online = stub(Player.class, (self, method, args) -> switch (method.getName()) {
            case "hasPermission" -> allowed[0];
            case "isOnline" -> true;
            case "getUniqueId" -> controller;
            default -> throw new AssertionError(method);
        });
        player[0] = online;
        assertEquals(Controller.DENIED, observer.controller(tower, "fixture.use"));
        player[0] = null;
        assertEquals(Controller.DENIED, observer.controller(tower, "fixture.use"));
        player[0] = online;
        allowed[0] = true;
        assertEquals(Controller.ELIGIBLE, observer.controller(tower, "fixture.use"));
        player[0] = null;
        assertEquals(Controller.OFFLINE, observer.controller(tower, "fixture.use"));
    }

    @Test void candidateScanNeverRequestsAnUnloadedChunkOrReturnsATruncatedSet() {
        Entity[][] entities = {{}};
        var chunk = stub(Chunk.class, (self, method, args) -> switch (method.getName()) {
            case "isEntitiesLoaded" -> true;
            case "getEntities" -> entities[0];
            default -> throw new AssertionError(method);
        });
        var world = stub(World.class, (self, method, args) -> switch (method.getName()) {
            case "isChunkLoaded" -> (int) args[0] == 0 && (int) args[1] == 0;
            case "getChunkAt" -> {
                assertArrayEquals(new Object[]{0, 0}, args);
                yield chunk;
            }
            default -> throw new AssertionError(method);
        });
        var near = UUID.randomUUID();
        entities[0] = new Entity[]{
                zombie(near, EntityType.ZOMBIE, false, new Location(world, 5, 71, 3)),
                zombie(UUID.randomUUID(), EntityType.ZOMBIE, true, new Location(world, 6, 71, 3)),
                zombie(UUID.randomUUID(), EntityType.HUSK, false, new Location(world, 6, 71, 3))
        };
        var origin = new Location(world, 3.5, 71, 3.5);
        assertEquals(List.of(near), PaperCombatProjection.candidates(origin, 8, 1));
        entities[0][2] = zombie(UUID.randomUUID(), EntityType.ZOMBIE, false, new Location(world, 6, 71, 3));
        assertTrue(PaperCombatProjection.candidates(origin, 8, 1).isEmpty());
    }

    private Component voxel(String id, int y) {
        return new Component(id, ComponentKind.BLOCK, worldId, 3, y, 3, "minecraft:air", "minecraft:air", null, null);
    }

    private static Zombie zombie(UUID id, EntityType type, boolean baby, Location location) {
        return stub(Zombie.class, (self, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getType" -> type;
            case "isBaby" -> baby;
            case "isValid" -> true;
            case "isDead" -> false;
            case "getLocation" -> location;
            case "getWorld" -> location.getWorld();
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T stub(Class<T> type, InvocationHandler dispatch) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, dispatch));
    }
}
