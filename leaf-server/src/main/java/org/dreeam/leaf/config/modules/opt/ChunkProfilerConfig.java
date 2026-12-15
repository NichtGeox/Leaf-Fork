package org.dreeam.leaf.config.modules.opt;

import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;

public class ChunkProfilerConfig extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.PERF.getBaseKeyName() + ".chunk-profiler";
    }

    public static boolean enabled = true;

    @Override
    public void onLoaded() {
        enabled = config.getBoolean(
            getBasePath() + ".enabled",
            enabled,
            "Tracks per-chunk entity, block-entity, and block/redstone tick load for /chunkbar and /leaf chunks."
        );
    }
}
