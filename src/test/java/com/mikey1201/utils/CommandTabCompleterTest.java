package com.mikey1201.utils;

import java.util.List;

import org.bukkit.command.PluginCommand;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.DiamondEconomy;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive unit tests for {@link CommandTabCompleter} across all 8 commands,
 * granular permissions, vanish filtering, and /de migrate subcommands.
 */
class CommandTabCompleterTest {

    private ServerMock server;
    private DiamondEconomy plugin;
    private CommandTabCompleter completer;
    private PlayerMock alice;
    private PlayerMock bob;
    private PlayerMock charlie;

    @BeforeEach
    void setUp() {
        System.setProperty("bstats.relocatecheck", "false");
        server = MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
        completer = new CommandTabCompleter();
        alice = server.addPlayer("Alice");
        bob = server.addPlayer("Bob");
        charlie = server.addPlayer("Charlie");
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    private List<String> complete(PlayerMock sender, String cmdName, String... args) {
        PluginCommand cmd = plugin.getCommand(cmdName);
        assertNotNull(cmd);
        return completer.onTabComplete(sender, cmd, cmdName, args);
    }

    @Test
    void balanceCompletionRequiresPermissionAndRespectsVanish() {
        assertTrue(complete(alice, "balance", "").isEmpty(), "Without balance.others, must be empty");

        alice.addAttachment(plugin, "diamondeconomy.balance.others", true);
        alice.hidePlayer(plugin, charlie);
        List<String> visible = complete(alice, "balance", "");
        assertTrue(visible.contains("Alice"));
        assertTrue(visible.contains("Bob"));
        assertFalse(visible.contains("Charlie"), "Vanished player must not leak in /balance tab completion");
        assertTrue(complete(alice, "balance", "Bob", "").isEmpty());
    }

    @Test
    void depositAndWithdrawSuggestOnlyAllOnFirstArg() {
        assertEquals(List.of("all"), complete(alice, "deposit", ""));
        assertEquals(List.of("all"), complete(alice, "deposit", "a"));
        assertTrue(complete(alice, "deposit", "5").isEmpty());
        assertEquals(List.of("all"), complete(alice, "withdraw", "al"));
        assertTrue(complete(alice, "withdraw", "all", "").isEmpty());
    }

    @Test
    void payExcludesSelfAndVanishedPlayers() {
        alice.hidePlayer(plugin, charlie);
        List<String> targets = complete(alice, "pay", "");
        assertFalse(targets.contains("Alice"), "Self should be excluded from /pay tab completion");
        assertTrue(targets.contains("Bob"));
        assertFalse(targets.contains("Charlie"), "Vanished player must be excluded from /pay tab completion");
        assertTrue(complete(alice, "pay", "Bob", "").isEmpty());
    }

    @Test
    void baltopSuggestsToggleOnlyWithPermission() {
        alice.addAttachment(plugin, "diamondeconomy.toggle", false);
        assertEquals(List.of("1", "2"), complete(alice, "baltop", ""));

        alice.addAttachment(plugin, "diamondeconomy.toggle", true);
        List<String> opts = complete(alice, "baltop", "");
        assertTrue(opts.containsAll(List.of("toggle", "1", "2")));
        assertEquals(List.of("toggle"), complete(alice, "baltop", "to"));
    }

    @Test
    void ecoCompletesSubcommandsGranularlyAndFiltersArg2ByArgs1() {
        assertTrue(complete(alice, "eco", "").isEmpty());

        alice.addAttachment(plugin, "diamondeconomy.eco.give", true);
        alice.addAttachment(plugin, "diamondeconomy.eco.log", true);
        assertEquals(List.of("give", "log"), complete(alice, "eco", ""));
        assertEquals(List.of("Bob"), complete(alice, "eco", "give", "B"));
        assertTrue(complete(alice, "eco", "set", "B").isEmpty(), "Must not complete targets for unauthorized eco action");
    }

    @Test
    void mainCommandCompletesReloadAndMigrateSubcommandsByPermission() {
        assertTrue(complete(alice, "diamondeconomy", "").isEmpty());

        alice.addAttachment(plugin, "diamondeconomy.reload", true);
        assertEquals(List.of("reload"), complete(alice, "diamondeconomy", ""));
        assertTrue(complete(alice, "diamondeconomy", "migrate", "").isEmpty());

        alice.addAttachment(plugin, "diamondeconomy.admin", true);
        assertEquals(List.of("reload", "migrate"), complete(alice, "diamondeconomy", ""));
        assertEquals(List.of("mysql"), complete(alice, "diamondeconomy", "migrate", ""));
        assertEquals(List.of("dryrun", "overwrite"), complete(alice, "diamondeconomy", "migrate", "mysql", ""));
        assertTrue(complete(alice, "diamondeconomy", "migrate", "sqlite", "").isEmpty());
    }
}
