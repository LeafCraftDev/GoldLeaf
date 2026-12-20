package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperCompatStatusSpi.EntityStatusSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.RegionStatusDelta;
import io.papermc.paper.spi.PaperCompatStatusSpi.ServerMetricsSnapshot;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedEntityStatus;
import io.papermc.paper.spi.PaperCompatStatusSpi.TimestampedServerMetrics;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for {@link GlobalStatusPlane}: join-seeded zero cold-miss reads, lock-free MPSC
 * delta drain, roster stability between ticks (zero {@code O(N)} per-tick copies), RCU metrics and
 * force-load snapshots, and dormant zero-allocation behavior under
 * {@code -Dgoldleaf.locality.strict=true} ({@code goldleaf-ADR-044} §3.2, §12 Gate 1A,
 * {@code COMPAT-01}, {@code COMPAT-02}).
 */
final class GlobalStatusPlaneTest {

    private GlobalStatusPlane plane;

    @BeforeEach
    void setUp() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        this.plane = new GlobalStatusPlane();
        PaperCompatStatusSpi.register(this.plane);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        PaperCompatStatusSpi.resetDefault();
    }

    @Test
    void joinSeedingPreventsColdMissNullAndRosterOnlySwapsOnJoinQuit() {
        final UUID p1 = UUID.randomUUID();
        final EntityStatusSnapshot initial = new EntityStatusSnapshot(
            p1, "Steve", "world", 0.0d, 64.0d, 0.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 0, true, true, false, null, 1L
        );
        this.plane.seedPlayerJoin(initial);

        final List<UUID> rosterAfterJoin = this.plane.getOnlinePlayerIds();
        assertEquals(List.of(p1), rosterAfterJoin);
        assertNotNull(this.plane.getEntityStatus(p1));
        assertEquals(0.0d, this.plane.getEntityStatus(p1).x());

        // Publish region status delta and drain on global tick: roster reference must NOT reallocate/copy.
        final EntityStatusSnapshot updated = new EntityStatusSnapshot(
            p1, "Steve", "world", 42.5d, 70.0d, -12.0d, 90.0f, 0.0f,
            18.0d, 20.0d, 19, 0, 3, true, true, false, null, 2L
        );
        this.plane.publishRegionStatusDelta(new RegionStatusDelta(1L, "world", updated, false));
        assertEquals(1, this.plane.drainPendingDeltas());
        assertEquals(42.5d, this.plane.getEntityStatus(p1).x());
        assertSame(rosterAfterJoin, this.plane.getOnlinePlayerIds());

        // Quit removes player from both roster and entity table.
        this.plane.onPlayerQuit(p1);
        assertTrue(this.plane.getOnlinePlayerIds().isEmpty());
        assertNull(this.plane.getEntityStatus(p1));
    }

    @Test
    void supportsConcurrentMultiRegionDeltaPublishingAndRcuMetricsAndForceLoadedSnapshots() throws InterruptedException {
        final int regions = 8;
        final int deltasPerRegion = 200;
        final ExecutorService pool = Executors.newFixedThreadPool(regions);
        final CountDownLatch latch = new CountDownLatch(regions);
        try {
            for (int r = 0; r < regions; r++) {
                final int regionId = r + 1;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < deltasPerRegion; i++) {
                            final UUID id = new UUID(regionId, i);
                            this.plane.publishRegionStatusDelta(new RegionStatusDelta(
                                regionId, "world",
                                new EntityStatusSnapshot(
                                    id, "E" + i, "world", i, 64.0d, regionId, 0.0f, 0.0f,
                                    20.0d, 20.0d, 20, 0, 0, true, false, false, null, i
                                ),
                                false
                            ));
                        }
                        this.plane.recordRegionTickMetrics(regionId, "world", 12_000_000L, 4, 32);
                        this.plane.updateWorldTickableTileEntities("world", regionId, 10);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(regions * deltasPerRegion, this.plane.drainPendingDeltas());
        assertEquals(regions * 10, this.plane.getWorldTickableTileEntities("world"));

        final ServerMetricsSnapshot metrics = this.plane.getServerMetrics();
        assertEquals(regions, metrics.activeRegionCount());
        assertEquals(20.0d, metrics.tps1m(), 0.01d);
        assertEquals(12.0d, metrics.averageTickTimeMs(), 0.5d);

        // RCU force-loaded chunks snapshot
        this.plane.updateForceLoadedChunk("world", 100L, true);
        this.plane.updateForceLoadedChunk("world", 50L, true);
        assertTrue(this.plane.isChunkForceLoaded("world", 50L));
        assertTrue(this.plane.isChunkForceLoaded("world", 100L));
        assertArrayEquals(new long[] {50L, 100L}, this.plane.getForceLoadedChunks("world"));
        this.plane.updateForceLoadedChunk("world", 50L, false);
        assertFalse(this.plane.isChunkForceLoaded("world", 50L));
    }

    @Test
    void remainsDormantWithZeroPublishWorkUnderStrictLocalityMode() {
        System.setProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY, "true");
        assertFalse(this.plane.isStatusPlaneActive());

        final UUID p1 = UUID.randomUUID();
        this.plane.seedPlayerJoin(new EntityStatusSnapshot(
            p1, "Strict", "world", 0.0d, 64.0d, 0.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 0, true, true, false, null, 1L
        ));
        assertEquals(0L, this.plane.deltasPublished());
        assertEquals(0, this.plane.trackedEntityCount());
        assertNull(this.plane.getEntityStatus(p1));
    }

    @Test
    void boundedTemporalStatusAndMetricsRingsSupportLockFreeHistoryAndQuitCleanup() {
        final AtomicLong clock = new AtomicLong(1_000L);
        final GlobalStatusPlane timedPlane = new GlobalStatusPlane(clock::get);
        final UUID playerId = UUID.randomUUID();

        timedPlane.seedPlayerJoin(new EntityStatusSnapshot(
            playerId, "Alex", "world", 1.0d, 64.0d, 1.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 0, true, true, false, null, 10L
        ));
        for (int i = 1; i <= 70; i++) {
            clock.set(1_000L + i * 100L);
            final long tick = 10L + i;
            timedPlane.publishRegionStatusDelta(new RegionStatusDelta(
                1L,
                "world",
                new EntityStatusSnapshot(
                    playerId, "Alex", "world", 1.0d + i, 64.0d, 1.0d, 0.0f, 0.0f,
                    20.0d, 20.0d, 20, 0, i, true, true, false, null, tick
                ),
                false
            ));
            timedPlane.drainPendingDeltas();
        }

        // Exact historical tick within 64-entry ring (latest tick is 80, oldest retained is 17).
        final TimestampedEntityStatus atTick50 = timedPlane.getEntityStatusAtTick(playerId, 50L);
        assertNotNull(atTick50);
        assertEquals(50L, atTick50.snapshot().publishedTick());
        assertEquals(41.0d, atTick50.snapshot().x());

        // Tick older than bounded 64-slot ring returns null (zero unbounded RAM growth).
        assertNull(timedPlane.getEntityStatusAtTick(playerId, 10L));

        // Wall-time lookup resolves latest snapshot <= targetWallTimeMillis.
        final TimestampedEntityStatus atWall5050 = timedPlane.getEntityStatusAtWallTime(playerId, 5_050L);
        assertNotNull(atWall5050);
        assertEquals(5_000L, atWall5050.publishedWallTimeMillis());
        assertEquals(50L, atWall5050.snapshot().publishedTick());

        // Metrics ring records wall-time samples lock-free.
        clock.set(10_000L);
        timedPlane.recordRegionTickMetrics(1L, "world", 10_000_000L, 1, 16);
        clock.set(11_000L);
        timedPlane.recordRegionTickMetrics(1L, "world", 80_000_000L, 1, 16);
        final TimestampedServerMetrics earlyMetrics = timedPlane.getServerMetricsAtWallTime(10_500L);
        assertNotNull(earlyMetrics);
        assertEquals(10_000L, earlyMetrics.publishedWallTimeMillis());
        assertEquals(20.0d, earlyMetrics.snapshot().tps1m(), 0.01d);

        // Quit immediately reclaims entity history ring (S-002).
        timedPlane.onPlayerQuit(playerId);
        assertNull(timedPlane.getEntityStatusAtTick(playerId, 50L));
        assertNull(timedPlane.getEntityStatusAtWallTime(playerId, 5_050L));
    }
}
