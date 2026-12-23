package com.mikey1201.hooks;

import java.util.concurrent.Executor;
import java.util.logging.Logger;

import org.bukkit.plugin.java.JavaPlugin;

import com.mikey1201.services.EconomyService;

/**
 * Safely isolates PlaceholderAPI class loading so DiamondEconomy runs cleanly
 * when PlaceholderAPI is not installed (preventing NoClassDefFoundError).
 */
public final class PlaceholderApiHook {

    private Object registeredExpansion;

    public boolean register(JavaPlugin plugin, EconomyService economyService, Executor asyncRefreshExecutor, Logger logger) {
        if (registeredExpansion != null) {
            return true;
        }
        if (plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI") == null) {
            return false;
        }
        try {
            Class.forName("me.clip.placeholderapi.expansion.PlaceholderExpansion");
            Object exp = PapiRegistrar.register(plugin, economyService, asyncRefreshExecutor);
            if (exp != null) {
                this.registeredExpansion = exp;
                logger.info("Registered PlaceholderAPI expansion (%diamondeconomy_*%).");
                return true;
            }
            logger.warning("PlaceholderAPI detected, but failed to register expansion.");
            return false;
        } catch (Throwable t) {
            logger.warning("Could not hook into PlaceholderAPI: " + t.getMessage());
            return false;
        }
    }

    public void unregister() {
        Object exp = this.registeredExpansion;
        if (exp == null) {
            return;
        }
        this.registeredExpansion = null;
        try {
            PapiRegistrar.unregister(exp);
        } catch (Throwable ignored) {
        }
    }

    public boolean isRegistered() {
        return registeredExpansion != null;
    }

    /**
     * Separate nested class so the JVM never resolves PlaceholderExpansion
     * bytecode unless PlaceholderAPI is actually present at runtime.
     */
    private static final class PapiRegistrar {
        static Object register(JavaPlugin plugin, EconomyService economyService, Executor asyncRefreshExecutor) {
            DiamondEconomyExpansion expansion = new DiamondEconomyExpansion(plugin, economyService, asyncRefreshExecutor);
            return expansion.register() ? expansion : null;
        }

        static void unregister(Object expansion) {
            ((DiamondEconomyExpansion) expansion).unregister();
        }
    }
}
