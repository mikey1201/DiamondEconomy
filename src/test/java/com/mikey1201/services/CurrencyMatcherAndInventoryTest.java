package com.mikey1201.services;

import java.util.List;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import com.mikey1201.DiamondEconomy;
import com.mikey1201.config.EconomyConfig.CustomItemProtection;
import com.mikey1201.utils.CurrencyMatcher;

import static org.junit.jupiter.api.Assertions.*;

class CurrencyMatcherAndInventoryTest {

    private DiamondEconomy plugin;
    private final CustomItemProtection defaultGuard =
            new CustomItemProtection(true, true, true, true, true, false);

    @BeforeEach
    void setUp() {
        System.setProperty("bstats.relocatecheck", "false");
        MockBukkit.mock();
        plugin = MockBukkit.load(DiamondEconomy.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    @SuppressWarnings("deprecation")
    void customItemProtectionBlocksLoreEnchantsCmdAndPdcButAllowsAnvilRenameByDefault() {
        ItemStack plain = new ItemStack(Material.DIAMOND, 5);
        assertTrue(CurrencyMatcher.isEligibleCurrency(plain, Material.DIAMOND, defaultGuard));

        // Plain anvil-renamed diamond: allowed when ignoreDisplayName=false (matches v1.2.2)
        ItemStack renamed = new ItemStack(Material.DIAMOND, 2);
        ItemMeta rm = renamed.getItemMeta();
        rm.setDisplayName("My Shiny Diamond");
        renamed.setItemMeta(rm);
        assertTrue(CurrencyMatcher.isEligibleCurrency(renamed, Material.DIAMOND, defaultGuard));
        CustomItemProtection strictNameGuard = new CustomItemProtection(true, true, true, true, true, true);
        assertFalse(CurrencyMatcher.isEligibleCurrency(renamed, Material.DIAMOND, strictNameGuard));

        // Lore-tagged custom item (crate key)
        ItemStack loreItem = new ItemStack(Material.DIAMOND, 1);
        ItemMeta lm = loreItem.getItemMeta();
        lm.setLore(List.of("Rare Crate Key"));
        loreItem.setItemMeta(lm);
        assertFalse(CurrencyMatcher.isEligibleCurrency(loreItem, Material.DIAMOND, defaultGuard));

        // Enchanted diamond
        ItemStack enchItem = new ItemStack(Material.DIAMOND, 1);
        enchItem.addUnsafeEnchantment(Enchantment.UNBREAKING, 1);
        assertFalse(CurrencyMatcher.isEligibleCurrency(enchItem, Material.DIAMOND, defaultGuard));

        // CustomModelData diamond
        ItemStack cmdItem = new ItemStack(Material.DIAMOND, 1);
        ItemMeta cm = cmdItem.getItemMeta();
        cm.setCustomModelData(12345);
        cmdItem.setItemMeta(cm);
        assertFalse(CurrencyMatcher.isEligibleCurrency(cmdItem, Material.DIAMOND, defaultGuard));

        // PersistentDataContainer tagged diamond (ItemsAdder/Oraxen/MMOItems style)
        ItemStack pdcItem = new ItemStack(Material.DIAMOND, 1);
        ItemMeta pm = pdcItem.getItemMeta();
        pm.getPersistentDataContainer().set(new NamespacedKey(plugin, "custom_id"), PersistentDataType.STRING, "crate_key");
        pdcItem.setItemMeta(pm);
        assertFalse(CurrencyMatcher.isEligibleCurrency(pdcItem, Material.DIAMOND, defaultGuard));

        // Disabled guard accepts everything of matching material
        CustomItemProtection disabled = new CustomItemProtection(false, true, true, true, true, true);
        assertTrue(CurrencyMatcher.isEligibleCurrency(loreItem, Material.DIAMOND, disabled));
        assertTrue(CurrencyMatcher.isEligibleCurrency(pdcItem, Material.DIAMOND, disabled));
    }

    @Test
    void customItemProtectionBlocksDamagedToolsAndStoredEnchants() {
        // Damaged diamond sword must be rejected (prevents infinite free repair exploit)
        ItemStack freshSword = new ItemStack(Material.DIAMOND_SWORD, 1);
        assertTrue(CurrencyMatcher.isEligibleCurrency(freshSword, Material.DIAMOND_SWORD, defaultGuard));

        ItemStack damagedSword = new ItemStack(Material.DIAMOND_SWORD, 1);
        Damageable dmg = (Damageable) damagedSword.getItemMeta();
        dmg.setDamage(50);
        damagedSword.setItemMeta(dmg);
        assertFalse(CurrencyMatcher.isEligibleCurrency(damagedSword, Material.DIAMOND_SWORD, defaultGuard));

        // Unbreakable custom diamond (unlisted metadata caught by vanilla-reference check)
        ItemStack unbreakable = new ItemStack(Material.DIAMOND, 1);
        ItemMeta um = unbreakable.getItemMeta();
        um.setUnbreakable(true);
        unbreakable.setItemMeta(um);
        assertFalse(CurrencyMatcher.isEligibleCurrency(unbreakable, Material.DIAMOND, defaultGuard));

        // Enchanted book with stored enchant (when Bukkit provides EnchantmentStorageMeta)
        ItemStack book = new ItemStack(Material.ENCHANTED_BOOK, 1);
        if (book.getItemMeta() instanceof EnchantmentStorageMeta esm) {
            esm.addStoredEnchant(Enchantment.MENDING, 1, true);
            book.setItemMeta(esm);
            assertFalse(CurrencyMatcher.isEligibleCurrency(book, Material.ENCHANTED_BOOK, defaultGuard));
        }

        // Disabling one flag (ignoreLore=false) must NOT bypass unlisted vanilla-component protection!
        CustomItemProtection loreAllowed = new CustomItemProtection(true, false, true, true, true, false);
        assertFalse(CurrencyMatcher.isEligibleCurrency(unbreakable, Material.DIAMOND, loreAllowed),
                "Unbreakable diamond must still be blocked when only ignoreLore=false");

        // Anvil-renamed non-Damageable diamond with repairCost=1 allowed when ignoreDisplayName=false,
        // rejected when ignoreDisplayName=true; Damageable item with repairCost=1 always rejected
        ItemStack anvilDiamond = new ItemStack(Material.DIAMOND, 1);
        ItemMeta adm = anvilDiamond.getItemMeta();
        if (adm instanceof org.bukkit.inventory.meta.Repairable rep) {
            adm.setDisplayName("Anvil Named");
            rep.setRepairCost(1);
            anvilDiamond.setItemMeta(adm);
            assertTrue(CurrencyMatcher.isEligibleCurrency(anvilDiamond, Material.DIAMOND, defaultGuard));
            CustomItemProtection strictName = new CustomItemProtection(true, true, true, true, true, true);
            assertFalse(CurrencyMatcher.isEligibleCurrency(anvilDiamond, Material.DIAMOND, strictName));
        }

        ItemStack anvilSword = new ItemStack(Material.DIAMOND_SWORD, 1);
        ItemMeta asm = anvilSword.getItemMeta();
        if (asm instanceof org.bukkit.inventory.meta.Repairable rep) {
            asm.setDisplayName("Anvil Sword");
            rep.setRepairCost(1);
            anvilSword.setItemMeta(asm);
            assertFalse(CurrencyMatcher.isEligibleCurrency(anvilSword, Material.DIAMOND_SWORD, defaultGuard),
                    "Damageable item with anvil repair cost must NOT be accepted");
        }

        // Filled Shulker Box must be rejected when currency is SHULKER_BOX
        ItemStack shulker = new ItemStack(Material.SHULKER_BOX, 1);
        if (shulker.getItemMeta() instanceof org.bukkit.inventory.meta.BlockStateMeta bsm
                && bsm.getBlockState() instanceof org.bukkit.block.ShulkerBox box) {
            box.getInventory().addItem(new ItemStack(Material.NETHERITE_INGOT, 1));
            bsm.setBlockState(box);
            shulker.setItemMeta(bsm);
            assertFalse(CurrencyMatcher.isEligibleCurrency(shulker, Material.SHULKER_BOX, defaultGuard),
                    "Filled shulker box must be blocked from deposit");
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void vanillaMergeableRejectsRenamedOrCustomMetaStacks() {
        assertTrue(CurrencyMatcher.isVanillaMergeable(new ItemStack(Material.DIAMOND, 30), Material.DIAMOND));

        ItemStack renamed = new ItemStack(Material.DIAMOND, 30);
        ItemMeta meta = renamed.getItemMeta();
        meta.setDisplayName("Renamed");
        renamed.setItemMeta(meta);
        assertFalse(CurrencyMatcher.isVanillaMergeable(renamed, Material.DIAMOND));
    }

    @Test
    void partialStackWithdrawCapacityUsesPartialSpaceAndRespectsMaxStackSizes() {
        ItemStack[] storage = new ItemStack[36];
        for (int i = 0; i < 36; i++) {
            storage[i] = new ItemStack(Material.COBBLESTONE, 64);
        }
        // Replace slot 0 with partial vanilla diamond stack of 30 -> 34 free
        storage[0] = new ItemStack(Material.DIAMOND, 30);

        assertEquals(34, InventoryCurrencyService.computeWithdrawCapacity(storage, Material.DIAMOND, 100));
        assertEquals(20, InventoryCurrencyService.computeWithdrawCapacity(storage, Material.DIAMOND, 20));

        // 16-stack item (ENDER_PEARL) with 1 empty slot + 1 partial of 10 -> 22 free
        storage[0] = new ItemStack(Material.ENDER_PEARL, 10);
        storage[1] = null;
        assertEquals(22, InventoryCurrencyService.computeWithdrawCapacity(storage, Material.ENDER_PEARL, 50));

        // Unstackable item (TOTEM_OF_UNDYING, maxStack=1) with 1 empty slot -> 1 free
        storage[0] = new ItemStack(Material.TOTEM_OF_UNDYING, 1);
        storage[1] = null;
        assertEquals(1, InventoryCurrencyService.computeWithdrawCapacity(storage, Material.TOTEM_OF_UNDYING, 50));

        // Shulker boxes occupy all 36 slots -> 0 space
        for (int i = 0; i < 36; i++) {
            storage[i] = new ItemStack(Material.SHULKER_BOX, 1);
        }
        assertEquals(0, InventoryCurrencyService.computeWithdrawCapacity(storage, Material.DIAMOND, 100));
    }

    @Test
    void depositRestoresItemsOnConfirmedFailureButNotOnUncertainCommit() {
        var server = MockBukkit.getMock();
        var player = server.addPlayer("RollbackTester");
        player.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 10));

        // 1. Confirmed pre-commit failure (commitUncertain=false) -> items MUST be restored
        EconomyService confirmedFailEco = new EconomyService(plugin.getStorageProvider(), plugin.getConfigManager()) {
            @Override
            public com.mikey1201.storage.StorageProvider.MutationResult depositCents(
                    java.util.UUID uuid, String name, boolean isPlayer, long amountCents,
                    com.mikey1201.storage.StorageProvider.AuditSpec audit, boolean isVaultAction) {
                throw new com.mikey1201.managers.DatabaseException("connection lost before commit", null, false);
            }
        };
        InventoryCurrencyService inv1 = new InventoryCurrencyService(confirmedFailEco, plugin.getLogger());
        var res1 = inv1.deposit(player, 5, plugin.getConfigManager().current());
        assertEquals(InventoryCurrencyService.DepositStatus.DATABASE_ERROR, res1.status());
        assertEquals(10, player.getInventory().getItem(0).getAmount(),
                "Items must be restored when DB failure is confirmed pre-commit");

        // 2. Uncertain commit outcome (commitUncertain=true) -> items MUST NOT be blindly restored (avoids dupe)
        EconomyService uncertainFailEco = new EconomyService(plugin.getStorageProvider(), plugin.getConfigManager()) {
            @Override
            public com.mikey1201.storage.StorageProvider.MutationResult depositCents(
                    java.util.UUID uuid, String name, boolean isPlayer, long amountCents,
                    com.mikey1201.storage.StorageProvider.AuditSpec audit, boolean isVaultAction) {
                throw new com.mikey1201.managers.DatabaseException("socket dropped during commit", null, true);
            }
        };
        InventoryCurrencyService inv2 = new InventoryCurrencyService(uncertainFailEco, plugin.getLogger());
        var res2 = inv2.deposit(player, 5, plugin.getConfigManager().current());
        assertEquals(InventoryCurrencyService.DepositStatus.DATABASE_ERROR, res2.status());
        assertEquals(5, player.getInventory().getItem(0).getAmount(),
                "Items must NOT be restored when DB commit outcome is uncertain");
    }
}
