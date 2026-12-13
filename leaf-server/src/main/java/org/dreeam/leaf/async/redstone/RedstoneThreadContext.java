package org.dreeam.leaf.async.redstone;

import alternate.current.wire.WireHandler;
import io.papermc.paper.redstone.RedstoneWireTurbo;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-worker thread context used during parallel island redstone execution.
 * Isolates mutable redstone helpers (WireHandler, NeighborUpdater) and coalesces non-thread-safe
 * side effects into deduplicated primitive buffers for fast main-thread flushing at the tick barrier.
 */
public final class RedstoneThreadContext {

    public static final class PendingBlockUpdate {
        private final BlockState oldState;
        private BlockState newState;
        private int flags;

        PendingBlockUpdate(BlockState oldState, BlockState newState, int flags) {
            this.oldState = oldState;
            this.newState = newState;
            this.flags = flags;
        }

        void update(BlockState newState, int flags) {
            this.newState = newState;
            this.flags |= flags;
        }

        public BlockState oldState() {
            return this.oldState;
        }

        public BlockState newState() {
            return this.newState;
        }

        public int flags() {
            return this.flags;
        }
    }

    private static final ThreadLocal<@Nullable RedstoneThreadContext> CURRENT = new ThreadLocal<>();

    // Per-thread cached NMS helpers keyed by ServerLevel (typically 1-3 worlds, 1-entry inline fast-path)
    private static final ThreadLocal<WorkerCaches> WORKER_CACHES = ThreadLocal.withInitial(WorkerCaches::new);

