package com.mikey1201.hooks;

import java.util.logging.Logger;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.providers.EconomyProvider;
import com.mikey1201.services.EconomyService;

import net.milkbowl.vault.economy.Economy;

/**
 * Safely isolates all Vault API class loading so DiamondEconomy runs cleanly
 * even when Vault.jar is completely absent (preventing NoClassDefFoundError).
 */
public final class VaultHook {

    private Object registeredProvider;

    public boolean hook(Plugin plugin, EconomyService service, ConfigManager configManager, Logger logger) {
        if (registeredProvider != null) {
            return true;
        }
        if (plugin.getServer().getPluginManager().getPlugin("Vault") == null) {
            logger.warning("Vault not found! Vault integration disabled (standalone commands still work).");
            return false;
        }
        try {
            Class.forName("net.milkbowl.vault.economy.Economy");
            this.registeredProvider = VaultRegistrar.register(plugin, service, configManager);
            logger.info("Successfully hooked into Vault!");
            return true;
        } catch (Throwable t) {
            logger.warning("Could not hook into Vault: " + t.getMessage());
            return false;
        }
    }

    public void unhook(Plugin plugin) {
        Object provider = this.registeredProvider;
        if (plugin == null || provider == null) {
            return;
        }
        this.registeredProvider = null;
        try {
            VaultRegistrar.unregister(plugin, provider);
        } catch (Throwable ignored) {
        }
    }

    public boolean isHooked() {
        return registeredProvider != null;
    }

    /**
     * Separate nested class so the JVM never resolves Vault's Economy /
     * AbstractEconomy bytecode unless Vault is actually present at runtime.
     */
    private static final class VaultRegistrar {
        static Object register(Plugin plugin, EconomyService service, ConfigManager configManager) {
            EconomyProvider provider = new EconomyProvider(service, configManager);
            plugin.getServer().getServicesManager().register(
                    Economy.class,
                    provider,
                    plugin,
                    ServicePriority.Highest
            );
            return provider;
        }

        static void unregister(Plugin plugin, Object provider) {
            plugin.getServer().getServicesManager().unregister(Economy.class, (Economy) provider);
        }
    }
}
