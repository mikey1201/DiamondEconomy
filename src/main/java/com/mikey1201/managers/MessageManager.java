package com.mikey1201.managers;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;

/**
 * Loads messages.yml (with bundled defaults fallback for upgraded servers) and
 * renders legacy '&', hex '&#RRGGBB', and MiniMessage formatting safely without
 * allowing player-supplied text to inject tags or color codes.
 *
 * Supports two-phase {@link #prepareReload()} + {@link #commit(FileConfiguration)}
 * for atomic reloads alongside {@link ConfigManager}.
 */
public class MessageManager {

    private static final boolean HAS_ADVENTURE_MINIMESSAGE = checkAdventureMiniMessage();
    private static final Pattern HEX_PATTERN = Pattern.compile("&#([0-9a-fA-F]{6})");
    private static final Set<String> NO_PREFIX_PATHS = Set.of(
            "prefix",
            "baltop.entry",
            "baltop.total",
            "eco.log-entry"
    );

    public record PreparedMessages(boolean success, FileConfiguration config, String errorMessage) {
    }

    private final JavaPlugin plugin;
    private final ConfigManager configManager;
    private final File messagesFile;
    private volatile FileConfiguration messagesConfig;

    public MessageManager(JavaPlugin plugin, ConfigManager configManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        loadInitial();
    }

