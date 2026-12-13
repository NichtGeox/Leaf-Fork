package org.dreeam.leaf.async.redstone;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.LongPredicate;

/**
 * Partitions active redstone chunks into spatially disjoint islands using Union-Find.
 * Two active chunks are merged whenever their Chebyshev chunk distance is {@code <= 2 * writeHaloChunks + 1},
 * ensuring a minimum 1-chunk unmodified buffer between any two islands' write halos.
 */
public final class RedstoneIslandPartitioner {

    public record ChunkWork(long chunkKey, int chunkX, int chunkZ, int weight) {
    }

    private final int writeHaloChunks;
    private final int mergeDistance;

    public RedstoneIslandPartitioner(int writeHaloChunks) {
        this.writeHaloChunks = Math.max(0, writeHaloChunks);
        this.mergeDistance = 2 * this.writeHaloChunks + 1;
    }

    public int writeHaloChunks() {
        return this.writeHaloChunks;
    }

    public int mergeDistance() {
        return this.mergeDistance;
    }

    public List<RedstoneIsland> partition(List<ChunkWork> works, LongPredicate isChunkLoaded) {
        int n = works.size();
        if (n == 0) {
            return Collections.emptyList();
        }
        if (n == 1) {
            ChunkWork single = works.get(0);
            LongOpenHashSet owned = new LongOpenHashSet((2 * this.writeHaloChunks + 1) * (2 * this.writeHaloChunks + 1));
            addHaloChunks(owned, single.chunkX(), single.chunkZ(), isChunkLoaded);
            return List.of(new RedstoneIsland(0, single.chunkKey(), owned, single.weight()));
        }

        int[] parent = new int[n];
        int[] rank = new int[n];
        Long2IntOpenHashMap chunkToIndex = new Long2IntOpenHashMap(n * 2);
        chunkToIndex.defaultReturnValue(-1);

        for (int i = 0; i < n; i++) {
            parent[i] = i;
            chunkToIndex.put(works.get(i).chunkKey(), i);
        }

        // O(N * (2*mergeDistance + 1)^2) spatial neighborhood merge via packed ChunkPos lookup
        for (int i = 0; i < n; i++) {
            ChunkWork work = works.get(i);
            int cx = work.chunkX();
            int cz = work.chunkZ();
            for (int dx = -this.mergeDistance; dx <= this.mergeDistance; dx++) {
                for (int dz = -this.mergeDistance; dz <= this.mergeDistance; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    int neighborIdx = chunkToIndex.get(ChunkPos.asLong(cx + dx, cz + dz));
                    if (neighborIdx > i) {
                        union(parent, rank, i, neighborIdx);
                    }
                }
            }
        }

        Int2ObjectOpenHashMap<RedstoneIsland> byRoot = new Int2ObjectOpenHashMap<>(n);
        List<RedstoneIsland> islands = new ArrayList<>();
        int nextId = 0;

        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            ChunkWork work = works.get(i);
            RedstoneIsland island = byRoot.get(root);
            if (island == null) {
                LongOpenHashSet owned = new LongOpenHashSet();
                addHaloChunks(owned, work.chunkX(), work.chunkZ(), isChunkLoaded);
                island = new RedstoneIsland(nextId++, work.chunkKey(), owned, work.weight());
                byRoot.put(root, island);
                islands.add(island);
            } else {
                island.addWeight(work.weight());
                addHaloChunks(island.ownedChunks(), work.chunkX(), work.chunkZ(), isChunkLoaded);
            }
        }

        // Longest Processing Time First (LPT) order so large networks start immediately on workers
        islands.sort((a, b) -> {
            int cmp = Integer.compare(b.estimatedWeight(), a.estimatedWeight());
            return cmp != 0 ? cmp : Long.compare(a.minChunkKey(), b.minChunkKey());
        });
        return islands;
    }

    private void addHaloChunks(LongOpenHashSet owned, int centerX, int centerZ, LongPredicate isChunkLoaded) {
        for (int dx = -this.writeHaloChunks; dx <= this.writeHaloChunks; dx++) {
            for (int dz = -this.writeHaloChunks; dz <= this.writeHaloChunks; dz++) {
                long key = ChunkPos.asLong(centerX + dx, centerZ + dz);
                if (isChunkLoaded.test(key)) {
                    owned.add(key);
                }
            }
        }
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void union(int[] parent, int[] rank, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra == rb) {
            return;
        }
        if (rank[ra] < rank[rb]) {
            parent[ra] = rb;
        } else if (rank[ra] > rank[rb]) {
            parent[rb] = ra;
        } else {
            parent[rb] = ra;
            rank[ra]++;
        }
    }
}
