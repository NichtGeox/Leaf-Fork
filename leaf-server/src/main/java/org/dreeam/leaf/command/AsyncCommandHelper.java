package org.dreeam.leaf.command;

import io.papermc.paper.command.CommandUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.MinecraftServer;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.dreeam.leaf.async.SlotRotatingPool;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Shared command parsing, main-thread dispatch, and formatting helpers for async runtime commands.
 */
public final class AsyncCommandHelper {

    @FunctionalInterface
    public interface IntConfigurer {
        int apply(int value);
    }

    @FunctionalInterface
    public interface BalanceConfigurer {
        int apply(int poolThreads, int budgetThreads);
    }

    private AsyncCommandHelper() {
    }

    public static @Nullable Boolean parseBooleanArg(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "true", "on", "1", "an", "ein", "yes" -> Boolean.TRUE;
            case "false", "off", "0", "aus", "no" -> Boolean.FALSE;
            default -> null;
        };
    }

    public static void runOnMainThread(CommandSender sender, Runnable action) {
        if (sender.getServer() instanceof CraftServer craftServer) {
            MinecraftServer mc = craftServer.getServer();
            if (!mc.isSameThread()) {
                mc.execute(action);
                return;
            }
        }
        action.run();
    }

    public static int maxProcessors() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    public static boolean handleThreadsCommand(
        CommandSender sender,
        String label,
        String[] args,
        IntConfigurer applier
    ) {
        int max = maxProcessors();
        if (args.length < 2) {
            sender.sendMessage(Component.text("Usage: /leaf " + label.toLowerCase(Locale.ROOT) + " threads <1-" + max + " | 0=auto>", NamedTextColor.RED));
            return true;
        }
        Integer requested = parseBoundedInt(sender, args[1], 0, max, "Thread-Zahl");
        if (requested == null) {
            return true;
        }
        runOnMainThread(sender, () -> {
            int resolved = applier.apply(requested);
            String mode = requested == 0 ? "Auto (alle Kerne)" : String.valueOf(resolved);
            sender.sendMessage(Component.text(
                label + " Threads gesetzt auf: " + mode + " (" + resolved + " Worker, gespeichert in leaf-global.yml).",
                NamedTextColor.GREEN
            ));
        });
        return true;
    }

    public static boolean handleBudgetCommand(
        CommandSender sender,
        String label,
        String[] args,
        int currentPoolThreads,
        IntConfigurer applier
    ) {
        if (args.length < 2) {
            sender.sendMessage(Component.text(
                "Usage: /leaf " + label.toLowerCase(Locale.ROOT) + " budget <0=uncapped | 1-" + currentPoolThreads + ">",
                NamedTextColor.RED
            ));
            return true;
        }
        Integer requestedBudget = parseBoundedInt(sender, args[1], 0, currentPoolThreads, "Budget-Threads");
        if (requestedBudget == null) {
            return true;
        }
        runOnMainThread(sender, () -> {
            int resolvedPool = applier.apply(requestedBudget);
            int targetPct = SlotRotatingPool.targetPercentPerThread(resolvedPool, requestedBudget);
            int activeSlots = SlotRotatingPool.resolveBudgetThreads(resolvedPool, requestedBudget);
            sender.sendMessage(Component.text(
                label + " Balancing: " + resolvedPool + " Worker-Threads, " + activeSlots
                    + " aktiv gleichzeitig (~" + targetPct + "%/Thread, gespeichert in leaf-global.yml).",
                NamedTextColor.GREEN
            ));
        });
        return true;
    }

    public static boolean handleBalanceCommand(
        CommandSender sender,
        String label,
        String[] args,
        BalanceConfigurer applier
    ) {
        int max = maxProcessors();
        if (args.length < 3) {
            sender.sendMessage(Component.text(
                "Usage: /leaf " + label.toLowerCase(Locale.ROOT) + " balance <poolThreads: 1-" + max + "> <budgetThreads: 0-" + max + "> (z.B. balance 4 2)",
                NamedTextColor.RED
            ));
            return true;
        }
        Integer pool = parseBoundedInt(sender, args[1], 1, max, "Pool-Threads");
        if (pool == null) {
            return true;
        }
        Integer budget = parseBoundedInt(sender, args[2], 0, pool, "Budget-Threads (max Pool=" + pool + ")");
        if (budget == null) {
            return true;
        }
        runOnMainThread(sender, () -> {
            int resolvedPool = applier.apply(pool, budget);
            int activeSlots = SlotRotatingPool.resolveBudgetThreads(resolvedPool, budget);
            int targetPct = SlotRotatingPool.targetPercentPerThread(resolvedPool, budget);
            sender.sendMessage(Component.text(
                label + " Balancing aktiv: " + resolvedPool + " Worker-Threads mit " + activeSlots
                    + " aktivem Budget (~" + targetPct + "% Auslastung je Thread, gespeichert in leaf-global.yml).",
                NamedTextColor.GREEN
            ));
        });
        return true;
    }

    public static String formatWorkersHeader(int poolThreads, int budgetThreads, int configThreads) {
        int resolvedBudget = SlotRotatingPool.resolveBudgetThreads(poolThreads, budgetThreads);
        if (resolvedBudget < poolThreads) {
            int pct = SlotRotatingPool.targetPercentPerThread(poolThreads, resolvedBudget);
            return String.format("%d threads (budget=%d active, ~%d%%/thread, config=%d)", poolThreads, resolvedBudget, pct, configThreads);
        }
        return String.format("%d threads (config=%d)", poolThreads, configThreads);
    }

    public static List<String> tabComplete(CommandSender sender, String[] args, int currentPoolThreads) {
        if (args.length == 1) {
            return CommandUtil.getListMatchingLast(sender, args, List.of("async", "threads", "budget", "balance"));
        }
        String first = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            if (first.equals("async")) {
                return CommandUtil.getListMatchingLast(sender, args, List.of("true", "false"));
            }
            if (first.equals("threads") || first.equals("treads") || first.equals("balance")) {
                int max = maxProcessors();
                List<String> suggestions = new ArrayList<>();
                for (int i = 1; i <= Math.min(4, max); i++) {
                    suggestions.add(String.valueOf(i));
                }
                if (max > 4) {
                    suggestions.add(String.valueOf(max));
                }
                if (!first.equals("balance")) {
                    suggestions.add("0");
                }
                return CommandUtil.getListMatchingLast(sender, args, suggestions);
            }
            if (first.equals("budget")) {
                List<String> suggestions = new ArrayList<>();
                suggestions.add("0");
                for (int i = 1; i <= Math.max(1, currentPoolThreads); i++) {
                    suggestions.add(String.valueOf(i));
                }
                return CommandUtil.getListMatchingLast(sender, args, suggestions);
            }
        }
        if (args.length == 3 && first.equals("balance")) {
            List<String> suggestions = new ArrayList<>();
            int pool = currentPoolThreads;
            try {
                pool = Math.max(1, Integer.parseInt(args[1]));
            } catch (NumberFormatException ignored) {
            }
            suggestions.add("0");
            for (int i = 1; i <= pool; i++) {
                suggestions.add(String.valueOf(i));
            }
            return CommandUtil.getListMatchingLast(sender, args, suggestions);
        }
        return Collections.emptyList();
    }

    private static @Nullable Integer parseBoundedInt(CommandSender sender, String raw, int min, int max, String field) {
        int val;
        try {
            val = Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            sender.sendMessage(Component.text("Ungueltige " + field + " '" + raw + "'. Erlaubt: " + min + "-" + max + ".", NamedTextColor.RED));
            return null;
        }
        if (val < min || val > max) {
            sender.sendMessage(Component.text(field + " muss zwischen " + min + " und " + max + " liegen.", NamedTextColor.RED));
            return null;
        }
        return val;
    }
}