    private static boolean checkAdventureMiniMessage() {
        try {
            Class<?> mmClass = Class.forName("net.kyori.adventure.text.minimessage.MiniMessage");
            mmClass.getMethod("miniMessage");
            Class.forName("net.kyori.adventure.text.minimessage.tag.resolver.TagResolver");
            Class<?> placeholderClass = Class.forName("net.kyori.adventure.text.minimessage.tag.resolver.Placeholder");
            placeholderClass.getMethod("unparsed", String.class, String.class);
            Class.forName("net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer");
            CommandSender.class.getMethod("sendMessage", Class.forName("net.kyori.adventure.text.Component"));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void loadInitial() {
        if (!messagesFile.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        PreparedMessages prepared = prepareFromDisk();
        if (prepared.success()) {
            this.messagesConfig = prepared.config();
        } else {
            // Startup fallback: serve bundled defaults cleanly
            YamlConfiguration fallback = new YamlConfiguration();
            attachBundledDefaults(fallback);
            this.messagesConfig = fallback;
        }
    }

    /**
     * Phase 1 of atomic reload: parses and validates {@code messages.yml} without
     * publishing it yet.
     */
    public PreparedMessages prepareReload() {
        if (!messagesFile.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        return prepareFromDisk();
    }

    /**
     * Phase 2 of atomic reload: publishes previously validated messages.
     */
    public void commit(FileConfiguration next) {
        if (next != null) {
            this.messagesConfig = next;
        }
    }

    /**
     * Convenience single-step reload: preserves existing messages on YAML syntax error.
     */
    public boolean reloadConfig() {
        PreparedMessages prepared = prepareReload();
        if (!prepared.success()) {
            plugin.getLogger().warning("Keeping previously loaded messages.yml active.");
            return false;
        }
        commit(prepared.config());
        return true;
    }

    private PreparedMessages prepareFromDisk() {
        YamlConfiguration loaded = new YamlConfiguration();
        try {
            loaded.load(messagesFile);
        } catch (IOException | InvalidConfigurationException e) {
            plugin.getLogger().severe("Invalid messages.yml syntax (" + e.getMessage() + ").");
            return new PreparedMessages(false, null, e.getMessage());
        }
        attachBundledDefaults(loaded);
        return new PreparedMessages(true, loaded, null);
    }

    private void attachBundledDefaults(YamlConfiguration target) {
        try (InputStream bundled = plugin.getResource("messages.yml")) {
            if (bundled != null) {
                target.setDefaults(YamlConfiguration.loadConfiguration(
                        new InputStreamReader(bundled, StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Could not load bundled message defaults: " + e.getMessage());
        }
    }

    /**
     * Sends a rendered message directly to a CommandSender (uses native Adventure
     * Components on Paper/Purpur/Leaf/Folia, legacy section strings on Spigot).
     */
    public void send(CommandSender sender, String path, String... replacements) {
        if (sender == null) {
            return;
        }
        String template = resolveTemplate(path);
        if (template == null) {
            sender.sendMessage("Missing message: " + path);
            return;
        }
        if (template.isEmpty()) {
            return;
        }
        String symbol = currentSymbol();
        if (HAS_ADVENTURE_MINIMESSAGE) {
            AdventureMessageRenderer.send(sender, template, symbol, replacements);
        } else {
            sender.sendMessage(renderLegacyFallback(template, symbol, replacements));
        }
    }

    /**
     * Returns the rendered message as a legacy section-formatted String.
     */
    public String get(String path, String... replacements) {
        String template = resolveTemplate(path);
        if (template == null) {
            return "Missing message: " + path;
        }
        if (template.isEmpty()) {
            return "";
        }
        String symbol = currentSymbol();
        if (HAS_ADVENTURE_MINIMESSAGE) {
            return AdventureMessageRenderer.renderLegacyString(template, symbol, replacements);
        }
        return renderLegacyFallback(template, symbol, replacements);
    }

    public String get(String path) {
        return get(path, (String[]) null);
    }

    private String currentSymbol() {
        EconomyConfig cfg = configManager != null ? configManager.current() : null;
        return cfg != null ? cfg.currencySymbol() : plugin.getConfig().getString("currency-symbol", "⬧");
    }

    private boolean usePrefix() {
        EconomyConfig cfg = configManager != null ? configManager.current() : null;
        return cfg != null && cfg.messagesUsePrefix();
    }

    private String resolveTemplate(String path) {
        FileConfiguration cfg = this.messagesConfig;
        String message = cfg.getString(path);
        if (message == null) {
            return null;
        }
        if (message.isEmpty()) {
            return "";
        }
        if (usePrefix() && !NO_PREFIX_PATHS.contains(path)) {
            String prefix = cfg.getString("prefix", "");
            if (prefix != null && !prefix.isEmpty()) {
                return prefix + message;
            }
        }
        return message;
    }

    /**
     * Spigot fallback: translates hex &#RRGGBB and '&' codes ONLY in the admin
     * template (plus symbol), then inserts sanitized user-controlled replacements
     * literally (stripping raw section signs '§') in a single pass so player inputs
     * can never inject color codes or chain tokens.
     */
    static String renderLegacyFallback(String template, String symbol, String... replacements) {
        String working = template.replace("{symbol}", symbol == null ? "" : symbol);
        String sentinelPrefix = "\u0000DE_" + java.util.UUID.randomUUID() + "_";
        String[] sentinels = null;
        String[] values = null;
        int count = 0;
        if (replacements != null && replacements.length >= 2) {
            sentinels = new String[replacements.length / 2];
            values = new String[replacements.length / 2];
            for (int i = 0; i + 1 < replacements.length; i += 2) {
                String key = replacements[i];
                String value = replacements[i + 1] != null ? replacements[i + 1].replace("\u00A7", "") : "";
                if (key == null || key.isEmpty() || !working.contains(key)) {
                    continue;
                }
                String sentinel = sentinelPrefix + count + "\u0000";
                working = working.replace(key, sentinel);
                sentinels[count] = sentinel;
                values[count] = value;
                count++;
            }
        }

        working = translateHexAndLegacy(working);

        for (int i = 0; i < count; i++) {
            working = working.replace(sentinels[i], values[i]);
        }
        return working;
    }

    @SuppressWarnings("deprecation")
    private static String translateHexAndLegacy(String text) {
        Matcher matcher = HEX_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder(text.length() + 16);
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder replacement = new StringBuilder("\u00A7x");
            for (int i = 0; i < 6; i++) {
                replacement.append('\u00A7').append(hex.charAt(i));
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement.toString()));
        }
        matcher.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }
}
