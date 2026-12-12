package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.leafcraft.goldleaf.compute.ConfinedMobEpochFolder;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Parity tests for tight-heap lossless allocation trims and periodic native RSS trim
 * ({@code goldleaf-ADR-037}, {@code goldleaf-ADR-038}).
 *
 * @governedBy goldleaf-ADR-037, goldleaf-ADR-038
 * @trace S-002, S-004, S-005
 */
final class TightHeapAllocationParityTest {

    @Test
    @DisplayName("Heightmap on-demand bitpack matches vanilla SimpleBitStorage bit-for-bit across all 256 columns")
    void heightmapOnDemandBitpackMatchesVanillaBitExactly() {
        final ChunkAccess chunk = mock(ChunkAccess.class);
        when(chunk.getMinY()).thenReturn(-64);
        when(chunk.getHeight()).thenReturn(384);
        when(chunk.getPos()).thenReturn(new ChunkPos(3, -5));

        final Heightmap hm = new Heightmap(chunk, Heightmap.Types.WORLD_SURFACE);
        final int bits = Mth.ceillog2(384 + 1);
        final SimpleBitStorage expected = new SimpleBitStorage(bits, 256);

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                final int rel = ((x * 17 + z * 23) % 385);
                final int worldY = -64 + rel;
                hm.paper$setHeightBulk(x, z, worldY);
                expected.set(x | (z << 4), rel);
                assertEquals(worldY, hm.getFirstAvailable(x, z));
            }
        }

        final long[] raw = hm.getRawData();
        assertArrayEquals(expected.getRaw(), raw);

        // Round-trip setRawData -> getFirstAvailable + copyFrom + GPU rel heights
        final Heightmap restored = new Heightmap(chunk, Heightmap.Types.WORLD_SURFACE);
        restored.setRawData(chunk, Heightmap.Types.WORLD_SURFACE, raw);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                assertEquals(hm.getFirstAvailable(x, z), restored.getFirstAvailable(x, z));
            }
        }
        assertArrayEquals(raw, restored.getRawData());

        final Heightmap copied = new Heightmap(chunk, Heightmap.Types.WORLD_SURFACE);
        copied.goldleaf$copyFrom(hm);
        assertArrayEquals(raw, copied.getRawData());

        final ByteBuffer gpuBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 256; i++) {
            gpuBuf.putShort(i << 1, (short) ((i * 3) % 385));
        }
        final Heightmap gpuHm = new Heightmap(chunk, Heightmap.Types.MOTION_BLOCKING);
        gpuHm.goldleaf$installFromGpuRelHeights(gpuBuf, 0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                final int idx = x | (z << 4);
                assertEquals(-64 + ((idx * 3) % 385), gpuHm.getFirstAvailable(x, z));
            }
        }
    }

    @Test
    @DisplayName("Lazy LevelChunkTicks handles empty and scheduled states identically to eager queues")
    void lazyLevelChunkTicksParity() {
        final LevelChunkTicks<String> empty = new LevelChunkTicks<>();
        assertNull(empty.peek());
        assertNull(empty.poll());
        assertEquals(0, empty.count());
        assertFalse(empty.hasScheduledTick(BlockPos.ZERO, "stone"));
        assertFalse(empty.moonrise$isDirty(100L));
        assertTrue(empty.pack(100L).isEmpty());
        empty.offsetTicks(50L);
        empty.removeIf(t -> true);
        assertEquals(0L, empty.getAll().count());

        final ScheduledTick<String> t1 = new ScheduledTick<>("stone", new BlockPos(1, 64, 2), 120L, TickPriority.NORMAL, 1L);
        final ScheduledTick<String> t2 = new ScheduledTick<>("water", new BlockPos(3, 64, 4), 110L, TickPriority.HIGH, 2L);
        empty.schedule(t1);
        empty.schedule(t1); // duplicate ignored
        empty.schedule(t2);
        assertEquals(2, empty.count());
        assertTrue(empty.hasScheduledTick(new BlockPos(1, 64, 2), "stone"));
        assertTrue(empty.moonrise$isDirty(100L));
        assertEquals(t2, empty.peek());

        final List<SavedTick<String>> packed = empty.pack(100L);
        assertEquals(2, packed.size());

        empty.offsetTicks(10L);
        final ScheduledTick<String> polled = empty.poll();
        assertEquals(120L, polled.triggerTick());
        assertEquals(1, empty.count());

        final LevelChunkTicks<String> fromSaved = new LevelChunkTicks<>(packed);
        assertEquals(2, fromSaved.count());
        assertTrue(fromSaved.hasScheduledTick(new BlockPos(1, 64, 2), "stone"));
        fromSaved.unpack(100L);
        assertEquals(2, fromSaved.count());
    }

    @Test
    @DisplayName("GoalSelector compact capacity and ConfinedMobEpochFolder zero-alloc path preserve exact behavior")
    void goalSelectorAndConfinedMobZeroAllocParity() {
        final GoalSelector selector = new GoalSelector(0);
        assertTrue(selector.getAvailableGoals().isEmpty());
        selector.addGoal(1, new Goal() {
            @Override
            public boolean canUse() {
                return false;
            }
        });
        assertEquals(1, selector.getAvailableGoals().size());

        final ConfinedMobEpochFolder folder = new ConfinedMobEpochFolder(
            new ConfinedMobEpochFolder.Config(true, 3, 20)
        );
        final ConfinedMobEpochFolder.FoldState state = new ConfinedMobEpochFolder.FoldState();
        final int[] scratch = new int[ConfinedMobEpochFolder.MAX_WATCHED_SECTIONS];
        for (int i = 0; i < scratch.length; i++) {
            scratch[i] = 10 + i;
        }
        assertFalse(folder.evaluateAndMaybeFoldZeroAlloc(state, true, true, true, true, 1, 2, 4, scratch, 27, 100L, 10L));
        assertFalse(folder.evaluateAndMaybeFoldZeroAlloc(state, true, true, true, true, 1, 2, 4, scratch, 27, 100L, 11L));
        assertTrue(folder.evaluateAndMaybeFoldZeroAlloc(state, true, true, true, true, 1, 2, 4, scratch, 27, 100L, 12L));
        assertFalse(folder.shouldWakeImmediately(state, scratch, false, 15L));

        scratch[13]++;
        assertTrue(folder.shouldWakeImmediately(state, scratch, false, 16L));
        assertFalse(state.isFolded());
    }

    @Test
    @DisplayName("GoldLeafSectionLifecycleManager periodic maintenance triggers low-frequency native heap trim even with zero slab frees")
    void periodicArenaMaintenanceTriggersNativeTrimFallback() {
        if (!NativeOffHeapAllocator.isNativeTrimSupported()) {
            return;
        }
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(256 * 1024, 1024L * 1024L, 1);
        final GoldLeafConfig cfg = GoldLeafConfig.defaults();
        NativeOffHeapAllocator.trimNativeHeapNow();
        final long beforeTrims = NativeOffHeapAllocator.totalNativeTrims();
        try {
            final long futureNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L);
            GoldLeafSectionLifecycleManager.runArenaMaintenancePass(arena, cfg, futureNanos);
            assertTrue(
                NativeOffHeapAllocator.totalNativeTrims() > beforeTrims,
                "Periodic maintenance pass must run malloc_trim fallback after 30s interval even when internal slab frees == 0"
            );
        } finally {
            NativeOffHeapAllocator.trimNativeHeapNow();
        }
    }
}
