package org.dreeam.leaf.config.modules.opt;

import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;

public class OptimizeMinecartHopper extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.PERF.getBaseKeyName() + ".optimize-hopper-minecarts";
    }

    public static boolean enabled = false;
    public static int idleCooldownTicks = 4;

    @Override
    public void onLoaded() {
        enabled = config.getBoolean(
            getBasePath() + ".enabled",
            enabled,
            "Skips redundant item/container suck-in scans on full or idle hopper minecarts."
        );
        idleCooldownTicks = Math.max(1, config.getInt(
            getBasePath() + ".idle-cooldown-ticks",
            idleCooldownTicks,
            "Maximum tick interval between empty suck-in checks when a stationary hopper minecart finds no items."
        ));
    }
}
