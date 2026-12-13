package org.dreeam.leaf.async.redstone;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.ArrayList;
import java.util.List;

/**
 * Represents a spatially isolated cluster of active redstone chunks plus its safe write halo.
 */
public final class RedstoneIsland {

    private final int id;
    private final long minChunkKey;
    private final LongOpenHashSet ownedChunks;
    private int estimatedWeight;
    private final List<ScheduledTick<Block>> ticks;

    public RedstoneIsland(int id, long minChunkKey, LongOpenHashSet ownedChunks, int estimatedWeight) {
        this.id = id;
        this.minChunkKey = minChunkKey;
        this.ownedChunks = ownedChunks;
        this.estimatedWeight = estimatedWeight;
        this.ticks = new ArrayList<>();
    }

    public int id() {
        return this.id;
    }

    public long minChunkKey() {
        return this.minChunkKey;
    }

    public LongOpenHashSet ownedChunks() {
        return this.ownedChunks;
    }

    public int estimatedWeight() {
        return this.estimatedWeight;
    }

    public void addWeight(int weight) {
        this.estimatedWeight += weight;
    }

    public List<ScheduledTick<Block>> ticks() {
        return this.ticks;
    }

    public void addTick(ScheduledTick<Block> tick) {
        this.ticks.add(tick);
    }
}
