package com.mikey1201.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import com.mikey1201.config.EconomyConfig;
import com.mikey1201.config.EconomyConfig.CustomItemProtection;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.FailureReason;
import com.mikey1201.storage.StorageProvider.MutationResult;
import com.mikey1201.utils.CurrencyMatcher;
import com.mikey1201.utils.MoneyMath;

/**
 * Physical-to-virtual currency engine handling /deposit and /withdraw.
 *
 * Guarantees:
 * - Only inspects {@code getStorageContents()} (slots 0..35; never armor, offhand,
 *   cursor, or container interiors).
 * - Uses {@link CurrencyMatcher#isEligibleCurrency} identically in count and remove passes.
 * - Verifies {@code player.isOnline() && !player.isDead()} before mutating inventories.
 * - Captures an immutable {@link EconomyConfig} snapshot for the entire operation.
 * - Serializes per-player via {@link EconomyService#withPlayerLock}.
 * - Deposit removes exact cloned items FIRST and credits DB second. On a confirmed
 *   pre-commit DB failure or overflow, restores exact cloned stacks (dropping any
 *   unexpected overflow safely rather than deleting it). On an uncertain commit
 *   outcome (e.g., network drop during commit ACK), logs a SEVERE reconciliation
 *   alert rather than blindly restoring items (avoiding duplication).
 * - Withdraw debits DB atomically FIRST and delivers items second, refunding any
 *   unexpected unplaced difference.
 */
public class InventoryCurrencyService {

    private final EconomyService economyService;
    private final Logger logger;

    public enum DepositStatus {
        SUCCESS,
        ZERO_ITEMS,
        INSUFFICIENT_ITEMS,
        OVERFLOW,
        MAINTENANCE,
        DATABASE_ERROR
    }

    public record DepositOutcome(
            DepositStatus status,
            int depositedUnits,
            int availableUnits,
            int skippedCustomItems,
            long newBalanceCents
    ) {
    }

    public enum WithdrawStatus {
        SUCCESS,
        PARTIAL_SUCCESS,
        UNDER_ONE,
        INSUFFICIENT_FUNDS,
        INVENTORY_FULL,
        MAINTENANCE,
        DATABASE_ERROR
    }

    public record WithdrawOutcome(
            WithdrawStatus status,
            int withdrawnUnits,
            long currentBalanceCents,
            long newBalanceCents
    ) {
    }

    private record RemovedSlot(int slotIndex, ItemStack originalRemoved) {
    }

    public InventoryCurrencyService(EconomyService economyService, Logger logger) {
        this.economyService = economyService;
        this.logger = logger;
    }

    /**
     * Deposits physical currency items from the player's main storage inventory.
     *
     * @param requestedUnitsOrNull exact whole units to deposit, or {@code null} for "all"
     */
    public DepositOutcome deposit(Player player, Integer requestedUnitsOrNull, EconomyConfig cfg) {
        return economyService.withPlayerLock(player.getUniqueId(), () -> doDeposit(player, requestedUnitsOrNull, cfg));
    }

