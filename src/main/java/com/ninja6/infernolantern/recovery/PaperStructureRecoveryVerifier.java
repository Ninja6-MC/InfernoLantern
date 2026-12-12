package com.ninja6.infernolantern.recovery;

import com.ninja6.infernolantern.item.GroundPolicy;
import com.ninja6.infernolantern.item.ItemLifecycle;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.ComponentKind;
import com.ninja6.infernolantern.repository.RepositoryRecords.Ground;
import com.ninja6.infernolantern.repository.RepositoryRecords.Operation;
import com.ninja6.infernolantern.repository.RepositoryRecords.Phase;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;
import com.ninja6.infernolantern.repository.RepositoryRecords.TowerSnapshot;
import com.ninja6.infernolantern.structure.PaperStructureEffects;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

import static com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;
import static com.ninja6.infernolantern.repository.RepositoryRecords.STRUCTURE_EXIT_RECOVER;

/** Read-only observations and fenced owner effects for an exact pending native administrator exit. */
public final class PaperStructureRecoveryVerifier {
    public enum Physical {
        BEFORE_WITH_STAGE, AFTER_WITH_STAGE, MIXED, UNKNOWN, UNSUPPORTED, TERMINAL
    }

    /**
     * The witness supplies independently established custody coverage for this exact frozen
     * operation and representation. It must establish the matched save set, complete search
     * scope, prior visual lineage, expected item bytes and saved entity ticks independently of
     * the live entities. Staged items use Paper's unlimited-lifetime sentinel. The saved tick
     * count is the separate persisted entity lifetime and may only advance after loading.
     * The provenance must change when any independently covered evidence changes.
     */
    public record Expected(UUID visualOperation, ResourceBytes visualHelmet, ResourceBytes groundStack, int savedTicksLived,
                           PaperRecoveryPort.CoverageProof coverage) {
        public Expected {
            Objects.requireNonNull(visualOperation);
            Objects.requireNonNull(visualHelmet);
            Objects.requireNonNull(groundStack);
            Objects.requireNonNull(coverage);
            if (visualHelmet.size() == 0 || groundStack.size() == 0 || savedTicksLived < 0) {
                throw new IllegalArgumentException("Exact visual, ground stack and saved entity ticks are required");
            }
        }
    }

    @FunctionalInterface
    public interface Witness {
        /** Called on the owner thread. Return null when independent evidence is unavailable. */
        Expected expected(Operation operation, TowerSnapshot tower);
    }

    /** An immutable observation retained by the verifier that created it. */
    public static final class Observation {
        private final PaperStructureRecoveryVerifier verifier;
        private final Operation operation;
        private final TowerSnapshot tower;
        private final Expected expected;
        private final Physical physical;
        private final boolean authorized;
        private final int ticksLived;

        private Observation(PaperStructureRecoveryVerifier verifier, Operation operation, TowerSnapshot tower,
                            Expected expected, Physical physical, boolean authorized, int ticksLived) {
            this.verifier = verifier;
            this.operation = operation;
            this.tower = tower;
            this.expected = expected;
            this.physical = physical;
            this.authorized = authorized;
            this.ticksLived = ticksLived;
        }

        public Physical physical() { return physical; }
        public Coverage coverage() {
            return expected == null ? Coverage.INCOMPLETE : expected.coverage().coverage();
        }
        public boolean authorized() { return authorized; }

        /**
         * A verified input for a future coordinator. The result grants no permission to commit
         * or publish. An exact BEFORE still has an inert stage that a database rollback cannot remove.
         */
        public boolean candidate() {
            return physical == Physical.AFTER_WITH_STAGE && operation.phase() == Phase.EFFECTS_APPLIED
                    && coverage() == Coverage.MATCHED_COMPLETE && authorized;
        }
    }

