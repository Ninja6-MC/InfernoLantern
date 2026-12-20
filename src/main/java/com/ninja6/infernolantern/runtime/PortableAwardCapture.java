package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Capture;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Domain;
import com.ninja6.infernolantern.runtime.PaperPortableAwardProvider.Request;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

final class PortableAwardCapture {
    private PortableAwardCapture() {}

    record Held(PaperPortableAwardProvider provider, PaperPortableAwardProvider.Lease lease, Set<UUID> players) {
        boolean current(Supplier<PaperPortableAwardProvider> registration) {
            return provider == registration.get() && lease.current();
        }

        boolean release() { return PortableAwardCapture.release(lease); }
    }

    static Optional<Held> acquire(Request request, Supplier<PaperPortableAwardProvider> registration) {
        var provider = registration.get();
        if (provider == null) return Optional.empty();
        var lease = provider.acquire(request).orElse(null);
        if (lease == null) return Optional.empty();
        boolean retained = false;
        try {
            var players = verify(request, lease.capture()).orElse(null);
            if (players == null) return Optional.empty();
            var held = new Held(provider, lease, players);
            retained = held.current(registration);
            return retained ? Optional.of(held) : Optional.empty();
        } finally {
            if (!retained) release(lease);
        }
    }

    private static boolean release(PaperPortableAwardProvider.Lease lease) {
        try {
            lease.close();
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static Optional<Set<UUID>> verify(Request request, Capture capture) {
        if (!request.databaseSha256().equals(capture.database().sha256())
                || !capture.completeScopes().keySet().equals(EnumSet.allOf(Domain.class))
                || capture.completeScopes().values().stream()
                        .anyMatch(source -> !source.captureId().equals(capture.database().captureId()))
                || request.awards().size() != capture.matches().size()) return Optional.empty();
        var remaining = new HashMap<UUID, PaperPortableAwardProvider.Expected>();
        for (var award : request.awards()) {
            var tower = award.tower().state().tower().id();
            if (remaining.putIfAbsent(tower, award) != null) return Optional.empty();
        }
        var locations = new HashSet<PaperPortableAwardProvider.Location>();
        var players = new HashSet<UUID>();
        for (var found : capture.matches()) {
            var tower = found.item().tower().state().tower().id();
            if (!found.item().equals(remaining.remove(tower)) || !locations.add(found.location()))
                return Optional.empty();
            if (found.location().domain() == Domain.PLAYER_INVENTORIES
                    || found.location().domain() == Domain.ENDER_STORAGE) players.add(found.location().owner());
        }
        return Optional.of(Set.copyOf(players));
    }
}
