package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.GoldLeafBulkBlockEditService;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.sharding.LshdHistoryRpcCodec;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.ContainerPolicy;
import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import io.github.dailystruggle.anvil.pitr.LcpEpochMap.EpochSnapshot;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.BlockEditOp;
import io.papermc.paper.spi.PaperBulkBlockEditSpi.ClaimVerifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 1 tests for {@link GoldLeafPitrService} and {@link GoldLeafPitrRestoreCoordinator}
 * ({@code goldleaf-ADR-054}, {@code REQ-GL-STOR-010}, {@code PITR-05..07}, {@code S-002..S-005}).
 */
public class GoldLeafPitrRestoreCoordinatorTest {

    @Test
    void snapshotsAlwaysActiveInStandaloneAndDelegateCleanlyToStorageDaemon(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pitr-always-on";
        assertTrue(cfg.history.snapshots.enabled);
        // Legacy snapshots.enabled=false is ignored in standalone mode (snapshots are always part of storage)
        cfg.history.snapshots.enabled = false;
        try (GoldLeafPitrService svc = new GoldLeafPitrService()) {
            svc.configure(cfg, tempDir, false);
            assertTrue(svc.isActive());
            assertEquals("standalone", svc.activeMode());
            assertTrue(svc.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, new int[24][4096]));

            // When storage-daemon owns archival, local standalone service delegates cleanly without throwing
            svc.configure(cfg, tempDir, true);
            assertFalse(svc.isActive());
            assertEquals("storage-daemon", svc.activeMode());
            assertFalse(svc.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, new int[24][4096]));

