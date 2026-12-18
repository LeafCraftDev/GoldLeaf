package dev.leafcraft.goldleaf.canary;

import dev.leafcraft.goldleaf.compute.AcquirePoiReachabilityCache;
import dev.leafcraft.goldleaf.storage.ColdChunkSavePolicy;
import dev.leafcraft.goldleaf.storage.GhostViewRingTracker;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code @Tag("Canary")} suite verifying patrol-orbit refault detection on the
 * 2048-slot O(1) shadow ring, mixed-geometry POI cell/epoch isolation, and Bucket 3 degradation
 * curves ({@link ColdChunkSavePolicy} fail-safe saturation and {@link LcaChunkResidencyCache}
 * 300-dirty FIFO rotation).
 *
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-038, goldleaf-ADR-047
 * @trace S-002, S-005
 */
@Tag("Canary")
final class PatrolRefaultAndPoiCanaryTest {

    @Test
    void shadowRing2048Detects300And1500ChunkPatrolOrbitsCleanly() {
        assertEquals(2048, GhostViewRingTracker.SHADOW_RING_CAPACITY);

        // 1. 300-chunk patrol orbit
        final GhostViewRingTracker t300 = new GhostViewRingTracker(new GhostViewRingTracker.Config(true, 2, 1, 32, 0.50D));
        for (int i = 0; i < 300; i++) {
            final long key = (i == 0) ? Long.MIN_VALUE : (long) i;
            t300.markGhosted(key, 1000L + i, true);
            assertTrue(t300.onLeaveBroadcastView(key));
        }
        int hits300 = 0;
        for (int i = 0; i < 44; i++) {
            final long key = (i == 0) ? Long.MIN_VALUE : (long) i;
            if (t300.recordShadowRefaultCheck(key, 512, 10, 0.40D)) {
                hits300++;
            }
        }
        assertEquals(44, hits300);
        assertTrue(t300.effectiveEvictMargin() > 2);

        // 2. 1,500-chunk patrol orbit fits inside 2048-slot shadow ring and detects oldest-chunk refaults
        final GhostViewRingTracker t1500 = new GhostViewRingTracker(new GhostViewRingTracker.Config(true, 2, 1, 32, 0.50D));
        for (int i = 1; i <= 1_500; i++) {
            t1500.markGhosted(i, 2000L + i, true);
            assertTrue(t1500.onLeaveBroadcastView(i));
        }
        assertEquals(1_500, t1500.shadowRingCount());
        int hits1500 = 0;
        for (int i = 1; i <= 64; i++) {
            if (t1500.recordShadowRefaultCheck(i, 2048, 10, 0.40D)) {
                hits1500++;
            }
        }
        assertEquals(64, hits1500, "1,500-chunk patrol orbit must detect all 64 oldest refaults on 2048-slot ring");
        assertTrue(t1500.effectiveEvictMargin() > 2);
    }

    @Test
    void mixedGeometryTrappedVsFreeVillagerIsolationAndImmediateEpochInvalidation() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final AcquirePoiReachabilityCache cache = new AcquirePoiReachabilityCache();
        final BlockPos trapped = new BlockPos(0, 64, 0);
        final BlockPos freeVillager = new BlockPos(15, 64, 15);
        final BlockPos poi = new BlockPos(30, 64, 0);

        final AtomicInteger mobEpoch = new AtomicInteger(5);
        final AtomicInteger poiEpoch = new AtomicInteger(9);
        final LevelChunkSection mobSection = Mockito.mock(LevelChunkSection.class);
        final LevelChunkSection poiSection = Mockito.mock(LevelChunkSection.class);
        Mockito.when(mobSection.paper$getSectionEpoch()).thenAnswer(inv -> mobEpoch.get());
        Mockito.when(poiSection.paper$getSectionEpoch()).thenAnswer(inv -> poiEpoch.get());

        final LevelChunk mobChunk = Mockito.mock(LevelChunk.class);
        final LevelChunk poiChunk = Mockito.mock(LevelChunk.class);
        Mockito.when(mobChunk.getSections()).thenReturn(new LevelChunkSection[] {mobSection});
        Mockito.when(poiChunk.getSections()).thenReturn(new LevelChunkSection[] {poiSection});

