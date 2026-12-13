package org.dreeam.leaf.command.subcommands;

import io.papermc.paper.command.CommandUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.MinecraftServer;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.item.AsyncItemExecutor;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.async.AsyncItemConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class ItemsCommand extends PermissionedLeafSubcommand {

    public static final String LITERAL_ARGUMENT = "items";
    public static final String PERM = LeafCommand.BASE_PERM + "." + LITERAL_ARGUMENT;

    public ItemsCommand() {
        super(PERM, PermissionDefault.OP);
    }

    @Override
    public boolean execute(final CommandSender sender, final String subCommand, final String[] args) {
        if (args.length == 0) {
            showStats(sender);
            return true;
        }

        String action = args[0].toLowerCase(Locale.ROOT);
        if (action.equals("async")) {
            if (args.length < 2) {
                sender.sendMessage(Component.text("Usage: /leaf items async <true|false>", NamedTextColor.RED));
                return true;
            }
            Boolean parsed = parseBooleanArg(args[1]);
            if (parsed == null) {
                sender.sendMessage(Component.text("Ungueltiger Wert '" + args[1] + "'. Nutze true oder false.", NamedTextColor.RED));
                return true;
            }
            runOnMainThread(sender, () -> {
                boolean active = AsyncItemConfig.setEnabledRuntime(parsed);
                int threads = AsyncItemConfig.resolveThreadCount(AsyncItemConfig.threads);
                sender.sendMessage(Component.text(
                    active
                        ? "Async Items AKTIVIERT (" + threads + " Threads, gespeichert in leaf-global.yml)."
                        : "Async Items DEAKTIVIERT (Vanilla/Main-Thread, gespeichert in leaf-global.yml).",
                    active ? NamedTextColor.GREEN : NamedTextColor.YELLOW
                ));
            });
            return true;
        }

        if (action.equals("threads") || action.equals("treads")) {
            int max = Math.max(1, Runtime.getRuntime().availableProcessors());
            if (args.length < 2) {
                sender.sendMessage(Component.text("Usage: /leaf items threads <1-" + max + " | 0=auto>", NamedTextColor.RED));
                return true;
            }
            int requested;
            try {
                requested = Integer.parseInt(args[1]);
            } catch (NumberFormatException ex) {
                sender.sendMessage(Component.text("Ungueltige Thread-Zahl '" + args[1] + "'. Erlaubt: 1-" + max + " (oder 0 = Auto).", NamedTextColor.RED));
                return true;
            }
            if (requested < 0 || requested > max) {
                sender.sendMessage(Component.text("Thread-Zahl muss zwischen 0 (Auto) und " + max + " liegen.", NamedTextColor.RED));
                return true;
            }
            runOnMainThread(sender, () -> {
                int resolved = AsyncItemConfig.setThreadsRuntime(requested);
                String mode = requested == 0 ? "Auto (alle Kerne)" : String.valueOf(resolved);
                sender.sendMessage(Component.text(
                    "Async Items Threads gesetzt auf: " + mode + " (" + resolved + " aktive Worker, gespeichert in leaf-global.yml).",
                    NamedTextColor.GREEN
                ));
            });
            return true;
        }

        sender.sendMessage(Component.text(
            "Usage: /leaf items [async <true|false> | threads <1-" + Runtime.getRuntime().availableProcessors() + "|0>]",
            NamedTextColor.RED
        ));
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        if (args.length == 1) {
            return CommandUtil.getListMatchingLast(sender, args, List.of("async", "threads"));
        }
        if (args.length == 2) {
            String first = args[0].toLowerCase(Locale.ROOT);
            if (first.equals("async")) {
                return CommandUtil.getListMatchingLast(sender, args, List.of("true", "false"));
            }
            if (first.equals("threads") || first.equals("treads")) {
                int max = Math.max(1, Runtime.getRuntime().availableProcessors());
                List<String> suggestions = new ArrayList<>();
                for (int i = 1; i <= Math.min(4, max); i++) {
                    suggestions.add(String.valueOf(i));
                }
                if (max > 4) {
                    suggestions.add(String.valueOf(max));
                }
                suggestions.add("0");
                return CommandUtil.getListMatchingLast(sender, args, suggestions);
            }
        }
        return Collections.emptyList();
    }

    private static void showStats(CommandSender sender) {
        AsyncItemExecutor executor = AsyncItemConfig.getExecutor();
        if (!AsyncItemConfig.enabled || executor == null) {
            AsyncItemExecutor.Stats seq = AsyncItemExecutor.getSequentialFallbackStats();
            sender.sendMessage(Component.text("Async Items ist deaktiviert. Aktivieren: /leaf items async true", NamedTextColor.RED));
            sender.sendMessage(Component.text(
                String.format("Gedroppt: %d (%d Stk) | Wo: %s", seq.lastDroppedEntities(), seq.lastTotalStackItems(), seq.lastHotspotSummary()),
                NamedTextColor.GRAY
            ));
            return;
        }

        AsyncItemExecutor.Stats stats = executor.getStats();
        double parallelUs = stats.lastTickParallelNanos() / 1000.0;
        double commitUs = stats.lastTickMergeNanos() / 1000.0;

        sender.sendMessage(Component.text("=== Leaf Async Items ===", NamedTextColor.GOLD));
        sender.sendMessage(Component.text(
            String.format(
                "Workers: %d threads (config=%d) | Threshold: %d items | ParallelMerge: %s",
                executor.parallelism(),
                AsyncItemConfig.threads,
                AsyncItemConfig.minItemsForParallel,
                AsyncItemConfig.parallelMerge
            ),
            NamedTextColor.YELLOW
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Gedroppt: %d Entities (%d Stk) | Hotspot: %s | CPU: %.1f%% / %.0f%%",
                stats.lastDroppedEntities(),
                stats.lastTotalStackItems(),
                stats.lastHotspotSummary(),
                stats.usagePercent(),
                stats.maxPercent(true)
            ),
            NamedTextColor.AQUA
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Totals: %d ticks (%d parallel) | %d items | %d merges | %d fallbacks",
                stats.totalTicks(),
                stats.totalParallelTicks(),
                stats.totalItemsProcessed(),
                stats.totalMergesApplied(),
                stats.totalFallbacks()
            ),
            NamedTextColor.GREEN
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Last parallel tick: %d items across %d active threads (parallel: %.1f us, commit: %.1f us)",
                stats.lastTickItems(),
                stats.lastTickThreadsUsed(),
                parallelUs,
                commitUs
            ),
            NamedTextColor.GRAY
        ));
        sender.sendMessage(Component.text(
            "Befehle: /leaf items async <true|false> | /leaf items threads <1-" + Math.max(1, Runtime.getRuntime().availableProcessors()) + "|0> | /itembar",
            NamedTextColor.DARK_GRAY
        ));
    }

    private static @org.jspecify.annotations.Nullable Boolean parseBooleanArg(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "true", "on", "1", "an", "ein" -> Boolean.TRUE;
            case "false", "off", "0", "aus" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static void runOnMainThread(CommandSender sender, Runnable task) {
        if (BukkitHelper.isPrimaryThread()) {
            task.run();
        } else {
            MinecraftServer server = ((CraftServer) sender.getServer()).getServer();
            server.scheduleOnMain(task);
        }
    }

    private static final class BukkitHelper {
        static boolean isPrimaryThread() {
            return org.bukkit.Bukkit.isPrimaryThread();
        }
    }
}
