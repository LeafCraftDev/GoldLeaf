package io.papermc.paper.threadedregions.spi;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;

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

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final NearbyPlayers.TrackedChunk[] EMPTY_CHUNKS = new NearbyPlayers.TrackedChunk[0];

    private byte[] actions = EMPTY_BYTES;
    private NearbyPlayers.TrackedChunk[] chunks = EMPTY_CHUNKS;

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

    public void reset() {
        this.actions = EMPTY_BYTES;
        this.chunks = EMPTY_CHUNKS;
    }
}
