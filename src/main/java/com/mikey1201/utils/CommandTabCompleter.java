package com.mikey1201.utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;

public class CommandTabCompleter implements TabCompleter {

    private static final List<String> ALL_ARG = List.of("all");
    private static final List<String> PAYTOGGLE_ARGS = List.of("on", "off");
    private static final List<String> MIGRATE_TARGETS = List.of("mysql");
    private static final List<String> MIGRATE_FLAGS = List.of("dryrun", "overwrite");

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String cmdName = command.getName().toLowerCase(Locale.ROOT);

        // /balance [player]
        if (cmdName.equals("balance")) {
            if (args.length == 1 && sender.hasPermission("diamondeconomy.balance.others")) {
                return StringUtil.copyPartialMatches(args[0], getVisibleOnlinePlayerNames(sender, null), new ArrayList<>());
            }
            return Collections.emptyList();
        }

        // /deposit <amount|all> & /withdraw <amount|all>
        if (cmdName.equals("deposit") || cmdName.equals("withdraw")) {
            if (args.length == 1) {
                return StringUtil.copyPartialMatches(args[0], ALL_ARG, new ArrayList<>());
            }
            return Collections.emptyList();
        }

        // /pay <player> <amount>
        if (cmdName.equals("pay")) {
            if (args.length == 1) {
                String exclude = (sender instanceof Player) ? sender.getName() : null;
                return StringUtil.copyPartialMatches(args[0], getVisibleOnlinePlayerNames(sender, exclude), new ArrayList<>());
            }
            return Collections.emptyList();
        }

        // /paytoggle [on|off]
        if (cmdName.equals("paytoggle")) {
            if (args.length == 1 && sender.hasPermission("diamondeconomy.paytoggle")) {
                return StringUtil.copyPartialMatches(args[0], PAYTOGGLE_ARGS, new ArrayList<>());
            }
            return Collections.emptyList();
        }

        // /eco <give|take|set|log> <player> ...
        if (cmdName.equals("eco")) {
            if (args.length == 1) {
                List<String> allowed = new ArrayList<>();
                if (hasEcoPerm(sender, "give")) allowed.add("give");
                if (hasEcoPerm(sender, "take")) allowed.add("take");
                if (hasEcoPerm(sender, "set")) allowed.add("set");
                if (hasEcoPerm(sender, "log")) allowed.add("log");
                return StringUtil.copyPartialMatches(args[0], allowed, new ArrayList<>());
            }
            if (args.length == 2) {
                String sub = args[0].toLowerCase(Locale.ROOT);
                if (hasEcoPerm(sender, sub)) {
                    return StringUtil.copyPartialMatches(args[1], getVisibleOnlinePlayerNames(sender, null), new ArrayList<>());
                }
            }
            return Collections.emptyList();
        }

        // /baltop [toggle|page]
        if (cmdName.equals("baltop")) {
            if (args.length == 1) {
                List<String> options = new ArrayList<>();
                if (sender.hasPermission("diamondeconomy.toggle")) {
                    options.add("toggle");
                }
                options.add("1");
                options.add("2");
                return StringUtil.copyPartialMatches(args[0], options, new ArrayList<>());
            }
            return Collections.emptyList();
        }

        // /diamondeconomy [reload|migrate mysql [dryrun|overwrite]]
        if (cmdName.equals("diamondeconomy") || cmdName.equals("de")) {
            if (args.length == 1) {
                List<String> actions = new ArrayList<>();
                if (sender.hasPermission("diamondeconomy.reload")) {
                    actions.add("reload");
                }
                if (sender.hasPermission("diamondeconomy.admin")) {
                    actions.add("migrate");
                }
                return StringUtil.copyPartialMatches(args[0], actions, new ArrayList<>());
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("migrate") && sender.hasPermission("diamondeconomy.admin")) {
                return StringUtil.copyPartialMatches(args[1], MIGRATE_TARGETS, new ArrayList<>());
            }
            if (args.length == 3 && args[0].equalsIgnoreCase("migrate")
                    && args[1].equalsIgnoreCase("mysql") && sender.hasPermission("diamondeconomy.admin")) {
                return StringUtil.copyPartialMatches(args[2], MIGRATE_FLAGS, new ArrayList<>());
            }
            return Collections.emptyList();
        }

        return Collections.emptyList();
    }

    private static boolean hasEcoPerm(CommandSender sender, String sub) {
        return switch (sub) {
            case "give", "take", "set", "log" -> sender.hasPermission("diamondeconomy.eco." + sub);
            default -> false;
        };
    }

    /**
     * Returns online player names visible to {@code sender}, respecting
     * vanish plugins via {@link Player#canSee(Player)} so vanished staff/players
     * are never leaked in tab completion.
     */
    private List<String> getVisibleOnlinePlayerNames(CommandSender sender, String excludeName) {
        Player viewer = (sender instanceof Player p) ? p : null;
        List<String> names = new ArrayList<>();
        for (Player target : Bukkit.getOnlinePlayers()) {
            if (excludeName != null && target.getName().equalsIgnoreCase(excludeName)) {
                continue;
            }
            if (viewer != null && !viewer.canSee(target)) {
                continue;
            }
            names.add(target.getName());
        }
        return names;
    }
}
