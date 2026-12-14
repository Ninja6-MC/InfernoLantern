package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.access.PaperNativeAccess.Action;
import com.ninja6.infernolantern.access.PaperNativeAccess.PhysicalAccess;
import com.ninja6.infernolantern.repository.CommitPermit;
import com.ninja6.infernolantern.repository.RepositoryRecords.Cell;
import com.ninja6.infernolantern.repository.RepositoryRecords.Component;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import com.ninja6.infernolantern.structure.BlastImpact;
import com.ninja6.infernolantern.structure.PaperBlastProvider;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PaperNamedProtectionTest {
    @Test
    void onlyTheSingleCurrentNamedProviderCanAuthorizeAutonomousWrites() {
        var registrations = new ArrayList<RegisteredServiceProvider<PhysicalAccess>>();
        var services = (ServicesManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ServicesManager.class}, (proxy, method, args) -> List.copyOf(registrations));
        var protection = new PaperNamedProtection(services, "Selected");
        PhysicalAccess playerOnly = (actor, action, before, target, restoring) -> true;
        var playerRoute = registration(playerOnly, "Selected", true);
        registrations.add(registration(playerOnly, "Other", true));
        registrations.add(registration(playerOnly, "Selected", false));
        assertFalse(protection.allowed(null, Action.LIGHT, null, null, false));

        registrations.add(playerRoute);
        assertTrue(protection.allowed(null, Action.LIGHT, null, null, false));
        assertFalse(protection.allowedAutonomous(Action.LIGHT, null, null, true));
        var autonomous = registration(new PhysicalAccess() {
            @Override
            public boolean allowed(Player actor, Action action, State before, Position target, boolean restoring) {
                return false;
            }

            @Override
            public boolean allowedAutonomous(Action action, State before, Position target, boolean restoring) {
                return action == Action.LIGHT && restoring;
            }
        }, "Selected", true);
        registrations.add(autonomous);
        assertFalse(protection.allowedAutonomous(Action.LIGHT, null, null, true));
        registrations.remove(playerRoute);
        assertTrue(protection.allowedAutonomous(Action.LIGHT, null, null, true));
        assertFalse(protection.allowedAutonomous(Action.LIGHT, null, null, false));

        registrations.remove(autonomous);
        registrations.add(registration((actor, action, before, target, restoring) -> {
            registrations.clear();
            registrations.add(playerRoute);
            return true;
        }, "Selected", true));
        assertFalse(protection.allowed(null, Action.LIGHT, null, null, false));
    }

    @Test
    void exactBlastProviderRegistrationMustStayCurrent() {
        var registrations = new ArrayList<RegisteredServiceProvider<PaperBlastProvider>>();
        var services = (ServicesManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ServicesManager.class}, (proxy, method, args) -> List.copyOf(registrations));
        var protection = new PaperNamedProtection(services, "Selected");
        var base = new Cell(UUID.randomUUID(), 4, 60, 4);
        var target = new PaperBlastProvider.Target(UUID.randomUUID(), 2, base, Set.of(base));
        var hit = new PaperBlastProvider.Hit(UUID.randomUUID(), Set.of(base), Set.of(), 5, 1, true,
                new PaperBlastProvider.Authority() {
                    @Override
                    public BlastImpact.Decision protection(State before, Component affected) {
                        return BlastImpact.Decision.ALLOW;
                    }

                    @Override
                    public boolean mayMutate(State before, boolean restoring) {
                        return true;
                    }

                    @Override
                    public CommitPermit permit() {
                        return new CommitPermit();
                    }
                });
        var selected = registered(PaperBlastProvider.class, (event, offered) -> {
            assertSame(target, offered);
            return hit;
        }, "Selected", true);
        registrations.add(registered(PaperBlastProvider.class, (event, offered) -> hit, "Unselected", true));
        assertNull(protection.observeBlast(null, target));
        registrations.add(selected);
        var observation = protection.observeBlast(null, target);
        assertSame(hit, observation.hit());
        assertTrue(observation.registrationCurrent().getAsBoolean());

        registrations.add(registered(PaperBlastProvider.class, (event, offered) -> hit, "Selected", true));
        assertNull(protection.observeBlast(null, target));
        assertFalse(observation.registrationCurrent().getAsBoolean());
        registrations.remove(selected);
        assertFalse(observation.registrationCurrent().getAsBoolean());
    }

    private RegisteredServiceProvider<PhysicalAccess> registration(PhysicalAccess provider, String name, boolean enabled) {
        return registered(PhysicalAccess.class, provider, name, enabled);
    }

    private <T> RegisteredServiceProvider<T> registered(Class<T> contract, T provider, String name, boolean enabled) {
        var plugin = (Plugin) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "isEnabled" -> enabled;
                    default -> throw new AssertionError(method.getName());
                });
        return new RegisteredServiceProvider<>(contract, provider, ServicePriority.Normal, plugin);
    }
}
