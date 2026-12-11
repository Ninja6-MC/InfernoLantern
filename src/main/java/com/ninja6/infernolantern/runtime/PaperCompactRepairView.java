package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.catalog.CatalogConfig.Definition;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.repair.RepairService;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.structure.StructureLifecycle;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Private controls tied to the observed tower and catalog revision. */
final class PaperCompactRepairView implements Listener, AutoCloseable {
    private static final int SIZE = 27;
    private static final int HEALTH = 4;
    private static final int RATES = 6;
    private static final int LESS = 11;
    private static final int QUOTE = 13;
    private static final int MORE = 15;
    private static final int PREVIOUS = 19;
    private static final int PAYMENT = 22;
    private static final int TRANSITION = 24;
    private static final int NEXT = 25;
    private static final int RATES_PER_PAGE = 8;

    @FunctionalInterface
    interface Access {
        boolean allowed(OverrideSessions.Session actor, CatalogService.Snapshot settings, TowerSnapshot row, Cell base);
    }

    @FunctionalInterface
    interface Transition {
        boolean submit(Player player, OverrideSessions.Session actor, CatalogService.Snapshot settings,
                       TowerSnapshot row, Cell base);
    }

    record Controls(boolean repair, boolean transition) {
        boolean available() { return repair || transition; }
    }

    private record Selection(int slot, String resource, int count, ResourceBytes bytes) {}

    private static final class Menu implements InventoryHolder {
        private final Inventory inventory;
        private final Player player;
        private final OverrideSessions.Session actor;
        private final CatalogService.Snapshot settings;
        private final TowerSnapshot row;
        private final Cell base;
        private final Controls controls;
        private InventoryView view;
        private Selection selected;
        private int offered;
        private int ratesPage;
        private boolean checking;