    private DepositOutcome doDeposit(Player player, Integer requestedUnitsOrNull, EconomyConfig cfg) {
        if (!player.isOnline() || player.isDead()) {
            return new DepositOutcome(DepositStatus.DATABASE_ERROR, 0, 0, 0, 0L);
        }
        if (economyService.isMaintenanceMode()) {
            return new DepositOutcome(DepositStatus.MAINTENANCE, 0, 0, 0, 0L);
        }

        PlayerInventory inv = player.getInventory();
        ItemStack[] storage = inv.getStorageContents();
        Material currencyItem = cfg.currencyItem();
        CustomItemProtection protection = cfg.customItemProtection();

        int available = 0;
        int skippedCustom = 0;

        for (ItemStack stack : storage) {
            if (stack == null || stack.getType() != currencyItem || stack.getAmount() <= 0) {
                continue;
            }
            if (CurrencyMatcher.isEligibleCurrency(stack, currencyItem, protection)) {
                available += stack.getAmount();
            } else {
                skippedCustom += stack.getAmount();
            }
        }

        if (requestedUnitsOrNull == null) {
            if (available <= 0) {
                return new DepositOutcome(DepositStatus.ZERO_ITEMS, 0, 0, skippedCustom, 0L);
            }
        } else {
            if (requestedUnitsOrNull <= 0) {
                return new DepositOutcome(DepositStatus.ZERO_ITEMS, 0, available, skippedCustom, 0L);
            }
            if (available < requestedUnitsOrNull) {
                return new DepositOutcome(DepositStatus.INSUFFICIENT_ITEMS, 0, available, skippedCustom, 0L);
            }
        }

        int targetUnits = (requestedUnitsOrNull == null) ? available : requestedUnitsOrNull;

        List<RemovedSlot> removedSlots = new ArrayList<>();
        int actuallyRemoved = removeEligibleItems(inv, currencyItem, protection, targetUnits, removedSlots);
        if (actuallyRemoved <= 0) {
            return new DepositOutcome(DepositStatus.ZERO_ITEMS, 0, 0, skippedCustom, 0L);
        }
        if (requestedUnitsOrNull != null && actuallyRemoved < requestedUnitsOrNull) {
            restoreRemovedItems(player, inv, removedSlots);
            return new DepositOutcome(DepositStatus.INSUFFICIENT_ITEMS, 0, actuallyRemoved, skippedCustom, 0L);
        }

        long actualCreditCents = MoneyMath.wholeUnitsToCents(actuallyRemoved);
        AuditSpec audit = new AuditSpec("DEPOSIT", player.getUniqueId(), player.getName(),
                currencyItem.name() + " x" + actuallyRemoved);
        MutationResult res;
        try {
            res = economyService.depositCents(
                    player.getUniqueId(), player.getName(), true, actualCreditCents, audit, false);
        } catch (DatabaseException e) {
            if (e.isCommitUncertain()) {
                // Commit outcome is uncertain (e.g. network drop during COMMIT ACK).
                // Do NOT blindly restore items (risks duplication if DB committed); log for admin reconciliation.
                logger.severe("DiamondEconomy: RECONCILIATION NEEDED — uncertain DB commit during /deposit for "
                        + player.getName() + " (" + player.getUniqueId() + "), removed " + actuallyRemoved + " "
                        + currencyItem.name() + " (" + MoneyMath.format(actualCreditCents)
                        + "). Inspect /eco log before reimbursing. Cause: " + e.getMessage());
            } else {
                // Confirmed pre-commit DB failure -> safe to restore exact removed stacks
                logger.warning("DiamondEconomy: /deposit DB error for " + player.getName() + ": " + e.getMessage());
                restoreRemovedItems(player, inv, removedSlots);
            }
            return new DepositOutcome(DepositStatus.DATABASE_ERROR, 0, available, skippedCustom, 0L);
        } catch (RuntimeException e) {
            logger.severe("DiamondEconomy: RECONCILIATION NEEDED — unexpected error during /deposit for "
                    + player.getName() + " (" + player.getUniqueId() + "), removed " + actuallyRemoved + " "
                    + currencyItem.name() + ". Inspect /eco log before reimbursing. Cause: " + e.getMessage());
            return new DepositOutcome(DepositStatus.DATABASE_ERROR, 0, available, skippedCustom, 0L);
        }

        if (!res.success()) {
            // Confirmed rejection (overflow, maintenance, invalid amount) -> safe to restore
            restoreRemovedItems(player, inv, removedSlots);
            if (res.failureCode() == FailureReason.MAINTENANCE_MODE) {
                return new DepositOutcome(DepositStatus.MAINTENANCE, 0, available, skippedCustom, res.balanceAfterCents());
            }
            if (res.failureCode() == FailureReason.BALANCE_OVERFLOW) {
                return new DepositOutcome(DepositStatus.OVERFLOW, 0, available, skippedCustom, res.balanceAfterCents());
            }
            logger.warning("DiamondEconomy: /deposit failed for " + player.getName() + ": " + res.failureReason());
            return new DepositOutcome(DepositStatus.DATABASE_ERROR, 0, available, skippedCustom, res.balanceAfterCents());
        }

        return new DepositOutcome(DepositStatus.SUCCESS, actuallyRemoved, available, skippedCustom, res.balanceAfterCents());
    }

