package dev.leafcraft.goldleaf.threading;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Bounded, lock-free per-region causal seam-flux tracker ({@code goldleaf-ADR-061},
 * {@code REQ-GL-SCHED-008}).
 *
 * <p>Tracks recent cross-section causal events (redstone/piston/fluid/combat boundary crossings)
 * in a fixed {@value #MAX_TRACKED_EDGES}-slot open-addressed table keyed by canonical undirected
 * section edge so {@link ThreadedRegionizer#addChunk} can distinguish true synchronous causal
 * coupling from transient flyer/halo bridges with zero allocation and deterministic {@code S-002}
 * cleanup on region merge/split/reset/destroy.</p>
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-046
 * @trace REQ-GL-SCHED-008, F-001, S-002
 */
public final class RegionSeamFluxTracker {

    public static final int MAX_TRACKED_EDGES = 256;
    public static final int DECAY_INTERVAL_TICKS = 20;
    private static final int MASK = MAX_TRACKED_EDGES - 1;
    private static final int MAX_PROBE = 16;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    private static final VarHandle LONG_ARRAY_VH = MethodHandles.arrayElementVarHandle(long[].class);
    private static final VarHandle INT_ARRAY_VH = MethodHandles.arrayElementVarHandle(int[].class);

    private final long[] edgeKeys = new long[MAX_TRACKED_EDGES];
    private final int[] edgeFlux = new int[MAX_TRACKED_EDGES];
    private int ticksSinceDecay;
    private int activeSlots;

    public RegionSeamFluxTracker() {
        this.reset();
    }

    /**
     * Computes a deterministic, canonical undirected 64-bit hash key for the section edge
     * connecting {@code (secXA, secZA)} and {@code (secXB, secZB)}.
     */
    public static long canonicalEdgeKey(
        final int secXA,
        final int secZA,
        final int secXB,
        final int secZB
    ) {
        final long keyA = (((long) secXA) << 32) ^ (secZA & 0xFFFF_FFFFL);
        final long keyB = (((long) secXB) << 32) ^ (secZB & 0xFFFF_FFFFL);
        final long lo = Math.min(keyA, keyB);
        final long hi = Math.max(keyA, keyB);
        long mixed = (lo * 0x9E37_79B9_7F4A_7C15L) ^ Long.rotateLeft(hi * 0xBF58_476D_1CE4_E5B9L, 27);
        mixed ^= (mixed >>> 30);
        mixed *= 0xBF58_476D_1CE4_E5B9L;
        mixed ^= (mixed >>> 27);
        return mixed == EMPTY_KEY ? 1L : mixed;
    }

    /**
     * Records a causal crossing event of {@code weight} across the section edge
     * {@code (secXA, secZA) <-> (secXB, secZB)}. Must be called on the owning tick thread.
     */
    public void recordCrossing(
        final int secXA,
        final int secZA,
        final int secXB,
        final int secZB,
        final int weight
    ) {
        if (weight <= 0 || (secXA == secXB && secZA == secZB)) {
            return;
        }
        final long key = canonicalEdgeKey(secXA, secZA, secXB, secZB);
        final int start = ((int) (key ^ (key >>> 32))) & MASK;
        int firstEmpty = -1;
        int minSlot = start;
        int minFlux = Integer.MAX_VALUE;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            final int idx = (start + probe) & MASK;
            final long existing = this.edgeKeys[idx];
            if (existing == key) {
                final int updated = Math.min(1_000_000, this.edgeFlux[idx] + weight);
                INT_ARRAY_VH.setRelease(this.edgeFlux, idx, updated);
                return;
            }
            if (existing == EMPTY_KEY) {
                if (firstEmpty < 0) {
                    firstEmpty = idx;
                }
                break;
            }
            final int f = this.edgeFlux[idx];
            if (f < minFlux) {
                minFlux = f;
                minSlot = idx;
            }
        }
        final int targetIdx = firstEmpty >= 0 ? firstEmpty : minSlot;
        final boolean wasEmpty = this.edgeKeys[targetIdx] == EMPTY_KEY;
        INT_ARRAY_VH.setRelease(this.edgeFlux, targetIdx, Math.min(1_000_000, weight));
        LONG_ARRAY_VH.setRelease(this.edgeKeys, targetIdx, key);
        if (wasEmpty) {
            this.activeSlots++;
        }
    }

    /**
     * Lock-free, thread-safe read of the active causal flux score for the section edge
     * {@code (secXA, secZA) <-> (secXB, secZB)}.
     */
    public int getEdgeFlux(final int secXA, final int secZA, final int secXB, final int secZB) {
        if (secXA == secXB && secZA == secZB) {
            return 0;
        }
        final long key = canonicalEdgeKey(secXA, secZA, secXB, secZB);
        final int start = ((int) (key ^ (key >>> 32))) & MASK;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            final int idx = (start + probe) & MASK;
            final long existing = (long) LONG_ARRAY_VH.getAcquire(this.edgeKeys, idx);
            if (existing == key) {
                return (int) INT_ARRAY_VH.getAcquire(this.edgeFlux, idx);
            }
            if (existing == EMPTY_KEY) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * Decays tracked edge scores every {@value #DECAY_INTERVAL_TICKS} ticks so transient
     * single-tick crossings expire cleanly.
     */
    public void onTickEnd() {
        if (this.activeSlots == 0) {
            this.ticksSinceDecay = 0;
            return;
        }
        if (++this.ticksSinceDecay < DECAY_INTERVAL_TICKS) {
            return;
        }
        this.ticksSinceDecay = 0;
        int remaining = 0;
        for (int i = 0; i < MAX_TRACKED_EDGES; i++) {
            final long existing = this.edgeKeys[i];
            if (existing == EMPTY_KEY) {
                continue;
            }
            final int decayed = this.edgeFlux[i] >>> 1;
            if (decayed <= 0) {
                INT_ARRAY_VH.setRelease(this.edgeFlux, i, 0);
                LONG_ARRAY_VH.setRelease(this.edgeKeys, i, EMPTY_KEY);
            } else {
                INT_ARRAY_VH.setRelease(this.edgeFlux, i, decayed);
                remaining++;
            }
        }
        this.activeSlots = remaining;
    }

    public int trackedEdgeCount() {
        return this.activeSlots;
    }

    public void reset() {
        for (int i = 0; i < MAX_TRACKED_EDGES; i++) {
            INT_ARRAY_VH.setRelease(this.edgeFlux, i, 0);
            LONG_ARRAY_VH.setRelease(this.edgeKeys, i, EMPTY_KEY);
        }
        this.ticksSinceDecay = 0;
        this.activeSlots = 0;
    }

    /**
     * Lock-free cross-region query for causal seam flux between two regionizer sections.
     */
    public static int queryWorldEdgeFlux(
        final @Nullable ServerLevel world,
        final int secXA,
        final int secZA,
        final int secXB,
        final int secZB
    ) {
        if (world == null || world.regioniser == null) {
            return 0;
        }
        final int shift = world.regioniser.sectionChunkShift;
        int total = 0;
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regA =
            world.regioniser.getRegionAtUnsynchronised(secXA << shift, secZA << shift);
        if (regA != null) {
            total += readFromRegion(regA, secXA, secZA, secXB, secZB);
        }
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regB =
            world.regioniser.getRegionAtUnsynchronised(secXB << shift, secZB << shift);
        if (regB != null && regB != regA) {
            total += readFromRegion(regB, secXA, secZA, secXB, secZB);
        }
        return total;
    }

    @SuppressWarnings("java:S2583") // ThreadedRegion.getData()/getRegionizedData() are @NullMarked but may be null during init/tests
    private static int readFromRegion(
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region,
        final int secXA,
        final int secZA,
        final int secXB,
        final int secZB
    ) {
        final TickRegions.TickRegionData data = region.getData();
        if (data == null) {
            return 0;
        }
        final RegionizedWorldData worldData = data.getRegionizedData(data.world.worldRegionData);
        if (worldData == null) {
            return 0;
        }
        final RegionSeamFluxTracker tracker = GoldLeafRegionLocals.SEAM_FLUX_TRACKER.get(worldData);
        return tracker != null ? tracker.getEdgeFlux(secXA, secZA, secXB, secZB) : 0;
    }
}
