package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.combat.PaperZombieWorld;
import com.ninja6.infernolantern.combat.ZombieCombat.Controller;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Tower;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Zombie;
import org.bukkit.util.BoundingBox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Resolves the native proxy volume and loaded candidate set from the expanded manifest. */
final class PaperCombatProjection {
    private static final int MAX_SCAN_CHUNKS = 256;
    private static final int MAX_SCANNED_ENTITIES = 4096;
    private static final double HALF_WIDTH = 0.3;
    private static final double HEIGHT = 1.95;

    private record Policy(UUID controller, String permission) {}
    private final Server server;
    private final Map<UUID, Policy> denied = new HashMap<>();

    PaperCombatProjection(Server server) {
        this.server = server;
    }

    Controller controller(Tower tower, String extraPermission) {
        var controller = tower.controller();
        if (controller == null) return Controller.UNKNOWN;
        var policy = new Policy(controller, extraPermission);
        try {
            var online = server.getPlayer(controller);
            if (online == null || !online.isOnline()) {
                return policy.equals(denied.get(tower.id())) ? Controller.DENIED : Controller.OFFLINE;
            }
            if (!controller.equals(online.getUniqueId())) return Controller.UNKNOWN;
            if (!online.hasPermission("infernolantern.use")
                    || extraPermission != null && !online.hasPermission(extraPermission)) {
                denied.put(tower.id(), policy);
                return Controller.DENIED;
            }
            denied.remove(tower.id());
            return Controller.ELIGIBLE;
        } catch (RuntimeException unavailable) {
            return Controller.UNKNOWN;
        }
    }

    void forget(UUID tower) {
        denied.remove(tower);
    }

    static PaperZombieWorld.AttackHead head(TowerSnapshot row) {
        var tower = row.state().tower();
        Component head = columnCell(row, tower.position().y() + 2);
        return head == null ? null : new PaperZombieWorld.AttackHead(tower.id(), tower.generation(),
                tower.deploymentRevision(), head);
    }

    private static Component columnCell(TowerSnapshot row, int y) {
        var base = row.state().tower().position();
        return row.state().components().stream()
                .filter(c -> c.kind() == ComponentKind.BLOCK && c.x() == base.x() && c.y() == y && c.z() == base.z())
                .findFirst().orElse(null);
    }

    static boolean proxyFits(TowerSnapshot row, Location origin) {
        var base = row.state().tower().position();
        var world = origin.getWorld();
        if (world == null || !world.getUID().equals(base.world())
                || origin.getBlockX() != base.x() || origin.getBlockY() != base.y() + 1
                || origin.getBlockZ() != base.z()) return false;
        int headY = base.y() + 2;
        if (columnCell(row, origin.getBlockY()) == null || columnCell(row, headY) == null
                || !world.getBlockAt(base.x(), origin.getBlockY(), base.z()).isPassable()
                || !world.getBlockAt(base.x(), headY, base.z()).isPassable()) return false;
        var box = new BoundingBox(origin.getX() - HALF_WIDTH, origin.getY(), origin.getZ() - HALF_WIDTH,
                origin.getX() + HALF_WIDTH, origin.getY() + HEIGHT, origin.getZ() + HALF_WIDTH);
        var manifested = new HashSet<UUID>();
        row.state().components().stream().filter(c -> c.kind() == ComponentKind.ENTITY)
                .map(Component::entity).forEach(manifested::add);
        return world.getNearbyEntities(box, entity -> entity.isValid()
                && !manifested.contains(entity.getUniqueId())).isEmpty();
    }

    static List<UUID> candidates(Location origin, double range, int limit) {
        var world = origin.getWorld();
        int minX = Location.locToBlock(origin.getX() - range) >> 4;
        int maxX = Location.locToBlock(origin.getX() + range) >> 4;
        int minZ = Location.locToBlock(origin.getZ() - range) >> 4;
        int maxZ = Location.locToBlock(origin.getZ() + range) >> 4;
        if (world == null || (maxX - (long) minX + 1) * (maxZ - (long) minZ + 1) > MAX_SCAN_CHUNKS) {
            return List.of();
        }
        double squared = range * range;
        int scanned = 0;
        var selected = new ArrayList<UUID>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x, z)) continue;
                var chunk = world.getChunkAt(x, z);
                if (!chunk.isEntitiesLoaded()) continue;
                var entities = chunk.getEntities();
                scanned += entities.length;
                if (scanned > MAX_SCANNED_ENTITIES) return List.of();
                for (var entity : entities) {
                    if (!(entity instanceof Zombie zombie) || zombie.getType() != EntityType.ZOMBIE
                            || zombie.isBaby() || !zombie.isValid() || zombie.isDead() || zombie.getWorld() != world
                            || zombie.getLocation().distanceSquared(origin) > squared) continue;
                    if (selected.size() >= limit) return List.of();
                    selected.add(zombie.getUniqueId());
                }
            }
        }
        return selected;
    }
}
