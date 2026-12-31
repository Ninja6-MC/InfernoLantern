package com.ninja6.infernolantern.load;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.ninja6.infernolantern.catalog.CatalogConfig.HeadFluid;
import com.ninja6.infernolantern.catalog.CatalogConfig.WorldRef;
import com.ninja6.infernolantern.catalog.CatalogConfig.Dimension;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.combat.ZombieCombat;
import com.ninja6.infernolantern.combat.ZombieCombat.*;
import com.ninja6.infernolantern.health.TowerHealth;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import org.bukkit.Bukkit;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Isolated synthetic deployments. Never registers a gameplay listener or places blocks. */
public final class LoadProbe extends JavaPlugin implements Listener, WorldScheduler, WorldPort {
    private static final int TOWERS = 32;
    private static final int WARMUP = 100;
    private static final int SAMPLES = 200;
    private static final int VISITS = 4;
    private static final int LIMIT = 128;
    private static final int PARTICLES = 12;
    private final UUID controller = UUID.randomUUID();
    private final List<Candidate> shared = IntStream.rangeClosed(1, LIMIT)
            .mapToObj(i -> new Candidate(new UUID(0, i), i)).toList();
    private final List<Sample> samples = new ArrayList<>();
    private final Queue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final Set<UUID> activeTargets = new HashSet<>();
    private final Set<UUID> observed = new HashSet<>();
    private SqliteRepository repository;
    private CatalogService catalog;
    private CatalogService.Snapshot settings;
    private ZombieCombat combat;
    private World world;
    private UUID worldId;
    private int ticks, scans, attacks;
    private long elapsed;
    private BukkitTask task;

    @Override public void onEnable() {
        if (!Boolean.getBoolean("infernolantern.disposableLoadProbe")) return;
        world = Bukkit.getWorlds().getFirst();
        worldId = world.getUID();
        try {
            Files.createDirectories(getDataFolder().toPath());
            var file = Files.createTempDirectory(getDataFolder().toPath(), "run-").resolve("probe.db");
            repository = await(SqliteRepository.open(file, 256));
            catalog = new CatalogService(repository, this, definition -> {},
                    ready -> CompletableFuture.completedFuture(null));
            settings = await(catalog.reload(config())).snapshot();
            var rows = new ArrayList<TowerSnapshot>();
            for (int i = 0; i < TOWERS; i++) rows.add(placed(i));
            combat = new ZombieCombat(repository, catalog, this,
                    (snapshot, row, hit, access) -> { throw new AssertionError("Unexpected melee"); },
                    this, () -> {
                        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Wrong owner");
                    }, System::currentTimeMillis, VISITS, LIMIT, 16);
            rows.forEach(row -> combat.track(row, settings, new Settings(Mode.NORMAL, 16, 1, 10)));
            getServer().getPluginManager().registerEvents(this, this);
            task = Bukkit.getScheduler().runTaskTimer(this, this::step, 20, 1);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot seed load fixture", failure);
        }
    }

    private void step() {
        scans = attacks = 0;
        long start = System.nanoTime();
        try {
            dispatch();
        } catch (RuntimeException | Error failure) {
            task.cancel();
            HandlerList.unregisterAll((Listener) this);
            throw failure;
        }
        elapsed = System.nanoTime() - start;
    }

    private void dispatch() {
        for (int n = completions.size(); n > 0; n--) completions.remove().run();
        // Overlapping removal burst forces all deployments to compete for the same targets.
        if (++ticks % 20 == 0) {
            List.copyOf(activeTargets).forEach(combat::zombieGone);
            activeTargets.clear();
        }
        combat.tick(ticks);
    }

    @EventHandler public void end(ServerTickEndEvent event) {
        if (ticks <= WARMUP) return;
        samples.add(new Sample(event.getTickDuration(), elapsed / 1e6, scans, attacks, repository.queuedRequests()));
        if (samples.size() != SAMPLES) return;
        task.cancel();
        HandlerList.unregisterAll((Listener) this);
        int maxScans = samples.stream().mapToInt(Sample::scans).max().orElseThrow();
        int maxAttacks = samples.stream().mapToInt(Sample::attacks).max().orElseThrow();
        int beams = samples.stream().mapToInt(Sample::attacks).sum();
        if (beams == 0 || maxScans > VISITS || maxAttacks > VISITS || observed.size() != TOWERS) {
            throw new IllegalStateException("Empty, incomplete or over-budget fixture");
        }
        getLogger().info("LOAD_RESULT ticks=" + SAMPLES + " towers=" + observed.size()
                + " tick_ms=" + distribution(samples.stream().mapToDouble(Sample::tick).sorted().toArray())
                + " owner_ms=" + distribution(samples.stream().mapToDouble(Sample::owner).sorted().toArray())
                + " scans=" + samples.stream().mapToInt(Sample::scans).sum() + " peak_scans=" + maxScans
                + " beams=" + beams + " peak_particle_calls=" + maxAttacks * PARTICLES
                + " queue=" + distribution(samples.stream().mapToDouble(Sample::queue).sorted().toArray()));
    }

