package dev.leafcraft.goldleaf.threading;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.lang.reflect.Field;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link LevelTicks#split(int, Long2ReferenceOpenHashMap)} handles both normal region
 * redistribution and orphaned chunk containers whose region section unloaded before split
 * ({@code S-002}, {@code S-004}).
 */
final class LevelTicksSplitSafetyTest {

    @Test
    void splitRedistributesOwnedChunksAndSkipsMissingRegionSectionsWithoutNpe() {
        final int shift = 4; // 16x16 chunks per region section
        final LevelTicks<String> source = new LevelTicks<>(key -> true, null, true);

        final ChunkPos ownedChunk = new ChunkPos(2, 3); // region section (0, 0)
        final BlockPos ownedPos = new BlockPos(ownedChunk.getMinBlockX() + 1, 64, ownedChunk.getMinBlockZ() + 1);
        final LevelChunkTicks<String> ownedContainer = new LevelChunkTicks<>();
        ownedContainer.schedule(new ScheduledTick<>("stone", ownedPos, 10L, TickPriority.NORMAL, 1L));
        source.addContainer(ownedChunk, ownedContainer);

        final ChunkPos orphanedChunk = new ChunkPos(64, 64); // region section (4, 4), omitted from split targets
        final BlockPos orphanedPos = new BlockPos(orphanedChunk.getMinBlockX() + 1, 64, orphanedChunk.getMinBlockZ() + 1);
        final LevelChunkTicks<String> orphanedContainer = new LevelChunkTicks<>();
        orphanedContainer.schedule(new ScheduledTick<>("water", orphanedPos, 12L, TickPriority.NORMAL, 2L));
        source.addContainer(orphanedChunk, orphanedContainer);

        final LevelTicks<String> targetRegion = new LevelTicks<>(key -> true, null, true);
        final Long2ReferenceOpenHashMap<LevelTicks<String>> regionToData = new Long2ReferenceOpenHashMap<>();
        regionToData.put(CoordinateUtils.getChunkKey(0, 0), targetRegion);

        assertDoesNotThrow(() -> source.split(shift, regionToData));

        assertTrue(targetRegion.hasScheduledTick(ownedPos, "stone"), "Owned region chunk ticks must migrate");
        assertFalse(targetRegion.hasScheduledTick(orphanedPos, "water"), "Orphaned chunk ticks must not corrupt other regions");
        assertEquals(1, targetRegion.count());
        // Adding another tick to the detached orphaned container must not NPE on null world callback (S-002)
        assertDoesNotThrow(() ->
            orphanedContainer.schedule(new ScheduledTick<>("water", orphanedPos, 1L, TickPriority.EXTREMELY_HIGH, 3L))
        );
    }

    @Test
    void mergeAndSplitDrainSourceMapsPreventingStaleCrossRegionContainerAliasing() throws Exception {
        final Field containersField = LevelTicks.class.getDeclaredField("allContainers");
        final Field nextTickField = LevelTicks.class.getDeclaredField("nextTickForContainer");
        containersField.setAccessible(true);
        nextTickField.setAccessible(true);

        final LevelTicks<String> mergedSource = new LevelTicks<>(key -> true, null, true);
        final LevelTicks<String> mergedTarget = new LevelTicks<>(key -> true, null, true);
        final ChunkPos pos = new ChunkPos(-104, 115);
        final LevelChunkTicks<String> container = new LevelChunkTicks<>();
        mergedSource.addContainer(pos, container);

        mergedSource.merge(mergedTarget, 0L);

        assertTrue(mergedSource.isEmpty(), "LevelTicks#isEmpty must report true after merge drains source maps");
        assertTrue(
            ((Long2ObjectMap<?>) containersField.get(mergedSource)).isEmpty(),
            "LevelTicks#merge must clear source allContainers so retired shells cannot alias live containers"
        );
        assertTrue(
            ((Long2LongMap) nextTickField.get(mergedSource)).isEmpty(),
            "LevelTicks#merge must clear source nextTickForContainer"
        );

        final LevelTicks<String> splitSource = new LevelTicks<>(key -> true, null, false);
        final LevelTicks<String> splitTarget = new LevelTicks<>(key -> true, null, false);
        final ChunkPos owned = new ChunkPos(2, 3);
        final LevelChunkTicks<String> splitContainer = new LevelChunkTicks<>();
        splitContainer.schedule(new ScheduledTick<>("water", new BlockPos(33, 64, 49), 5L, TickPriority.NORMAL, 1L));
        splitSource.addContainer(owned, splitContainer);

        final Long2ReferenceOpenHashMap<LevelTicks<String>> regionToData = new Long2ReferenceOpenHashMap<>();
        regionToData.put(CoordinateUtils.getChunkKey(0, 0), splitTarget);
        splitSource.split(4, regionToData);

        assertTrue(splitSource.isEmpty(), "LevelTicks#isEmpty must report true after split drains source maps");
        assertTrue(
            ((Long2ObjectMap<?>) containersField.get(splitSource)).isEmpty(),
            "LevelTicks#split must clear source allContainers after migrating entries"
        );
        assertTrue(
            ((Long2LongMap) nextTickField.get(splitSource)).isEmpty(),
            "LevelTicks#split must clear source nextTickForContainer after migrating entries"
        );
    }
}