    private int removeEligibleItems(
            PlayerInventory inv,
            Material currencyItem,
            CustomItemProtection protection,
            int amountToRemove,
            List<RemovedSlot> removedOut
    ) {
        ItemStack[] current = inv.getStorageContents();
        int remaining = amountToRemove;
        int removed = 0;

        for (int i = 0; i < current.length && remaining > 0; i++) {
            ItemStack stack = current[i];
            if (!CurrencyMatcher.isEligibleCurrency(stack, currencyItem, protection)) {
                continue;
            }
            int take = Math.min(remaining, stack.getAmount());
            ItemStack takenClone = stack.clone();
            takenClone.setAmount(take);
            removedOut.add(new RemovedSlot(i, takenClone));

            if (take == stack.getAmount()) {
                inv.setItem(i, null);
            } else {
                stack.setAmount(stack.getAmount() - take);
                inv.setItem(i, stack);
            }
            remaining -= take;
            removed += take;
        }
        return removed;
    }

    private void restoreRemovedItems(Player player, PlayerInventory inv, List<RemovedSlot> removedSlots) {
        for (RemovedSlot entry : removedSlots) {
            int slotIdx = entry.slotIndex();
            ItemStack toRestore = entry.originalRemoved();
            ItemStack current = inv.getItem(slotIdx);
            if (current == null || current.getType().isAir()) {
                inv.setItem(slotIdx, toRestore);
            } else if (current.isSimilar(toRestore)
                    && current.getAmount() + toRestore.getAmount() <= Math.max(1, current.getMaxStackSize())) {
                current.setAmount(current.getAmount() + toRestore.getAmount());
                inv.setItem(slotIdx, current);
            } else {
                Map<Integer, ItemStack> overflow = inv.addItem(toRestore);
                if (!overflow.isEmpty()) {
                    for (ItemStack leftover : overflow.values()) {
                        if (leftover != null && leftover.getAmount() > 0) {
                            if (player.getWorld() != null) {
                                player.getWorld().dropItemNaturally(player.getLocation(), leftover);
                            }
                            logger.warning("DiamondEconomy: restored deposit overflow (" + leftover.getAmount()
                                    + "x " + leftover.getType().name() + ") dropped safely at " + player.getName() + "'s feet.");
                        }
                    }
                }
            }
        }
    }

    /**
     * Withdraws whole currency items into the player's main storage inventory.
     *
     * @param requestedUnitsOrNull exact whole units to withdraw (strict), or {@code null} for "all" (up to free space)
     */
    public WithdrawOutcome withdraw(Player player, Integer requestedUnitsOrNull, EconomyConfig cfg) {
        return economyService.withPlayerLock(player.getUniqueId(), () -> doWithdraw(player, requestedUnitsOrNull, cfg));
    }

