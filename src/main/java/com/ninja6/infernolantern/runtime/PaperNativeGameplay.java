package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.access.PaperNamedProtection;
import com.ninja6.infernolantern.award.CampaignAwardCommand;
import com.ninja6.infernolantern.award.CampaignAwards;
import com.ninja6.infernolantern.award.PaperAwardInventory;
import com.ninja6.infernolantern.award.PaperAwardRecovery;
import com.ninja6.infernolantern.award.PaperAwardSaveFence;
import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.catalog.CatalogConfig.Definition;
import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.health.TowerHealth;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperGroundItems;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.pack.NativeJavaPackDelivery;
import com.ninja6.infernolantern.pack.PackPlan;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.repository.RepositoryRecords.VariantStatus;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Owns the compact routes on the same repository and catalog as the native command. */
public final class PaperNativeGameplay implements AutoCloseable {
    private final JavaPlugin plugin;
    private final CampaignAwardCommand command;
    private final CatalogService catalog;
    private final Supplier<NativeJavaPackDelivery> packs;
    private final PaperAwardSaveFence fence;
    private final PaperGroundItems ground;
    private final ItemLifecycle items;
    private final PaperCompactLanterns compact;
    private final PaperAwardSaveWitness witness;
    private final PaperAwardRecovery recovery;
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
        var repository = owner.repository();
        var definition = definition(campaigns.values().iterator().next().variant(), false);
        if (definition == null) throw new IllegalArgumentException("Campaign variant is unknown");
        dispatch = task -> plugin.getServer().getScheduler().runTask(plugin, task);
        fence = new PaperAwardSaveFence(plugin.getServer(), sessions, repository, dispatch::execute);
        witness = new PaperAwardSaveWitness(plugin.getServer(), sessions, dispatch, io, fence);
        recovery = new PaperAwardRecovery(plugin.getServer(), sessions, fence, dispatch, io, this::javaReady);
        var inventory = new PaperAwardInventory(plugin.getServer(), sessions, new PaperItemIdentity(),
                this::appearance, this::javaReady, fence);
        awards = new CampaignAwards(repository, catalog, campaigns, dispatch, inventory);
        items = new ItemLifecycle(repository, scheduler);
        ground = new PaperGroundItems(plugin, repository, items, scheduler, variant -> groundPolicy, false, io);
        var protection = protectionProvider.isEmpty() ? PaperNamedProtection.stockPaper(plugin.getServer())
                : new PaperNamedProtection(plugin.getServer().getServicesManager(), protectionProvider);
        compact = new PaperCompactLanterns(plugin, repository, scheduler, catalog, sessions, ground,
                this::javaReady, variant -> appearance(definition(variant, false)), protection,
                protection::paymentAvailable, protection::acquirePayment, groundPolicy, io);
    }

    public CompletableFuture<Boolean> start(PaperPortableStartup startup) {
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(fence, plugin);
        return fence.refresh().thenApply(installed -> {
            if (closed || !installed || !startup.recheckWorldCustody()) return false;
            var dropped = startup.groundItems();
            compact.start(startup.placedStates());
            manager.registerEvents(ground, plugin);
            if (!startup.handoffAdditionalCustody()) return false;
            ground.inspectExistingDrops(dropped.stream().map(Item::getUniqueId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()));
            dropped.forEach(ground::resumeCommittedDrop);
            command.bind(awards, this::finishAward);
            ready = true;
            return true;
        });
    }

    private CompletableFuture<CampaignAwards.Result> finishAward(CampaignAwards.Result result, CommitPermit authority,
            BooleanSupplier authorized) {
        if (result.stop() == CampaignAwards.Stop.REVIEW)
            return awards.recover(result, expected -> recovery.recover(awards, expected, authority, authorized));
        return awards.confirmSave(result, expected -> witness.acknowledge(awards, expected));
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

    public void catalogChanged() {
        if (ready()) compact.catalogChanged();
    }

    CompletableFuture<TowerHealth.DamageResult> damage(CatalogService.Snapshot settings, TowerSnapshot row,
                                                       TowerHealth.Damage hit, TowerHealth.DamageAccess source) {
        if (!ready()) return CompletableFuture.failedFuture(new IllegalStateException("Native gameplay is unavailable"));
        return compact.damage(settings, row, hit, source);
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
