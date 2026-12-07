package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.award.PaperAwardInventory;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.ItemToken;
import com.ninja6.infernolantern.item.PaperGroundItems;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import com.ninja6.infernolantern.structure.PaperPistonGuard;
import com.ninja6.infernolantern.structure.PaperStructureEffects;
import com.ninja6.infernolantern.structure.StructureLifecycle;
import com.ninja6.infernolantern.structure.StructureLifecycle.Action;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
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
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** Owner-thread routing for one-cell compact structures in the Java gameplay slice. */
public final class PaperCompactLanterns implements Listener, AutoCloseable {
    private static final String BASE_BLOCK = "minecraft:iron_block";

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
    private final CatalogService catalog;
    private final OverrideSessions sessions;
    private final PaperNativeAccess access;
    private final StructureLifecycle structures;
    private final PaperCompactRepairView repairView;
    private final PaperGroundItems ground;
    private final BiPredicate<Player, String> javaReady;
    private final Function<String, PaperAwardInventory.Appearance> appearance;
    private final PaperNativeAccess.PhysicalAccess protection;
    private final Map<Cell, UUID> placed = new HashMap<>();
    private final Set<Cell> changing = new HashSet<>();
    private final Set<UUID> moving = new HashSet<>();
    private final PaperPistonGuard pistons = new PaperPistonGuard(this::reserved);
    private boolean started;
    private boolean closed;

    public PaperCompactLanterns(JavaPlugin plugin, SqliteRepository repository, WorldScheduler scheduler,
                                CatalogService catalog, OverrideSessions sessions, PaperGroundItems ground,
                                BiPredicate<Player, String> javaReady,
                                Function<String, PaperAwardInventory.Appearance> appearance,
                                PaperNativeAccess.PhysicalAccess protection) {
        this.plugin = Objects.requireNonNull(plugin);
        this.repository = Objects.requireNonNull(repository);
        this.catalog = Objects.requireNonNull(catalog);
        this.sessions = Objects.requireNonNull(sessions);
        this.ground = Objects.requireNonNull(ground);
        this.javaReady = Objects.requireNonNull(javaReady);
        this.appearance = Objects.requireNonNull(appearance);
        this.protection = Objects.requireNonNull(protection);
        this.access = new PaperNativeAccess(sessions, catalog, plugin.getLogger());
        this.structures = new StructureLifecycle(repository, scheduler);
        this.repairView = new PaperCompactRepairView(plugin, repository, catalog, sessions, ground.identity(),
                this::canInspectRepair);
    }

    /** Register before the general marked-item interaction guard. */
    public void start(State resumed) {
        requireOwner();
        if (closed || started) throw new IllegalStateException("Compact routes are already started or closed");
        if (resumed != null) {
            var tower = resumed.tower();
            if (tower.form() != Form.COMPACT) throw new IllegalArgumentException("Expected a compact structure");
            placed.put(cell(tower.position()), tower.id());
        }
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(this, plugin);
        manager.registerEvents(pistons, plugin);
        manager.registerEvents(repairView, plugin);
        started = true;
    }