            // Null config stays disabled
            svc.configure(null, tempDir, false);
            assertFalse(svc.isActive());
            assertEquals("disabled", svc.activeMode());
        }
    }

    @Test
    void surgicalRewindClaimFilterAndAutomaticUndoRoundTrip(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr-test";

        // Live world state in-memory (chunk 0,0)
        final int[][] liveChunk = new int[24][4096];
        for (int i = 0; i < 4096; i++) {
            liveChunk[4][i] = 1; // stone at y=0..15
        }

        final Map<String, String> appliedSpecs = new HashMap<>();
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                for (final BlockEditOp op : ops) {
                    appliedSpecs.put(op.x() + "," + op.y() + "," + op.z(), op.blockStateSpec());
                    final int stateId = Integer.parseInt(op.blockStateSpec().substring("state:".length()));
                    final int secIdx = Math.floorDiv(op.y(), 16) + 4;
                    final int yzx = ((op.y() & 15) << 8) | ((op.z() & 15) << 4) | (op.x() & 15);
                    liveChunk[secIdx][yzx] = stateId;
                }
                return CompletableFuture.completedFuture(
                    new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
                );
            }
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            assertTrue(pitr.isActive());

            // Epoch 1: original clean build (diamond_block = 57 at (2,0,2) and (3,0,2))
            final int[][] snap1Chunk = deepCopy(liveChunk);
            snap1Chunk[4][(0 << 8) | (2 << 4) | 2] = 57;
            snap1Chunk[4][(0 << 8) | (2 << 4) | 3] = 57;
            assertTrue(pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, snap1Chunk));
            assertTrue(pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_BLOCK_ENTITY_TICK, "minecraft:overworld", 0, 0, 0,
                Map.of("chest:2,0,2", "diamonds:64".getBytes(StandardCharsets.UTF_8))
            ));
            final EpochSnapshot ep1 = pitr.flushStagedEpochNow(1_700_000_000_000L, EpochTier.HOT);
            assertNotNull(ep1);

            // Grief live world: replace both blocks with air (0) and empty chest
            liveChunk[4][(0 << 8) | (2 << 4) | 2] = 0;
            liveChunk[4][(0 << 8) | (2 << 4) | 3] = 0;

            final GoldLeafPitrRestoreCoordinator coord = new GoldLeafPitrRestoreCoordinator(
                pitr,
                bulkSvc,
                (w, cx, cz) -> (cx == 0 && cz == 0) ? liveChunk : null,
                (w, rx, rz, idx) -> Map.of("chest:2,0,2", "empty".getBytes(StandardCharsets.UTF_8)),
                id -> "state:" + id,
                (w, rx, rz) -> new GoldLeafPitrRestoreCoordinator.RegionLocality(
                    GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, "local", 1L
                ),
                null,
                null,
                -4
            );

            // Plan rewind across small box
            final GoldLeafPitrRestoreCoordinator.RewindPlan plan = coord.planRewind(
                "minecraft:overworld", ep1.epochId(), 0, 0, 0, 10, 10, 10,
                ContainerPolicy.QUARANTINE_DIFF, List.of(), 100
            );
            assertEquals(2, plan.blockEdits().size());
            assertEquals(1, plan.containerDiffs().size());

            // Fail-closed live-rewind-max-blocks enforcement (S-004)
            assertThrows(
                IllegalStateException.class,
                () -> coord.planRewind(
                    "minecraft:overworld", ep1.epochId(), 0, 0, 0, 10, 10, 10,
                    ContainerPolicy.QUARANTINE_DIFF, List.of(), 1
                )
            );

            // Execute with ClaimVerifier denying x==3 (S-003) and quarantining modified chest
            final ClaimVerifier claimDenyX3 = (world, actor, x, y, z) -> x != 3;
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport rep = coord.executeRewind(
                plan, UUID.randomUUID(), "Admin", claimDenyX3, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, rep.statusCode());
            assertEquals(1, rep.appliedLocalBlocks());
            assertEquals(1, rep.skippedClaimBlocks());
            assertEquals(1, rep.quarantinedContainers());
            assertNotNull(rep.undoId());
            assertEquals(57, liveChunk[4][(0 << 8) | (2 << 4) | 2]);
            assertEquals(0, liveChunk[4][(0 << 8) | (2 << 4) | 3]);

            // Execute automatic Undo reversing (2,0,2) back to 0!
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport undoRep = coord.executeUndo(
                rep.undoId(), "minecraft:overworld", 0, 0, 0, 10, 10, 10,
                UUID.randomUUID(), "Admin", ClaimVerifier.ALLOW_ALL, "reject", 100
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, undoRep.statusCode());
            assertEquals(1, undoRep.appliedLocalBlocks());
            assertEquals(0, liveChunk[4][(0 << 8) | (2 << 4) | 2]);
        }
    }

    @Test
    void pairedPlayerdataHandoffAbortAndOfflineRegionRejectFailClosed(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.enabled = true;
        cfg.history.snapshots.archiveDir = "pitr-fence";

        final int[][] snapChunk = new int[24][4096];
        snapChunk[4][0] = 5;
        final int[][] liveChunk = new int[24][4096];
        liveChunk[4][0] = 1;

        final AtomicInteger bulkCalls = new AtomicInteger();
        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> {
                bulkCalls.incrementAndGet();
                return CompletableFuture.completedFuture(
                    new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 1)
                );
            }
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, snapChunk);
            final EpochSnapshot ep = pitr.flushStagedEpochNow(1_700_000_000_000L, EpochTier.HOT);
            assertNotNull(ep);

            // 1. Offline region rejected fail-closed under offline-region-policy=reject
            final GoldLeafPitrRestoreCoordinator offlineCoord = new GoldLeafPitrRestoreCoordinator(
                pitr, bulkSvc, (w, cx, cz) -> liveChunk, (w, rx, rz, idx) -> Map.of(),
                id -> "state:" + id,
                (w, rx, rz) -> new GoldLeafPitrRestoreCoordinator.RegionLocality(
                    GoldLeafPitrRestoreCoordinator.RegionOwnership.OFFLINE_UNLEASED, null, 0L
                ),
                null, null, -4
            );
            final GoldLeafPitrRestoreCoordinator.RewindPlan offlinePlan = offlineCoord.planRewind(
                "minecraft:overworld", ep.epochId(), 0, 0, 0, 4, 4, 4,
                ContainerPolicy.QUARANTINE_DIFF, List.of(), 100
            );
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport offRep = offlineCoord.executeRewind(
                offlinePlan, UUID.randomUUID(), "Admin", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_REGION_OFFLINE, offRep.statusCode());
            assertEquals(0, bulkCalls.get());

            // 2. Paired-playerdata 2-phase abort when player 2 is in handoff releases player 1's fence and mutates 0 blocks
            final UUID p1 = UUID.randomUUID();
            final UUID p2 = UUID.randomUUID();
            final List<Integer> phasesSeen = new ArrayList<>();
            final GoldLeafPitrRestoreCoordinator pdCoord = new GoldLeafPitrRestoreCoordinator(
                pitr, bulkSvc, (w, cx, cz) -> liveChunk, (w, rx, rz, idx) -> Map.of(),
                id -> "state:" + id,
                (w, rx, rz) -> new GoldLeafPitrRestoreCoordinator.RegionLocality(
                    GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, "local", 1L
                ),
                null,
                req -> {
                    phasesSeen.add(req.phase());
                    if (req.phase() == LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO
                        && req.targetPlayerUuid().equals(p2)) {
                        return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome(
                            LshdHistoryRpcCodec.STATUS_PLAYER_IN_HANDOFF,
                            new LshdHistoryRpcCodec.PlayerDataSyncResponse(
                                req.txId(), req.undoId(), p2, req.phase(),
                                LshdHistoryRpcCodec.PD_STATE_MID_HANDOFF_ABORT, 0, "handoff"
                            ),
                            "mid-handoff"
                        ));
                    }
                    return CompletableFuture.completedFuture(new GoldLeafPitrRestoreCoordinator.PlayerDataSyncOutcome(
                        LshdHistoryRpcCodec.STATUS_OK,
                        new LshdHistoryRpcCodec.PlayerDataSyncResponse(
                            req.txId(), req.undoId(), req.targetPlayerUuid(), req.phase(),
                            LshdHistoryRpcCodec.PD_STATE_ONLINE_FENCED, 1, "ok"
                        ),
                        "ok"
                    ));
                },
                -4
            );
            final GoldLeafPitrRestoreCoordinator.RewindPlan pdPlan = pdCoord.planRewind(
                "minecraft:overworld", ep.epochId(), 0, 0, 0, 4, 4, 4,
                ContainerPolicy.PAIRED_PLAYERDATA, List.of(p1, p2), 100
            );
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport pdRep = pdCoord.executeRewind(
                pdPlan, UUID.randomUUID(), "Admin", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_PLAYER_IN_HANDOFF, pdRep.statusCode());
            assertEquals(0, bulkCalls.get());
            assertEquals(
                List.of(
                    LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                    LshdHistoryRpcCodec.PD_PHASE_FENCE_AND_CAPTURE_UNDO,
                    LshdHistoryRpcCodec.PD_PHASE_RELEASE_FENCE_ABORT
                ),
                phasesSeen
            );

            // 3. containers:force-with-audit denied without goldleaf.history.override
            final GoldLeafPitrRestoreCoordinator.RewindPlan forcePlan = pdCoord.planRewind(
                "minecraft:overworld", ep.epochId(), 0, 0, 0, 4, 4, 4,
                ContainerPolicy.FORCE_WITH_AUDIT, List.of(), 100
            );
            final GoldLeafPitrRestoreCoordinator.RewindExecutionReport deniedForce = pdCoord.executeRewind(
                forcePlan, UUID.randomUUID(), "Mod", ClaimVerifier.ALLOW_ALL, "reject", false
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_POLICY_DISABLED, deniedForce.statusCode());
        }
    }

    @Test
    void layer2EntitiesAndPoiMergeAcrossSameEpochAndSubsequentEpochs(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pitr-layer2-merge";
        final byte[] entitiesV1 = "entities-v1".getBytes(StandardCharsets.UTF_8);
        final byte[] poiV1 = "poi-v1".getBytes(StandardCharsets.UTF_8);
        final byte[] poiV2 = "poi-v2".getBytes(StandardCharsets.UTF_8);
        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);
            assertTrue(pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 7,
                Map.of("entities", entitiesV1)
            ));
            assertTrue(pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 7,
                Map.of("poi", poiV1)
            ));
            final EpochSnapshot ep1 = pitr.flushStagedEpochNow(1_700_000_000_000L, EpochTier.HOT);
            assertNotNull(ep1);

            final Map<String, byte[]> checkedEp1 = pitr.checkoutLayerNbt(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 7, ep1.epochId()
            );
            assertNotNull(checkedEp1);
            assertArrayEquals(entitiesV1, checkedEp1.get("entities"));
            assertArrayEquals(poiV1, checkedEp1.get("poi"));

            // Updating only poi in epoch 2 must preserve entities from epoch 1
            assertTrue(pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 7,
                Map.of("poi", poiV2)
            ));
            final EpochSnapshot ep2 = pitr.flushStagedEpochNow(1_700_000_060_000L, EpochTier.HOT);
            assertNotNull(ep2);

            final Map<String, byte[]> checkedEp2 = pitr.checkoutLayerNbt(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 7, ep2.epochId()
            );
            assertNotNull(checkedEp2);
            assertArrayEquals(entitiesV1, checkedEp2.get("entities"));
            assertArrayEquals(poiV2, checkedEp2.get("poi"));
        }
    }

    @Test
    void worldMetaCaptureDeduplicatesUnchangedFilesAndLiveRewindDispatchesLayer2Entities(@TempDir final Path tempDir)
        throws Exception {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        cfg.history.snapshots.archiveDir = "pitr-wmeta-ent";

        final Path worldDir = tempDir.resolve("world");
        java.nio.file.Files.createDirectories(worldDir.resolve("data"));
        final byte[] levelV1 = "level-dat-v1".getBytes(StandardCharsets.UTF_8);
        final byte[] levelV2 = "level-dat-v2-modified".getBytes(StandardCharsets.UTF_8);
        final byte[] raidsDat = "raids-dat-v1".getBytes(StandardCharsets.UTF_8);
        java.nio.file.Files.write(worldDir.resolve("level.dat"), levelV1);
        java.nio.file.Files.write(worldDir.resolve("data/raids.dat"), raidsDat);

        final int[][] snapChunk = new int[24][4096];
        snapChunk[4][0] = 5;
        final int[][] liveChunk = new int[24][4096];
        liveChunk[4][0] = 1;
        final byte[] entitiesBlob = "layer2-entities-chunk-0-0".getBytes(StandardCharsets.UTF_8);

        final GoldLeafBulkBlockEditService bulkSvc = new GoldLeafBulkBlockEditService(
            4,
            (regionKey, ops, relight, notify) -> CompletableFuture.completedFuture(
                new GoldLeafBulkBlockEditService.PartitionExecutionStats(ops.size(), 1, 0)
            )
        );

        try (GoldLeafPitrService pitr = new GoldLeafPitrService()) {
            pitr.configure(cfg, tempDir, false);

            // 1. World-meta capture deduplicates unchanged files at 0 B and re-stages only changed files
            assertEquals(2, pitr.captureWorldMetaOffTick(worldDir));
            assertEquals(0, pitr.captureWorldMetaOffTick(worldDir));
            java.nio.file.Files.write(worldDir.resolve("level.dat"), levelV2);
            assertEquals(1, pitr.captureWorldMetaOffTick(worldDir));

            // 2. Stage chunk voxels + Layer 2 entities and commit epoch
            assertTrue(pitr.stageChunkVoxelsOffTick("minecraft:overworld", 0, 0, snapChunk));
            assertTrue(pitr.stageLayerNbtOffTick(
                LcpArchiveFormat.LAYER_ENTITY_POI, "minecraft:overworld", 0, 0, 0,
                Map.of("entities", entitiesBlob)
            ));
            final EpochSnapshot ep = pitr.flushStagedEpochNow(1_700_000_000_000L, EpochTier.HOT);
            assertNotNull(ep);

            final Map<String, byte[]> checkedMeta = pitr.checkoutLayerNbt(
                LcpArchiveFormat.LAYER_PLAYERDATA,
                io.github.dailystruggle.anvil.pitr.LcaPitrCli.WORLD_META_WORLD_ID,
                0, 0, 0, ep.epochId()
            );
            assertNotNull(checkedMeta);
            assertArrayEquals(levelV2, checkedMeta.get("level.dat"));
            assertArrayEquals(raidsDat, checkedMeta.get("data/raids.dat"));

            // 3. Live rewind dispatches Layer 2 entities to LiveEntityChunkApplier
            final List<byte[]> appliedEntities = new ArrayList<>();
            final GoldLeafPitrRestoreCoordinator coord = new GoldLeafPitrRestoreCoordinator(
                pitr, bulkSvc, (w, cx, cz) -> liveChunk, (w, rx, rz, idx) -> Map.of(),
                id -> "state:" + id,
                (w, rx, rz) -> new GoldLeafPitrRestoreCoordinator.RegionLocality(
                    GoldLeafPitrRestoreCoordinator.RegionOwnership.LOCAL, "local", 1L
                ),
                null, null, -4
            );
            coord.setLiveEntityChunkApplier((w, rx, rz, idx, x0, y0, z0, x1, y1, z1, layer2) -> {
                if (layer2.containsKey("entities")) {
                    appliedEntities.add(layer2.get("entities"));
                }
            });

            final var plan = coord.planRewind(
                "minecraft:overworld", ep.epochId(), 0, 0, 0, 8, 8, 8,
                ContainerPolicy.FORCE_WITH_AUDIT, List.of(), 100
            );
            assertFalse(GoldLeafPitrRestoreCoordinator.isGlobalConsistentScope(plan));
            final var rep = coord.executeRewind(
                plan, UUID.randomUUID(), "Admin", ClaimVerifier.ALLOW_ALL, "reject", true
            ).join();
            assertEquals(LshdHistoryRpcCodec.STATUS_OK, rep.statusCode());
            assertEquals(1, appliedEntities.size());
            assertArrayEquals(entitiesBlob, appliedEntities.get(0));
        }
    }

    private static int[][] deepCopy(final int[][] src) {
        final int[][] out = new int[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i].clone();
        }
        return out;
    }
}
