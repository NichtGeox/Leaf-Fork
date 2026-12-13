package org.dreeam.leaf.command.subcommands;

import io.papermc.paper.command.CommandUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.MinecraftServer;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.redstone.AsyncRedstoneExecutor;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig;

import java.util.ArrayList;
import java.util.Collections;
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
            Boolean parsed = parseBooleanArg(args[1]);
            if (parsed == null) {
                sender.sendMessage(Component.text("Ungueltiger Wert '" + args[1] + "'. Nutze true oder false.", NamedTextColor.RED));
                return true;
            }
            runOnMainThread(sender, () -> {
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
            int max = Math.max(1, Runtime.getRuntime().availableProcessors());
            if (args.length < 2) {
                sender.sendMessage(Component.text("Usage: /leaf redstone threads <1-" + max + " | 0=auto>", NamedTextColor.RED));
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
                sender.sendMessage(Component.text("Thread-Zahl muss zwischen 0 (Auto) und " + max + " liegen (z.B. 1-4).", NamedTextColor.RED));
                return true;
            }
            runOnMainThread(sender, () -> {
                int resolved = AsyncRedstoneConfig.setThreadsRuntime(requested);
                String mode = requested == 0 ? "Auto (alle Kerne)" : String.valueOf(resolved);
                sender.sendMessage(Component.text(
                    "Async Redstone Threads gesetzt auf: " + mode + " (" + resolved + " aktive Worker, gespeichert in leaf-global.yml).",
                    NamedTextColor.GREEN
                ));
            });
            return true;
        }

        sender.sendMessage(Component.text(
            "Usage: /leaf redstone [async <true|false> | threads <1-" + Runtime.getRuntime().availableProcessors() + "|0>]",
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
                "Workers: %d threads (config=%d) | Halo: %d chunk(s) | Threshold: %d updates | AlternateCurrent Default: %s",
                executor.parallelism(),
                AsyncRedstoneConfig.threads,
                AsyncRedstoneConfig.writeHaloChunks,
                AsyncRedstoneConfig.minUpdatesForParallel,
                AsyncRedstoneConfig.defaultAlternateCurrent
            ),
            NamedTextColor.GREEN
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
            "Befehle: /leaf redstone async <true|false> | /leaf redstone threads <1-" + Runtime.getRuntime().availableProcessors() + "|0>",
            NamedTextColor.GRAY
        ));
    }

    private static Boolean parseBooleanArg(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "true", "on", "1", "an", "yes" -> Boolean.TRUE;
            case "false", "off", "0", "aus", "no" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static void runOnMainThread(CommandSender sender, Runnable action) {
        if (sender.getServer() instanceof CraftServer craftServer) {
            MinecraftServer mc = craftServer.getServer();
            if (!mc.isSameThread()) {
                mc.execute(action);
                return;
            }
        }
        action.run();
    }
}
