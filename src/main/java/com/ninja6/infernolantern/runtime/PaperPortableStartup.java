package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.award.PaperAwardSaveWitness;
import com.ninja6.infernolantern.pack.PackPlan;
import com.ninja6.infernolantern.catalog.LightReconciler;
import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.recovery.RecoveryEnvelope;
import com.ninja6.infernolantern.recovery.SavedRepairWorld;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.NativePortableCustody.AuthorizedRepair;
import com.ninja6.infernolantern.repository.RepositoryRecords.CatalogSnapshot;
import com.ninja6.infernolantern.repository.NativePortableCustody;
import com.ninja6.infernolantern.repository.NativePortableCustody.Placed;
import com.ninja6.infernolantern.repository.NativePortableCustody.SettledDrop;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Form;
import com.ninja6.infernolantern.repository.RepositoryRecords.Ground;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.scheduling.WorldScheduler.Anchor;
import com.ninja6.infernolantern.structure.PaperStructureEffects;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Verifies offline inventory custody and the current and historical structure footprints during startup. */
public final class PaperPortableStartup implements NativePortableCustody.Witness, Listener, AutoCloseable {
    private static final NamespacedKey ITEM_TOWER = new NamespacedKey("infernolantern", "item_tower");
    private static final NamespacedKey STRUCTURE_TOWER = new NamespacedKey("infernolantern", "structure_tower");
    private static final NamespacedKey STAGED = new NamespacedKey("infernolantern", "item_staged");
    private final JavaPlugin plugin;
    private final PaperHeldReservationGuard guard;
    private final GroundPolicy groundPolicy;
    private volatile PaperHeldRepair heldRepair;
    private volatile boolean repairOffered;
    private final String portableProvider;
    private volatile PortableAwardCapture.Held portableLease;
    private volatile Set<UUID> fencedPlayers = Set.of();
    private volatile boolean closed;
    private volatile Map<UUID, ObservedRecovery> observedRecoveries = Map.of();
    private final Set<UUID> expiredDuringStartup = new HashSet<>();
    private ChunkInspection inspection;
    private final List<Active> active = new ArrayList<>();
    private final Map<Anchor, Chunk> retainedTickets = new LinkedHashMap<>();
    private final Set<Cell> guardedCells = new HashSet<>();
    private volatile Map<Cell, UUID> currentCohortCells = Map.of();
    private volatile Map<Cell, String> cohortRestorations = Map.of();
    private volatile boolean cohort;

    public PaperPortableStartup(JavaPlugin plugin, PaperHeldReservationGuard guard, GroundPolicy groundPolicy) {
        this(plugin, guard, groundPolicy, "");
    }

    public PaperPortableStartup(JavaPlugin plugin, PaperHeldReservationGuard guard, GroundPolicy groundPolicy,
            String portableProvider) {
        this.plugin = plugin;
        this.guard = guard;
        this.groundPolicy = groundPolicy;
        this.portableProvider = portableProvider;
    }

    public void enableHeldRepair(OverrideSessions sessions, Predicate<CatalogSnapshot> catalogCurrent,
            Predicate<UUID> startPack, BiFunction<Player, PackPlan.Models, CommitPermit> readiness) {
        heldRepair = new PaperHeldRepair(plugin.getServer(), listener -> plugin.getServer().getPluginManager().registerEvents(listener, plugin),
                sessions, catalogCurrent, startPack, readiness, this::recheckWorldCustody, PaperCompactLanterns::reachable);
    }

    /** Retain historical anchors when the native owner publishes its current reservation projection. */
    public Set<Cell> heldRepairCells(Set<Cell> reservations) {
        if (!repairOffered || guardedCells.isEmpty()) return reservations;
        var all = new HashSet<>(reservations);
        all.addAll(guardedCells);
        return Set.copyOf(all);
    }

    @Override
    public boolean offersRepairAuthority(NativePortableCustody.Checkpoint checkpoint, CatalogSnapshot catalog) {
        var repair = checkpoint.interruptedRepair();
        var observed = observedRecoveries.get(checkpoint.tower().state().tower().id());
        if (heldRepair == null || closed || cohort || observed == null || !observed.checkpoint().equals(checkpoint)
                || observed.repairCapture() == null || repair == null || repair.capturedAnchors() == null
                || !checkpoint.holder().equals(repair.payment().contributor())
                || checkpoint.tower().state().tower().form() != Form.EXPANDED) return false;
        repairOffered = true;
        return true;
    }

