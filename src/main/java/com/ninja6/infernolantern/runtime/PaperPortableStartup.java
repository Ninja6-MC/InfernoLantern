package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.repository.NativePortableCustody;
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
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Verifies offline inventory custody and the previously occupied compact footprint during startup. */
public final class PaperPortableStartup implements NativePortableCustody.Witness, Listener, AutoCloseable {
    private static final NamespacedKey ITEM_TOWER = new NamespacedKey("infernolantern", "item_tower");
    private static final NamespacedKey STRUCTURE_TOWER = new NamespacedKey("infernolantern", "structure_tower");
    private final JavaPlugin plugin;
    private volatile UUID holder;
    private volatile boolean closed;

    public PaperPortableStartup(JavaPlugin plugin) { this.plugin = plugin; }

    private record Expected(Path file, ResourceBytes item) {}
    private record Footprint(State placed, Ground drop) {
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
        var identity = new PaperItemIdentity();
        var source = ItemStack.deserializeBytes(checkpoint.item().copy());
        var sourceState = checkpoint.retrieved() ? checkpoint.history().get(3).before() : checkpoint.tower().state();
        if (identity.read(source).filter(ItemLifecycle.token(sourceState.tower())::equals).isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        var footprints = new ArrayList<Footprint>();
        for (var rollback : checkpoint.rollbacks()) footprints.add(new Footprint(rollback.intent().after(), null));
        ResourceBytes item = checkpoint.item();
        if (checkpoint.retrieved()) {
            footprints.add(new Footprint(checkpoint.history().get(1).intent().after(),
                    checkpoint.history().get(2).intent().after().ground()));
            var token = ItemLifecycle.token(checkpoint.tower().state().tower());
            item = new ResourceBytes(identity.create(source, token, GroundPolicy.DEFAULT).serializeAsBytes());
        }
        var expected = new Expected(file, item);
        if (footprints.isEmpty()) return CompletableFuture.completedFuture(expected);

        var chunks = new LinkedHashMap<Anchor, CompletableFuture<Chunk>>();
        for (var footprint : footprints) {
            var anchor = footprint.anchor();
            var world = server.getWorld(anchor.world());
            var drop = footprint.drop();
            if (world == null || drop != null && (!anchor.world().equals(drop.world())
                    || anchor.chunkX() != drop.chunkX() || anchor.chunkZ() != drop.chunkZ())) {
                return CompletableFuture.completedFuture(null);
            }
            chunks.computeIfAbsent(anchor, key -> world.getChunkAtAsync(key.chunkX(), key.chunkZ(), false));
        }
        return CompletableFuture.allOf(chunks.values().toArray(CompletableFuture<?>[]::new)).thenApply(ignored -> {
            if (closed || !server.isPrimaryThread() || server.getPlayer(checkpoint.holder()) != null) return null;
            for (var footprint : footprints) {
                if (!restored(footprint.placed(), footprint.drop(), chunks.get(footprint.anchor()).join())) return null;
            }
            return expected;
        });
    }

    static boolean restored(State placed, Ground drop, Chunk chunk) {
        if (chunk == null || !chunk.isLoaded() || !placed.tower().position().world().equals(chunk.getWorld().getUID())) {
            return false;
        }
        var entities = chunk.getEntities();
        String tower = placed.tower().id().toString();
        if (Arrays.stream(entities).anyMatch(entity -> drop != null && entity.getUniqueId().equals(drop.entity())
                || tower.equals(entity.getPersistentDataContainer().get(STRUCTURE_TOWER, PersistentDataType.STRING))
                || entity instanceof Item item && tower.equals(item.getItemStack().getPersistentDataContainer()
                        .get(ITEM_TOWER, PersistentDataType.STRING)))) return false;
        for (var component : placed.components()) {
            if (component.x() >> 4 != chunk.getX() || component.z() >> 4 != chunk.getZ()) return false;
            if (component.kind() == ComponentKind.BLOCK) {
                String actual = chunk.getBlock(component.x() & 15, component.y(), component.z() & 15)
                        .getBlockData().getAsString();
                if (!actual.equals(component.originalState())) return false;
            } else if (Arrays.stream(entities).anyMatch(entity -> entity.getUniqueId().equals(component.entity()))) {
                return false;
            }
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
