package org.dreeam.leaf.async;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import org.dreeam.leaf.config.modules.opt.ChunkProfilerConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Low-overhead per-chunk CPU load tracker across entities, block entities, and block/fluid/redstone ticks.
 * Thread-local accumulation per world tick thread avoids contention during parallel world ticking.
 */
public final class ChunkLoadProfiler {

    public static final int WINDOW_SIZE = 20;
    private static final double TICK_BUDGET_NANOS = 50_000_000.0D;

    public record ChunkEntry(
        String worldName,
        int chunkX,
        int chunkZ,
        int blockX,
        int blockZ,
        double avgMs,
        double tickImpactPercent,
        double worldSharePercent,
        String dominantCause,
        int dominantPercent,
        int entitySharePercent,
        int blockEntitySharePercent,
        int blockFluidSharePercent
    ) {
        public String formatCoords() {
            return this.worldName + ": " + this.blockX + ", " + this.blockZ + " (C:" + this.chunkX + "," + this.chunkZ + ")";
        }
    }

    private static final AtomicInteger ACTIVE_BAR_VIEWERS = new AtomicInteger();

    public static void setBarViewerCount(int count) {
        ACTIVE_BAR_VIEWERS.set(Math.max(0, count));
    }

    public static boolean isTrackingEnabled() {
        return ChunkProfilerConfig.enabled || ACTIVE_BAR_VIEWERS.get() > 0;
    }

    private static final ThreadLocal<WorldTickAccum> ACTIVE_ACCUM = ThreadLocal.withInitial(WorldTickAccum::new);
    private static final ConcurrentHashMap<String, WorldWindow> WORLD_WINDOWS = new ConcurrentHashMap<>();
    private static volatile @Nullable ChunkEntry globalHottestChunk;
    private static final ConcurrentHashMap<String, List<ChunkEntry>> WORLD_TOP_CHUNKS = new ConcurrentHashMap<>();

    private ChunkLoadProfiler() {
    }

    public static void beginWorldTick() {
        if (!isTrackingEnabled()) {
            return;
        }
        ACTIVE_ACCUM.get().reset();
    }

    public static void recordEntityNanos(long chunkKey, long nanos) {
        if (nanos > 0L && isTrackingEnabled()) {
            ACTIVE_ACCUM.get().addEntity(chunkKey, nanos);
        }
    }

    public static void recordBlockEntityNanos(long chunkKey, long nanos) {
        if (nanos > 0L && isTrackingEnabled()) {
            ACTIVE_ACCUM.get().addBlockEntity(chunkKey, nanos);
        }
    }

    public static void recordBlockFluidNanos(long chunkKey, long nanos) {
        if (nanos > 0L && isTrackingEnabled()) {
            ACTIVE_ACCUM.get().addBlockFluid(chunkKey, nanos);
        }
    }

    public static void finishWorldTick(String worldName) {
        if (worldName == null || worldName.isEmpty() || !isTrackingEnabled()) {
            return;
        }
        WorldTickAccum accum = ACTIVE_ACCUM.get();
        WorldWindow window = WORLD_WINDOWS.computeIfAbsent(worldName, ignored -> new WorldWindow(worldName));
        List<ChunkEntry> top = window.recordFrame(accum);
        WORLD_TOP_CHUNKS.put(worldName, top);
        recomputeGlobalHottest();
    }

    private static void recomputeGlobalHottest() {
        ChunkEntry best = null;
        for (List<ChunkEntry> entries : WORLD_TOP_CHUNKS.values()) {
            if (entries != null && !entries.isEmpty()) {
                ChunkEntry first = entries.get(0);
                if (best == null || first.avgMs() > best.avgMs()) {
                    best = first;
                }
            }
        }
        globalHottestChunk = best;
    }

    public static @Nullable ChunkEntry getHottestChunk() {
        return globalHottestChunk;
    }

    public static List<ChunkEntry> getTopChunks(@Nullable String worldFilter, int limit) {
        int capped = Math.max(1, limit);
        if (worldFilter != null && !worldFilter.isBlank()) {
            List<ChunkEntry> list = WORLD_TOP_CHUNKS.get(worldFilter);
            if (list == null || list.isEmpty()) {
                return List.of();
            }
            return list.subList(0, Math.min(capped, list.size()));
        }
        List<ChunkEntry> merged = new ArrayList<>();
        for (List<ChunkEntry> list : WORLD_TOP_CHUNKS.values()) {
            if (list != null) {
                merged.addAll(list);
            }
        }
        merged.sort(Comparator.comparingDouble(ChunkEntry::avgMs).reversed());
        return merged.subList(0, Math.min(capped, merged.size()));
    }