    private WithdrawOutcome doWithdraw(Player player, Integer requestedUnitsOrNull, EconomyConfig cfg) {
        if (!player.isOnline() || player.isDead()) {
            return new WithdrawOutcome(WithdrawStatus.DATABASE_ERROR, 0, 0L, 0L);
        }
        if (economyService.isMaintenanceMode()) {
            return new WithdrawOutcome(WithdrawStatus.MAINTENANCE, 0, 0L, 0L);
        }

        long currentBalanceCents;
        try {
            currentBalanceCents = economyService.getBalanceCentsFresh(player.getUniqueId());
        } catch (DatabaseException e) {
            logger.warning("DiamondEconomy: /withdraw balance read failed for " + player.getName() + ": " + e.getMessage());
            return new WithdrawOutcome(WithdrawStatus.DATABASE_ERROR, 0, 0L, 0L);
        }

        long wholeAffordableLong = currentBalanceCents / 100L;
        int wholeAffordable = (int) Math.min(Integer.MAX_VALUE, wholeAffordableLong);

        if (requestedUnitsOrNull == null) {
            if (wholeAffordable <= 0) {
                return new WithdrawOutcome(WithdrawStatus.UNDER_ONE, 0, currentBalanceCents, currentBalanceCents);
            }
        } else {
            if (requestedUnitsOrNull <= 0) {
                return new WithdrawOutcome(WithdrawStatus.UNDER_ONE, 0, currentBalanceCents, currentBalanceCents);
            }
            if (wholeAffordableLong < requestedUnitsOrNull) {
                return new WithdrawOutcome(WithdrawStatus.INSUFFICIENT_FUNDS, 0, currentBalanceCents, currentBalanceCents);
            }
        }

        Material currencyItem = cfg.currencyItem();
        int maxToWithdraw = (requestedUnitsOrNull == null) ? wholeAffordable : requestedUnitsOrNull;
        PlayerInventory inv = player.getInventory();
        int fitCapacity = computeWithdrawCapacity(inv.getStorageContents(), currencyItem, maxToWithdraw);

        if (requestedUnitsOrNull != null) {
            if (fitCapacity < requestedUnitsOrNull) {
                return new WithdrawOutcome(WithdrawStatus.INVENTORY_FULL, 0, currentBalanceCents, currentBalanceCents);
            }
        } else {
            if (fitCapacity <= 0) {
                return new WithdrawOutcome(WithdrawStatus.INVENTORY_FULL, 0, currentBalanceCents, currentBalanceCents);
            }
        }

        int unitsToWithdraw = fitCapacity;
        long debitCents = MoneyMath.wholeUnitsToCents(unitsToWithdraw);
        AuditSpec audit = new AuditSpec("WITHDRAW", player.getUniqueId(), player.getName(),
                currencyItem.name() + " x" + unitsToWithdraw);

        MutationResult res;
        try {
            res = economyService.tryWithdrawCents(player.getUniqueId(), debitCents, audit, false);
        } catch (DatabaseException e) {
            if (e.isCommitUncertain()) {
                logger.severe("DiamondEconomy: RECONCILIATION NEEDED — uncertain DB commit during /withdraw for "
                        + player.getName() + " (" + player.getUniqueId() + "), requested " + unitsToWithdraw + " "
                        + currencyItem.name() + ". Items were NOT granted; inspect /eco log. Cause: " + e.getMessage());
            } else {
                logger.warning("DiamondEconomy: /withdraw DB error for " + player.getName() + ": " + e.getMessage());
            }
            return new WithdrawOutcome(WithdrawStatus.DATABASE_ERROR, 0, currentBalanceCents, currentBalanceCents);
        }

        if (!res.success()) {
            if (res.failureCode() == FailureReason.MAINTENANCE_MODE) {
                return new WithdrawOutcome(WithdrawStatus.MAINTENANCE, 0, currentBalanceCents, currentBalanceCents);
            }
            return new WithdrawOutcome(WithdrawStatus.INSUFFICIENT_FUNDS, 0, res.balanceAfterCents(), res.balanceAfterCents());
        }

        int unplaced = placeVanillaItems(inv, currencyItem, unitsToWithdraw);
        long finalBalanceCents = res.balanceAfterCents();
        int delivered = unitsToWithdraw - unplaced;

        if (unplaced > 0) {
            long refundCents = MoneyMath.wholeUnitsToCents(unplaced);
            logger.warning("DiamondEconomy: inventory filled unexpectedly mid-withdraw for " + player.getName()
                    + " (planned=" + unitsToWithdraw + ", unplaced=" + unplaced + "); refunding difference.");
            boolean refunded = false;
            try {
                MutationResult refund = economyService.depositCents(
                        player.getUniqueId(), player.getName(), true, refundCents,
                        new AuditSpec("WITHDRAW_REFUND", player.getUniqueId(), player.getName(), "inventory overflow"),
                        false
                );
                if (refund.success()) {
                    finalBalanceCents = refund.balanceAfterCents();
                    refunded = true;
                } else {
                    logger.severe("DiamondEconomy: CRITICAL - refund rejected for " + player.getName()
                            + ": " + refund.failureReason());
                }
            } catch (DatabaseException e) {
                logger.severe("DiamondEconomy: CRITICAL - failed to refund unplaced withdraw for " + player.getName());
            }
            if (!refunded) {
                return new WithdrawOutcome(WithdrawStatus.DATABASE_ERROR, delivered, currentBalanceCents, finalBalanceCents);
            }
            if (delivered <= 0) {
                return new WithdrawOutcome(WithdrawStatus.INVENTORY_FULL, 0, currentBalanceCents, finalBalanceCents);
            }
        }

        boolean isPartial = (requestedUnitsOrNull == null) && (delivered < wholeAffordableLong);
        return new WithdrawOutcome(
                isPartial ? WithdrawStatus.PARTIAL_SUCCESS : WithdrawStatus.SUCCESS,
                delivered,
                currentBalanceCents,
                finalBalanceCents
        );
    }

