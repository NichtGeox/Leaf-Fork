package org.dreeam.leaf.config.modules.async;

import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.redstone.AsyncRedstoneExecutor;
import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;
import org.dreeam.leaf.config.LeafConfig;

public class AsyncRedstoneConfig extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.ASYNC.getBaseKeyName() + ".redstone";
    }

    public static boolean enabled = true;
    public static int threads = 0;
    public static int budgetThreads = 0;
    public static int writeHaloChunks = 0;
    public static int minUpdatesForParallel = 8;
    public static boolean fastEventSkip = true;
    public static boolean deferPluginEvents = true;
    public static boolean defaultAlternateCurrent = true;

    private static volatile AsyncRedstoneExecutor executor;

    public static AsyncRedstoneExecutor getExecutor() {
        return executor;
    }

    public static int resolveThreadCount(int requested) {
        int max = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (requested <= 0) {
            return max;
        }
        return Math.min(requested, max);
    }

    public static synchronized void ensureExecutor() {
        if (enabled && executor == null) {
            int resolvedThreads = resolveThreadCount(threads);
            int resolvedBudget = SlotRotatingPool.resolveBudgetThreads(resolvedThreads, budgetThreads);
            executor = new AsyncRedstoneExecutor(resolvedThreads, resolvedBudget);
            LeafConfig.LOGGER.info(
                "Using {} balanced threads for Async Redstone (budget={}, targetPerThread={}%, halo={} chunks, minUpdates={}, alternateCurrentDefault={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                writeHaloChunks,
                minUpdatesForParallel,
                defaultAlternateCurrent
            );
        }
    }

    public static synchronized boolean setEnabledRuntime(boolean newEnabled) {
        enabled = newEnabled;
        if (newEnabled) {
            ensureExecutor();
        } else {
            shutdownExecutor();
        }
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".redstone.enabled", newEnabled);
        return enabled;
    }

    public static synchronized int setThreadsRuntime(int requestedThreads) {
        int max = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (requestedThreads < 0 || requestedThreads > max) {
            throw new IllegalArgumentException("Thread count must be between 0 (auto) and " + max);
        }
        int nextBudget = (budgetThreads > 0 && requestedThreads > 0 && budgetThreads >= requestedThreads) ? 0 : budgetThreads;
        return setBalanceRuntime(requestedThreads, nextBudget);
    }

    public static synchronized int setBudgetRuntime(int requestedBudget) {
        int resolvedThreads = resolveThreadCount(threads);
        if (requestedBudget < 0 || requestedBudget > resolvedThreads) {
            throw new IllegalArgumentException("Budget count must be between 0 (uncapped) and " + resolvedThreads);
        }
        return setBalanceRuntime(threads, requestedBudget);
    }

    public static synchronized int setBalanceRuntime(int requestedThreads, int requestedBudget) {
        int max = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (requestedThreads < 0 || requestedThreads > max) {
            throw new IllegalArgumentException("Thread count must be between 0 (auto) and " + max);
        }
        int resolvedThreads = resolveThreadCount(requestedThreads);
        if (requestedBudget < 0 || requestedBudget > resolvedThreads) {
            throw new IllegalArgumentException("Budget count must be between 0 (uncapped) and " + resolvedThreads);
        }
        threads = requestedThreads;
        budgetThreads = (requestedBudget >= resolvedThreads) ? 0 : requestedBudget;
        int resolvedBudget = SlotRotatingPool.resolveBudgetThreads(resolvedThreads, budgetThreads);
        if (enabled) {
            AsyncRedstoneExecutor old = executor;
            executor = new AsyncRedstoneExecutor(resolvedThreads, resolvedBudget);
            if (old != null) {
                old.shutdown();
            }
            LeafConfig.LOGGER.info(
                "Switched Async Redstone to {} worker thread(s) with budget={} ({}%/thread, config={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                requestedThreads
            );
        }
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".redstone.threads", threads);
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".redstone.budget-threads", budgetThreads);
        return resolvedThreads;
    }

    private static void persistConfig(String path, Object value) {
        try {
            var cfg = LeafConfig.config();
            if (cfg != null) {
                cfg.set(path, value);
                cfg.saveConfig();
            }
        } catch (Exception e) {
            LeafConfig.LOGGER.error("Failed to save async redstone setting '{}' to leaf-global.yml", path, e);
        }
    }

    public static synchronized void shutdownExecutor() {
        if (executor != null) {
            executor.shutdown();
            executor = null;
        }
    }

    @Override
    public void onLoaded() {
        config.addCommentRegionBased(getBasePath(), """
                Spreads independent redstone contraption islands across all CPU threads using
                spatial chunk partitioning and balanced work-stealing, with deterministic main-thread merging.""",
            """
                使用空间区块分区与负载均衡的工作窃取线程池, 将独立的红石机关岛屿分配到所有 CPU 线程并行计算,
                并在主线程确定性合并副作用.""");

        enabled = config.getBoolean(getBasePath() + ".enabled", enabled);
        threads = config.getInt(getBasePath() + ".threads", threads);
        budgetThreads = Math.max(0, config.getInt(getBasePath() + ".budget-threads", budgetThreads));
        writeHaloChunks = Math.max(0, config.getInt(getBasePath() + ".write-halo-chunks", writeHaloChunks));
        minUpdatesForParallel = Math.max(1, config.getInt(getBasePath() + ".min-updates-for-parallel", minUpdatesForParallel));
        fastEventSkip = config.getBoolean(getBasePath() + ".fast-event-skip", fastEventSkip);
        deferPluginEvents = config.getBoolean(getBasePath() + ".defer-plugin-events", deferPluginEvents);
        defaultAlternateCurrent = config.getBoolean(getBasePath() + ".default-alternate-current", defaultAlternateCurrent);

        if (enabled) {
            ensureExecutor();
        }
    }
}
