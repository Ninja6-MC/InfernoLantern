package com.ninja6.infernolantern.award;

import com.ninja6.infernolantern.catalog.CatalogService;
import com.ninja6.infernolantern.repository.CampaignDelivery;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.SqliteRepository;
import com.ninja6.infernolantern.scheduling.WorldScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignAwardRecoveryTest {
    @TempDir Path directory;

    @Test
    void retirementAfterRecoveryCommitLeavesTheOriginalStageHeld() throws Exception {
        var repository = await(SqliteRepository.open(directory.resolve("awards.db"), 32));
        var catalog = new CatalogService(repository, new WorldScheduler() {
            @Override public <T> CompletableFuture<T> supply(Anchor anchor, Supplier<T> action) {
                return CompletableFuture.failedFuture(new AssertionError("Unexpected world change"));
            }
        }, definition -> {}, snapshot -> CompletableFuture.completedFuture(null));
        var owner = new LinkedBlockingQueue<Runnable>();
        var active = config(Map.of("test", variant(), "other", variant()));
        try (var awards = new CampaignAwards(repository, catalog, Map.of(), owner::add,
                (progress, operation) -> fail("Recovery must use the original stage"))) {
            var publication = await(catalog.reload(active));
            UUID recipient = UUID.randomUUID();
            var award = await(repository.recordCampaignAward("welcome", recipient, "test", 1,
                    publication.snapshot().revision(), new CommitPermit()));
            var delivery = new CampaignDelivery(award.award().id(), award.plannedTower(), UUID.randomUUID(),
                    recipient, UUID.randomUUID(), 0, new ResourceBytes(new byte[]{1}), new ResourceBytes(new byte[]{2}));
            await(repository.beginCampaignDelivery(award, delivery, publication.snapshot().revision(), new CommitPermit()));
            var pending = await(repository.pendingCampaignRecovery(award.award().id())).orElseThrow();
            var staged = new CampaignDelivery.RecoveryEvidence(pending, "a".repeat(64), delivery.staged());
            var slot = new AtomicReference<>(delivery.staged());

            var recovering = awards.recoverStage(staged, new CommitPermit(), (committed, admission) -> {
                if (!admission.getAsBoolean()) return false;
                slot.set(delivery.active());
                return true;
            });
            Runnable activation = owner.poll(10, TimeUnit.SECONDS);
            assertNotNull(activation);
            assertEquals(Phase.COMPLETE,
                    await(repository.pendingCampaignRecovery(award.award().id())).orElseThrow().phase());

            await(catalog.reload(config(Map.of("other", variant()))));
            activation.run();
            assertTrue(await(recovering).isEmpty());
            assertEquals(delivery.staged(), slot.get());
            var held = await(repository.campaignAward(award.award().id())).orElseThrow();
            assertEquals(AwardStatus.PAUSED, held.award().status());
            assertEquals(delivery.operation(), held.operation());

            await(catalog.reload(active));
            var resumed = await(repository.pendingCampaignRecovery(award.award().id())).orElseThrow();
            var retried = awards.recoverStage(
                    new CampaignDelivery.RecoveryEvidence(resumed, "b".repeat(64), delivery.staged()),
                    new CommitPermit(), (committed, admission) -> {
                        if (!admission.getAsBoolean()) return false;
                        slot.set(delivery.active());
                        return true;
                    });
            Runnable retryActivation = owner.poll(10, TimeUnit.SECONDS);
            assertNotNull(retryActivation);
            retryActivation.run();
            assertEquals(delivery, await(retried).orElseThrow().delivery());
            assertEquals(delivery.active(), slot.get());
        } finally {
            catalog.close();
            await(repository.closeAsync());
        }
    }

    private static Map<String, ?> config(Map<String, ?> variants) {
        return Map.of("schema", 1, "variants", variants);
    }

    private static Map<String, ?> variant() {
        return Map.of("player-switches", Map.of("light", true, "defence", true),
                "light-level", 15, "maximum-hp", 100, "expansion-cooldown-ms", 60000L,
                "geometry", Map.of("compact-model", "fixture:compact", "expanded-model", "fixture:expanded",
                        "width", 1, "height", 3, "depth", 1, "light-x", 0, "light-y", 2, "light-z", 0));
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }
}
