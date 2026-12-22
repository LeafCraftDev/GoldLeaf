package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

/**
 * Verifies heap-envelope auto-scaling, unified off-heap slab budgeting, idle-slab TTL eviction,
 * lock-free sparse-slab evacuation (defrag), byte-bounded {@link LcaChunkResidencyCache} eviction,
 * and outer-ring generated compaction policy so low-RAM hosts (e.g. Raspberry Pi 4B {@code -Xmx512M})
 * stay within predictable memory envelopes ({@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
 */
@VanillaFeature
final class StorageMemoryEnvelopeTest {

    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    @Test
    void readCacheIsEliminatedAcrossAllHeapEnvelopesAndOverrides() {
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(-1, 512L * MIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(-1, 1L * GIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(-1, 4L * GIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(-1, 8L * GIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(0, 8L * GIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(100, 8L * GIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveReadCacheSlotsForConfig(4, 512L * MIB));
        assertEquals(0L, GoldLeafOffHeapBlockSectionBacking.threadReadCachePromoteCountForTest());

        // Read-triggered HOT_MUTABLE promotion stays disabled below 1 GiB max heap
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveHotPromoteReadThresholdForConfig(2048, 512L * MIB));
        assertEquals(0, GoldLeafOffHeapBlockSectionBacking.resolveHotPromoteReadThresholdForConfig(0, 4L * GIB));
        assertEquals(2048, GoldLeafOffHeapBlockSectionBacking.resolveHotPromoteReadThresholdForConfig(2048, 1L * GIB));
        assertEquals(2048, GoldLeafOffHeapBlockSectionBacking.resolveHotPromoteReadThresholdForConfig(2048, 4L * GIB));
    }

    @Test
    void pinnedArenaDefaultsAndCapsAutoScaleToHeapEnvelope() {
        assertEquals(4 * 1024 * 1024, GoldLeafActivePinnedArena.resolveDefaultSlabBytesForHeap(512L * MIB));
        assertEquals(2, GoldLeafActivePinnedArena.resolveDefaultMaxPooledSlabsForHeap(512L * MIB));
        assertEquals(64L * MIB, GoldLeafActivePinnedArena.resolveMaxTotalOffHeapBytesForConfig(-1, 512L * MIB));

        assertEquals(8 * 1024 * 1024, GoldLeafActivePinnedArena.resolveDefaultSlabBytesForHeap(4L * GIB));
        assertEquals(4, GoldLeafActivePinnedArena.resolveDefaultMaxPooledSlabsForHeap(4L * GIB));
        assertEquals(384L * MIB, GoldLeafActivePinnedArena.resolveMaxTotalOffHeapBytesForConfig(-1, 4L * GIB));

        assertEquals(8 * 1024 * 1024, GoldLeafActivePinnedArena.resolveDefaultSlabBytesForHeap(8L * GIB));
        assertEquals(8, GoldLeafActivePinnedArena.resolveDefaultMaxPooledSlabsForHeap(8L * GIB));
        assertEquals(1280L * MIB, GoldLeafActivePinnedArena.resolveMaxTotalOffHeapBytesForConfig(-1, 8L * GIB));

        // Unified total-RAM dynamic C budget (goldleaf-ADR-053): expands when Java heap is uncommitted,
        // contracts cleanly as committed Java heap rises, and honors configured floor & 2048 MiB cap.
        assertEquals(
            2048L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 8192, 4928L * MIB, 1024L * MIB, true, false),
            "8G GPU G1 with 1G committed heap should expand C cap up to the 2048 MiB dynamic ceiling"
        );
        assertEquals(
            1708L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 8192, 4928L * MIB, 4500L * MIB, true, false),
            "8G GPU G1 with 4.5G committed heap should contract C cap dynamically to remaining headroom"
        );
        assertEquals(
            1280L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 8192, 4928L * MIB, 4928L * MIB, true, false),
            "8G GPU G1 at full -Xmx commit must retain its 1280 MiB floor"
        );
        assertEquals(
            1216L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 4096, 2048L * MIB, 512L * MIB, true, false),
            "4G GPU G1 with 512M committed heap should expand up to half of usable (4096 - 1664 = 2432 -> 1216M)"
        );
        assertEquals(
            384L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 4096, 2048L * MIB, 2048L * MIB, true, false),
            "4G GPU G1 at full -Xmx commit must retain its 384 MiB floor"
        );
        // ZGC static-shard uses leaner static C floors (256/384/384/512 MiB) matching goldleaf_ram_budget.py 1:1
        assertEquals(
            256L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 4096, 1920L * MIB, 1920L * MIB, false, true),
            "4G CPU ZGC static-shard at full -Xmx commit must retain its 256 MiB floor"
        );
        assertEquals(
            384L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 8192, 5376L * MIB, 5376L * MIB, false, true),
            "8G CPU ZGC static-shard at full -Xmx commit must retain its 384 MiB floor"
        );
        assertEquals(
            512L * MIB,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(-1, 12288, 8960L * MIB, 8960L * MIB, false, true),
            "12G CPU ZGC static-shard at full -Xmx commit must retain its 512 MiB floor"
        );
        assertEquals(
            Long.MAX_VALUE,
            GoldLeafActivePinnedArena.resolveDynamicOffHeapBudgetBytes(0, 8192, 5440L * MIB, 5440L * MIB, true, false),
            "Explicit max-offheap-slab-mb=0 must remain unbounded even when total-ram-limit-mb is set"
        );

        assertEquals(Long.MAX_VALUE, GoldLeafActivePinnedArena.resolveMaxTotalOffHeapBytesForConfig(0, 512L * MIB));
        assertEquals(32L * MIB, GoldLeafActivePinnedArena.resolveMaxTotalOffHeapBytesForConfig(32, 8L * GIB));

        // Dedicated GPU writer-slab headroom (goldleaf-ADR-053): 0 on CPU-only / unbounded / disabled,
        // auto-scaled on GPU hosts, clamped to <= totalBudget / 2.
        assertEquals(0L, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, Long.MAX_VALUE, 2));
        assertEquals(0L, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(0, 384L * MIB, 2));
        assertEquals(0L, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 384L * MIB, 0));
        assertEquals(21L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 64L * MIB, 1));
        assertEquals(42L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 256L * MIB, 1));
        assertEquals(64L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 256L * MIB, 2));
        assertEquals(64L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 384L * MIB, 1));
        assertEquals(64L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 384L * MIB, 2));
        assertEquals(85L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 512L * MIB, 2));
        assertEquals(128L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(-1, 512L * MIB, 4));
        assertEquals(48L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(48, 384L * MIB, 0));
        assertEquals(192L * MIB, GoldLeafActivePinnedArena.resolveGpuWriterHeadroomBytesForConfig(300, 384L * MIB, 2));
    }

    @Test
    void unifiedOffHeapCapAndIdleTtlEvictUnpinnedSlabsCleanly() {
        final int slabBytes = 64 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            slabBytes,
            slabBytes * 4L,
            2,
            slabBytes * 2L
        );

        final GoldLeafActivePinnedArena.ActiveSlab s1 = arena.checkoutWriterSlab(-1, 4096);
        assertEquals(slabBytes, arena.liveOffHeapBytes());
        assertFalse(arena.isOverOffHeapBudget());

        // Retire s1 with zero refs -> enters free pool
        s1.retire();
        assertEquals(slabBytes, arena.pooledOffHeapBytes());
        assertEquals(slabBytes, arena.liveOffHeapBytes());

        // Before TTL expires -> stays pooled
        final long now = System.nanoTime();
        assertEquals(0, arena.evictIdlePooledSlabs(TimeUnit.SECONDS.toNanos(30L), now + TimeUnit.SECONDS.toNanos(5L)));
        assertEquals(slabBytes, arena.pooledOffHeapBytes());

        // After TTL expires -> evicted atomically, liveOffHeapBytes drops to 0
        assertEquals(1, arena.evictIdlePooledSlabs(TimeUnit.SECONDS.toNanos(30L), now + TimeUnit.SECONDS.toNanos(60L)));
        assertEquals(0L, arena.pooledOffHeapBytes());
        assertEquals(0L, arena.liveOffHeapBytes());
        assertTrue(s1.isFreed());
        assertEquals(1L, arena.totalIdleSlabsEvicted());

        // Maintenance pass invokes off-tick native heap trim when idle slabs are evicted
        final GoldLeafActivePinnedArena.ActiveSlab s2 = arena.checkoutWriterSlab(-1, 4096);
        s2.retire();
        final dev.leafcraft.goldleaf.config.GoldLeafConfig cfg = new dev.leafcraft.goldleaf.config.GoldLeafConfig();
        cfg.storage.slabPoolIdleTtlSeconds = 1;
        cfg.storage.slabDefragOccupancyThreshold = 0.0;
        final long trimsBefore = dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalNativeTrims();
        GoldLeafSectionLifecycleManager.runArenaMaintenancePass(
            arena,
            cfg,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(120L)
        );
        assertTrue(s2.isFreed(), "Maintenance pass must evict expired idle slab");
        if (dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.isNativeTrimSupported()) {
            assertTrue(
                dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator.totalNativeTrims() > trimsBefore,
                "Maintenance pass must trigger native heap trim after evicting idle slabs"
            );
        }
    }

    @Test
    void sparseSlabEvacuationMovesLiveSliceLockFreeAndRespectsGatherWritePin() {
        final int slabBytes = 64 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            slabBytes,
            slabBytes * 4L,
            2,
            slabBytes * 4L
        );

        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 7 == 0) ? stoneId : airId;
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final int payLen = encoded.payloadByteLength();
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final int payOff = wireFrame.length - payLen;
        final int[] palIds = encoded.paletteRuntimeIds();
        final BlockState[] palStates = new BlockState[palIds.length];
        for (int i = 0; i < palIds.length; i++) {
            palStates[i] = Block.stateById(palIds[i]);
        }

        final GoldLeafActivePinnedArena.ActiveSlab sparseSlab = arena.checkoutWriterSlab(-1, payLen);
        final int off = sparseSlab.commitBytes(payLen);
        sparseSlab.buffer().put(off, wireFrame, payOff, payLen);
        final GoldLeafOffHeapBlockSectionBacking backing =
            (encoded.blockMode() & 3) == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
                ? GoldLeafOffHeapBlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
                    sparseSlab,
                    sparseSlab.buffer(),
                    off,
                    payLen,
                    encoded.flatBits(),
                    palStates,
                    palIds,
                    "minecraft:overworld"
                )
                : GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    sparseSlab,
                    sparseSlab.buffer(),
                    off,
                    payLen,
                    encoded.curveId(),
                    encoded.blockMode(),
                    encoded.octreeMask64(),
                    palStates,
                    palIds,
                    "minecraft:overworld"
                );
        assertNotNull(backing);
        final byte[] wireBefore = backing.toWireSectionFrameBytes();

        // Retire sparseSlab: occupancy is payload.length / 65536 (~1%) << 25%
        sparseSlab.retire();
        assertTrue(sparseSlab.liveOccupancyRatio() < 0.25);
        assertEquals(1, arena.retiredLiveSlabCount());

        // While gather-write pin is held, evacuation must skip this section (S-002)
        assertTrue(backing.tryPinForGatherWrite());
        try {
            assertEquals(0, arena.evacuateSparseSlabs(0.25, 0L, 64, System.nanoTime()));
            assertSame(sparseSlab, backing.activeSlab());
        } finally {
            backing.releaseGatherWritePin();
        }

        // Once unpinned, evacuation relocates the slice into a fresh slab with bit-exact parity
        final int moved = arena.evacuateSparseSlabs(0.25, 0L, 64, System.nanoTime());
        assertEquals(1, moved);
        assertNotSame(sparseSlab, backing.activeSlab());
        assertEquals(1L, arena.totalSlicesEvacuated());
        assertArrayEquals(wireBefore, backing.toWireSectionFrameBytes());
        for (int i = 0; i < 4096; i++) {
            assertEquals(voxels[i], Block.getId(backing.getByIndex(i)));
        }
    }

    @Test
    void residencyCacheByteBudgetAutoScalesAndEvictsOnlyCleanEntries() {
        assertEquals(8L * MIB, LcaChunkResidencyCache.resolveMaxResidentBytesForConfig(-1, 512L * MIB));
        assertEquals(32L * MIB, LcaChunkResidencyCache.resolveMaxResidentBytesForConfig(-1, 4L * GIB));
        assertEquals(64L * MIB, LcaChunkResidencyCache.resolveMaxResidentBytesForConfig(-1, 8L * GIB));
        assertEquals(0L, LcaChunkResidencyCache.resolveMaxResidentBytesForConfig(0, 8L * GIB));
        assertEquals(12L * MIB, LcaChunkResidencyCache.resolveMaxResidentBytesForConfig(12, 8L * GIB));

        // 1 KiB cap with 400-byte frames -> holds at most 2 chunks
        final RawChunkFrameSnapshot frame400 = new RawChunkFrameSnapshot(
            new byte[400],
            4189,
            -4,
            4,
            400,
            new int[0]
        );
        final LcaChunkResidencyCache cache = new LcaChunkResidencyCache(16, 1000L);
        cache.installBaseFrame(1L, frame400);
        cache.installBaseFrame(2L, frame400);
        assertEquals(2, cache.residentCount());
        assertEquals(800L, cache.residentBytes());

        // Mark chunk 1 dirty so FIFO eviction must skip it and evict clean chunk 2 instead
        assertTrue(cache.recordDirtyVoxel(1L, 0, 5, 1));
        assertNotNull(cache.freezeTickEndSnapshot(1L));

        cache.installBaseFrame(3L, frame400);
        assertEquals(2, cache.residentCount());
        assertEquals(800L, cache.residentBytes());
        assertNotNull(cache.getReadSnapshot(1L), "Dirty chunk 1 must never be silently evicted");
        assertNull(cache.getReadSnapshot(2L), "Oldest clean chunk 2 should be evicted to stay within byte budget");
        assertNotNull(cache.getReadSnapshot(3L));
        assertTrue(cache.cleanBudgetEvictions() >= 1L);
    }

    @Test
    void outerRingGeneratedCompactionPolicyRespondsToModeHeapAndPressure() {
        // Auto mode: compacts FULL-only outer-ring chunks on constrained heaps (<= 2 GiB)
        // or once live heap occupancy reaches pressureRatio (goldleaf-ADR-037).
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 512L * MIB, 0.20));
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 1L * GIB, 0.20));
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 2L * GIB, 0.20));
        assertFalse(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 4L * GIB, 0.30));
        assertFalse(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 8L * GIB, 0.10));
        assertFalse(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 6L * GIB, 0.69));
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 4L * GIB, 0.70));
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "auto", 0.70, 8L * GIB, 0.72));
        // Explicit modes & legacy flag
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "always", 0.70, 8L * GIB, 0.10));
        assertFalse(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, "off", 0.70, 512L * MIB, 0.90));
        assertFalse(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(false, null, 0.70, 4L * GIB, 0.90));
        assertTrue(GoldLeafSectionLifecycleManager.shouldCompactGeneratedOuterRing(true, "off", 0.70, 8L * GIB, 0.10));
    }

    @Test
    void outerRingReadOnlySuppressesHotReadPromotionWhilePreservingWritePromotionAndRestoresOnTicking() {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final int airId = Block.getId(air);
        final int stoneId = Block.getId(stone);

        // Construct a sparse non-uniform section that encodes in Delta-Roaring mode so hot-read tracking runs
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 64 == 0) ? stoneId : airId;
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final int payLen = encoded.payloadByteLength();
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final int payOff = wireFrame.length - payLen;
        final int[] palIds = encoded.paletteRuntimeIds();
        final BlockState[] palStates = new BlockState[palIds.length];
        for (int i = 0; i < palIds.length; i++) {
            palStates[i] = Block.stateById(palIds[i]);
        }

        final int slabBytes = 64 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            slabBytes,
            slabBytes * 4L,
            2,
            slabBytes * 4L
        );
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, payLen);
        final int off = slab.commitBytes(payLen);
        slab.buffer().put(off, wireFrame, payOff, payLen);

        final GoldLeafOffHeapBlockSectionBacking backing =
            (encoded.blockMode() & 3) == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
                ? GoldLeafOffHeapBlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
                    slab,
                    slab.buffer(),
                    off,
                    payLen,
                    encoded.flatBits(),
                    palStates,
                    palIds,
                    "minecraft:overworld"
                )
                : GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    slab,
                    slab.buffer(),
                    off,
                    payLen,
                    encoded.curveId(),
                    encoded.blockMode(),
                    encoded.octreeMask64(),
                    palStates,
                    palIds,
                    "minecraft:overworld"
                );
        assertNotNull(backing);

        // 1. While outerRingReadOnly is true, repeated reads (> 2048 threshold) must NOT trigger hot-read promotion
        backing.setOuterRingReadOnly(true);
        assertTrue(backing.isOuterRingReadOnly());
        for (int i = 0; i < 2_500; i++) {
            assertEquals(stone, backing.getByIndex(0));
        }
        assertFalse(
            backing.shouldPromoteOnHotRead(),
            "Outer-ring read-only sections must suppress hot-read promotion"
        );
        assertFalse(
            backing.shouldPromoteToOffHeapFlatBitPack(),
            "Outer-ring read-only sections must suppress off-heap FLAT_BITPACK hot-read promotion"
        );

        // 2. Write-triggered compaction/promotion remains active even while outerRingReadOnly is true
        for (int i = 0; i < 128; i++) {
            backing.setByIndex(i, dirt);
        }
        assertTrue(
            backing.shouldCompactActiveDirtyOverlay(),
            "Write-triggered off-heap dirty compaction must remain active on outer-ring sections"
        );
        if (ca.spottedleaf.moonrise.spi.SectionLifecycleSpi.strictActiveLcaEnabled()) {
            assertFalse(
                backing.shouldPromoteToHotMutable(),
                "Strict Mode A must never bail out to Java-heap SimpleBitStorage"
            );
        } else {
            assertTrue(
                backing.shouldPromoteToHotMutable(),
                "Legacy non-strict write-triggered promotion must remain active on outer-ring sections"
            );
        }

        // 3. Clearing outerRingReadOnly (on promotion to BLOCK_TICKING) restores hot-read promotion
        backing.setOuterRingReadOnly(false);
        assertFalse(backing.isOuterRingReadOnly());
        if ((encoded.blockMode() & 3) != GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
            && Runtime.getRuntime().maxMemory() >= GIB) {
            for (int i = 0; i < 2_500; i++) {
                backing.queryVoxelOrdinal(0);
            }
            assertTrue(
                backing.shouldPromoteToOffHeapFlatBitPack(),
                "Clearing outerRingReadOnly must restore off-heap FLAT_BITPACK promotion for Delta-Roaring sections"
            );
            if (ca.spottedleaf.moonrise.spi.SectionLifecycleSpi.strictActiveLcaEnabled()) {
                assertFalse(backing.shouldPromoteOnHotRead());
            } else {
                assertTrue(
                    backing.shouldPromoteOnHotRead(),
                    "Clearing outerRingReadOnly must restore legacy hot-read promotion for Delta-Roaring sections"
                );
            }
            // Re-enabling outerRingReadOnly on downgrade immediately suppresses promotion again
            backing.setOuterRingReadOnly(true);
            assertFalse(backing.shouldPromoteOnHotRead());
            assertFalse(backing.shouldPromoteToOffHeapFlatBitPack());
        }
    }
}
