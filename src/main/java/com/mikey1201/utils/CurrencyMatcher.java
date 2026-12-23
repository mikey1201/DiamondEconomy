package com.mikey1201.utils;

import java.util.ArrayList;
import java.util.List;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockState;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.Repairable;
import org.bukkit.persistence.PersistentDataContainer;

import com.mikey1201.config.EconomyConfig.CustomItemProtection;

/**
 * Single source of truth for deciding whether an {@link ItemStack} is eligible
 * to be counted and removed as physical currency.
 *
 * Both counting and removal use {@link #isEligibleCurrency} identically.
 * Protects against:
 * - Custom server items (lore, enchantments, stored enchants, CustomModelData, PDC,
 *   unbreakable/attributes, and 1.20.5+ data components such as item_model, item_name,
 *   trims, potions, custom_data) regardless of which individual flags are toggled.
 * - Durability-repair exploits on damageable currency materials (tools/armor/elytra).
 * - Silent item destruction in filled container items (shulker boxes, chests, bundles).
 */
public final class CurrencyMatcher {

    private CurrencyMatcher() {
    }

    @SuppressWarnings("deprecation")
    public static boolean isEligibleCurrency(
            ItemStack item,
            Material targetMaterial,
            CustomItemProtection protection
    ) {
        if (item == null || targetMaterial == null || item.getType() != targetMaterial || item.getAmount() <= 0) {
            return false;
        }
        if (protection == null || !protection.enabled()) {
            return true;
        }
        if (!item.hasItemMeta()) {
            return true;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return true;
        }

        boolean isDamageableMaterial = targetMaterial.getMaxDurability() > 0;

        // Always guard durability damage, damageable anvil repair costs, and non-empty containers
        if (meta instanceof Damageable dmg && dmg.hasDamage()) {
            return false;
        }
        if (isDamageableMaterial && meta instanceof Repairable rep && rep.hasRepairCost() && rep.getRepairCost() > 0) {
            return false;
        }
        if (hasNonEmptyContainerContents(meta)) {
            return false;
        }

        if (protection.ignoreLore() && meta.hasLore()) {
            return false;
        }
        if (protection.ignoreEnchants()) {
            if (meta.hasEnchants()) {
                return false;
            }
            if (meta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) {
                return false;
            }
        }
        if (protection.ignoreCustomModelData() && meta.hasCustomModelData()) {
            return false;
        }
        if (protection.ignorePersistentData() && !meta.getPersistentDataContainer().getKeys().isEmpty()) {
            return false;
        }
        if (protection.ignoreDisplayName() && meta.hasDisplayName()) {
            return false;
        }
        if (meta.isUnbreakable() || meta.hasAttributeModifiers()) {
            return false;
        }

        // Always verify no other specialized metadata or 1.20.5+ data components remain
        // (item_model, item_name, potion_contents, trims, written books, custom_data, etc.)
        // by stripping ONLY the fields explicitly allowed by config on a cloned copy and
        // comparing against a clean vanilla reference stack.
        ItemStack normalized = item.clone();
        normalized.setAmount(1);
        ItemMeta normMeta = normalized.getItemMeta();
        if (normMeta != null) {
            boolean modified = false;
            if (!protection.ignoreDisplayName() && normMeta.hasDisplayName()) {
                normMeta.setDisplayName(null);
                // On non-damageable items (e.g. diamonds/emeralds where maxDurability == 0),
                // anvil renaming also sets minecraft:repair_cost, which CraftMetaItem.equalsCommon compares.
                // Never clear repairCost on damageable items (tools/armor) to avoid free anvil resets.
                if (!isDamageableMaterial && normMeta instanceof Repairable rep && rep.hasRepairCost()) {
                    rep.setRepairCost(0);
                }
                modified = true;
            }
            if (!protection.ignoreLore() && normMeta.hasLore()) {
                normMeta.setLore(null);
                modified = true;
            }
            if (!protection.ignoreEnchants()) {
                if (normMeta.hasEnchants()) {
                    for (Enchantment e : new ArrayList<>(normMeta.getEnchants().keySet())) {
                        normMeta.removeEnchant(e);
                    }
                    modified = true;
                }
                if (normMeta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) {
                    for (Enchantment e : new ArrayList<>(esm.getStoredEnchants().keySet())) {
                        esm.removeStoredEnchant(e);
                    }
                    modified = true;
                }
            }
            if (!protection.ignoreCustomModelData() && normMeta.hasCustomModelData()) {
                normMeta.setCustomModelData(null);
                modified = true;
            }
            if (!protection.ignorePersistentData()) {
                PersistentDataContainer pdc = normMeta.getPersistentDataContainer();
                if (!pdc.getKeys().isEmpty()) {
                    for (NamespacedKey key : new ArrayList<>(pdc.getKeys())) {
                        pdc.remove(key);
                    }
                    modified = true;
                }
            }
            if (modified) {
                normalized.setItemMeta(normMeta);
            }
        }
        return normalized.isSimilar(new ItemStack(targetMaterial, 1));
    }

    private static boolean hasNonEmptyContainerContents(ItemMeta meta) {
        if (meta instanceof BlockStateMeta bsm && bsm.hasBlockState()) {
            BlockState state = bsm.getBlockState();
            if (state instanceof InventoryHolder holder) {
                for (ItemStack content : holder.getInventory().getContents()) {
                    if (content != null && !content.getType().isAir() && content.getAmount() > 0) {
                        return true;
                    }
                }
            }
        }
        if (meta instanceof BundleMeta bundle && bundle.hasItems()) {
            List<ItemStack> items = bundle.getItems();
            if (items != null && !items.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true only when {@code existing} is a plain, unmodified vanilla stack
     * of {@code targetMaterial} that a newly withdrawn {@code new ItemStack(targetMaterial)}
     * can safely stack into. Prevents renamed/custom-meta stacks from being treated
     * as free mergeable space during withdrawal.
     */
    @SuppressWarnings("deprecation")
    public static boolean isVanillaMergeable(ItemStack existing, Material targetMaterial) {
        if (existing == null || targetMaterial == null || existing.getType() != targetMaterial) {
            return false;
        }
        if (existing.hasItemMeta()) {
            ItemMeta meta = existing.getItemMeta();
            if (meta != null && (meta.hasDisplayName()
                    || meta.hasLore()
                    || meta.hasEnchants()
                    || meta.hasCustomModelData()
                    || !meta.getPersistentDataContainer().getKeys().isEmpty()
                    || meta.isUnbreakable()
                    || meta.hasAttributeModifiers()
                    || (meta instanceof Damageable dmg && dmg.hasDamage())
                    || (meta instanceof Repairable rep && rep.hasRepairCost() && rep.getRepairCost() > 0)
                    || hasNonEmptyContainerContents(meta))) {
                return false;
            }
        }
        return existing.isSimilar(new ItemStack(targetMaterial, 1));
    }
}
