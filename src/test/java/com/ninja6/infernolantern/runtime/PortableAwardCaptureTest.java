package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.recovery.MatchedItemSaves.Source;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Capture;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Domain;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Expected;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Found;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Location;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Request;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class PortableAwardCaptureTest {
    private final UUID captureId = UUID.randomUUID();
    private final Source database = new Source(captureId, "a".repeat(64));
    private final Source save = new Source(captureId, "b".repeat(64));
    private final UUID recipient = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final Expected gift = issued(UUID.randomUUID(), 1, 2, 1);
    private final Expected stored = issued(UUID.randomUUID(), 4, 9, 2);
    private final Request request = new Request(database.sha256(), List.of(gift, stored));
    private final Location recipientSlot = new Location(Domain.PLAYER_INVENTORIES, recipient, "inventory/5");
    private final Location containerSlot = new Location(Domain.WORLD_CONTAINERS, world, "0,64,0/6");
    private final Found inRecipient = new Found(gift, recipientSlot);
    private final Found inStorage = new Found(stored, containerSlot);

    @Test void completeCaptureAcceptsGiftAndContainerWithOneRetainedLease() {
        var lease = new Lease(capture());
        PaperPortableAwardProvider provider = observed -> {
            assertEquals(request, observed);
            return Optional.of(lease);
        };
        var registration = new AtomicReference<>(provider);
        var held = PortableAwardCapture.acquire(request, registration::get).orElseThrow();
        assertEquals(Set.of(recipient), held.players());
        assertTrue(held.current(registration::get));
        assertFalse(lease.closed);
        registration.set(observed -> Optional.empty());
        assertFalse(held.current(registration::get));
        registration.set(provider);
        lease.valid = false;
        assertFalse(held.current(registration::get));
        assertTrue(held.release());
        assertTrue(lease.closed);
    }

    @Test void rejectsMissingOrMixedScopeAndDifferentDatabase() {
        var incomplete = scopes();
        incomplete.remove(Domain.WORLD_ENTITIES);
        reject(new Capture(database, incomplete, List.of(inRecipient, inStorage)));
        var mixed = scopes();
        mixed.put(Domain.ENDER_STORAGE, new Source(UUID.randomUUID(), save.sha256()));
        reject(new Capture(database, mixed, List.of(inRecipient, inStorage)));
        reject(new Capture(new Source(captureId, "c".repeat(64)), scopes(), List.of(inRecipient, inStorage)));
    }

    @Test void rejectsStaleTowerVersionsBytesAndDuplicateClaims() {
        UUID id = gift.tower().state().tower().id();
        for (var stale : List.of(issued(id, 0, 2, 1), issued(id, 1, 1, 1), issued(id, 1, 2, 3))) {
            reject(new Capture(database, scopes(), List.of(new Found(stale, recipientSlot), inStorage)));
        }
        reject(new Capture(database, scopes(), List.of(inRecipient, new Found(gift, containerSlot))));
        reject(new Capture(database, scopes(), List.of(inRecipient, new Found(stored, recipientSlot))));
        reject(new Capture(database, scopes(), List.of(inRecipient, inStorage, new Found(gift, containerSlot))));
    }

    @Test void closesRevokedLeaseAndRejectsMissingRegistration() {
        var lease = new Lease(capture());
        lease.valid = false;
        PaperPortableAwardProvider provider = ignored -> Optional.of(lease);
        assertTrue(PortableAwardCapture.acquire(request, () -> provider).isEmpty());
        assertTrue(lease.closed);
        assertTrue(PortableAwardCapture.acquire(request, () -> null).isEmpty());
    }

    @Test void leaseReleaseFailureCannotAdmitAnInvalidCaptureOrCompleteHandoff() {
        var rejected = new Lease(new Capture(database, Map.of(), List.of()));
        rejected.failRelease = true;
        PaperPortableAwardProvider invalidProvider = ignored -> Optional.of(rejected);
        assertTrue(PortableAwardCapture.acquire(request, () -> invalidProvider).isEmpty());
        assertTrue(rejected.closed);

        var admitted = new Lease(capture());
        admitted.failRelease = true;
        PaperPortableAwardProvider provider = ignored -> Optional.of(admitted);
        var held = PortableAwardCapture.acquire(request, () -> provider).orElseThrow();
        assertFalse(held.release());
        assertTrue(admitted.closed);
    }

    private static Expected issued(UUID id, long generation, long version, int bytes) {
        var tower = new Tower(id, "test", 0, 100, Form.PORTABLE, generation, 0, null, null, false, false, 0, 0);
        return new Expected(new TowerSnapshot(new State(tower, null, List.of()), version, null),
                new ResourceBytes(new byte[]{(byte) bytes}));
    }

    private Map<Domain, Source> scopes() {
        var covered = new EnumMap<Domain, Source>(Domain.class);
        for (var domain : Domain.values()) covered.put(domain, save);
        return covered;
    }

    private Capture capture() { return new Capture(database, scopes(), List.of(inRecipient, inStorage)); }

    private void reject(Capture capture) {
        var lease = new Lease(capture);
        PaperPortableAwardProvider provider = ignored -> Optional.of(lease);
        assertTrue(PortableAwardCapture.acquire(request, () -> provider).isEmpty());
        assertTrue(lease.closed);
    }

    private static final class Lease implements PaperPortableAwardProvider.Lease {
        private final Capture capture;
        private boolean valid = true;
        private boolean closed;
        private boolean failRelease;

        private Lease(Capture capture) { this.capture = capture; }
        @Override public Capture capture() { return capture; }
        @Override public boolean current() { return valid && !closed; }
        @Override public void close() {
            closed = true;
            if (failRelease) throw new IllegalStateException("Provider failed to release its lease");
        }
    }
}
