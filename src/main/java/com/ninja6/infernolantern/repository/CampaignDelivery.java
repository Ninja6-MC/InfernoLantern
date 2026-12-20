package com.ninja6.infernolantern.repository;

import com.ninja6.infernolantern.recovery.ReconciliationService.Coverage;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;

/** Durable provenance for an unavailable item in one exact recipient slot. */
public record CampaignDelivery(UUID award, UUID tower, UUID operation, UUID recipient, UUID session,
                               int slot, ResourceBytes staged, ResourceBytes active) {
    public static final String KIND = "campaign-award-delivery";
    private static final String SOURCE = "admin-campaign:";

    public CampaignDelivery {
        Objects.requireNonNull(award);
        Objects.requireNonNull(tower);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(recipient);
        Objects.requireNonNull(session);
        if (slot < 0 || slot >= 36 || staged.size() == 0 || active.size() == 0 || staged.equals(active)
                || (long) staged.size() + active.size() > MAX_PAYLOAD / 2)
            throw new IllegalArgumentException("Campaign slot evidence");
    }

    /** Read-only expectation; a terminal receipt provides no player-save proof. */
    public record AwaitingSave(CampaignDelivery delivery,long operationVersion,long towerVersion) {
        public AwaitingSave {
            Objects.requireNonNull(delivery);
            nonnegative(operationVersion);
            nonnegative(towerVersion);
        }
    }

    /** Exact slot bytes read from the independently matched durable player save. */
    public record SaveEvidence(AwaitingSave expected,Coverage coverage,String checkpointSha256,
                               UUID recipient,int slot,ResourceBytes savedItem) {
        public SaveEvidence {
            Objects.requireNonNull(expected);
            Objects.requireNonNull(coverage);
            Objects.requireNonNull(recipient);
            Objects.requireNonNull(savedItem);
            if(checkpointSha256==null||!checkpointSha256.matches("[0-9a-f]{64}")||slot<0||slot>=36)
                throw new IllegalArgumentException("Campaign save evidence");
        }

        boolean matchesSlot(){
            var delivery=expected.delivery();
            return coverage==Coverage.MATCHED_COMPLETE&&recipient.equals(delivery.recipient())
                    &&slot==delivery.slot()&&savedItem.equals(delivery.active());
        }
    }

    /** Current held operation; its original connection remains immutable provenance. */
    public record Recovery(CampaignDelivery delivery, Phase phase, long operationVersion, long towerVersion,
                           String variant) {
        public Recovery {
            Objects.requireNonNull(delivery);
            Objects.requireNonNull(phase);
            nonnegative(operationVersion);
            nonnegative(towerVersion);
            identifier(variant);
        }

        public AwaitingSave awaitingSave() {
            if (phase != Phase.COMPLETE) throw new IllegalStateException("Campaign delivery is not committed");
            return new AwaitingSave(delivery, operationVersion, towerVersion);
        }
    }

    /** Durable observation of the selected slot on a fresh, independently fenced connection. */
    public record RecoveryEvidence(Recovery expected, String checkpointSha256, ResourceBytes savedItem) {
        public RecoveryEvidence {
            Objects.requireNonNull(expected);
            Objects.requireNonNull(savedItem);
            if (checkpointSha256 == null || !checkpointSha256.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid recovered campaign checkpoint");
        }
    }

    public static String source(String campaign) {
        identifier(campaign);
        return SOURCE + campaign;
    }

    static boolean campaignSource(String source) { return source.startsWith(SOURCE); }

    static boolean matches(Award award) {
        return campaignSource(award.sourceKey()) && award.id().equals(awardId(award.sourceKey().substring(SOURCE.length()), award.recipient()));
    }

    public static UUID awardId(String campaign, UUID recipient) {
        return id(source(campaign) + "/" + Objects.requireNonNull(recipient));
    }

    static UUID towerId(UUID award, long index) { return id("admin-campaign-tower:" + award + "/" + index); }

    private static UUID id(String key) { return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)); }

    Document encode() {
        var encoder = Base64.getEncoder();
        return new Document(1, String.join("|", "campaign-delivery-v1", award.toString(), tower.toString(),
                operation.toString(), recipient.toString(), session.toString(), Integer.toString(slot),
                encoder.encodeToString(staged.copy()), encoder.encodeToString(active.copy())));
    }

    static CampaignDelivery decode(Document document) {
        var part = document.content().split("\\|", -1);
        if (document.version() != 1 || part.length != 9 || !part[0].equals("campaign-delivery-v1"))
            throw new IllegalArgumentException("Campaign delivery document");
        var decoder = Base64.getDecoder();
        CampaignDelivery result = new CampaignDelivery(UUID.fromString(part[1]), UUID.fromString(part[2]),
                UUID.fromString(part[3]), UUID.fromString(part[4]), UUID.fromString(part[5]), Integer.parseInt(part[6]),
                new ResourceBytes(decoder.decode(part[7])), new ResourceBytes(decoder.decode(part[8])));
        if (!result.encode().equals(document)) throw new IllegalArgumentException("Noncanonical campaign delivery");
        return result;
    }
}