    /** Include both published structures and cells whose effects may still be changing. */
    public boolean reserved(Cell cell) {
        requireOwner();
        Cell below = new Cell(cell.world(), cell.x(), cell.y() - 1, cell.z());
        return placed.containsKey(cell) || changing.contains(cell)
                || placed.containsKey(below) || changing.contains(below);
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
        if (closed || denied || event.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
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
                || event.useInteractedBlock() == Event.Result.DENY || event.useItemInHand() == Event.Result.DENY) return;
        Cell base = cell(clicked);
        UUID tower = placed.get(base);
        if (tower == null) return;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.HAND && !changing.contains(base)) repairView.open(event.getPlayer(), tower, base);
    }

    private boolean canInspectRepair(OverrideSessions.Session actor, CatalogService.Snapshot settings,
                                     TowerSnapshot row, Cell base) {
        var tower = row.state().tower();
        if (tower.form() != Form.COMPACT || !base.equals(cell(tower.position())) || !tower.id().equals(placed.get(base))
                || !row.mutationReady() || row.state().components().stream().noneMatch(component ->
                        component.kind() == ComponentKind.BLOCK && component.world().equals(base.world()) && component.x() == base.x()
                                && component.y() == base.y() && component.z() == base.z()
                                && BASE_BLOCK.equals(component.expectedState()))) return false;
        return access.repair(actor, settings, row, tower.deploymentRevision(), System.currentTimeMillis(),
                (player, action, state, position, restoring) -> repairBaseAvailable(player, base, row)
                        && protection.allowed(player, action, state, position, restoring)
                        && repairBaseAvailable(player, base, row)).allowed();
    }

    private boolean repairBaseAvailable(Player player, Cell base, TowerSnapshot row) {
        var tower = row.state().tower();
        return !closed && !changing.contains(base) && tower.id().equals(placed.get(base)) && reachable(player, tower.position())
                && javaReady.test(player, tower.variantId())
                && BASE_BLOCK.equals(player.getWorld().getBlockAt(base.x(), base.y(), base.z()).getBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void retrieve(BlockBreakEvent event) {
        Cell cell = cell(event.getBlock());
        if (closed || !reserved(cell)) return;
        event.setCancelled(true);
        UUID tower = placed.get(cell);
        if (tower == null || changing.contains(cell)) return;
        Player player = event.getPlayer();
        var actor = sessions.capture(player);
        if (actor == null) return;
        submit(cell, null, player, actor, tower, Action.BREAK, null);
    }

    private void submit(Cell cell, Position requested, Player player, OverrideSessions.Session actor, UUID tower,
                        Action action, Placement source) {
        if (!moving.add(tower)) return;
        changing.add(cell);
        repository.tower(tower).whenComplete((found, failure) -> owner(() -> {
            if (failure != null || found.isEmpty()) {
                releaseRejected(cell, tower, player);
                return;
            }
            try {
                begin(cell, requested, player, actor, action, source, found.get());
            } catch (RuntimeException unavailable) {
                releaseRejected(cell, tower, player);
            }
        }));
    }

    private void begin(Cell cell, Position requested, Player player, OverrideSessions.Session actor, Action action,
                       Placement source, TowerSnapshot before) {
        var tower = before.state().tower();
        boolean placing = action == Action.PLACE;
        var settings = catalog.current();
        if (!actor.id().equals(sessions.currentSession(player)) || settings.isEmpty()
                || (placing && (tower.form() != Form.PORTABLE || !source.matches(player)
                        || !source.token().equals(ItemLifecycle.token(tower))))
                || (!placing && (tower.form() != Form.COMPACT || !cell.equals(cell(tower.position()))))) {
            releaseRejected(cell, tower.id(), player);
            return;
        }
        String variant = tower.variantId();
        var template = appearance.apply(variant);
        var entry = settings.get().entries().get(variant);
        if (template == null || entry == null) {
            releaseRejected(cell, tower.id(), player);
            return;
        }
        ItemStack model = template.item().clone();
        var meta = model.getItemMeta();
        var compactModel = org.bukkit.NamespacedKey.fromString(entry.definition().geometry().compactModel());
        if (meta == null || compactModel == null) {
            releaseRejected(cell, tower.id(), player);
            return;
        }
        meta.setItemModel(compactModel);
        model.setItemMeta(meta);
        Position base = placing ? requested : tower.position();
        var grant = access.structure(actor, settings.get(), UUID.randomUUID(), before, action, base,
                System.currentTimeMillis(),
                (candidate, kind, state, target, restoring) -> reachable(candidate, target)
                        && protection.allowed(candidate, kind, state, target, restoring)
                        && (restoring || protection.allowed(candidate, kind, state,
                                new Position(target.world(), target.x(), target.y() + 1, target.z(), target.orientation()), false))
                        && reachable(candidate, target) && !closed
                        && (restoring || clearDropSpace(candidate, target)
                                && javaReady.test(candidate, variant) && sourceAvailable(candidate, source)));
        if (grant.isEmpty()) {
            releaseRejected(cell, tower.id(), player);
            return;
        }

        var permit = grant.get();
        var layout = new PaperStructureEffects.Layout(List.of(new PaperStructureEffects.Voxel(0, 0, 0, BASE_BLOCK)),
                List.of(new PaperStructureEffects.Visual(0, 0, 0, new ResourceBytes(model.serializeAsBytes()))));
        int slot = placing ? source.slot() : player.getInventory().getHeldItemSlot();
        var effects = new PaperStructureEffects(player, permit::currentSession, permit, layout, slot,
                template.item(), template.ground(), ground, false);
        structures.execute(permit.request(), effects).whenComplete((result, failure) -> owner(() -> {
            if (failure != null || result.outcome() == StructureLifecycle.Outcome.QUARANTINED) {
                // A physical effect or reservation may remain. Keep direct edits blocked.
                reject(player);
                return;
            }
            if (result.outcome() != StructureLifecycle.Outcome.COMMITTED) {
                releaseRejected(cell, tower.id(), player);
                return;
            }
            if (placing) placed.put(cell, tower.id());
            else placed.remove(cell);
            changing.remove(cell);
            moving.remove(tower.id());
        }));
    }

    private static boolean sourceAvailable(Player player, Placement source) {
        return source == null || source.stillSupports(player)
                && (source.matches(player) || player.getInventory().getItem(source.slot()) == null);
    }

    private static boolean reachable(Player player, Position target) {
        if (!player.isConnected() || !player.isOnline()) return false;
        if (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.CREATIVE) return false;
        World world = player.getWorld();
        if (!world.getUID().equals(target.world()) || target.y() < world.getMinHeight()
                || target.y() >= world.getMaxHeight() || !world.isChunkLoaded(target.x() >> 4, target.z() >> 4)) return false;
        var center = new org.bukkit.Location(world, target.x() + 0.5, target.y() + 0.5, target.z() + 0.5);
        var range = player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE);
        if (!world.getWorldBorder().isInside(center) || range == null) return false;
        var eye = player.getEyeLocation();
        double dx = Math.max(0, Math.abs(eye.getX() - center.getX()) - 0.5);
        double dy = Math.max(0, Math.abs(eye.getY() - center.getY()) - 0.5);
        double dz = Math.max(0, Math.abs(eye.getZ() - center.getZ()) - 0.5);
        return dx * dx + dy * dy + dz * dz <= range.getValue() * range.getValue();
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

    private void releaseRejected(Cell cell, UUID tower, Player player) {
        changing.remove(cell);
        moving.remove(tower);
        reject(player);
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
    public void protectExplosion(EntityExplodeEvent event) {
        event.blockList().removeIf(block -> reserved(cell(block)));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protectExplosion(BlockExplodeEvent event) {
        event.blockList().removeIf(block -> reserved(cell(block)));
    }

    private static Cell cell(Block block) {
        return new Cell(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    private static Cell cell(Position position) {
        return new Cell(position.world(), position.x(), position.y(), position.z());
    }

    @Override public void close() {
        requireOwner();
        closed = true;
        repairView.close();
        structures.close();
        HandlerList.unregisterAll(this);
        HandlerList.unregisterAll(pistons);
    }

    private static void requireOwner() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Compact structures require the Paper owner");
    }
}