    private record Sample(double tick, double owner, int scans, int attacks, int queue) {}

    private static String distribution(double[] sorted) {
        return String.format(Locale.ROOT, "%.4f/%.4f/%.4f", sorted[SAMPLES / 2 - 1],
                sorted[SAMPLES * 95 / 100 - 1], sorted[SAMPLES - 1]);
    }

    @Override public void onDisable() {
        if (combat != null) combat.close();
        if (catalog != null) catalog.close();
        if (repository != null) repository.closeAsync().join();
    }

    @Override public <T> CompletableFuture<T> supply(Anchor anchor, Supplier<T> action) {
        var result = new CompletableFuture<T>();
        completions.add(() -> {
            try {
                result.complete(action.get());
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
                throw failure;
            }
        });
        return result;
    }

    @Override public Conditions inspect(TowerSnapshot row) {
        return new Conditions(new WorldRef(worldId, "generic", Dimension.OVERWORLD, false),
                Controller.OFFLINE, HeadFluid.DRY, true);
    }
    @Override public UUID spawnProxy(TowerSnapshot row, UUID lease) { return lease; }
    @Override public void removeProxy(UUID proxy, UUID lease) {}
    @Override public List<Candidate> candidates(TowerSnapshot row, double range, int limit) {
        scans++;
        if (ticks > WARMUP) observed.add(row.state().tower().id());
        if (shared.size() > limit) throw new IllegalStateException("Candidate budget exceeded");
        return shared;
    }
    @Override public boolean reachable(TowerSnapshot row, UUID proxy, UUID zombie, double range) { return true; }
    @Override public boolean allows(Action action, TowerSnapshot row, UUID proxy, UUID zombie) { return true; }
    @Override public boolean hasOwnedTarget(UUID zombie, UUID proxy) { return false; }
    @Override public boolean hasOtherTarget(UUID zombie, UUID proxy) { return false; }
    @Override public void prioritize(UUID zombie, UUID proxy) { throw new AssertionError("Unexpected priority"); }
    @Override public void releaseTarget(UUID zombie, UUID proxy) {}
    @Override public boolean attack(UUID proxy, UUID zombie, double damage) {
        attacks++;
        activeTargets.add(zombie);
        for (int i = 0; i < PARTICLES; i++) {
            world.spawnParticle(Particle.FLAME, i * 0.25, 72, 4, 1, 0, 0, 0, 0);
        }
        return true;
    }
    @Override public TowerHealth.DefeatEffects defeatEffects() { throw new AssertionError("Unexpected defeat"); }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    private TowerSnapshot placed(int x) throws Exception {
        UUID id = UUID.randomUUID();
        UUID operation = UUID.randomUUID();
        await(repository.createTower(new Tower(id, "test", 75, 100, Form.PORTABLE, 1, 0,
                null, null, true, true, 0, 0)));
        Tower deployed = new Tower(id, "test", 75, 100, Form.EXPANDED, 2, 1, controller,
                new Position(worldId, x, 70, 4, "north"), true, true, 0, 0);
        var component = new Component("base", ComponentKind.BLOCK, worldId, x, 70, 4,
                "minecraft:air", "minecraft:barrier[waterlogged=false]", null, null);
        var intent = new Intent(operation, id, 0, 1, 0, "synthetic-placement",
                new State(deployed, null, List.of(component)), new Document(1, "Synthetic placement proof"));
        var admitted = await(repository.beginCatalogIntent(intent, settings.revision()));
        var applied = await(repository.advanceOperation(operation, admitted.rowVersion(), Phase.INTENT, Phase.EFFECTS_APPLIED, "Synthetic proof"));
        await(repository.completeOperation(operation, applied.rowVersion(), "Synthetic result"));
        return await(repository.tower(id)).orElseThrow();
    }

    private static Map<String, ?> config() {
        return Map.of("schema", 1, "variants", Map.of("test", Map.of(
                "player-switches", Map.of("light", true, "defence", true),
                "capabilities", Map.of("defence", true), "light-level", 15, "maximum-hp", 100,
                "expansion-cooldown-ms", 60_000L,
                "geometry", Map.of("compact-model", "test:compact", "expanded-model", "test:expanded",
                        "width", 1, "height", 3, "depth", 1, "light-x", 0, "light-y", 2, "light-z", 0),
                "repair", Map.of("resources", Map.of("minecraft:iron_ingot", 5), "cooling-ms", 400L))));
    }

}