    @Override
    public void requestRepairAuthority(NativePortableCustody.Checkpoint checkpoint, CatalogSnapshot catalog,
            CommitPermit retainedOwner, Consumer<Boolean> complete) {
        try {
            var observed = observedRecoveries.get(checkpoint.tower().state().tower().id());
            if (!repairOffered || closed || observed == null || !heldRepair.catalogCurrent(catalog)
                    || !observed.equals(observeSaves(checkpoint, observed.expected(), observed.databaseSha256()))
                    || !awaitOwner(() -> CompletableFuture.completedFuture(!closed && recheckWorldCustody()
                            && heldRepair.open(checkpoint, catalog, observed.databaseSha256(), retainedOwner, complete)))) {
                complete.accept(false);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            complete.accept(false);
        } catch (Exception unavailable) {
            complete.accept(false);
        }
    }

    @Override
    public AuthorizedRepair authorizedRepair(NativePortableCustody.Checkpoint checkpoint) throws Exception {
        if (closed || !repairOffered) return null;
        var observed = observedRecoveries.get(checkpoint.tower().state().tower().id());
        if (observed == null || !observed.equals(observeSaves(checkpoint, observed.expected(), observed.databaseSha256())))
            return null;
        var catalog = awaitOwner(() -> CompletableFuture.completedFuture(heldRepair.authorizedCatalog(checkpoint)));
        if (catalog == null || !heldRepair.catalogCurrent(catalog)) return null;
        return awaitOwner(() -> CompletableFuture.completedFuture(heldRepair.authorized(checkpoint)));
    }

    private record Expected(Path holderFile, ResourceBytes item, Path destinationFile,
                            List<SavedRepairWorld.Target> repairWorld) {}
    private record RepairCapture(String databaseSha256, String contributorSha256, String placerSha256,
                                 String anchorsSha256) {}
    private record ObservedRecovery(NativePortableCustody.Checkpoint checkpoint, Expected expected,
                                    String databaseSha256, String saveHash, String placerSaveHash, RepairCapture repairCapture) {}
    private record CheckedChunk(Chunk chunk, List<Footprint> footprints, Placed placement, State current, Ground drop,
                                Set<Cell> otherCurrentCells, Map<Cell, String> restoredTerrain, boolean unarmedPlacement) {
        boolean matches(ResourceBytes stack, GroundPolicy groundPolicy) {
            if (unarmedPlacement) return matchesUnarmedPlacement(footprints.getFirst(), chunk);
            return matchesFootprints(footprints, placement, current, drop, stack, chunk, groundPolicy,
                            otherCurrentCells, restoredTerrain);
        }
    }
    private record Active(CheckedChunk current, List<CheckedChunk> pinned, ResourceBytes stack, boolean recovering,
                          State placedState) {}
    record Footprint(long version, State placed, Ground drop) {
        private Anchor anchor() { return PaperPortableStartup.anchor(placed); }
    }

    private static Anchor anchor(State state) {
        var position = state.tower().position();
        return new Anchor(position.world(), position.x() >> 4, position.z() >> 4);
    }

    @Override
    public boolean matches(NativePortableCustody.Checkpoint checkpoint) throws Exception {
        return matches(checkpoint, "");
    }

    @Override
    public boolean matches(NativePortableCustody.Checkpoint checkpoint, String databaseSha256) throws Exception {
        if (closed) return false;
        UUID holder = checkpoint.holder();
        UUID actor = recoveryActor(checkpoint);
        if (actor == null) actor = holder;
        fencedPlayers = usesConfirmedPortableHandoff(checkpoint) ? Set.of()
                : holder.equals(actor) ? Set.of(holder) : Set.of(holder, actor);
        Expected expected = awaitOwner(() -> inspect(checkpoint));
        if (closed || expected == null) return false;
        if (needsPortableProvider(checkpoint)) {
            return acquirePortableLease(databaseSha256, List.of(portableAward(checkpoint, expected)));
        }
        var observed = observeSaves(checkpoint, expected, databaseSha256);
        if (observed == null) return false;
        if (recoveryActor(checkpoint) != null) observedRecoveries = Map.of(checkpoint.tower().state().tower().id(), observed);
        return !closed;
    }

    @Override
    public boolean matchesSettledAwards(List<NativePortableCustody.Checkpoint> checkpoints,
            Map<Cell, String> restoredTerrain) throws Exception {
        return matchesAwardCustody(checkpoints, restoredTerrain, List.of());
    }

    @Override
    public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
            Map<Cell, String> restoredTerrain, List<CampaignDelivery> heldDeliveries) throws Exception {
        return matchesAwardCustody(checkpoints, restoredTerrain, heldDeliveries, "");
    }

    @Override
    public boolean matchesAwardCustody(List<NativePortableCustody.Checkpoint> checkpoints,
            Map<Cell, String> restoredTerrain, List<CampaignDelivery> heldDeliveries, String databaseSha256) throws Exception {
        if (closed) return false;
        var holders = new HashSet<UUID>();
        for (var held : heldDeliveries) holders.add(held.recipient());
        var current = new HashMap<Cell, UUID>();
        for (var checkpoint : checkpoints) {
            UUID actor = recoveryActor(checkpoint);
            if (actor != null) holders.add(actor);
            if (!usesConfirmedPortableHandoff(checkpoint)) holders.add(checkpoint.holder());
            if (checkpoint.placed() != null) {
                var tower = checkpoint.tower().state();
                for (var component : tower.components()) {
                    if (component.kind() != ComponentKind.BLOCK) continue;
                    var cell = new Cell(component.world(), component.x(), component.y(), component.z());
                    if (current.putIfAbsent(cell, tower.tower().id()) != null) return false;
                }
            }
        }
        fencedPlayers = Set.copyOf(holders);
        currentCohortCells = Map.copyOf(current);
        cohortRestorations = restoredTerrain;
        cohort = true;
        var portable = new ArrayList<PaperPortableAwardProvider.Expected>();
        var recoveries = new HashMap<UUID, ObservedRecovery>();
        for (var checkpoint : checkpoints) {
            Expected expected = awaitOwner(() -> inspect(checkpoint));
            if (closed || expected == null) return false;
            if (needsPortableProvider(checkpoint)) {
                portable.add(portableAward(checkpoint, expected));
            } else {
                var observed = observeSaves(checkpoint, expected, databaseSha256);
                if (observed == null) return false;
                if (recoveryActor(checkpoint) != null) recoveries.put(checkpoint.tower().state().tower().id(), observed);
            }
        }
        if (!portable.isEmpty() && !acquirePortableLease(databaseSha256, portable)) return false;
        observedRecoveries = Map.copyOf(recoveries);
        return awaitOwner(() -> CompletableFuture.completedFuture(!closed && recheckWorldCustody()));
    }