    public static void clearForTests() {
        WORLD_WINDOWS.clear();
        WORLD_TOP_CHUNKS.clear();
        globalHottestChunk = null;
    }

    private static final class WorldTickAccum {
        private final Long2IntOpenHashMap indexByChunk = new Long2IntOpenHashMap(128);
        private long[] chunkKeys = new long[128];
        private long[] entityNanos = new long[128];
        private long[] blockEntityNanos = new long[128];
        private long[] blockFluidNanos = new long[128];
        private int count = 0;

        WorldTickAccum() {
            this.indexByChunk.defaultReturnValue(-1);
        }

        void reset() {
            this.indexByChunk.clear();
            this.count = 0;
        }

        private int slotFor(long chunkKey) {
            int idx = this.indexByChunk.get(chunkKey);
            if (idx >= 0) {
                return idx;
            }
            idx = this.count++;
            if (idx >= this.chunkKeys.length) {
                int nextCap = this.chunkKeys.length * 2;
                this.chunkKeys = java.util.Arrays.copyOf(this.chunkKeys, nextCap);
                this.entityNanos = java.util.Arrays.copyOf(this.entityNanos, nextCap);
                this.blockEntityNanos = java.util.Arrays.copyOf(this.blockEntityNanos, nextCap);
                this.blockFluidNanos = java.util.Arrays.copyOf(this.blockFluidNanos, nextCap);
            }
            this.chunkKeys[idx] = chunkKey;
            this.entityNanos[idx] = 0L;
            this.blockEntityNanos[idx] = 0L;
            this.blockFluidNanos[idx] = 0L;
            this.indexByChunk.put(chunkKey, idx);
            return idx;
        }

        void addEntity(long chunkKey, long nanos) {
            this.entityNanos[slotFor(chunkKey)] += nanos;
        }

        void addBlockEntity(long chunkKey, long nanos) {
            this.blockEntityNanos[slotFor(chunkKey)] += nanos;
        }

        void addBlockFluid(long chunkKey, long nanos) {
            this.blockFluidNanos[slotFor(chunkKey)] += nanos;
        }
    }

    private static final class Frame {
        long[] chunkKeys = new long[64];
        long[] entityNanos = new long[64];
        long[] blockEntityNanos = new long[64];
        long[] blockFluidNanos = new long[64];
        int count = 0;
        long totalNanos = 0L;

        void copyFrom(WorldTickAccum accum) {
            int n = accum.count;
            if (this.chunkKeys.length < n) {
                int cap = Math.max(64, n);
                this.chunkKeys = new long[cap];
                this.entityNanos = new long[cap];
                this.blockEntityNanos = new long[cap];
                this.blockFluidNanos = new long[cap];
            }
            System.arraycopy(accum.chunkKeys, 0, this.chunkKeys, 0, n);
            System.arraycopy(accum.entityNanos, 0, this.entityNanos, 0, n);
            System.arraycopy(accum.blockEntityNanos, 0, this.blockEntityNanos, 0, n);
            System.arraycopy(accum.blockFluidNanos, 0, this.blockFluidNanos, 0, n);
            this.count = n;
            long sum = 0L;
            for (int i = 0; i < n; i++) {
                sum += this.entityNanos[i] + this.blockEntityNanos[i] + this.blockFluidNanos[i];
            }
            this.totalNanos = sum;
        }
    }

    private static final class RollingTotals {
        long entityNanos;
        long blockEntityNanos;
        long blockFluidNanos;

        long total() {
            return this.entityNanos + this.blockEntityNanos + this.blockFluidNanos;
        }
    }

    private static final class WorldWindow {
        private final String worldName;
        private final Frame[] frames = new Frame[WINDOW_SIZE];
        private final Long2ObjectOpenHashMap<RollingTotals> totals = new Long2ObjectOpenHashMap<>(256);
        private int cursor = 0;
        private int filled = 0;
        private long rollingWorldTotalNanos = 0L;

