package org.dreeam.leaf.command.subcommands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.item.AsyncItemExecutor;
import org.dreeam.leaf.command.AsyncCommandHelper;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.async.AsyncItemConfig;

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
            Boolean parsed = AsyncCommandHelper.parseBooleanArg(args[1]);
            if (parsed == null) {
                sender.sendMessage(Component.text("Ungueltiger Wert '" + args[1] + "'. Nutze true oder false.", NamedTextColor.RED));
                return true;
            }
            AsyncCommandHelper.runOnMainThread(sender, () -> {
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
            return AsyncCommandHelper.handleThreadsCommand(sender, "Async Items", args, AsyncItemConfig::setThreadsRuntime);
        }

        if (action.equals("budget")) {
            int pool = AsyncItemConfig.resolveThreadCount(AsyncItemConfig.threads);
            return AsyncCommandHelper.handleBudgetCommand(sender, "Async Items", args, pool, AsyncItemConfig::setBudgetRuntime);
        }

        if (action.equals("balance")) {
            return AsyncCommandHelper.handleBalanceCommand(sender, "Async Items", args, AsyncItemConfig::setBalanceRuntime);
        }

        sender.sendMessage(Component.text(
            "Usage: /leaf items [async <true|false> | threads <1-" + AsyncCommandHelper.maxProcessors() + "|0> | budget <0|1-pool> | balance <pool> <budget>]",
            NamedTextColor.RED
        ));
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        return AsyncCommandHelper.tabComplete(sender, args, AsyncItemConfig.resolveThreadCount(AsyncItemConfig.threads));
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
                "Workers: %s | Threshold: %d items | ParallelMerge: %s",
                AsyncCommandHelper.formatWorkersHeader(executor.parallelism(), executor.budgetThreads(), AsyncItemConfig.threads),
                AsyncItemConfig.minItemsForParallel,
                AsyncItemConfig.parallelMerge
            ),
            NamedTextColor.YELLOW
        ));
        sender.sendMessage(Component.text(
            "Pool-Share: " + SlotRotatingPool.formatWorkerDistribution(executor.workerBusySnapshot()),
            NamedTextColor.AQUA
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
            "Befehle: /leaf items async <true|false> | threads <1-" + AsyncCommandHelper.maxProcessors() + "|0> | balance <pool> <budget> | /itembar",
            NamedTextColor.DARK_GRAY
        ));
    }
}
