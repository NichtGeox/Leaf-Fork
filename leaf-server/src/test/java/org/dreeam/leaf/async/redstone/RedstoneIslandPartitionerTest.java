package org.dreeam.leaf.async.redstone;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.support.environment.Normal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Normal
public class RedstoneIslandPartitionerTest {

    private static RedstoneIslandPartitioner.ChunkWork work(int chunkX, int chunkZ, int weight) {
        return new RedstoneIslandPartitioner.ChunkWork(ChunkPos.asLong(chunkX, chunkZ), chunkX, chunkZ, weight);
    }

    @Test
    void mergesChunksWithinSafetyDistance() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1); // writeHalo=1 -> mergeDistance=3
        List<RedstoneIslandPartitioner.ChunkWork> works = List.of(
            work(0, 0, 10),
            work(3, 0, 20), // |dx|=3 <= mergeDistance(3) => must merge!
            work(0, 2, 15)  // |dz|=2 <= mergeDistance(3) => must merge!
        );

        List<RedstoneIsland> islands = partitioner.partition(works, pos -> true);
        assertEquals(1, islands.size(), "Chunks within safety distance must merge into one island");
        assertEquals(45, islands.get(0).estimatedWeight());
    }

    @Test
    void separatesIndependentChunksWithNonOverlappingOwnedHalos() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1); // writeHalo=1 -> mergeDistance=3
        List<RedstoneIslandPartitioner.ChunkWork> works = List.of(
            work(0, 0, 10),
            work(4, 0, 25), // |dx|=4 > 3 => disjoint islands with 1-chunk unowned buffer at x=2
            work(0, 4, 5)
        );

        List<RedstoneIsland> islands = partitioner.partition(works, pos -> true);
        assertEquals(3, islands.size(), "Chunks separated by >3 chunks must form 3 independent islands");

        // Verify LPT descending weight order
        assertEquals(25, islands.get(0).estimatedWeight());
        assertEquals(10, islands.get(1).estimatedWeight());
        assertEquals(5, islands.get(2).estimatedWeight());

        // Verify owned chunk halos have zero overlap
        LongOpenHashSet seenOwned = new LongOpenHashSet();
        for (RedstoneIsland island : islands) {
            var it = island.ownedChunks().iterator();
            while (it.hasNext()) {
                long chunkKey = it.nextLong();
                assertTrue(seenOwned.add(chunkKey), "Owned chunk " + chunkKey + " overlapped between two islands!");
            }
        }
    }

    @Test
    void transitiveChainMergesIntoSingleIsland() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1);
        List<RedstoneIslandPartitioner.ChunkWork> works = List.of(
            work(0, 0, 5),
            work(3, 0, 5),
            work(6, 0, 5)
        );

        List<RedstoneIsland> islands = partitioner.partition(works, pos -> true);
        assertEquals(1, islands.size());
        assertEquals(15, islands.get(0).estimatedWeight());
    }

    @Test
    void excludesUnloadedChunksFromOwnedHalos() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1);
        long unloadedChunk = ChunkPos.asLong(1, 0);
        List<RedstoneIslandPartitioner.ChunkWork> works = List.of(work(0, 0, 12));

        List<RedstoneIsland> islands = partitioner.partition(works, chunkKey -> chunkKey != unloadedChunk);
        assertEquals(1, islands.size());
        assertFalse(islands.get(0).ownedChunks().contains(unloadedChunk), "Unloaded halo chunks must not be claimed");
        assertTrue(islands.get(0).ownedChunks().contains(ChunkPos.asLong(0, 0)));
    }

    @Test
    void handlesManyScatteredIslandsEfficiently() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(1);
        List<RedstoneIslandPartitioner.ChunkWork> works = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            works.add(work(i * 5, 0, i + 1));
        }

        List<RedstoneIsland> islands = partitioner.partition(works, pos -> true);
        assertEquals(100, islands.size());
        assertEquals(100, islands.get(0).estimatedWeight());
        assertEquals(1, islands.get(99).estimatedWeight());
    }

    @Test
    void zeroHaloSeparatesChunksAtDistanceTwoWithReadBuffer() {
        RedstoneIslandPartitioner partitioner = new RedstoneIslandPartitioner(0); // writeHalo=0 -> mergeDistance=1
        assertEquals(1, partitioner.mergeDistance());

        List<RedstoneIslandPartitioner.ChunkWork> works = List.of(
            work(0, 0, 10),
            work(1, 0, 10), // adjacent (|dx|=1) must merge cleanly
            work(3, 0, 25)  // |dx|=2 from chunk (1,0) -> unowned buffer chunk (2,0) between them!
        );

        List<RedstoneIsland> islands = partitioner.partition(works, pos -> true);
        assertEquals(2, islands.size(), "halo=0 should split islands separated by a 1-chunk read buffer");
        assertEquals(25, islands.get(0).estimatedWeight());
        assertEquals(20, islands.get(1).estimatedWeight());
        assertFalse(islands.get(0).ownedChunks().contains(ChunkPos.asLong(2, 0)));
        assertFalse(islands.get(1).ownedChunks().contains(ChunkPos.asLong(2, 0)));
    }
}