        final ServerLevel level = Mockito.mock(ServerLevel.class);
        Mockito.when(level.getSectionIndex(64)).thenReturn(0);
        Mockito.when(level.getChunkIfLoaded(0, 0)).thenReturn(mobChunk);
        Mockito.when(level.getChunkIfLoaded(1, 0)).thenReturn(poiChunk);

        cache.recordUnreachable(level, trapped, poi, 1_000L);
        assertTrue(cache.isNegativelyCached(level, trapped, poi, 1_001L));
        assertFalse(
            cache.isNegativelyCached(level, freeVillager, poi, 1_001L),
            "Trapped villager at (0,64,0) must never poison free villager at (15,64,15) in same 16x16x16 section"
        );

        // Wall broken / door opened bumps section epoch -> immediate invalidation before TTL expires
        mobEpoch.incrementAndGet();
        assertFalse(cache.isNegativelyCached(level, trapped, poi, 1_001L));
        mobEpoch.decrementAndGet();
        poiEpoch.incrementAndGet();
        assertFalse(cache.isNegativelyCached(level, trapped, poi, 1_001L));
    }

    @Test
    void coldChunkSavePolicy65kCurveFailsSafeToPersistenceAndNeverSkipsModifiedOrWarmChunks() {
        final ColdChunkSavePolicy policy = new ColdChunkSavePolicy();
        int persistedCount = 0;
        final int totalDistinct = 65_536;
        for (int i = 0; i < totalDistinct; i++) {
            final long key = ChunkPos.pack(i & 255, i >>> 8);
            policy.recordFreshGeneration("minecraft:overworld", key);
            // Modified or warm chunks must NEVER be falsely skipped at any sketch load
            assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, true, false, 0L, key, true, 100L, 2));
            assertFalse(policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 100L, key, true, 100L, 2));
            // Single-visit cold chunk degrades fail-safe toward persistence under hash collisions
            if (!policy.shouldSkipSave("minecraft:overworld", true, true, false, false, 0L, key, true, 100L, 2)) {
                persistedCount++;
            }
        }
        final double falsePersistRate = (double) persistedCount / (double) totalDistinct;
        assertTrue(
            falsePersistRate > 0.25D && falsePersistRate < 0.65D,
            "Expected fail-safe 65k single-visit collision curve (~37-45% false persistence), got " + falsePersistRate
        );
        assertEquals(totalDistinct, policy.persistedModified());
        assertEquals(totalDistinct, policy.persistedWarm());
    }

    @Test
    void lcaChunkResidencyCache300DirtyPlus212CleanFifoRotationAdmitsNewCleanWithoutStarvation() {
        final LcaChunkResidencyCache cache = new LcaChunkResidencyCache(512, 16L * 1024L * 1024L);
        for (int i = 0; i < 300; i++) {
            final long dirtyKey = ChunkPos.pack(i, 0);
            cache.installBaseFrame(dirtyKey, dummyFrame());
            assertTrue(cache.recordDirtyVoxel(dirtyKey, 0, 7, 123));
        }
        for (int i = 0; i < 212; i++) {
            cache.installBaseFrame(ChunkPos.pack(i, 1), dummyFrame());
        }
        assertEquals(512, cache.residentCount());

        int admitted = 0;
        for (int i = 0; i < 50; i++) {
            final long freshKey = ChunkPos.pack(i, 2);
            cache.installBaseFrame(freshKey, dummyFrame());
            if (cache.getReadSnapshot(freshKey) != null) {
                admitted++;
            }
        }
        assertTrue(admitted >= 48, "300-dirty FIFO rotation must admit new clean frames without starvation, got " + admitted + "/50");
        assertEquals(512, cache.residentCount());
        for (int i = 0; i < 300; i++) {
            assertEquals(123, cache.readLiveRuntimeStateId(ChunkPos.pack(i, 0), 0, 7, 0, 0));
        }
    }

    private static RawChunkFrameSnapshot dummyFrame() {
        return new RawChunkFrameSnapshot(new byte[128], 4189, -4, 24, 128, new int[0]);
    }
}
