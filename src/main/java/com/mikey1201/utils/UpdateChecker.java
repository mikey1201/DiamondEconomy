package com.mikey1201.utils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.bukkit.plugin.java.JavaPlugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mikey1201.config.ConfigManager;

/**
 * Checks Modrinth Releases API (falling back to GitHub Releases API) for newer
 * published versions using Folia-safe async scheduling. Never triggers false
 * update notices from unreleased development commits on main.
 */
public class UpdateChecker {

    private static final String MODRINTH_VERSIONS_URL = "https://api.modrinth.com/v2/project/diamondeconomy/version";
    private static final String GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/mikey1201/DiamondEconomy/releases/latest";
    private static final int MAX_RESPONSE_CHARS = 512 * 1024;
    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[0-9;]*[A-Za-z]");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]");

    private final JavaPlugin plugin;
    private final ConfigManager configManager;
    private final SchedulerAdapter scheduler;

    public UpdateChecker(JavaPlugin plugin, ConfigManager configManager, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.scheduler = scheduler;
    }

    @SuppressWarnings("deprecation")
    public void checkForUpdates() {
        if (!configManager.current().checkForUpdates()) {
            return;
        }

        String currentVersion = sanitizeVersion(plugin.getDescription().getVersion());
        if (currentVersion == null) {
            return;
        }

        plugin.getLogger().info("Checking for updates...");
        scheduler.runAsync(() -> {
            String latestVersion = fetchLatestPublishedVersion();
            if (latestVersion == null) {
                plugin.getLogger().fine("Could not determine latest published version.");
                return;
            }
            if (!plugin.isEnabled()) {
                return;
            }
            if (compareVersions(currentVersion, latestVersion) < 0) {
                try {
                    scheduler.runGlobal(() -> {
                        if (plugin.isEnabled()) {
                            plugin.getLogger().warning(
                                    "A new version of " + plugin.getName() + " is available! (" + latestVersion
                                            + " — you are on " + currentVersion + ")");
                        }
                    });
                } catch (RuntimeException ignored) {
                }
            } else {
                try {
                    scheduler.runGlobal(() -> {
                        if (plugin.isEnabled()) {
                            plugin.getLogger().info("You are running the latest version!");
                        }
                    });
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    private String fetchLatestPublishedVersion() {
        try {
            String body = httpGet(MODRINTH_VERSIONS_URL);
            String v = extractLatestFromModrinthJson(body);
            if (v != null) {
                return sanitizeVersion(v);
            }
        } catch (Exception e) {
            plugin.getLogger().fine("Modrinth update check failed: " + e.getMessage());
        }

        try {
            String body = httpGet(GITHUB_LATEST_RELEASE_URL);
            String v = extractLatestFromGitHubReleaseJson(body);
            if (v != null) {
                return sanitizeVersion(v);
            }
        } catch (Exception e) {
            plugin.getLogger().fine("GitHub release update check failed: " + e.getMessage());
        }
        return null;
    }

    private String httpGet(String url) throws Exception {
        URLConnection connection = URI.create(url).toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("User-Agent", "DiamondEconomy-UpdateChecker");
        try {
            if (connection instanceof java.net.HttpURLConnection http) {
                int code = http.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new java.io.IOException("HTTP " + code);
                }
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int read;
                while ((read = reader.read(buf)) != -1) {
                    if (sb.length() + read > MAX_RESPONSE_CHARS) {
                        throw new java.io.IOException("Update checker response exceeded size cap");
                    }
                    sb.append(buf, 0, read);
                }
                return sb.toString();
            }
        } finally {
            if (connection instanceof java.net.HttpURLConnection http) {
                http.disconnect();
            }
        }
    }

    static String extractLatestFromModrinthJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonArray()) {
                return null;
            }
            JsonArray versions = root.getAsJsonArray();
            String best = null;
            for (JsonElement elem : versions) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                JsonObject obj = elem.getAsJsonObject();
                String versionType = "release";
                if (obj.has("version_type")) {
                    JsonElement vt = obj.get("version_type");
                    if (vt.isJsonPrimitive()) {
                        versionType = vt.getAsString();
                    }
                }
                if (!"release".equalsIgnoreCase(versionType)) {
                    continue;
                }
                if (obj.has("version_number")) {
                    JsonElement vn = obj.get("version_number");
                    if (vn.isJsonPrimitive()) {
                        String candidate = sanitizeVersion(vn.getAsString());
                        if (candidate != null && (best == null || compareVersions(best, candidate) < 0)) {
                            best = candidate;
                        }
                    }
                }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    static String extractLatestFromGitHubReleaseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonObject()) {
                return null;
            }
            JsonObject obj = root.getAsJsonObject();
            if (obj.has("tag_name")) {
                JsonElement tag = obj.get("tag_name");
                if (tag.isJsonPrimitive()) {
                    return sanitizeVersion(tag.getAsString());
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Semver-aware numeric dotted-version comparison using 64-bit segments.
     * Pre-release versions (e.g. {@code 2.0.0-rc.1}, {@code 2.0.0-beta}) sort
     * before the corresponding final release ({@code 2.0.0}).
     */
    static int compareVersions(String a, String b) {
        String coreA = stripPreRelease(a);
        String coreB = stripPreRelease(b);
        String preA = extractPreRelease(a);
        String preB = extractPreRelease(b);

        String[] partsA = coreA.split("\\.");
        String[] partsB = coreB.split("\\.");
        int length = Math.max(partsA.length, partsB.length);
        for (int i = 0; i < length; i++) {
            long va = i < partsA.length ? leadingNumber(partsA[i]) : 0L;
            long vb = i < partsB.length ? leadingNumber(partsB[i]) : 0L;
            if (va != vb) {
                return Long.compare(va, vb);
            }
        }
        // Final release (no pre-release suffix) is newer than a pre-release of the same core version
        if (preA == null && preB == null) {
            return 0;
        }
        if (preA == null) {
            return 1;
        }
        if (preB == null) {
            return -1;
        }
        return preA.compareToIgnoreCase(preB);
    }

    private static String stripPreRelease(String version) {
        int dash = version.indexOf('-');
        return dash >= 0 ? version.substring(0, dash) : version;
    }

    private static String extractPreRelease(String version) {
        int dash = version.indexOf('-');
        if (dash < 0 || dash + 1 >= version.length()) {
            return null;
        }
        String suffix = version.substring(dash + 1).trim();
        return suffix.isEmpty() ? null : suffix;
    }

    private static long leadingNumber(String segment) {
        int end = 0;
        while (end < segment.length() && Character.isDigit(segment.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0L;
        }
        try {
            return Long.parseLong(segment.substring(0, end));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static String sanitizeVersion(String version) {
        if (version == null) {
            return null;
        }
        // Strip ANSI escape codes and control chars (\r, \n, \t, etc.) to prevent log injection
        version = ANSI_PATTERN.matcher(version).replaceAll("");
        version = CONTROL_CHARS.matcher(version).replaceAll("").trim();
        if (version.startsWith("v") || version.startsWith("V")) {
            version = version.substring(1).trim();
        }
        if (version.endsWith("-SNAPSHOT")) {
            version = version.substring(0, version.length() - 9).trim();
        }
        if (version.length() > 64) {
            version = version.substring(0, 64);
        }
        return version.isEmpty() ? null : version;
    }
}