    private @Nullable ServerLevel level;
    private @Nullable RedstoneIsland island;
    private final List<Runnable> deferredActions = new ArrayList<>(32);
    private final List<ScheduledTick<Block>> deferredScheduledTicks = new ArrayList<>(16);
    private final List<BlockEventData> deferredBlockEvents = new ArrayList<>(8);
    private final LongOpenHashSet deferredClientBlockChanges = new LongOpenHashSet(32);
    private final LongOpenHashSet deferredLightChecks = new LongOpenHashSet(16);
    private final Long2ObjectOpenHashMap<PendingBlockUpdate> deferredBlockUpdates = new Long2ObjectOpenHashMap<>(16);
    private final it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet<ScheduledTick<?>> alreadyRunTicks =
        new it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH);

    public static @Nullable RedstoneThreadContext current() {
        return CURRENT.get();
    }

    public static boolean isActiveFor(Object targetLevel) {
        RedstoneThreadContext ctx = CURRENT.get();
        return ctx != null && (ctx.level == targetLevel || ctx.level == null);
    }

    public static @Nullable RedstoneThreadContext enter(@Nullable ServerLevel level, RedstoneIsland island) {
        return enter(new RedstoneThreadContext(), level, island);
    }

    static @Nullable RedstoneThreadContext enter(RedstoneThreadContext ctx, @Nullable ServerLevel level, RedstoneIsland island) {
        RedstoneThreadContext prev = CURRENT.get();
        ctx.level = level;
        ctx.island = island;
        CURRENT.set(ctx);
        return prev;
    }

    public static void exit(@Nullable RedstoneThreadContext prev) {
        if (prev == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(prev);
        }
    }

    public @Nullable ServerLevel level() {
        return this.level;
    }

    public @Nullable RedstoneIsland island() {
        return this.island;
    }

    public boolean canWriteBlock(BlockPos pos) {
        return this.island != null && this.island.ownedChunks().contains(ChunkPos.asLong(pos));
    }

    public boolean canWriteChunk(int chunkX, int chunkZ) {
        return this.island != null && this.island.ownedChunks().contains(ChunkPos.asLong(chunkX, chunkZ));
    }

    public WireHandler getWireHandler(ServerLevel serverLevel) {
        return WORKER_CACHES.get().getWireHandler(serverLevel);
    }

    public CollectingNeighborUpdater getNeighborUpdater(ServerLevel serverLevel) {
        return WORKER_CACHES.get().getNeighborUpdater(serverLevel);
    }

    public RedstoneWireTurbo getRedstoneWireTurbo() {
        return WORKER_CACHES.get().getRedstoneWireTurbo();
    }

    public RandomSource random() {
        return WORKER_CACHES.get().random;
    }

    public void deferAction(Runnable action) {
        this.deferredActions.add(action);
    }

    public void deferScheduledTick(ScheduledTick<Block> tick) {
        this.deferredScheduledTicks.add(tick);
    }

    public void deferBlockEvent(BlockEventData data) {
        this.deferredBlockEvents.add(data);
    }

    public void deferClientBlockChange(BlockPos pos) {
        this.deferredClientBlockChanges.add(pos.asLong());
    }

    public void deferLightCheck(BlockPos pos) {
        this.deferredLightChecks.add(pos.asLong());
    }

    public void deferBlockUpdate(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
        long key = pos.asLong();
        PendingBlockUpdate existing = this.deferredBlockUpdates.get(key);
        if (existing != null) {
            existing.update(newState, flags);
        } else {
            this.deferredBlockUpdates.put(key, new PendingBlockUpdate(oldState, newState, flags));
        }
    }

    public int deferredClientBlockChangeCount() {
        return this.deferredClientBlockChanges.size();
    }

    public int deferredLightCheckCount() {
        return this.deferredLightChecks.size();
    }

    public int deferredBlockUpdateCount() {
        return this.deferredBlockUpdates.size();
    }

    public @Nullable PendingBlockUpdate getDeferredBlockUpdate(long packedPos) {
        return this.deferredBlockUpdates.get(packedPos);
    }

    public void markTickRun(ScheduledTick<Block> tick) {
        this.alreadyRunTicks.add(tick);
    }

    public boolean hasTickAlreadyRun(BlockPos pos, Block block) {
        return !this.alreadyRunTicks.isEmpty() && this.alreadyRunTicks.contains(ScheduledTick.probe(block, pos));
    }

    public void flushMainThread(@Nullable ServerLevel targetLevel) {
        if (targetLevel != null) {
            for (int i = 0, len = this.deferredScheduledTicks.size(); i < len; i++) {
                targetLevel.getBlockTicks().schedule(this.deferredScheduledTicks.get(i));
            }
            for (int i = 0, len = this.deferredBlockEvents.size(); i < len; i++) {
                BlockEventData data = this.deferredBlockEvents.get(i);
                targetLevel.blockEvent(data.pos(), data.block(), data.paramA(), data.paramB());
            }

            if (!this.deferredClientBlockChanges.isEmpty() || !this.deferredLightChecks.isEmpty() || !this.deferredBlockUpdates.isEmpty()) {
                BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
                var chunkSource = targetLevel.getChunkSource();

                if (!this.deferredClientBlockChanges.isEmpty()) {
                    var it = this.deferredClientBlockChanges.iterator();
                    while (it.hasNext()) {
                        mutablePos.set(it.nextLong());
                        chunkSource.blockChanged(mutablePos);
                    }
                }
                if (!this.deferredLightChecks.isEmpty()) {
                    var lightEngine = chunkSource.getLightEngine();
                    var it = this.deferredLightChecks.iterator();
                    while (it.hasNext()) {
                        mutablePos.set(it.nextLong());
                        lightEngine.checkBlock(mutablePos);
                    }
                }
                if (!this.deferredBlockUpdates.isEmpty()) {
                    var it = this.deferredBlockUpdates.long2ObjectEntrySet().fastIterator();
                    while (it.hasNext()) {
                        var entry = it.next();
                        mutablePos.set(entry.getLongKey());
                        PendingBlockUpdate upd = entry.getValue();
                        targetLevel.sendBlockUpdated(mutablePos, upd.oldState, upd.newState, upd.flags);
                    }
                }
            }
        }
        for (int i = 0, len = this.deferredActions.size(); i < len; i++) {
            this.deferredActions.get(i).run();
        }
        clear();
    }

    public void clear() {
        this.deferredScheduledTicks.clear();
        this.deferredBlockEvents.clear();
        this.deferredClientBlockChanges.clear();
        this.deferredLightChecks.clear();
        this.deferredBlockUpdates.clear();
        this.deferredActions.clear();
        this.alreadyRunTicks.clear();
        this.level = null;
        this.island = null;
    }

    private static final class WorkerCaches {
        private final RandomSource random = RandomSource.create();
        private @Nullable RedstoneWireTurbo wireTurbo;
        private @Nullable ServerLevel lastLevel;
        private @Nullable WireHandler lastWireHandler;
        private @Nullable CollectingNeighborUpdater lastNeighborUpdater;
        private @Nullable Map<ServerLevel, WireHandler> extraWireHandlers;
        private @Nullable Map<ServerLevel, CollectingNeighborUpdater> extraNeighborUpdaters;

        RedstoneWireTurbo getRedstoneWireTurbo() {
            if (this.wireTurbo == null) {
                this.wireTurbo = new RedstoneWireTurbo((RedStoneWireBlock) Blocks.REDSTONE_WIRE);
            }
            return this.wireTurbo;
        }

        WireHandler getWireHandler(ServerLevel level) {
            if (this.lastLevel == level && this.lastWireHandler != null) {
                return this.lastWireHandler;
            }
            if (this.lastLevel == null) {
                this.lastLevel = level;
                this.lastWireHandler = new WireHandler(level);
                return this.lastWireHandler;
            }
            if (this.extraWireHandlers == null) {
                this.extraWireHandlers = new IdentityHashMap<>(4);
            }
            return this.extraWireHandlers.computeIfAbsent(level, WireHandler::new);
        }

        CollectingNeighborUpdater getNeighborUpdater(ServerLevel level) {
            if (this.lastLevel == level && this.lastNeighborUpdater != null) {
                return this.lastNeighborUpdater;
            }
            if (this.lastLevel == null) {
                this.lastLevel = level;
                this.lastNeighborUpdater = new CollectingNeighborUpdater(level, level.getServer().getMaxChainedNeighborUpdates());
                return this.lastNeighborUpdater;
            }
            if (this.extraNeighborUpdaters == null) {
                this.extraNeighborUpdaters = new IdentityHashMap<>(4);
            }
            return this.extraNeighborUpdaters.computeIfAbsent(
                level,
                lvl -> new CollectingNeighborUpdater(lvl, lvl.getServer().getMaxChainedNeighborUpdates())
            );
        }
    }
}
