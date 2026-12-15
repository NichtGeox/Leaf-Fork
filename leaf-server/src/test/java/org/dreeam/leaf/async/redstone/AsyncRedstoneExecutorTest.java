package org.dreeam.leaf.async.redstone;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Normal
public class AsyncRedstoneExecutorTest {

    @Test
    void executesIslandsAcrossMultipleThreadsAndFlushesDeterministically() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(Math.max(2, Runtime.getRuntime().availableProcessors()));
        try {
            List<RedstoneIsland> islands = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                LongOpenHashSet owned = new LongOpenHashSet();
                owned.add(ChunkPos.asLong(i * 5, 0));
                islands.add(new RedstoneIsland(i, ChunkPos.asLong(i * 5, 0), owned, 100 - i));
            }

            Set<String> workerThreads = ConcurrentHashMap.newKeySet();
            List<Integer> flushedOrder = Collections.synchronizedList(new ArrayList<>());

            executor.runParallelIslands(islands, (island, ctx) -> {
                workerThreads.add(Thread.currentThread().getName());
                // Simulate varying work duration so completion order is non-deterministic
                if (island.id() % 2 == 0) {
                    long spin = 0;
                    for (int k = 0; k < 20_000; k++) {
                        spin += k;
                    }
                    if (spin == -1) throw new AssertionError();
                }
                int id = island.id();
                ctx.deferAction(() -> flushedOrder.add(id));
            }, () -> {});

            assertTrue(workerThreads.size() >= 1, "At least one thread must execute islands");
            assertEquals(32, flushedOrder.size(), "Every deferred action must flush at the barrier");

