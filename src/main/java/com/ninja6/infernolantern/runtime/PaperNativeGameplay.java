package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.access.PaperNativeAccess;
import com.ninja6.infernolantern.award.CampaignAwardCommand;
import com.ninja6.infernolantern.award.CampaignAwards;
import com.ninja6.infernolantern.award.PaperAwardInventory;
import com.ninja6.infernolantern.award.PaperAwardSaveFence;
import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.catalog.CatalogConfig.Definition;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperGroundItems;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.pack.NativeJavaPackDelivery;
import com.ninja6.infernolantern.pack.PackPlan;
import com.ninja6.infernolantern.repair.PaperRepairInventory;
import com.ninja6.infernolantern.repair.PaperRepairSlotProvider;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.repository.RepositoryRecords.VariantStatus;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Owns the compact routes on the same repository and catalog as the native command. */
public final class PaperNativeGameplay implements AutoCloseable {
    private final JavaPlugin plugin;
    private final CampaignAwardCommand command;
    private final CatalogService catalog;
    private final SqliteRepository repository;
    private final Supplier<NativeJavaPackDelivery> packs;
    private final PaperAwardSaveFence fence;
    private final PaperGroundItems ground;
    private final ItemLifecycle items;
    private final PaperCompactLanterns compact;
    private final PaperAwardSaveWitness witness;
    private final GroundPolicy groundPolicy;
    private final CampaignAwards awards;
    private final Executor dispatch;
    private boolean ready;
    private boolean closed;

    public PaperNativeGameplay(JavaPlugin plugin, NativeCatalogRuntime.Owner owner, WorldScheduler scheduler,
            OverrideSessions sessions, CampaignAwardCommand command, Supplier<NativeJavaPackDelivery> packs,
            Map<String, CampaignAwards.Campaign> campaigns, String protectionProvider, GroundPolicy groundPolicy,
            Executor io) {
        this.plugin = plugin;
        this.command = command;
        this.packs = packs;
        this.groundPolicy = groundPolicy;
        catalog = owner.catalog();
        repository = owner.repository();
        var definition = activeDefinition(campaigns.values().iterator().next().variant());
        if (definition == null) throw new IllegalArgumentException("Campaign variant is absent or retired");
        dispatch = task -> plugin.getServer().getScheduler().runTask(plugin, task);
        fence = new PaperAwardSaveFence(plugin.getServer(), sessions, repository, dispatch::execute);
        witness = new PaperAwardSaveWitness(plugin.getServer(), sessions, dispatch, io, fence);
        var inventory = new PaperAwardInventory(plugin.getServer(), sessions, new PaperItemIdentity(),
                this::appearance, this::javaReady, fence);
        awards = new CampaignAwards(repository, catalog, campaigns, dispatch, inventory);
        items = new ItemLifecycle(repository, scheduler);
        ground = new PaperGroundItems(plugin, repository, items, scheduler, variant -> groundPolicy, false);
        compact = new PaperCompactLanterns(plugin, repository, scheduler, catalog, sessions, ground,
                this::javaReady, variant -> appearance(definition(variant, false)), (player, action, before, target, restoring) -> {
                    var provider = service(PaperNativeAccess.PhysicalAccess.class, protectionProvider);
                    return provider != null && provider.getProvider().allowed(player, action, before, target, restoring)
                            && provider.equals(service(PaperNativeAccess.PhysicalAccess.class, protectionProvider));
                }, () -> service(PaperRepairSlotProvider.class, protectionProvider) != null,
                (player, session, slot) -> acquirePayment(protectionProvider, player, session, slot), io);
    }

    public CompletableFuture<Boolean> start(State resumed, PaperPortableStartup startup) {
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(fence, plugin);
        return fence.refresh().thenApply(installed -> {
            if (closed || !installed || !startup.recheckWorldCustody()) return false;
            var dropped = startup.groundItem();
            compact.start(resumed);
            ground.inspectExistingDrops(dropped == null ? null : dropped.getUniqueId());
            manager.registerEvents(ground, plugin);
            if (dropped != null) ground.resumeCommittedDrop(dropped);
            command.bind(awards, this::finishAward);
            ready = true;
            return true;
        });
    }

    private CompletableFuture<CampaignAwards.Result> finishAward(CampaignAwards.Result result) {
        if (result.stop() != CampaignAwards.Stop.AWAITING_SAVE) return CompletableFuture.completedFuture(result);
        var award = result.progress().award().id();
        return repository.awaitingCampaignSave(award).thenCompose(expected -> expected
                .map(value -> witness.acknowledge(awards, value))
                .orElseGet(() -> CompletableFuture.completedFuture(false)))
                .thenCompose(acknowledged -> acknowledged ? refreshFence().thenCompose(installed ->
                        installed ? repository.campaignAward(award) : CompletableFuture.completedFuture(java.util.Optional.empty()))
                        .thenApply(progress -> progress
                                .map(value -> new CampaignAwards.Result(CampaignAwards.Stop.DELIVERED, value))
                                .orElse(result)) : CompletableFuture.completedFuture(result));
    }

    private CompletableFuture<Boolean> refreshFence() {
        return CompletableFuture.supplyAsync(fence::refresh, dispatch).thenCompose(result -> result);
    }

    private Definition activeDefinition(String variant) {
        return definition(variant, true);
    }

    private Definition definition(String variant, boolean activeOnly) {
        var snapshot = catalog.current().orElse(null);
        if (snapshot == null || !catalog.isPublished(snapshot)) return null;
        var entry = snapshot.entries().get(variant);
        return entry != null && (!activeOnly || entry.status() == VariantStatus.ACTIVE) ? entry.definition() : null;
    }

    private boolean javaReady(Player player, String variant) {
        var definition = definition(variant, false);
        var delivery = packs.get();
        return ready() && definition != null && delivery != null
                && delivery.readiness(player, PackPlan.Models.of(definition)) != null;
    }

    private PaperAwardInventory.Appearance appearance(String variant) {
        return appearance(activeDefinition(variant));
    }

    private PaperAwardInventory.Appearance appearance(Definition definition) {
        if (definition == null) return null;
        ItemStack item = new ItemStack(Material.PAPER);
        var meta = item.getItemMeta();
        meta.setItemModel(NamespacedKey.fromString(definition.geometry().compactModel()));
        PaperItemIdentity.bindGroundPolicy(meta, groundPolicy);
        item.setItemMeta(meta);
        return new PaperAwardInventory.Appearance(item, groundPolicy);
    }

    private PaperRepairInventory.SlotLease acquirePayment(String pluginName, Player player, UUID session, int slot) {
        var service = service(PaperRepairSlotProvider.class, pluginName);
        if (service == null) return null;
        var lease = service.getProvider().acquire(player, session, slot);
        if (lease == null) return null;
        if (!service.equals(service(PaperRepairSlotProvider.class, pluginName))) {
            lease.release();
            return null;
        }
        return lease;
    }

    private <T> RegisteredServiceProvider<T> service(Class<T> contract, String pluginName) {
        RegisteredServiceProvider<T> match = null;
        for (var provider : plugin.getServer().getServicesManager().getRegistrations(contract)) {
            if (!provider.getPlugin().getName().equals(pluginName) || !provider.getPlugin().isEnabled()) continue;
            if (match != null) return null;
            match = provider;
        }
        return match;
    }

    public boolean ready() { return ready && !closed; }

    @Override
    public void close() {
        closed = true;
        command.close();
        awards.close();
        compact.close();
        ground.close();
        items.close();
        fence.close();
    }
}
