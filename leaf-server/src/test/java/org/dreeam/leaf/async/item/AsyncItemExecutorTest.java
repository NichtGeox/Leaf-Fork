package org.dreeam.leaf.async.item;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Normal
public class AsyncItemExecutorTest {

    @Test
    void tracksItemWorkerCpuUsagePercentAndHotspotMetrics() {
        AsyncItemExecutor executor = new AsyncItemExecutor(4);
        try {
            // Simulate 4 threads each busy 50ms -> 200ms total -> 400% CPU usage, 50.0 MSPT
            executor.getStats().recordTickSample(200_000_000L, 50_000_000L, 320, 12800, 14, "world: 120,64,-80 (290)");
            assertEquals(400.0, executor.getStats().usagePercent(), 0.01);
            assertEquals(400.0, executor.getStats().maxPercent(true), 0.01);
            assertEquals(50.0, executor.getStats().averageWallMspt(), 0.01);
            assertEquals(320, executor.getStats().lastDroppedEntities());
            assertEquals(12800, executor.getStats().lastTotalStackItems());
            assertEquals("world: 120,64,-80 (290)", executor.getStats().lastHotspotSummary());
            assertEquals(14L, executor.getStats().totalMergesApplied());

            executor.getStats().recordTickSample(0L, 0L, 0, 0, 0, "Keine");
            assertEquals(200.0, executor.getStats().usagePercent(), 0.01);
            assertEquals(100.0, executor.getStats().maxPercent(false), 0.01);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void solvesSpatialGridItemMergesDeterministicallyAcrossWorkers() {
        AsyncItemExecutor executor = new AsyncItemExecutor(Math.max(2, Runtime.getRuntime().availableProcessors()));
        try {
            ItemStack mossA = new ItemStack(Items.MOSS_BLOCK, 10);
            ItemStack mossB = new ItemStack(Items.MOSS_BLOCK, 12);
            ItemStack mossFar = new ItemStack(Items.MOSS_BLOCK, 5);
            ItemStack dirt = new ItemStack(Items.DIRT, 5);

            List<AsyncItemEngine.MergeCandidateInput> inputs = List.of(
                new AsyncItemEngine.MergeCandidateInput(0, 100.0, 64.0, 100.0, mossA, null, true),
                new AsyncItemEngine.MergeCandidateInput(1, 100.4, 64.0, 100.2, mossB, null, true), // within 1.0 block radius & same item
                new AsyncItemEngine.MergeCandidateInput(2, 100.5, 64.0, 100.2, dirt, null, true),  // wrong item type
                new AsyncItemEngine.MergeCandidateInput(3, 130.0, 64.0, 130.0, mossFar, null, true) // far away
            );

            int[] partners = AsyncItemEngine.solveSpatialMerges(executor, inputs, 1.25D, false, null);
            assertEquals(4, partners.length);
            // Exactly one deterministic merge direction between item 0 and 1 (higher count absorbs or index rule)
            assertTrue(partners[0] == 1 || partners[1] == 0, "Nearby compatible items must pair up");
            assertEquals(-1, partners[2], "Different item type must not merge");
            assertEquals(-1, partners[3], "Distant item must not merge");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void runtimeToggleAndThreadChangesSwapExecutorCleanly() {
        boolean prevEnabled = org.dreeam.leaf.config.modules.async.AsyncItemConfig.enabled;
        int prevThreads = org.dreeam.leaf.config.modules.async.AsyncItemConfig.threads;
        try {
            org.dreeam.leaf.config.modules.async.AsyncItemConfig.setEnabledRuntime(true);
            int applied4 = org.dreeam.leaf.config.modules.async.AsyncItemConfig.setThreadsRuntime(4);
            assertEquals(Math.min(4, Runtime.getRuntime().availableProcessors()), applied4);
            assertNotNull(org.dreeam.leaf.config.modules.async.AsyncItemConfig.getExecutor());
            assertEquals(applied4, org.dreeam.leaf.config.modules.async.AsyncItemConfig.getExecutor().parallelism());

            int applied2 = org.dreeam.leaf.config.modules.async.AsyncItemConfig.setThreadsRuntime(2);
            assertEquals(Math.min(2, Runtime.getRuntime().availableProcessors()), applied2);

            assertFalse(org.dreeam.leaf.config.modules.async.AsyncItemConfig.setEnabledRuntime(false));
            assertNull(org.dreeam.leaf.config.modules.async.AsyncItemConfig.getExecutor());

            assertTrue(org.dreeam.leaf.config.modules.async.AsyncItemConfig.setEnabledRuntime(true));
            assertNotNull(org.dreeam.leaf.config.modules.async.AsyncItemConfig.getExecutor());
            assertThrows(IllegalArgumentException.class, () -> org.dreeam.leaf.config.modules.async.AsyncItemConfig.setThreadsRuntime(-1));
        } finally {
            org.dreeam.leaf.config.modules.async.AsyncItemConfig.shutdownExecutor();
            org.dreeam.leaf.config.modules.async.AsyncItemConfig.enabled = prevEnabled;
            org.dreeam.leaf.config.modules.async.AsyncItemConfig.threads = prevThreads;
        }
    }

    @Test
    void stopsVerticalBounceOnSolidFloorAndPreservesBubbleColumnBoost() {
        // 1. Resting / falling item colliding downward onto solid floor must zero Y velocity (no endless +0.0196 bounce)
        net.minecraft.world.phys.Vec3 afterFloorCollision = AsyncItemEngine.resolvePostCollisionVelocity(
            0.0D, -0.04D, 0.0D,
            false, true, false,
            1.0F
        );
        assertEquals(0.0D, afterFloorCollision.y, 1.0E-9, "Vertical floor collision must zero Y velocity like Block.updateEntityMovementAfterFallOn");

        net.minecraft.world.phys.Vec3 finalizedResting = AsyncItemEngine.finalizeVelocityAfterEffects(
            afterFloorCollision.x, afterFloorCollision.y, afterFloorCollision.z,
            true, true, 0.98F,
            0.0D, 0.0D, 0.0D
        );
        assertEquals(0.0D, finalizedResting.y, 1.0E-9, "Final floor velocity must stay 0.0 without upward hop");

        // 2. Horizontal wall hit zeroes collided axis and applies Soul Sand speedFactor (0.4F) cleanly
        net.minecraft.world.phys.Vec3 afterWallAndSoulSand = AsyncItemEngine.resolvePostCollisionVelocity(
            0.2D, -0.1D, 0.5D,
            true, true, false,
            0.4F
        );
        assertEquals(0.0D, afterWallAndSoulSand.x, 1.0E-9);
        assertEquals(0.0D, afterWallAndSoulSand.y, 1.0E-9);
        assertEquals(0.2D, afterWallAndSoulSand.z, 1.0E-6);

        // 3. Upward BubbleColumn boost (+0.06) produced during applyEffectsFromBlocks must be preserved through finalize step
        net.minecraft.world.phys.Vec3 afterBubble = AsyncItemEngine.finalizeVelocityAfterEffects(
            0.0D, 0.06D, 0.0D,
            true, false, 0.98F,
            0.0D, 0.0D, 0.0D
        );
        assertEquals(0.06D * 0.98D, afterBubble.y, 1.0E-6, "BubbleColumn upward Y boost must not be overwritten");
    }

    @Test
    void mergesAsymmetricTickPhaseItemsWhenOnlyOneSideIsDue() {
        AsyncItemExecutor executor = new AsyncItemExecutor(2);
        try {
            // Item 0 was dropped on a different tick (due = false right now), Item 1 is due this tick (due = true).
            // Vanilla merges neighbours on initiator's tick without requiring neighbour.tickCount % interval == 0.
            ItemStack boneSmall = new ItemStack(Items.BONE, 3);
            ItemStack boneLarge = new ItemStack(Items.BONE, 12);
            ItemStack boneNeitherDueA = new ItemStack(Items.BONE, 4);
            ItemStack boneNeitherDueB = new ItemStack(Items.BONE, 5);

            List<AsyncItemEngine.MergeCandidateInput> inputs = List.of(
                new AsyncItemEngine.MergeCandidateInput(0, 10.0, 64.0, 10.0, boneLarge, null, true, false),
                new AsyncItemEngine.MergeCandidateInput(1, 10.3, 64.0, 10.2, boneSmall, null, true, true),
                new AsyncItemEngine.MergeCandidateInput(2, 50.0, 64.0, 50.0, boneNeitherDueA, null, true, false),
                new AsyncItemEngine.MergeCandidateInput(3, 50.2, 64.0, 50.1, boneNeitherDueB, null, true, false)
            );

            int[] partners = AsyncItemEngine.solveSpatialMerges(executor, inputs, 0.5D, false, null);
            assertEquals(0, partners[1], "Due item must still merge into non-due larger neighbour in the spatial grid");
            assertEquals(-1, partners[2]);
            assertEquals(-1, partners[3], "Two non-due items should wait until either hits its merge interval");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mergesHighVolumeSameSpotDropsAcrossSpigotFlagWithoutBreakingAnchor() {
        AsyncItemExecutor executor = new AsyncItemExecutor(2);
        boolean prevSpigotMerge = org.dreeam.leaf.config.modules.gameplay.UseSpigotItemMergingMech.enabled;
        try {
            org.dreeam.leaf.config.modules.gameplay.UseSpigotItemMergingMech.enabled = true;
            List<AsyncItemEngine.MergeCandidateInput> inputs = new java.util.ArrayList<>();
            for (int i = 0; i < 80; i++) {
                inputs.add(new AsyncItemEngine.MergeCandidateInput(
                    i, 10.0 + (i % 3) * 0.05, 64.0, 10.0, new ItemStack(Items.BONE, 1), null, true, (i % 2) == 0
                ));
            }
            int[] partners = AsyncItemEngine.solveSpatialMerges(executor, inputs, 3.5D, false, null);
            assertEquals(-1, partners[0], "Anchor stack #0 must stay the surviving target");
            for (int i = 1; i < 80; i++) {
                assertEquals(0, partners[i], "All compatible neighbors point deterministically to anchor #0");
            }
        } finally {
            org.dreeam.leaf.config.modules.gameplay.UseSpigotItemMergingMech.enabled = prevSpigotMerge;
            executor.shutdownNow();
        }
    }
}
