package com.mikey1201.storage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * One-time, idempotent importer for v1.2.2 {@code hidden_players.json}.
 *
 * Handles empty files, uppercase/mixed-case UUIDs, duplicate entries, null or
 * malformed elements inside the array, and completely corrupt files (preserving
 * corrupt files as {@code hidden_players.json.corrupt} without aborting startup).
 */
public final class LegacyHiddenJsonImporter {

    public static final String FILE_NAME = "hidden_players.json";

    private LegacyHiddenJsonImporter() {
    }

    public record ParseOutcome(Set<UUID> uuids, boolean fileExisted, boolean corrupt) {
    }

    public static ParseOutcome readLegacyFile(File dataFolder, Logger logger) {
        File file = new File(dataFolder, FILE_NAME);
        if (!file.exists()) {
            return new ParseOutcome(Set.of(), false, false);
        }

        String raw;
        try {
            raw = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Could not read legacy " + FILE_NAME + "; skipping import.", e);
            return new ParseOutcome(Set.of(), true, true);
        }

        if (raw.isBlank()) {
            return new ParseOutcome(Set.of(), true, false);
        }

        Set<UUID> result = new LinkedHashSet<>();
        try {
            JsonElement root = JsonParser.parseString(raw);
            if (root == null || root.isJsonNull()) {
                return new ParseOutcome(Set.of(), true, false);
            }
            if (!root.isJsonArray()) {
                preserveCorrupt(file.toPath(), logger, "Expected JSON array in " + FILE_NAME);
                return new ParseOutcome(Set.of(), true, true);
            }
            JsonArray array = root.getAsJsonArray();
            for (JsonElement elem : array) {
                if (elem == null || !elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                    logger.warning("Skipping non-string entry in legacy " + FILE_NAME + ": " + elem);
                    continue;
                }
                String str = elem.getAsString().trim();
                try {
                    result.add(UUID.fromString(str));
                } catch (IllegalArgumentException badUuid) {
                    logger.warning("Skipping invalid UUID in legacy " + FILE_NAME + ": '" + str + "'");
                }
            }
            return new ParseOutcome(result, true, false);
        } catch (JsonParseException | IllegalStateException e) {
            preserveCorrupt(file.toPath(), logger, e.getMessage());
            return new ParseOutcome(Set.of(), true, true);
        }
    }

    /**
     * Archives {@code hidden_players.json} as {@code hidden_players.json.migrated}
     * ONLY after the database transaction has durably committed.
     */
    public static void archiveMigratedFile(File dataFolder, Logger logger) {
        Path source = new File(dataFolder, FILE_NAME).toPath();
        if (!Files.exists(source)) {
            return;
        }
        Path dest = source.resolveSibling(FILE_NAME + ".migrated");
        try {
            Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
            logger.info("Archived migrated " + FILE_NAME + " to " + FILE_NAME + ".migrated");
        } catch (IOException e) {
            logger.warning("Could not archive " + FILE_NAME + " after migration: " + e.getMessage());
        }
    }

    private static void preserveCorrupt(Path source, Logger logger, String reason) {
        logger.severe("Legacy " + FILE_NAME + " is corrupt (" + reason
                + "); preserving as " + FILE_NAME + ".corrupt and continuing startup.");
        try {
            Files.move(source, source.resolveSibling(FILE_NAME + ".corrupt"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveFailed) {
            logger.warning("Could not move corrupt " + FILE_NAME + ": " + moveFailed.getMessage());
        }
    }
}
