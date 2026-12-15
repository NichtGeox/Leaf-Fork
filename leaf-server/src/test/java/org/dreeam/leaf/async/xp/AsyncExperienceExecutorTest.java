package org.dreeam.leaf.async.xp;

import org.bukkit.support.environment.Normal;
import org.dreeam.leaf.config.modules.async.AsyncExperienceConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Normal
public class AsyncExperienceExecutorTest {

    @Test
    void mergesCompatiblePhaseOffsetOrbsAndSkipsIncompatibleGroups() {
        List<AsyncExperienceEngine.OrbMergeCandidate> candidates = List.of(
            // #0: due orb, entityId=40, value=7
            new AsyncExperienceEngine.OrbMergeCandidate(0, 40, 7, 1, 0.0, 64.0, 0.0, 0.5, 64.5, 0.5, true),
            // #1: non-due orb in range, entityId=80 (80-40 % 40 == 0), same value -> merges into #0!
            new AsyncExperienceEngine.OrbMergeCandidate(1, 80, 7, 1, 0.2, 64.0, 0.2, 0.7, 64.5, 0.7, false),
            // #2: non-due orb with wrong group id (entityId=41), must NOT merge
            new AsyncExperienceEngine.OrbMergeCandidate(2, 41, 7, 1, 0.1, 64.0, 0.1, 0.6, 64.5, 0.6, false)
        );

        int[] partners = AsyncExperienceEngine.solveSpatialOrbMerges(candidates, 3, 40);
        assertEquals(1, partners[0]);
        assertEquals(-1, partners[1]);
        assertEquals(-1, partners[2]);
    }

    @Test
    void togglesRuntimeConfigAndAggregatesExecutorStats() {
        boolean prev = AsyncExperienceConfig.enabled;
        int prevThreads = AsyncExperienceConfig.threads;
        try {
            assertTrue(AsyncExperienceConfig.setEnabledRuntime(true));
            int applied = AsyncExperienceConfig.setBalanceRuntime(2, 1);
            assertEquals(Math.min(2, Runtime.getRuntime().availableProcessors()), applied);
            AsyncExperienceExecutor exec = AsyncExperienceConfig.getExecutor();
            assertNotNull(exec);

            exec.getStats().recordTick(100, true, 50_000_000L, 25_000_000L, 30, 12, 2, 20_000_000L, 5_000_000L, 0);
            exec.getStats().recordTick(101, true, 0L, 0L, 0, 0, 0, 0L, 0L, 0);
            assertEquals(100.0D, exec.getStats().usagePercent(), 0.01D);
            assertEquals(30L, exec.getStats().totalOrbsProcessed());
            assertEquals(12L, exec.getStats().totalMergesApplied());

            assertFalse(AsyncExperienceConfig.setEnabledRuntime(false));
            assertNull(AsyncExperienceConfig.getExecutor());
        } finally {
            AsyncExperienceConfig.shutdownExecutor();
            AsyncExperienceConfig.enabled = prev;
            AsyncExperienceConfig.threads = prevThreads;
        }
    }
}
