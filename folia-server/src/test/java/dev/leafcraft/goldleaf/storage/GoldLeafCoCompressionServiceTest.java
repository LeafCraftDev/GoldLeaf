package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.audit.GoldLeafAuditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.LcpCorruptionException;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.github.dailystruggle.anvil.recovery.CrossPlaneRecoveryEngine;
import io.github.dailystruggle.anvil.substrate.LeafVoxelGeometry;
import io.github.dailystruggle.anvil.substrate.RecoveryProvenance;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 1 tests for {@code goldleaf-ADR-058} {@code SUB-06} opt-in co-compression in
 * {@link GoldLeafPitrService} and {@link GoldLeafAuditService}: copy-on-first-edit anchoring,
 * Hot-tier strict-{@code .lcau} elision, atomic {@code Disk U RAM} {@code 50 ms} single-tick PITR,
 * and fail-closed config bounds.
 */
class GoldLeafCoCompressionServiceTest {

    private static final String WORLD = "minecraft:overworld";

    @Test
    void configDefaultsEnableCoCompressionAndEnforceFailClosedBounds() throws ConfigurateException {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertTrue(cfg.history.snapshots.enabled);
        assertTrue(cfg.history.actions.enabled);
        assertTrue(cfg.history.snapshots.copyOnFirstEdit);
        assertTrue(cfg.history.snapshots.hotElisionWithStrictAudit);
        assertEquals(8, cfg.history.snapshots.maxArchiveGb);
        assertEquals(4, cfg.history.actions.maxArchiveGb);
        assertEquals(16, cfg.history.snapshots.hotElisionMaxVoxelsPerSection);
        cfg.validate();

        cfg.history.snapshots.hotElisionMaxVoxelsPerSection = 0;
        assertThrows(ConfigurateException.class, cfg::validate);
        cfg.history.snapshots.hotElisionMaxVoxelsPerSection = 257;
        assertThrows(ConfigurateException.class, cfg::validate);
    }

