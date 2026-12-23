package com.mikey1201;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Collectors;

import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.PluginCommand;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.hooks.DiamondEconomyExpansion;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end MockBukkit integration suite exercising the real plugin lifecycle,
 * all commands, tab completion, inventories, custom-item guards,
 * offline /pay + /paytoggle + cooldown, paginated /baltop, /eco log, permissions,
 * PlaceholderAPI expansion, atomic reload, and strict financial config validation.
 */
class DiamondEconomyPluginTest {

    private ServerMock server;
    private DiamondEconomy plugin;
    private PlayerMock alice;
    private PlayerMock bob;

    @BeforeEach
    void setUp() {
        System.setProperty("diamondeconomy.disableExternalServices", "true");
        System.setProperty("bstats.relocatecheck", "false");
        server = MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
        alice = server.addPlayer("Alice");
        bob = server.addPlayer("Bob");
        flushAsync();
        // Ensure accounts exist deterministically in tests
        plugin.getEconomyService().syncPlayerNameOnJoin(alice.getUniqueId(), alice.getName());
        plugin.getEconomyService().syncPlayerNameOnJoin(bob.getUniqueId(), bob.getName());
        messages(alice);
        messages(bob);
    }

    private void flushAsync() {
        if (plugin != null && plugin.getScheduler() != null) {
            assertTrue(plugin.getScheduler().awaitDbIdle(5000L), "Async DB pool should drain promptly");
        }
        server.getScheduler().performTicks(1);
        if (plugin != null && plugin.getScheduler() != null) {
            assertTrue(plugin.getScheduler().awaitDbIdle(5000L), "Follow-up async DB work should drain promptly");
        }
        server.getScheduler().performTicks(1);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    // ---------- helpers ----------

    @SuppressWarnings("deprecation")
    private List<String> messages(PlayerMock p) {
        List<String> out = new ArrayList<>();
        while (true) {
            Component c;
            try {
                c = p.nextComponentMessage();
            } catch (NoSuchElementException e) {
                break;
            }
            if (c == null) break;
            out.add(ChatColor.stripColor(LegacyComponentSerializer.legacySection().serialize(c)));
        }
        return out;
    }

    private void assertReceived(List<String> msgs, String expected) {
        assertTrue(msgs.stream().anyMatch(m -> m.contains(expected)),
                "Expected a message containing \"" + expected + "\" but got: " + msgs);
    }

    private void assertNotReceived(List<String> msgs, String unexpected) {
        assertFalse(msgs.stream().anyMatch(m -> m.contains(unexpected)),
                "Did NOT expect a message containing \"" + unexpected + "\" but got: " + msgs);
    }

    private int count(PlayerMock p, Material m) {
        int n = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it != null && it.getType() == m) n += it.getAmount();
        }
        return n;
    }

    private void give(PlayerMock p, Material m, int amount) {
        p.getInventory().addItem(new ItemStack(m, amount));
    }

    private void setBalance(PlayerMock p, double amount) {
        assertTrue(server.dispatchCommand(server.getConsoleSender(), "eco set " + p.getName() + " " + amount));
        flushAsync();
        messages(p);
    }

    private List<String> run(PlayerMock p, String command) {
        assertTrue(p.performCommand(command), "command should be handled: /" + command);
        flushAsync();
        return messages(p);
    }

    private void fillInventory(PlayerMock p) {
        for (int i = 0; i < 36; i++) {
            p.getInventory().setItem(i, new ItemStack(Material.COBBLESTONE, 64));
        }
    }

    // ---------- lifecycle & tab completion ----------

    @Test
    void pluginEnablesAndRegistersAllCommandsWithTabCompleters() {
        assertTrue(plugin.isEnabled());
        for (String name : new String[]{"balance", "deposit", "withdraw", "pay", "paytoggle", "baltop", "eco", "diamondeconomy"}) {
            PluginCommand cmd = plugin.getCommand(name);
            assertNotNull(cmd, "command /" + name + " should be registered");
            assertNotNull(cmd.getExecutor(), "command /" + name + " should have an executor");
            assertNotNull(cmd.getTabCompleter(), "command /" + name + " should have a tab completer");
        }
    }

    @Test
    void ecoAndPayTabCompletionWorkAndRespectVanishAndPermissions() {
        PluginCommand ecoCmd = plugin.getCommand("eco");
        // Non-admin gets empty completions
        assertTrue(ecoCmd.getTabCompleter().onTabComplete(alice, ecoCmd, "eco", new String[]{""}).isEmpty());

        // Granular permission only shows 'log'
        alice.addAttachment(plugin, "diamondeconomy.eco.log", true);
        List<String> sub = ecoCmd.getTabCompleter().onTabComplete(alice, ecoCmd, "eco", new String[]{""});
        assertEquals(List.of("log"), sub);

        // Second argument filters by args[1] (NOT args[0]!)
        alice.setOp(true);
        List<String> targets = ecoCmd.getTabCompleter().onTabComplete(alice, ecoCmd, "eco", new String[]{"give", "Bo"});
        assertEquals(List.of("Bob"), targets);

        // Vanished player hidden from /pay tab completion
        alice.setOp(false);
        alice.hidePlayer(plugin, bob);
        PluginCommand payCmd = plugin.getCommand("pay");
        List<String> payTargets = payCmd.getTabCompleter().onTabComplete(alice, payCmd, "pay", new String[]{""});
        assertFalse(payTargets.contains("Bob"), "Vanished player must not appear in /pay tab completion");
    }

    // ---------- deposit & custom-item protection ----------

    @Test
    void depositRemovesItemsAndCreditsBalance() {
        give(alice, Material.DIAMOND, 10);
        List<String> msgs = run(alice, "deposit 5");
        assertReceived(msgs, "You have deposited 5");
        assertReceived(msgs, "New balance: 5.00");
        assertEquals(5, count(alice, Material.DIAMOND));
    }

    @Test
    void depositRejectsFractionalWithFriendlyMessageAndInvalidInputs() {
        give(alice, Material.DIAMOND, 10);
        assertReceived(run(alice, "deposit 2.5"), "fractional");
        assertReceived(run(alice, "withdraw 0.5"), "fractional");

        for (String bad : new String[]{"NaN", "1e5", "0", "-3", "99999999999999999999"}) {
            List<String> msgs = run(alice, "deposit " + bad);
            assertReceived(msgs, "Invalid number: " + bad);
        }
        assertEquals(10, count(alice, Material.DIAMOND));
    }

    @Test
    @SuppressWarnings("deprecation")
    void depositProtectsCustomItemsWhileAcceptingPlainAndRenamedVanillaDiamonds() {
        alice.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 3));
        // Plain anvil-renamed diamond (accepted by default so v1.2.2 behavior & anti-dupe hold)
        ItemStack renamed = new ItemStack(Material.DIAMOND, 2);
        ItemMeta rm = renamed.getItemMeta();
        rm.setDisplayName("Shiny");
        renamed.setItemMeta(rm);
        alice.getInventory().setItem(1, renamed);

        // Protected custom crate key (lore + CMD + PDC + enchant)
        ItemStack crateKey = new ItemStack(Material.DIAMOND, 1);
        ItemMeta km = crateKey.getItemMeta();
        km.setDisplayName("Crate Key");
        km.setLore(List.of("Use at spawn"));
        km.setCustomModelData(777);
        km.getPersistentDataContainer().set(new NamespacedKey(plugin, "key"), PersistentDataType.STRING, "mythic");
        crateKey.setItemMeta(km);
        crateKey.addUnsafeEnchantment(Enchantment.UNBREAKING, 1);
        alice.getInventory().setItem(2, crateKey);

        // Offhand diamond must NEVER be touched (prevents offhand dupe)
        alice.getInventory().setItemInOffHand(new ItemStack(Material.DIAMOND, 4));

        List<String> msgs = run(alice, "deposit all");
        assertReceived(msgs, "You have deposited 5");
        assertReceived(msgs, "Skipped 1 protected custom item");
        assertEquals(1, count(alice, Material.DIAMOND), "Only the protected crate key must remain in main inventory");
        assertEquals(4, alice.getInventory().getItemInOffHand().getAmount(), "Offhand stack must be untouched");
    }

    @Test
    void depositWithDatabaseDownDoesNotRemoveItems() {
        give(alice, Material.DIAMOND, 10);
        plugin.getStorageProvider().disconnect();

        List<String> msgs = run(alice, "deposit 5");
        assertReceived(msgs, "unknown error");
        assertEquals(10, count(alice, Material.DIAMOND));
    }

    // ---------- withdraw (partial-stack, withdraw-all cap, multi-denomination) ----------

    @Test
    void withdrawUsesPartialStacksAndWithdrawAllCapsAtAvailableSpace() {
        setBalance(alice, 200);
        fillInventory(alice);
        // Leave one slot with a partial stack of 30 vanilla diamonds -> 34 free
        alice.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 30));

        // Strict /withdraw 50 must fail atomically
        List<String> strictFail = run(alice, "withdraw 50");
        assertReceived(strictFail, "inventory space");
        assertEquals(30, count(alice, Material.DIAMOND));
        assertReceived(run(alice, "balance"), "Your balance: 200.00");

        // /withdraw all fills the exact 34 free capacity and leaves 166.00 in bank!
        List<String> partialOk = run(alice, "withdraw all");
        assertReceived(partialOk, "Withdrew 34");
        assertReceived(partialOk, "New balance: 166.00");
        assertEquals(64, count(alice, Material.DIAMOND));
    }

    @Test
    void withdrawWithDatabaseDownDoesNotGiveItems() {
        setBalance(alice, 10);
        plugin.getStorageProvider().disconnect();

        List<String> msgs = run(alice, "withdraw 5");
        assertReceived(msgs, "unknown error");
        assertEquals(0, count(alice, Material.DIAMOND));
    }

    // ---------- pay, offline pay, paytoggle, tax & exact matching ----------

    @Test
    void payExactMatchingSelfPayCaseVariantAndFormatting() {
        PlayerMock al = server.addPlayer("Al");
        PlayerMock alex = server.addPlayer("Alex");
        plugin.getEconomyService().syncPlayerNameOnJoin(al.getUniqueId(), "Al");
        plugin.getEconomyService().syncPlayerNameOnJoin(alex.getUniqueId(), "Alex");

        setBalance(alice, 100);
        // Case-variant self-pay blocked
        assertReceived(run(alice, "pay ALICE 10"), "pay yourself");

        // Exact match hits Al, NOT Alex
        List<String> sent = run(alice, "pay Al 25");
        assertReceived(sent, "You sent 25.00");
        assertReceived(messages(al), "You received 25.00");
        assertReceived(run(al, "balance"), "Your balance: 25.00");
        assertReceived(run(alex, "balance"), "Your balance: 0.00");

        // Never-joined name rejected
        assertReceived(run(alice, "pay GhostPlayer 5"), "Player not found");
    }

    @Test
    void offlinePayQueuesNotificationDeliveredOnceAndPayToggleBlocks() {
        setBalance(alice, 100);

        // Bob disables incoming payments
        assertReceived(run(bob, "paytoggle"), "no longer accepting");
        assertReceived(run(alice, "pay Bob 10"), "not accepting payments");
        assertReceived(run(bob, "paytoggle"), "now accepting");

        // Bob disconnects; Alice pays him offline
        bob.disconnect();
        List<String> offSent = run(alice, "pay Bob 30");
        assertReceived(offSent, "offline player Bob");
        assertEquals(7000L, plugin.getEconomyService().getBalanceCents(alice.getUniqueId()));
        assertEquals(3000L, plugin.getEconomyService().getBalanceCents(bob.getUniqueId()));

        // Pending notification claimed once
        var claimed = plugin.getEconomyService().claimPendingNotifications(bob.getUniqueId());
        assertEquals(1, claimed.size());
        assertEquals(3000L, claimed.get(0).amountCents());
        assertTrue(plugin.getEconomyService().claimPendingNotifications(bob.getUniqueId()).isEmpty());
    }

    @Test
    void payMinMaxAndCooldownEnforcedWithAdminBypass() {
        plugin.getConfig().set("pay.min-amount", 5.0);
        plugin.getConfig().set("pay.max-amount", 50.0);
        plugin.getConfig().set("pay.cooldown-seconds", 30);
        plugin.saveConfig();
        plugin.getConfigManager().reload();

        setBalance(alice, 100);
        assertReceived(run(alice, "pay Bob 4"), "Minimum payment");
        assertReceived(run(alice, "pay Bob 51"), "Maximum payment");

        // First payment succeeds
        List<String> msgs = run(alice, "pay Bob 20");
        assertReceived(msgs, "You sent 20.00");
        assertEquals(8000L, plugin.getEconomyService().getBalanceCents(alice.getUniqueId()));
        assertEquals(2000L, plugin.getEconomyService().getBalanceCents(bob.getUniqueId()));

        // Immediate second payment blocked by cooldown
        List<String> blocked = run(alice, "pay Bob 10");
        assertReceived(blocked, "Please wait");
        assertEquals(8000L, plugin.getEconomyService().getBalanceCents(alice.getUniqueId()));

        // Admin permission bypasses cooldown
        alice.addAttachment(plugin, "diamondeconomy.admin", true);
        List<String> bypassed = run(alice, "pay Bob 10");
        assertReceived(bypassed, "You sent 10.00");
        assertEquals(7000L, plugin.getEconomyService().getBalanceCents(alice.getUniqueId()));
        assertEquals(3000L, plugin.getEconomyService().getBalanceCents(bob.getUniqueId()));
    }

    // ---------- baltop, eco log, permissions, PAPI & reload ----------

    @Test
    void baltopPaginationToggleAndAuditLogWorkEndToEnd() {
        setBalance(alice, 500);
        setBalance(bob, 100);

        List<String> top = run(alice, "baltop");
        assertReceived(top, "Page 1/1");
        assertReceived(top, "Total Visible Supply: 600.00");
        assertReceived(top, "1. Alice : 500.00");
        assertReceived(top, "2. Bob : 100.00");

        assertReceived(run(alice, "baltop toggle"), "hidden from /baltop");
        List<String> afterHide = run(bob, "baltop");
        assertNotReceived(afterHide, "Alice");
        assertReceived(afterHide, "1. Bob : 100.00");

        assertReceived(run(bob, "baltop abc"), "Invalid page");
        // Out-of-range page reports page-out-of-range (not "no balances yet")
        assertReceived(run(bob, "baltop 99"), "Page 99 does not exist");

        // Audit log via /eco log
        alice.addAttachment(plugin, "diamondeconomy.eco.log", true);
        List<String> log = run(alice, "eco log Alice");
        assertReceived(log, "Audit Log (Alice)");
        assertReceived(log, "ECO_SET");
        // Out-of-range log page reports page-out-of-range
        assertReceived(run(alice, "eco log Alice 99"), "Page 99 does not exist");
        // Without eco.set, Alice cannot run /eco set
        assertReceived(run(alice, "eco set Bob 999"), "do not have permission");
        // Invalid numeric page on /eco log reports invalid page (not player not found)
        assertReceived(run(alice, "eco log 0"), "Invalid page");
        assertReceived(run(alice, "eco log 1.5"), "Invalid page");

        // /eco take target-insufficient-funds names the target player
        alice.addAttachment(plugin, "diamondeconomy.eco.take", true);
        assertReceived(run(alice, "eco take Bob 99999"), "Bob does not have enough funds");
    }

    @Test
    void payToggleSupportsExplicitOnOffAndLeaderboardInvalidatesOnRename() {
        // /paytoggle off twice stays off; /paytoggle on twice stays on
        assertReceived(run(bob, "paytoggle off"), "no longer accepting");
        assertReceived(run(bob, "paytoggle off"), "no longer accepting");
        assertFalse(plugin.getEconomyService().isPayEnabled(bob.getUniqueId()));
        assertReceived(run(bob, "paytoggle on"), "now accepting");
        assertReceived(run(bob, "paytoggle on"), "now accepting");
        assertTrue(plugin.getEconomyService().isPayEnabled(bob.getUniqueId()));

        // Populate leaderboard cache, rename Alice, verify leaderboard immediately reflects new name
        setBalance(alice, 500);
        setBalance(bob, 100);
        assertReceived(run(bob, "baltop"), "1. Alice : 500.00");

        plugin.getEconomyService().syncPlayerNameOnJoin(alice.getUniqueId(), "AliceRenamed");
        List<String> afterRename = run(bob, "baltop");
        assertReceived(afterRename, "1. AliceRenamed : 500.00");
        assertNotReceived(afterRename, "1. Alice :");
    }

    @Test
    void placeholderApiAsyncModeIsMemoryBackedAndPopulatesViaBackgroundRefresh() {
        setBalance(alice, 1234.56);
        plugin.getEconomyService().invalidateAllCaches();

        DiamondEconomyExpansion asyncExp = new DiamondEconomyExpansion(
                plugin, plugin.getEconomyService(), plugin.getScheduler().dbExecutor());

        // Cold read returns immediately (non-blocking) and triggers background refresh
        assertNotNull(asyncExp.onRequest(alice, "balance"));
        assertNotNull(asyncExp.onRequest(alice, "rank"));
        assertNotNull(asyncExp.onRequest(null, "baltop_name_1"));
        assertTrue(plugin.getScheduler().awaitDbIdle(5000L));

        // Subsequent reads are served directly from warm memory cache
        assertEquals("1234.56", asyncExp.onRequest(alice, "balance"));
        assertEquals("1", asyncExp.onRequest(alice, "rank"));
        assertEquals("Alice", asyncExp.onRequest(null, "baltop_name_1"));
    }

    @Test
    void payRespectsVanishVisibilityWithoutLeakingOnlineStatus() {
        setBalance(alice, 100);
        // Bob is vanished from Alice
        alice.hidePlayer(plugin, bob);
        // With allow-offline: false, Alice must NOT see Bob as online
        plugin.getConfig().set("pay.allow-offline", false);
        plugin.saveConfig();
        plugin.getConfigManager().reload();

        assertReceived(run(alice, "pay Bob 10"), "cannot pay offline");
        assertEquals(10000L, plugin.getEconomyService().getBalanceCents(alice.getUniqueId()));
        assertTrue(messages(bob).isEmpty(), "Vanished player must not receive online pay message");
    }

    @Test
    void placeholderApiExpansionHandlesAllPlaceholdersNullsAndBadRanks() {
        setBalance(alice, 1500.50);
        setBalance(bob, 250.00);

        DiamondEconomyExpansion exp = new DiamondEconomyExpansion(plugin, plugin.getEconomyService());
        assertEquals("1500.50", exp.onRequest(alice, "balance"));
        assertEquals("1,500.50", exp.onRequest(alice, "balance_formatted"));
        assertEquals("1.5K", exp.onRequest(alice, "balance_short"));
        assertEquals("1", exp.onRequest(alice, "rank"));
        assertEquals("2", exp.onRequest(bob, "rank"));
        assertEquals("Alice", exp.onRequest(null, "baltop_name_1"));
        assertEquals("1500.50", exp.onRequest(null, "baltop_balance_1"));
        assertEquals("1.5K", exp.onRequest(null, "baltop_balance_short_1"));
        assertEquals("1,750.50", exp.onRequest(null, "total_supply"));
        assertEquals("⬧", exp.onRequest(null, "currency_symbol"));

        // Null OfflinePlayer & invalid ranks must never throw
        assertEquals("0.00", exp.onRequest(null, "balance"));
        assertEquals("-", exp.onRequest(null, "rank"));
        assertEquals("", exp.onRequest(null, "baltop_name_0"));
        assertEquals("", exp.onRequest(null, "baltop_name_-5"));
        assertEquals("", exp.onRequest(null, "baltop_name_999999"));
        assertEquals("", exp.onRequest(null, "baltop_balance_notanumber"));
    }

    @Test
    void reloadWarnsOnStorageChangeAndPreservesMissingMessageDefaults() throws Exception {
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        List<String> lines = Files.readAllLines(messagesFile.toPath(), StandardCharsets.UTF_8);
        List<String> filtered = lines.stream()
                .filter(line -> !line.trim().startsWith("zero-deposit:"))
                .collect(Collectors.toList());
        Files.write(messagesFile.toPath(), filtered, StandardCharsets.UTF_8);

        alice.setOp(true);
        assertReceived(run(alice, "de"), "DiamondEconomy");
        assertReceived(run(alice, "de migrate mysql"), "storage.type: mysql");
        assertReceived(run(alice, "de reload"), "reloaded");
        assertReceived(run(alice, "de garbage"), "Usage");
        assertReceived(run(alice, "deposit all"), "You have no diamond to deposit.");

        // Changing storage type in config triggers restart warning on reload
        plugin.getConfig().set("storage.type", "mysql");
        plugin.saveConfig();
        assertReceived(run(alice, "de reload"), "restart the server");
    }

    @Test
    void reloadIsAtomicAcrossConfigAndMessagesAndRejectsInvalidFinancialSettings() throws Exception {
        alice.setOp(true);
        assertEquals(Material.DIAMOND, plugin.getConfigManager().current().currencyItem());

        // 1. Atomic reload: change currency to EMERALD, corrupt messages.yml -> BOTH must roll back!
        plugin.getConfig().set("currency-item", "EMERALD");
        plugin.saveConfig();
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        String originalMessages = Files.readString(messagesFile.toPath(), StandardCharsets.UTF_8);
        Files.writeString(messagesFile.toPath(), "broken: [yaml: {{{", StandardCharsets.UTF_8);

        List<String> failedAtomic = run(alice, "de reload");
        assertReceived(failedAtomic, "Failed to reload messages.yml");
        assertEquals(Material.DIAMOND, plugin.getConfigManager().current().currencyItem(),
                "Atomic reload must NOT publish config.yml when messages.yml fails validation");

        // Restore valid messages.yml and verify invalid financial config values fail closed
        Files.writeString(messagesFile.toPath(), originalMessages, StandardCharsets.UTF_8);

        // Unknown currency material
        plugin.getConfig().set("currency-item", "EMERLD");
        plugin.saveConfig();
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");
        assertEquals(Material.DIAMOND, plugin.getConfigManager().current().currencyItem());

        // Unknown storage backend
        plugin.getConfig().set("currency-item", "DIAMOND");
        plugin.getConfig().set("storage.type", "mysqll");
        plugin.saveConfig();
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");
        assertEquals(com.mikey1201.config.EconomyConfig.StorageType.SQLITE,
                plugin.getConfigManager().current().storage().type());

        // max-amount < min-amount
        plugin.getConfig().set("storage.type", "sqlite");
        plugin.getConfig().set("pay.min-amount", 50.0);
        plugin.getConfig().set("pay.max-amount", 10.0);
        plugin.saveConfig();
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");
        assertEquals(1L, plugin.getConfigManager().current().pay().minAmountCents());

        // Sub-cent positive max-amount (would silently become 0 = unlimited if not rejected)
        plugin.getConfig().set("pay.min-amount", 0.01);
        plugin.getConfig().set("pay.max-amount", 0.004);
        plugin.saveConfig();
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");

        // Malformed section structure: `storage: mysql` scalar instead of section -> MUST reject (not silently SQLITE!)
        File cfgFile = new File(plugin.getDataFolder(), "config.yml");
        String validCfg = Files.readString(cfgFile.toPath(), StandardCharsets.UTF_8);
        Files.writeString(cfgFile.toPath(), "currency-item: DIAMOND\nstorage: mysql\n", StandardCharsets.UTF_8);
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");

        // Malformed port `port: invalid` -> MUST reject (not silently 3306!)
        Files.writeString(cfgFile.toPath(),
                "currency-item: DIAMOND\nstorage:\n  type: mysql\n  mysql:\n    port: invalid\n",
                StandardCharsets.UTF_8);
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");

        // Quoted numeric port `port: "3310"` -> MUST parse as 3310 (not silently 3306!)
        Files.writeString(cfgFile.toPath(),
                "currency-item: DIAMOND\nstorage:\n  type: mysql\n  mysql:\n    port: \"3310\"\n",
                StandardCharsets.UTF_8);
        assertReceived(run(alice, "de reload"), "reloaded");
        assertEquals(3310, plugin.getConfigManager().current().storage().mysql().port());

        // Malformed `pay: true` scalar -> MUST reject
        Files.writeString(cfgFile.toPath(), "currency-item: DIAMOND\npay: true\n", StandardCharsets.UTF_8);
        assertReceived(run(alice, "de reload"), "Failed to reload config.yml");

        // Restore valid config
        Files.writeString(cfgFile.toPath(), validCfg, StandardCharsets.UTF_8);
    }

    @Test
    void asyncEcoCommandsPreserveSubmissionOrderingWithDelayedFirstWrite() throws Exception {
        java.util.concurrent.CountDownLatch firstStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean delayFirstSet = new java.util.concurrent.atomic.AtomicBoolean(true);

        com.mikey1201.storage.StorageProvider delegate = plugin.getStorageProvider();
        com.mikey1201.storage.StorageProvider delayed = (com.mikey1201.storage.StorageProvider) java.lang.reflect.Proxy.newProxyInstance(
                com.mikey1201.storage.StorageProvider.class.getClassLoader(),
                new Class<?>[]{com.mikey1201.storage.StorageProvider.class},
                (proxy, method, args) -> {
                    if ("setBalanceCents".equals(method.getName()) && delayFirstSet.compareAndSet(true, false)) {
                        firstStarted.countDown();
                        releaseFirst.await();
                    }
                    return method.invoke(delegate, args);
                }
        );

        com.mikey1201.services.EconomyService orderedService =
                new com.mikey1201.services.EconomyService(delayed, plugin.getConfigManager());
        com.mikey1201.commands.EcoCommand ecoCmd = new com.mikey1201.commands.EcoCommand(
                orderedService, plugin.getMessageManager(), plugin.getScheduler(), plugin.getLogger());

        // Submit `/eco set Alice 100` then immediately `/eco give Alice 10` while set is delayed!
        ecoCmd.onCommand(server.getConsoleSender(), plugin.getCommand("eco"), "eco",
                new String[]{"set", "Alice", "100"});
        assertTrue(firstStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));

        ecoCmd.onCommand(server.getConsoleSender(), plugin.getCommand("eco"), "eco",
                new String[]{"give", "Alice", "10"});

        // Release first command -> FIFO mutation lane guarantees set(100) completes before give(10) starts!
        releaseFirst.countDown();
        assertTrue(plugin.getScheduler().awaitDbIdle(5000L));

        assertEquals(11_000L, delegate.getBalanceCents(alice.getUniqueId()),
                "DB balance must be 110.00 (set 100 followed by give 10)");
        assertEquals(11_000L, orderedService.getBalanceCents(alice.getUniqueId()),
                "Cached balance must also be 110.00");
    }

    @Test
    void ecoAndBalanceCanTargetDatabaseOnlyTownyAccounts() {
        UUID town = UUID.randomUUID();
        plugin.getEconomyService().setBalanceCents(town, "Town-Prosperity", false, 10_000L, null);

        assertTrue(server.dispatchCommand(server.getConsoleSender(), "eco give Town-Prosperity 5"));
        flushAsync();
        assertEquals(10_500L, plugin.getEconomyService().getBalanceCents(town));

        alice.addAttachment(plugin, "diamondeconomy.balance.others", true);
        assertReceived(run(alice, "balance Town-Prosperity"), "Town-Prosperity's Balance: 105.00");
    }

    @Test
    void permissionNegationBlocksBasicCommands() {
        give(alice, Material.DIAMOND, 5);
        alice.addAttachment(plugin, "diamondeconomy.use", false);

        List<String> msgs = run(alice, "deposit 5");
        assertEquals(5, count(alice, Material.DIAMOND));
        assertNotReceived(msgs, "You have deposited");
    }
}
