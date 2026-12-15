package org.dreeam.leaf.command.subcommands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.dreeam.leaf.async.ChunkLoadProfiler;
import org.dreeam.leaf.command.LeafCommand;
import org.dreeam.leaf.command.PermissionedLeafSubcommand;
import org.dreeam.leaf.config.modules.opt.ChunkProfilerConfig;

import java.util.ArrayList;
import java.util.List;

public final class ChunksCommand extends PermissionedLeafSubcommand {

    public static final String LITERAL_ARGUMENT = "chunks";
    public static final String PERM = LeafCommand.BASE_PERM + "." + LITERAL_ARGUMENT;

    public ChunksCommand() {
        super(PERM, PermissionDefault.OP);
    }

    @Override
    public boolean execute(final CommandSender sender, final String subCommand, final String[] args) {
        if (!ChunkLoadProfiler.isTrackingEnabled()) {
            sender.sendMessage(Component.text("Chunk-Profiler ist deaktiviert. Aktiviere /chunkbar oder performance.chunk-profiler.enabled in leaf-global.yml.", NamedTextColor.RED));
            return true;
        }

        String worldFilter = args.length >= 1 ? args[0] : null;
        List<ChunkLoadProfiler.ChunkEntry> entries = ChunkLoadProfiler.getTopChunks(worldFilter, 5);

        sender.sendMessage(Component.text(
            worldFilter == null ? "=== Leaf Top-5 Lag-Chunks ===" : "=== Leaf Top-5 Lag-Chunks (" + worldFilter + ") ===",
            NamedTextColor.GOLD
        ));

        if (entries.isEmpty()) {
            sender.sendMessage(Component.text("Noch keine Chunk-Lastdaten erfasst.", NamedTextColor.GRAY));
            return true;
        }

        int rank = 1;
        for (ChunkLoadProfiler.ChunkEntry e : entries) {
            NamedTextColor color = e.tickImpactPercent() >= 50.0D
                ? NamedTextColor.RED
                : (e.tickImpactPercent() >= 20.0D ? NamedTextColor.YELLOW : NamedTextColor.GREEN);
            sender.sendMessage(Component.text(
                String.format(
                    "#%d %s | %.2f ms (%.1f%% Tick | %.0f%% Ges.) | Grund: %s %d%% [Ent:%d%% BE:%d%% Blk:%d%%]",
                    rank++,
                    e.formatCoords(),
                    e.avgMs(),
                    e.tickImpactPercent(),
                    e.worldSharePercent(),
                    e.dominantCause(),
                    e.dominantPercent(),
                    e.entitySharePercent(),
                    e.blockEntitySharePercent(),
                    e.blockFluidSharePercent()
                ),
                color
            ));
        }

        sender.sendMessage(Component.text("Live-Anzeige: /chunkbar | Config: performance.chunk-profiler.enabled=" + ChunkProfilerConfig.enabled, NamedTextColor.DARK_GRAY));
        return true;
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String subCommand, final String[] args) {
        if (args.length == 1) {
            List<String> names = new ArrayList<>();
            for (World w : Bukkit.getWorlds()) {
                names.add(w.getName());
            }
            return names;
        }
        return List.of();
    }
}
