package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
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
import java.util.Arrays;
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
        if (!checkpoint.retrieved()) return CompletableFuture.completedFuture(new Expected(file, checkpoint.item()));

        var placed = checkpoint.history().get(1).intent().after();
        var dropped = checkpoint.history().get(2).intent().after().ground();
        var position = placed.tower().position();
        var world = server.getWorld(position.world());
        int chunkX = position.x() >> 4;
        int chunkZ = position.z() >> 4;
        if (world == null || !position.world().equals(dropped.world())
                || chunkX != dropped.chunkX() || chunkZ != dropped.chunkZ()) {
            return CompletableFuture.completedFuture(null);
        }
        return world.getChunkAtAsync(chunkX, chunkZ, false).thenApply(chunk -> {
            if (closed || !server.isPrimaryThread() || server.getPlayer(checkpoint.holder()) != null
                    || !restored(checkpoint, chunk)) return null;
            var token = ItemLifecycle.token(checkpoint.tower().state().tower());
            var item = identity.create(source, token, GroundPolicy.DEFAULT);
            return new Expected(file, new ResourceBytes(item.serializeAsBytes()));
        });
    }

    private static boolean restored(NativePortableCustody.Checkpoint checkpoint, Chunk chunk) {
        if (chunk == null || !chunk.isLoaded()) return false;
        var placed = checkpoint.history().get(1).intent().after();
        var dropped = checkpoint.history().get(2).intent().after().ground();
        var entities = chunk.getEntities();
        String tower = checkpoint.tower().state().tower().id().toString();
        if (Arrays.stream(entities).anyMatch(entity -> entity.getUniqueId().equals(dropped.entity())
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
