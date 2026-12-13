package org.dreeam.leaf.config.modules.async;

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
            executor = new AsyncItemExecutor(resolvedThreads);
            LeafConfig.LOGGER.info(
                "Using {} balanced threads for Async Items (minItems={}, parallelMerge={})",
                resolvedThreads,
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
        threads = requestedThreads;
        int resolvedThreads = resolveThreadCount(requestedThreads);
        if (enabled) {
            AsyncItemExecutor old = executor;
            executor = new AsyncItemExecutor(resolvedThreads);
            if (old != null) {
                old.shutdown();
            }
            LeafConfig.LOGGER.info("Switched Async Items to {} balanced thread(s) (config={})", resolvedThreads, requestedThreads);
        }
        persistConfig(EnumConfigCategory.ASYNC.getBaseKeyName() + ".items.threads", requestedThreads);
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
        minItemsForParallel = Math.max(1, config.getInt(getBasePath() + ".min-items-for-parallel", minItemsForParallel));
        parallelMerge = config.getBoolean(getBasePath() + ".parallel-merge", parallelMerge);
        fastEventSkip = config.getBoolean(getBasePath() + ".fast-event-skip", fastEventSkip);

        if (enabled) {
            ensureExecutor();
        }
    }
}
