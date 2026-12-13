package com.ninja6.infernolantern.access;

import com.ninja6.infernolantern.access.PaperNativeAccess.Action;
import com.ninja6.infernolantern.access.PaperNativeAccess.PhysicalAccess;
import com.ninja6.infernolantern.repository.RepositoryRecords.Position;
import com.ninja6.infernolantern.repository.RepositoryRecords.State;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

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

    private RegisteredServiceProvider<PhysicalAccess> registration(PhysicalAccess provider, String name, boolean enabled) {
        var plugin = (Plugin) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "isEnabled" -> enabled;
                    default -> throw new AssertionError(method.getName());
                });
        return new RegisteredServiceProvider<>(PhysicalAccess.class, provider, ServicePriority.Normal, plugin);
    }
}
