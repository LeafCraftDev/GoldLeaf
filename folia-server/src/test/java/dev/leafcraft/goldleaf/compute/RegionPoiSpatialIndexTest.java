package dev.leafcraft.goldleaf.compute;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 differential parity and safety tests for {@link RegionPoiSpatialIndex}
 * ({@code goldleaf-ADR-008}, {@code goldleaf-ADR-035}, {@code DSN-2}).
 */
class RegionPoiSpatialIndexTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class MockChunkSource implements RegionPoiSpatialIndex.ChunkSectionSource {
        final int minSecY = -4;
        final int maxSecY = 19;
        final AtomicLong epoch = new AtomicLong(1L);
        final Long2ObjectOpenHashMap<PoiSection[]> chunkSections = new Long2ObjectOpenHashMap<>();
        int nonOwnedChunkX = Integer.MIN_VALUE;
        int nonOwnedChunkZ = Integer.MIN_VALUE;
        int loadCalls = 0;

        void addPoi(final BlockPos pos, final Holder<PoiType> type) {
            final int cx = pos.getX() >> 4;
            final int sy = pos.getY() >> 4;
            final int cz = pos.getZ() >> 4;
            final long key = (((long) cx) & 0xFFFFFFFFL) | (((long) cz) << 32);
            PoiSection[] secs = this.chunkSections.get(key);
            if (secs == null) {
                secs = new PoiSection[this.maxSecY - this.minSecY + 1];
                this.chunkSections.put(key, secs);
            }
            final int idx = sy - this.minSecY;
            if (secs[idx] == null) {
                secs[idx] = new PoiSection(() -> { });
            }
            secs[idx].add(pos, type);
            this.epoch.incrementAndGet();
        }

        void removePoi(final BlockPos pos) {
            final int cx = pos.getX() >> 4;
            final int sy = pos.getY() >> 4;
            final int cz = pos.getZ() >> 4;
            final long key = (((long) cx) & 0xFFFFFFFFL) | (((long) cz) << 32);
            final PoiSection[] secs = this.chunkSections.get(key);
            if (secs != null) {
                final PoiSection sec = secs[sy - this.minSecY];
                if (sec != null) {
                    sec.remove(pos);
                    this.epoch.incrementAndGet();
                }
            }
        }

        List<PoiRecord> referenceNearest(
            final BlockPos center,
            final int range,
            final double maxDistSq,
            final PoiManager.Occupancy occ,
            final int max
        ) {
            final int lx = (center.getX() - range) >> 4;
            final int lz = (center.getZ() - range) >> 4;
            final int ux = (center.getX() + range) >> 4;
            final int uz = (center.getZ() + range) >> 4;
            final List<PoiRecord> all = new ArrayList<>();
            for (int cz = lz; cz <= uz; cz++) {
                for (int cx = lx; cx <= ux; cx++) {
                    final PoiSection[] secs = this.chunkSections.get((((long) cx) & 0xFFFFFFFFL) | (((long) cz) << 32));
                    if (secs == null) {
                        continue;
                    }
                    for (int sy = this.minSecY; sy <= this.maxSecY; sy++) {
                        final PoiSection sec = secs[sy - this.minSecY];
                        if (sec == null) {
                            continue;
                        }
                        sec.getRecords(h -> true, occ).forEach(rec -> {
                            final BlockPos p = rec.getPos();
                            if (Math.abs(p.getX() - center.getX()) <= range
                                && Math.abs(p.getZ() - center.getZ()) <= range
                                && p.distSqr(center) <= maxDistSq) {
                                all.add(rec);
                            }
                        });
                    }
                }
            }
            all.sort(
                Comparator.comparingDouble((PoiRecord r) -> r.getPos().distSqr(center))
                    .thenComparingInt(r -> r.getPos().getZ() >> 4)
                    .thenComparingInt(r -> r.getPos().getX() >> 4)
                    .thenComparingInt(r -> r.getPos().getY() >> 4)
            );
            return all.size() > max ? all.subList(0, max) : all;
        }

        @Override
        public int minSectionY() {
            return this.minSecY;
        }

        @Override
        public int maxSectionY() {
            return this.maxSecY;
        }

        @Override
        public long structureEpoch() {
            return this.epoch.get();
        }

        @Override
        public boolean ownsChunk(final int chunkX, final int chunkZ) {
            return !(chunkX == this.nonOwnedChunkX && chunkZ == this.nonOwnedChunkZ);
        }

