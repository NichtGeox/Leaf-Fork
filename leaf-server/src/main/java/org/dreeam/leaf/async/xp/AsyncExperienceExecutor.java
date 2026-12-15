package org.dreeam.leaf.async.xp;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.dreeam.leaf.async.SlotRotatingPool;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Balanced worker executor and rolling statistics tracker for async ExperienceOrb physics and merging.
 */
public final class AsyncExperienceExecutor {

    private static final Logger LOGGER = LogManager.getLogger("Leaf-AsyncXP");

    public static final class Stats {
        private static final int WINDOW_SIZE = 20;
        private static final double TICK_BUDGET_NANOS = 50_000_000.0D;

        private final int parallelism;
        private final int budgetThreads;
        private final AtomicLong totalTicks = new AtomicLong();
        private final AtomicLong totalParallelTicks = new AtomicLong();
        private final AtomicLong totalOrbsProcessed = new AtomicLong();
        private final AtomicLong totalMergesApplied = new AtomicLong();
        private final AtomicLong totalFallbacks = new AtomicLong();

        private volatile int lastTickOrbs;
        private volatile int lastTickThreadsUsed;
        private volatile long lastTickParallelNanos;
        private volatile long lastTickMergeNanos;

        private final long[] workerBusyWindow = new long[WINDOW_SIZE];
        private final long[] wallWindow = new long[WINDOW_SIZE];
        private int windowIndex = 0;
        private int windowCount = 0;
        private long sumWorkerBusyNanos = 0L;
        private long sumWallNanos = 0L;

        private int currentAggregateTick = Integer.MIN_VALUE;
        private long pendingWorkerBusyNanos = 0L;
        private long pendingWallNanos = 0L;

        public Stats(int parallelism, int budgetThreads) {
            this.parallelism = Math.max(1, parallelism);
            this.budgetThreads = SlotRotatingPool.resolveBudgetThreads(this.parallelism, budgetThreads);
        }

        public synchronized void recordTick(
            int serverTick,
            boolean parallel,
            long workerBusyNanos,
            long wallNanos,
            int orbsProcessed,
            int mergesApplied,
            int threadsUsed,
            long parallelNanos,
            long mergeNanos,
            int fallbacks
        ) {
            this.totalTicks.incrementAndGet();
            if (parallel) {
                this.totalParallelTicks.incrementAndGet();
            }
            this.totalOrbsProcessed.addAndGet(orbsProcessed);
            this.totalMergesApplied.addAndGet(mergesApplied);
            this.totalFallbacks.addAndGet(fallbacks);
            this.lastTickOrbs = orbsProcessed;
            this.lastTickThreadsUsed = threadsUsed;
            this.lastTickParallelNanos = parallelNanos;
            this.lastTickMergeNanos = mergeNanos;

            if (this.currentAggregateTick != serverTick) {
                if (this.currentAggregateTick != Integer.MIN_VALUE) {
                    pushSample(this.pendingWorkerBusyNanos, this.pendingWallNanos);
                }
                this.currentAggregateTick = serverTick;
                this.pendingWorkerBusyNanos = workerBusyNanos;
                this.pendingWallNanos = wallNanos;
            } else {
                this.pendingWorkerBusyNanos += workerBusyNanos;
                this.pendingWallNanos += wallNanos;
            }
        }

        private void pushSample(long workerBusyNanos, long wallNanos) {
            if (this.windowCount == WINDOW_SIZE) {
                this.sumWorkerBusyNanos -= this.workerBusyWindow[this.windowIndex];
                this.sumWallNanos -= this.wallWindow[this.windowIndex];
            } else {
                this.windowCount++;
            }
            this.workerBusyWindow[this.windowIndex] = workerBusyNanos;
            this.wallWindow[this.windowIndex] = wallNanos;
            this.sumWorkerBusyNanos += workerBusyNanos;
            this.sumWallNanos += wallNanos;
            this.windowIndex = (this.windowIndex + 1) % WINDOW_SIZE;
        }

        public synchronized double averageWorkerBusyNanos() {
            return this.windowCount == 0 ? 0.0D : (double) this.sumWorkerBusyNanos / this.windowCount;
        }

        public synchronized double averageWallMspt() {
            return this.windowCount == 0 ? 0.0D : ((double) this.sumWallNanos / this.windowCount) * 1.0E-6D;
        }

        public double usagePercent() {
            return (averageWorkerBusyNanos() / TICK_BUDGET_NANOS) * 100.0D;
        }

        public double maxPercent(boolean asyncEnabled) {
            return (asyncEnabled ? this.budgetThreads : 1) * 100.0D;
        }

        public long totalTicks() { return this.totalTicks.get(); }
        public long totalParallelTicks() { return this.totalParallelTicks.get(); }
        public long totalOrbsProcessed() { return this.totalOrbsProcessed.get(); }
        public long totalMergesApplied() { return this.totalMergesApplied.get(); }
        public long totalFallbacks() { return this.totalFallbacks.get(); }
        public int lastTickOrbs() { return this.lastTickOrbs; }
        public int lastTickThreadsUsed() { return this.lastTickThreadsUsed; }
        public long lastTickParallelNanos() { return this.lastTickParallelNanos; }
        public long lastTickMergeNanos() { return this.lastTickMergeNanos; }
    }

    private final int parallelism;
    private final int budgetThreads;
    private final SlotRotatingPool pool;
    private final Stats stats;

    public AsyncExperienceExecutor(int threads, int budgetThreads) {
        this.parallelism = Math.max(1, threads);
        this.budgetThreads = SlotRotatingPool.resolveBudgetThreads(this.parallelism, budgetThreads);
        this.stats = new Stats(this.parallelism, this.budgetThreads);
        this.pool = new SlotRotatingPool(this.parallelism, this.budgetThreads, "Leaf Async XP Thread - #", LOGGER);
    }

    public int parallelism() { return this.parallelism; }
    public int budgetThreads() { return this.budgetThreads; }
    public SlotRotatingPool pool() { return this.pool; }
    public Stats getStats() { return this.stats; }
    public long[] workerBusySnapshot() { return this.pool.workerBusySnapshot(); }

    public void shutdown() {
        this.pool.shutdown();
    }
}
