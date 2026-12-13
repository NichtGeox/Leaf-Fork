package org.dreeam.leaf.async.redstone;

import net.minecraft.server.level.ServerLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Balanced work-stealing executor for spatially isolated redstone islands.
 * Uses a ForkJoinPool sized to all configured CPU threads with deterministic barrier flushing.
 */
public final class AsyncRedstoneExecutor {

    private static final Logger LOGGER = LogManager.getLogger("Leaf-AsyncRedstone");

    @FunctionalInterface
    public interface IslandTask {
        void run(RedstoneIsland island, RedstoneThreadContext ctx);
    }

    public static final class Stats {
        private static final int WINDOW_SIZE = 20;
        private static final double TICK_BUDGET_NANOS = 50_000_000.0D;

        private final int parallelism;
        private final AtomicLong totalTicks = new AtomicLong();
        private final AtomicLong totalParallelTicks = new AtomicLong();
        private final AtomicLong totalIslandsExecuted = new AtomicLong();
        private final AtomicLong totalUpdatesProcessed = new AtomicLong();
        private final AtomicLong totalBoundaryDefers = new AtomicLong();
        private final AtomicLong totalFallbacks = new AtomicLong();
        private volatile int lastTickIslands;
        private volatile int lastTickThreadsUsed;
        private volatile long lastTickParallelNanos;
        private volatile long lastTickMergeNanos;

        private final long[] workerBusyWindow = new long[WINDOW_SIZE];
        private final long[] wallWindow = new long[WINDOW_SIZE];
        private final int[] islandWindow = new int[WINDOW_SIZE];
        private int windowIndex = 0;
        private int windowCount = 0;
        private long sumWorkerBusyNanos = 0L;
        private long sumWallNanos = 0L;
        private long sumIslands = 0L;

        public Stats(int parallelism) {
            this.parallelism = Math.max(1, parallelism);
        }

        public synchronized void recordTickSample(long workerBusyNanos, long wallNanos, int islands) {
            if (this.windowCount == WINDOW_SIZE) {
                this.sumWorkerBusyNanos -= this.workerBusyWindow[this.windowIndex];
                this.sumWallNanos -= this.wallWindow[this.windowIndex];
                this.sumIslands -= this.islandWindow[this.windowIndex];
            } else {
                this.windowCount++;
            }
            this.workerBusyWindow[this.windowIndex] = workerBusyNanos;
            this.wallWindow[this.windowIndex] = wallNanos;
            this.islandWindow[this.windowIndex] = islands;
            this.sumWorkerBusyNanos += workerBusyNanos;
            this.sumWallNanos += wallNanos;
            this.sumIslands += islands;
            this.windowIndex = (this.windowIndex + 1) % WINDOW_SIZE;
        }

        public synchronized double averageWorkerBusyNanos() {
            return this.windowCount == 0 ? 0.0D : (double) this.sumWorkerBusyNanos / this.windowCount;
        }

        public synchronized double averageWallMspt() {
            return this.windowCount == 0 ? 0.0D : ((double) this.sumWallNanos / this.windowCount) * 1.0E-6D;
        }

        public synchronized double averageIslands() {
            return this.windowCount == 0 ? 0.0D : (double) this.sumIslands / this.windowCount;
        }

        public double usagePercent() {
            return (averageWorkerBusyNanos() / TICK_BUDGET_NANOS) * 100.0D;
        }

        public double maxPercent(boolean asyncEnabled) {
            return (asyncEnabled ? this.parallelism : 1) * 100.0D;
        }

        public long totalTicks() { return this.totalTicks.get(); }
        public long totalParallelTicks() { return this.totalParallelTicks.get(); }
        public long totalIslandsExecuted() { return this.totalIslandsExecuted.get(); }
        public long totalUpdatesProcessed() { return this.totalUpdatesProcessed.get(); }
        public long totalBoundaryDefers() { return this.totalBoundaryDefers.get(); }
        public long totalFallbacks() { return this.totalFallbacks.get(); }
        public int lastTickIslands() { return this.lastTickIslands; }
        public int lastTickThreadsUsed() { return this.lastTickThreadsUsed; }
        public long lastTickParallelNanos() { return this.lastTickParallelNanos; }
        public long lastTickMergeNanos() { return this.lastTickMergeNanos; }
    }

    private static final Stats SEQUENTIAL_FALLBACK_STATS = new Stats(1);

    public static void recordSequentialFallbackSample(long nanos) {
        SEQUENTIAL_FALLBACK_STATS.totalTicks.incrementAndGet();
        SEQUENTIAL_FALLBACK_STATS.recordTickSample(nanos, nanos, 0);
    }

    public static Stats getSequentialFallbackStats() {
        return SEQUENTIAL_FALLBACK_STATS;
    }

    private final int parallelism;
    private final ForkJoinPool pool;
    private final Stats stats;
    private final ArrayDeque<RedstoneThreadContext> contextPool = new ArrayDeque<>(64);

    public AsyncRedstoneExecutor(int threads) {
        this.parallelism = Math.max(1, threads);
        this.stats = new Stats(this.parallelism);
        AtomicInteger threadId = new AtomicInteger(1);
        ForkJoinPool.ForkJoinWorkerThreadFactory factory = pool -> {
            ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
            worker.setName("Leaf Async Redstone Thread - #" + threadId.getAndIncrement());
            worker.setDaemon(true);
            return worker;
        };
        this.pool = new ForkJoinPool(
            this.parallelism,
            factory,
            (t, e) -> LOGGER.error("Uncaught exception in redstone worker {}", t.getName(), e),
            false
        );
    }

