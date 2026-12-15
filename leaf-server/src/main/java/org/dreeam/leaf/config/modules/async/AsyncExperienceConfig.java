package org.dreeam.leaf.config.modules.async;

import org.dreeam.leaf.async.SlotRotatingPool;
import org.dreeam.leaf.async.xp.AsyncExperienceExecutor;
import org.dreeam.leaf.config.ConfigModules;
import org.dreeam.leaf.config.EnumConfigCategory;
import org.dreeam.leaf.config.LeafConfig;

public class AsyncExperienceConfig extends ConfigModules {

    public String getBasePath() {
        return EnumConfigCategory.ASYNC.getBaseKeyName() + ".xp-orbs";
    }

    public static boolean enabled = false;
    public static int threads = 0;
    public static int budgetThreads = 0;
    public static int minOrbsForParallel = 8;
    public static boolean parallelMerge = true;
    public static boolean fastEventSkip = true;

    private static volatile AsyncExperienceExecutor executor;

    public static AsyncExperienceExecutor getExecutor() {
        return executor;
    }

    public static int resolveThreadCount(int requested) {
        int max = Math.max(1, Runtime.getRuntime().availableProcessors());
        return requested <= 0 ? max : Math.min(requested, max);
    }

    public static synchronized void ensureExecutor() {
        if (enabled && executor == null) {
            int resolvedThreads = resolveThreadCount(threads);
            int resolvedBudget = SlotRotatingPool.resolveBudgetThreads(resolvedThreads, budgetThreads);
            executor = new AsyncExperienceExecutor(resolvedThreads, resolvedBudget);
            LeafConfig.LOGGER.info(
                "Using {} balanced threads for Async XP Orbs (budget={}, targetPerThread={}%, minOrbs={}, parallelMerge={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                minOrbsForParallel,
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
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".xp-orbs.enabled", newEnabled);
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
            AsyncExperienceExecutor old = executor;
            executor = new AsyncExperienceExecutor(resolvedThreads, resolvedBudget);
            if (old != null) {
                old.shutdown();
            }
            LeafConfig.LOGGER.info(
                "Switched Async XP Orbs to {} worker thread(s) with budget={} ({}%/thread, config={})",
                resolvedThreads,
                resolvedBudget,
                SlotRotatingPool.targetPercentPerThread(resolvedThreads, resolvedBudget),
                requestedThreads
            );
        }
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".xp-orbs.threads", threads);
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".xp-orbs.budget-threads", budgetThreads);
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
            LeafConfig.LOGGER.error("Failed to save async xp setting '{}' to leaf-global.yml", path, e);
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
        enabled = config.getBoolean(getBasePath() + ".enabled", enabled);
        threads = config.getInt(getBasePath() + ".threads", threads);
        budgetThreads = config.getInt(getBasePath() + ".budget-threads", budgetThreads);
        minOrbsForParallel = Math.max(2, config.getInt(getBasePath() + ".min-orbs-for-parallel", minOrbsForParallel));
        parallelMerge = config.getBoolean(getBasePath() + ".parallel-merge", parallelMerge);
        fastEventSkip = config.getBoolean(getBasePath() + ".fast-event-skip", fastEventSkip);

        if (enabled) {
            ensureExecutor();
        } else {
            shutdownExecutor();
        }
    }
}
