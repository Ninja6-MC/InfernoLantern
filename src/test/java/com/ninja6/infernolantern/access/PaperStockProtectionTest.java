package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.structure.BlastImpact.Decision;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.ninja6.infernolantern.access.PaperNativeAccess.Action.PLACE;
import static org.junit.jupiter.api.Assertions.*;

class PaperStockProtectionTest {
    private final UUID worldId = UUID.randomUUID();
    private final Position base = new Position(worldId, 33, 64, 34, "north");
    private final Position spawn = new Position(worldId, 0, 64, 0, "north");
    private boolean loaded = true;
    private boolean withinBorder = true;
    private boolean operator;
    private GameMode mode = GameMode.SURVIVAL;
    private final World world = proxy(World.class, (self, method, args) -> switch (method.getName()) {
        case "getUID" -> worldId;
        case "getMinHeight" -> -64;
        case "getMaxHeight" -> 320;
        case "getEnvironment" -> World.Environment.NORMAL;
        case "getSpawnLocation" -> new Location((World) self, 0, 64, 0);
        case "isChunkLoaded" -> loaded;
        case "getWorldBorder" -> proxy(WorldBorder.class, (ignored, borderMethod, borderArgs) -> {
            if (borderMethod.getName().equals("isInside")) return withinBorder;
            throw new AssertionError(borderMethod);
        });
        default -> throw new AssertionError(method);
    });
    private final ServicesManager services = proxy(ServicesManager.class, (self, method, args) -> {
        if (method.getName().equals("getRegistrations")) return List.of();
        throw new AssertionError(method);
    });
    private final Server server = proxy(Server.class, (self, method, args) -> switch (method.getName()) {
        case "getServicesManager" -> services;
        case "getWorld" -> worldId.equals(args[0]) ? world : null;
        case "getSpawnRadius" -> 10;
        case "getOperators" -> Set.of("configured operator");
        default -> throw new AssertionError(method);
    });
    private final Player player = proxy(Player.class, (self, method, args) -> switch (method.getName()) {
        case "isOnline" -> true;
        case "getWorld" -> world;
        case "getGameMode" -> mode;
        case "isOp" -> operator;
        default -> throw new AssertionError(method);
    });

    @Test void explicitStockModeSuppliesPlayerAccessWhileMissingNamedAccessStaysClosed() {
        var stock = PaperNamedProtection.stockPaper(server);
        var missing = new PaperNamedProtection(services, "ClaimsAdapter");
        assertTrue(stock.usesStockPaper());
        assertTrue(stock.allowed(player, PLACE, null, base, false));
        assertFalse(missing.allowed(player, PLACE, null, base, false));
        assertNull(missing.stockBlastAccess());
        assertFalse(stock.allowed(player, PLACE, null, spawn, false));
        operator = true;
        assertTrue(stock.allowed(player, PLACE, null, spawn, false));
        mode = GameMode.ADVENTURE;
        assertFalse(stock.allowed(player, PLACE, null, base, false));
        mode = GameMode.SURVIVAL;
        withinBorder = false;
        assertFalse(stock.allowed(player, PLACE, null, base, false));
        withinBorder = true;
        loaded = false;
        assertFalse(stock.allowed(player, PLACE, null, base, false));
    }

    @Test void builtInBlastAuthorityRechecksTheExactManifestAndCurrentPhysicalBounds() {
        var tower = new Tower(UUID.randomUUID(), "fixture", 20, 100, Form.COMPACT, 1, 2, null, base,
                true, false, 0, 0);
        var block = new Component("base", ComponentKind.BLOCK, worldId, base.x(), base.y(), base.z(),
                "minecraft:air", "minecraft:iron_block", null, null);
        var state = new State(tower, null, List.of(block));
        var access = PaperNamedProtection.stockPaper(server).stockBlastAccess();
        var authority = access.authority().apply(state);
        assertTrue(access.current().getAsBoolean());
        assertEquals(Decision.ALLOW, authority.protection(state, block));
        assertTrue(authority.mayMutate(state, false));
        assertTrue(authority.mayMutate(state, true));
        withinBorder = false;
        assertEquals(Decision.UNKNOWN, authority.protection(state, block));
        assertFalse(authority.mayMutate(state, false));
        assertFalse(authority.mayMutate(state, true));
    }

    @Test void stockAutonomousCombatNeedsAnExpandedTowerAndCurrentWorldBounds() {
        var block = new Component("base", ComponentKind.BLOCK, worldId, base.x(), base.y(), base.z(),
                "minecraft:air", "minecraft:iron_block", null, null);
        var controller = UUID.randomUUID();
        var expanded = new Tower(UUID.randomUUID(), "fixture", 20, 100, Form.EXPANDED, 1, 2, controller, base,
                true, true, 0, 0);
        var compact = new Tower(expanded.id(), "fixture", 20, 100, Form.COMPACT, 1, 3, null, base,
                true, true, 0, 0);
        var stock = PaperNamedProtection.stockPaper(server).autonomousAccess();
        for (var action : List.of(PaperNativeAccess.Action.DEFENCE, PaperNativeAccess.Action.DAMAGE,
                PaperNativeAccess.Action.DEFEAT)) {
            assertTrue(stock.allowed(action, new State(expanded, null, List.of(block)), base, false));
            assertFalse(stock.allowed(action, new State(compact, null, List.of(block)), base, false));
        }
        withinBorder = false;
        assertFalse(stock.allowed(PaperNativeAccess.Action.DAMAGE, new State(expanded, null, List.of(block)), base, false));
        assertNull(new PaperNamedProtection(services, "Missing").autonomousAccess());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