        @Override
        public RegionPoiSpatialIndex.@Nullable ChunkPoiBucket loadChunkBucket(
            final int chunkX,
            final int chunkZ,
            final boolean load
        ) {
            this.loadCalls++;
            final PoiSection[] secs = this.chunkSections.get((((long) chunkX) & 0xFFFFFFFFL) | (((long) chunkZ) << 32));
            return RegionPoiSpatialIndex.buildBucketFromSections(
                this.minSecY,
                this.maxSecY,
                sy -> secs == null ? null : secs[sy - this.minSecY]
            );
        }
    }

    @Test
    void nearestAndAnyQueriesMatchVanillaOrderingAndTieBreakingAcrossRandomLayouts() {
        final Holder<PoiType> home = BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.HOME);
        final Holder<PoiType> librarian = BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.LIBRARIAN);

        final MockChunkSource src = new MockChunkSource();
        final Random rng = new Random(0x5EED1234L);
        for (int i = 0; i < 60; i++) {
            final BlockPos p = new BlockPos(rng.nextInt(96) - 48, rng.nextInt(80) + 16, rng.nextInt(96) - 48);
            src.addPoi(p, (i & 1) == 0 ? home : librarian);
        }
        // Deliberate exact distance tie across distinct chunks (chunkZ, chunkX, sectionY tie-breaker)
        src.addPoi(new BlockPos(20, 64, 0), home);
        src.addPoi(new BlockPos(-20, 64, 0), home);
        src.addPoi(new BlockPos(0, 64, 20), home);
        src.addPoi(new BlockPos(0, 64, -20), home);

        final RegionPoiSpatialIndex index = new RegionPoiSpatialIndex();
        final BlockPos center = new BlockPos(0, 64, 0);
        final List<PoiRecord> actual = new ArrayList<>();
        assertTrue(index.tryFindNearestFromSource(
            src, h -> true, null, center, 48, 48.0D * 48.0D, PoiManager.Occupancy.HAS_SPACE, true, 5, actual
        ));
        final List<PoiRecord> expected = src.referenceNearest(center, 48, 48.0D * 48.0D, PoiManager.Occupancy.HAS_SPACE, 5);
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).getPos(), actual.get(i).getPos(),
                "Nearest POI mismatch at rank " + i);
        }

        // Second identical query must reuse cached buckets with zero new load calls
        final int loadsAfterFirst = src.loadCalls;
        final List<PoiRecord> second = new ArrayList<>();
        assertTrue(index.tryFindNearestFromSource(
            src, h -> true, null, center, 48, 48.0D * 48.0D, PoiManager.Occupancy.HAS_SPACE, true, 5, second
        ));
        assertEquals(loadsAfterFirst, src.loadCalls, "Cached buckets must avoid re-loading chunks on repeated scans");
        assertEquals(actual, second);

        // Verify findAnyFromSource respects Y-section bounds & max cap
        final List<PoiRecord> anyRes = new ArrayList<>();
        assertTrue(index.tryFindAnyFromSource(
            src, h -> h.equals(home), null, null, center, 48, 48.0D * 48.0D, PoiManager.Occupancy.ANY, true, 3, anyRes
        ));
        assertEquals(3, anyRes.size());
        for (final PoiRecord r : anyRes) {
            assertEquals(home, r.getPoiType());
            assertTrue(r.getPos().distSqr(center) <= 48.0D * 48.0D);
        }
    }

    @Test
    void liveTicketClaimUpdatesWithoutBucketRebuildAndEpochGuardsFailClosed() throws Exception {
        final Holder<PoiType> home = BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.HOME);
        final MockChunkSource src = new MockChunkSource();
        final BlockPos p1 = new BlockPos(4, 64, 4);
        final BlockPos p2 = new BlockPos(12, 64, 4);
        src.addPoi(p1, home);
        src.addPoi(p2, home);

        final RegionPoiSpatialIndex index = new RegionPoiSpatialIndex();
        final BlockPos origin = new BlockPos(0, 64, 0);
        final List<PoiRecord> first = new ArrayList<>();
        assertTrue(index.tryFindNearestFromSource(
            src, h -> true, null, origin, 32, 32.0D * 32.0D, PoiManager.Occupancy.HAS_SPACE, true, 2, first
        ));
        assertEquals(List.of(p1, p2), first.stream().map(PoiRecord::getPos).toList());
        final int loadsBeforeClaim = src.loadCalls;

        // Claim ticket in-place via PoiRecord#acquireTicket() -> must immediately hide p1 with ZERO bucket rebuild
        final Method acquireTicket = PoiRecord.class.getDeclaredMethod("acquireTicket");
        acquireTicket.setAccessible(true);
        assertTrue((boolean) acquireTicket.invoke(first.get(0)));

        final List<PoiRecord> afterClaim = new ArrayList<>();
        assertTrue(index.tryFindNearestFromSource(
            src, h -> true, null, origin, 32, 32.0D * 32.0D, PoiManager.Occupancy.HAS_SPACE, true, 2, afterClaim
        ));
        assertEquals(List.of(p2), afterClaim.stream().map(PoiRecord::getPos).toList());
        assertEquals(loadsBeforeClaim, src.loadCalls, "Ticket claim must not invalidate spatial buckets");

        // Structural removal bumps structureEpoch -> index must rebuild and drop p2
        src.removePoi(p2);
        final List<PoiRecord> afterRemove = new ArrayList<>();
        assertTrue(index.tryFindNearestFromSource(
            src, h -> true, null, origin, 32, 32.0D * 32.0D, PoiManager.Occupancy.ANY, true, 2, afterRemove
        ));
        assertEquals(List.of(p1), afterRemove.stream().map(PoiRecord::getPos).toList());
        assertTrue(src.loadCalls > loadsBeforeClaim, "Structural mutation must rebuild buckets");

        // Cross-region chunk -> must fail closed (return false)
        src.nonOwnedChunkX = 1;
        src.nonOwnedChunkZ = 0;
        final List<PoiRecord> crossRegion = new ArrayList<>();
        assertFalse(index.tryFindNearestFromSource(
            src, h -> true, null, origin, 32, 32.0D * 32.0D, PoiManager.Occupancy.ANY, true, 2, crossRegion
        ));
        assertTrue(crossRegion.isEmpty());
        src.nonOwnedChunkX = Integer.MIN_VALUE;

        // DSN-2: invalidateAll() during predicate execution must fail closed without emitting stale results
        final AtomicBoolean invalidated = new AtomicBoolean(false);
        final List<PoiRecord> midInvalidate = new ArrayList<>();
        assertFalse(index.tryFindNearestFromSource(
            src,
            h -> true,
            pos -> {
                if (invalidated.compareAndSet(false, true)) {
                    index.invalidateAll();
                }
                return true;
            },
            origin, 32, 32.0D * 32.0D, PoiManager.Occupancy.ANY, true, 2, midInvalidate
        ));
        assertTrue(midInvalidate.isEmpty(), "Mid-query invalidation must fail closed cleanly (DSN-2)");
        assertEquals(0, index.cachedBucketCount());
    }
}
