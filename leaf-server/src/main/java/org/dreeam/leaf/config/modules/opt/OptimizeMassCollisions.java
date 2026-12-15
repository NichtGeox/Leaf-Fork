package org.dreeam.leaf.config.modules.opt;

import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;

public class OptimizeMassCollisions extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.PERF.getBaseKeyName() + ".optimize-mass-collisions";
    }

    public static boolean enabled = false;
    public static int crowdedThreshold = 6;
    public static int crowdedInterval = 2;

    @Override
    public void onLoaded() {
        enabled = config.getBoolean(
            getBasePath() + ".enabled",
            enabled,
            "Skips redundant push entity queries once collision caps are saturated and throttles crowded farm animals."
        );
        crowdedThreshold = Math.max(2, config.getInt(
            getBasePath() + ".crowded-threshold",
            crowdedThreshold,
            "Minimum adjacent pushable entities before a calm farm animal throttles push checks."
        ));
        crowdedInterval = Math.max(1, config.getInt(
            getBasePath() + ".crowded-interval",
            crowdedInterval,
            "Tick interval for push queries when a farm animal is in a crowded group."
        ));
    }
}
