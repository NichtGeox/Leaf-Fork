package org.dreeam.leaf.async;

import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

/**
 * Balanced worker executor that supports both uncapped work-stealing via {@link ForkJoinPool}
 * and fair slot-rotating concurrency caps (e.g. a 2-thread budget spread across 4 worker threads
 * at ~50% utilization per thread without artificial sleep/park delays).
 */
public final class SlotRotatingPool {

    public interface BatchHandle {
        void await();
    }

    private static final BatchHandle COMPLETED_HANDLE = () -> {};

    private static final class IndexedForkJoinWorkerThread extends ForkJoinWorkerThread {
        final int workerIndex;

        IndexedForkJoinWorkerThread(ForkJoinPool pool, int workerIndex, String name) {
            super(pool);
            this.workerIndex = workerIndex;
            setName(name);
            setDaemon(true);
        }
    }

    private static final class BatchTask {
        final int index;
        final IntConsumer task;
        final CountDownLatch latch;
        final AtomicReference<@Nullable Throwable> firstError;

        BatchTask(int index, IntConsumer task, CountDownLatch latch, AtomicReference<@Nullable Throwable> firstError) {
            this.index = index;
            this.task = task;
            this.latch = latch;
            this.firstError = firstError;
        }
    }

    private final class RotatingWorker implements Runnable {
        final int workerIndex;
        final Condition workAvailable;
        final Thread thread;
        @Nullable BatchTask assignedTask;
        boolean idle = true;

        RotatingWorker(int workerIndex, String threadPrefix, ReentrantLock lock) {
            this.workerIndex = workerIndex;
            this.workAvailable = lock.newCondition();
            this.thread = new Thread(this, threadPrefix + (workerIndex + 1));
            this.thread.setDaemon(true);
            this.thread.setUncaughtExceptionHandler((t, e) ->
                logger.error("Uncaught exception in balanced worker {}", t.getName(), e)
            );
        }

        void start() {
            this.thread.start();
        }

        @Override
        public void run() {
            while (true) {
                BatchTask current;
                lock.lock();
                try {
                    while (this.assignedTask == null && !shutdownRequested) {
                        try {
                            this.workAvailable.await();
                        } catch (InterruptedException e) {
                            if (shutdownRequested) {
                                return;
                            }
                        }
                    }
                    if (this.assignedTask == null && shutdownRequested) {
                        return;
                    }
                    current = this.assignedTask;
                    this.assignedTask = null;
                } finally {
                    lock.unlock();
                }

                long startNanos = System.nanoTime();
                try {
                    current.task.accept(current.index);
                } catch (Throwable t) {
                    current.firstError.compareAndSet(null, t);
                    logger.error("Worker {} failed task index {}", this.thread.getName(), current.index, t);
                } finally {
                    long elapsed = Math.max(1L, System.nanoTime() - startNanos);
                    workerBusyNanos.addAndGet(this.workerIndex, elapsed);
                    workerTaskCounts.incrementAndGet(this.workerIndex);
                    current.latch.countDown();
                    onWorkerFinished(this.workerIndex);
                }
            }
        }
    }

    private final int poolThreads;
    private final int budgetThreads;
    private final boolean balancedSlotRotation;
    private final Logger logger;
    private final AtomicLongArray workerBusyNanos;
    private final AtomicLongArray workerTaskCounts;

    // Uncapped mode uses ForkJoinPool directly
    private final @Nullable ForkJoinPool forkJoinPool;

    // Balanced slot-rotation mode uses dedicated rotating workers gated by activeBudget
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<BatchTask> queue = new ArrayDeque<>();
    private final RotatingWorker @Nullable [] workers;
    private int activeCount = 0;
    private int roundRobinCursor = 0;
    private volatile boolean shutdownRequested = false;

