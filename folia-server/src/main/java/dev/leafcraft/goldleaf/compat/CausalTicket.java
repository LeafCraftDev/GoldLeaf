package dev.leafcraft.goldleaf.compat;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Globally identifiable, region-transfer-invariant causal sequence ticket for compatibility tasks,
 * continuations, and wire-serializable {@link TypedLocalityIntent} operations
 * ({@code goldleaf-ADR-044} {@code COMPAT-06}, {@code COMPAT-07}).
 *
 * <p>Provides a strict, tie-free total order via {@link #compareTotalOrder(CausalTicket)} on
 * {@code (lamportTs, originNodeId, chainId)} so OS-grade wound-wait deadlock breaking never
 * experiences ties or livelock.</p>
 */
public record CausalTicket(
    long chainId,
    long chainSeq,
    long causalParentSeq,
    long lamportTs,
    int originNodeId,
    String affinityKey
) implements Comparable<CausalTicket> {

    public CausalTicket {
        if (chainId <= 0L) {
            throw new IllegalArgumentException("chainId must be > 0, got " + chainId);
        }
        if (chainSeq <= 0L) {
            throw new IllegalArgumentException("chainSeq must be > 0, got " + chainSeq);
        }
        if (causalParentSeq < 0L || causalParentSeq >= chainSeq) {
            throw new IllegalArgumentException(
                "causalParentSeq must satisfy 0 <= parent < chainSeq, got parent="
                    + causalParentSeq + ", chainSeq=" + chainSeq
            );
        }
        if (lamportTs < 0L) {
            throw new IllegalArgumentException("lamportTs must be >= 0, got " + lamportTs);
        }
        Objects.requireNonNull(affinityKey, "affinityKey");
        if (affinityKey.isBlank()) {
            throw new IllegalArgumentException("affinityKey must not be blank");
        }
    }

    public boolean isRoot() {
        return this.chainSeq == 1L && this.causalParentSeq == 0L;
    }

    /**
     * Strict tie-free total order {@code (lamportTs, originNodeId, chainId)} used by
     * {@link CompatWaitForGraph} wound-wait (smaller tuple = older = wins and wounds younger).
     */
    public int compareTotalOrder(final CausalTicket other) {
        Objects.requireNonNull(other, "other");
        int cmp = Long.compare(this.lamportTs, other.lamportTs);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(this.originNodeId, other.originNodeId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Long.compare(this.chainId, other.chainId);
        if (cmp != 0) {
            return cmp;
        }
        return Long.compare(this.chainSeq, other.chainSeq);
    }

    @Override
    public int compareTo(final CausalTicket other) {
        return compareTotalOrder(other);
    }

    /**
     * Lock-free monotonic Lamport logical clock and chain-ID generator.
     */
    public static final class Clock {
        private final int originNodeId;
        private final AtomicLong chainIds = new AtomicLong(1L);
        private final AtomicLong lamport = new AtomicLong(1L);

        public Clock(final int originNodeId) {
            this.originNodeId = originNodeId;
        }

        public int originNodeId() {
            return this.originNodeId;
        }

        public long currentLamport() {
            return this.lamport.get();
        }

        public long tick() {
            return this.lamport.incrementAndGet();
        }

        public long observe(final long remoteLamportTs) {
            return this.lamport.updateAndGet(cur -> Math.max(cur, remoteLamportTs) + 1L);
        }

        public CausalTicket newRoot(final String affinityKey) {
            final long cid = this.chainIds.getAndIncrement();
            final long ts = tick();
            return new CausalTicket(cid, 1L, 0L, ts, this.originNodeId, affinityKey);
        }

        public CausalTicket nextInChain(final CausalTicket predecessor, final String nextAffinityKey) {
            Objects.requireNonNull(predecessor, "predecessor");
            final long ts = observe(predecessor.lamportTs());
            return new CausalTicket(
                predecessor.chainId(),
                predecessor.chainSeq() + 1L,
                predecessor.chainSeq(),
                ts,
                this.originNodeId,
                nextAffinityKey
            );
        }
    }
}