    private static UUID recoveryActor(NativePortableCustody.Checkpoint checkpoint) {
        var placement = checkpoint.interruptedPlacement();
        if (placement != null) return placement.source().actor();
        var repair = checkpoint.interruptedRepair();
        if (repair != null) return repair.payment().contributor();
        var pickup = checkpoint.interruptedPickup();
        return pickup == null ? null : pickup.destination().actor();
    }

    private boolean needsPortableProvider(NativePortableCustody.Checkpoint checkpoint) {
        return !portableProvider.isEmpty() && checkpoint.tower().state().tower().form() == Form.PORTABLE
                && checkpoint.placed() == null && checkpoint.dropped() == null && checkpoint.interruptedPlacement() == null;
    }

    private boolean usesConfirmedPortableHandoff(NativePortableCustody.Checkpoint checkpoint) {
        return portableProvider.isEmpty() && (checkpoint.confirmedInitialAward() || checkpoint.confirmedPickup());
    }

    private static PaperPortableAwardProvider.Expected portableAward(NativePortableCustody.Checkpoint checkpoint,
            Expected expected) {
        return new PaperPortableAwardProvider.Expected(checkpoint.tower(), expected.item());
    }

    private PaperPortableAwardProvider currentPortableProvider() {
        PaperPortableAwardProvider result = null;
        for (var service : plugin.getServer().getServicesManager().getRegistrations(PaperPortableAwardProvider.class)) {
            if (!service.getPlugin().isEnabled() || !portableProvider.equals(service.getPlugin().getName())) continue;
            if (result != null) return null;
            result = service.getProvider();
        }
        return result;
    }

    private boolean acquirePortableLease(String databaseSha256, List<PaperPortableAwardProvider.Expected> awards)
            throws Exception {
        var request = new PaperPortableAwardProvider.Request(databaseSha256, awards);
        return awaitOwner(() -> {
            if (closed || portableLease != null) return CompletableFuture.completedFuture(false);
            var lease = PortableAwardCapture.acquire(request, this::currentPortableProvider).orElse(null);
            if (lease == null) return CompletableFuture.completedFuture(false);
            try {
                var players = new HashSet<>(fencedPlayers);
                players.addAll(lease.players());
                fencedPlayers = Set.copyOf(players);
                if (!playersOffline()) return CompletableFuture.completedFuture(false);
                portableLease = lease;
                return CompletableFuture.completedFuture(true);
            } finally {
                if (portableLease != lease) releasePortableLease(lease);
            }
        });
    }

    @Override
    public boolean recheckInterruptedPickup(NativePortableCustody.Checkpoint checkpoint) throws Exception {
        return checkpoint.interruptedPickup() != null && recheckInterruptedCustody(List.of(checkpoint));
    }

    @Override
    public boolean recheckInterruptedRepair(NativePortableCustody.Checkpoint checkpoint) throws Exception {
        return checkpoint.interruptedRepair() != null && recheckInterruptedCustody(List.of(checkpoint));
    }

    @Override
    public boolean recheckInterruptedCustody(List<NativePortableCustody.Checkpoint> checkpoints) throws Exception {
        var retained = observedRecoveries;
        if (closed || retained.size() != checkpoints.size()) return false;
        for (var checkpoint : checkpoints) {
            var observed = retained.get(checkpoint.tower().state().tower().id());
            if (observed == null || !observed.checkpoint().equals(checkpoint)
                    || !observed.equals(observeSaves(checkpoint, observed.expected(), observed.databaseSha256()))) return false;
        }
        return awaitOwner(() -> CompletableFuture.completedFuture(
                !closed && active.stream().anyMatch(Active::recovering) && recheckWorldCustody()
                        && retained.values().stream().allMatch(this::retainsRepairTargets)));
    }

    private boolean retainsRepairTargets(ObservedRecovery recovery) {
        if (recovery.repairCapture() == null) return true;
        UUID tower = recovery.checkpoint().tower().state().tower().id();
        return active.stream().anyMatch(state -> state.placedState() != null && state.placedState().tower().id().equals(tower)
                && recovery.expected().repairWorld().equals(savedRepairTargets(state.pinned(), tower)));
    }

