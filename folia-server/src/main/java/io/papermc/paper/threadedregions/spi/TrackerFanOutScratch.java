package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import java.util.Arrays;

/**
 * Per-region reusable scratch arrays for Phase-Split Read-Only EntityTracker fan-out stored in
 * {@link PaperRegionLocals#TRACKER_FAN_OUT_SCRATCH} ({@code goldleaf-ADR-039},
 * {@code goldleaf-ADR-046}).
 *
 * <p>Deterministically drops all {@link NearbyPlayers.TrackedChunk} references on region reset,
 * merge, split, and teardown ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-039
 * @trace REGION-01, REGION-06, F-001, S-002
 */
public final class TrackerFanOutScratch {

    public static final byte ACTION_NEEDS_VISIBILITY = 1;
    public static final byte ACTION_STATIONARY = 2;
    public static final byte ACTION_SPATIAL_UNCHANGED = 4;
    public static final byte ACTION_SPATIAL_DELTA = 8;

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final int[] EMPTY_INTS = new int[0];
    private static final int[][] EMPTY_INT_ROWS = new int[0][];
    private static final NearbyPlayers.TrackedChunk[] EMPTY_CHUNKS = new NearbyPlayers.TrackedChunk[0];

    private byte[] actions = EMPTY_BYTES;
    private NearbyPlayers.TrackedChunk[] chunks = EMPTY_CHUNKS;
    private int[] addCounts = EMPTY_INTS;
    private int[] removeCounts = EMPTY_INTS;
    private int[][] addSlots = EMPTY_INT_ROWS;
    private int[][] removeSlots = EMPTY_INT_ROWS;

    public byte[] ensureActions(final int minLen) {
        if (this.actions.length < minLen) {
            this.actions = new byte[Math.max(minLen, this.actions.length << 1)];
        }
        return this.actions;
    }

    public NearbyPlayers.TrackedChunk[] ensureChunks(final int minLen) {
        if (this.chunks.length < minLen) {
            this.chunks = new NearbyPlayers.TrackedChunk[Math.max(minLen, this.chunks.length << 1)];
        }
        return this.chunks;
    }

    public void ensureDeltaCapacity(final int minLen) {
        if (this.addCounts.length < minLen) {
            final int next = Math.max(minLen, Math.max(64, this.addCounts.length << 1));
            this.addCounts = new int[next];
            this.removeCounts = new int[next];
            this.addSlots = Arrays.copyOf(this.addSlots, next);
            this.removeSlots = Arrays.copyOf(this.removeSlots, next);
        }
    }

    public void clearEntityDelta(final int entityIdx) {
        this.addCounts[entityIdx] = 0;
        this.removeCounts[entityIdx] = 0;
    }

    public void recordAddSlot(final int entityIdx, final int slot) {
        final int idx = this.addCounts[entityIdx];
        int[] row = this.addSlots[entityIdx];
        if (row == null) {
            row = new int[8];
            this.addSlots[entityIdx] = row;
        } else if (idx >= row.length) {
            row = Arrays.copyOf(row, row.length << 1);
            this.addSlots[entityIdx] = row;
        }
        row[idx] = slot;
        this.addCounts[entityIdx] = idx + 1;
    }

    public void recordRemoveSlot(final int entityIdx, final int slot) {
        final int idx = this.removeCounts[entityIdx];
        int[] row = this.removeSlots[entityIdx];
        if (row == null) {
            row = new int[8];
            this.removeSlots[entityIdx] = row;
        } else if (idx >= row.length) {
            row = Arrays.copyOf(row, row.length << 1);
            this.removeSlots[entityIdx] = row;
        }
        row[idx] = slot;
        this.removeCounts[entityIdx] = idx + 1;
    }

    public int addCount(final int entityIdx) {
        return this.addCounts[entityIdx];
    }

    public int[] addSlotsRow(final int entityIdx) {
        return this.addSlots[entityIdx];
    }

    public int removeCount(final int entityIdx) {
        return this.removeCounts[entityIdx];
    }

    public int[] removeSlotsRow(final int entityIdx) {
        return this.removeSlots[entityIdx];
    }

    public void reset() {
        this.actions = EMPTY_BYTES;
        this.chunks = EMPTY_CHUNKS;
        this.addCounts = EMPTY_INTS;
        this.removeCounts = EMPTY_INTS;
        this.addSlots = EMPTY_INT_ROWS;
        this.removeSlots = EMPTY_INT_ROWS;
    }
}
