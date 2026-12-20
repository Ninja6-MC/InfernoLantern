package com.ninja6.infernolantern.award;

import com.ninja6.infernolantern.access.OverrideSessions;
import com.ninja6.infernolantern.item.ItemToken;
import com.ninja6.infernolantern.item.PaperItemIdentity;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

import static com.ninja6.infernolantern.recovery.ReconciliationService.Coverage.MATCHED_COMPLETE;
import static com.ninja6.infernolantern.repository.RepositoryRecords.Phase;
import static com.ninja6.infernolantern.repository.RepositoryRecords.ResourceBytes;

/** Resolves one held award against a current recipient connection and a durably matched exact slot. */
public final class PaperAwardRecovery {
    private final Server server;
    private final OverrideSessions sessions;
    private final PaperAwardSaveFence fence;
    private final Executor owner;
    private final Executor io;
    private final BiPredicate<Player, String> ready;
    private final PaperItemIdentity identity = new PaperItemIdentity();

    private record Attempt(Player player, OverrideSessions.Session session, UUID world, Path file, CommitPermit pin,
                           ResourceBytes observed, ItemStack active) {}

    public PaperAwardRecovery(Server server, OverrideSessions sessions, PaperAwardSaveFence fence, Executor owner,
            Executor io, BiPredicate<Player, String> ready) {
        this.server = server;
        this.sessions = sessions;
        this.fence = fence;
        this.owner = owner;
        this.io = io;
        this.ready = ready;
    }

    public CompletableFuture<Boolean> recover(CampaignAwards awards, CampaignDelivery.Recovery expected,
            CommitPermit authority, BooleanSupplier authorized) {
        var delivery = expected.delivery();
        return CompletableFuture.supplyAsync(() -> prepare(expected, authorized), owner).thenCompose(attempt -> {
            if (attempt == null) return unavailable();
            var permit = CommitPermit.allOf(attempt.pin(), attempt.session().connectionPermit(), authority);
            return observe(delivery, attempt, attempt.observed())
                    .thenComposeAsync(saved -> settle(awards, expected, attempt, permit, authorized, saved), owner)
                    .whenCompleteAsync((resolved, failure) ->
                            fence.finishSaveWitness(delivery, attempt.pin(), failure == null && Boolean.TRUE.equals(resolved)), owner);
        });
    }

    private Attempt prepare(CampaignDelivery.Recovery expected, BooleanSupplier authorized) {
        var delivery = expected.delivery();
        Player player = server.getPlayer(delivery.recipient());
        if (player == null || !authorized.getAsBoolean() || !ready.test(player, expected.variant())) return null;
        var session = sessions.capture(player);
        var file = PaperAwardSaveWitness.playerDataFile(server, delivery.recipient()).orElse(null);
        if (session == null || file == null) return null;
        var slot = slot(player, delivery);
        boolean supported = slot.equals(delivery.staged())
                || (expected.phase() == Phase.COMPLETE ? slot.equals(delivery.active()) : slot.size() == 0);
        if (!supported) return null;
        var active = ItemStack.deserializeBytes(delivery.active().copy());
        var token = new ItemToken(ItemToken.SCHEMA, expected.variant(), delivery.tower(), 1);
        if (identity.read(active).filter(token::equals).isEmpty()
                || !new ResourceBytes(active.serializeAsBytes()).equals(delivery.active())
                || !new ResourceBytes(PaperAwardInventory.stagedItem(active, delivery.operation()).serializeAsBytes())
                        .equals(delivery.staged())) return null;
        var pin = fence.armRecoveryWitness(player, delivery, session.id());
        if (pin == null) return null;
        try {
            var attempt = new Attempt(player, session, player.getWorld().getUID(), file, pin, slot, active);
            player.saveData();
            return attempt;
        } catch (RuntimeException failure) {
            fence.finishSaveWitness(delivery, pin, false);
            throw failure;
        }
    }

    private CompletableFuture<PaperAwardSaveWitness.SlotCheckpoint> observe(CampaignDelivery delivery,
            Attempt attempt, ResourceBytes bytes) {
        return CompletableFuture.supplyAsync(() ->
                PaperAwardSaveWitness.syncAwardRecoverySlot(attempt.file(), delivery, bytes).orElse(null), io);
    }

    private CompletableFuture<Boolean> settle(CampaignAwards awards, CampaignDelivery.Recovery expected, Attempt attempt,
            CommitPermit permit, BooleanSupplier authorized, PaperAwardSaveWitness.SlotCheckpoint saved) {
        if (!current(expected, attempt, permit, authorized, saved, attempt.observed())) return unavailable();
        var evidence = new CampaignDelivery.RecoveryEvidence(expected, saved.sha256(), attempt.observed());
        if (attempt.observed().size() == 0) return awards.recoverEmpty(evidence, permit).thenApply(result -> true);
        if (attempt.observed().equals(expected.delivery().active()))
            return acknowledge(awards, expected.awaitingSave(), saved, permit);
        var delivery = expected.delivery();
        return awards.recoverStage(evidence, permit, (committed, admission) ->
                delivery.equals(committed.delivery())
                        && current(expected, attempt, permit, authorized, saved, delivery.staged())
                        && activate(attempt, delivery, admission))
                .thenCompose(committed -> committed.map(receipt ->
                        observe(delivery, attempt, delivery.active()).thenComposeAsync(activeSave ->
                                current(expected, attempt, permit, authorized, activeSave, delivery.active())
                                        ? acknowledge(awards, receipt, activeSave, permit) : unavailable(), owner))
                        .orElseGet(PaperAwardRecovery::unavailable));
    }

    private boolean activate(Attempt attempt, CampaignDelivery delivery, BooleanSupplier admission) {
        if (!admission.getAsBoolean()) return false;
        attempt.player().getInventory().setItem(delivery.slot(), attempt.active().clone());
        if (!slot(attempt.player(), delivery).equals(delivery.active())) return false;
        attempt.player().saveData();
        return true;
    }

    private boolean current(CampaignDelivery.Recovery expected, Attempt attempt, CommitPermit permit,
            BooleanSupplier authorized, PaperAwardSaveWitness.SlotCheckpoint saved, ResourceBytes bytes) {
        var player = attempt.player();
        if (saved == null || !authorized.getAsBoolean() || !player.isConnected()
                || !attempt.session().id().equals(sessions.currentSession(player))
                || !attempt.world().equals(player.getWorld().getUID()) || !attempt.world().equals(saved.world())
                || !ready.test(player, expected.variant()) || !bytes.equals(slot(player, expected.delivery()))) return false;
        permit.requireValid();
        return true;
    }

    private static CompletableFuture<Boolean> acknowledge(CampaignAwards awards, CampaignDelivery.AwaitingSave expected,
            PaperAwardSaveWitness.SlotCheckpoint saved, CommitPermit permit) {
        var delivery = expected.delivery();
        var proof = new CampaignDelivery.SaveEvidence(expected, MATCHED_COMPLETE, saved.sha256(), delivery.recipient(),
                delivery.slot(), delivery.active());
        return awards.acknowledgeSaved(proof, permit).thenApply(result -> true);
    }

    private static ResourceBytes slot(Player player, CampaignDelivery delivery) {
        var item = player.getInventory().getItem(delivery.slot());
        return new ResourceBytes(item == null || item.isEmpty() ? new byte[0] : item.serializeAsBytes());
    }

    private static CompletableFuture<Boolean> unavailable() { return CompletableFuture.completedFuture(false); }
}
