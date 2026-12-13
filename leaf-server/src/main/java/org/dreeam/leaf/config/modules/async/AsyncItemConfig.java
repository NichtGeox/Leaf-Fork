package org.dreeam.leaf.config.modules.async;

import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.item.AsyncItemExecutor;
import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;
import org.dreeam.leaf.config.LeafConfig;

public class AsyncItemConfig extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.ASYNC.getBaseKeyName() + ".items";
    }

    public static boolean enabled = true;
    public static int threads = 0;
    public static int budgetThreads = 0;
    public static int minItemsForParallel = 8;
    public static boolean parallelMerge = true;
    public static boolean fastEventSkip = true;

    private static volatile AsyncItemExecutor executor;

    public static AsyncItemExecutor getExecutor() {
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
            executor = new AsyncItemExecutor(resolvedThreads, resolvedBudget);
            LeafConfig.LOGGER.info(
                "Using {} balanced threads for Async Items (budget={}, targetPerThread={}%, minItems={}, parallelMerge={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                minItemsForParallel,
                parallelMerge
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
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".items.enabled", newEnabled);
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
            AsyncItemExecutor old = executor;
            executor = new AsyncItemExecutor(resolvedThreads, resolvedBudget);
            if (old != null) {
                old.shutdown();
            }
            LeafConfig.LOGGER.info(
                "Switched Async Items to {} worker thread(s) with budget={} ({}%/thread, config={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                requestedThreads
            );
        }
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".items.threads", threads);
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".items.budget-threads", budgetThreads);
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
            LeafConfig.LOGGER.error("Failed to save async items setting '{}' to leaf-global.yml", path, e);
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
        config.addCommentRegionBased(
            getBasePath(),
            "Spreads dropped ItemEntity physics, collision checks, and O(N) spatial-grid item merging across all CPU threads.",
            "将掉落物实体物理碰撞与空间网格堆叠合并分散到所有 CPU 线程并行计算."
        );

        enabled = config.getBoolean(getBasePath() + ".enabled", enabled);
        threads = config.getInt(getBasePath() + ".threads", threads);
        budgetThreads = Math.max(0, config.getInt(getBasePath() + ".budget-threads", budgetThreads));
        minItemsForParallel = Math.max(1, config.getInt(getBasePath() + ".min-items-for-parallel", minItemsForParallel));
        parallelMerge = config.getBoolean(getBasePath() + ".parallel-merge", parallelMerge);
        fastEventSkip = config.getBoolean(getBasePath() + ".fast-event-skip", fastEventSkip);

        if (enabled) {
            ensureExecutor();
        }
    }
}