    private static final NamespacedKey STRUCTURE_TOWER = key("structure_tower");
    private static final NamespacedKey STRUCTURE_REVISION = key("structure_revision");
    private static final NamespacedKey STRUCTURE_OPERATION = key("structure_operation");
    private static final NamespacedKey ITEM_TOWER = key("item_tower");
    private static final NamespacedKey STAGED = key("item_staged");
    private static final String IRON_BASE = "minecraft:iron_block";
    private static final Set<String> AIR = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air");
    private static final Pattern POLICY = Pattern.compile(
            ", policy=Policy\\[revision=(0|[1-9][0-9]*), expansionPercent=([^,]+), "
                    + "cooldownMillis=(0|[1-9][0-9]*), now=(0|[1-9][0-9]*), explicitOverride=true\\]\\]");

    private enum View { STAGED, RELOADED, VISUAL_REMOVED }

    private record Manifest(Position base, List<Component> blocks, Component visual) {}
    private record Live(Observation observation, Item stage, ArmorStand visual) {
        private Live(Observation observation) { this(observation, null, null); }
    }

    private final Witness witness;
    private final BiPredicate<Operation, TowerSnapshot> authorized;
    private final PaperItemIdentity identity = new PaperItemIdentity();

    /** Both callbacks supply current evidence without writing Paper state or performing blocking I/O. */
    public PaperStructureRecoveryVerifier(Witness witness, BiPredicate<Operation, TowerSnapshot> authorized) {
        this.witness = Objects.requireNonNull(witness);
        this.authorized = Objects.requireNonNull(authorized);
    }

    public Observation observe(Operation operation, TowerSnapshot tower) {
        requireOwner();
        return capture(operation, tower, View.STAGED).observation();
    }

    /** Quarantine only the exact otherwise eligible stage before capturing authority to commit. */
    Observation quarantine(Operation operation, TowerSnapshot tower, GroundPolicy policy, CommitPermit permit) {
        requireOwner();
        var live = capture(operation, tower, View.RELOADED);
        if (!eligible(live, policy)) return null;
        permit.requireValid();
        if (live.stage().canMobPickup()) live.stage().setCanMobPickup(false);
        var checked = capture(operation, tower, View.STAGED);
        return eligible(checked, policy) && same(live.observation(), checked.observation()) ? checked.observation() : null;
    }

    /** Publish the observed stage after a fresh durable commit, during the same fenced attempt. */
    boolean publish(Observation previous, Operation operation, TowerSnapshot tower, GroundPolicy policy, CommitPermit permit) {
        requireOwner();
        if (!owns(previous, operation, tower)) return false;
        var live = capture(operation, tower, View.STAGED);
        if (!eligible(live, policy) || !same(previous, live.observation())) return false;

        permit.requireValid();
        live.visual().remove();
        // Removing the old entity may notify listeners. Check all remaining evidence again.
        var afterRemoval = capture(operation, tower, View.VISUAL_REMOVED);
        if (!eligible(afterRemoval, policy) || !same(live.observation(), afterRemoval.observation())) return false;
        var item = afterRemoval.stage();
        permit.requireValid();
        try {
            // The staging marker and pickup fence survive until everything else is ready.
            // Paper restores finite native age from ticksLived when unlimited lifetime is disabled.
            item.setUnlimitedLifetime(!policy.despawns());
            item.setGravity(true);
            item.setInvulnerable(false);
            permit.requireValid();
            item.setCanPlayerPickup(true);
            item.setPickupDelay(20);
            item.getPersistentDataContainer().remove(STAGED);
            return true;
        } catch (RuntimeException failedPublication) {
            item.getPersistentDataContainer().set(STAGED, PersistentDataType.BYTE, (byte) 1);
            item.setCanPlayerPickup(false);
            item.setCanMobPickup(false);
            item.setInvulnerable(true);
            item.setGravity(false);
            item.setUnlimitedLifetime(true);
            return false;
        }
    }

    private static boolean eligible(Live live, GroundPolicy policy) {
        return live.observation().candidate()
                && PaperItemIdentity.matchesGroundPolicy(live.stage().getItemStack(), policy);
    }

