package com.ninja6.infernolantern.runtime;

import com.destroystokyo.paper.event.player.PlayerReadyArrowEvent;
import com.destroystokyo.paper.event.player.PlayerRecipeBookClickEvent;
import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.access.PaperNamedProtection;
import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.pack.PackPlan;
import com.ninja6.infernolantern.recovery.PaperRecoveryPort.CoverageProof;
import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody.AuthorizedRepair;
import com.ninja6.infernolantern.repository.NativePortableCustody.Checkpoint;
import com.ninja6.infernolantern.repository.RepairPayment.SaveEvidence;
import com.ninja6.infernolantern.repository.RepairPayment.SaveStage;
import com.ninja6.infernolantern.repository.RepositoryException.CommitRevoked;
import com.ninja6.infernolantern.repository.RepositoryRecords.CatalogSnapshot;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.VariantStatus;
import com.ninja6.infernolantern.scheduling.PaperEventOrder;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** One current repair gesture under the retained native startup custody hold. */
final class PaperHeldRepair implements Listener, AutoCloseable {
    private final Consumer<Listener> register;
    private final OverrideSessions sessions;
    private final PaperNamedProtection protection;
    private final Predicate<CatalogSnapshot> catalogCurrent;
    private final Predicate<UUID> startPack;
    private final BiFunction<Player, PackPlan.Models, CommitPermit> readiness;
    private final BooleanSupplier worldCurrent;
    private final BiPredicate<Player, Position> reachable;
    private Scope scope;
    private Player joining;
    private Player online;
    private boolean admitted;
    private CommitPermit playerFence;
    private Attempt attempt;

    private record Scope(Checkpoint checkpoint, CatalogSnapshot saved, CatalogService.Snapshot policy,
                         String databaseHash, CommitPermit owner, Consumer<Boolean> signal) {}
    private record Attempt(UUID session, AuthorizedRepair authorization) {}

    PaperHeldRepair(Server server, Consumer<Listener> register, OverrideSessions sessions,
                    Predicate<CatalogSnapshot> catalogCurrent, Predicate<UUID> startPack,
                    BiFunction<Player, PackPlan.Models, CommitPermit> readiness, BooleanSupplier worldCurrent,
                    BiPredicate<Player, Position> reachable) {
        this.register = register;
        this.sessions = Objects.requireNonNull(sessions);
        this.protection = PaperNamedProtection.stockPaper(server);
        this.catalogCurrent = catalogCurrent;
        this.startPack = startPack;
        this.readiness = readiness;
        this.worldCurrent = worldCurrent;
        this.reachable = reachable;
    }

    boolean catalogCurrent(CatalogSnapshot catalog) { return catalogCurrent.test(catalog); }

    boolean open(Checkpoint checkpoint, CatalogSnapshot catalog, String databaseHash, CommitPermit owner,
                 Consumer<Boolean> signal) {
        if (scope != null || !valid(owner)) return false;
        var policy = CatalogService.decodeStored(catalog);
        var tower = checkpoint.tower().state().tower();
        var entry = policy.entries().get(tower.variantId());
        var payment = checkpoint.interruptedRepair().payment();
        // A stationary expanded repair has no new item or entity representation.
        if (entry == null || entry.status() != VariantStatus.ACTIVE || tower.form() != Form.EXPANDED
                || !payment.contributor().equals(checkpoint.holder())
                || !startPack.test(payment.contributor())) return false;
        scope = new Scope(checkpoint, catalog, policy, databaseHash, owner, signal);
        register.accept(this);
        return true;
    }

    boolean admitLogin(Player player) {
        if (!isContributor(player) || joining != null || admitted) return false;
        // Only the exact Player admitted by the login event can enter the slot fence.
        joining = player;
        return true;
    }

    boolean permitsOnline(Player player) {
        return player == online && playerFence != null && valid(playerFence) && isContributor(player) && liveSlot(player);
    }

    CatalogSnapshot authorizedCatalog(Checkpoint checkpoint) {
        return scope != null && scope.checkpoint().equals(checkpoint) && attempt != null ? scope.saved() : null;
    }

    AuthorizedRepair authorized(Checkpoint checkpoint) {
        if (scope == null || !scope.checkpoint().equals(checkpoint) || attempt == null || online == null
                || !valid(attempt.authorization().permit())) return null;
        var current = sessions.capture(online);
        return current != null && current.id().equals(attempt.session()) && currentAuthority(online, current) != null
                ? attempt.authorization() : null;
    }

    private boolean isContributor(Player player) {
        return scope != null && valid(scope.owner()) && scope.checkpoint().holder().equals(player.getUniqueId());
    }

