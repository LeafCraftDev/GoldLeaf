package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.audit.GoldLeafAuditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.substrate.LeafVoxelGeometry;
import io.github.dailystruggle.anvil.substrate.RecoveryProvenance;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for opt-in off-tick Tier 5 live recovery ({@code goldleaf-ADR-058},
 * {@code SUB-03}, {@code SUB-04}, {@code S-004}, {@code S-005}).
 */
final class GoldLeafCrossPlaneRecoveryTest {

    private static final String WORLD = "minecraft:overworld";

    @TempDir
    Path tempDir;

    @Test
    void configDefaultsAreFailClosedAndValidateRateBounds() throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertFalse(cfg.history.recovery.liveCrossPlaneHeal);
        assertFalse(cfg.history.recovery.allowBoundedStaleFallback);
        assertEquals(60, cfg.history.recovery.maxLiveReplaysPerMinute);
        cfg.validate();

        cfg.history.recovery.maxLiveReplaysPerMinute = 0;
        assertThrows(ConfigurateException.class, cfg::validate);

        cfg.history.recovery.maxLiveReplaysPerMinute = 6_001;
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void offTickLiveRecoveryMergesDiskAndRamAuditPersistsExactAndRejectsStaleOverwrite() throws Exception {
        final GoldLeafPitrService pitr = new GoldLeafPitrService();
        final GoldLeafAuditService audit = new GoldLeafAuditService();
        final AtomicBoolean simulatedTickThread = new AtomicBoolean(false);
        final AtomicLong fakeClock = new AtomicLong(1_700_000_000_000L);

        try {
            final GoldLeafConfig cfg = new GoldLeafConfig();
            cfg.history.snapshots.enabled = true;
            cfg.history.snapshots.archiveDir = "snapshots";
            cfg.history.actions.enabled = true;
            cfg.history.actions.archiveDir = "actions";
            cfg.history.actions.captureMode = "strict";
            cfg.history.actions.linkSnapshots = false;
            pitr.configure(cfg, this.tempDir, false);
            audit.configure(cfg, this.tempDir, pitr, false);

            // Seed PITR anchor epoch T1 for chunk (0, 0), sectionY = 0 (index 4).
            final int[][] baseline = new int[24][4096];
            Arrays.fill(baseline[4], 1);
            assertTrue(pitr.stageChunkVoxelsOffTick(WORLD, 0, 0, baseline));
            final long e1 = pitr.flushStagedEpochNow(1_700_000_000_000L, EpochTier.HOT).epochId();

            // Record one disk-flushed audit edit and one uncommitted RAM-ring audit edit.
            final int actorId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Alice");
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 100L, 2, 3, 4, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, 1, 17, 0, 1L
            ));
            audit.drainAllRingsNow(e1, 0L);