    private Live capture(Operation operation, TowerSnapshot tower, View view) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(tower);
        if (!operation.pending()) return unknown(operation, tower, Physical.TERMINAL);
        var context = RecoveryEnvelope.decode(operation.intent().effects()).orElse(null);
        if (!compatible(operation, tower, context)) return unknown(operation, tower, Physical.UNSUPPORTED);

        var manifest = manifest(operation.before().tower().position(), operation.before().components());
        var drop = operation.intent().after().ground();
        if (manifest == null || manifest.visual().entity().equals(drop.entity())) {
            return unknown(operation, tower, Physical.UNSUPPORTED);
        }

        try {
            var expected = witness.expected(operation, tower);
            if (expected == null) return unknown(operation, tower, Physical.UNKNOWN);
            if (expected.visualOperation().equals(operation.intent().id())
                    || !journalMatches(operation, context, manifest, expected)) {
                return unknown(operation, tower, Physical.UNSUPPORTED);
            }
            boolean allowed = authorized.test(operation, tower);
            return observeWorld(operation, tower, manifest, expected, allowed, view);
        } catch (RuntimeException unavailable) {
            return unknown(operation, tower, Physical.UNKNOWN);
        }
    }

    /** Reobserve an existing candidate, including external coverage, authority and frozen rows. */
    public boolean recheck(Observation previous, Operation operation, TowerSnapshot tower) {
        requireOwner();
        return owns(previous, operation, tower) && same(previous, capture(operation, tower, View.STAGED).observation());
    }

    private boolean owns(Observation previous, Operation operation, TowerSnapshot tower) {
        return previous != null && previous.verifier == this && previous.candidate()
                && previous.operation.equals(operation) && previous.tower.equals(tower);
    }

    private static boolean same(Observation previous, Observation current) {
        return current.candidate() && previous.expected.equals(current.expected)
                && current.ticksLived >= previous.ticksLived;
    }

    private Live unknown(Operation operation, TowerSnapshot tower, Physical physical) {
        return new Live(observation(operation, tower, physical));
    }

    private Observation observation(Operation operation, TowerSnapshot tower, Physical physical) {
        return new Observation(this, operation, tower, null, physical, false, -1);
    }

    private static NamespacedKey key(String name) { return new NamespacedKey("infernolantern", name); }

    private static void requireOwner() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Paper owner thread required");
    }

    private static boolean compatible(Operation operation, TowerSnapshot tower, RecoveryEnvelope.Context context) {
        var intent = operation.intent();
        var prior = operation.before().tower();
        if (!STRUCTURE_EXIT_RECOVER.equals(intent.kind()) || context == null
                || context.profile() != RecoveryEnvelope.Profile.STRUCTURE || context.inventory() != null
                || context.exitCooldownMillis() == null || intent.effects().version() != 3
                || !intent.towerId().equals(prior.id()) || !intent.id().equals(tower.activeOperation())
                || intent.expectedRowVersion() + 1 != tower.rowVersion() || !operation.before().equals(tower.state())
                || prior.generation() != intent.expectedGeneration()
                || prior.deploymentRevision() != intent.expectedDeploymentRevision()
                || !RecoveryEnvelope.supports(operation, context)
                || !"active".equals(intent.after().ground().status())) return false;
        return switch (operation.phase()) {
            case INTENT -> operation.rowVersion() == 0;
            case EFFECTS_APPLIED -> operation.rowVersion() == 1;
            case RECONCILING -> operation.rowVersion() == 1 || operation.rowVersion() == 2;
            default -> false;
        };
    }

    private static Manifest manifest(Position base, List<Component> components) {
        if (base == null || base.y() == Integer.MAX_VALUE) return null;
        var blocks = new ArrayList<Component>();
        var cells = new HashSet<Cell>();
        var indexes = new HashSet<Integer>();
        var anchor = cell(base.world(), base.x(), base.y(), base.z());
        Component visual = null;
        boolean baseFound = false;
        int minX = base.x(), maxX = base.x(), maxY = base.y(), minZ = base.z(), maxZ = base.z();
        for (Component component : components) {
            var at = cell(component.world(), component.x(), component.y(), component.z());
            if (!base.world().equals(at.world()) || (at.x() >> 4) != (base.x() >> 4)
                    || (at.z() >> 4) != (base.z() >> 4) || at.y() < base.y()) return null;
            if (component.kind() == ComponentKind.ENTITY) {
                if (visual != null || !"visual.0".equals(component.id()) || !anchor.equals(at)
                        || !"minecraft:armor_stand".equals(component.entityType())) return null;
                visual = component;
                continue;
            }

            int index = cellIndex(component.id());
            if (!cells.add(at) || index < 0 || index >= components.size() - 1 || !indexes.add(index)
                    || !withinOrientation(base, at)) return null;
            if (anchor.equals(at)) {
                if (index != 0 || !IRON_BASE.equals(component.expectedState())
                        || !AIR.contains(component.originalState())) return null;
                baseFound = true;
            } else if (!component.originalState().equals(component.expectedState())
                    || !(AIR.contains(component.originalState())
                    || "minecraft:water[level=0]".equals(component.originalState()))) return null;

            blocks.add(component);
            minX = Math.min(minX, at.x());
            maxX = Math.max(maxX, at.x());
            maxY = Math.max(maxY, at.y());
            minZ = Math.min(minZ, at.z());
            maxZ = Math.max(maxZ, at.z());
        }
        long volume = (maxX - (long) minX + 1) * (maxY - (long) base.y() + 1)
                * (maxZ - (long) minZ + 1);
        if (!baseFound || visual == null || volume != cells.size()) return null;
        return new Manifest(base, List.copyOf(blocks), visual);
    }

    private static Cell cell(UUID world, int x, int y, int z) { return new Cell(world, x, y, z); }

    private static int cellIndex(String id) {
        if (!id.startsWith("cell.")) return -1;
        try {
            int parsed = Integer.parseInt(id.substring("cell.".length()));
            return id.equals("cell." + parsed) ? parsed : -1;
        } catch (NumberFormatException badId) {
            return -1;
        }
    }

    private static boolean withinOrientation(Position base, Cell at) {
        return switch (base.orientation()) {
            case "NORTH" -> at.x() >= base.x() && at.z() >= base.z();
            case "EAST" -> at.x() <= base.x() && at.z() >= base.z();
            case "SOUTH" -> at.x() <= base.x() && at.z() <= base.z();
            case "WEST" -> at.x() >= base.x() && at.z() <= base.z();
            default -> false;
        };
    }

    private static boolean journalMatches(Operation op, RecoveryEnvelope.Context context, Manifest manifest,
                                          Expected expected) {
        String original = context.original().content();
        int split = original.indexOf('\n');
        if (split < 0 || !requestMatches(original.substring(0, split), op, manifest.base(),
                context.exitCooldownMillis())) return false;
        var captured = new LinkedHashMap<Cell, String>();
        for (Component block : manifest.blocks()) {
            if (!block.originalState().equals(block.expectedState())) {
                captured.put(cell(block.world(), block.x(), block.y(), block.z()), block.expectedState());
            }
        }
        String helmet = Base64.getEncoder().encodeToString(expected.visualHelmet().copy());
        return original.substring(split + 1).equals("Source=none;captured=" + captured
                + ";blocks=[];visualTemplates=[];beforeVisuals=[" + manifest.visual().entity() + ":" + helmet
                + "];stagedVisuals=[];stagedGround=" + op.intent().after().ground().entity());
    }

    private static boolean requestMatches(String request, Operation operation, Position base, long cooldown) {
        var intent = operation.intent();
        String prefix = "Request[operation=" + intent.id() + ", tower=" + intent.towerId()
                + ", rowVersion=" + intent.expectedRowVersion() + ", generation=" + intent.expectedGeneration()
                + ", revision=" + intent.expectedDeploymentRevision() + ", actor=";
        if (!request.startsWith(prefix)) return false;
        String session = ", session=";
        String action = ", action=ADMIN_RECOVER, base=" + base;
        int actorEnd = prefix.length() + 36;
        int sessionStart = actorEnd + session.length();
        int sessionEnd = sessionStart + 36;
        if (!request.startsWith(session, actorEnd) || !request.startsWith(action, sessionEnd)
                || !canonicalUuid(request.substring(prefix.length(), actorEnd))
                || !canonicalUuid(request.substring(sessionStart, sessionEnd))) return false;
        var matcher = POLICY.matcher(request.substring(sessionEnd + action.length()));
        if (!matcher.matches()) return false;
        try {
            double percent = Double.parseDouble(matcher.group(2));
            return Long.parseLong(matcher.group(1)) >= 0 && Double.toString(percent).equals(matcher.group(2))
                    && percent > 0 && percent <= 100 && Long.parseLong(matcher.group(3)) == cooldown
                    && Long.parseLong(matcher.group(4)) >= 0;
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    private static boolean canonicalUuid(String value) {
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private Live observeWorld(Operation op, TowerSnapshot tower, Manifest manifest, Expected expected,
                              boolean allowed, View view) {
        var base = manifest.base();
        var world = Bukkit.getWorld(base.world());
        int chunkX = base.x() >> 4, chunkZ = base.z() >> 4;
        if (world == null || !world.isChunkLoaded(chunkX, chunkZ)) return unknown(op, tower, Physical.UNKNOWN);
        // On Paper's owner thread there are no calls to other plugins between the loaded check
        // and lookup. Never request the chunk from an unloaded world or await asynchronous loads.
        var chunk = world.getChunkAt(chunkX, chunkZ);
        if (!chunk.isLoaded() || !chunk.isEntitiesLoaded() || chunk.getX() != chunkX || chunk.getZ() != chunkZ
                || !base.world().equals(chunk.getWorld().getUID())
                || base.y() < world.getMinHeight() || base.y() + 1 >= world.getMaxHeight()) {
            return unknown(op, tower, Physical.UNKNOWN);
        }
        String headroom = chunk.getBlock(base.x() & 15, base.y() + 1, base.z() & 15).getBlockData().getAsString();
        if (!AIR.contains(headroom)) return unknown(op, tower, Physical.MIXED);
        boolean before = true, after = true;
        for (Component block : manifest.blocks()) {
            if (block.y() < world.getMinHeight() || block.y() >= world.getMaxHeight()) {
                return unknown(op, tower, Physical.UNKNOWN);
            }
            String state = chunk.getBlock(block.x() & 15, block.y(), block.z() & 15).getBlockData().getAsString();
            before &= state.equals(block.expectedState());
            after &= state.equals(block.originalState());
        }
        return verifyEntities(op, tower, manifest, chunk, expected, allowed, before, after, view);
    }

    private Live verifyEntities(Operation op, TowerSnapshot tower, Manifest manifest, Chunk chunk,
                                Expected expected, boolean allowed, boolean before, boolean after, View view) {
        var ground = op.intent().after().ground();
        Entity visual = null;
        Item stage = null;
        String towerId = op.intent().towerId().toString();
        for (Entity entity : chunk.getEntities()) {
            if (manifest.visual().entity().equals(entity.getUniqueId())) {
                if (visual != null) return unknown(op, tower, Physical.MIXED);
                visual = entity;
            } else if (ground.entity().equals(entity.getUniqueId())) {
                if (stage != null || !(entity instanceof Item item)) return unknown(op, tower, Physical.MIXED);
                stage = item;
            } else if (towerId.equals(entity.getPersistentDataContainer().get(STRUCTURE_TOWER, PersistentDataType.STRING))
                    || entity instanceof Item item && (towerId.equals(
                            item.getItemStack().getPersistentDataContainer().get(ITEM_TOWER, PersistentDataType.STRING))
                    || ground.deliveryOperation().toString().equals(
                            item.getPersistentDataContainer().get(PaperItemIdentity.OPERATION, PersistentDataType.STRING)))) {
                return unknown(op, tower, Physical.MIXED);
            }
        }
        int ticksLived = stage == null ? -1 : stage.getTicksLived();
        if (ticksLived < expected.savedTicksLived()
                || !matchesStage(stage, op, ground, manifest.base(), expected.groundStack(), view == View.RELOADED)) {
            return unknown(op, tower, Physical.MIXED);
        }
        var component = manifest.visual();
        var prior = op.before().tower();
        boolean published = before && PaperStructureEffects.matchesPublishedVisual(visual, component, prior,
                expected.visualOperation(), expected.visualHelmet());
        boolean quiesced = after && (view == View.VISUAL_REMOVED ? visual == null
                : matchesQuiesced(visual, component, towerId, prior.deploymentRevision(), expected.visualOperation()));
        Physical physical = published ? Physical.BEFORE_WITH_STAGE : quiesced ? Physical.AFTER_WITH_STAGE : Physical.MIXED;
        return new Live(new Observation(this, op, tower, expected, physical, allowed, ticksLived), stage,
                visual instanceof ArmorStand stand ? stand : null);
    }

    private boolean matchesStage(Item stage, Operation op, Ground ground, Position base, ResourceBytes stack,
                                 boolean allowMobPickup) {
        if (!stage.isValid() || !stage.isPersistent() || !ground.world().equals(stage.getWorld().getUID())
                || !at(stage.getLocation(), base.world(), base.x() + .5, base.y() + 1.5, base.z() + .5)
                || stage.canPlayerPickup() || (!allowMobPickup && stage.canMobPickup()) || !stage.isInvulnerable()
                || !stage.isUnlimitedLifetime() || stage.hasGravity()
                || stage.getOwner() != null || stage.getThrower() != null || !stage.getVelocity().isZero()) return false;
        var tags = stage.getPersistentDataContainer();
        var item = stage.getItemStack();
        return Byte.valueOf((byte) 1).equals(tags.get(STAGED, PersistentDataType.BYTE))
                && ground.deliveryOperation().toString().equals(tags.get(PaperItemIdentity.OPERATION, PersistentDataType.STRING))
                && identity.read(item).filter(ItemLifecycle.token(op.intent().after().tower())::equals).isPresent()
                && stack.equals(new ResourceBytes(item.serializeAsBytes()));
    }

    private static boolean matchesQuiesced(Entity visual, Component component, String tower, long revision,
                                           UUID operation) {
        if (!(visual instanceof ArmorStand stand) || !stand.isValid() || !stand.isPersistent() || !stand.isMarker()
                || !stand.isInvisible() || !stand.isInvulnerable() || stand.hasGravity()
                || !component.world().equals(stand.getWorld().getUID())
                || !at(stand.getLocation(), component.world(), component.x() + .5, component.y(), component.z() + .5)) {
            return false;
        }
        var tags = stand.getPersistentDataContainer();
        var helmet = stand.getEquipment().getHelmet();
        return tower.equals(tags.get(STRUCTURE_TOWER, PersistentDataType.STRING))
                && Long.valueOf(revision).equals(tags.get(STRUCTURE_REVISION, PersistentDataType.LONG))
                && operation.toString().equals(tags.get(STRUCTURE_OPERATION, PersistentDataType.STRING))
                && (helmet == null || helmet.getType() == Material.AIR || helmet.getType() == Material.CAVE_AIR
                        || helmet.getType() == Material.VOID_AIR);
    }

    private static boolean at(Location location, UUID world, double x, double y, double z) {
        return location.getWorld() != null && world.equals(location.getWorld().getUID())
                && location.getX() == x && location.getY() == y && location.getZ() == z;
    }
}