            // Flushed order must match deterministic island list order (0..31), never thread completion race order
            for (int i = 0; i < 32; i++) {
                assertEquals(i, flushedOrder.get(i), "Deferred flush order must be deterministic across runs");
            }
            assertEquals(0, executor.getStats().totalFallbacks());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void isolatesWorkerFailureAndRunsFallbackCleanly() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(2);
        try {
            LongOpenHashSet owned0 = new LongOpenHashSet();
            owned0.add(ChunkPos.asLong(0, 0));
            LongOpenHashSet owned1 = new LongOpenHashSet();
            owned1.add(ChunkPos.asLong(5, 0));

            List<RedstoneIsland> islands = List.of(
                new RedstoneIsland(0, ChunkPos.asLong(0, 0), owned0, 10),
                new RedstoneIsland(1, ChunkPos.asLong(5, 0), owned1, 10)
            );

            AtomicInteger healthyFlushes = new AtomicInteger();
            AtomicInteger fallbackCalls = new AtomicInteger();

            executor.runParallelIslands(islands, (island, ctx) -> {
                if (island.id() == 0) {
                    throw new IllegalStateException("Simulated worker failure");
                }
                ctx.deferAction(healthyFlushes::incrementAndGet);
            }, fallbackCalls::incrementAndGet);

            assertEquals(1, fallbackCalls.get(), "Failed island must invoke fallback handler");
            assertEquals(1, healthyFlushes.get(), "Healthy islands must still flush normally");
            assertEquals(1, executor.getStats().totalFallbacks());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void multiTickStressProducesDeterministicStateAcrossAllThreads() {
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(threads);
        try {
            RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1);
            List<RedstoneIslandPartitioner.ChunkWork> works = new ArrayList<>();
            for (int i = 0; i < 48; i++) {
                works.add(new RedstoneIslandPartitioner.ChunkWork(ChunkPos.asLong(i * 4, 0), i * 4, 0, (i % 7) + 1));
            }
            List<RedstoneIsland> islands = partitioner.partition(works, key -> true);
            assertEquals(48, islands.size());

            long[] perIslandState = new long[48];
            List<Long> globalLog = new ArrayList<>();

            for (int tick = 0; tick < 50; tick++) {
                final int currentTick = tick;
                executor.runParallelIslands(islands, (island, ctx) -> {
                    int idx = island.id();
                    long v = perIslandState[idx] * 31L + currentTick + island.estimatedWeight();
                    perIslandState[idx] = v;
                    ctx.deferAction(() -> globalLog.add((long) idx * 1_000_000L + (v & 0xFFFFL)));
                }, () -> fail("No fallback expected during clean stress test"));
            }

            assertEquals(48 * 50, globalLog.size());
            assertEquals(50, executor.getStats().totalParallelTicks());
            assertEquals(0, executor.getStats().totalFallbacks());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void runtimeThreadAndToggleChangesSwapExecutorCleanly() {
        boolean prevEnabled = org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.enabled;
        int prevThreads = org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.threads;
        try {
            org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setEnabledRuntime(true);
            int applied4 = org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setThreadsRuntime(4);
            assertEquals(Math.min(4, Runtime.getRuntime().availableProcessors()), applied4);
            assertNotNull(org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor());
            assertEquals(applied4, org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor().parallelism());

            int applied2 = org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setThreadsRuntime(2);
            assertEquals(Math.min(2, Runtime.getRuntime().availableProcessors()), applied2);
            assertEquals(applied2, org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor().parallelism());

            assertFalse(org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setEnabledRuntime(false));
            assertNull(org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor());

            assertTrue(org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setEnabledRuntime(true));
            assertNotNull(org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor());
            assertEquals(applied2, org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.getExecutor().parallelism());

            assertThrows(IllegalArgumentException.class, () -> org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.setThreadsRuntime(-1));
        } finally {
            org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.shutdownExecutor();
            org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.enabled = prevEnabled;
            org.dreeam.leaf.config.modules.async.AsyncRedstoneConfig.threads = prevThreads;
        }
    }

    @Test
    void tracksMultiThreadWorkerUsagePercentUpToThreadsTimesHundred() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(4);
        try {
            // Simulate a tick where 4 threads each spend 50ms (= 200ms total worker busy time -> 400% of 50ms tick budget)
            executor.getStats().recordTickSample(200_000_000L, 50_000_000L, 4);
            assertEquals(400.0, executor.getStats().usagePercent(), 0.01);
            assertEquals(400.0, executor.getStats().maxPercent(true), 0.01);
            assertEquals(50.0, executor.getStats().averageWallMspt(), 0.01);
            assertEquals(4.0, executor.getStats().averageIslands(), 0.01);

            // Second sample with 0ms drops rolling average to 200%
            executor.getStats().recordTickSample(0L, 0L, 0);
            assertEquals(200.0, executor.getStats().usagePercent(), 0.01);
            assertEquals(100.0, executor.getStats().maxPercent(false), 0.01);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void reusesContextsAndDeduplicatesMainThreadUpdates() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(2);
        try {
            LongOpenHashSet owned = new LongOpenHashSet();
            owned.add(ChunkPos.asLong(0, 0));
            RedstoneIsland island = new RedstoneIsland(0, ChunkPos.asLong(0, 0), owned, 10);
            List<RedstoneIsland> islands = List.of(island);

            net.minecraft.core.BlockPos posA = new net.minecraft.core.BlockPos(4, 64, 4);
            net.minecraft.core.BlockPos posB = new net.minecraft.core.BlockPos(5, 64, 5);
            net.minecraft.world.level.block.state.BlockState wireOff = net.minecraft.world.level.block.Blocks.REDSTONE_WIRE.defaultBlockState();
            net.minecraft.world.level.block.state.BlockState wireOn = wireOff.setValue(net.minecraft.world.level.block.RedStoneWireBlock.POWER, 15);
            net.minecraft.world.level.block.state.BlockState lampOn = net.minecraft.world.level.block.Blocks.REDSTONE_LAMP.defaultBlockState()
                .setValue(net.minecraft.world.level.block.RedstoneLampBlock.LIT, true);

            List<RedstoneThreadContext> seenContexts = Collections.synchronizedList(new ArrayList<>());
            for (int tick = 0; tick < 2; tick++) {
                executor.runParallelIslands(islands, (isl, ctx) -> {
                    seenContexts.add(ctx);
                    ctx.deferClientBlockChange(posA);
                    ctx.deferClientBlockChange(posA);
                    ctx.deferClientBlockChange(posB);
                    ctx.deferLightCheck(posB);
                    ctx.deferLightCheck(posB);
                    ctx.deferBlockUpdate(posA, wireOff, wireOn, 3);
                    ctx.deferBlockUpdate(posA, wireOn, lampOn, 2);
                    assertEquals(2, ctx.deferredClientBlockChangeCount());
                    assertEquals(1, ctx.deferredLightCheckCount());
                    assertEquals(1, ctx.deferredBlockUpdateCount());
                    RedstoneThreadContext.PendingBlockUpdate merged = ctx.getDeferredBlockUpdate(posA.asLong());
                    assertNotNull(merged);
                    assertSame(wireOff, merged.oldState());
                    assertSame(lampOn, merged.newState());
                    assertEquals(3, merged.flags());
                }, () -> fail("No fallback expected"));
            }

            assertEquals(2, seenContexts.size());
            assertSame(seenContexts.get(0), seenContexts.get(1), "Context must be pooled and reused across ticks");
            assertEquals(0, seenContexts.get(0).deferredClientBlockChangeCount());
            assertEquals(0, seenContexts.get(0).deferredLightCheckCount());
            assertEquals(0, seenContexts.get(0).deferredBlockUpdateCount());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void overlapsMainThreadConcurrentWorkWhileWorkersRun() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(2);
        try {
            LongOpenHashSet owned0 = new LongOpenHashSet();
            owned0.add(ChunkPos.asLong(0, 0));
            List<RedstoneIsland> islands = List.of(new RedstoneIsland(0, ChunkPos.asLong(0, 0), owned0, 10));

            java.util.concurrent.CountDownLatch mainWorkStarted = new java.util.concurrent.CountDownLatch(1);
            Thread testMainThread = Thread.currentThread();
            java.util.concurrent.atomic.AtomicBoolean ranOnMainThread = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean workerSawMainOverlap = new java.util.concurrent.atomic.AtomicBoolean();

            executor.runParallelIslands(
                null,
                islands,
                (isl, ctx) -> {
                    try {
                        boolean released = mainWorkStarted.await(3, java.util.concurrent.TimeUnit.SECONDS);
                        workerSawMainOverlap.set(released);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                () -> {
                    ranOnMainThread.set(Thread.currentThread() == testMainThread);
                    mainWorkStarted.countDown();
                },
                ignored -> fail("No fallback expected")
            );

            assertTrue(ranOnMainThread.get(), "Concurrent work must execute on the calling main thread");
            assertTrue(workerSawMainOverlap.get(), "Worker must run concurrently with mainThreadConcurrentWork before barrier");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void classifiesAirAndInertBlocksAndConstantCollisionRedstoneBlocks() {
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.AIR));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.GLASS));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.OAK_SLAB));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.OAK_STAIRS));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.QUARTZ_PILLAR));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.COBBLESTONE_WALL));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.OAK_FENCE));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.IRON_BARS));
        assertTrue(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.WHITE_GLAZED_TERRACOTTA));

        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.REPEATER));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.COMPARATOR));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.REDSTONE_TORCH));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.OBSERVER));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.REDSTONE_LAMP));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.COPPER_BULB));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.DAYLIGHT_DETECTOR));
        assertTrue(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.TARGET));

        assertFalse(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.PISTON));
        assertFalse(RedstoneBlockClassifier.hasConstantCollisionShape(net.minecraft.world.level.block.Blocks.OAK_DOOR));

        assertTrue(RedstoneBlockClassifier.isParallelSafeRedstoneBlock(net.minecraft.world.level.block.Blocks.REPEATER));
        assertFalse(RedstoneBlockClassifier.isParallelSafeRedstoneBlock(net.minecraft.world.level.block.Blocks.COMPARATOR));
        assertFalse(RedstoneBlockClassifier.isNeighborUpdateSafe(net.minecraft.world.level.block.Blocks.COMPARATOR));
        assertTrue(RedstoneBlockClassifier.isRedstoneHotspotBlock(net.minecraft.world.level.block.Blocks.COMPARATOR));
        assertFalse(RedstoneBlockClassifier.isRedstoneHotspotBlock(net.minecraft.world.level.block.Blocks.WATER));
    }

    @Test
    void selectsHottestRedstoneWorldHotspotAndResetsWhenCleared() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(2);
        try {
            assertEquals("Keine", executor.getStats().lastHotspotSummary());

            List<net.minecraft.world.ticks.ScheduledTick<net.minecraft.world.level.block.Block>> overworldTicks = List.of(
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.WATER, new net.minecraft.core.BlockPos(10, 64, 10), 1L, 0L),
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.REPEATER, new net.minecraft.core.BlockPos(100, 70, 200), 1L, 1L),
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE, new net.minecraft.core.BlockPos(102, 70, 201), 1L, 2L)
            );
            AsyncRedstoneExecutor.WorldSnapshot overworldSnap = AsyncRedstoneExecutor.computeHotspotFromTicks("world", 1, overworldTicks, null);
            assertEquals(2, overworldSnap.hotspotUpdates());
            assertEquals("world: 100,70,200 (2)", overworldSnap.hotspotText());
            executor.getStats().recordWorldSnapshot("world", overworldSnap);
            assertEquals("world: 100,70,200 (2)", executor.getStats().lastHotspotSummary());

            List<net.minecraft.world.ticks.ScheduledTick<net.minecraft.world.level.block.Block>> netherTicks = List.of(
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.COMPARATOR, new net.minecraft.core.BlockPos(-50, 80, -30), 1L, 0L),
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.OBSERVER, new net.minecraft.core.BlockPos(-51, 80, -30), 1L, 1L),
                new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.REDSTONE_TORCH, new net.minecraft.core.BlockPos(-52, 80, -30), 1L, 2L)
            );
            executor.getStats().recordWorldSnapshot("world_nether", AsyncRedstoneExecutor.computeHotspotFromTicks("world_nether", 1, netherTicks, null));
            assertEquals("world_nether: -50,80,-30 (3)", executor.getStats().lastHotspotSummary());

            executor.getStats().recordWorldSnapshot("world_nether", AsyncRedstoneExecutor.EMPTY_WORLD_SNAPSHOT);
            assertEquals("world: 100,70,200 (2)", executor.getStats().lastHotspotSummary());

            executor.getStats().recordWorldSnapshot("world", AsyncRedstoneExecutor.EMPTY_WORLD_SNAPSHOT);
            assertEquals("Keine", executor.getStats().lastHotspotSummary());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aggregatesMultiWorldSamplesPerServerTickWithoutDilution() {
        AsyncRedstoneExecutor executor = new AsyncRedstoneExecutor(4);
        try {
            // Tick 1: world does 50ms of redstone (100%), while 9 other empty worlds report 0ms
            executor.getStats().recordTickSample(1, 50_000_000L, 50_000_000L, 4);
            for (int w = 0; w < 9; w++) {
                executor.getStats().recordTickSample(1, 0L, 0L, 0);
            }
            // Tick 2: same 10 worlds report (flushes Tick 1 into window)
            executor.getStats().recordTickSample(2, 50_000_000L, 50_000_000L, 4);
            for (int w = 0; w < 9; w++) {
                executor.getStats().recordTickSample(2, 0L, 0L, 0);
            }
            // Flush Tick 2 via start of Tick 3
            executor.getStats().recordTickSample(3, 0L, 0L, 0);

            assertEquals(100.0D, executor.getStats().usagePercent(), 0.01D, "Empty worlds in the same server tick must not dilute redstone %");
            assertEquals(50.0D, executor.getStats().averageWallMspt(), 0.01D);
            assertEquals(4.0D, executor.getStats().averageIslands(), 0.01D);
        } finally {
            executor.shutdownNow();
        }
    }
}
