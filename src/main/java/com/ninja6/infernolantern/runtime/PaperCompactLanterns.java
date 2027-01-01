package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.access.PaperNamedProtection;
import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.award.PaperAwardInventory;
import com.ninja6.infernolantern.catalog.CatalogConfig;
import com.ninja6.infernolantern.catalog.CatalogConfig.Geometry;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.catalog.LightReconciler;
import com.ninja6.infernolantern.catalog.PaperLightEffects;
import com.ninja6.infernolantern.catalog.PaperWorldRef;
import com.ninja6.infernolantern.combat.PaperZombieWorld;
import com.ninja6.infernolantern.combat.ZombieCombat;
import com.ninja6.infernolantern.health.TargetHealth;
import com.ninja6.infernolantern.health.TowerHealth;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.ItemToken;
import com.ninja6.infernolantern.item.PaperGroundItems;
import com.ninja6.infernolantern.repair.PaperRepairSlotProvider;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryException;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.RepositoryRecords.VariantStatus;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.PaperEventOrder;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import com.ninja6.infernolantern.structure.PaperStockPlacement;
import com.ninja6.infernolantern.structure.PaperFluidGuard;
import com.ninja6.infernolantern.structure.PaperPistonGuard;
import com.ninja6.infernolantern.structure.PaperStructureEffects;
import com.ninja6.infernolantern.structure.StructureLifecycle;
import com.ninja6.infernolantern.structure.StructureLifecycle.Action;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Zombie;
import org.bukkit.ExplosionResult;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/** Owner-thread routing for journaled Java lantern structures. */
public final class PaperCompactLanterns implements Listener, AutoCloseable {
    private static final String BASE_BLOCK = "minecraft:iron_block";

    private record Placed(UUID tower, Form form, long revision, Set<Cell> footprint) {}

    private record Placement(int slot, ItemToken token, byte[] source, Cell support, String supportState) {
        boolean matches(Player player) {
            ItemStack item = player.getInventory().getItem(slot);
            return player.getInventory().getHeldItemSlot() == slot && item != null
                    && Arrays.equals(source, item.serializeAsBytes());
        }

        boolean stillSupports(Player player) {
            World world = player.getWorld();
            return support.world().equals(world.getUID()) && world.isChunkLoaded(support.x() >> 4, support.z() >> 4)
                    && supportState.equals(world.getBlockAt(support.x(), support.y(), support.z()).getBlockData().getAsString());
        }
    }

    private final JavaPlugin plugin;
    private final SqliteRepository repository;
    private final WorldScheduler scheduler;
    private final CatalogService catalog;
    private final OverrideSessions sessions;
    private final PaperNativeAccess access;
    private final StructureLifecycle structures;
    private final LightReconciler lighting;
    private final TowerHealth health;
    private final PaperTargetHealth targetHealth;
    private final PaperZombieWorld zombieWorld;
    private final ZombieCombat zombieCombat;
    private final PaperCombatProjection combatProjection;
    private final Set<UUID> combatDamage = new HashSet<>();
    private record HealthWork(Placed projection, Set<Cell> footprint, World world, Cell base,
                              boolean ticket, CommitPermit lifetime, long catalogRevision) {
        void release(JavaPlugin plugin) {
            lifetime.revoke();
            if (ticket) world.removePluginChunkTicket(base.x() >> 4, base.z() >> 4, plugin);
        }
    }
    private final Map<UUID, HealthWork> healthWork = new HashMap<>();
    private record LightWork(CompletableFuture<Void> finished, World world, Cell base, boolean ticket) {
        void release(JavaPlugin plugin) {
            if (ticket) world.removePluginChunkTicket(base.x() >> 4, base.z() >> 4, plugin);
            finished.complete(null);
        }
    }
    private final Map<UUID, LightWork> lightWork = new HashMap<>();
    private final PaperRepairAnchorCapture repairAnchors;
    private final PaperCompactRepairView repairView;
    private final PaperGroundItems ground;
    private final BiPredicate<Player, String> javaReady;
    private final Function<String, PaperAwardInventory.Appearance> appearance;
    private final PaperNamedProtection protection;
    private final Map<Cell, Placed> placed = new HashMap<>();
    private final Map<Cell, Placed> reserved = new HashMap<>();
    private final Set<Cell> changing = new HashSet<>();
    private final Set<Cell> fluidClearance = new HashSet<>();
    private final Set<UUID> moving = new HashSet<>();
    private record StockBlastCapture(RegisteredListener[] listeners, Map<Cell, String> initial,
                                     PaperNamedProtection.StockBlastAccess access) {}
    private record StockBlast(PaperStockBlast.Exposure exposure, PaperNamedProtection.StockBlastAccess access) {}
    private record GuardedStockBlast(StockBlast stock, RegisteredListener[] listeners, boolean cancelled) {}
    private record CapturedBlast(Cell base, Placed projection, World world, CatalogService.Snapshot settings,
                                 PaperNamedProtection.BlastObservation proof, StockBlast stock,
                                 boolean cancelled, long time) {}
    private final Map<Event, StockBlastCapture> stockBlastCaptures = new IdentityHashMap<>();
    private final Map<Event, GuardedStockBlast> stockBlasts = new IdentityHashMap<>();
    private final Set<UUID> pendingBlastReads = new HashSet<>();
    private final Map<UUID, NativeBlastQueue<CapturedBlast>> pendingBlasts = new HashMap<>();
    private final PaperFluidGuard fluids = new PaperFluidGuard(this::reserved, this::allowsFluidChanges,
            this::fluidTemporarilyHeld);
    private final PaperPistonGuard pistons = new PaperPistonGuard(this::reserved);
    private boolean started;
    private boolean closed;
    private boolean capacityReported;

    public PaperCompactLanterns(JavaPlugin plugin, SqliteRepository repository, WorldScheduler scheduler,
                                CatalogService catalog, OverrideSessions sessions, PaperGroundItems ground,
                                BiPredicate<Player, String> javaReady,
                                Function<String, PaperAwardInventory.Appearance> appearance,
                                PaperNamedProtection protection, BooleanSupplier paymentAvailable,
                                PaperRepairSlotProvider slots, GroundPolicy groundPolicy, Executor io) {
        this.plugin = Objects.requireNonNull(plugin);
        this.repository = Objects.requireNonNull(repository);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.catalog = Objects.requireNonNull(catalog);
        this.sessions = Objects.requireNonNull(sessions);
        this.ground = Objects.requireNonNull(ground);
        this.javaReady = Objects.requireNonNull(javaReady);
        this.appearance = Objects.requireNonNull(appearance);
        this.protection = Objects.requireNonNull(protection);
        this.access = new PaperNativeAccess(sessions, catalog, plugin.getLogger());
        this.structures = new StructureLifecycle(repository, scheduler);
        this.lighting = new LightReconciler(repository, scheduler);
        this.health = new TowerHealth(repository, catalog, scheduler, structures, System::currentTimeMillis);
        this.combatProjection = new PaperCombatProjection(plugin.getServer());
        this.zombieWorld = new PaperZombieWorld(new PaperZombieWorld.Access() {
            @Override public PaperZombieWorld.Inspection inspect(TowerSnapshot row) {
                return inspectCombat(row);
            }

            @Override public boolean allows(ZombieCombat.Action action, TowerSnapshot row, Villager proxy, Zombie target) {
                return authorizeCombat(action, row, proxy, target);
            }

            @Override public boolean proxyFits(TowerSnapshot row, Location origin) {
                return combatWorld(row) == origin.getWorld() && PaperCombatProjection.proxyFits(row, origin);
            }

            @Override public List<UUID> candidates(TowerSnapshot row, Location origin, double range, int limit) {
                return combatWorld(row) == origin.getWorld()
                        ? PaperCombatProjection.candidates(origin, range, limit) : List.of();
            }

            @Override public TowerHealth.DefeatEffects defeatEffects() {
                throw new IllegalStateException("Native combat must use the owned health route");
            }
        });
        this.zombieCombat = new ZombieCombat(repository, catalog, scheduler, this::combatHit, zombieWorld,
                PaperCompactLanterns::requireOwner, System::currentTimeMillis, 4, 128, 16);
        this.targetHealth = new PaperTargetHealth(plugin, repository, new TargetHealth(repository, scheduler),
                this::healthTarget, (target, row) -> observed(target.base(), row)
                        && !moving.contains(target.tower()) && intact(plugin.getServer().getWorld(target.base().world()), row, null)
                        && javaReady.test(target.viewer(), row.state().tower().variantId()));
        this.repairAnchors = new PaperRepairAnchorCapture(plugin, repository, groundPolicy, io);
        this.repairView = new PaperCompactRepairView(plugin, repository, catalog, sessions, ground.identity(),
                this::canInspectRepair, this::canTransition, this::transition, this::authorizeRepair,
                new PaperCompactRepairView.Switches() {
                    @Override
                    public boolean allowed(OverrideSessions.Session actor, CatalogService.Snapshot settings,
                                           TowerSnapshot row, Cell base, CatalogConfig.Action action) {
                        return access.canSwitch(actor, settings, row, action, switchProtection(settings, row, base));
                    }

                    @Override
                    public CompletableFuture<TowerSnapshot> submit(OverrideSessions.Session actor,
                            CatalogService.Snapshot settings, TowerSnapshot row, Cell base,
                            CatalogConfig.Action action, CommitPermit menu) {
                        boolean value = action == CatalogConfig.Action.LIGHT
                                ? !row.state().tower().light() : !row.state().tower().defence();
                        return access.switchPreference(actor, settings, row, action, value,
                                switchProtection(settings, row, base), menu).handle((saved, failure) ->
                                reconcileLightOnOwner(base).thenApply(ignored -> {
                                    if (failure != null) throw new java.util.concurrent.CompletionException(failure);
                                    return saved;
                                })).thenCompose(result -> result);
                    }
                },
                new RepairService(repository, catalog, scheduler, System::currentTimeMillis, repairAnchors), paymentAvailable, slots, io, protection.isStockPaper());
    }