        WorldWindow(String worldName) {
            this.worldName = worldName;
            for (int i = 0; i < WINDOW_SIZE; i++) {
                this.frames[i] = new Frame();
            }
        }

        synchronized List<ChunkEntry> recordFrame(WorldTickAccum accum) {
            Frame slot = this.frames[this.cursor];
            if (this.filled == WINDOW_SIZE) {
                this.rollingWorldTotalNanos -= slot.totalNanos;
                for (int i = 0; i < slot.count; i++) {
                    long key = slot.chunkKeys[i];
                    RollingTotals rt = this.totals.get(key);
                    if (rt != null) {
                        rt.entityNanos -= slot.entityNanos[i];
                        rt.blockEntityNanos -= slot.blockEntityNanos[i];
                        rt.blockFluidNanos -= slot.blockFluidNanos[i];
                        if (rt.total() <= 0L) {
                            this.totals.remove(key);
                        }
                    }
                }
            } else {
                this.filled++;
            }

            slot.copyFrom(accum);
            this.rollingWorldTotalNanos += slot.totalNanos;
            for (int i = 0; i < slot.count; i++) {
                long key = slot.chunkKeys[i];
                RollingTotals rt = this.totals.get(key);
                if (rt == null) {
                    rt = new RollingTotals();
                    this.totals.put(key, rt);
                }
                rt.entityNanos += slot.entityNanos[i];
                rt.blockEntityNanos += slot.blockEntityNanos[i];
                rt.blockFluidNanos += slot.blockFluidNanos[i];
            }

            this.cursor = (this.cursor + 1) % WINDOW_SIZE;
            if (this.totals.isEmpty() || this.filled == 0) {
                return List.of();
            }

            // Pick top 10 heaviest chunks for this world
            List<Long> topKeys = new ArrayList<>(10);
            var it = this.totals.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                var entry = it.next();
                long total = entry.getValue().total();
                if (total <= 0L) {
                    continue;
                }
                long key = entry.getLongKey();
                if (topKeys.size() < 10) {
                    topKeys.add(key);
                    topKeys.sort((a, b) -> Long.compare(this.totals.get(b).total(), this.totals.get(a).total()));
                } else {
                    long lowestTop = this.totals.get(topKeys.get(topKeys.size() - 1)).total();
                    if (total > lowestTop) {
                        topKeys.set(topKeys.size() - 1, key);
                        topKeys.sort((a, b) -> Long.compare(this.totals.get(b).total(), this.totals.get(a).total()));
                    }
                }
            }

            List<ChunkEntry> out = new ArrayList<>(topKeys.size());
            double invWindow = 1.0D / this.filled;
            for (long key : topKeys) {
                RollingTotals rt = this.totals.get(key);
                if (rt == null) {
                    continue;
                }
                long chunkTotal = rt.total();
                double avgNanos = chunkTotal * invWindow;
                double avgMs = avgNanos * 1.0E-6D;
                double tickImpact = (avgNanos / TICK_BUDGET_NANOS) * 100.0D;
                double worldShare = this.rollingWorldTotalNanos > 0L
                    ? ((double) chunkTotal / this.rollingWorldTotalNanos) * 100.0D
                    : 0.0D;

                int entPct = (int) Math.round(((double) rt.entityNanos / chunkTotal) * 100.0D);
                int bePct = (int) Math.round(((double) rt.blockEntityNanos / chunkTotal) * 100.0D);
                int blkPct = Math.max(0, 100 - entPct - bePct);

                String cause;
                int causePct;
                if (rt.entityNanos >= rt.blockEntityNanos && rt.entityNanos >= rt.blockFluidNanos) {
                    cause = "Entities";
                    causePct = entPct;
                } else if (rt.blockEntityNanos >= rt.blockFluidNanos) {
                    cause = "Hopper/BE";
                    causePct = bePct;
                } else {
                    cause = "Blocks/RS";
                    causePct = blkPct;
                }

                int cx = ChunkPos.getX(key);
                int cz = ChunkPos.getZ(key);
                out.add(new ChunkEntry(
                    this.worldName,
                    cx,
                    cz,
                    (cx << 4) + 8,
                    (cz << 4) + 8,
                    avgMs,
                    tickImpact,
                    worldShare,
                    cause,
                    causePct,
                    entPct,
                    bePct,
                    blkPct
                ));
            }
            return out;
        }
    }
}
