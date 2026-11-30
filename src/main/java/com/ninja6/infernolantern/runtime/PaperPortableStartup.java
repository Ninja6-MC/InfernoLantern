package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Ground;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Verifies offline inventory custody and previously occupied compact footprints during startup. */
public final class PaperPortableStartup implements NativePortableCustody.Witness, Listener, AutoCloseable {
    private static final NamespacedKey ITEM_TOWER = new NamespacedKey("infernolantern", "item_tower");
    private static final NamespacedKey STRUCTURE_TOWER = new NamespacedKey("infernolantern", "structure_tower");
    private final JavaPlugin plugin;
    private volatile UUID holder;
    private volatile boolean closed;

    public PaperPortableStartup(JavaPlugin plugin) { this.plugin = plugin; }

    private record Expected(Path file, ResourceBytes item) {}
    record Footprint(long version, State placed, Ground drop) {
        private Anchor anchor() {
            var position = placed.tower().position();
            return new Anchor(position.world(), position.x() >> 4, position.z() >> 4);
        }
    }

    @Override
    public boolean matches(NativePortableCustody.Checkpoint checkpoint) throws Exception {
        if (closed) return false;
        holder = checkpoint.holder();
        var expected = new CompletableFuture<Expected>();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                inspect(checkpoint).whenComplete((result, failure) -> {
                    if (failure == null) expected.complete(result);
                    else expected.completeExceptionally(failure);
                });
            } catch (RuntimeException unavailable) {
                expected.completeExceptionally(unavailable);
            }
        });
        Expected observation = expected.get(30, TimeUnit.SECONDS);
        return !closed && observation != null && PaperAwardSaveWitness.matchesSavedSlot(
                observation.file(), checkpoint.holder(), checkpoint.slot(), observation.item());
    }

    private CompletableFuture<Expected> inspect(NativePortableCustody.Checkpoint checkpoint) {
        var server = plugin.getServer();
        if (closed || server.getPlayer(checkpoint.holder()) != null) return CompletableFuture.completedFuture(null);
        Path file = PaperAwardSaveWitness.playerDataFile(server, checkpoint.holder()).orElse(null);
        if (file == null) return CompletableFuture.completedFuture(null);
        var footprints = new ArrayList<Footprint>();
        ResourceBytes item = verifyItems(checkpoint, footprints);
        if (item == null) return CompletableFuture.completedFuture(null);
        var expected = new Expected(file, item);
        if (footprints.isEmpty()) return CompletableFuture.completedFuture(expected);

        footprints.sort(Comparator.comparingLong(Footprint::version));
        var byChunk = new LinkedHashMap<Anchor, List<Footprint>>();
        for (var footprint : footprints) {
            byChunk.computeIfAbsent(footprint.anchor(), key -> new ArrayList<>()).add(footprint);
        }
        var chunks = new LinkedHashMap<Anchor, CompletableFuture<Chunk>>();
        for (var anchor : byChunk.keySet()) {
            var world = server.getWorld(anchor.world());
            if (world == null) return CompletableFuture.completedFuture(null);
            chunks.put(anchor, world.getChunkAtAsync(anchor.chunkX(), anchor.chunkZ(), false));
        }
        return CompletableFuture.allOf(chunks.values().toArray(CompletableFuture<?>[]::new)).thenApply(ignored -> {
            if (closed || !server.isPrimaryThread() || server.getPlayer(checkpoint.holder()) != null) return null;
            for (var entry : byChunk.entrySet()) {
                if (!restored(entry.getValue(), chunks.get(entry.getKey()).join())) return null;
            }
            return expected;
        });
    }

    private static ResourceBytes verifyItems(NativePortableCustody.Checkpoint checkpoint, List<Footprint> footprints) {
        var identity = new PaperItemIdentity();
        var cycles = checkpoint.cycles();
        var awarded = checkpoint.history().getFirst().intent().after().tower();
        ResourceBytes item = cycles.isEmpty() ? checkpoint.item() : cycles.getFirst().placementSource().bytes();
        if (identity.read(ItemStack.deserializeBytes(item.copy())).filter(ItemLifecycle.token(awarded)::equals).isEmpty()) {
            return null;
        }
        var portable = new HashMap<Long, ResourceBytes>();
        portable.put(awarded.generation(), item);
        for (var cycle : cycles) {
            if (!item.equals(cycle.placementSource().bytes())) return null;
            var pickup = cycle.pickup();
            var source = ItemStack.deserializeBytes(cycle.pickupSource().bytes().copy());
            if (identity.read(source).filter(ItemLifecycle.token(pickup.before().tower())::equals).isEmpty()) return null;
            var retrieved = pickup.intent().after().tower();
            item = new ResourceBytes(identity.create(source, ItemLifecycle.token(retrieved), GroundPolicy.DEFAULT)
                    .serializeAsBytes());
            portable.put(retrieved.generation(), item);
            footprints.add(new Footprint(cycle.placement().intent().expectedRowVersion(),
                    cycle.placement().intent().after(), cycle.breaking().intent().after().ground()));
        }
        for (var rollback : checkpoint.rollbacks()) {
            var inventory = RecoveryEnvelope.decode(rollback.intent().effects()).orElseThrow().inventory();
            if (!inventory.bytes().equals(portable.get(rollback.before().tower().generation()))) return null;
            footprints.add(new Footprint(rollback.intent().expectedRowVersion(), rollback.intent().after(), null));
        }
        return item;
    }

    static boolean restored(List<Footprint> footprints, Chunk chunk) {
        if (chunk == null || !chunk.isLoaded()) return false;
        var anchor = new Anchor(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        var terrain = new LinkedHashMap<Cell, String>();
        var removed = new HashSet<UUID>();
        String tower = footprints.getFirst().placed().tower().id().toString();
        for (var footprint : footprints) {
            if (!anchor.equals(footprint.anchor())) return false;
            var drop = footprint.drop();
            if (drop != null) {
                if (!anchor.equals(new Anchor(drop.world(), drop.chunkX(), drop.chunkZ()))) return false;
                removed.add(drop.entity());
            }
            for (var component : footprint.placed().components()) {
                if (!anchor.world().equals(component.world())
                        || component.x() >> 4 != anchor.chunkX() || component.z() >> 4 != anchor.chunkZ()) return false;
                if (component.kind() == ComponentKind.BLOCK) {
                    var cell = new Cell(component.world(), component.x(), component.y(), component.z());
                    terrain.put(cell, component.originalState());
                } else {
                    removed.add(component.entity());
                }
            }
        }
        var entities = chunk.getEntities();
        if (Arrays.stream(entities).anyMatch(entity -> removed.contains(entity.getUniqueId())
                || tower.equals(entity.getPersistentDataContainer().get(STRUCTURE_TOWER, PersistentDataType.STRING))
                || entity instanceof Item item && tower.equals(item.getItemStack().getPersistentDataContainer()
                        .get(ITEM_TOWER, PersistentDataType.STRING)))) return false;
        for (var entry : terrain.entrySet()) {
            Cell cell = entry.getKey();
            String actual = chunk.getBlock(cell.x() & 15, cell.y(), cell.z() & 15).getBlockData().getAsString();
            if (!actual.equals(entry.getValue())) return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(PlayerLoginEvent event) {
        if (event.getPlayer().getUniqueId().equals(holder)) {
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, net.kyori.adventure.text.Component.text(
                    "Lantern custody is being checked. Please reconnect shortly."));
        }
    }

    @Override
    public void close() {
        closed = true;
        holder = null;
        HandlerList.unregisterAll(this);
    }
}
