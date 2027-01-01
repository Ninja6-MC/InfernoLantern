package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.repair.PaperRepairInventory;
import com.ninja6.infernolantern.repair.PaperRepairSlotProvider;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicesManager;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/** Routes to the selected built-in authority or an exact enabled service registration. */
public final class PaperNamedProtection implements PaperNativeAccess.PhysicalAccess, Listener {
    private final ServicesManager services;
    private final String pluginName;
    private final PaperStockProtection stock;
    private volatile CommitPermit blastRegistration = new CommitPermit();
    private volatile CommitPermit physicalRegistration = new CommitPermit();
    private volatile Plugin disablingBlastPlugin;

    public PaperNamedProtection(ServicesManager services, String pluginName) {
        this(services, pluginName, null);
    }

    private PaperNamedProtection(ServicesManager services, String pluginName, PaperStockProtection stock) {
        this.services = Objects.requireNonNull(services);
        this.pluginName = Objects.requireNonNull(pluginName);
        this.stock = stock;
    }

    public static PaperNamedProtection stockPaper(Server server) {
        return new PaperNamedProtection(server.getServicesManager(), "", new PaperStockProtection(server));
    }

    public boolean usesStockPaper() {
        return stock != null;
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
            if (stock != null) return check.test(stock);
            var registration = service(PaperNativeAccess.PhysicalAccess.class);
            return registration != null && check.test(registration.getProvider())
                    && registration == service(PaperNativeAccess.PhysicalAccess.class);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public record AutonomousAccess(PaperNativeAccess.PhysicalAccess authority, BooleanSupplier current,
                                   CommitPermit registrationPermit) {
        public boolean allowed(PaperNativeAccess.Action action, State state, Position target, boolean restoring) {
            try {
                return current.getAsBoolean() && authority.allowedAutonomous(action, state, target, restoring)
                        && current.getAsBoolean();
            } catch (RuntimeException unavailable) {
                return false;
            }
        }
    }

    public AutonomousAccess autonomousAccess() {
        var permit = physicalRegistration;
        try {
            if (stock != null) return new AutonomousAccess(stock, () -> permit == physicalRegistration, permit);
            var registration = service(PaperNativeAccess.PhysicalAccess.class);
            if (registration == null || !physicalCurrent(registration, permit)) return null;
            return new AutonomousAccess(registration.getProvider(), () -> physicalCurrent(registration, permit), permit);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean physicalCurrent(RegisteredServiceProvider<PaperNativeAccess.PhysicalAccess> registration,
                                    CommitPermit permit) {
        return permit == physicalRegistration && registration.getPlugin() != disablingBlastPlugin
                && registration == service(PaperNativeAccess.PhysicalAccess.class);
    }

    public record BlastObservation(PaperBlastProvider.Hit hit, BooleanSupplier registrationCurrent,
                                   CommitPermit registrationPermit) {}

    public record StockBlastAccess(Function<State, PaperBlastProvider.Authority> authority,
                                   BooleanSupplier current, CommitPermit permit) {}

    public StockBlastAccess stockBlastAccess() {
        var permit = physicalRegistration;
        try {
            if (stock != null) return new StockBlastAccess(stock::stockBlastAuthority,
                    () -> permit == physicalRegistration, permit);
            var registration = service(PaperNativeAccess.PhysicalAccess.class);
            if (registration == null || !stockBlastCurrent(registration, permit)) return null;
            return new StockBlastAccess(before -> registration.getProvider().stockBlastAuthority(before),
                    () -> stockBlastCurrent(registration, permit), permit);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean stockBlastCurrent(RegisteredServiceProvider<PaperNativeAccess.PhysicalAccess> registration,
                                      CommitPermit permit) {
        try {
            if (!physicalCurrent(registration, permit)) return false;
            // A configured exact route remains authoritative even if it abstains
            // for this event or its registration is ambiguous.
            return services.getRegistrations(PaperBlastProvider.class).stream().noneMatch(candidate ->
                    candidate.getPlugin().getName().equals(pluginName) && candidate.getPlugin().isEnabled());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public BlastObservation observeBlast(Event explosion, PaperBlastProvider.Target target) {
        try {
            var permit = blastRegistration;
            var registration = currentBlastService();
            if (registration == null) return null;
            var hit = registration.getProvider().capture(explosion, target);
            if (hit == null || permit != blastRegistration || registration != currentBlastService()) return null;
            return new BlastObservation(hit,
                    () -> permit == blastRegistration && registration == currentBlastService(), permit);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void blastServiceRegistered(ServiceRegisterEvent event) {
        blastServiceChanged(event.getProvider());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void blastServiceUnregistered(ServiceUnregisterEvent event) {
        blastServiceChanged(event.getProvider());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void blastPluginDisabling(PluginDisableEvent event) {
        if (!pluginName.equals(event.getPlugin().getName())) return;
        disablingBlastPlugin = event.getPlugin();
        revokeBlastRegistration();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void blastPluginEnabled(PluginEnableEvent event) {
        if (!pluginName.equals(event.getPlugin().getName())) return;
        revokeBlastRegistration();
        disablingBlastPlugin = null;
    }

    private RegisteredServiceProvider<PaperBlastProvider> currentBlastService() {
        try {
            var registration = service(PaperBlastProvider.class);
            return registration != null && registration.getPlugin() != disablingBlastPlugin ? registration : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private void blastServiceChanged(RegisteredServiceProvider<?> registration) {
        if (!pluginName.equals(registration.getPlugin().getName())) return;
        if (registration.getService() == PaperBlastProvider.class) revokeBlastRegistration();
        if (registration.getService() == PaperNativeAccess.PhysicalAccess.class) revokePhysicalRegistration();
    }

    private synchronized void revokeBlastRegistration() {
        blastRegistration.revoke();
        blastRegistration = new CommitPermit();
        revokePhysicalRegistration();
    }

    private synchronized void revokePhysicalRegistration() {
        physicalRegistration.revoke();
        physicalRegistration = new CommitPermit();
    }

    public boolean isStockPaper() {
        return stock != null;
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
        if (pluginName.isEmpty()) return null;
        RegisteredServiceProvider<T> match = null;
        for (var provider : services.getRegistrations(contract)) {
            if (!provider.getPlugin().getName().equals(pluginName) || !provider.getPlugin().isEnabled()) continue;
            if (match != null) return null;
            match = provider;
        }
        return match;
    }
}