    /**
     * Pure, side-effect-free partial-stack-aware capacity calculation.
     * Considers ONLY main storage slots (0..35) and ONLY merges into plain vanilla
     * stacks ({@link CurrencyMatcher#isVanillaMergeable}), respecting
     * {@code currencyItem.getMaxStackSize()}.
     */
    public static int computeWithdrawCapacity(
            ItemStack[] storageContents,
            Material currencyItem,
            int maxUnits
    ) {
        if (maxUnits <= 0 || currencyItem == null || storageContents == null) {
            return 0;
        }
        int maxStack = Math.max(1, currencyItem.getMaxStackSize());
        long capacity = 0L;

        for (ItemStack slot : storageContents) {
            if (slot == null || slot.getType().isAir()) {
                capacity += maxStack;
            } else if (CurrencyMatcher.isVanillaMergeable(slot, currencyItem)) {
                int freeInStack = Math.max(0, maxStack - slot.getAmount());
                capacity += freeInStack;
            }
            if (capacity >= maxUnits) {
                return maxUnits;
            }
        }
        return (int) Math.min(maxUnits, capacity);
    }

    private int placeVanillaItems(PlayerInventory inv, Material currencyItem, int amount) {
        int remaining = amount;
        int maxStack = Math.max(1, currencyItem.getMaxStackSize());
        ItemStack[] contents = inv.getStorageContents();

        for (int i = 0; i < contents.length && remaining > 0; i++) {
            ItemStack slot = contents[i];
            if (CurrencyMatcher.isVanillaMergeable(slot, currencyItem) && slot.getAmount() < maxStack) {
                int add = Math.min(remaining, maxStack - slot.getAmount());
                slot.setAmount(slot.getAmount() + add);
                inv.setItem(i, slot);
                remaining -= add;
            }
        }

        for (int i = 0; i < contents.length && remaining > 0; i++) {
            ItemStack slot = contents[i];
            if (slot == null || slot.getType().isAir()) {
                int add = Math.min(remaining, maxStack);
                ItemStack created = new ItemStack(currencyItem, add);
                contents[i] = created;
                inv.setItem(i, created);
                remaining -= add;
            }
        }

        return remaining;
    }
}