    @Test
    void copyOnFirstEditAndHotElisionMergeDiskAndRamAuditForSingleTickPitr(@TempDir final Path tempDir)
        throws IOException {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr";
        cfg.history.snapshots.copyOnFirstEdit = true;
        cfg.history.snapshots.hotElisionWithStrictAudit = true;
        cfg.history.snapshots.hotElisionMaxVoxelsPerSection = 16;
        cfg.history.actions.enabled = true;
        cfg.history.actions.archiveDir = "audit";
        cfg.history.actions.captureMode = "strict";
        cfg.history.actions.linkSnapshots = false;

        final int[][] untouchedLive = buildChunk(11, 4);
        final int[][] preEdit = buildChunk(22, 4);
        final int[][] postEdit1 = copyChunk(preEdit);
        final int[][] postEdit2 = copyChunk(preEdit);

        final int y = -44; // sectionY = -3 -> secIdx = 1 (DEFAULT_MIN_SECTION_Y = -4)
        final int secIdx = 1;
        final int yzx = LeafVoxelGeometry.yzx(3, y & 15, 4);
        final int origState = preEdit[secIdx][yzx];
        postEdit1[secIdx][yzx] = 601;
        postEdit2[secIdx][yzx] = 602;

        final Map<String, int[][]> liveLca = Map.of("0:0", untouchedLive, "1:0", postEdit2);

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            pitr.setLiveBaseChunkProvider((w, cx, cz) -> liveLca.get(cx + ":" + cz));
            audit.configure(cfg, tempDir, pitr, false);

            // Stage pre-edit baseline for chunk (1,0) only; untouched chunk (0,0) stays 0 B in LCP.
            assertTrue(pitr.stageCopyOnFirstEditBaselineOffTick(WORLD, 1, 0, preEdit));
            assertFalse(pitr.stageCopyOnFirstEditBaselineOffTick(WORLD, 1, 0, postEdit1));
            final EpochSnapshot epBaseline = pitr.flushStagedEpochCoCompressedNow(10_000L, EpochTier.HOT, true, 100L);
            assertNotNull(epBaseline);
            final long poolBytesAfterAnchor = pitr.engineForAuditLink().slabPool().totalPoolBytes();

            // Untouched chunk (0,0) is absent in raw LCP and resolves from live .lca base.
            assertNull(pitr.checkoutChunkVoxels(WORLD, 0, 0, epBaseline));
            final int[][] resolvedUntouched = pitr.checkoutChunkVoxelsWithBaseFallback(WORLD, 0, 0, epBaseline);
            assertNotNull(resolvedUntouched);
            assertArrayEquals(untouchedLive[1], resolvedUntouched[1]);

            // Record strict block edits at tick 101 (committed to disk) and tick 102 (uncommitted in RAM ring).
            final int actorId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Builder");
            final int worldX = 16 + 3; // chunkX=1, lx=3
            final int worldZ = 4;      // chunkZ=0, lz=4
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 101L, worldX, y, worldZ, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, origState, 601, 1, 10L
            ));
            audit.drainAllRingsNow(epBaseline.epochId(), 0L);

            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 102L, worldX, y, worldZ, actorId, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 601, 602, 1, 11L
            ));

            // Commit Hot epoch with sparse 1-voxel delta: must elide to strict LCAU (0 B new LCP pool slabs).
            pitr.stageChunkVoxelsOffTick(WORLD, 1, 0, postEdit2);
            final EpochSnapshot epElided = pitr.flushStagedEpochCoCompressedNow(15_000L, EpochTier.HOT, true, 102L);
            assertNotNull(epElided);
            assertEquals(1L, pitr.hotChunksElidedTotal());
            assertEquals(poolBytesAfterAnchor, pitr.engineForAuditLink().slabPool().totalPoolBytes());

            // Unassisted LCP checkout fails closed (S-004).
            assertThrows(LcpCorruptionException.class, () -> pitr.checkoutChunkVoxels(WORLD, 1, 0, epElided));

            // Atomic Disk U RAM 50 ms single-tick checkout recovers tick 101 and tick 102 with EXACT_REPLAY!
            final CrossPlaneRecoveryEngine recovery = new CrossPlaneRecoveryEngine();
            final var r101 = audit.checkoutChunkAtTickAtomicOffTick(
                recovery, pitr.engineForAuditLink(), WORLD, 1, 0,
                epBaseline.epochId(), 100L, 101L, -4, pitr.liveBaseChunkProvider()
            );
            assertEquals(RecoveryProvenance.EXACT_REPLAY, r101.provenance());
            assertEquals(601, r101.chunkSectionsYzx()[secIdx][yzx]);

            final var rElided = audit.checkoutElidedEpochChunkAtomicOffTick(
                recovery, pitr.engineForAuditLink(), WORLD, 1, 0,
                epElided.epochId(), 100L, -4, pitr.liveBaseChunkProvider()
            );
            assertEquals(RecoveryProvenance.EXACT_REPLAY, rElided.provenance());
            assertEquals(602, rElided.chunkSectionsYzx()[secIdx][yzx]);
        }
    }

    @Test
    void flushWithAuditContextElidesHotMaterializesAtWarmBoundaryAndResolvesCheckouts(@TempDir final Path tempDir)
        throws IOException {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pitr-wired";
        cfg.history.snapshots.warmEpochIntervalMinutes = 60;
        cfg.history.actions.archiveDir = "audit-wired";
        cfg.history.actions.linkSnapshots = false;

        final int[][] untouchedLive = buildChunk(11, 4);
        final int[][] preEdit = buildChunk(22, 4);
        final int[][] postEdit1 = copyChunk(preEdit);
        final int[][] postEdit2 = copyChunk(preEdit);

        final int y = -44; // secIdx = 1
        final int secIdx = 1;
        final int yzx = LeafVoxelGeometry.yzx(3, y & 15, 4);
        final int origState = preEdit[secIdx][yzx];
        postEdit1[secIdx][yzx] = 701;
        postEdit2[secIdx][yzx] = 702;

        final Map<String, int[][]> liveLca = Map.of("0:0", untouchedLive, "1:0", postEdit2);

        try (GoldLeafPitrService pitr = new GoldLeafPitrService();
             GoldLeafAuditService audit = new GoldLeafAuditService()) {
            pitr.configure(cfg, tempDir, false);
            audit.configure(cfg, tempDir, pitr, false);
            pitr.setLiveBaseChunkProvider((w, cx, cz) -> liveLca.get(cx + ":" + cz));
            pitr.setStrictAuditElisionContext(hotHours -> {
                if (!audit.isStrictHotRetentionCompatibleWith(hotHours)) {
                    return -1L;
                }
                final long tick = audit.latestRecordedTick();
                return tick > 0L ? tick : -1L;
            });
            pitr.setElidedEpochChunkResolver(
                (pitrEng, w, cx, cz, snap, parentAnchorTick, minSecY, baseProvider) -> {
                    final var res = audit.checkoutElidedEpochChunkAtomicOffTick(
                        new CrossPlaneRecoveryEngine(), pitrEng, w, cx, cz,
                        snap.epochId(), parentAnchorTick, minSecY, baseProvider
                    );
                    return res.provenance().allowsAutomaticDiskPersistence() ? res.chunkSectionsYzx() : null;
                }
            );

            assertFalse(pitr.isChunkEnrolled(WORLD, 1, 0));
            assertTrue(audit.isStrictHotRetentionCompatibleWith(cfg.history.snapshots.hotRetentionHours));
            assertFalse(audit.isStrictHotRetentionCompatibleWith(cfg.history.actions.compaction.hotStrictHours + 1));

            // 1. Enroll baseline for chunk (1,0)
            assertTrue(pitr.stageCopyOnFirstEditBaselineOffTick(WORLD, 1, 0, preEdit));
            assertTrue(pitr.isChunkEnrolled(WORLD, 1, 0));
            final EpochSnapshot epBase = pitr.flushStagedEpochCoCompressedNow(1_000_000L, EpochTier.HOT, true, 100L);
            assertNotNull(epBase);
            assertTrue(pitr.isChunkEnrolled(WORLD, 1, 0));
            assertFalse(pitr.isChunkEnrolled(WORLD, 0, 0));

            // 2. Record strict audit edit and flush via live audit context -> must elide within Warm window
            final int actorId = audit.resolveOrRegisterActor(UUID.randomUUID(), "Builder");
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 101L, 19, y, 4, actorId, LcauArchiveFormat.ACTION_BLOCK_PLACE, origState, 701, 1, 20L
            ));
            pitr.stageChunkVoxelsOffTick(WORLD, 1, 0, postEdit1);
            final EpochSnapshot epElided = pitr.flushStagedEpochWithAuditContext(1_300_000L, EpochTier.HOT);
            assertNotNull(epElided);
            assertEquals(1L, pitr.hotChunksElidedTotal());

            // Unassisted raw checkout fails closed, while resolved checkout succeeds for both elided & untouched chunks
            assertThrows(LcpCorruptionException.class, () -> pitr.checkoutChunkVoxels(WORLD, 1, 0, epElided));
            final int[][] resolvedElided = pitr.checkoutChunkVoxelsResolved(WORLD, 1, 0, epElided, -4);
            assertNotNull(resolvedElided);
            assertEquals(701, resolvedElided[secIdx][yzx]);
            final int[][] resolvedUntouched = pitr.checkoutChunkVoxelsResolved(WORLD, 0, 0, epElided, -4);
            assertNotNull(resolvedUntouched);
            assertArrayEquals(untouchedLive[1], resolvedUntouched[1]);

            // 3. Crossing warm-epoch-interval-minutes (60 min) forces a materialized checkpoint for Warm/Cold promotion
            assertTrue(audit.recordActionOnRegionThread(
                WORLD, 102L, 19, y, 4, actorId, LcauArchiveFormat.ACTION_BLOCK_CHANGE, 701, 702, 1, 21L
            ));
            pitr.stageChunkVoxelsOffTick(WORLD, 1, 0, postEdit2);
            final EpochSnapshot epWarmBoundary = pitr.flushStagedEpochWithAuditContext(1_000_000L + 3_600_000L, EpochTier.HOT);
            assertNotNull(epWarmBoundary);
            assertEquals(1L, pitr.hotChunksElidedTotal());
            final int[][] materialized = pitr.checkoutChunkVoxels(WORLD, 1, 0, epWarmBoundary);
            assertNotNull(materialized);
            assertEquals(702, materialized[secIdx][yzx]);
        }
    }

    private static int[][] buildChunk(final int baseState, final int sectionCount) {
        final int[][] sections = new int[sectionCount][4096];
        for (int s = 0; s < sectionCount; s++) {
            Arrays.fill(sections[s], baseState + s);
        }
        return sections;
    }

    private static int[][] copyChunk(final int[][] src) {
        final int[][] out = new int[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = Arrays.copyOf(src[i], src[i].length);
        }
        return out;
    }
}
