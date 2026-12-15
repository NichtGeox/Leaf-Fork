package org.dreeam.leaf.async.redstone;

import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.DaylightDetectorBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.GlazedTerracottaBlock;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TargetBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;

/**
 * Classifies blocks whose scheduled ticks and neighbor updates only perform local signal/state
 * propagation using thread-safe event/chunk hooks inside isolated redstone islands.
 * Blocks that mutate entities, inventories, pistons, doors, or custom Bukkit events defer
 * deterministically to the main-thread merge phase.
 */
public final class RedstoneBlockClassifier {

    private RedstoneBlockClassifier() {
    }

    public static boolean isParallelSafeRedstoneBlock(Block block) {
        return block instanceof RedStoneWireBlock
            || (block instanceof DiodeBlock && !(block instanceof ComparatorBlock))
            || block instanceof RedstoneTorchBlock
            || block instanceof ObserverBlock
            || block instanceof RedstoneLampBlock
            || block instanceof CopperBulbBlock
            || block instanceof DaylightDetectorBlock
            || block instanceof TargetBlock
            || block instanceof PoweredRailBlock;
    }

    /**
     * Returns true for redstone circuit blocks tracked for hotspot diagnostics (including
     * comparators, pistons, and dispensers that run or defer on the main tick thread).
     */
    public static boolean isRedstoneHotspotBlock(Block block) {
        return isParallelSafeRedstoneBlock(block)
            || block instanceof ComparatorBlock
            || block instanceof PistonBaseBlock
            || block instanceof MovingPistonBlock
            || block instanceof DispenserBlock;
    }

    public static boolean hasConstantCollisionShape(Block block) {
        return block instanceof RedStoneWireBlock
            || block instanceof DiodeBlock
            || block instanceof RedstoneTorchBlock
            || block instanceof ObserverBlock
            || block instanceof RedstoneLampBlock
            || block instanceof CopperBulbBlock
            || block instanceof DaylightDetectorBlock
            || block instanceof TargetBlock;
    }

    public static boolean isNeighborUpdateSafe(Block block) {
        return block.getClass() == Block.class
            || isParallelSafeRedstoneBlock(block)
            || block instanceof AirBlock
            || block instanceof TransparentBlock
            || block instanceof HalfTransparentBlock
            || block instanceof RotatedPillarBlock
            || block instanceof SlabBlock
            || block instanceof StairBlock
            || block instanceof WallBlock
            || block instanceof FenceBlock
            || block instanceof GlazedTerracottaBlock
            || block instanceof IronBarsBlock;
    }
}