    private boolean liveSlot(Player player) {
        var payment = scope.checkpoint().interruptedRepair().payment();
        var actual = player.getInventory().getItem(payment.slot());
        var expected = payment.remainder();
        if (expected.size() == 0) return actual == null || actual.isEmpty();
        return actual != null && !actual.isEmpty() && Arrays.equals(expected.copy(), actual.serializeAsBytes());
    }

    private CommitPermit currentAuthority(Player player, OverrideSessions.Session session) {
        if (!permitsOnline(player) || !worldCurrent.getAsBoolean()) return null;
        var checkpoint = scope.checkpoint();
        var tower = checkpoint.tower().state().tower();
        if (!reachable.test(player, tower.position())) return null;
        var entry = scope.policy().entries().get(tower.variantId());
        var packPermit = readiness.apply(player, PackPlan.Models.of(entry.definition()));
        if (packPermit == null || !valid(packPermit)) return null;
        var access = PaperNativeAccess.heldRepair(sessions, session, scope.policy(), checkpoint.tower(),
                checkpoint.interruptedRepair().operation(), System.currentTimeMillis(), protection);
        return access == null ? null : CommitPermit.allOf(scope.owner(), playerFence, packPermit, access);
    }

    private static boolean valid(CommitPermit permit) {
        try { permit.requireValid(); return true; }
        catch (CommitRevoked revoked) { return false; }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void rejectLogin(PlayerLoginEvent event) {
        if (event.getPlayer() == joining && event.getResult() != PlayerLoginEvent.Result.ALLOWED) joining = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!isContributor(player) || joining != player || online != null) return;
        joining = null;
        admitted = true;
        online = player;
        playerFence = new CommitPermit();
        player.sendMessage("Lantern repair recovery is waiting. Load the Java pack, then right-click the affected lantern.");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        if (event.getPlayer() == online) {
            playerFence.revoke();
            online = null;
            scope.signal().accept(false);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interact(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (player != online) return;
        var allowed = event.useInteractedBlock() != Event.Result.DENY && event.useItemInHand() != Event.Result.DENY;
        event.setCancelled(true);
        var block = event.getClickedBlock();
        if (!allowed || event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND
                || block == null || attempt != null
                || !PaperEventOrder.finalMutationListener(event.getHandlers().getRegisteredListeners(), this)) return;
        var target = scope.checkpoint().tower().state().tower().position();
        if (!target.world().equals(block.getWorld().getUID()) || target.x() != block.getX()
                || target.y() != block.getY() || target.z() != block.getZ()) return;
        var session = sessions.capture(player);
        if (session == null) return;
        var permit = currentAuthority(player, session);
        if (permit == null) return;
        var repair = scope.checkpoint().interruptedRepair();
        var operation = repair.operation();
        var save = new SaveEvidence(operation.intent().id(), operation.rowVersion(), repair.payment(),
                SaveStage.DEBIT, repair.capturedDebit());
        var coverage = new CoverageProof(Coverage.MATCHED_COMPLETE,
                "Anchored stationary repair " + scope.databaseHash() + ":" + repair.capturedAnchors());
        attempt = new Attempt(session.id(), new AuthorizedRepair(scope.saved().revision(), save, coverage,
                permit, repair.capturedAnchors()));
        scope.signal().accept(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void click(InventoryClickEvent event) { if (event.getWhoClicked() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) { if (event.getWhoClicked() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void inventory(InventoryOpenEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) { if (event.getEntity() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void useEntity(PlayerInteractEntityEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void empty(PlayerBucketEmptyEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() == online || event instanceof EntityDamageByEntityEvent hit && hit.getDamager() == online)
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void itemDamage(PlayerItemDamageEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mend(PlayerItemMendEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void recipe(PlayerRecipeBookClickEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void arrow(PlayerReadyArrowEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void editBook(PlayerEditBookEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void gameMode(PlayerGameModeChangeEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) { if (event.getPlayer() == online) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void death(PlayerDeathEvent event) {
        if (event.getEntity() == online) {
            playerFence.revoke();
            scope.signal().accept(false);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent event) {
        if (event.getPlayer() != online) return;
        var command = event.getMessage().toLowerCase(Locale.ROOT);
        if (!command.matches("/(?:infernolantern|ilantern) (?:status|override (?:on|off|status))")) event.setCancelled(true);
    }

    @Override public void close() {
        if (playerFence != null) playerFence.revoke();
        HandlerList.unregisterAll(this);
        if (scope != null) scope.signal().accept(false);
        scope = null;
        joining = null;
        online = null;
        admitted = false;
    }
}
