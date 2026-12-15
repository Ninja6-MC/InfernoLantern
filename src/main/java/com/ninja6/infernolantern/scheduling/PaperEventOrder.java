package com.ninja6.infernolantern.scheduling;

import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.RegisteredListener;

/** Provides evidence that a guard ran after the enabled mutating Paper listeners. */
public final class PaperEventOrder {
    private PaperEventOrder() {}

    public static boolean finalMutationListener(RegisteredListener[] listeners, Listener guard) {
        boolean reachedGuard = false;
        for (var listener : listeners) {
            if (listener.getPriority() != EventPriority.HIGHEST || !listener.getPlugin().isEnabled()) continue;
            if (listener.getListener() == guard) reachedGuard = true;
            else if (reachedGuard) return false;
        }
        return reachedGuard;
    }
}
