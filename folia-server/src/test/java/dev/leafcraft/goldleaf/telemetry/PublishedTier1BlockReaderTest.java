package dev.leafcraft.goldleaf.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.github.dailystruggle.anvil.kinematics.TransactionWatermark16B;
import io.papermc.paper.telemetry.KinematicTelemetryService;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for {@link PublishedTier1BlockReader} and off-tick {@code Tier 1} base-terrain
 * composition with {@link LocalVoxelDeltaService} and outbound transaction watermarks
 * ({@code goldleaf-ADR-056} {@code KTELEM-04}, {@code REQ-GL-OPS-010}, {@code S-005},
 * {@code F-001..F-003}).
 */
final class PublishedTier1BlockReaderTest {

    @Test
    void readsPublishedFrozenTier1SnapshotsFailClosedOnEvictionAndComposesWithWatermarkedDeltas() {
        final LcaResidencyManager residency = new LcaResidencyManager(64);
        final PublishedTier1BlockReader reader = new PublishedTier1BlockReader(residency);

        final GoldLeafConfig.Telemetry.Kinematics cfg = new GoldLeafConfig.Telemetry.Kinematics();
        cfg.enabled = true;
        cfg.ringSlots = 128;
        cfg.slabPoolMaxMb = 4;
        cfg.maxPublishedAabbReadVoxels = 64;

        try (GoldLeafKinematicTelemetryService service = new GoldLeafKinematicTelemetryService(cfg)) {
            service.registerSyncObserver((slot, frame) -> {});
            service.setPublishedBlockStateProvider(reader);

            final int worldSlot = service.registerWorld("minecraft:overworld");
            reader.bindWorld(worldSlot, "minecraft:overworld", PublishedTier1BlockReader.DEFAULT_MIN_SECTION_Y);

            // Unloaded chunk returns -1 with 0 synchronous chunk loads (S-005).
            assertEquals(-1, service.getPublishedBlockState(worldSlot, 2, 0, 3));

            // Install a base chunk frame at chunk (0,0), record a dirty voxel edit at (2, 0, 3) (sectionIndex=4),
            // and publish an immutable Tier 1 FrozenReadSnapshot.
            final long chunkKey = CoordinateUtils.getChunkKey(0, 0);
            final RawChunkFrameSnapshot base =
                new RawChunkFrameSnapshot(new byte[24 + 24 * 2], 4189, -4, 24, 24 + 24 * 2, new int[0]);
            residency.installBaseFrame("minecraft:overworld", 0, 0, base);
            final LcaChunkResidencyCache cache = residency.getCacheIfPresent("minecraft:overworld");
            assertTrue(cache != null);
            final int vx = 2;
            final int vy = 0;
            final int vz = 3;
            final int pos12 = ((vy & 15) << 8) | ((vz & 15) << 4) | (vx & 15);
            assertTrue(cache.recordDirtyVoxel(chunkKey, 4, pos12, 55));
            cache.freezeTickEndSnapshot(chunkKey);

            // Off-tick Tier 1 read observes published runtime state 55.
            assertEquals(55, service.getPublishedBlockState(worldSlot, 2, 0, 3));

            // Reusable caller-allocated box read (zero allocations) + fail-closed cap enforcement.
            final int[] outBox = new int[8];
            assertEquals(8, service.readPublishedBlockBox(worldSlot, 2, 0, 3, 3, 1, 4, outBox));
            assertEquals(55, outBox[0]);
            assertThrows(
                IllegalArgumentException.class,
                () -> service.readPublishedBlockBox(worldSlot, 0, 0, 0, 4, 4, 4, new int[125]));

            // Concurrent eviction returns -1 cleanly without NPE or freed-slab access (DSN-2, S-002).
            cache.markUnloadedAndEvict(chunkKey);
            assertEquals(-1, service.getPublishedBlockState(worldSlot, 2, 0, 3));

            // Lane B composition: partition acknowledged vs in-flight voxel deltas via TransactionWatermark16B.
            final int playerSlot = service.enrollPlayer(UUID.randomUUID(), 770, 0);
            service.recordVoxelDelta(worldSlot, 10L, 2, 0, 3, 55, 60, 1); // seq 0 (acknowledged)
            service.recordOutboundTransactionWatermark(
                playerSlot, 100, 1, 0L, TransactionWatermark16B.FLAG_HAS_PENDING_INTERACTION);
            service.recordVoxelDelta(worldSlot, 11L, 2, 0, 3, 60, 61, 1); // seq 1 (in-flight)
            service.recordKinematicFrame(
                playerSlot, 1_000L, 11L, 0, 2.5, 1.0, 3.5, 0f, 0f, 100, 10_000, 500, 0L, (byte) 0, 0L, 0, 0, 0, 1);

            final var wm = new KinematicTelemetryService.TransactionWatermarkCursor();
            assertTrue(service.readLatestAckedWatermark(playerSlot, wm));
            assertEquals(0L, wm.regionMutationSeqAtSend);

            final AtomicInteger inFlightOnly = new AtomicInteger();
            service.forEachRecentVoxelDelta(
                worldSlot,
                2,
                0,
                3,
                2,
                0,
                3,
                wm.regionMutationSeqAtSend,
                (t, seq, x, y, z, o, n, fl) -> inFlightOnly.set(n));
            assertEquals(61, inFlightOnly.get());
        }
    }
}
