package org.dreeam.leaf.command.subcommands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.xp.AsyncExperienceExecutor;
import org.dreeam.leaf.command.AsyncCommandHelper;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.async.AsyncExperienceConfig;

import java.util.List;
import java.util.Locale;

public final class XpCommand extends PermissionedLeafSubcommand {

    public static final String LITERAL_ARGUMENT = "xp";
    public static final String PERM = LeafCommand.BASE_PERM + "." + LITERAL_ARGUMENT;

    public XpCommand() {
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
                sender.sendMessage(Component.text("Usage: /leaf xp async <true|false>", NamedTextColor.RED));
                return true;
            }
            Boolean parsed = AsyncCommandHelper.parseBooleanArg(args[1]);
            if (parsed == null) {
                sender.sendMessage(Component.text("Ungueltiger Wert '" + args[1] + "'. Nutze true oder false.", NamedTextColor.RED));
                return true;
            }
            AsyncCommandHelper.runOnMainThread(sender, () -> {
                boolean active = AsyncExperienceConfig.setEnabledRuntime(parsed);
                int threads = AsyncExperienceConfig.resolveThreadCount(AsyncExperienceConfig.threads);
                sender.sendMessage(Component.text(
                    active
                        ? "Async XP-Orbs AKTIVIERT (" + threads + " Threads, gespeichert in leaf-global.yml)."
                        : "Async XP-Orbs DEAKTIVIERT (Vanilla/Main-Thread, gespeichert in leaf-global.yml).",
                    active ? NamedTextColor.GREEN : NamedTextColor.YELLOW
                ));
            });
            return true;
        }

        if (action.equals("threads") || action.equals("treads")) {
            return AsyncCommandHelper.handleThreadsCommand(sender, "Async XP-Orbs", args, AsyncExperienceConfig::setThreadsRuntime);
        }

        if (action.equals("budget")) {
            int pool = AsyncExperienceConfig.resolveThreadCount(AsyncExperienceConfig.threads);
            return AsyncCommandHelper.handleBudgetCommand(sender, "Async XP-Orbs", args, pool, AsyncExperienceConfig::setBudgetRuntime);
        }

        if (action.equals("balance")) {
            return AsyncCommandHelper.handleBalanceCommand(sender, "Async XP-Orbs", args, AsyncExperienceConfig::setBalanceRuntime);
        }

        sender.sendMessage(Component.text(
            "Usage: /leaf xp [async <true|false> | threads <1-" + AsyncCommandHelper.maxProcessors() + "|0> | budget <0|1-pool> | balance <pool> <budget>]",
            NamedTextColor.RED
        ));
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        return AsyncCommandHelper.tabComplete(sender, args, AsyncExperienceConfig.resolveThreadCount(AsyncExperienceConfig.threads));
    }

    private static void showStats(CommandSender sender) {
        AsyncExperienceExecutor executor = AsyncExperienceConfig.getExecutor();
        if (!AsyncExperienceConfig.enabled || executor == null) {
            sender.sendMessage(Component.text("Async XP-Orbs ist deaktiviert. Aktivieren: /leaf xp async true", NamedTextColor.RED));
            return;
        }

        AsyncExperienceExecutor.Stats stats = executor.getStats();
        sender.sendMessage(Component.text("=== Leaf Async XP-Orbs ===", NamedTextColor.GOLD));
        sender.sendMessage(Component.text(
            String.format(
                "Workers: %s | Threshold: %d orbs | ParallelMerge: %s",
                AsyncCommandHelper.formatWorkersHeader(executor.parallelism(), executor.budgetThreads(), AsyncExperienceConfig.threads),
                AsyncExperienceConfig.minOrbsForParallel,
                AsyncExperienceConfig.parallelMerge
            ),
            NamedTextColor.YELLOW
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Pool-Share: %s | CPU: %.1f%% / %.0f%% | MSPT: %.2f ms",
                SlotRotatingPool.formatWorkerDistribution(executor.workerBusySnapshot()),
                stats.usagePercent(),
                stats.maxPercent(true),
                stats.averageWallMspt()
            ),
            NamedTextColor.AQUA
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Totals: %d ticks (%d parallel) | %d orbs | %d merges | %d fallbacks",
                stats.totalTicks(),
                stats.totalParallelTicks(),
                stats.totalOrbsProcessed(),
                stats.totalMergesApplied(),
                stats.totalFallbacks()
            ),
            NamedTextColor.GREEN
        ));
        sender.sendMessage(Component.text(
            String.format(
                "Last parallel tick: %d orbs across %d threads (parallel: %.1f us, commit: %.1f us)",
                stats.lastTickOrbs(),
                stats.lastTickThreadsUsed(),
                stats.lastTickParallelNanos() / 1000.0D,
                stats.lastTickMergeNanos() / 1000.0D
            ),
            NamedTextColor.GRAY
        ));
    }
}
