package org.dreeam.leaf.async;

import net.minecraft.world.level.ChunkPos;
import org.bukkit.support.environment.Normal;
import org.dreeam.leaf.config.modules.opt.ChunkProfilerConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@Normal
public class ChunkLoadProfilerTest {

    @Test
    void tracksHottestChunksCausesAndEvictsOldWindowFrames() {
        boolean prev = ChunkProfilerConfig.enabled;
        try {
            ChunkProfilerConfig.enabled = true;
            ChunkLoadProfiler.clearForTests();

            long hotKey = ChunkPos.asLong(10, -4);
            long mildKey = ChunkPos.asLong(0, 0);

            ChunkLoadProfiler.beginWorldTick();
            ChunkLoadProfiler.recordEntityNanos(hotKey, 15_000_000L);
            ChunkLoadProfiler.recordBlockEntityNanos(hotKey, 5_000_000L);
            ChunkLoadProfiler.recordBlockFluidNanos(mildKey, 2_000_000L);
            ChunkLoadProfiler.finishWorldTick("world");

            ChunkLoadProfiler.beginWorldTick();
            ChunkLoadProfiler.recordBlockEntityNanos(ChunkPos.asLong(2, 3), 25_000_000L);
            ChunkLoadProfiler.finishWorldTick("world_nether");

            ChunkLoadProfiler.ChunkEntry hottest = ChunkLoadProfiler.getHottestChunk();
            assertNotNull(hottest);
            assertEquals("world_nether", hottest.worldName());
            assertEquals(2, hottest.chunkX());
            assertEquals(3, hottest.chunkZ());
            assertEquals(40, hottest.blockX());
            assertEquals(56, hottest.blockZ());
            assertEquals("Hopper/BE", hottest.dominantCause());
            assertEquals(100, hottest.dominantPercent());
            assertEquals(50.0D, hottest.tickImpactPercent(), 0.01D);

            List<ChunkLoadProfiler.ChunkEntry> worldTop = ChunkLoadProfiler.getTopChunks("world", 5);
            assertEquals(2, worldTop.size());
            assertEquals(10, worldTop.get(0).chunkX());
            assertEquals("Entities", worldTop.get(0).dominantCause());
            assertEquals(75, worldTop.get(0).entitySharePercent());

            // Advance 20 empty ticks on world_nether to evict old frame cleanly
            for (int i = 0; i < ChunkLoadProfiler.WINDOW_SIZE; i++) {
                ChunkLoadProfiler.beginWorldTick();
                ChunkLoadProfiler.finishWorldTick("world_nether");
            }

            assertEquals("world", ChunkLoadProfiler.getHottestChunk().worldName());
        } finally {
            ChunkLoadProfiler.clearForTests();
            ChunkProfilerConfig.enabled = prev;
        }
    }
}