            // Uncommitted RAM mutation (never flushed to disk before the simulated .lca read fault).
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 105L, 5, 6, 7, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, 1, 29, 0, 2L
            ));

            final int[] expectedSection = Arrays.copyOf(baseline[4], 4096);
            expectedSection[LeafVoxelGeometry.yzx(2, 3, 4)] = 17;
            expectedSection[LeafVoxelGeometry.yzx(5, 6, 7)] = 29;

            final GoldLeafCrossPlaneRecoveryService service = new GoldLeafCrossPlaneRecoveryService(
                () -> pitr, () -> audit, simulatedTickThread::get, fakeClock::get
            );

            // 1. Default disabled -> fails closed without persisting.
            final AtomicInteger persistCalls = new AtomicInteger();
            final GoldLeafCrossPlaneRecoveryService.LiveSectionRecoveryOutcome disabledOut =
                service.recoverCorruptLcaSectionOffTick(WORLD, 0, 0, 0, -4, v -> persistCalls.incrementAndGet());
            assertEquals(RecoveryProvenance.UNRECOVERABLE, disabledOut.provenance());
            assertFalse(disabledOut.readable());
            assertEquals(0, persistCalls.get());

            // 2. Enable opt-in live recovery -> merges Disk U RAM -> EXACT_REPLAY + atomic disk persist!
            final GoldLeafConfig.History.Recovery recCfg = new GoldLeafConfig.History.Recovery();
            recCfg.liveCrossPlaneHeal = true;
            recCfg.allowBoundedStaleFallback = false;
            recCfg.maxLiveReplaysPerMinute = 2;
            service.configure(recCfg);

            final AtomicReference<int[]> persistedVoxels = new AtomicReference<>();
            final GoldLeafCrossPlaneRecoveryService.LiveSectionRecoveryOutcome exact =
                service.recoverCorruptLcaSectionOffTick(
                    WORLD, 0, 0, 0, -4,
                    voxels -> {
                        persistCalls.incrementAndGet();
                        persistedVoxels.set(Arrays.copyOf(voxels, voxels.length));
                    }
                );
            assertEquals(RecoveryProvenance.EXACT_REPLAY, exact.provenance());
            assertTrue(exact.readable());
            assertTrue(exact.persistedToDisk());
            assertEquals(e1, exact.anchorEpochId());
            assertEquals(2, exact.replayedEvents());
            assertArrayEquals(expectedSection, exact.sectionVoxelsYzx());
            assertArrayEquals(expectedSection, persistedVoxels.get());
            assertEquals(1, persistCalls.get());
            assertEquals(1L, service.exactRecoveriesTotal());
            assertEquals(1L, service.diskPersistsTotal());

            // 3. Inject an audit continuity break -> BOUNDED_STALE_ANCHOR fails closed when allowBoundedStaleFallback=false.
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 110L, 5, 6, 7, actorId, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 999, 44, 0, 3L
            ));
            final GoldLeafCrossPlaneRecoveryService.LiveSectionRecoveryOutcome rejectedStale =
                service.recoverCorruptLcaSectionOffTick(WORLD, 0, 0, 0, -4, v -> persistCalls.incrementAndGet());
            assertEquals(RecoveryProvenance.BOUNDED_STALE_ANCHOR, rejectedStale.provenance());
            assertFalse(rejectedStale.readable());
            assertFalse(rejectedStale.persistedToDisk());
            assertNull(rejectedStale.sectionVoxelsYzx());
            assertEquals(1, persistCalls.get(), "BOUNDED_STALE_ANCHOR must never overwrite disk");

            // 4. Rate limiter (cap=2/min) blocks 3rd attempt in same minute.
            final GoldLeafCrossPlaneRecoveryService.LiveSectionRecoveryOutcome limited =
                service.recoverCorruptLcaSectionOffTick(WORLD, 0, 0, 0, -4, v -> persistCalls.incrementAndGet());
            assertTrue(limited.rateLimited());
            assertFalse(limited.readable());
            assertEquals(1L, service.rateLimitedDropsTotal());

            // 5. Advance clock past 60s + enable read-only allowBoundedStaleFallback -> returns anchor read-only, STILL never overwrites disk!
            fakeClock.addAndGet(61_000L);
            recCfg.allowBoundedStaleFallback = true;
            service.configure(recCfg);
            final GoldLeafCrossPlaneRecoveryService.LiveSectionRecoveryOutcome allowedStale =
                service.recoverCorruptLcaSectionOffTick(WORLD, 0, 0, 0, -4, v -> persistCalls.incrementAndGet());
            assertEquals(RecoveryProvenance.BOUNDED_STALE_ANCHOR, allowedStale.provenance());
            assertTrue(allowedStale.readable());
            assertFalse(allowedStale.persistedToDisk());
            assertNotNull(allowedStale.sectionVoxelsYzx());
            assertArrayEquals(baseline[4], allowedStale.sectionVoxelsYzx());
            assertEquals(1, persistCalls.get(), "Read-only stale fallback must never overwrite authoritative disk");

            // 6. Tick-thread guard (S-005) rejects tick-thread invocation immediately.
            simulatedTickThread.set(true);
            assertThrows(
                IllegalStateException.class,
                () -> service.recoverCorruptLcaSectionOffTick(WORLD, 0, 0, 0, -4, null)
            );
        } finally {
            audit.shutdown();
            pitr.shutdown();
        }
    }
}
