package dev.leafcraft.goldleaf.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.spi.PlayerWorkingSetPagerSpi;
import dev.leafcraft.goldleaf.GoldLeafBootstrap;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A integration test for {@link PlayerWorkingSetPagerSpi} and {@link GoldLeafWorkingSetPager}
 * covering stationary-viewer invalidation, mid-stream teleport/disconnect session fencing,
 * halo-crossing preserved transfer, and leak-free teardown ({@code goldleaf-ADR-047}, {@code S-002}).
 */
final class WorkingSetPagerIntegrationTest {

    @Test
    void bootstrapRegistersWorkingSetPagerAndSessionLifecycleEnforcesInvariants() {
        GoldLeafBootstrap.registerAllLayer2Providers(GoldLeafConfig.get());
        assertNotNull(PlayerWorkingSetPagerSpi.get(), "GoldLeafBootstrap must register PlayerWorkingSetPagerSpi");

        final String dim = "minecraft:overworld-pager-int-test";
        final GoldLeafWorkingSetPager.SessionImpl session = GoldLeafWorkingSetPager.global().createTestSession(
            dim,
            UUID.randomUUID(),
            777L,
            GhostViewRingTracker.Config::defaults
        );
        try {
            final long chunkKey = 1234L;
            final long gen1 = session.sessionGen();

            // 1. Direct .lca visual stream -> ghost with NEVER_EVICTED
            session.onDirectVisualStreamSubmitted(chunkKey);
            assertTrue(session.onDirectVisualStreamSent(chunkKey, 987654L, gen1));
            assertEquals(1, session.ghostedCount());
            assertEquals(0L, session.ghostTracker().currentEvictSeq());

            // 2. Stationary viewer invalidation via per-dimension registry (0048 / PAGER-05)
            GhostChunkInvalidationRegistry.forDimension(dim).onChunkMutated(chunkKey);
            assertTrue(session.hasAnyInvalidatedGhost());
            assertTrue(session.isGhostInvalidated(chunkKey));

            // 3. Recall invalidated chunk -> returns INVALIDATED_OR_ABSENT so resend is forced
            final long recalled = session.onRecallGhost(chunkKey, 169, 8, 0.45D);
            assertEquals(PlayerWorkingSetPagerSpi.INVALIDATED_OR_ABSENT, recalled);
            assertFalse(session.canSkipChunkPacketResend(chunkKey, null));

            // 4. Mid-stream teleport bumps sessionGen and drops stale async completion (0049 / S-002)
            final long chunkKey2 = 5678L;
            session.onDirectVisualStreamSubmitted(chunkKey2);
            final long staleGen = session.sessionGen();
            final long newGen = session.bumpSessionGen();
            assertTrue(newGen > staleGen);
            assertFalse(session.onDirectVisualStreamSent(chunkKey2, 111L, staleGen));

            // 5. Halo transfer hands off preserved chunks to destination session (PAGER-06)
            session.stateMachine().recordServerChunkSent(9001L, PlayerWorkingSetStateMachine.ServerResidencyState.SIM_TICKING, 4242L);
            final GoldLeafWorkingSetPager.SessionImpl dst = GoldLeafWorkingSetPager.global().createTestSession(
                dim,
                UUID.randomUUID(),
                778L,
                GhostViewRingTracker.Config::defaults
            );
            assertEquals(1, session.transferPreservedTo(dst, k -> k == 9001L));
            assertEquals(4242L, dst.stateMachine().clientDigestOf(9001L));

            // 6. Clean disk-reloaded ghost skips resend despite zeroed post-reload section epochs,
            //    while invalidated or dirty reloads force resend (M2-GC3h / PAGER-05)
            final long chunkKey3 = 7777L;
            final GhostViewRingTracker tracker = session.ghostTracker();
            final long preUnloadDigest = GhostViewRingTracker.computeSectionEpochDigest(new int[] {42, 17, 9, 0});
            final long zeroReloadDigest = GhostViewRingTracker.computeSectionEpochDigest(new int[] {0, 0, 0, 0});
            assertTrue(tracker.markGhosted(chunkKey3, preUnloadDigest));
            final long recalledClean = tracker.pollRecallDigest(chunkKey3);
            assertEquals(preUnloadDigest, recalledClean);
            assertFalse(tracker.canSkipChunkPacketResend(recalledClean, zeroReloadDigest, false));
            assertTrue(tracker.canSkipChunkPacketResend(recalledClean, zeroReloadDigest, true));
            assertFalse(tracker.canSkipChunkPacketResend(GhostViewRingTracker.INVALIDATED_OR_ABSENT, zeroReloadDigest, true));
            assertFalse(tracker.canSkipChunkPacketResend(GhostViewRingTracker.INVALIDATED_SENTINEL, zeroReloadDigest, true));

            // 7. Disconnect leaves zero tracked chunks or registry entries (S-002)
            session.onPlayerDisconnect();
            dst.onPlayerDisconnect();
            assertEquals(0, session.ghostedCount());
            assertEquals(0, session.stateMachine().trackedCount());
            assertEquals(0, GhostChunkInvalidationRegistry.forDimension(dim).trackedViewerCount());
        } finally {
            GhostChunkInvalidationRegistry.removeDimension(dim);
        }
    }
}