        private Menu(JavaPlugin plugin, Player player, OverrideSessions.Session actor, CatalogService.Snapshot settings,
                     TowerSnapshot row, Cell base, Controls controls) {
            this.player = player;
            this.actor = actor;
            this.settings = settings;
            this.row = row;
            this.base = base;
            this.controls = controls;
            String title = row.state().tower().form() == Form.COMPACT ? "Lantern repair" : "Lantern controls";
            inventory = plugin.getServer().createInventory(this, SIZE, line(title));
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    private final JavaPlugin plugin;
    private final SqliteRepository repository;
    private final CatalogService catalog;
    private final OverrideSessions sessions;
    private final PaperItemIdentity identity;
    private final Access access;
    private final Access canTransition;
    private final Transition transition;
    private final Map<UUID, Object> opening = new HashMap<>();
    private final Map<UUID, Menu> menus = new HashMap<>();
    private boolean closed;

    PaperCompactRepairView(JavaPlugin plugin, SqliteRepository repository, CatalogService catalog,
                           OverrideSessions sessions, PaperItemIdentity identity, Access access,
                           Access canTransition, Transition transition) {
        this.plugin = plugin;
        this.repository = repository;
        this.catalog = catalog;
        this.sessions = sessions;
        this.identity = identity;
        this.access = access;
        this.canTransition = canTransition;
        this.transition = transition;
    }

    void open(Player player, UUID tower, Cell base) {
        var actor = sessions.capture(player);
        var settings = catalog.current().orElse(null);
        var view = player.getOpenInventory();
        if (closed || actor == null || settings == null || !player.getItemOnCursor().isEmpty()
                || menus.containsKey(actor.actor())) return;
        Object attempt = new Object();
        if (opening.putIfAbsent(actor.actor(), attempt) != null) return;
        repository.tower(tower).whenComplete((found, failure) -> owner(() -> {
            if (!opening.remove(actor.actor(), attempt) || player.getOpenInventory() != view
                    || !actor.id().equals(sessions.currentSession(player)) || !player.getItemOnCursor().isEmpty()) return;
            var row = failure == null ? found.orElse(null) : null;
            if (row == null) {
                unavailable(player);
                return;
            }
            var controls = new Controls(access.allowed(actor, settings, row, base),
                    canTransition.allowed(actor, settings, row, base));
            if (!controls.available()) {
                unavailable(player);
                return;
            }
            if (player.getOpenInventory() != view || !actor.id().equals(sessions.currentSession(player))
                    || !player.getItemOnCursor().isEmpty()) return;
            var menu = new Menu(plugin, player, actor, settings, row, base, controls);
            render(menu);
            menus.put(actor.actor(), menu);
            menu.view = player.openInventory(menu.inventory);
            if (!current(menu)) menus.remove(actor.actor(), menu);
        }));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof Menu menu)) return;
        boolean denied = event.isCancelled();
        event.setCancelled(true);
        if (denied || event.getView() != menu.view || event.getClick() != ClickType.LEFT || event.getWhoClicked() != menu.player
                || !current(menu) || menu.checking) return;
        int raw = event.getRawSlot();
        if (raw == TRANSITION && menu.controls.transition()) {
            menu.checking = true;
            owner(() -> {
                if (!current(menu)) return;
                dismiss(menu);
                if (!transition.submit(menu.player, menu.actor, menu.settings, menu.row, menu.base)) unavailable(menu.player);
            });
            return;
        }
        if (!menu.controls.repair()) return;
        boolean storage = raw >= SIZE && event.getClickedInventory() instanceof PlayerInventory;
        if (!storage && (raw != LESS && raw != MORE && raw != PREVIOUS && raw != NEXT
                || event.getCurrentItem() == null || event.getCurrentItem().isEmpty())) return;
        var next = storage ? selection(menu.player, event.getSlot()) : menu.selected;
        menu.checking = true;
        UUID tower = menu.row.state().tower().id();
        repository.tower(tower).whenComplete((found, failure) -> owner(() -> {
            menu.checking = false;
            if (!current(menu)) return;
            if (failure != null || found.filter(menu.row::equals).isEmpty()
                    || !access.allowed(menu.actor, menu.settings, menu.row, menu.base)) {
                dismiss(menu);
                unavailable(menu.player);
                return;
            }
            if (!current(menu)) return;
            if (next != null && !next.equals(selection(menu.player, next.slot()))) {
                menu.selected = null;
                menu.offered = 0;
            } else if (storage) {
                menu.selected = next;
                menu.offered = next == null ? 0 : 1;
            } else if (raw == PREVIOUS || raw == NEXT) {
                int pages = (rates(definition(menu)).size() + RATES_PER_PAGE - 1) / RATES_PER_PAGE;
                menu.ratesPage = Math.clamp(menu.ratesPage + (raw == PREVIOUS ? -1 : 1), 0, Math.max(0, pages - 1));
            } else if (menu.selected != null) {
                menu.offered = Math.clamp(menu.offered + (raw == LESS ? -1 : 1), 1, menu.selected.count());
            }
            render(menu);
        }));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu) event.setCancelled(true);
    }

    @EventHandler
    public void closed(InventoryCloseEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu menu) {
            menus.remove(event.getPlayer().getUniqueId(), menu);
        }
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        opening.remove(player);
        menus.remove(player);
    }

    private Selection selection(Player player, int slot) {
        if (slot < 0 || slot >= 36) return null;
        var item = player.getInventory().getItem(slot);
        if (item == null || item.isEmpty() || identity.marked(item)
                || item.getPersistentDataContainer().has(PaperItemIdentity.OPERATION)) return null;
        try {
            return new Selection(slot, item.getType().getKey().toString(), item.getAmount(),
                    new ResourceBytes(item.serializeAsBytes()));
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    private boolean current(Menu menu) {
        return !closed && menus.get(menu.actor.actor()) == menu
                && menu.actor.id().equals(sessions.currentSession(menu.player))
                && menu.view != null && menu.player.getOpenInventory() == menu.view;
    }

    private void dismiss(Menu menu) {
        if (menu.player.getOpenInventory().getTopInventory().getHolder(false) == menu) menu.player.closeInventory();
        menus.remove(menu.actor.actor(), menu);
    }

    private static void unavailable(Player player) {
        player.sendActionBar(line("This lantern's controls are unavailable."));
    }

    private void owner(Runnable action) {
        if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!closed) action.run();
        });
    }

    private static Definition definition(Menu menu) {
        return menu.settings.entries().get(menu.row.state().tower().variantId()).definition();
    }

    private static Map<String, Double> rates(Definition definition) {
        return definition.repair() == null ? Map.of() : definition.repair().resources();
    }

    private static void render(Menu menu) {
        Inventory inventory = menu.inventory;
        var tower = menu.row.state().tower();
        var definition = definition(menu);
        boolean compact = tower.form() == Form.COMPACT;
        var remaining = StructureLifecycle.expansionHealthShortfall(tower, definition.expansionPercent());
        inventory.setItem(HEALTH, display(Material.IRON_BLOCK, "Lantern health", List.of(
                "Health: " + number(tower.hp()) + " / " + number(tower.maximumHp()) + " HP",
                "Expansion threshold: " + number(definition.expansionPercent()) + "%",
                "Health needed to expand: " + number(remaining) + " HP")));
        if (menu.controls.transition()) {
            inventory.setItem(TRANSITION, display(Material.PISTON, compact ? "Expand lantern" : "Compact lantern", List.of()));
        }
        if (!menu.controls.repair()) return;

        var rates = rates(definition);
        var accepted = new ArrayList<String>();
        rates.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .skip((long) menu.ratesPage * RATES_PER_PAGE).limit(RATES_PER_PAGE)
                .forEach(rate -> accepted.add(rate.getKey() + ": " + number(rate.getValue()) + " HP per item"));
        int pages = (rates.size() + RATES_PER_PAGE - 1) / RATES_PER_PAGE;
        if (accepted.isEmpty()) accepted.add("No repair resources configured.");
        else if (pages > 1) accepted.add("Page " + (menu.ratesPage + 1) + " of " + pages);
        inventory.setItem(RATES, display(Material.BOOK, "Accepted repair resources", accepted));
        inventory.setItem(PREVIOUS, menu.ratesPage > 0 ? display(Material.ARROW, "Previous resource page", List.of()) : null);
        inventory.setItem(NEXT, menu.ratesPage + 1 < pages ? display(Material.ARROW, "Next resource page", List.of()) : null);

        boolean adjustable = tower.hp() < tower.maximumHp() && menu.selected != null
                && rates.containsKey(menu.selected.resource());
        var details = !adjustable ? null
                : RepairService.quote(definition, tower, menu.selected.resource(), menu.offered).orElse(null);
        var quote = new ArrayList<String>();
        if (details != null) {
            quote.add("Offered: " + menu.offered + " of " + menu.selected.count());
            quote.add("Cost: " + details.items() + " " + details.resource());
            quote.add("Health gained: " + number(details.hpGain()) + " HP");
            quote.add("Health after repair: " + number(details.resultingHp()) + " / " + number(details.maximumHp()) + " HP");
            if (details.partialFinalItem()) quote.add("The final item restores partial health.");
        } else if (tower.hp() >= tower.maximumHp()) {
            quote.add("This lantern is at full health.");
        } else if (menu.selected == null) {
            quote.add("Click an accepted stack in your inventory.");
        } else if (adjustable) {
            quote.add("Offered: " + menu.offered + " of " + menu.selected.count());
            quote.add("This amount produces no health gain.");
        } else {
            quote.add(menu.selected.resource() + " cannot provide a repair quote.");
        }
        inventory.setItem(QUOTE, display(Material.PAPER, "Repair quote", quote));
        inventory.setItem(LESS, adjustable && menu.offered > 1
                ? display(Material.RED_DYE, "Offer one fewer item", List.of()) : null);
        inventory.setItem(MORE, adjustable && menu.offered < menu.selected.count()
                ? display(Material.LIME_DYE, "Offer one more item", List.of()) : null);
        inventory.setItem(PAYMENT, display(Material.BARRIER, "Payment unavailable",
                List.of("Your resources stay in your inventory.")));
    }

    private static ItemStack display(Material material, String name, List<String> lore) {
        var item = new ItemStack(material);
        var meta = item.getItemMeta();
        meta.displayName(line(name));
        meta.lore(lore.stream().map(PaperCompactRepairView::line).toList());
        item.setItemMeta(meta);
        return item;
    }

    private static Component line(String text) {
        return Component.text(text).decoration(TextDecoration.ITALIC, false);
    }

    private static String number(double value) { return number(BigDecimal.valueOf(value)); }

    private static String number(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }

    @Override public void close() {
        for (Menu menu : List.copyOf(menus.values())) dismiss(menu);
        closed = true;
        opening.clear();
        menus.clear();
        HandlerList.unregisterAll(this);
    }
}
