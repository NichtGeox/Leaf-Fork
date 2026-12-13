package org.dreeam.leaf.async;

import org.apache.logging.log4j.LogManager;
import org.bukkit.support.environment.Normal;
import org.dreeam.leaf.async.item.AsyncItemExecutor;
import org.dreeam.leaf.async.redstone.AsyncRedstoneExecutor;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Normal
public class SlotRotatingPoolTest {

    @Test
    void enforcesBudgetConcurrencyAndRotatesEvenlyAcrossAllPoolWorkers() {
        SlotRotatingPool pool = new SlotRotatingPool(4, 2, "Test-Budget-Worker-", LogManager.getLogger("SlotRotatingPoolTest"));
        try {
            assertTrue(pool.isSlotRotating());
            assertEquals(4, pool.poolThreads());
            assertEquals(2, pool.budgetThreads());
            assertEquals(50, pool.targetPercentPerThread());
            assertEquals("4T@50%", SlotRotatingPool.formatThreadsLabel(4, 2));
            assertEquals("4T", SlotRotatingPool.formatThreadsLabel(4, 0));

            AtomicInteger inFlight = new AtomicInteger();
            AtomicInteger maxInFlight = new AtomicInteger();
            Set<String> workerNames = Collections.synchronizedSet(new HashSet<>());

            // Run 10 ticks of 4 tasks each (= 40 tasks total)
            for (int tick = 0; tick < 10; tick++) {
                CountDownLatch twoRunning = new CountDownLatch(2);
                pool.invokeBatch(4, idx -> {
                    int active = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(active, Math::max);
                    workerNames.add(Thread.currentThread().getName());
                    twoRunning.countDown();
                    try {
                        twoRunning.await(50, TimeUnit.MILLISECONDS);
                        Thread.sleep(2);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
            }

            assertEquals(2, maxInFlight.get(), "Concurrency must strictly stay capped at budgetThreads=2");
            assertEquals(4, workerNames.size(), "All 4 pool threads should participate via rotation");

            long[] counts = pool.workerTaskCountSnapshot();
            assertEquals(4, counts.length);
            long total = 0;
            for (long count : counts) {
                assertTrue(count >= 6 && count <= 14, "Each of 4 workers should execute ~10 tasks (~25% share / ~50% per-thread usage), got " + count);
                total += count;
            }
            assertEquals(40, total);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void executorsReportBudgetedMaxPercentOnBothRedstoneAndItems() {
        AsyncRedstoneExecutor redstone = new AsyncRedstoneExecutor(4, 2);
        AsyncItemExecutor items = new AsyncItemExecutor(4, 2);
        try {
            assertEquals(4, redstone.parallelism());
            assertEquals(2, redstone.budgetThreads());
            assertEquals(200.0, redstone.getStats().maxPercent(true), 0.01);

            assertEquals(4, items.parallelism());
            assertEquals(2, items.budgetThreads());
            assertEquals(200.0, items.getStats().maxPercent(true), 0.01);
        } finally {
            redstone.shutdownNow();
            items.shutdownNow();
        }
    }
}
