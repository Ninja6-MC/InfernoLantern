package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.repair.PaperRepairInventory;
import com.ninja6.infernolantern.repair.PaperRepairSlotProvider;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicesManager;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Resolves an exact service registration from the configured, enabled provider. */
public final class PaperNamedProtection implements PaperNativeAccess.PhysicalAccess {
    private final ServicesManager services;
    private final String pluginName;

    public PaperNamedProtection(ServicesManager services, String pluginName) {
        this.services = Objects.requireNonNull(services);
        this.pluginName = Objects.requireNonNull(pluginName);
    }

    @Override
    public boolean allowed(Player actor, PaperNativeAccess.Action action, State before,
                           Position target, boolean restoring) {
        return allowed(provider -> provider.allowed(actor, action, before, target, restoring));
    }

    @Override
    public boolean allowedAutonomous(PaperNativeAccess.Action action, State before,
                                     Position target, boolean restoring) {
        return allowed(provider -> provider.allowedAutonomous(action, before, target, restoring));
    }

    private boolean allowed(Predicate<PaperNativeAccess.PhysicalAccess> check) {
        try {
            var registration = service(PaperNativeAccess.PhysicalAccess.class);
            return registration != null && check.test(registration.getProvider())
                    && registration == service(PaperNativeAccess.PhysicalAccess.class);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public record BlastObservation(PaperBlastProvider.Hit hit, BooleanSupplier registrationCurrent) {}

    public BlastObservation observeBlast(Event explosion, PaperBlastProvider.Target target) {
        try {
            var registration = service(PaperBlastProvider.class);
            if (registration == null) return null;
            var hit = registration.getProvider().capture(explosion, target);
            if (hit == null || registration != service(PaperBlastProvider.class)) return null;
            return new BlastObservation(hit, () -> registration == service(PaperBlastProvider.class));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public boolean paymentAvailable() {
        return service(PaperRepairSlotProvider.class) != null;
    }

    public PaperRepairInventory.SlotLease acquirePayment(Player player, UUID session, int slot) {
        var registration = service(PaperRepairSlotProvider.class);
        if (registration == null) return null;
        var lease = registration.getProvider().acquire(player, session, slot);
        if (lease != null && registration != service(PaperRepairSlotProvider.class)) {
            lease.release();
            return null;
        }
        return lease;
    }

    private <T> RegisteredServiceProvider<T> service(Class<T> contract) {
        RegisteredServiceProvider<T> match = null;
        for (var provider : services.getRegistrations(contract)) {
            if (!provider.getPlugin().getName().equals(pluginName) || !provider.getPlugin().isEnabled()) continue;
            if (match != null) return null;
            match = provider;
        }
        return match;
    }
}
