package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.NativePortableCustody.Placed;
import com.ninja6.infernolantern.repository.NativePortableCustody.SettledDrop;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Ground;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import com.ninja6.infernolantern.structure.PaperStructureEffects;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Verifies offline inventory custody and the current and historical compact footprints during startup. */
public final class PaperPortableStartup implements NativePortableCustody.Witness, Listener, AutoCloseable {
    private static final NamespacedKey ITEM_TOWER = new NamespacedKey("infernolantern", "item_tower");
    private static final NamespacedKey STRUCTURE_TOWER = new NamespacedKey("infernolantern", "structure_tower");
    private static final NamespacedKey STAGED = new NamespacedKey("infernolantern", "item_staged");
    private final JavaPlugin plugin;
    private final PaperHeldReservationGuard guard;
    private volatile UUID holder;
    private volatile boolean closed;
    private final Set<UUID> expiredDuringStartup = new HashSet<>();
    private Active active;

    public PaperPortableStartup(JavaPlugin plugin, PaperHeldReservationGuard guard) {
        this.plugin = plugin;
        this.guard = guard;
    }

    private record Expected(Path file, ResourceBytes item) {}
    private record Active(Placed placement, Ground drop, ResourceBytes stack, List<Footprint> footprints, Chunk chunk) {}
    record Footprint(long version, State placed, Ground drop) {
        private Anchor anchor() { return PaperPortableStartup.anchor(placed); }
    }

    private static Anchor anchor(State state) {
        var position = state.tower().position();
        return new Anchor(position.world(), position.x() >> 4, position.z() >> 4);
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
        if (closed || observation == null) return false;
        return checkpoint.placed() == null && checkpoint.dropped() == null
                ? PaperAwardSaveWitness.matchesSavedSlot(observation.file(), checkpoint.holder(),
                        checkpoint.slot(), observation.item())
                : PaperAwardSaveWitness.matchesSavedAbsence(observation.file(), checkpoint.holder(),
                        checkpoint.tower().state().tower().id());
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
        Placed placed = checkpoint.placed();
        SettledDrop dropped = checkpoint.dropped();
        Placed placement = dropped == null ? placed : dropped.placement();
        Ground drop = dropped == null ? null : dropped.breaking().intent().after().ground();
        ResourceBytes stack = dropped == null ? null : expectedDrop(dropped);
        if (placement != null && !placement.source().bytes().equals(item))
            return CompletableFuture.completedFuture(null);
        if (footprints.isEmpty() && placement == null) return CompletableFuture.completedFuture(expected);

        if (dropped != null) {
            var intent = placement.placement().intent();
            footprints.add(new Footprint(intent.expectedRowVersion(), intent.after(), null));
        }
        footprints.sort(Comparator.comparingLong(Footprint::version));
        var byChunk = new LinkedHashMap<Anchor, List<Footprint>>();
        for (var footprint : footprints) {
            byChunk.computeIfAbsent(footprint.anchor(), key -> new ArrayList<>()).add(footprint);
        }
        Anchor custodyAnchor = null;
        if (placement != null) {
            State state = placement.placement().intent().after();
            var position = state.tower().position();
            if (!guard.publish(Set.of(new Cell(position.world(), position.x(), position.y(), position.z()),
                    new Cell(position.world(), position.x(), Math.addExact(position.y(), 1), position.z()))))
                return CompletableFuture.completedFuture(null);
            custodyAnchor = anchor(state);
            byChunk.computeIfAbsent(custodyAnchor, key -> new ArrayList<>());
        }
        Anchor current = custodyAnchor;
        var chunks = new LinkedHashMap<Anchor, CompletableFuture<Chunk>>();
        for (var anchor : byChunk.keySet()) {
            var world = server.getWorld(anchor.world());
            if (world == null) return CompletableFuture.completedFuture(null);
            chunks.put(anchor, world.getChunkAtAsync(anchor.chunkX(), anchor.chunkZ(), false));
        }
        return CompletableFuture.allOf(chunks.values().toArray(CompletableFuture<?>[]::new)).thenApply(ignored -> {
            if (closed || !server.isPrimaryThread() || server.getPlayer(checkpoint.holder()) != null) return null;
            if (drop != null && expiredDuringStartup.contains(drop.entity())) return null;
            for (var entry : byChunk.entrySet()) {
                boolean currentChunk = entry.getKey().equals(current);
                if (!matchesFootprints(entry.getValue(), currentChunk ? placed : null, currentChunk ? drop : null,
                        stack, chunks.get(entry.getKey()).join())) return null;
            }
            if (current != null) {
                Chunk chunk = chunks.get(current).join();
                if (!chunk.addPluginChunkTicket(plugin)) return null;
                active = new Active(placed, drop, stack, List.copyOf(byChunk.get(current)), chunk);
            }
            return expected;
        });
    }

