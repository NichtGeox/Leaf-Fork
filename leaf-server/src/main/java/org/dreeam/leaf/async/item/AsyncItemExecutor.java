package org.dreeam.leaf.async.item;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Balanced ForkJoinPool executor and rolling telemetry tracker for async dropped ItemEntity processing.
 */
public final class AsyncItemExecutor {

    private static final Logger LOGGER = LogManager.getLogger("Leaf-AsyncItems");

    public record WorldSnapshot(int entities, int totalStackItems, int hotspotCount, String hotspotText) {
    }

    public static final class Stats {
        private static final int WINDOW_SIZE = 20;
        private static final double TICK_BUDGET_NANOS = 50_000_000.0D;

        private final int parallelism;
        private final AtomicLong totalTicks = new AtomicLong();
        private final AtomicLong totalParallelTicks = new AtomicLong();
        private final AtomicLong totalItemsProcessed = new AtomicLong();
        private final AtomicLong totalMergesApplied = new AtomicLong();
        private final AtomicLong totalFallbacks = new AtomicLong();
        private volatile int lastTickItems;
        private volatile int lastTickThreadsUsed;
        private volatile long lastTickParallelNanos;
        private volatile long lastTickMergeNanos;

        private volatile int lastDroppedEntities;
        private volatile int lastTotalStackItems;
        private volatile String lastHotspotSummary = "Keine";

        private final long[] workerBusyWindow = new long[WINDOW_SIZE];
        private final long[] wallWindow = new long[WINDOW_SIZE];
        private int windowIndex = 0;
        private int windowCount = 0;
        private long sumWorkerBusyNanos = 0L;
        private long sumWallNanos = 0L;

        private final Map<String, WorldSnapshot> worldSnapshots = new ConcurrentHashMap<>();
        private int currentAggregateTick = Integer.MIN_VALUE;
        private long pendingWorkerBusyNanos = 0L;
        private long pendingWallNanos = 0L;

        public Stats(int parallelism) {
            this.parallelism = Math.max(1, parallelism);
        }

        public synchronized void recordTickSample(
            long workerBusyNanos,
            long wallNanos,
            int droppedEntities,
            int totalStackItems,
            int mergesApplied,
            String hotspotSummary
        ) {
            pushSample(workerBusyNanos, wallNanos);
            this.lastDroppedEntities = droppedEntities;
            this.lastTotalStackItems = totalStackItems;
            this.lastHotspotSummary = hotspotSummary != null ? hotspotSummary : "Keine";
            this.totalMergesApplied.addAndGet(mergesApplied);
        }

