package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.health.TargetHealth;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** Private owner-thread audience for the currently targeted native deployment. */
final class PaperTargetHealth implements Listener, AutoCloseable {
    static final double RANGE = 5;
    private static final long SAMPLE_INTERVAL = 5;

    record Selection(Player viewer, Cell base, UUID tower, long revision) {}

    private static final class View {
        private Selection selection;
        private BossBar bar;
        private boolean pending;
    }

    private final JavaPlugin plugin;
    private final SqliteRepository repository;
    private final TargetHealth health;
    private final Function<Player, Selection> select;
    private final BiPredicate<Selection, TowerSnapshot> current;
    private final Map<UUID, View> views = new HashMap<>();
    private BukkitTask task;

    PaperTargetHealth(JavaPlugin plugin, SqliteRepository repository, TargetHealth health,
                      Function<Player, Selection> select, BiPredicate<Selection, TowerSnapshot> current) {
        this.plugin = plugin;
        this.repository = repository;
        this.health = health;
        this.select = select;
        this.current = current;
    }

    void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::update, 1L, SAMPLE_INTERVAL);
    }

    private void update() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            UUID viewer = player.getUniqueId();
            var selected = select.apply(player);
            var view = views.get(viewer);
            if (view == null && selected == null) continue;
            if (view == null) {
                view = new View();
                views.put(viewer, view);
            }
            if (!java.util.Objects.equals(view.selection, selected)) {
                hide(player, view);
                view.selection = selected;
            }
            if (selected != null && !view.pending) request(viewer, view, view.selection);
            else if (selected == null && !view.pending) views.remove(viewer, view);
        }
    }

    private void request(UUID viewer, View view, Selection selected) {
        view.pending = true;
        var audience = new TargetHealth.Audience() {
            private boolean live() {
                Player player = selected.viewer();
                return views.get(viewer) == view && view.selection == selected && player.isOnline()
                        && plugin.getServer().getPlayer(viewer) == player;
            }

            @Override public boolean targets(UUID id, TowerSnapshot row) {
                return id.equals(viewer) && live() && selected.equals(select.apply(selected.viewer()))
                        && row.state().tower().id().equals(selected.tower())
                        && row.state().tower().deploymentRevision() == selected.revision() && current.test(selected, row);
            }

            @Override public void display(UUID id, TargetHealth.Sample sample) {
                if (!id.equals(viewer) || !live()) return;
                if (sample == null) hide(selected.viewer(), view);
                else show(selected.viewer(), view, sample);
            }
        };
        repository.tower(selected.tower()).thenCompose(found -> found
                .map(row -> health.show(viewer, row, audience))
                .orElseGet(() -> java.util.concurrent.CompletableFuture.completedFuture(false)))
                .whenComplete((visible, failure) -> {
                    if (!plugin.isEnabled()) return;
                    try {
                        plugin.getServer().getScheduler().runTask(plugin, () -> {
                            if (views.get(viewer) != view) return;
                            view.pending = false;
                            if (view.selection == selected && (failure != null || !Boolean.TRUE.equals(visible))) {
                                hide(selected.viewer(), view);
                            }
                        });
                    } catch (org.bukkit.plugin.IllegalPluginAccessException stopped) {
                        // The owner clears all current displays on shutdown.
                    }
                });
    }

    private static void show(Player player, View view, TargetHealth.Sample sample) {
        Component label = Component.text("Lantern HP " + number(sample.current()) + " / " + number(sample.maximum()));
        float fill = (float) Math.clamp(sample.current() / sample.maximum(), 0, 1);
        if (view.bar == null) {
            view.bar = BossBar.bossBar(label, fill, BossBar.Color.RED, BossBar.Overlay.PROGRESS);
            player.showBossBar(view.bar);
        } else {
            view.bar.name(label);
            view.bar.progress(fill);
        }
    }

    private static String number(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toString();
    }

    private static void hide(Player player, View view) {
        if (view.bar == null) return;
        player.hideBossBar(view.bar);
        view.bar = null;
    }

    static boolean visible(World world, Location eye, Vector direction, double distance, Set<Cell> footprint) {
        var end = eye.toVector().add(direction.clone().multiply(distance));
        if (!loadedRay(world, eye.toVector(), end)) return false;
        var hit = world.rayTraceBlocks(eye, direction, distance, FluidCollisionMode.NEVER, true);
        if (hit == null) return true;
        var block = hit.getHitBlock();
        return block != null && footprint.contains(new Cell(world.getUID(), block.getX(), block.getY(), block.getZ()));
    }

    static boolean loadedRay(World world, Vector start, Vector end) {
        int minX = Math.min(start.getBlockX(), end.getBlockX()) >> 4;
        int maxX = Math.max(start.getBlockX(), end.getBlockX()) >> 4;
        int minZ = Math.min(start.getBlockZ(), end.getBlockZ()) >> 4;
        int maxZ = Math.max(start.getBlockZ(), end.getBlockZ()) >> 4;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x, z)) return false;
            }
        }
        return true;
    }

    static double intersection(Vector eye, Vector direction, Set<Cell> footprint, double limit) {
        double nearest = Double.POSITIVE_INFINITY;
        for (Cell cell : footprint) {
            var voxel = new BoundingBox(cell.x(), cell.y(), cell.z(), cell.x() + 1, cell.y() + 1, cell.z() + 1);
            var hit = voxel.rayTrace(eye, direction, Math.sqrt(limit));
            if (hit != null) nearest = Math.min(nearest, eye.distanceSquared(hit.getHitPosition()));
        }
        return nearest;
    }

    @EventHandler public void quit(PlayerQuitEvent event) { clear(event.getPlayer()); }

    @EventHandler public void changedWorld(PlayerChangedWorldEvent event) { clear(event.getPlayer()); }

    private void clear(Player player) {
        var view = views.remove(player.getUniqueId());
        if (view != null) hide(player, view);
    }

    @Override public void close() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        for (Player player : plugin.getServer().getOnlinePlayers()) clear(player);
        views.clear();
    }
}
