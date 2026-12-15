package org.dreeam.leaf.command.subcommands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.redstone.AsyncRedstoneExecutor;
import org.dreeam.leaf.command.AsyncCommandHelper;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig;

import java.util.List;
import java.util.Locale;

public final class RedstoneCommand extends PermissionedLeafSubcommand {

    public static final String LITERAL_ARGUMENT = "redstone";
    public static final String PERM = LeafCommand.BASE_PERM + "." + LITERAL_ARGUMENT;

    public RedstoneCommand() {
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
                sender.sendMessage(Component.text("Usage: /leaf redstone async <true|false>", NamedTextColor.RED));
                return true;
            }
            Boolean parsed = AsyncCommandHelper.parseBooleanArg(args[1]);
            if (parsed == null) {
                sender.sendMessage(Component.text("Ungueltiger Wert '" + args[1] + "'. Nutze true oder false.", NamedTextColor.RED));
                return true;
            }
            AsyncCommandHelper.runOnMainThread(sender, () -> {
                boolean active = AsyncRedstoneConfig.setEnabledRuntime(parsed);
                int threads = AsyncRedstoneConfig.resolveThreadCount(AsyncRedstoneConfig.threads);
                sender.sendMessage(Component.text(
                    active
                        ? "Async Redstone AKTIVIERT (" + threads + " Threads, gespeichert in leaf-global.yml)."
                        : "Async Redstone DEAKTIVIERT (Vanilla/Main-Thread, gespeichert in leaf-global.yml).",
                    active ? NamedTextColor.GREEN : NamedTextColor.YELLOW
                ));
            });
            return true;
        }

        if (action.equals("threads") || action.equals("treads")) {
            return AsyncCommandHelper.handleThreadsCommand(sender, "Async Redstone", args, AsyncRedstoneConfig::setThreadsRuntime);
        }

        if (action.equals("budget")) {
            int pool = AsyncRedstoneConfig.resolveThreadCount(AsyncRedstoneConfig.threads);
            return AsyncCommandHelper.handleBudgetCommand(sender, "Async Redstone", args, pool, AsyncRedstoneConfig::setBudgetRuntime);
        }

        if (action.equals("balance")) {
            return AsyncCommandHelper.handleBalanceCommand(sender, "Async Redstone", args, AsyncRedstoneConfig::setBalanceRuntime);
        }

        sender.sendMessage(Component.text(
            "Usage: /leaf redstone [async <true|false> | threads <1-" + AsyncCommandHelper.maxProcessors() + "|0> | budget <0|1-pool> | balance <pool> <budget>]",
            NamedTextColor.RED
        ));
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        return AsyncCommandHelper.tabComplete(sender, args, AsyncRedstoneConfig.resolveThreadCount(AsyncRedstoneConfig.threads));
    }

    private static void showStats(CommandSender sender) {
        AsyncRedstoneExecutor executor = AsyncRedstoneConfig.getExecutor();
        if (!AsyncRedstoneConfig.enabled || executor == null) {
            sender.sendMessage(Component.text("Async Redstone ist deaktiviert. Aktivieren: /leaf redstone async true", NamedTextColor.RED));
            return;
        }

        AsyncRedstoneExecutor.Stats stats = executor.getStats();
        double parallelUs = stats.lastTickParallelNanos() / 1000.0;
        double mergeUs = stats.lastTickMergeNanos() / 1000.0;

        sender.sendMessage(Component.text("=== Leaf Async Redstone ===", NamedTextColor.GOLD));
        sender.sendMessage(Component.text(
            String.format(
                "Workers: %s | Halo: %d chunk(s) | Threshold: %d updates | AlternateCurrent Default: %s",
                AsyncCommandHelper.formatWorkersHeader(executor.parallelism(), executor.budgetThreads(), AsyncRedstoneConfig.threads),
                AsyncRedstoneConfig.writeHaloChunks,
                AsyncRedstoneConfig.minUpdatesForParallel,
                AsyncRedstoneConfig.defaultAlternateCurrent
            ),
            NamedTextColor.GREEN
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Pool-Share: %s | Hotspot: %s",
                SlotRotatingPool.formatWorkerDistribution(executor.workerBusySnapshot()),
                stats.lastHotspotSummary()
            ),
            NamedTextColor.AQUA
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Totals: %d ticks (%d parallel) | %d islands | %d updates | %d boundary defers | %d fallbacks",
                stats.totalTicks(),
                stats.totalParallelTicks(),
                stats.totalIslandsExecuted(),
                stats.totalUpdatesProcessed(),
                stats.totalBoundaryDefers(),
                stats.totalFallbacks()
            ),
            NamedTextColor.AQUA
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Last parallel tick: %d islands across %d active threads (parallel: %.1f us, merge: %.1f us)",
                stats.lastTickIslands(),
                stats.lastTickThreadsUsed(),
                parallelUs,
                mergeUs
            ),
            NamedTextColor.YELLOW
        ));
        sender.sendMessage(Component.text(
            "Befehle: /leaf redstone async <true|false> | threads <1-" + AsyncCommandHelper.maxProcessors() + "|0> | balance <pool> <budget> | /redstonebar",
            NamedTextColor.GRAY
        ));
    }
}
