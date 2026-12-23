package com.mikey1201.managers;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.bukkit.ChatColor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.DiamondEconomy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import static org.junit.jupiter.api.Assertions.*;

class MessageManagerTest {

    private ServerMock server;
    private DiamondEconomy plugin;

    @BeforeEach
    void setUp() {
        System.setProperty("bstats.relocatecheck", "false");
        server = MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void miniMessageInjectionViaPlayerNameIsEscapedLiterally() {
        String maliciousName = "<red><bold><click:run_command:/op me>Evil</click>";
        Component rendered = AdventureMessageRenderer.renderComponent(
                "&aYou sent &e{amount} {symbol} &ato &e{player}&a.",
                "⬧",
                "{amount}", "50.00",
                "{player}", maliciousName
        );

        String plain = PlainTextComponentSerializer.plainText().serialize(rendered);
        assertTrue(plain.contains(maliciousName),
                "Malicious MiniMessage tags in player name must appear literally, got: " + plain);
        assertNoClickEventRecursive(rendered);
    }

    @Test
    void legacyFallbackDoesNotAllowColorOrPlaceholderChainingInPlayerInput() {
        String malicious = "&#FF0000&c{amount}";
        String out = MessageManager.renderLegacyFallback(
                "&aSent {amount} to {player}",
                "⬧",
                "{player}", malicious,
                "{amount}", "10.00"
        );
        assertTrue(out.contains("&#FF0000&c{amount}"),
                "User input must not be color-translated or re-expanded, got: " + out);
        assertTrue(out.contains("10.00"));
    }

    @Test
    void supportsLegacyHexAndMiniMessageTogether() throws Exception {
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        Files.writeString(messagesFile.toPath(),
                "prefix: \"&6[DE] \"\n"
                        + "balance:\n"
                        + "  self: \"&#FF00AA<bold>Bal:</bold> &e{amount}{symbol}\"\n",
                StandardCharsets.UTF_8);
        plugin.getMessageManager().reloadConfig();

        PlayerMock alice = server.addPlayer("Alice");
        plugin.getMessageManager().send(alice, "balance.self", "{amount}", "42.50");
        Component msg = alice.nextComponentMessage();
        assertNotNull(msg);
        String plain = PlainTextComponentSerializer.plainText().serialize(msg);
        assertEquals("Bal: 42.50⬧", plain);
        assertFalse(plain.contains("&#FF00AA"));
        assertFalse(plain.contains("<bold>"));
    }

    @Test
    void prefixIsOffByDefaultAndWorksWhenEnabled() {
        String withoutPrefix = ChatColor.stripColor(plugin.getMessageManager().get("balance.self", "{amount}", "5.00"));
        assertFalse(withoutPrefix.contains("[DiamondEconomy]"), "Prefix should default to off");

        plugin.getConfig().set("messages.use-prefix", true);
        plugin.saveConfig();
        plugin.getConfigManager().reload();

        String withPrefix = ChatColor.stripColor(plugin.getMessageManager().get("balance.self", "{amount}", "5.00"));
        assertTrue(withPrefix.contains("[DiamondEconomy]"), "Prefix should be prepended when enabled");

        // Multi-line list entries must NOT spam the prefix on every row
        String baltopEntry = ChatColor.stripColor(plugin.getMessageManager().get(
                "baltop.entry", "{rank}", "1", "{player}", "Alice", "{amount}", "5.00"));
        assertFalse(baltopEntry.contains("[DiamondEconomy]"), "baltop.entry should not prepend prefix");

        String baltopTotal = ChatColor.stripColor(plugin.getMessageManager().get(
                "baltop.total", "{total}", "5.00"));
        assertFalse(baltopTotal.contains("[DiamondEconomy]"), "baltop.total should not prepend prefix");

        String logEntry = ChatColor.stripColor(plugin.getMessageManager().get(
                "eco.log-entry", "{id}", "1", "{time}", "12-22 10:00", "{action}", "PAY", "{actor}", "A",
                "{target}", "B", "{amount}", "5.00", "{before}", "0.00", "{after}", "5.00"));
        assertFalse(logEntry.contains("[DiamondEconomy]"), "eco.log-entry should not prepend prefix");
    }

    @Test
    void emptyMessageDoesNotSendBarePrefixAndCorruptReloadPreservesPrevious() throws Exception {
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        Files.writeString(messagesFile.toPath(),
                "prefix: \"&6[DE] \"\n"
                        + "deposit:\n"
                        + "  new-balance: \"\"\n"
                        + "balance:\n"
                        + "  self: \"&aCustomBal: {amount}\"\n",
                StandardCharsets.UTF_8);
        assertTrue(plugin.getMessageManager().reloadConfig());

        plugin.getConfig().set("messages.use-prefix", true);
        plugin.saveConfig();
        assertTrue(plugin.getConfigManager().reload().success());

        // Empty message stays empty (must not emit bare prefix)
        assertEquals("", plugin.getMessageManager().get("deposit.new-balance", "{amount}", "10.00"));

        // Corrupt messages.yml on reload returns false and preserves CustomBal!
        Files.writeString(messagesFile.toPath(), "balance:\n  self: \"unterminated\n  [bad:::", StandardCharsets.UTF_8);
        assertFalse(plugin.getMessageManager().reloadConfig());
        String preserved = ChatColor.stripColor(plugin.getMessageManager().get("balance.self", "{amount}", "5.00"));
        assertTrue(preserved.contains("CustomBal: 5.00"), "Corrupt reload must preserve previous valid messages, got: " + preserved);
    }

    private void assertNoClickEventRecursive(Component component) {
        assertNull(component.clickEvent(), "Component must not have an injected click event: " + component);
        for (Component child : component.children()) {
            assertNoClickEventRecursive(child);
        }
    }
}