    public SlotRotatingPool(int poolThreads, int budgetThreads, String threadPrefix, Logger logger) {
        this.poolThreads = Math.max(1, poolThreads);
        this.budgetThreads = resolveBudgetThreads(this.poolThreads, budgetThreads);
        this.balancedSlotRotation = this.budgetThreads < this.poolThreads;
        this.logger = logger;
        this.workerBusyNanos = new AtomicLongArray(this.poolThreads);
        this.workerTaskCounts = new AtomicLongArray(this.poolThreads);

        if (!this.balancedSlotRotation) {
            this.workers = null;
            AtomicInteger threadId = new AtomicInteger(0);
            ForkJoinPool.ForkJoinWorkerThreadFactory factory = pool -> {
                int idx = Math.floorMod(threadId.getAndIncrement(), this.poolThreads);
                return new IndexedForkJoinWorkerThread(pool, idx, threadPrefix + (idx + 1));
            };
            this.forkJoinPool = new ForkJoinPool(
                this.poolThreads,
                factory,
                (t, e) -> logger.error("Uncaught exception in worker {}", t.getName(), e),
                false
            );
        } else {
            this.forkJoinPool = null;
            this.workers = new RotatingWorker[this.poolThreads];
            for (int i = 0; i < this.poolThreads; i++) {
                this.workers[i] = new RotatingWorker(i, threadPrefix, this.lock);
            }
            for (RotatingWorker worker : this.workers) {
                worker.start();
            }
        }
    }

    public static int resolveBudgetThreads(int poolThreads, int requestedBudget) {
        int resolvedPool = Math.max(1, poolThreads);
        if (requestedBudget <= 0 || requestedBudget >= resolvedPool) {
            return resolvedPool;
        }
        return requestedBudget;
    }

    public static int targetPercentPerThread(int poolThreads, int budgetThreads) {
        int resolvedPool = Math.max(1, poolThreads);
        int resolvedBudget = resolveBudgetThreads(resolvedPool, budgetThreads);
        return (int) Math.round((resolvedBudget * 100.0D) / resolvedPool);
    }

    public static String formatThreadsLabel(int poolThreads, int budgetThreads) {
        int resolvedPool = Math.max(1, poolThreads);
        int resolvedBudget = resolveBudgetThreads(resolvedPool, budgetThreads);
        if (resolvedBudget < resolvedPool) {
            return resolvedPool + "T@" + targetPercentPerThread(resolvedPool, resolvedBudget) + "%";
        }
        return resolvedPool + "T";
    }

    public static String formatWorkerDistribution(long[] busyNanos) {
        if (busyNanos.length == 0) {
            return "Keine";
        }
        long total = 0L;
        for (long v : busyNanos) {
            total += v;
        }
        if (total <= 0L) {
            return "Noch keine Tasks";
        }
        StringBuilder sb = new StringBuilder(busyNanos.length * 8);
        for (int i = 0; i < busyNanos.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            double pct = (busyNanos[i] * 100.0D) / total;
            sb.append('#').append(i + 1).append(':').append(Math.round(pct)).append('%');
        }
        return sb.toString();
    }

    public int poolThreads() {
        return this.poolThreads;
    }

    public int budgetThreads() {
        return this.budgetThreads;
    }

    public boolean isSlotRotating() {
        return this.balancedSlotRotation;
    }

    public int targetPercentPerThread() {
        return targetPercentPerThread(this.poolThreads, this.budgetThreads);
    }

    /**
     * When rotating across more threads than active slots (e.g. 4 workers sharing 2 slots),
     * splitting a parallel batch into at least poolThreads*2 shards (when item count permits)
     * allows every worker thread to participate evenly even within a single tick.
     */
    public int recommendedShardTarget(int workUnits, int minUnitsPerShard) {
        int base = this.balancedSlotRotation
            ? Math.min(this.poolThreads * 2, Math.max(1, workUnits / Math.max(1, minUnitsPerShard)))
            : this.poolThreads;
        return Math.max(1, Math.min(base, Math.max(1, workUnits / Math.max(1, minUnitsPerShard))));
    }

    public void invokeBatch(int count, IntConsumer task) {
        submitBatch(count, task).await();
    }

