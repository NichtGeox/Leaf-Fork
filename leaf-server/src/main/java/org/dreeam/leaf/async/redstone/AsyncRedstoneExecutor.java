package org.dreeam.leaf.async.redstone;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.ticks.ScheduledTick;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.dreeam.leaf.async.SlotRotatingPool;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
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

    public record WorldSnapshot(int islands, int updates, int hotspotUpdates, String hotspotText) {
    }

    public static final WorldSnapshot EMPTY_WORLD_SNAPSHOT = new WorldSnapshot(0, 0, 0, "Keine");

    public static final class Stats {
        private static final int WINDOW_SIZE = 20;
        private static final double TICK_BUDGET_NANOS = 50_000_000.0D;

        private final int parallelism;
        private final int budgetThreads;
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
        private volatile String lastHotspotSummary = "Keine";
        private final ConcurrentHashMap<String, WorldSnapshot> worldSnapshots = new ConcurrentHashMap<>();

        private final long[] workerBusyWindow = new long[WINDOW_SIZE];
        private final long[] wallWindow = new long[WINDOW_SIZE];
        private final int[] islandWindow = new int[WINDOW_SIZE];
        private int windowIndex = 0;
        private int windowCount = 0;
        private long sumWorkerBusyNanos = 0L;
        private long sumWallNanos = 0L;
        private long sumIslands = 0L;

        private int currentAggregateTick = Integer.MIN_VALUE;
        private long pendingWorkerBusyNanos = 0L;
        private long pendingWallNanos = 0L;
        private int pendingIslands = 0;

        public Stats(int parallelism) {
            this(parallelism, parallelism);
        }

        public Stats(int parallelism, int budgetThreads) {
            this.parallelism = Math.max(1, parallelism);
            this.budgetThreads = SlotRotatingPool.resolveBudgetThreads(this.parallelism, budgetThreads);
        }

        public synchronized void recordTickSample(long workerBusyNanos, long wallNanos, int islands) {
            pushSample(workerBusyNanos, wallNanos, islands);
        }

        public synchronized void recordTickSample(int serverTick, long workerBusyNanos, long wallNanos, int islands) {
            if (this.currentAggregateTick != serverTick) {
                if (this.currentAggregateTick != Integer.MIN_VALUE) {
                    pushSample(this.pendingWorkerBusyNanos, this.pendingWallNanos, this.pendingIslands);
                }
                this.currentAggregateTick = serverTick;
                this.pendingWorkerBusyNanos = workerBusyNanos;
                this.pendingWallNanos = wallNanos;
                this.pendingIslands = islands;
            } else {
                this.pendingWorkerBusyNanos += workerBusyNanos;
                this.pendingWallNanos = Math.max(this.pendingWallNanos, wallNanos);
                this.pendingIslands += islands;
            }
        }

        private void pushSample(long workerBusyNanos, long wallNanos, int islands) {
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
            return (asyncEnabled ? this.budgetThreads : 1) * 100.0D;
        }

        public int poolThreads() { return this.parallelism; }
        public int budgetThreads() { return this.budgetThreads; }

        public synchronized void recordWorldSnapshot(String worldName, WorldSnapshot snapshot) {
            if (worldName == null || worldName.isEmpty() || snapshot == null) {
                return;
            }
            this.worldSnapshots.put(worldName, snapshot);
            int bestCount = 0;
            String bestHotspot = "Keine";
            for (WorldSnapshot s : this.worldSnapshots.values()) {
                if (s.hotspotUpdates() > bestCount) {
                    bestCount = s.hotspotUpdates();
                    bestHotspot = s.hotspotText();
                }
            }
            this.lastHotspotSummary = bestHotspot;
        }

        public String lastHotspotSummary() { return this.lastHotspotSummary; }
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
        SEQUENTIAL_FALLBACK_STATS.recordTickSample(MinecraftServer.currentTick, nanos, nanos, 0);
    }

    public static WorldSnapshot computeChunkHotspot(
        String worldName,
        int islandCount,
        Long2ObjectOpenHashMap<List<ScheduledTick<Block>>> ticksByChunk
    ) {
        if (ticksByChunk == null || ticksByChunk.isEmpty()) {
            return EMPTY_WORLD_SNAPSHOT;
        }
        int totalUpdates = 0;
        int bestCount = 0;
        BlockPos bestPos = null;
        var it = ticksByChunk.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            List<ScheduledTick<Block>> list = entry.getValue();
            int size = list.size();
            totalUpdates += size;
            if (size > bestCount && !list.isEmpty()) {
                bestCount = size;
                bestPos = list.get(0).pos();
            }
        }
        return formatHotspotSnapshot(worldName, islandCount, totalUpdates, bestCount, bestPos);
    }

    public static WorldSnapshot computeHotspotFromTicks(
        String worldName,
        int islandCount,
        List<ScheduledTick<Block>> primaryTicks,
        @Nullable List<ScheduledTick<Block>> fallbackTicks
    ) {
        List<ScheduledTick<Block>> source = !primaryTicks.isEmpty()
            ? primaryTicks
            : (fallbackTicks != null ? fallbackTicks : List.of());
        if (source.isEmpty()) {
            return EMPTY_WORLD_SNAPSHOT;
        }
        Long2IntOpenHashMap counts = new Long2IntOpenHashMap(Math.min(16, source.size()));
        Long2ObjectOpenHashMap<BlockPos> reps = new Long2ObjectOpenHashMap<>(Math.min(16, source.size()));
        int totalRedstoneUpdates = 0;
        for (int i = 0, len = source.size(); i < len; i++) {
            ScheduledTick<Block> tick = source.get(i);
            if (!RedstoneBlockClassifier.isRedstoneHotspotBlock(tick.type())) {
                continue;
            }
            totalRedstoneUpdates++;
            long chunkKey = ChunkPos.asLong(tick.pos());
            counts.addTo(chunkKey, 1);
            reps.putIfAbsent(chunkKey, tick.pos());
        }
        if (totalRedstoneUpdates == 0) {
            return EMPTY_WORLD_SNAPSHOT;
        }
        int bestCount = 0;
        BlockPos bestPos = null;
        var it = counts.long2IntEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            int c = entry.getIntValue();
            if (c > bestCount) {
                bestCount = c;
                bestPos = reps.get(entry.getLongKey());
            }
        }
        return formatHotspotSnapshot(worldName, islandCount, totalRedstoneUpdates, bestCount, bestPos);
    }

    private static WorldSnapshot formatHotspotSnapshot(
        String worldName,
        int islandCount,
        int totalUpdates,
        int bestCount,
        @Nullable BlockPos rep
    ) {
        if (bestCount <= 0 || rep == null) {
            return EMPTY_WORLD_SNAPSHOT;
        }
        String text = String.format("%s: %d,%d,%d (%d)", worldName, rep.getX(), rep.getY(), rep.getZ(), bestCount);
        return new WorldSnapshot(islandCount, totalUpdates, bestCount, text);
    }

    public static Stats getSequentialFallbackStats() {
        return SEQUENTIAL_FALLBACK_STATS;
    }

    private final int parallelism;
    private final int budgetThreads;
    private final SlotRotatingPool pool;
    private final Stats stats;
    private final ArrayDeque<RedstoneThreadContext> contextPool = new ArrayDeque<>(64);

    public AsyncRedstoneExecutor(int threads) {
        this(threads, 0);
    }

    public AsyncRedstoneExecutor(int threads, int budgetThreads) {
        this.parallelism = Math.max(1, threads);
        this.budgetThreads = SlotRotatingPool.resolveBudgetThreads(this.parallelism, budgetThreads);
        this.stats = new Stats(this.parallelism, this.budgetThreads);
        this.pool = new SlotRotatingPool(this.parallelism, this.budgetThreads, "Leaf Async Redstone Thread - #", LOGGER);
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

    public int budgetThreads() {
        return this.budgetThreads;
    }

    public boolean isSlotRotating() {
        return this.pool.isSlotRotating();
    }

    public long[] workerBusySnapshot() {
        return this.pool.workerBusySnapshot();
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
        this.stats.recordTickSample(MinecraftServer.currentTick, durationNanos, durationNanos, updateCount > 0 ? 1 : 0);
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
        long[] islandExecNanos = new long[islandCount];
        AtomicLong workerBusyNanos = new AtomicLong();

        try {
            for (int i = 0; i < islandCount; i++) {
                RedstoneThreadContext pooledCtx = borrowContext();
                contexts[i] = pooledCtx;
                this.stats.totalUpdatesProcessed.addAndGet(islands.get(i).estimatedWeight());
            }

            SlotRotatingPool.BatchHandle handle = this.pool.submitBatch(islandCount, idx -> {
                RedstoneIsland island = islands.get(idx);
                RedstoneThreadContext pooledCtx = contexts[idx];
                long taskStart = System.nanoTime();
                workerThreads[idx] = Thread.currentThread();
                RedstoneThreadContext prev = RedstoneThreadContext.enter(pooledCtx, level, island);
                try {
                    workerTask.run(island, pooledCtx);
                } catch (Throwable t) {
                    failures[idx] = t;
                } finally {
                    RedstoneThreadContext.exit(prev);
                    long dur = System.nanoTime() - taskStart;
                    islandExecNanos[idx] = dur;
                    workerBusyNanos.addAndGet(dur);
                }
            });

            if (mainThreadConcurrentWork != null) {
                mainThreadConcurrentWork.run();
            }

            handle.await();
            long parallelEnd = System.nanoTime();

            final boolean trackChunkLoad = level != null && org.dreeam.leaf.async.ChunkLoadProfiler.isTrackingEnabled();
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
                    long flushStart = trackChunkLoad ? System.nanoTime() : 0L;
                    contexts[i].flushMainThread(level);
                    if (trackChunkLoad) {
                        long totalIslandNanos = islandExecNanos[i] + (System.nanoTime() - flushStart);
                        org.dreeam.leaf.async.ChunkLoadProfiler.recordBlockFluidNanos(islands.get(i).minChunkKey(), totalIslandNanos);
                    }
                }
            }
            long mergeEnd = System.nanoTime();

            this.stats.lastTickIslands = islandCount;
            this.stats.lastTickThreadsUsed = countUniqueThreads(workerThreads);
            this.stats.lastTickParallelNanos = parallelEnd - parallelStart;
            this.stats.lastTickMergeNanos = mergeEnd - mergeStart;
            this.stats.recordTickSample(MinecraftServer.currentTick, workerBusyNanos.get() + (mergeEnd - mergeStart), (parallelEnd - parallelStart) + (mergeEnd - mergeStart), islandCount);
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

    public SlotRotatingPool pool() {
        return this.pool;
    }

    public void shutdown() {
        this.pool.shutdown();
    }

    public void shutdownNow() {
        this.pool.shutdownNow();
    }
}
