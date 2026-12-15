package org.purpurmc.purpur.task;

import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Normal
public class CpuBarTaskTest {

    @Test
    void computesMultiThreadPercentUpToTwelveHundredPercentAndSplitsMainFromWorker() {
        // 1 second wall window, 6 threads worth of process CPU time (600%), 0.5 thread on main (50%)
        CpuBarTask.CpuSample sample = CpuBarTask.computeSample(
            10_000_000_000L,
            16_000_000_000L,
            2_000_000_000L,
            2_500_000_000L,
            1_000_000_000L,
            0.52D,
            12
        );

        assertEquals(12, sample.maxThreads());
        assertEquals(1200.0D, sample.maxPercent(), 0.01D);
        assertEquals(600.0D, sample.processPercent(), 0.01D);
        assertEquals(50.0D, sample.mainPercent(), 0.01D);
        assertEquals(550.0D, sample.workerPercent(), 0.01D);
        assertEquals(50.0D, sample.freePercent(), 0.01D);
        assertEquals(52.0D, sample.systemPercent(), 0.01D);
        assertEquals(0.5D, sample.loadRatio(), 0.001D);
    }

    @Test
    void clampsOverflowAndHandlesNegativePlatformCountersGracefully() {
        CpuBarTask.CpuSample clamped = CpuBarTask.computeSample(
            0L,
            20_000_000_000L,
            0L,
            2_000_000_000L,
            1_000_000_000L,
            -1.0D,
            12
        );

        assertEquals(1200.0D, clamped.processPercent(), 0.01D);
        assertEquals(100.0D, clamped.mainPercent(), 0.01D);
        assertEquals(1100.0D, clamped.workerPercent(), 0.01D);
        assertEquals(0.0D, clamped.freePercent(), 0.01D);
        assertEquals(0.0D, clamped.systemPercent(), 0.01D);
        assertEquals(1.0D, clamped.loadRatio(), 0.001D);

        CpuBarTask.CpuSample initial = CpuBarTask.computeSample(-1L, 100L, -1L, 50L, 0L, 0.25D, 12);
        assertEquals(0.0D, initial.processPercent(), 0.01D);
        assertEquals(100.0D, initial.freePercent(), 0.01D);
        assertEquals(25.0D, initial.systemPercent(), 0.01D);
    }
}