    public BatchHandle submitBatch(int count, IntConsumer task) {
        if (count <= 0) {
            return COMPLETED_HANDLE;
        }

        if (!this.balancedSlotRotation && this.forkJoinPool != null) {
            @SuppressWarnings("unchecked")
            ForkJoinTask<?>[] fjTasks = new ForkJoinTask[count];
            for (int i = 0; i < count; i++) {
                final int idx = i;
                fjTasks[i] = this.forkJoinPool.submit(() -> {
                    long start = System.nanoTime();
                    try {
                        task.accept(idx);
                    } finally {
                        Thread current = Thread.currentThread();
                        if (current instanceof IndexedForkJoinWorkerThread indexed) {
                            this.workerBusyNanos.addAndGet(indexed.workerIndex, Math.max(1L, System.nanoTime() - start));
                            this.workerTaskCounts.incrementAndGet(indexed.workerIndex);
                        }
                    }
                });
            }
            return () -> {
                for (ForkJoinTask<?> fjTask : fjTasks) {
                    fjTask.join();
                }
            };
        }

        CountDownLatch latch = new CountDownLatch(count);
        AtomicReference<@Nullable Throwable> firstError = new AtomicReference<>();
        this.lock.lock();
        try {
            if (this.shutdownRequested) {
                throw new IllegalStateException("SlotRotatingPool has already been shut down");
            }
            for (int i = 0; i < count; i++) {
                this.queue.offerLast(new BatchTask(i, task, latch, firstError));
            }
            dispatchLocked();
        } finally {
            this.lock.unlock();
        }

        return () -> {
            boolean interrupted = false;
            while (true) {
                try {
                    latch.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            Throwable err = firstError.get();
            if (err instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (err != null) {
                throw new RuntimeException(err);
            }
        };
    }

    private void onWorkerFinished(int workerIndex) {
        this.lock.lock();
        try {
            this.activeCount = Math.max(0, this.activeCount - 1);
            if (this.workers != null) {
                this.workers[workerIndex].idle = true;
            }
            dispatchLocked();
        } finally {
            this.lock.unlock();
        }
    }

    private void dispatchLocked() {
        if (this.workers == null || this.shutdownRequested) {
            return;
        }
        while (this.activeCount < this.budgetThreads && !this.queue.isEmpty()) {
            int chosen = findLeastLoadedIdleWorkerLocked();
            if (chosen < 0) {
                break;
            }
            BatchTask next = this.queue.pollFirst();
            if (next == null) {
                break;
            }
            RotatingWorker worker = this.workers[chosen];
            worker.idle = false;
            worker.assignedTask = next;
            this.activeCount++;
            this.roundRobinCursor = (chosen + 1) % this.poolThreads;
            worker.workAvailable.signal();
        }
    }

    private int findLeastLoadedIdleWorkerLocked() {
        if (this.workers == null) {
            return -1;
        }
        int bestIdx = -1;
        long bestBusy = Long.MAX_VALUE;
        for (int offset = 0; offset < this.poolThreads; offset++) {
            int idx = (this.roundRobinCursor + offset) % this.poolThreads;
            RotatingWorker candidate = this.workers[idx];
            if (!candidate.idle) {
                continue;
            }
            long busy = this.workerBusyNanos.get(idx);
            if (busy < bestBusy) {
                bestBusy = busy;
                bestIdx = idx;
            }
        }
        return bestIdx;
    }

    public long[] workerBusySnapshot() {
        long[] snap = new long[this.poolThreads];
        for (int i = 0; i < this.poolThreads; i++) {
            snap[i] = this.workerBusyNanos.get(i);
        }
        return snap;
    }

    public long[] workerTaskCountSnapshot() {
        long[] snap = new long[this.poolThreads];
        for (int i = 0; i < this.poolThreads; i++) {
            snap[i] = this.workerTaskCounts.get(i);
        }
        return snap;
    }

    public @Nullable ForkJoinPool underlyingForkJoinPool() {
        return this.forkJoinPool;
    }

    public void shutdown() {
        if (this.forkJoinPool != null) {
            this.forkJoinPool.shutdown();
            try {
                if (!this.forkJoinPool.awaitTermination(10L, TimeUnit.SECONDS)) {
                    this.forkJoinPool.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                this.forkJoinPool.shutdownNow();
            }
            return;
        }

        this.lock.lock();
        try {
            this.shutdownRequested = true;
            if (this.workers != null) {
                for (RotatingWorker worker : this.workers) {
                    worker.workAvailable.signalAll();
                }
            }
        } finally {
            this.lock.unlock();
        }

        if (this.workers != null) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
            for (RotatingWorker worker : this.workers) {
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                try {
                    worker.thread.join(remainingMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    public void shutdownNow() {
        if (this.forkJoinPool != null) {
            this.forkJoinPool.shutdownNow();
            return;
        }
        this.lock.lock();
        try {
            this.shutdownRequested = true;
            this.queue.clear();
            if (this.workers != null) {
                for (RotatingWorker worker : this.workers) {
                    worker.workAvailable.signalAll();
                    worker.thread.interrupt();
                }
            }
        } finally {
            this.lock.unlock();
        }
    }
}