    private static ResourceBytes expectedDrop(SettledDrop dropped) {
        var appearance = ItemStack.deserializeBytes(dropped.placement().helmet().copy());
        var token = ItemLifecycle.token(dropped.breaking().intent().after().tower());
        return new ResourceBytes(new PaperItemIdentity().create(appearance, token, GroundPolicy.DEFAULT).serializeAsBytes());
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
        return matchesFootprints(footprints, null, null, null, chunk);
    }

    private static boolean matchesFootprints(List<Footprint> footprints, Placed placed, Ground drop,
                                             ResourceBytes stack, Chunk chunk) {
        if (chunk == null || !chunk.isLoaded()) return false;
        var anchor = new Anchor(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        var terrain = new LinkedHashMap<Cell, String>();
        var removed = new HashSet<UUID>();
        State current = placed == null ? null : placed.placement().intent().after();
        String tower = (current == null ? footprints.getFirst().placed() : current).tower().id().toString();
        for (var footprint : footprints) {
            if (!anchor.equals(footprint.anchor())) return false;
            var retrieved = footprint.drop();
            if (retrieved != null) {
                if (!anchor.equals(new Anchor(retrieved.world(), retrieved.chunkX(), retrieved.chunkZ()))) return false;
                removed.add(retrieved.entity());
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
        Component visual = null;
        if (current != null) {
            if (!anchor.equals(anchor(current))) return false;
            for (var component : current.components()) {
                if (component.kind() == ComponentKind.BLOCK) {
                    terrain.put(new Cell(component.world(), component.x(), component.y(), component.z()),
                            component.expectedState());
                } else {
                    visual = component;
                }
            }
            if (visual == null) return false;
        }
        if (drop != null && !anchor.equals(new Anchor(drop.world(), drop.chunkX(), drop.chunkZ()))) return false;
        boolean found = false;
        for (var entity : chunk.getEntities()) {
            if (removed.contains(entity.getUniqueId())) return false;
            if (visual != null && visual.entity().equals(entity.getUniqueId())) {
                if (found || !PaperStructureEffects.matchesPublishedVisual(entity, visual, current.tower(),
                        placed.placement().intent().id(), placed.helmet())) return false;
                found = true;
            } else if (drop != null && drop.entity().equals(entity.getUniqueId())) {
                if (found || !(entity instanceof Item item) || !matchesDrop(item, drop, stack)) return false;
                found = true;
            } else if (tower.equals(entity.getPersistentDataContainer().get(STRUCTURE_TOWER, PersistentDataType.STRING))
                    || entity instanceof Item item && tower.equals(item.getItemStack().getPersistentDataContainer()
                            .get(ITEM_TOWER, PersistentDataType.STRING))) return false;
        }
        if ((visual != null || drop != null) && !found) return false;
        for (var entry : terrain.entrySet()) {
            Cell cell = entry.getKey();
            String actual = chunk.getBlock(cell.x() & 15, cell.y(), cell.z() & 15).getBlockData().getAsString();
            if (!actual.equals(entry.getValue())) return false;
        }
        return true;
    }

    private static boolean matchesDrop(Item item, Ground drop, ResourceBytes stack) {
        var tags = item.getPersistentDataContainer();
        return item.isValid() && item.isPersistent() && item.hasGravity() && !item.isInvulnerable()
                && !item.isUnlimitedLifetime() && item.canPlayerPickup()
                && item.getOwner() == null && item.getThrower() == null
                && !tags.has(STAGED)
                && drop.deliveryOperation().toString().equals(tags.get(PaperItemIdentity.OPERATION, PersistentDataType.STRING))
                && stack.equals(new ResourceBytes(item.getItemStack().serializeAsBytes()));
    }

    /** Recheck on the owner immediately before handing world custody to the gameplay routes. */
    public boolean recheckWorldCustody() {
        return active == null || (active.drop() == null || !expiredDuringStartup.contains(active.drop().entity()))
                && matchesFootprints(active.footprints(), active.placement(), active.drop(), active.stack(), active.chunk());
    }

    public boolean hasWorldCustody() { return active != null; }

    public Item groundItem() {
        if (active == null || active.drop() == null) return null;
        if (active.chunk().getWorld().getEntity(active.drop().entity()) instanceof Item item) return item;
        throw new IllegalStateException("Matched ground item disappeared during startup");
    }

    public State placedState() {
        return active == null || active.placement() == null ? null : active.placement().placement().intent().after();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(PlayerLoginEvent event) {
        if (event.getPlayer().getUniqueId().equals(holder)) {
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, net.kyori.adventure.text.Component.text(
                    "Lantern custody is being checked. Please reconnect shortly."));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void expire(ItemDespawnEvent event) {
        Item item = event.getEntity();
        if (item.getItemStack().getPersistentDataContainer().has(ITEM_TOWER)) {
            // Paper can reset the age after the bootstrap guard cancels a despawn.
            expiredDuringStartup.add(item.getUniqueId());
        }
    }

    @Override
    public void close() {
        closed = true;
        holder = null;
        expiredDuringStartup.clear();
        if (active != null) {
            active.chunk().removePluginChunkTicket(plugin);
            active = null;
        }
        HandlerList.unregisterAll(this);
    }
}