    private RedstoneThreadContext borrowContext() {
        synchronized (this.contextPool) {
            RedstoneThreadContext ctx = this.contextPool.pollFirst();
            return ctx != null ? ctx : new RedstoneThreadContext();
        }
    }

    private void returnContexts(RedstoneThreadContext[] contexts) {
        synchronized (this.contextPool) {
            for (RedstoneThreadContext ctx : contexts) {
                if (ctx != null && this.contextPool.size() < 256) {
                    ctx.clear();
                    this.contextPool.offerFirst(ctx);
                }
            }
        }
    }

    public int parallelism() {
        return this.parallelism;
    }

    public Stats getStats() {
        return this.stats;
    }

    public void recordSequentialTick(int updateCount) {
        recordSequentialTick(updateCount, 0L);
    }

    public void recordSequentialTick(int updateCount, long durationNanos) {
        this.stats.totalTicks.incrementAndGet();
        this.stats.totalUpdatesProcessed.addAndGet(updateCount);
        this.stats.recordTickSample(durationNanos, durationNanos, updateCount > 0 ? 1 : 0);
    }

    public void recordBoundaryDefer() {
        this.stats.totalBoundaryDefers.incrementAndGet();
    }

    public void runParallelIslands(
        List<RedstoneIsland> islands,
        IslandTask workerTask,
        @Nullable Runnable fallbackPerFailure
    ) {
        runParallelIslands(
            null,
            islands,
            workerTask,
            null,
            fallbackPerFailure != null ? ignored -> fallbackPerFailure.run() : null
        );
    }

    public void runParallelIslands(
        @Nullable ServerLevel level,
        List<RedstoneIsland> islands,
        IslandTask workerTask,
        @Nullable Consumer<RedstoneIsland> fallbackPerFailure
    ) {
        runParallelIslands(level, islands, workerTask, null, fallbackPerFailure);
    }

    public void runParallelIslands(
        @Nullable ServerLevel level,
        List<RedstoneIsland> islands,
        IslandTask workerTask,
        @Nullable Runnable mainThreadConcurrentWork,
        @Nullable Consumer<RedstoneIsland> fallbackPerFailure
    ) {
        this.stats.totalTicks.incrementAndGet();
        int islandCount = islands.size();
        if (islandCount == 0) {
            if (mainThreadConcurrentWork != null) {
                mainThreadConcurrentWork.run();
            }
            return;
        }

        this.stats.totalParallelTicks.incrementAndGet();
        this.stats.totalIslandsExecuted.addAndGet(islandCount);

        long parallelStart = System.nanoTime();
        RedstoneThreadContext[] contexts = new RedstoneThreadContext[islandCount];
        Throwable[] failures = new Throwable[islandCount];
        Thread[] workerThreads = new Thread[islandCount];
        AtomicLong workerBusyNanos = new AtomicLong();

        @SuppressWarnings("unchecked")
        ForkJoinTask<?>[] tasks = new ForkJoinTask[islandCount];
        try {
            for (int i = 0; i < islandCount; i++) {
                final int idx = i;
                final RedstoneIsland island = islands.get(i);
                final RedstoneThreadContext pooledCtx = borrowContext();
                contexts[idx] = pooledCtx;
                this.stats.totalUpdatesProcessed.addAndGet(island.estimatedWeight());
                tasks[i] = this.pool.submit(() -> {
                    long taskStart = System.nanoTime();
                    workerThreads[idx] = Thread.currentThread();
                    RedstoneThreadContext prev = RedstoneThreadContext.enter(pooledCtx, level, island);
                    try {
                        workerTask.run(island, pooledCtx);
                    } catch (Throwable t) {
                        failures[idx] = t;
                    } finally {
                        RedstoneThreadContext.exit(prev);
                        workerBusyNanos.addAndGet(System.nanoTime() - taskStart);
                    }
                });
            }

            if (mainThreadConcurrentWork != null) {
                mainThreadConcurrentWork.run();
            }

            for (ForkJoinTask<?> task : tasks) {
                task.join();
            }
            long parallelEnd = System.nanoTime();

            long mergeStart = System.nanoTime();
            for (int i = 0; i < islandCount; i++) {
                Throwable err = failures[i];
                if (err != null) {
                    this.stats.totalFallbacks.incrementAndGet();
                    RedstoneIsland failedIsland = islands.get(i);
                    LOGGER.error("Async redstone island {} failed; falling back to main-thread handling", failedIsland.id(), err);
                    if (fallbackPerFailure != null) {
                        fallbackPerFailure.accept(failedIsland);
                    }
                    continue;
                }
                if (contexts[i] != null) {
                    contexts[i].flushMainThread(level);
                }
            }
            long mergeEnd = System.nanoTime();

            this.stats.lastTickIslands = islandCount;
            this.stats.lastTickThreadsUsed = countUniqueThreads(workerThreads);
            this.stats.lastTickParallelNanos = parallelEnd - parallelStart;
            this.stats.lastTickMergeNanos = mergeEnd - mergeStart;
            this.stats.recordTickSample(workerBusyNanos.get() + (mergeEnd - mergeStart), (parallelEnd - parallelStart) + (mergeEnd - mergeStart), islandCount);
        } finally {
            returnContexts(contexts);
        }
    }

    private static int countUniqueThreads(Thread[] workerThreads) {
        int count = 0;
        for (int i = 0; i < workerThreads.length; i++) {
            Thread t = workerThreads[i];
            if (t == null) {
                continue;
            }
            boolean duplicate = false;
            for (int j = 0; j < i; j++) {
                if (workerThreads[j] == t) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                count++;
            }
        }
        return count;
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
            Thread.currentThread().interrupt();
            this.pool.shutdownNow();
        }
    }

    public void shutdownNow() {
        this.pool.shutdownNow();
    }
}
