package com.mikey1201.providers;

import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.DiamondEconomy;

import net.milkbowl.vault.economy.EconomyResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full Vault Economy contract tests covering Towny non-player accounts,
 * exact cent comparisons (0.1 + 0.2), live currency symbol, and prefix-match defense.
 */
class EconomyProviderTest {

    private ServerMock server;
    private DiamondEconomy plugin;
    private EconomyProvider eco;
    private PlayerMock alice;

    @BeforeEach
    void setUp() {
        System.setProperty("bstats.relocatecheck", "false");
        server = MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
        eco = new EconomyProvider(plugin.getEconomyService(), plugin.getConfigManager());
        alice = server.addPlayer("Alice");
        // Ensure account row exists synchronously for unit assertions
        plugin.getEconomyService().syncPlayerNameOnJoin(alice.getUniqueId(), alice.getName());
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void vaultTryWithdrawHandlesUnroundedDoubleDriftCleanly() {
        // Classic bug: balance is 0.30, shop passes 0.1 + 0.2 = 0.30000000000000004
        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.depositPlayer(alice, 0.1).type);
        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.depositPlayer(alice, 0.2).type);
        assertEquals(0.30, eco.getBalance(alice), 1e-9);
        assertTrue(eco.has(alice, 0.1 + 0.2));

