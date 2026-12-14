package com.ninja6.infernolantern.runtime;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Owner-thread FIFO for independent final callbacks on one deployment. */
final class NativeBlastQueue<T> {
    private static final int MAX_OBSERVATIONS = 64;
    private static final long OBSERVATION_NANOS = TimeUnit.SECONDS.toNanos(5);

    record Observation<T>(T evidence, long observedNanos) {
        boolean fresh(long now) {
            long age = now - observedNanos;
            return age >= 0 && age < OBSERVATION_NANOS;
        }
    }

    private final ArrayDeque<Observation<T>> pending = new ArrayDeque<>();
    private final Map<UUID, Long> seen = new HashMap<>();

    boolean offer(UUID explosion, T evidence, long now) {
        seen.values().removeIf(time -> now - time >= OBSERVATION_NANOS);
        pending.removeIf(observation -> !observation.fresh(now));
        if (seen.size() >= MAX_OBSERVATIONS || seen.putIfAbsent(explosion, now) != null) return false;
        pending.addLast(new Observation<>(Objects.requireNonNull(evidence), now));
        return true;
    }

    Observation<T> poll(long now) {
        while (!pending.isEmpty()) {
            var observation = pending.removeFirst();
            if (observation.fresh(now)) return observation;
        }
        return null;
    }
}