    /** Register the native interaction routes and guard marked item use. */
    public void start(List<State> resumed) {
        requireOwner();
        if (closed || started) throw new IllegalStateException("Compact routes are already started or closed");
        for (var state : resumed) {
            var tower = state.tower();
            if (tower.form() != Form.COMPACT && tower.form() != Form.EXPANDED) {
                throw new IllegalArgumentException("Expected a placed structure");
            }
            publish(cell(tower.position()), new Placed(tower.id(), tower.form(), tower.deploymentRevision(),
                    blockCells(state)));
            for (var component : state.components()) {
                if (unchangedBlock(component)) fluidClearance.add(componentCell(component));
            }
        }
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(this, plugin);
        manager.registerEvents(protection, plugin);
        manager.registerEvents(fluids, plugin);
        manager.registerEvents(pistons, plugin);
        manager.registerEvents(repairView, plugin);
        started = true;
        targetHealth.start();
        zombieWorld.install(plugin, zombieCombat);
        for (var state : resumed) owner(() -> reconcileDeployed(cell(state.tower().position())));
    }

    @EventHandler
    public void chunkLoaded(ChunkLoadEvent event) {
        reconcileChunk(event.getChunk());
    }

    @EventHandler
    public void entitiesLoaded(EntitiesLoadEvent event) {
        owner(() -> reconcileChunk(event.getChunk()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void combatChunkUnloading(ChunkUnloadEvent event) {
        suspendCombatChunk(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void combatEntitiesUnloading(EntitiesUnloadEvent event) {
        suspendCombatChunk(event.getChunk());
    }

    private void suspendCombatChunk(Chunk chunk) {
        UUID world = chunk.getWorld().getUID();
        int x = chunk.getX(), z = chunk.getZ();
        for (var placedEntry : List.copyOf(placed.entrySet())) {
            Cell base = placedEntry.getKey();
            Placed projection = placedEntry.getValue();
            if (base.world().equals(world) && base.x() >> 4 == x && base.z() >> 4 == z) {
                zombieCombat.untrack(projection.tower(), projection.revision());
            }
        }
    }

    @EventHandler
    public void controllerJoined(PlayerJoinEvent event) {
        // At join, permissions may differ from the last online observation.
        owner(this::catalogChanged);
    }

    public void catalogChanged() {
        requireOwner();
        for (Cell base : List.copyOf(placed.keySet())) reconcileDeployed(base);
    }

    private void reconcileChunk(Chunk chunk) {
        UUID world = chunk.getWorld().getUID();
        int x = chunk.getX(), z = chunk.getZ();
        for (Cell base : List.copyOf(placed.keySet())) {
            if (base.world().equals(world) && base.x() >> 4 == x && base.z() >> 4 == z) reconcileDeployed(base);
        }
    }

    private void reconcileDeployed(Cell base) {
        requireOwner();
        var projection = placed.get(base);
        if (projection == null || projection.form() != Form.EXPANDED || moving.contains(projection.tower())) return;
        var light = lightWork.get(projection.tower());
        if (light != null) {
            light.finished().thenRun(() -> owner(() -> reconcileDeployed(base)));
            return;
        }
        repository.tower(projection.tower()).thenAccept(found -> owner(() -> {
            var row = found.orElse(null);
            if (row == null || placed.get(base) != projection || !observed(base, row)
                    || moving.contains(projection.tower())) return;
            var settings = catalog.current().orElse(null);
            if (settings != null && row.state().tower().hp() == 0) {
                var runningLight = lightWork.get(projection.tower());
                if (runningLight != null) {
                    runningLight.finished().thenRun(() -> owner(() -> reconcileDeployed(base)));
                    return;
                }
                var work = acquireHealth(base, row, settings);
                if (work != null) {
                    health.compactDefeated(settings, row, UUID.randomUUID(), defeated -> defeatEffects(work, settings, defeated))
                            .whenComplete((result, failure) -> owner(() -> finishHealth(work, row, result, failure)));
                    return;
                }
            }
            if (settings != null) trackCombat(base, row, settings);
            reconcileLight(base);
        }));
    }

    private void trackCombat(Cell base, TowerSnapshot row, CatalogService.Snapshot settings) {
        var tower = row.state().tower();
        var entry = settings.entries().get(tower.variantId());
        if (entry == null || entry.status() != VariantStatus.ACTIVE || entry.definition().zombieCombat() == null
                || !entry.definition().defenceAvailable() || tower.hp() <= 0 || !catalog.isPublished(settings)) {
            zombieCombat.untrack(tower.id(), tower.deploymentRevision());
            return;
        }
        if (combatWorld(row) != null && observed(base, row)) {
            zombieCombat.track(row, settings, entry.definition().zombieCombat());
        }
    }

    private void reconcileCombat(UUID tower) {
        repository.tower(tower).thenAccept(found -> owner(() -> {
            var row = found.orElse(null);
            var settings = catalog.current().orElse(null);
            if (row != null && settings != null && row.state().tower().form() == Form.EXPANDED) {
                trackCombat(cell(row.state().tower().position()), row, settings);
            }
        }));
    }

    private World combatWorld(TowerSnapshot row) {
        var tower = row.state().tower();
        if (closed || tower.form() != Form.EXPANDED || !projected(cell(tower.position()), row)
                || (moving.contains(tower.id()) && !combatDamage.contains(tower.id()))
                || pendingBlastReads.contains(tower.id())) return null;
        var base = tower.position();
        var world = plugin.getServer().getWorld(base.world());
        return world != null && available(world, base)
                && world.getChunkAt(base.x() >> 4, base.z() >> 4).isEntitiesLoaded() ? world : null;
    }

    private PaperZombieWorld.Inspection inspectCombat(TowerSnapshot row) {
        var world = combatWorld(row);
        var settings = catalog.current().orElse(null);
        if (world == null || settings == null || !catalog.isPublished(settings)) return null;
        var entry = settings.entries().get(row.state().tower().variantId());
        if (entry == null || entry.definition().zombieCombat() == null) return null;
        return new PaperZombieWorld.Inspection(PaperWorldRef.capture(world),
                combatProjection.controller(row.state().tower(), entry.definition().permission()),
                intact(world, row, null), PaperCombatProjection.head(row));
    }

    private boolean authorizeCombat(ZombieCombat.Action action, TowerSnapshot row, Villager proxy, Zombie target) {
        World world = combatWorld(row);
        if (world == null || proxy.getWorld() != world || target.getWorld() != world
                || (action == ZombieCombat.Action.BEAM && moving.contains(row.state().tower().id()))) return false;
        var tower = row.state().tower();
        var location = target.getLocation();
        var targetBlock = new Position(world.getUID(), location.getBlockX(), location.getBlockY(),
                location.getBlockZ(), tower.position().orientation());
        var nativeAction = action == ZombieCombat.Action.MELEE
                ? PaperNativeAccess.Action.DAMAGE : PaperNativeAccess.Action.DEFENCE;
        var projection = placed.get(cell(tower.position()));
        var authority = protection.autonomousAccess();
        return authority != null && available(world, targetBlock)
                && authority.allowed(nativeAction, row.state(), targetBlock, false)
                && healthProtection(world, projection.footprint(), row.state(), nativeAction, false, authority)
                && combatWorld(row) == world && target.getWorld() == world && target.getLocation().equals(location);
    }

    private CompletableFuture<TowerHealth.DamageResult> combatHit(CatalogService.Snapshot settings,
            TowerSnapshot row, TowerHealth.Damage hit, TowerHealth.DamageAccess source) {
        UUID tower = row.state().tower().id();
        if (!combatDamage.add(tower)) return damageRejected();
        try {
            return damage(settings, row, hit, source).whenComplete((result, failure) ->
                    owner(() -> combatDamage.remove(tower)));
        } catch (RuntimeException failure) {
            combatDamage.remove(tower);
            throw failure;
        }
    }

    /** The source adapter supplies a current, exact non-blast hit and its revocable authorization. */
    CompletableFuture<TowerHealth.DamageResult> damage(CatalogService.Snapshot settings, TowerSnapshot row,
                                                        TowerHealth.Damage hit, TowerHealth.DamageAccess source) {
        requireOwner();
        var tower = row.state().tower();
        if (tower.form() != Form.EXPANDED || tower.hp() <= 0) {
            return CompletableFuture.failedFuture(new IllegalStateException("No ready native damage target"));
        }
        var repair = repairView.confirming(row);
        if (repair != null) return damageDuringRepair(settings, row, hit, source, repair);
        if (!row.mutationReady()) return damageRejected();
        var work = acquireHealth(cell(tower.position()), row, settings);
        if (work == null) return damageRejected();
        return health.damage(settings, row, hit, exact -> {
            if (!healthCurrent(work)) return null;
            var authorized = damageAdmission(work, exact, source.authorize(exact));
            if (authorized == null) return null;
            repairView.invalidate(tower.id());
            return healthCurrent(work) && intact(work.world(), exact, null) ? authorized : null;
        }, UUID.randomUUID(), defeated -> defeatEffects(work, settings, defeated))
                .whenComplete((result, failure) -> owner(() -> finishHealth(work, row,
                        result == null ? null : result.defeat(), null)));
    }

    private CompletableFuture<TowerHealth.DamageResult> damageDuringRepair(CatalogService.Snapshot settings,
            TowerSnapshot requested, TowerHealth.Damage hit, TowerHealth.DamageAccess source, RepairService.Preview repair) {
        var tower = requested.state().tower();
        Cell base = cell(tower.position());
        var anchor = new WorldScheduler.Anchor(base.world(), base.x() >> 4, base.z() >> 4);
        long receivedAt = System.currentTimeMillis();
        return repository.tower(tower.id()).thenCompose(found ->
                scheduler.<CompletableFuture<TowerHealth.DamageResult>>supply(anchor, () -> {
                    var current = found.orElse(null);
                    var entry = settings.entries().get(tower.variantId());
                    if (current == null || !repair.addresses(current) || entry == null
                            || entry.status() != VariantStatus.ACTIVE) {
                        return damageRejected();
                    }
                    var authorized = authorizeRepairHit(settings, requested, current, base, source);
                    if (authorized == null) return damageRejected();
                    var work = acquireHealth(base, current, settings);
                    if (work == null) return damageRejected();
                    var released = repair.interruptForDamage(current);
                    repairView.invalidate(tower.id());
                    return released.thenCompose(ready -> health.damageAt(settings, ready, hit,
                            exact -> damageAdmission(work, exact, authorized), UUID.randomUUID(),
                            defeated -> defeatEffects(work, settings, defeated), receivedAt))
                            .whenComplete((result, failure) -> owner(() -> finishHealth(work, requested,
                                    result == null ? null : result.defeat(), null)));
                })).thenCompose(result -> result);
    }

    private TowerHealth.Admission authorizeRepairHit(CatalogService.Snapshot settings, TowerSnapshot requested,
            TowerSnapshot current, Cell base, TowerHealth.DamageAccess source) {
        var projection = placed.get(base);
        var world = plugin.getServer().getWorld(base.world());
        if (closed || !projected(base, current) || !catalog.isPublished(settings) || world == null) return null;
        var admitted = source.authorize(requested);
        if (admitted == null || !intact(world, current, null)
                || !healthProtection(world, footprint(Set.of(base, above(base)), projection.footprint(), Set.of()),
                        current.state(), PaperNativeAccess.Action.DAMAGE, false)) return null;
        var permit = admitted.permit();
        try {
            if (permit != null) permit.requireValid();
            return placed.get(base) == projection && intact(world, current, null) ? admitted : null;
        } catch (RepositoryException.CommitRevoked revoked) {
            return null;
        }
    }

    private TowerHealth.Admission damageAdmission(HealthWork work, TowerSnapshot row, TowerHealth.Admission source) {
        var authority = protection.autonomousAccess();
        if (source == null || authority == null || !healthCurrent(work)
                || !healthProtection(work.world(), work.footprint(), row.state(), PaperNativeAccess.Action.DAMAGE,
                        false, authority) || !healthCurrent(work) || !intact(work.world(), row, null)) return null;
        CommitPermit permit = CommitPermit.allOf(work.lifetime(), authority.registrationPermit());
        if (source.permit() != null) permit = CommitPermit.allOf(permit, source.permit());
        try {
            permit.requireValid();
            return new TowerHealth.Admission(permit);
        } catch (RepositoryException.CommitRevoked revoked) {
            return null;
        }
    }

    private static CompletableFuture<TowerHealth.DamageResult> damageRejected() {
        return CompletableFuture.failedFuture(new RepositoryException.Conflict("Native damage target or access changed"));
    }

    private HealthWork acquireHealth(Cell base, TowerSnapshot row, CatalogService.Snapshot settings) {
        var tower = row.state().tower();
        var projection = placed.get(base);
        var world = plugin.getServer().getWorld(base.world());
        if (closed || !projected(base, row) || !catalog.isPublished(settings) || world == null
                || !available(world, tower.position()) || !world.getChunkAt(base.x() >> 4, base.z() >> 4).isEntitiesLoaded()
                || lightWork.containsKey(tower.id()) || moving.contains(tower.id())
                || pendingBlastReads.contains(tower.id())) return null;
        var footprint = footprint(Set.of(base, above(base)), projection.footprint(), Set.of());
        if (conflict(footprint, Set.of(), projection)) return null;
        boolean ticket = world.addPluginChunkTicket(base.x() >> 4, base.z() >> 4, plugin);
        var work = new HealthWork(projection, footprint, world, base, ticket, new CommitPermit(), settings.revision());
        moving.add(tower.id());
        changing.addAll(footprint);
        healthWork.put(tower.id(), work);
        return work;
    }

    private StructureLifecycle.WorldEffects defeatEffects(HealthWork work, CatalogService.Snapshot settings,
                                                          TowerSnapshot defeated) {
        if (!catalog.isPublished(settings) || !intact(work.world(), defeated, null)) return null;
        var tower = defeated.state().tower();
        var entry = settings.entries().get(tower.variantId());
        var template = appearance.apply(tower.variantId());
        var authority = protection.autonomousAccess();
        if (entry == null || template == null || authority == null) return null;
        return new PaperStructureEffects(new PaperStructureEffects.DefeatAccess() {
            @Override public boolean allowed(StructureLifecycle.Request request, State state, boolean restoring) {
                return healthCurrent(work) && healthProtection(work.world(), work.footprint(), state,
                        PaperNativeAccess.Action.DEFEAT, restoring, authority) && healthCurrent(work);
            }

            @Override public CommitPermit commitPermit() {
                return CommitPermit.allOf(work.lifetime(), authority.registrationPermit());
            }
        }, layout(tower.position(), entry.definition().geometry(), template.item(), false), false);
    }

    private boolean healthProtection(World world, Set<Cell> footprint, State state,
                                     PaperNativeAccess.Action action, boolean restoring) {
        var authority = protection.autonomousAccess();
        return authority != null && healthProtection(world, footprint, state, action, restoring, authority);
    }

    private static boolean healthProtection(World world, Set<Cell> footprint, State state,
            PaperNativeAccess.Action action, boolean restoring, PaperNamedProtection.AutonomousAccess authority) {
        Position base = state.tower().position();
        for (Cell cell : footprint) {
            var target = new Position(cell.world(), cell.x(), cell.y(), cell.z(), base.orientation());
            if (!available(world, target) || !authority.allowed(action, state, target, restoring)) return false;
        }
        return true;
    }

    private boolean healthCurrent(HealthWork work) {
        return !closed && healthWork.get(work.projection().tower()) == work && placed.get(work.base()) == work.projection()
                && plugin.getServer().getWorld(work.base().world()) == work.world()
                && work.world().isChunkLoaded(work.base().x() >> 4, work.base().z() >> 4)
                && work.world().getChunkAt(work.base().x() >> 4, work.base().z() >> 4).isEntitiesLoaded();
    }

    private void finishHealth(HealthWork work, TowerSnapshot observed, StructureLifecycle.Result defeat, Throwable failure) {
        var tower = observed.state().tower();
        if (!healthWork.remove(tower.id(), work)) return;
        work.release(plugin);
        if (failure != null || defeat != null && defeat.outcome() == StructureLifecycle.Outcome.QUARANTINED) {
            plugin.getLogger().warning("Lantern health transition requires review.");
            return;
        }
        if (defeat != null && defeat.outcome() == StructureLifecycle.Outcome.STORAGE_HELD) reportNativeCapacity();
        if (defeat != null && defeat.outcome() == StructureLifecycle.Outcome.COMMITTED) {
            publish(work.base(), new Placed(tower.id(), Form.COMPACT,
                    Math.incrementExact(tower.deploymentRevision()), Set.of(work.base())));
        }
        finishMovement(work.footprint(), tower.id(), () -> {
            var settings = catalog.current().orElse(null);
            if (settings != null && settings.revision() != work.catalogRevision()) reconcileDeployed(work.base());
            else reconcileLight(work.base());
        });
    }

    private PaperTargetHealth.Selection healthTarget(Player viewer) {
        if (!viewer.isOnline() || placed.values().stream().noneMatch(value -> value.form() == Form.EXPANDED)) {
            return null;
        }
        var world = viewer.getWorld();
        var eye = viewer.getEyeLocation();
        var direction = eye.getDirection();
        double limit = PaperTargetHealth.RANGE * PaperTargetHealth.RANGE;
        PaperTargetHealth.Selection selected = null;
        Set<Cell> footprint = Set.of();
        for (var entry : placed.entrySet()) {
            var base = entry.getKey();
            var structure = entry.getValue();
            if (!base.world().equals(world.getUID()) || structure.form() != Form.EXPANDED
                    || moving.contains(structure.tower())) continue;
            double distance = PaperTargetHealth.intersection(eye.toVector(), direction, structure.footprint(), limit);
            if (distance > limit) continue;
            limit = distance;
            footprint = structure.footprint();
            selected = new PaperTargetHealth.Selection(viewer, base, structure.tower(), structure.revision());
        }
        return selected != null && PaperTargetHealth.visible(world, eye, direction, Math.sqrt(limit), footprint)
                ? selected : null;
    }

    private CompletableFuture<Void> reconcileLightOnOwner(Cell base) {
        if (Bukkit.isPrimaryThread()) return reconcileLight(base);
        var result = new CompletableFuture<Void>();
        if (!plugin.isEnabled()) return CompletableFuture.completedFuture(null);
        try {
            plugin.getServer().getScheduler().runTask(plugin, () ->
                    reconcileLight(base).whenComplete((ignored, failure) -> {
                        if (failure == null) result.complete(null);
                        else result.completeExceptionally(failure);
                    }));
        } catch (org.bukkit.plugin.IllegalPluginAccessException stopped) {
            result.complete(null);
        }
        return result;
    }

    private CompletableFuture<Void> reconcileLight(Cell base) {
        requireOwner();
        var structure = placed.get(base);
        World world = plugin.getServer().getWorld(base.world());
        var settings = catalog.current().orElse(null);
        if (closed || structure == null || structure.form() != Form.EXPANDED || moving.contains(structure.tower())
                || pendingBlastReads.contains(structure.tower()) || settings == null || !catalog.isPublished(settings) || world == null
                || !world.isChunkLoaded(base.x() >> 4, base.z() >> 4)
                || !world.getChunkAt(base.x() >> 4, base.z() >> 4).isEntitiesLoaded()) {
            return CompletableFuture.completedFuture(null);
        }
        var previous = lightWork.get(structure.tower());
        if (previous != null) return previous.finished().thenCompose(ignored -> reconcileLightOnOwner(base));
        var work = new LightWork(new CompletableFuture<>(), world, base,
                world.addPluginChunkTicket(base.x() >> 4, base.z() >> 4, plugin));
        lightWork.put(structure.tower(), work);
        var effects = new PaperLightEffects(world,
                (current, expected) -> lightView(base, structure, world, settings, current, expected),
                (before, lightCell) -> authorizedLight(base, structure, world, before, lightCell, true));
        repository.tower(structure.tower()).thenCompose(found -> {
            var row = found.orElse(null);
            if (row == null || !row.mutationReady() || row.state().tower().form() != Form.EXPANDED) {
                return CompletableFuture.completedFuture(LightReconciler.Outcome.NO_CHANGE);
            }
            var request = new LightReconciler.Request(UUID.randomUUID(), structure.tower(), row.rowVersion(),
                    structure.revision(), settings);
            return lighting.reconcile(request, effects);
        }).whenComplete((outcome, failure) -> owner(() -> {
            if (!lightWork.remove(structure.tower(), work)) return;
            var component = effects.preparedComponent();
            if (component != null && placed.get(base) == structure) {
                var voxel = componentCell(component);
                if (outcome == LightReconciler.Outcome.COMMITTED && unchangedBlock(component)) {
                    fluidClearance.add(voxel);
                } else if (failure != null || outcome == LightReconciler.Outcome.QUARANTINED
                        || outcome == LightReconciler.Outcome.COMMITTED) {
                    fluidClearance.remove(voxel);
                }
            }
            if (failure != null || outcome == LightReconciler.Outcome.QUARANTINED) {
                plugin.getLogger().warning("Lantern light reconciliation requires review.");
            }
            if (outcome == LightReconciler.Outcome.STORAGE_HELD) reportNativeCapacity();
            work.release(plugin);
            owner(() -> fluids.retryReleased(plugin.getServer()::getWorld));
            drainBlast(structure.tower());
        }));
        return work.finished();
    }

    private LightReconciler.View lightView(Cell base, Placed projection, World world,
                                           CatalogService.Snapshot settings, TowerSnapshot current, Component expected) {
        var tower = current.state().tower();
        var definition = settings.entries().get(tower.variantId()).definition();
        var cell = LightReconciler.lightCell(current, definition.geometry());
        boolean integrity = intact(world, current, expected);
        var controller = plugin.getServer().getPlayer(tower.controller());
        boolean eligible = controller == null || controller.hasPermission("infernolantern.use")
                && (definition.permission() == null || controller.hasPermission(definition.permission()));
        var observedLight = expected == null ? cell : expected;
        boolean water = unchangedBlock(observedLight)
                ? integrity && world.getBlockAt(observedLight.x(), observedLight.y(), observedLight.z()).getType() == Material.WATER
                : Bukkit.createBlockData(observedLight.originalState()).getMaterial() == Material.WATER;
        boolean fluid = !water || definition.fluids().water().expand();
        var conditions = new CatalogService.Conditions(eligible, fluid, true, false, integrity);
        var worldRef = PaperWorldRef.capture(world);
        // Restoration needs its own permit even when today's policy disables lighting.
        boolean restoring = CatalogService.effective(settings, current, worldRef, conditions).lightLevel() == 0;
        boolean authorized = catalog.isPublished(settings) && authorizedLight(base, projection, world, current, cell, restoring)
                && catalog.isPublished(settings) && (!integrity || intact(world, current, expected));
        return new LightReconciler.View(settings.revision(), worldRef, conditions, authorized);
    }

    private boolean authorizedLight(Cell base, Placed projection, World world, TowerSnapshot row,
                                    Component cell, boolean restoring) {
        var target = new Position(cell.world(), cell.x(), cell.y(), cell.z(), row.state().tower().position().orientation());
        return lightRouteCurrent(base, projection, world, row, target)
                && protection.allowedAutonomous(PaperNativeAccess.Action.LIGHT, row.state(), target, restoring)
                && lightRouteCurrent(base, projection, world, row, target);
    }

    private boolean lightRouteCurrent(Cell base, Placed projection, World world, TowerSnapshot row, Position target) {
        return !closed && placed.get(base) == projection && observed(base, row) && !changing.contains(base)
                && plugin.getServer().getWorld(base.world()) == world && available(world, target);
    }

    private static boolean intact(World world, TowerSnapshot row, Component expectedLight) {
        return intact(world, row, expectedLight, true);
    }

    private static boolean intact(World world, TowerSnapshot row, Component expectedLight, boolean checkClearance) {
        if (world == null) return false;
        var tower = row.state().tower();
        for (var component : row.state().components()) {
            var target = new Position(component.world(), component.x(), component.y(), component.z(), tower.position().orientation());
            if (!available(world, target)) return false;
            if (component.kind() == ComponentKind.BLOCK) {
                Component expected = expectedLight != null && expectedLight.id().equals(component.id())
                        ? expectedLight : component;
                if (unchangedBlock(expected) && !checkClearance) continue;
                if (!matchesTerrain(expected, world.getBlockAt(target.x(), target.y(), target.z()).getBlockData())) {
                    return false;
                }
            } else if (!PaperStructureEffects.componentOwned(world.getEntity(component.entity()), component.world(),
                    tower.id(), tower.deploymentRevision())) return false;
        }
        return true;
    }

    static boolean unchangedBlock(Component component) {
        return component.kind() == ComponentKind.BLOCK && component.originalState().equals(component.expectedState());
    }

    static boolean matchesTerrain(Component component, BlockData actual) {
        return unchangedBlock(component) ? PaperFluidGuard.openTerrain(actual)
                : component.expectedState().equals(actual.getAsString());
    }

    private boolean allowsFluidChanges(Cell cell) {
        requireOwner();
        return fluidClearance.contains(cell) && !fluidTemporarilyHeld(cell);
    }

    private boolean fluidTemporarilyHeld(Cell cell) {
        requireOwner();
        var projection = reserved.get(cell);
        return changing.contains(cell) || projection != null && lightWork.containsKey(projection.tower());
    }

    /** Include both published structures and cells whose effects may still be changing. */
    public boolean reserved(Cell cell) {
        requireOwner();
        return reserved.containsKey(cell) || changing.contains(cell);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void place(PlayerInteractEvent event) {
        ItemStack clicked = event.getItem();
        if (!ground.identity().marked(clicked)) {
            inspectRepair(event);
            return;
        }
        boolean denied = event.useInteractedBlock() == Event.Result.DENY || event.useItemInHand() == Event.Result.DENY;
        event.setCancelled(true);
        Block against = event.getClickedBlock();
        if (closed || denied || !stockEventSettled(event)
                || event.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                || event.getHand() != EquipmentSlot.HAND || against == null) return;
        Player player = event.getPlayer();
        var token = ground.identity().read(clicked);
        var actor = sessions.capture(player);
        BlockFace face = event.getBlockFace();
        if (token.isEmpty() || actor == null || !face.isCartesian() || !against.getType().isSolid()
                || !javaReady.test(player, token.get().variant())) {
            reject(player);
            return;
        }
        Cell cell = new Cell(against.getWorld().getUID(), against.getX() + face.getModX(),
                against.getY() + face.getModY(), against.getZ() + face.getModZ());
        if (reserved(cell)) {
            reject(player);
            return;
        }
        String orientation = player.getFacing().name();
        Position base = new Position(cell.world(), cell.x(), cell.y(), cell.z(), orientation);
        var source = new Placement(player.getInventory().getHeldItemSlot(), token.get(), clicked.serializeAsBytes(),
                cell(against), against.getBlockData().getAsString());
        submit(cell, base, player, actor, token.get().tower(), Action.PLACE, source);
    }

    private void inspectRepair(PlayerInteractEvent event) {
        Block clicked = event.getClickedBlock();
        if (closed || event.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK || clicked == null
                || event.useInteractedBlock() == Event.Result.DENY || event.useItemInHand() == Event.Result.DENY
                || !stockEventSettled(event)) return;
        Cell base = cell(clicked);
        Placed structure = placed.get(base);
        if (structure == null) return;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.HAND && !changing.contains(base)) {
            repairView.open(event.getPlayer(), structure.tower(), base);
        }
    }

    private boolean canInspectRepair(OverrideSessions.Session actor, CatalogService.Snapshot settings,
                                     TowerSnapshot row, Cell base) {
        var tower = row.state().tower();
        if (!observed(base, row)) return false;
        return access.repair(actor, settings, row, tower.deploymentRevision(), System.currentTimeMillis(),
                repairProtection(base, row)).allowed();
    }

    private Optional<RepairService.Access> authorizeRepair(OverrideSessions.Session actor,
            CatalogService.Snapshot settings, TowerSnapshot row, Cell base, CommitPermit menu) {
        var tower = row.state().tower();
        var entry = settings.entries().get(tower.variantId());
        boolean combatConfigured = tower.form() == Form.EXPANDED && entry != null
                && entry.definition().defenceAvailable() && entry.definition().zombieCombat() != null;
        return access.repairAccess(actor, settings, row, System.currentTimeMillis(), repairProtection(base, row), () -> {
            if (moving.contains(tower.id())) return null;
            if (!combatConfigured) return menu;
            var idle = zombieCombat.idle(row);
            return idle == null ? null : CommitPermit.allOf(menu, idle);
        });
    }

    private PaperNativeAccess.PhysicalAccess repairProtection(Cell base, TowerSnapshot row) {
        return (player, action, state, position, restoring) -> repairGeometryAvailable(player, base, row)
                && protection.allowed(player, action, state, position, restoring)
                && repairGeometryAvailable(player, base, row);
    }

    private boolean repairGeometryAvailable(Player player, Cell base, TowerSnapshot row) {
        var tower = row.state().tower();
        return repairBaseAvailable(player, base, row) && !moving.contains(tower.id()) && !lightWork.containsKey(tower.id())
                && (tower.form() == Form.COMPACT || tower.hp() > 0) && intact(player.getWorld(), row, null);
    }

    private boolean repairBaseAvailable(Player player, Cell base, TowerSnapshot row) {
        var tower = row.state().tower();
        return !closed && !changing.contains(base) && observed(base, row) && reachable(player, tower.position())
                && javaReady.test(player, tower.variantId())
                && BASE_BLOCK.equals(player.getWorld().getBlockAt(base.x(), base.y(), base.z()).getBlockData().getAsString());
    }

    private PaperNativeAccess.PhysicalAccess switchProtection(CatalogService.Snapshot settings, TowerSnapshot row, Cell base) {
        return (player, action, state, position, restoring) -> {
            if (lightWork.containsKey(state.tower().id()) || !repairBaseAvailable(player, base, row)
                    || !intact(player.getWorld(), row, null)) return false;
            Position target = position;
            if (action == PaperNativeAccess.Action.LIGHT) {
                var definition = settings.entries().get(state.tower().variantId()).definition();
                var component = LightReconciler.lightCell(row, definition.geometry());
                target = new Position(component.world(), component.x(), component.y(), component.z(), position.orientation());
            }
            return protection.allowed(player, action, state, target, restoring)
                    && repairBaseAvailable(player, base, row) && intact(player.getWorld(), row, null);
        };
    }

    private boolean canTransition(OverrideSessions.Session actor, CatalogService.Snapshot settings,
                                  TowerSnapshot row, Cell base) {
        if (!observed(base, row) || !catalog.isPublished(settings)) return false;
        var previous = placed.get(base);
        UUID tower = row.state().tower().id();
        return allowsTransitionControl(actor, settings, row, base, previous.footprint(),
                cell -> conflict(cell, previous), player -> !lightWork.containsKey(tower)
                        && repairBaseAvailable(player, base, row), access, protection);
    }

    static boolean allowsTransitionControl(OverrideSessions.Session actor, CatalogService.Snapshot settings,
            TowerSnapshot row, Cell base, Set<Cell> previous, Predicate<Cell> conflicts, Predicate<Player> current,
            PaperNativeAccess access, PaperNativeAccess.PhysicalAccess protection) {
        var tower = row.state().tower();
        var entry = settings.entries().get(tower.variantId());
        if (entry == null) return false;
        Action action = tower.form() == Form.COMPACT ? Action.EXPAND : Action.COMPACT;
        Set<Cell> next;
        try {
            next = targetCells(tower.position(), targetVoxels(tower.position(), entry.definition().geometry(),
                    action == Action.EXPAND));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return false;
        }
        Set<Cell> footprint = footprint(Set.of(base, above(base)), previous, next);
        if (footprint.stream().anyMatch(conflicts)) return false;
        return access.structure(actor, settings, UUID.randomUUID(), row, action, tower.position(),
                System.currentTimeMillis(), (player, kind, state, target, restoring) ->
                        current.test(player) && terrainAllowed(player, kind, state, target, restoring, footprint, next,
                                entry.definition().fluids(), protection)
                                && current.test(player) && footprint.stream().noneMatch(conflicts)).isPresent();
    }

    private boolean transition(Player player, OverrideSessions.Session actor, CatalogService.Snapshot settings,
                               TowerSnapshot row, Cell base) {
        if (!observed(base, row) || !catalog.isPublished(settings)) return false;
        var tower = row.state().tower();
        Action action = tower.form() == Form.COMPACT ? Action.EXPAND : Action.COMPACT;
        return submit(base, null, player, actor, tower.id(), action, null, row, settings);
    }

    private boolean observed(Cell base, TowerSnapshot row) {
        return row.mutationReady() && projected(base, row);
    }

    private boolean projected(Cell base, TowerSnapshot row) {
        var structure = placed.get(base);
        var tower = row.state().tower();
        return structure != null && tower.position() != null && base.equals(cell(tower.position()))
                && structure.tower().equals(tower.id()) && structure.form() == tower.form()
                && structure.revision() == tower.deploymentRevision();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void retrieve(BlockBreakEvent event) {
        Cell cell = cell(event.getBlock());
        if (closed || !reserved(cell)) return;
        event.setCancelled(true);
        Placed structure = placed.get(cell);
        if (structure == null || changing.contains(cell) || !stockEventSettled(event)) return;
        Player player = event.getPlayer();
        var actor = sessions.capture(player);
        if (actor == null) return;
        Action action = structure.form() == Form.COMPACT ? Action.BREAK : Action.ADMIN_RECOVER;
        submit(cell, null, player, actor, structure.tower(), action, null);
    }

    private void submit(Cell cell, Position requested, Player player, OverrideSessions.Session actor, UUID tower,
                        Action action, Placement source) {
        submit(cell, requested, player, actor, tower, action, source, null, null);
    }

    private boolean submit(Cell cell, Position requested, Player player, OverrideSessions.Session actor, UUID tower,
                           Action action, Placement source, TowerSnapshot expected, CatalogService.Snapshot settings) {
        var previous = placed.get(cell);
        var initial = Set.of(cell, above(cell));
        if (lightWork.containsKey(tower) || pendingBlastReads.contains(tower) || initial.stream().anyMatch(target -> conflict(target, previous))
                || !moving.add(tower)) return false;
        changing.addAll(initial);
        if (previous != null) zombieCombat.untrack(previous.tower(), previous.revision());
        repository.tower(tower).whenComplete((found, failure) -> owner(() -> {
            if (failure != null || found.isEmpty()
                    || expected != null && (!found.get().equals(expected) || !catalog.isPublished(settings))) {
                releaseRejected(cell, initial, tower, player);
                return;
            }
            begin(cell, requested, player, actor, action, source, found.get(), previous, initial);
        }));
        return true;
    }

    private void begin(Cell cell, Position requested, Player player, OverrideSessions.Session actor, Action action,
                       Placement source, TowerSnapshot before, Placed previous, Set<Cell> initial) {
        var tower = before.state().tower();
        boolean placing = action == Action.PLACE;
        var settings = catalog.current();
        if (!actor.id().equals(sessions.currentSession(player)) || settings.isEmpty()
                || (placing && (tower.form() != Form.PORTABLE || !source.matches(player)
                        || !source.token().equals(ItemLifecycle.token(tower))))
                || (!placing && (previous != placed.get(cell) || !observed(cell, before)))) {
            releaseRejected(cell, initial, tower.id(), player);
            return;
        }
        String variant = tower.variantId();
        var entry = settings.get().entries().get(variant);
        Position base = placing ? requested : tower.position();
        Set<Cell> next;
        Set<Cell> nextClearance;
        Set<Cell> footprint;
        PaperStructureEffects effects;
        PaperNativeAccess.StructureAccess permit;
        try {
            var template = appearance.apply(variant);
            if (template == null || entry == null) {
                releaseRejected(cell, initial, tower.id(), player);
                return;
            }
            var layout = layout(base, entry.definition().geometry(), template.item(), action == Action.EXPAND);
            boolean dropping = action == Action.BREAK || action == Action.ADMIN_RECOVER;
            next = dropping ? Set.of() : targetCells(base, layout.voxels());
            nextClearance = dropping ? Set.of() : targetCells(base, layout.voxels().stream()
                    .filter(voxel -> voxel.replacement() == null).toList());
            footprint = footprint(initial, previous == null ? Set.of() : previous.footprint(), next);
            if (conflict(footprint, initial, previous)) {
                releaseRejected(cell, initial, tower.id(), player);
                return;
            }
            permit = access.structure(actor, settings.get(), UUID.randomUUID(), before, action, base,
                    System.currentTimeMillis(), (candidate, kind, state, target, restoring) ->
                            physical(candidate, kind, state, target, restoring, footprint, variant, source,
                                    placing || dropping, next, entry.definition().fluids())).orElse(null);
            if (permit == null || conflict(footprint, initial, previous)) {
                releaseRejected(cell, initial, tower.id(), player);
                return;
            }
            int slot = placing ? source.slot() : player.getInventory().getHeldItemSlot();
            Block stockSupport = null;
            if (placing && protection.usesStockPaper()) {
                Cell support = source.support();
                stockSupport = player.getWorld().getBlockAt(support.x(), support.y(), support.z());
            }
            effects = new PaperStructureEffects(player, permit::currentSession, permit, layout, slot,
                    template.item(), template.ground(), ground, false, stockSupport);
        } catch (RuntimeException unavailable) {
            releaseRejected(cell, initial, tower.id(), player);
            return;
        }

        changing.addAll(footprint);
        structures.execute(permit.request(), effects).whenComplete((result, failure) -> owner(() -> {
            if (failure != null || result.outcome() == StructureLifecycle.Outcome.QUARANTINED) {
                // A physical effect or reservation may remain. Keep direct edits blocked.
                reject(player);
                return;
            }
            if (result.outcome() == StructureLifecycle.Outcome.STORAGE_HELD) {
                player.sendMessage(reportNativeCapacity());
                finishMovement(footprint, tower.id(), () -> reconcileLight(cell));
                return;
            }
            if (result.outcome() != StructureLifecycle.Outcome.COMMITTED) {
                releaseRejected(cell, footprint, tower.id(), player);
                return;
            }
            if (next.isEmpty()) publish(cell, null);
            else {
                publish(cell, new Placed(tower.id(), action == Action.EXPAND ? Form.EXPANDED : Form.COMPACT,
                        Math.incrementExact(tower.deploymentRevision()), Set.copyOf(next)));
                fluidClearance.addAll(nextClearance);
            }
            finishMovement(footprint, tower.id(), () -> reconcileLight(cell));
        }));
    }

    private boolean conflict(Cell cell, Placed previous) {
        return changing.contains(cell) || reserved.containsKey(cell) && reserved.get(cell) != previous;
    }

    private boolean conflict(Set<Cell> footprint, Set<Cell> initial, Placed previous) {
        return footprint.stream().anyMatch(target -> !initial.contains(target) && conflict(target, previous));
    }

    private void publish(Cell base, Placed structure) {
        var old = placed.remove(base);
        if (old != null) {
            zombieCombat.untrack(old.tower(), old.revision());
            if (structure == null || structure.form() != Form.EXPANDED) combatProjection.forget(old.tower());
            pendingBlasts.remove(old.tower());
            for (Cell cell : old.footprint()) {
                reserved.remove(cell, old);
                fluidClearance.remove(cell);
            }
            reserved.remove(above(base), old);
        }
        if (structure == null) return;
        placed.put(base, structure);
        for (Cell cell : structure.footprint()) reserved.put(cell, structure);
        reserved.put(above(base), structure);
    }

    private boolean physical(Player player, PaperNativeAccess.Action action, State before, Position base,
                             boolean restoring, Set<Cell> footprint, String variant, Placement source,
                             boolean needsClearDropSpace, Set<Cell> next, CatalogConfig.FluidPolicy fluidPolicy) {
        if (closed || !reachable(player, base)
                || !terrainAllowed(player, action, before, base, restoring, footprint, next, fluidPolicy, protection)) {
            return false;
        }
        return !closed && reachable(player, base) && (restoring
                || (!needsClearDropSpace || clearDropSpace(player, base))
                        && javaReady.test(player, variant) && sourceAvailable(player, source));
    }

    private static boolean terrainAllowed(Player player, PaperNativeAccess.Action action, State before, Position base,
            boolean restoring, Set<Cell> footprint, Set<Cell> next, CatalogConfig.FluidPolicy fluidPolicy,
            PaperNativeAccess.PhysicalAccess protection) {
        for (Cell cell : footprint) {
            var target = new Position(cell.world(), cell.x(), cell.y(), cell.z(), base.orientation());
            if ((cell.x() >> 4) != (base.x() >> 4) || (cell.z() >> 4) != (base.z() >> 4)
                    || !available(player.getWorld(), target)
                    || !protection.allowed(player, action, before, target, restoring)) return false;
        }
        return restoring || action != PaperNativeAccess.Action.EXPAND
                || expandableClearance(player.getWorld(), cell(base), next, fluidPolicy);
    }

    private static boolean expandableClearance(World world, Cell base, Set<Cell> footprint,
                                               CatalogConfig.FluidPolicy policy) {
        for (Cell cell : footprint) {
            if (cell.equals(base)) continue;
            if (!world.getUID().equals(cell.world()) || !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) return false;
            var block = world.getBlockAt(cell.x(), cell.y(), cell.z());
            if (block.isEmpty()) continue;
            var data = block.getBlockData();
            if (!PaperFluidGuard.openTerrain(data)) return false;
            if (data.getMaterial() == Material.WATER && !policy.water().expand()
                    || data.getMaterial() == Material.LAVA && !policy.lava().expand()) return false;
        }
        return true;
    }

    private static PaperStructureEffects.Layout layout(Position base, Geometry geometry, ItemStack item,
                                                       boolean expanded) {
        var model = item.clone();
        var meta = model.getItemMeta();
        var key = org.bukkit.NamespacedKey.fromString(expanded ? geometry.expandedModel() : geometry.compactModel());
        if (meta == null || key == null) throw new IllegalArgumentException("Invalid lantern model");
        meta.setItemModel(key);
        model.setItemMeta(meta);
        return new PaperStructureEffects.Layout(targetVoxels(base, geometry, expanded),
                List.of(new PaperStructureEffects.Visual(0, 0, 0, new ResourceBytes(model.serializeAsBytes()))));
    }

    private static List<PaperStructureEffects.Voxel> targetVoxels(Position base, Geometry geometry, boolean expanded) {
        return expanded ? expandedVoxels(base.orientation(), geometry)
                : List.of(new PaperStructureEffects.Voxel(0, 0, 0, BASE_BLOCK));
    }

    private static Set<Cell> targetCells(Position base, List<PaperStructureEffects.Voxel> voxels) {
        var cells = new HashSet<Cell>();
        for (var voxel : voxels) {
            cells.add(new Cell(base.world(), Math.addExact(base.x(), voxel.x()),
                    Math.addExact(base.y(), voxel.y()), Math.addExact(base.z(), voxel.z())));
        }
        return cells;
    }

    private static Set<Cell> footprint(Set<Cell> initial, Set<Cell> previous, Set<Cell> next) {
        var cells = new HashSet<>(initial);
        cells.addAll(previous);
        cells.addAll(next);
        return cells;
    }

    static void validateLightCell(CatalogConfig.Definition definition) {
        var geometry = definition.geometry();
        if (definition.lightAvailable() && geometry.lightX() == 0 && geometry.lightY() == 0 && geometry.lightZ() == 0) {
            throw new IllegalArgumentException("The light voxel must be separate from the solid base");
        }
    }

    static List<PaperStructureEffects.Voxel> expandedVoxels(String orientation, Geometry geometry) {
        var facing = BlockFace.valueOf(orientation.toUpperCase(java.util.Locale.ROOT));
        var result = new ArrayList<PaperStructureEffects.Voxel>();
        for (int x = 0; x < geometry.width(); x++) {
            for (int y = 0; y < geometry.height(); y++) {
                for (int z = 0; z < geometry.depth(); z++) {
                    String replacement = x == 0 && y == 0 && z == 0 ? BASE_BLOCK : null;
                    result.add(switch (facing) {
                        case NORTH -> new PaperStructureEffects.Voxel(x, y, z, replacement);
                        case EAST -> new PaperStructureEffects.Voxel(-z, y, x, replacement);
                        case SOUTH -> new PaperStructureEffects.Voxel(-x, y, -z, replacement);
                        case WEST -> new PaperStructureEffects.Voxel(z, y, -x, replacement);
                        default -> throw new IllegalArgumentException("Invalid lantern orientation");
                    });
                }
            }
        }
        return result;
    }

    private static boolean sourceAvailable(Player player, Placement source) {
        return source == null || source.stillSupports(player)
                && (source.matches(player) || player.getInventory().getItem(source.slot()) == null);
    }

    static boolean reachable(Player player, Position target) {
        if (!player.isConnected() || !player.isOnline()) return false;
        if (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.CREATIVE) return false;
        World world = player.getWorld();
        if (!available(world, target)) return false;
        var center = new org.bukkit.Location(world, target.x() + 0.5, target.y() + 0.5, target.z() + 0.5);
        var range = player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE);
        if (range == null) return false;
        var eye = player.getEyeLocation();
        double dx = Math.max(0, Math.abs(eye.getX() - center.getX()) - 0.5);
        double dy = Math.max(0, Math.abs(eye.getY() - center.getY()) - 0.5);
        double dz = Math.max(0, Math.abs(eye.getZ() - center.getZ()) - 0.5);
        return dx * dx + dy * dy + dz * dz <= range.getValue() * range.getValue();
    }

    private static boolean available(World world, Position target) {
        return world.getUID().equals(target.world()) && target.y() >= world.getMinHeight()
                && target.y() < world.getMaxHeight() && world.isChunkLoaded(target.x() >> 4, target.z() >> 4)
                && world.getWorldBorder().isInside(new org.bukkit.Location(world,
                        target.x() + 0.5, target.y() + 0.5, target.z() + 0.5));
    }

    private static boolean clearDropSpace(Player player, Position target) {
        World world = player.getWorld();
        int y = target.y() + 1;
        return y < world.getMaxHeight() && world.getBlockAt(target.x(), y, target.z()).isEmpty();
    }

    private void owner(Runnable action) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!closed) action.run();
        });
    }

    private void releaseRejected(Cell base, Set<Cell> cells, UUID tower, Player player) {
        finishMovement(cells, tower, () -> reconcileLight(base));
        reject(player);
    }

    private void finishMovement(Set<Cell> footprint, UUID tower, Runnable reconcile) {
        finishMovement(changing, moving, footprint, tower, () -> {
            owner(() -> fluids.retryReleased(plugin.getServer()::getWorld));
            drainBlast(tower);
            if (!pendingBlastReads.contains(tower)) {
                reconcile.run();
                reconcileCombat(tower);
            }
        });
    }

    static void finishMovement(Set<Cell> changing, Set<UUID> moving, Set<Cell> footprint, UUID tower,
                               Runnable reconcile) {
        changing.removeAll(footprint);
        moving.remove(tower);
        // A reload or chunk admission during movement may have skipped this tower.
        reconcile.run();
    }

    private String reportNativeCapacity() {
        String message = RepositoryException.NativeCapacity.MESSAGE;
        if (!capacityReported) {
            capacityReported = true;
            plugin.getLogger().warning(message);
        }
        return message;
    }

    private static void reject(Player player) {
        if (player.isOnline()) player.sendMessage(ItemLifecycle.REJECTION);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (ground.identity().marked(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void dropFromInventory(InventoryClickEvent event) {
        switch (event.getAction()) {
            case DROP_ALL_SLOT, DROP_ONE_SLOT -> {
                if (ground.identity().marked(event.getCurrentItem())) event.setCancelled(true);
            }
            case DROP_ALL_CURSOR, DROP_ONE_CURSOR -> {
                if (ground.identity().marked(event.getCursor())) event.setCancelled(true);
            }
            default -> { }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protectPlace(BlockPlaceEvent event) {
        if (PaperStockPlacement.isProbe(event)) return;
        if (event instanceof BlockMultiPlaceEvent multi) {
            if (multi.getReplacedBlockStates().stream().anyMatch(state -> reserved(cell(state.getBlock()))))
                event.setCancelled(true);
        } else if (reserved(cell(event.getBlockPlaced()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protectEntityChange(EntityChangeBlockEvent event) {
        if (reserved(cell(event.getBlock()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protectVisual(PlayerArmorStandManipulateEvent event) {
        if (PaperStructureEffects.markedVisual(event.getRightClicked())) event.setCancelled(true);
    }

    private boolean stockEventSettled(Event event) {
        return !protection.usesStockPaper()
                || PaperEventOrder.finalMutationListener(event.getHandlers().getRegisteredListeners(), this);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void captureExplosion(EntityExplodeEvent event) {
        captureExplosion(event, event.getLocation().getWorld(), event.getExplosionResult(), event.blockList());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void captureExplosion(BlockExplodeEvent event) {
        captureExplosion(event, event.getBlock().getWorld(), event.getExplosionResult(), event.blockList());
    }

    private void captureExplosion(Event event, World world, ExplosionResult result, List<Block> blocks) {
        if (closed || world == null || reserved.isEmpty() || !PaperStockBlast.destroysBlocks(result)) return;
        var listeners = event.getHandlers().getRegisteredListeners();
        if (!PaperStockBlast.hasFinalBlockEvidence(listeners, this)) return;
        var initial = PaperStockBlast.reservedBlocks(world, blocks, reserved::containsKey);
        if (initial.isEmpty()) return;
        var access = protection.stockBlastAccess();
        if (access != null) stockBlastCaptures.put(event, new StockBlastCapture(listeners, initial, access));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectExplosion(EntityExplodeEvent event) {
        protectExplosion(event, event.getLocation().getWorld(), event.blockList(), event.isCancelled());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectExplosion(BlockExplodeEvent event) {
        protectExplosion(event, event.getBlock().getWorld(), event.blockList(), event.isCancelled());
    }

    private void protectExplosion(Event event, World world, List<Block> blocks, boolean cancelled) {
        var capture = stockBlastCaptures.remove(event);
        Map<Cell, String> exposed = Map.of();
        try {
            if (capture != null && world != null && capture.access().current().getAsBoolean()
                    && Arrays.equals(capture.listeners(), event.getHandlers().getRegisteredListeners())) {
                exposed = PaperStockBlast.reservedBlocks(world, blocks, reserved::containsKey);
            }
        } finally {
            if (!cancelled) blocks.removeIf(block -> reserved(cell(block)));
        }
        if (exposed.isEmpty()) return;
        var exposure = new PaperStockBlast.Exposure(UUID.randomUUID(), capture.initial(), exposed);
        stockBlasts.put(event, new GuardedStockBlast(new StockBlast(exposure, capture.access()),
                capture.listeners(), cancelled));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observeExplosion(EntityExplodeEvent event) {
        observeExplosion(event, event.getLocation().getWorld(), event.blockList(), event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observeExplosion(BlockExplodeEvent event) {
        observeExplosion(event, event.getBlock().getWorld(), event.blockList(), event.isCancelled());
    }

    private void observeExplosion(Event event, World world, List<Block> blocks, boolean cancelled) {
        stockBlastCaptures.remove(event);
        var guarded = stockBlasts.remove(event);
        if (closed || world == null) return;
        requireOwner();
        var stock = confirmedStockBlast(event, world, blocks, cancelled, guarded);
        var settings = catalog.current().orElse(null);
        if (settings == null) return;
        for (var candidate : List.copyOf(placed.entrySet())) {
            Cell base = candidate.getKey();
            Placed projection = candidate.getValue();
            if (!base.world().equals(world.getUID()) || !world.isChunkLoaded(base.x() >> 4, base.z() >> 4)) continue;
            var target = new PaperBlastProvider.Target(projection.tower(), projection.revision(),
                    base, projection.footprint());
            // The observation belongs to this exact callback. World effects begin after
            // the owner returns from native handling and earlier observations settle.
            var proof = protection.observeBlast(event, target);
            if (proof == null && (stock == null || stock.exposure().finalBlocks().keySet().stream()
                    .noneMatch(projection.footprint()::contains))) continue;
            var captured = new CapturedBlast(base, projection, world, settings, proof, stock, cancelled,
                    System.currentTimeMillis());
            var queue = pendingBlasts.computeIfAbsent(projection.tower(), ignored -> new NativeBlastQueue<>());
            UUID explosion = proof == null ? stock.exposure().id() : proof.hit().explosion();
            if (queue.offer(explosion, captured, System.nanoTime())) drainBlast(projection.tower());
        }
    }

    private StockBlast confirmedStockBlast(Event event, World world, List<Block> blocks, boolean cancelled,
                                           GuardedStockBlast guarded) {
        if (guarded == null || cancelled != guarded.cancelled()
                || !Arrays.equals(guarded.listeners(), event.getHandlers().getRegisteredListeners())) return null;
        var remaining = PaperStockBlast.reservedBlocks(world, blocks, reserved::containsKey);
        var expected = cancelled ? guarded.stock().exposure().finalBlocks() : Map.of();
        return remaining.equals(expected) ? guarded.stock() : null;
    }

    private void drainBlast(UUID tower) {
        var queue = pendingBlasts.get(tower);
        if (queue == null || moving.contains(tower) || lightWork.containsKey(tower) || pendingBlastReads.contains(tower)) return;
        var observation = queue.poll(System.nanoTime());
        if (observation == null) return;
        pendingBlastReads.add(tower);
        repository.tower(tower).whenComplete((found, failure) -> owner(() -> {
            pendingBlastReads.remove(tower);
            var captured = observation.evidence();
            if (pendingBlasts.get(tower) == queue && failure == null && found.isPresent()
                    && observation.fresh(System.nanoTime()) && beginBlast(captured, found.get())) return;
            drainBlast(tower);
            if (!pendingBlastReads.contains(tower) && placed.get(captured.base()) == captured.projection()) {
                reconcileDeployed(captured.base());
            }
        }));
    }

    private boolean beginBlast(CapturedBlast captured, TowerSnapshot row) {
        var base = captured.base();
        var projection = captured.projection();
        var world = captured.world();
        var settings = captured.settings();
        long time = captured.time();
        var tower = row.state().tower();
        var definition = settings.entries().get(tower.variantId());
        if (placed.get(base) != projection || plugin.getServer().getWorld(base.world()) != world
                || definition == null || !catalog.isPublished(settings) || !observed(base, row)
                || !intact(world, row, null, false)) return false;
        var config = definition.definition();
        var proof = blastProof(captured, row.state(), config.blast());
        if (proof == null || !proof.registrationCurrent().getAsBoolean()) return false;
        var exposed = blastComponents(row.state(), proof.hit());
        if (exposed.isEmpty()) return false;
        var template = appearance.apply(tower.variantId());
        if (template == null) return false;
        long cooling = config.repair() == null ? 0 : config.repair().coolingMillis();
        var impact = new BlastImpact(proof.hit().explosion(), base.world(), exposed.keySet(), proof.hit().damage(),
                proof.hit().multiplier(), proof.hit().respectProtection(), tower.form() == Form.EXPANDED, time, cooling);
        if (!impact.matches(row.state())) return false;
        var work = acquireHealth(base, row, settings);
        if (work == null) return false;
        var policy = new StructureLifecycle.Policy(settings.revision(), config.expansionPercent(),
                config.expansionCooldownMillis(), time, false);
        var effects = PaperStructureEffects.blast(new PaperStructureEffects.BlastAccess() {
            @Override
            public boolean allowed(StructureLifecycle.Request request, State before) {
                return blastPhysical(work, settings, proof, before, false);
            }

            @Override
            public boolean mayRestore(StructureLifecycle.Request request, State before) {
                return blastPhysical(work, settings, proof, before, true);
            }
        }, template.item(), template.ground(), ground);
        structures.blast(row, policy, impact, effects, (hit, before) -> {
            if (!blastPhysical(work, settings, proof, before, false)) return null;
            try {
                var authority = proof.hit().authority();
                var decisions = new HashMap<String, BlastImpact.Decision>();
                exposed.forEach((id, component) -> {
                    var decision = authority.protection(before, component);
                    if (decision == null) decision = BlastImpact.Decision.UNKNOWN;
                    if (captured.cancelled() && decision == BlastImpact.Decision.ALLOW) decision = BlastImpact.Decision.DENY;
                    decisions.put(id, decision);
                });
                if (!proof.registrationCurrent().getAsBoolean()) return null;
                var permit = CommitPermit.allOf(work.lifetime(), proof.registrationPermit(), authority.permit());
                return new BlastImpact.Observation(impact, decisions, true, true, permit);
            } catch (RuntimeException unavailable) {
                return null;
            }
        }).whenComplete((result, failure) -> owner(() -> finishBlast(work, result, failure)));
        return true;
    }

    private static PaperNamedProtection.BlastObservation blastProof(CapturedBlast captured, State state,
                                                                      CatalogConfig.BlastPolicy policy) {
        if (captured.proof() != null) return captured.proof();
        // A stock observation never supplies entity exposure. An altered visual
        // representation cannot be assumed to remain isolated from that blast.
        for (var component : state.components()) {
            if (component.kind() == ComponentKind.ENTITY
                    && (!(captured.world().getEntity(component.entity()) instanceof org.bukkit.entity.ArmorStand stand)
                    || !stand.isMarker() || !stand.isInvulnerable())) return null;
        }
        var stock = captured.stock();
        try {
            return PaperStockBlast.proof(stock.exposure(), stock.access(), state, policy);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static Map<String, Component> blastComponents(State state, PaperBlastProvider.Hit proof) {
        var matches = new HashMap<String, Component>();
        for (var component : state.components()) {
            boolean exposed = component.kind() == ComponentKind.BLOCK
                    ? proof.exposedBlocks().contains(new Cell(component.world(), component.x(), component.y(), component.z()))
                    : proof.exposedEntities().contains(component.entity());
            if (exposed) matches.put(component.id(), component);
        }
        return matches.size() == proof.exposedBlocks().size() + proof.exposedEntities().size()
                ? Map.copyOf(matches) : Map.of();
    }

    private boolean blastPhysical(HealthWork work, CatalogService.Snapshot settings,
                                  PaperNamedProtection.BlastObservation proof, State before, boolean restoring) {
        try {
            return healthCurrent(work) && (restoring || catalog.isPublished(settings))
                    && proof.registrationCurrent().getAsBoolean()
                    && proof.hit().authority().mayMutate(before, restoring)
                    && proof.registrationCurrent().getAsBoolean() && healthCurrent(work);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void finishBlast(HealthWork work, StructureLifecycle.Result result, Throwable failure) {
        UUID tower = work.projection().tower();
        if (!healthWork.remove(tower, work)) return;
        work.release(plugin);
        if (failure != null || result.outcome() == StructureLifecycle.Outcome.QUARANTINED) {
            plugin.getLogger().warning("Lantern blast transition requires review.");
            return;
        }
        if (result.outcome() == StructureLifecycle.Outcome.STORAGE_HELD) reportNativeCapacity();
        if (result.outcome() == StructureLifecycle.Outcome.COMMITTED) publish(work.base(), null);
        finishMovement(work.footprint(), tower, () -> reconcileDeployed(work.base()));
    }

    private static Cell cell(Block block) {
        return new Cell(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    private static Cell cell(Position position) {
        return new Cell(position.world(), position.x(), position.y(), position.z());
    }

    private static Cell above(Cell cell) {
        return new Cell(cell.world(), cell.x(), Math.incrementExact(cell.y()), cell.z());
    }

    private static Cell componentCell(Component component) {
        return new Cell(component.world(), component.x(), component.y(), component.z());
    }

    private static Set<Cell> blockCells(State state) {
        var cells = new HashSet<Cell>();
        for (var component : state.components()) {
            if (component.kind() == ComponentKind.BLOCK) {
                cells.add(componentCell(component));
            }
        }
        return Set.copyOf(cells);
    }

    @Override public void close() {
        requireOwner();
        closed = true;
        repairAnchors.close();
        repairView.close();
        targetHealth.close();
        zombieWorld.close();
        combatDamage.clear();
        healthWork.values().forEach(work -> work.release(plugin));
        healthWork.clear();
        stockBlastCaptures.clear();
        stockBlasts.clear();
        pendingBlastReads.clear();
        pendingBlasts.clear();
        structures.close();
        lighting.close();
        var pendingLights = List.copyOf(lightWork.values());
        lightWork.clear();
        pendingLights.forEach(work -> work.release(plugin));
        HandlerList.unregisterAll(this);
        HandlerList.unregisterAll(protection);
        HandlerList.unregisterAll(fluids);
        HandlerList.unregisterAll(pistons);
    }

    private static void requireOwner() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Compact structures require the Paper owner");
    }
}