        EconomyResponse wd = eco.withdrawPlayer(alice, 0.1 + 0.2);
        assertEquals(EconomyResponse.ResponseType.SUCCESS, wd.type,
                "Withdraw of 0.1+0.2 against 0.30 balance must succeed, error=" + wd.errorMessage);
        assertEquals(0.0, eco.getBalance(alice), 1e-9);
    }

    @Test
    void vaultRejectsNonFiniteNegativeAndOverflowAmounts() {
        eco.depositPlayer(alice, 100.0);
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0, Double.MAX_VALUE}) {
            assertEquals(EconomyResponse.ResponseType.FAILURE, eco.depositPlayer(alice, bad).type);
            assertEquals(EconomyResponse.ResponseType.FAILURE, eco.withdrawPlayer(alice, bad).type);
        }
        assertEquals(100.0, eco.getBalance(alice), 1e-9);
    }

    @Test
    void townyStringApiCreatesPersistsAndIsolatesNonPlayerAccounts() {
        assertFalse(eco.hasAccount("town:Prosperity"));
        assertTrue(eco.createPlayerAccount("town:Prosperity"));
        assertFalse(eco.createPlayerAccount("town:Prosperity"), "duplicate createPlayerAccount must return false");
        assertTrue(eco.hasAccount("town:Prosperity"));

        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.depositPlayer("town:Prosperity", 250.75).type);
        assertEquals(250.75, eco.getBalance("town:Prosperity"), 1e-9);

        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.withdrawPlayer("town:Prosperity", 50.25).type);
        assertEquals(200.50, eco.getBalance("town:Prosperity"), 1e-9);

        // Null / blank names fail safely without creating ghost rows
        assertFalse(eco.createPlayerAccount((String) null));
        assertFalse(eco.createPlayerAccount("   "));
        assertFalse(eco.hasAccount((String) null));
        assertEquals(0.0, eco.getBalance((String) null));
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.depositPlayer((String) null, 10.0).type);
    }

    @Test
    void vaultStringApiNeverUsesPrefixMatching() {
        PlayerMock alex = server.addPlayer("Alex");
        plugin.getEconomyService().syncPlayerNameOnJoin(alex.getUniqueId(), "Alex");
        eco.depositPlayer(alex, 50.0);

        assertFalse(eco.hasAccount("Al"), "'Al' must not prefix-match 'Alex'");
        assertFalse(eco.has("Al", 0.0), "has() for unknown account must return false even for 0.0");
        assertEquals(0.0, eco.getBalance("Al"));
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.withdrawPlayer("Al", 10.0).type);
        assertEquals(50.0, eco.getBalance(alex), 1e-9);
    }

    @Test
    void vaultCurrencyNamesReflectLiveConfigSymbol() {
        assertEquals("⬧", eco.currencyNameSingular());
        assertEquals("⬧", eco.currencyNamePlural());

        plugin.getConfig().set("currency-symbol", "$");
        plugin.saveConfig();
        plugin.getConfigManager().reload();

        assertEquals("$", eco.currencyNameSingular());
        assertEquals("$", eco.currencyNamePlural());
    }

    @Test
    void worldScopedAndOfflinePlayerOverloadsWork() {
        OfflinePlayer synth = Bukkit.getOfflinePlayer(UUID.randomUUID());
        assertTrue(eco.createPlayerAccount(synth, "world_nether"));
        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.depositPlayer(synth, "world_nether", 12.34).type);
        assertEquals(12.34, eco.getBalance(synth, "world_the_end"), 1e-9);
        assertTrue(eco.has(synth, "world", 12.34));
        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.withdrawPlayer(synth, "world", 2.34).type);
        assertEquals(10.00, eco.getBalance(synth), 1e-9);
    }

    @Test
    void readMethodsContainDatabaseExceptionsGracefully() {
        plugin.getStorageProvider().disconnect();

        assertDoesNotThrow(() -> assertFalse(eco.hasAccount(alice)));
        assertDoesNotThrow(() -> assertFalse(eco.hasAccount("Alice")));
        assertDoesNotThrow(() -> assertFalse(eco.has(alice, 1.0)));
        assertDoesNotThrow(() -> assertFalse(eco.has("Alice", 1.0)));
        assertDoesNotThrow(() -> assertEquals(0.0, eco.getBalance(alice)));
        assertDoesNotThrow(() -> assertEquals(0.0, eco.getBalance("Alice")));
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.withdrawPlayer(alice, 1.0).type);
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.depositPlayer(alice, 1.0).type);
    }

    @Test
    void vaultRejectsOverlongAccountNamesAndSubCentPositiveAmountsAndChecksHasZero() {
        String overlong = "a".repeat(65);
        assertFalse(eco.createPlayerAccount(overlong));
        assertFalse(eco.hasAccount(overlong));
        assertEquals(0.0, eco.getBalance(overlong));
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.depositPlayer(overlong, 42.0).type);
        assertEquals(EconomyResponse.ResponseType.FAILURE, eco.withdrawPlayer(overlong, 10.0).type);
        // Must NOT have silently created a truncated 64-char account!
        assertFalse(eco.hasAccount("a".repeat(64)));

        // Exactly 64 chars is accepted and readable consistently
        String exact64 = "b".repeat(64);
        assertEquals(EconomyResponse.ResponseType.SUCCESS, eco.depositPlayer(exact64, 15.0).type);
        assertEquals(15.0, eco.getBalance(exact64), 1e-9);

        // Sub-cent positive amounts (0 < amount < 0.005) must fail rather than returning silent 0-cent SUCCESS
        eco.depositPlayer(alice, 50.0);
        EconomyResponse subDeposit = eco.depositPlayer(alice, 0.001);
        assertEquals(EconomyResponse.ResponseType.FAILURE, subDeposit.type);
        assertEquals(50.0, subDeposit.balance, 1e-9);

        EconomyResponse subWithdraw = eco.withdrawPlayer(alice, 0.001);
        assertEquals(EconomyResponse.ResponseType.FAILURE, subWithdraw.type);
        assertEquals(50.0, subWithdraw.balance, 1e-9);

        // Failed withdraw returns current balance (not 0.0)
        EconomyResponse insufficient = eco.withdrawPlayer(alice, 999.0);
        assertEquals(EconomyResponse.ResponseType.FAILURE, insufficient.type);
        assertEquals(50.0, insufficient.balance, 1e-9);

        // has(OfflinePlayer, 0.0) returns false for non-existent player account
        OfflinePlayer ghost = Bukkit.getOfflinePlayer(UUID.randomUUID());
        assertFalse(eco.has(ghost, 0.0));
        assertTrue(eco.has(alice, 0.0));
    }
}