        public synchronized void recordWorldTick(
            int serverTick,
            String worldName,
            boolean parallel,
            long workerBusyNanos,
            long wallNanos,
            int processedItems,
            int mergesApplied,
            int threadsUsed,
            long parallelNanos,
            long mergeNanos,
            int fallbacks,
            WorldSnapshot snapshot
        ) {
            this.worldSnapshots.put(worldName, snapshot);
            recomputeGlobalSnapshot();

            this.totalTicks.incrementAndGet();
            if (parallel) {
                this.totalParallelTicks.incrementAndGet();
                this.lastTickItems = processedItems;
                this.lastTickThreadsUsed = threadsUsed;
                this.lastTickParallelNanos = parallelNanos;
                this.lastTickMergeNanos = mergeNanos;
            }
            this.totalItemsProcessed.addAndGet(processedItems);
            this.totalMergesApplied.addAndGet(mergesApplied);
            this.totalFallbacks.addAndGet(fallbacks);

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

        public synchronized void addSequentialNanos(int serverTick, long nanos) {
            if (nanos <= 0L) {
                return;
            }
            if (this.currentAggregateTick != serverTick) {
                if (this.currentAggregateTick != Integer.MIN_VALUE) {
                    pushSample(this.pendingWorkerBusyNanos, this.pendingWallNanos);
                }
                this.currentAggregateTick = serverTick;
                this.pendingWorkerBusyNanos = nanos;
                this.pendingWallNanos = nanos;
            } else {
                this.pendingWorkerBusyNanos += nanos;
                this.pendingWallNanos += nanos;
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

        private void recomputeGlobalSnapshot() {
            int totalEnt = 0;
            int totalItems = 0;
            int bestHotspotCount = 0;
            String bestHotspot = "Keine";
            for (WorldSnapshot snap : this.worldSnapshots.values()) {
                totalEnt += snap.entities();
                totalItems += snap.totalStackItems();
                if (snap.hotspotCount() > bestHotspotCount) {
                    bestHotspotCount = snap.hotspotCount();
                    bestHotspot = snap.hotspotText();
                }
            }
            this.lastDroppedEntities = totalEnt;
            this.lastTotalStackItems = totalItems;
            this.lastHotspotSummary = bestHotspot;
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
            return (asyncEnabled ? this.parallelism : 1) * 100.0D;
        }

        public int lastDroppedEntities() { return this.lastDroppedEntities; }
        public int lastTotalStackItems() { return this.lastTotalStackItems; }
        public String lastHotspotSummary() { return this.lastHotspotSummary; }
        public long totalTicks() { return this.totalTicks.get(); }
        public long totalParallelTicks() { return this.totalParallelTicks.get(); }
        public long totalItemsProcessed() { return this.totalItemsProcessed.get(); }
        public long totalMergesApplied() { return this.totalMergesApplied.get(); }
        public long totalFallbacks() { return this.totalFallbacks.get(); }
        public int lastTickItems() { return this.lastTickItems; }
        public int lastTickThreadsUsed() { return this.lastTickThreadsUsed; }
        public long lastTickParallelNanos() { return this.lastTickParallelNanos; }
        public long lastTickMergeNanos() { return this.lastTickMergeNanos; }
    }

    private static final Stats SEQUENTIAL_FALLBACK_STATS = new Stats(1);

    public static Stats getSequentialFallbackStats() {
        return SEQUENTIAL_FALLBACK_STATS;
    }

    public static void recordSequentialFallbackWorld(
        int serverTick,
        String worldName,
        long nanos,
        int processedItems,
        WorldSnapshot snapshot
    ) {
        SEQUENTIAL_FALLBACK_STATS.recordWorldTick(
            serverTick,
            worldName,
            false,
            nanos,
            nanos,
            processedItems,
            0,
            1,
            0L,
            0L,
            0,
            snapshot
        );
    }

    public static void addSequentialItemTime(AsyncItemExecutor executor, int serverTick, long nanos) {
        Stats target = executor != null ? executor.getStats() : SEQUENTIAL_FALLBACK_STATS;
        target.addSequentialNanos(serverTick, nanos);
    }

    private final int parallelism;
    private final ForkJoinPool pool;
    private final Stats stats;

    public AsyncItemExecutor(int threads) {
        this.parallelism = Math.max(1, threads);
        this.stats = new Stats(this.parallelism);
        AtomicInteger threadId = new AtomicInteger(1);
        ForkJoinPool.ForkJoinWorkerThreadFactory factory = p -> {
            ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(p);
            worker.setName("Leaf Async Item Thread - #" + threadId.getAndIncrement());
            worker.setDaemon(true);
            return worker;
        };
        this.pool = new ForkJoinPool(
            this.parallelism,
            factory,
            (t, e) -> LOGGER.error("Uncaught exception in item worker {}", t.getName(), e),
            false
        );
    }

    public int parallelism() {
        return this.parallelism;
    }

    public Stats getStats() {
        return this.stats;
    }

    public ForkJoinPool pool() {
        return this.pool;
    }

    public void shutdown() {
        this.pool.shutdown();
        try {
            if (!this.pool.awaitTermination(10L, TimeUnit.SECONDS)) {
                this.pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            this.pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void shutdownNow() {
        this.pool.shutdownNow();
    }
}