    private <T> T awaitOwner(Supplier<CompletableFuture<T>> check) throws Exception {
        var expected = new CompletableFuture<T>();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                check.get().whenComplete((result, failure) -> {
                    if (failure == null) expected.complete(result);
                    else expected.completeExceptionally(failure);
                });
            } catch (RuntimeException unavailable) {
                expected.completeExceptionally(unavailable);
            }
        });
        return expected.get(30, TimeUnit.SECONDS);
    }

    private ObservedRecovery observeSaves(NativePortableCustody.Checkpoint checkpoint, Expected expected,
                                            String databaseSha256) {
        var placement = checkpoint.interruptedPlacement();
        if (placement != null) {
            var source = placement.source();
            return PaperAwardSaveWitness.syncPortablePlacementSlot(expected.holderFile(), source.actor(),
                            source.slot(), expected.item())
                    .filter(save -> save.world().equals(placement.placement().intent().after().tower().position().world()))
                    .map(save -> new ObservedRecovery(checkpoint, expected, databaseSha256, save.sha256(), null, null)).orElse(null);
        }
        var repair = checkpoint.interruptedRepair();
        if (repair == null || !repair.debitObserved()) {
            return matchesSaves(checkpoint, expected) ? new ObservedRecovery(checkpoint, expected, databaseSha256, null, null, null) : null;
        }
        var payment = repair.payment();
        var tower = checkpoint.tower().state().tower();
        String placerSha256 = null;
        if (!checkpoint.holder().equals(payment.contributor())) {
            var placer = PaperAwardSaveWitness.inspectSavedAbsence(expected.holderFile(), checkpoint.holder(), tower.id());
            if (placer.isEmpty()) return null;
            placerSha256 = placer.get().sha256();
        }
        var contributor = PaperAwardSaveWitness.inspectRepairRemainder(expected.destinationFile(), payment.contributor(),
                        payment.slot(), payment.remainder(), tower.id())
                .filter(save -> save.world().equals(tower.position().world()) && !save.sha256().equals(repair.sourceCheckpoint()));
        if (contributor.isEmpty()) return null;
        String debit = contributor.get().sha256();
        if (repair.capturedDebit() != null && !repair.capturedDebit().equals(debit)) return null;
        var capture = inspectRepairCapture(expected.repairWorld(), databaseSha256, debit, placerSha256);
        if (repair.capturedAnchors() != null && (capture == null
                || !repair.capturedAnchors().equals(capture.anchorsSha256()))) return null;
        return new ObservedRecovery(checkpoint, expected, databaseSha256, debit, placerSha256, capture);
    }

    private static RepairCapture inspectRepairCapture(List<SavedRepairWorld.Target> targets, String databaseSha256,
                                                      String contributorSha256, String placerSha256) {
        if (targets.isEmpty() || databaseSha256.isEmpty()) return null;
        return SavedRepairWorld.capture(targets, false)
                .map(anchors -> new RepairCapture(databaseSha256, contributorSha256, placerSha256, anchors)).orElse(null);
    }

    private boolean matchesSaves(NativePortableCustody.Checkpoint checkpoint, Expected expected) {
        if (checkpoint.placed() == null && checkpoint.dropped() == null) {
            return usesConfirmedPortableHandoff(checkpoint)
                    || PaperAwardSaveWitness.matchesSavedSlot(expected.holderFile(), checkpoint.holder(),
                    checkpoint.slot(), expected.item());
        }
        UUID tower = checkpoint.tower().state().tower().id();
        var pickup = checkpoint.interruptedPickup();
        var repair = checkpoint.interruptedRepair();
        if (repair != null) {
            var payment = repair.payment();
            return PaperAwardSaveWitness.matchesSavedAbsence(expected.holderFile(), checkpoint.holder(), tower)
                    && (checkpoint.holder().equals(payment.contributor())
                        || PaperAwardSaveWitness.matchesSavedAbsence(expected.destinationFile(), payment.contributor(), tower))
                    && PaperAwardSaveWitness.syncStorageSlot(expected.destinationFile(), payment.contributor(),
                            payment.slot(), payment.before()).filter(save -> save.sha256().equals(repair.sourceCheckpoint()))
                            .isPresent();
        }
        if (pickup == null) {
            return PaperAwardSaveWitness.matchesSavedAbsence(expected.holderFile(), checkpoint.holder(), tower);
        }
        var destination = pickup.destination();
        return (checkpoint.holder().equals(destination.actor())
                || PaperAwardSaveWitness.matchesSavedAbsence(expected.holderFile(), checkpoint.holder(), tower))
                && PaperAwardSaveWitness.matchesSavedEmptyDestination(expected.destinationFile(),
                        destination.actor(), destination.slot(), tower);
    }

    private boolean playersOffline() {
        return fencedPlayers.stream().allMatch(player -> {
            var online = plugin.getServer().getPlayer(player);
            return online == null || heldRepair != null && heldRepair.permitsOnline(online);
        });
    }

    private CompletableFuture<Expected> inspect(NativePortableCustody.Checkpoint checkpoint) {
        return inspect(checkpoint, false);
    }

    CompletableFuture<List<SavedRepairWorld.Target>> retainLiveRepair(NativePortableCustody.Checkpoint checkpoint) {
        if (checkpoint.interruptedRepair() == null || checkpoint.interruptedRepair().debitObserved()
                || checkpoint.placed() == null) return CompletableFuture.completedFuture(List.of());
        return inspect(checkpoint, true).thenApply(expected -> expected == null ? List.of() : expected.repairWorld());
    }

    boolean recheckLiveRepair(List<SavedRepairWorld.Target> targets, UUID tower) {
        return !closed && !targets.isEmpty() && recheckWorldCustody()
                && active.stream().anyMatch(state -> state.placedState() != null && state.placedState().tower().id().equals(tower)
                        && targets.equals(savedRepairTargets(state.pinned(), tower)));
    }

    private CompletableFuture<Expected> inspect(NativePortableCustody.Checkpoint checkpoint, boolean passive) {
        var server = plugin.getServer();
        if (closed || !playersOffline()) return CompletableFuture.completedFuture(null);
        boolean needsFile = requiresRecordedPortableSlot(checkpoint);
        Path file = needsFile ? PaperAwardSaveWitness.playerDataFile(server, checkpoint.holder()).orElse(null) : null;
        if (needsFile && file == null) return CompletableFuture.completedFuture(null);

        UUID actor = recoveryActor(checkpoint);
        boolean recovering = actor != null;
        Path destinationFile = null;
        if (recovering) {
            destinationFile = actor.equals(checkpoint.holder())
                    ? file : PaperAwardSaveWitness.playerDataFile(server, actor).orElse(null);
            if (destinationFile == null) return CompletableFuture.completedFuture(null);
        }

        Placed placed = checkpoint.placed();
        SettledDrop dropped = checkpoint.dropped();
        Placed placement = dropped == null ? placed : dropped.placement();
        Ground drop = dropped == null ? null : dropped.breaking().intent().after().ground();
        ItemStack appearance = placement == null ? null : ItemStack.deserializeBytes(placement.compactHelmet().copy());
        if (appearance != null && !PaperItemIdentity.matchesGroundPolicy(appearance, groundPolicy))
            return CompletableFuture.completedFuture(null);
        ResourceBytes stack = dropped == null ? null : expectedDrop(dropped, appearance);
        var pickup = checkpoint.interruptedPickup();
        if (pickup != null && !pickup.destination().bytes().equals(stack))
            return CompletableFuture.completedFuture(null);
        var footprints = new ArrayList<Footprint>();
        ResourceBytes item = verifyItems(checkpoint, footprints, stack);
        if (item == null || placement != null && !placement.source().bytes().equals(item))
            return CompletableFuture.completedFuture(null);
        var intended = checkpoint.interruptedPlacement();
        if (intended != null) {
            if (!intended.source().bytes().equals(item)) return CompletableFuture.completedFuture(null);
            var intent = intended.placement().intent();
            footprints.add(new Footprint(intent.expectedRowVersion(), intent.after(), null));
        }
        var expected = new Expected(file, item, destinationFile, List.of());
        if (footprints.isEmpty() && placement == null) return CompletableFuture.completedFuture(expected);

        if (placement != null && (dropped != null || !placement.current().equals(placement.placement()))) {
            var intent = placement.placement().intent();
            footprints.add(new Footprint(intent.expectedRowVersion(), intent.after(), null));
        }
        for (var operation : checkpoint.expandedHistory()) {
            if (placed != null && operation.equals(placed.current())) continue;
            var intent = operation.intent();
            if (intent.after().tower().position() != null) {
                State after = intent.after();
                if (LightReconciler.KIND.equals(intent.kind())) {
                    // Light never replaces the published visual. Record only the touched voxel.
                    var changed = after.components().stream().filter(c -> !operation.before().components().contains(c)).toList();
                    after = new State(after.tower(), null, changed);
                }
                footprints.add(new Footprint(intent.expectedRowVersion(), after, null));
            }
        }
        footprints.sort(Comparator.comparingLong(Footprint::version));
        var byChunk = new LinkedHashMap<Anchor, List<Footprint>>();
        for (var footprint : footprints) {
            byChunk.computeIfAbsent(footprint.anchor(), key -> new ArrayList<>()).add(footprint);
        }
        Anchor custodyAnchor = null;
        var guarded = new HashSet<Cell>();
        if (placement != null || intended != null) {
            State state = intended != null ? intended.placement().intent().after()
                    : placed == null ? placement.current().intent().after() : checkpoint.tower().state();
            var position = state.tower().position();
            guarded.add(new Cell(position.world(), position.x(), position.y(), position.z()));
            guarded.add(new Cell(position.world(), position.x(), Math.addExact(position.y(), 1), position.z()));
            for (var component : state.components()) {
                if (placed != null ? component.kind() == ComponentKind.BLOCK : changedBlock(component))
                    guarded.add(new Cell(component.world(), component.x(), component.y(), component.z()));
            }
            if (intended == null) {
                custodyAnchor = anchor(state);
                byChunk.computeIfAbsent(custodyAnchor, key -> new ArrayList<>());
            }
        }
        Anchor current = custodyAnchor;
        var id = checkpoint.tower().state().tower().id();
        var otherCurrentCells = new HashSet<Cell>();
        for (var entry : currentCohortCells.entrySet()) {
            if (!id.equals(entry.getValue())) otherCurrentCells.add(entry.getKey());
        }
        var otherCells = Set.copyOf(otherCurrentCells);
        boolean retainHistory = cohort || recovering || !checkpoint.expandedHistory().isEmpty();
        if (retainHistory) {
            for (var footprint : footprints) {
                for (var component : footprint.placed().components()) {
                    if (changedBlock(component))
                        guarded.add(new Cell(component.world(), component.x(), component.y(), component.z()));
                }
            }
        }
        if (!guarded.isEmpty()) {
            guarded.addAll(guardedCells);
            if (!guard.publish(guarded)) return CompletableFuture.completedFuture(null);
            guardedCells.addAll(guarded);
        }
        if (inspection != null) throw new IllegalStateException("Custody inspection already started");
        var inspecting = new ChunkInspection(plugin, retainedTickets);
        inspection = inspecting;
        var chunks = new LinkedHashMap<Anchor, CompletableFuture<Chunk>>();
        try {
            for (var anchor : byChunk.keySet()) {
                var world = server.getWorld(anchor.world());
                if (world == null) {
                    finishInspection(inspecting);
                    return CompletableFuture.completedFuture(null);
                }
                chunks.put(anchor, passive ? inspecting.loadPresent(world, anchor) : inspecting.load(world, anchor));
            }
            return inspecting.verify(chunks.values(), () -> {
                if (closed || !server.isPrimaryThread() || !playersOffline()) return null;
                if (drop != null && expiredDuringStartup.contains(drop.entity())) return null;
                var verified = new ArrayList<CheckedChunk>();
                CheckedChunk currentChunk = null;
                for (var entry : byChunk.entrySet()) {
                    boolean currentEntry = entry.getKey().equals(current);
                    var checked = new CheckedChunk(chunks.get(entry.getKey()).join(), List.copyOf(entry.getValue()),
                            currentEntry ? placed : null, currentEntry && placed != null ? checkpoint.tower().state() : null,
                            currentEntry ? drop : null, otherCells, cohortRestorations, intended != null);
                    if (!checked.matches(stack, groundPolicy)) return null;
                    if (currentEntry) currentChunk = checked;
                    if (currentEntry || retainHistory) verified.add(checked);
                }
                if (currentChunk != null || retainHistory && !verified.isEmpty()) {
                    active.add(new Active(currentChunk, List.copyOf(verified), stack, retainHistory,
                            placed == null ? null : checkpoint.tower().state()));
                    inspecting.transfer(retainHistory ? chunks.keySet() : Set.of(current));
                }
                if (checkpoint.interruptedRepair() != null && (passive || checkpoint.interruptedRepair().debitObserved())
                        && currentChunk != null && placed != null) {
                    var targets = savedRepairTargets(verified, checkpoint.tower().state().tower().id());
                    return new Expected(expected.holderFile(), expected.item(), expected.destinationFile(), targets);
                }
                return expected;
            }, () -> finishInspection(inspecting));
        } catch (RuntimeException unavailable) {
            finishInspection(inspecting);
            throw unavailable;
        }
    }

    private void finishInspection(ChunkInspection inspecting) {
        inspecting.close();
        if (inspection == inspecting) inspection = null;
    }

    /** Owner-thread tickets for loads that must stay resident until the aggregate footprint check. */
    static final class ChunkInspection implements AutoCloseable {
        private final Plugin plugin;
        private final LinkedHashMap<Anchor, Chunk> tickets = new LinkedHashMap<>();
        private final Map<Anchor, Chunk> retained;
        private boolean closed;

        ChunkInspection(Plugin plugin) {
            this(plugin, new LinkedHashMap<>());
        }

        ChunkInspection(Plugin plugin, Map<Anchor, Chunk> retained) {
            this.plugin = plugin;
            this.retained = retained;
        }

        CompletableFuture<Chunk> load(World world, Anchor anchor) {
            Chunk existing = retained.get(anchor);
            if (existing != null) return CompletableFuture.completedFuture(existing);
            return world.getChunkAtAsync(anchor.chunkX(), anchor.chunkZ(), false).thenApply(chunk -> {
                if (!plugin.getServer().isPrimaryThread()) throw new IllegalStateException("Paper owner required");
                if (closed || chunk == null || !chunk.isLoaded() || chunk.getX() != anchor.chunkX()
                        || chunk.getZ() != anchor.chunkZ() || !chunk.getWorld().getUID().equals(anchor.world())
                        || !chunk.addPluginChunkTicket(plugin)) return null;
                tickets.put(anchor, chunk);
                return chunk;
            });
        }

        CompletableFuture<Chunk> loadPresent(World world, Anchor anchor) {
            if (!plugin.getServer().isPrimaryThread()) throw new IllegalStateException("Paper owner required");
            if (closed || !world.isChunkLoaded(anchor.chunkX(), anchor.chunkZ())) return CompletableFuture.completedFuture(null);
            var chunk = world.getChunkAt(anchor.chunkX(), anchor.chunkZ());
            if (!chunk.isEntitiesLoaded() || !chunk.addPluginChunkTicket(plugin)) return CompletableFuture.completedFuture(null);
            tickets.put(anchor, chunk);
            return CompletableFuture.completedFuture(chunk);
        }

        <T> CompletableFuture<T> verify(Collection<CompletableFuture<Chunk>> chunks, Supplier<T> check,
                                         Runnable finished) {
            var server = plugin.getServer();
            return CompletableFuture.allOf(chunks.toArray(CompletableFuture<?>[]::new))
                    .thenApply(ignored -> closed ? null : check.get())
                    .whenCompleteAsync((result, failure) -> finished.run(), task -> {
                        if (server.isPrimaryThread()) task.run();
                        else server.getScheduler().runTask(plugin, task);
                    });
        }

        void transfer(Set<Anchor> anchors) {
            for (var anchor : anchors) {
                var chunk = tickets.remove(anchor);
                if (chunk != null) retained.put(anchor, chunk);
            }
        }

        @Override
        public void close() {
            closed = true;
            for (var chunk : tickets.values()) chunk.removePluginChunkTicket(plugin);
            tickets.clear();
        }
    }

    private ResourceBytes expectedDrop(SettledDrop dropped, ItemStack appearance) {
        var token = ItemLifecycle.token(dropped.breaking().intent().after().tower());
        return new ResourceBytes(new PaperItemIdentity().create(appearance, token, groundPolicy).serializeAsBytes());
    }

    private ResourceBytes verifyItems(NativePortableCustody.Checkpoint checkpoint, List<Footprint> footprints,
                                      ResourceBytes currentDrop) {
        var identity = new PaperItemIdentity();
        var cycles = checkpoint.cycles();
        var awarded = checkpoint.history().getFirst().intent().after().tower();
        ResourceBytes item = cycles.isEmpty() ? checkpoint.item() : cycles.getFirst().placementSource().bytes();
        var initial = ItemStack.deserializeBytes(item.copy());
        if (!PaperItemIdentity.matchesGroundPolicy(initial, groundPolicy)
                || identity.read(initial).filter(ItemLifecycle.token(awarded)::equals).isEmpty()) {
            return null;
        }
        var portable = new HashMap<Long, ResourceBytes>();
        portable.put(awarded.generation(), item);
        var groundSources = new HashMap<Long, ResourceBytes>();
        if (currentDrop != null) groundSources.put(checkpoint.tower().state().tower().generation(), currentDrop);
        for (var cycle : cycles) {
            if (!item.equals(cycle.placementSource().bytes())) return null;
            var pickup = cycle.pickup();
            var source = ItemStack.deserializeBytes(cycle.pickupSource().bytes().copy());
            if (!PaperItemIdentity.matchesGroundPolicy(source, groundPolicy)
                    || identity.read(source).filter(ItemLifecycle.token(pickup.before().tower())::equals).isEmpty()) return null;
            groundSources.put(pickup.before().tower().generation(), cycle.pickupSource().bytes());
            var retrieved = pickup.intent().after().tower();
            item = new ResourceBytes(identity.create(source, ItemLifecycle.token(retrieved), groundPolicy)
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
        for (var rollback : checkpoint.pickupRollbacks()) {
            if (!rollback.destination().bytes().equals(groundSources.get(rollback.operation().before().tower().generation())))
                return null;
        }
        return item;
    }

    static boolean matchesUnarmedPlacement(Footprint footprint, Chunk chunk) {
        if (chunk == null || !chunk.isLoaded() || !chunk.isEntitiesLoaded()) return false;
        for (var component : footprint.placed().components()) {
            if (component.kind() == ComponentKind.ENTITY && chunk.getWorld().getEntity(component.entity()) != null)
                return false;
        }
        return restored(List.of(footprint), chunk);
    }

    static boolean restored(List<Footprint> footprints, Chunk chunk) {
        return matchesFootprints(footprints, null, null, null, null, chunk, GroundPolicy.DEFAULT, Set.of(), Map.of());
    }

    private record FootprintProjection(Map<Cell, String> terrain, List<Component> clearance, Set<UUID> removed,
                                       Component visual, UUID tower) {}

    private static List<SavedRepairWorld.Target> savedRepairTargets(List<CheckedChunk> retained, UUID tower) {
        var targets = new ArrayList<SavedRepairWorld.Target>();
        for (var checked : retained) {
            var chunk = checked.chunk();
            var anchor = new Anchor(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
            var projection = projectFootprints(checked.footprints(), checked.current(), anchor,
                    checked.otherCurrentCells(), checked.restoredTerrain());
            if (projection == null || !tower.equals(projection.tower()) || checked.drop() != null) return List.of();
            var blocks = new LinkedHashMap<>(projection.terrain());
            for (var component : projection.clearance()) {
                var cell = new Cell(component.world(), component.x(), component.y(), component.z());
                blocks.put(cell, chunk.getBlock(cell.x() & 15, cell.y(), cell.z() & 15).getBlockData().getAsString());
            }
            var visual = projection.visual() == null ? null : new SavedRepairWorld.Visual(projection.visual(),
                    checked.current().tower().deploymentRevision(), checked.placement().current().intent().id(),
                    checked.placement().helmet());
            if (blocks.isEmpty() && visual == null && projection.removed().isEmpty()) return List.of();
            targets.add(new SavedRepairWorld.Target(chunk.getWorld().getWorldPath(), anchor, blocks, visual,
                    tower, projection.removed()));
        }
        return List.copyOf(targets);
    }

    static boolean matchesFootprints(List<Footprint> footprints, Placed placed, State current, Ground drop,
                                             ResourceBytes stack, Chunk chunk, GroundPolicy groundPolicy, Set<Cell> otherCurrentCells,
                                             Map<Cell, String> restoredTerrain) {
        if (chunk == null || !chunk.isLoaded()) return false;
        var anchor = new Anchor(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        var projection = projectFootprints(footprints, current, anchor, otherCurrentCells, restoredTerrain);
        if (projection == null) return false;
        var visual = projection.visual();
        String tower = projection.tower().toString();
        if (drop != null && !anchor.equals(new Anchor(drop.world(), drop.chunkX(), drop.chunkZ()))) return false;
        boolean found = false;
        for (var entity : chunk.getEntities()) {
            if (projection.removed().contains(entity.getUniqueId())) return false;
            if (visual != null && visual.entity().equals(entity.getUniqueId())) {
                if (found || !PaperStructureEffects.matchesPublishedVisual(entity, visual, current.tower(),
                        placed.current().intent().id(), placed.helmet())) return false;
                found = true;
            } else if (drop != null && drop.entity().equals(entity.getUniqueId())) {
                if (found || !(entity instanceof Item item) || !matchesDrop(item, drop, stack, groundPolicy)) return false;
                found = true;
            } else if (tower.equals(entity.getPersistentDataContainer().get(STRUCTURE_TOWER, PersistentDataType.STRING))
                    || entity instanceof Item item && tower.equals(item.getItemStack().getPersistentDataContainer()
                            .get(ITEM_TOWER, PersistentDataType.STRING))) return false;
        }
        if ((visual != null || drop != null) && !found) return false;
        for (var component : projection.clearance()) {
            var actual = chunk.getBlock(component.x() & 15, component.y(), component.z() & 15).getBlockData();
            if (!PaperCompactLanterns.matchesTerrain(component, actual)) return false;
        }
        for (var entry : projection.terrain().entrySet()) {
            Cell cell = entry.getKey();
            String actual = chunk.getBlock(cell.x() & 15, cell.y(), cell.z() & 15).getBlockData().getAsString();
            if (!actual.equals(entry.getValue())) return false;
        }
        return true;
    }

    private static boolean changedBlock(Component component) {
        return component.kind() == ComponentKind.BLOCK && !component.originalState().equals(component.expectedState());
    }

    private static FootprintProjection projectFootprints(List<Footprint> footprints, State current, Anchor anchor,
            Set<Cell> otherCurrentCells, Map<Cell, String> restoredTerrain) {
        var terrain = new LinkedHashMap<Cell, String>();
        var clearance = new ArrayList<Component>();
        var removed = new HashSet<UUID>();
        UUID tower = (current == null ? footprints.getFirst().placed() : current).tower().id();
        for (var footprint : footprints) {
            if (!anchor.equals(footprint.anchor())) return null;
            var retrieved = footprint.drop();
            if (retrieved != null) {
                if (!anchor.equals(new Anchor(retrieved.world(), retrieved.chunkX(), retrieved.chunkZ()))) return null;
                removed.add(retrieved.entity());
            }
            for (var component : footprint.placed().components()) {
                if (!anchor.world().equals(component.world())
                        || component.x() >> 4 != anchor.chunkX() || component.z() >> 4 != anchor.chunkZ()) return null;
                if (changedBlock(component)) {
                    var cell = new Cell(component.world(), component.x(), component.y(), component.z());
                    // The current owner of a shared historical cell proves its own terrain.
                    if (!otherCurrentCells.contains(cell)) {
                        terrain.put(cell, restoredTerrain.getOrDefault(cell, component.originalState()));
                    }
                } else if (component.kind() == ComponentKind.ENTITY) {
                    removed.add(component.entity());
                }
            }
        }
        Component visual = null;
        if (current != null) {
            if (!anchor.equals(anchor(current))) return null;
            for (var component : current.components()) {
                if (component.kind() == ComponentKind.BLOCK) {
                    var cell = new Cell(component.world(), component.x(), component.y(), component.z());
                    if (PaperCompactLanterns.unchangedBlock(component)) {
                        terrain.remove(cell);
                        clearance.add(component);
                    } else {
                        terrain.put(cell, component.expectedState());
                    }
                } else {
                    visual = component;
                }
            }
            if (visual == null) return null;
        }
        return new FootprintProjection(terrain, clearance, removed, visual, tower);
    }

    private static boolean matchesDrop(Item item, Ground drop, ResourceBytes stack, GroundPolicy groundPolicy) {
        var tags = item.getPersistentDataContainer();
        return item.isValid() && item.isPersistent() && item.hasGravity() && !item.isInvulnerable()
                && item.isUnlimitedLifetime() != groundPolicy.despawns() && item.canPlayerPickup()
                && item.getOwner() == null && item.getThrower() == null
                && !tags.has(STAGED)
                && drop.deliveryOperation().toString().equals(tags.get(PaperItemIdentity.OPERATION, PersistentDataType.STRING))
                && stack.equals(new ResourceBytes(item.getItemStack().serializeAsBytes()));
    }

    /** Recheck on the owner immediately before handing custody to the gameplay routes. */
    public boolean recheckWorldCustody() {
        if (!hasCustody()) return true;
        if (!playersOffline() || portableLease != null
                && !portableLease.current(this::currentPortableProvider)) return false;
        for (var state : active) {
            Ground drop = state.current() == null ? null : state.current().drop();
            if (drop != null && expiredDuringStartup.contains(drop.entity())) return false;
            for (var checked : state.pinned()) {
                if (state.recovering() && !checked.chunk().isEntitiesLoaded()
                        || !checked.matches(state.stack(), groundPolicy)) return false;
            }
        }
        return true;
    }

    public boolean hasWorldCustody() { return !active.isEmpty(); }

    public boolean configuredProviderAvailable() {
        return portableProvider.isEmpty() || currentPortableProvider() != null;
    }

    /** Hand off custody on the owner once the native safeguards are installed. */
    boolean handoffAdditionalCustody() {
        var lease = portableLease;
        return lease == null || lease.current(this::currentPortableProvider) && releaseAdditionalCustody();
    }

    private boolean releaseAdditionalCustody() {
        var lease = portableLease;
        portableLease = null;
        return lease == null || releasePortableLease(lease);
    }

    private boolean releasePortableLease(PortableAwardCapture.Held lease) {
        boolean released = lease.release();
        if (!released) plugin.getLogger().warning("The portable award evidence provider failed to release startup custody.");
        return released;
    }

    @Override
    public boolean requiresRecordedPortableSlot(NativePortableCustody.Checkpoint checkpoint) {
        return !needsPortableProvider(checkpoint) && !usesConfirmedPortableHandoff(checkpoint);
    }

    @Override public boolean hasAdditionalCustody() { return portableLease != null; }

    public boolean hasCustody() { return hasWorldCustody() || hasAdditionalCustody() || cohort && !fencedPlayers.isEmpty(); }

    public List<Item> groundItems() {
        var items = new ArrayList<Item>();
        for (var state : active) {
            var current = state.current();
            if (current == null || current.drop() == null) continue;
            if (!(current.chunk().getWorld().getEntity(current.drop().entity()) instanceof Item item))
                throw new IllegalStateException("Matched ground item disappeared during startup");
            items.add(item);
        }
        return List.copyOf(items);
    }

    public List<State> placedStates() {
        return active.stream().map(Active::placedState).filter(java.util.Objects::nonNull).toList();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(PlayerLoginEvent event) {
        if (event.getResult() == PlayerLoginEvent.Result.ALLOWED && fencedPlayers.contains(event.getPlayer().getUniqueId())
                && (heldRepair == null || !heldRepair.admitLogin(event.getPlayer()))) {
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
        try {
            if (heldRepair != null) heldRepair.close();
            fencedPlayers = Set.of();
            observedRecoveries = Map.of();
            expiredDuringStartup.clear();
            if (inspection != null) finishInspection(inspection);
            active.clear();
            for (var chunk : retainedTickets.values()) chunk.removePluginChunkTicket(plugin);
            retainedTickets.clear();
            guardedCells.clear();
            currentCohortCells = Map.of();
            cohortRestorations = Map.of();
            HandlerList.unregisterAll(this);
        } finally {
            releaseAdditionalCustody();
        }
    }
}
