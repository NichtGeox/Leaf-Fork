package org.dreeam.leaf.async;

import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Normal
public class MinecartHopperCooldownTest {

    @Test
    void backsOffEmptyScansUpToConfiguredCooldown() {
        assertEquals(0, MinecartHopper.computeIdleCooldown(0, 4));
        assertEquals(0, MinecartHopper.computeIdleCooldown(1, 4));
        assertEquals(1, MinecartHopper.computeIdleCooldown(2, 4));
        assertEquals(2, MinecartHopper.computeIdleCooldown(3, 4));
        assertEquals(4, MinecartHopper.computeIdleCooldown(5, 4));
        assertEquals(4, MinecartHopper.computeIdleCooldown(16, 4));
    }
}
