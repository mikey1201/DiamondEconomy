package com.mikey1201.managers;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.command.CommandSender;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

/**
 * Isolated Adventure/MiniMessage renderer. Only class-loaded when Adventure
 * MiniMessage 4.10+ is present on the server (Paper, Purpur, Leaf, DivineMC, Folia).
 *
 * Converts admin-authored legacy '&', Spigot '&x&R&R&G&G&B&B', and hex '&#RRGGBB'
 * codes in templates into MiniMessage tags without emitting {@code <reset>} on color
 * codes (preserving enclosing {@code <click>}, {@code <hover>}, and {@code <gradient>}
 * tags), while binding all replacement values via {@link Placeholder#unparsed}.
 */
final class AdventureMessageRenderer {

    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY_SECTION = LegacyComponentSerializer.builder()
            .character(LegacyComponentSerializer.SECTION_CHAR)
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private static final String CLEAR_DECORATIONS =
            "<!bold><!italic><!underlined><!strikethrough><!obfuscated>";

    private static final Pattern SPIGOT_X_HEX_PATTERN = Pattern.compile(
            "&[xX]&([0-9a-fA-F])&([0-9a-fA-F])&([0-9a-fA-F])&([0-9a-fA-F])&([0-9a-fA-F])&([0-9a-fA-F])");
    private static final Pattern HEX_PATTERN = Pattern.compile("&#([0-9a-fA-F]{6})");
    private static final Pattern LEGACY_CODE_PATTERN = Pattern.compile("&([0-9a-fA-Fk-oK-OrR])");

    private AdventureMessageRenderer() {
    }

    static Component renderComponent(String template, String symbol, String... replacements) {
        String working = template.replace("{symbol}", symbol == null ? "" : symbol);

        List<TagResolver> resolvers = new ArrayList<>();
        if (replacements != null && replacements.length >= 2) {
            int argIndex = 0;
            for (int i = 0; i + 1 < replacements.length; i += 2) {
                String key = replacements[i];
                String value = replacements[i + 1] != null ? replacements[i + 1] : "";
                if (key == null || key.isEmpty() || !working.contains(key)) {
                    continue;
                }
                String tagName = "de_arg_" + argIndex++;
                working = working.replace(key, "<" + tagName + ">");
                resolvers.add(Placeholder.unparsed(tagName, value));
            }
        }

        working = legacyToMiniMessage(working);
        TagResolver combined = resolvers.isEmpty() ? TagResolver.empty() : TagResolver.resolver(resolvers);
        return MINI_MESSAGE.deserialize(working, combined);
    }

    static void send(CommandSender sender, String template, String symbol, String... replacements) {
        sender.sendMessage(renderComponent(template, symbol, replacements));
    }

    static String renderLegacyString(String template, String symbol, String... replacements) {
        return LEGACY_SECTION.serialize(renderComponent(template, symbol, replacements));
    }

    static String legacyToMiniMessage(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        // 1. Convert Spigot &x&R&R&G&G&B&B -> &#RRGGBB
        Matcher xHex = SPIGOT_X_HEX_PATTERN.matcher(input);
        StringBuilder xOut = new StringBuilder(input.length());
        while (xHex.find()) {
            xHex.appendReplacement(xOut, "&#" + xHex.group(1) + xHex.group(2) + xHex.group(3)
                    + xHex.group(4) + xHex.group(5) + xHex.group(6));
        }
        xHex.appendTail(xOut);

        // 2. Convert &#RRGGBB -> clear legacy decorations + <#RRGGBB> (preserves enclosing click/hover/gradient)
        Matcher hexMatcher = HEX_PATTERN.matcher(xOut.toString());
        StringBuilder hexOut = new StringBuilder(xOut.length() + 32);
        while (hexMatcher.find()) {
            hexMatcher.appendReplacement(hexOut, CLEAR_DECORATIONS + "<#" + hexMatcher.group(1) + ">");
        }
        hexMatcher.appendTail(hexOut);

        // 3. Convert &0-&f, &k-&o, &r -> MiniMessage tags
        Matcher legacyMatcher = LEGACY_CODE_PATTERN.matcher(hexOut.toString());
        StringBuilder out = new StringBuilder(hexOut.length() + 32);
        while (legacyMatcher.find()) {
            char code = Character.toLowerCase(legacyMatcher.group(1).charAt(0));
            String tag = mapLegacyCode(code);
            legacyMatcher.appendReplacement(out, Matcher.quoteReplacement(tag));
        }
        legacyMatcher.appendTail(out);
        return out.toString();
    }

    private static String mapLegacyCode(char c) {
        return switch (c) {
            case '0' -> CLEAR_DECORATIONS + "<black>";
            case '1' -> CLEAR_DECORATIONS + "<dark_blue>";
            case '2' -> CLEAR_DECORATIONS + "<dark_green>";
            case '3' -> CLEAR_DECORATIONS + "<dark_aqua>";
            case '4' -> CLEAR_DECORATIONS + "<dark_red>";
            case '5' -> CLEAR_DECORATIONS + "<dark_purple>";
            case '6' -> CLEAR_DECORATIONS + "<gold>";
            case '7' -> CLEAR_DECORATIONS + "<gray>";
            case '8' -> CLEAR_DECORATIONS + "<dark_gray>";
            case '9' -> CLEAR_DECORATIONS + "<blue>";
            case 'a' -> CLEAR_DECORATIONS + "<green>";
            case 'b' -> CLEAR_DECORATIONS + "<aqua>";
            case 'c' -> CLEAR_DECORATIONS + "<red>";
            case 'd' -> CLEAR_DECORATIONS + "<light_purple>";
            case 'e' -> CLEAR_DECORATIONS + "<yellow>";
            case 'f' -> CLEAR_DECORATIONS + "<white>";
            case 'k' -> "<obfuscated>";
            case 'l' -> "<bold>";
            case 'm' -> "<strikethrough>";
            case 'n' -> "<underlined>";
            case 'o' -> "<italic>";
            case 'r' -> "<reset>";
            default -> "&" + c;
        };
    }
}
