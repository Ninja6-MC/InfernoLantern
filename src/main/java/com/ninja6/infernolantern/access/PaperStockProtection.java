package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.structure.BlastImpact.Decision;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Physical authority for the explicitly selected Paper mode without claims authorization. */
final class PaperStockProtection implements PaperNativeAccess.PhysicalAccess {
    private final Server server;

    PaperStockProtection(Server server) {
        this.server = server;
    }

    @Override public boolean allowed(Player actor, PaperNativeAccess.Action action, State before,
                                     Position target, boolean restoring) {
        if (!actor.isOnline() || target == null) return false;
        World world = actor.getWorld();
        GameMode mode = actor.getGameMode();
        return (restoring || mode == GameMode.SURVIVAL || mode == GameMode.CREATIVE)
                && available(world, target.world(), target.x(), target.y(), target.z())
                && (restoring || !spawnProtected(actor, world, target));
    }

    @Override public boolean allowedAutonomous(PaperNativeAccess.Action action, State before,
                                               Position target, boolean restoring) {
        if (target == null || !available(server.getWorld(target.world()), target.world(),
                target.x(), target.y(), target.z())) return false;
        return switch (action) {
            case LIGHT -> true;
            case DEFENCE, DAMAGE, DEFEAT -> before != null && before.tower().form() == Form.EXPANDED
                    && before.tower().position().world().equals(target.world());
            default -> false;
        };
    }

    @Override public PaperBlastProvider.Authority stockBlastAuthority(State before) {
        var permit = new CommitPermit();
        return new PaperBlastProvider.Authority() {
            @Override public Decision protection(State state, Component affected) {
                return available(server.getWorld(affected.world()), affected.world(), affected.x(), affected.y(),
                        affected.z()) ? Decision.ALLOW : Decision.UNKNOWN;
            }

            @Override public boolean mayMutate(State state, boolean restoring) {
                Position base = state.tower().position();
                if (!before.equals(state) || base == null) return false;
                World world = server.getWorld(base.world());
                return available(world, base.world(), base.x(), base.y(), base.z())
                        && state.components().stream().allMatch(component ->
                        available(world, component.world(), component.x(), component.y(), component.z()));
            }

            @Override public CommitPermit permit() {
                return permit;
            }
        };
    }

    private boolean spawnProtected(Player actor, World world, Position target) {
        int radius = server.getSpawnRadius();
        if (radius <= 0 || world.getEnvironment() != World.Environment.NORMAL || actor.isOp()
                || server.getOperators().isEmpty()) return false;
        Location spawn = world.getSpawnLocation();
        return Math.abs((long) target.x() - spawn.getBlockX()) <= radius
                && Math.abs((long) target.z() - spawn.getBlockZ()) <= radius;
    }

    private static boolean available(World world, UUID expected, int x, int y, int z) {
        return world != null && expected.equals(world.getUID()) && y >= world.getMinHeight()
                && y < world.getMaxHeight() && world.isChunkLoaded(x >> 4, z >> 4)
                && world.getWorldBorder().isInside(new Location(world, x + 0.5, y + 0.5, z + 0.5));
    }
}
