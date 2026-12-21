package dev.leafcraft.goldleaf.audit;

import io.github.dailystruggle.anvil.audit.LcauArchiveFormat;
import io.github.dailystruggle.anvil.audit.LcauArchiveFormat.AuditEvent;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-allocation per-Folia-region primitive {@code long[]} ring buffer ({@code 24 B}/slot) for
 * tick-thread causal action capture ({@code goldleaf-ADR-055}, {@code AUDIT-04}, {@code S-004},
 * {@code S-005}).
 *
 * <p>Each event packs directly into three primitive {@code long} words ({@code 24 B}) with zero
 * heap allocations, zero {@code BlockState}/{@code Location}/{@code ItemStack} clones, and zero
 * locks on the owning Folia region tick thread—preserving Paper's
 * {@code hopper.disable-move-event: true} optimization and {@code goldleaf-ADR-053}'s zero-Full-GC
 * stillness SLO. On saturation, drops deterministically without ever blocking a tick thread,
 * increments {@code auditRingDropsTotal}, and emits a rate-limited {@code WARNING}.</p>
 *
 * @governedBy goldleaf-ADR-055, goldleaf-ADR-053
 * @trace REQ-GL-STOR-011, S-004, S-005, F-001
 */
public final class RegionAuditRing {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionAuditRing.class);
    public static final int MIN_SLOTS = 1_024;
    public static final int MAX_SLOTS = 65_536;
    private static final long WARN_INTERVAL_NANOS = 10_000_000_000L; // 10 s rate limit

    /** Outcome status for lock-free non-destructive reverse peeks against this ring ({@code goldleaf-ADR-044}, {@code S-005}). */
    public enum PeekStatus {
        /** Exact historical block state resolved directly from ring slots. */
        EXACT_STATE,
        /** Ring covers {@code [targetTick, latest]} with zero drops and no mutation touched {@code (x, y, z)}. */
        UNMODIFIED_SINCE_TARGET,
        /** Ring cannot prove exact state (empty, dropped events, wrapped, or target predates retained window). */
        INCONCLUSIVE
    }

    /** Result of a non-destructive reverse peek on {@link RegionAuditRing}. */
    public record PeekResult(PeekStatus status, int blockStateId, long resolvedTick) {
    }

    public static final PeekResult INCONCLUSIVE_RESULT = new PeekResult(PeekStatus.INCONCLUSIVE, -1, -1L);

    /** Zero-allocation visitor for recent local voxel deltas in {@link #forEachRecentInAabb}. */
    @FunctionalInterface
    public interface RecentVoxelDeltaVisitor {
        void accept(
            long tick,
            long mutationSeq,
            int x,
            int y,
            int z,
            int oldStateId,
            int newStateId,
            int flags
        );
    }

    private static final int RECENT_TICK_BUCKETS = 64;
    private static final int RECENT_TICK_BUCKET_MASK = RECENT_TICK_BUCKETS - 1;

    private final String worldId;
    private final int regionX;
    private final int regionZ;
    private final int capacity;
    private final int mask;
    private final long[] slots; // 3 longs (24 bytes) per slot
    private final long[] bucketTicks = new long[RECENT_TICK_BUCKETS];
    private final long[] bucketStartSeqs = new long[RECENT_TICK_BUCKETS];
    private final long[] bucketEndSeqs = new long[RECENT_TICK_BUCKETS];
    private final long[] bucketChunkMasks = new long[RECENT_TICK_BUCKETS];
    private volatile long latestBucketTick = Long.MIN_VALUE;
    private volatile int latestBucketSlot = -1;
    private final AtomicReference<byte[][]> metaPayloads = new AtomicReference<>();
    private final AtomicLong writeSeq = new AtomicLong(0L);
    private final AtomicLong readSeq = new AtomicLong(0L);
    private final AtomicLong droppedEvents = new AtomicLong(0L);
    private final AtomicLong lastDropWarnNanos = new AtomicLong(0L);

    public RegionAuditRing(final String worldId, final int regionX, final int regionZ, final int capacity) {
        this.worldId = Objects.requireNonNull(worldId, "worldId");
        if (capacity < MIN_SLOTS || capacity > MAX_SLOTS || (capacity & (capacity - 1)) != 0) {
            throw new IllegalArgumentException(
                "RegionAuditRing capacity must be a power of two in [1024, 65536], got " + capacity
            );
        }
        this.regionX = regionX;
        this.regionZ = regionZ;
        this.capacity = capacity;
        this.mask = capacity - 1;
        this.slots = new long[capacity * 3];
    }

    public String worldId() {
        return this.worldId;
    }

    public int regionX() {
        return this.regionX;
    }

    public int regionZ() {
        return this.regionZ;
    }

    public int capacity() {
        return this.capacity;
    }

    public long droppedEvents() {
        return this.droppedEvents.get();
    }

    public int pendingCount() {
        return (int) Math.max(0L, this.writeSeq.getAcquire() - this.readSeq.getAcquire());
    }

    /**
     * Enqueues a primitive action event on the owning Folia region thread with strictly {@code 0}
     * heap allocations and {@code 0} blocking waits ({@code AUDIT-04}, {@code S-005}).
     *
     * @return {@code true} if accepted, {@code false} if saturated (dropped deterministically)
     */
    public boolean offer(
        final long tick,
        final int x,
        final int y,
        final int z,
        final int actorId,
        final int action,
        final int oldState,
        final int newState,
        final int amount,
        final long rootCauseId
    ) {
        return offerWithMeta(tick, x, y, z, actorId, action, oldState, newState, amount, rootCauseId, null);
    }

    /**
     * Enqueues a primitive action event with optional UTF-8/NBT metadata payload (allocated lazily
     * only when {@code metaBytes != null}, keeping hot block/hopper ticks at strictly {@code 0}
     * heap allocations and {@code 0} blocking waits; {@code AUDIT-04}, {@code S-005}).
     *
     * @return {@code true} if accepted, {@code false} if saturated (dropped deterministically)
     */
    public boolean offerWithMeta(
        final long tick,
        final int x,
        final int y,
        final int z,
        final int actorId,
        final int action,
        final int oldState,
        final int newState,
        final int amount,
        final long rootCauseId,
        final byte @Nullable [] metaBytes
    ) {
        final long w = this.writeSeq.getPlain();
        final long r = this.readSeq.getAcquire();
        if (w - r >= this.capacity) {
            final long drops = this.droppedEvents.incrementAndGet();
            final long now = System.nanoTime();
            final long prev = this.lastDropWarnNanos.getPlain();
            if (now - prev >= WARN_INTERVAL_NANOS && this.lastDropWarnNanos.compareAndSet(prev, now)) {
                LOGGER.warn(
                    "[GoldLeaf-Audit S-004] RegionAuditRing saturated for {} ({},{}); totalDrops={}",
                    this.worldId, this.regionX, this.regionZ, drops
                );
            }
            return false;
        }
        final int slotIdx = (int) (w & this.mask);
        final int base = slotIdx * 3;
        final boolean isContainer = action == LcauArchiveFormat.ACTION_CONTAINER_ADD
            || action == LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
        final int fieldA = oldState & 0xFFFF;
        final int fieldB = isContainer ? (amount & 0xFFFF) : (newState & 0xFFFF);

        this.slots[base] = packCoords(x, y, z);
        this.slots[base + 1] = (((long) (action & 0xFF)) << 56)
            | (((long) (actorId & 0xFFFFFF)) << 32)
            | (((long) fieldA) << 16)
            | ((long) fieldB);
        this.slots[base + 2] = ((tick & 0xFFFF_FFFFL) << 32) | (rootCauseId & 0xFFFF_FFFFL);
        if (metaBytes != null && metaBytes.length > 0) {
            byte[][] mp = this.metaPayloads.get();
            if (mp == null) {
                final byte[][] fresh = new byte[this.capacity][];
                mp = this.metaPayloads.compareAndSet(null, fresh) ? fresh : this.metaPayloads.get();
            }
            mp[slotIdx] = metaBytes;
        } else {
            final byte[][] mp = this.metaPayloads.get();
            if (mp != null && mp[slotIdx] != null) {
                mp[slotIdx] = null;
            }
        }
        if (action == LcauArchiveFormat.ACTION_BLOCK_BREAK
            || action == LcauArchiveFormat.ACTION_BLOCK_PLACE
            || action == LcauArchiveFormat.ACTION_BLOCK_CHANGE) {
            recordRecentTickBucket(tick, w, chunkBloomBit(x >> 4, z >> 4));
        }
        this.writeSeq.setRelease(w + 1L);
        return true;
    }

    private void recordRecentTickBucket(final long tick, final long seq, final long chunkBit) {
        int bSlot = this.latestBucketSlot;
        if (bSlot < 0 || this.latestBucketTick != tick) {
            bSlot = (bSlot + 1) & RECENT_TICK_BUCKET_MASK;
            this.bucketTicks[bSlot] = tick;
            this.bucketStartSeqs[bSlot] = seq;
            this.bucketEndSeqs[bSlot] = seq + 1L;
            this.bucketChunkMasks[bSlot] = chunkBit;
            this.latestBucketTick = tick;
            this.latestBucketSlot = bSlot;
        } else {
            this.bucketChunkMasks[bSlot] |= chunkBit;
            this.bucketEndSeqs[bSlot] = seq + 1L;
        }
    }

    /** Computes the deterministic 64-bit spatial Bloom bit for chunk {@code (chunkX, chunkZ)}. */
    public static long chunkBloomBit(final int chunkX, final int chunkZ) {
        final int h = (chunkX * 31) ^ (chunkZ * 997);
        return 1L << (h & 63);
    }

    /** Computes the union 64-bit spatial Bloom mask covering all chunks intersecting the AABB. */
    public static long queryChunkMask64(final int minX, final int minZ, final int maxX, final int maxZ) {
        final int minCx = minX >> 4;
        final int maxCx = maxX >> 4;
        final int minCz = minZ >> 4;
        final int maxCz = maxZ >> 4;
        if ((long) (maxCx - minCx + 1) * (long) (maxCz - minCz + 1) >= 64L) {
            return -1L;
        }
        long mask = 0L;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                mask |= chunkBloomBit(cx, cz);
            }
        }
        return mask;
    }

    /**
     * Non-allocating recent-tail AABB block-mutation query with {@code O(1)} per-tick 64-bit chunk
     * spatial Bloom short-circuiting ({@code goldleaf-ADR-056} {@code KTELEM-04}, {@code S-005}).
     *
     * <p>Reads {@link #writeSeq} via {@code getAcquire()} (avoiding locks on the region tick
     * thread) and verifies post-read slot stability ({@code wCheck - seq < capacity - 1}) with
     * {@link VarHandle#loadLoadFence()} to guarantee zero torn reads under concurrent writes.</p>
     */
    public int forEachRecentInAabb(
        final int minX,
        final int minY,
        final int minZ,
        final int maxX,
        final int maxY,
        final int maxZ,
        final long sinceMutationSeq,
        final long tickEpochBase,
        final RecentVoxelDeltaVisitor visitor
    ) {
        Objects.requireNonNull(visitor, "visitor");
        final long wNow = this.writeSeq.getAcquire();
        if (wNow <= 0L) {
            return 0;
        }
        final int headBucket = this.latestBucketSlot;
        if (headBucket < 0) {
            return 0;
        }
        final long minRetainedSeq = Math.max(0L, wNow - this.capacity + 1L);
        final long queryMask = queryChunkMask64(minX, minZ, maxX, maxZ);
        int visited = 0;

        for (int b = 0; b < RECENT_TICK_BUCKETS; b++) {
            final int slot = (headBucket - b) & RECENT_TICK_BUCKET_MASK;
            final long startSeq = this.bucketStartSeqs[slot];
            final long endSeq = this.bucketEndSeqs[slot];
            final long bucketMask = this.bucketChunkMasks[slot];
            VarHandle.loadLoadFence();
            if (endSeq <= startSeq || endSeq <= minRetainedSeq || endSeq <= sinceMutationSeq + 1L) {
                continue;
            }
            if ((bucketMask & queryMask) == 0L) {
                continue; // O(1) spatial Bloom short-circuit (KTELEM-04, Rule D-011)
            }
            final long clampedStart = Math.max(startSeq, Math.max(minRetainedSeq, sinceMutationSeq + 1L));
            final long clampedEnd = Math.min(endSeq, wNow);
            for (long seq = clampedStart; seq < clampedEnd; seq++) {
                final int base = ((int) (seq & this.mask)) * 3;
                final long w0 = this.slots[base];
                final long w1 = this.slots[base + 1];
                final long w2 = this.slots[base + 2];
                VarHandle.loadLoadFence();
                final long wCheck = this.writeSeq.getAcquire();
                if (wCheck - seq >= this.capacity - 1L) {
                    continue; // Writer lapped this slot; skip fail-closed without torn data
                }
                final int action = (int) ((w1 >>> 56) & 0xFFL);
                if (action != LcauArchiveFormat.ACTION_BLOCK_BREAK
                    && action != LcauArchiveFormat.ACTION_BLOCK_PLACE
                    && action != LcauArchiveFormat.ACTION_BLOCK_CHANGE) {
                    continue;
                }
                final int x = unpackX(w0);
                final int y = unpackY(w0);
                final int z = unpackZ(w0);
                if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
                    continue;
                }
                final long tick = tickEpochBase + ((w2 >>> 32) & 0xFFFF_FFFFL);
                final int oldState = (int) ((w1 >>> 16) & 0xFFFFL);
                final int newState = (int) (w1 & 0xFFFFL);
                visitor.accept(tick, seq, x, y, z, oldState, newState, action);
                visited++;
            }
        }
        return visited;
    }

    /**
     * Drains up to {@code maxEvents} packed entries into {@code target} on an off-tick worker
     * thread ({@code S-005}).
     */
    public int drainTo(final List<AuditEvent> target, final int maxEvents, final long tickEpochBase) {
        Objects.requireNonNull(target, "target");
        if (maxEvents <= 0) {
            return 0;
        }
        long r = this.readSeq.getPlain();
        final long w = this.writeSeq.getAcquire();
        final int avail = (int) Math.min(w - r, maxEvents);
        if (avail <= 0) {
            return 0;
        }
        final byte[][] mp = this.metaPayloads.get();
        for (int i = 0; i < avail; i++) {
            final int slotIdx = (int) (r & this.mask);
            final int base = slotIdx * 3;
            final long w0 = this.slots[base];
            final long w1 = this.slots[base + 1];
            final long w2 = this.slots[base + 2];

            final int x = unpackX(w0);
            final int z = unpackZ(w0);
            final int y = unpackY(w0);
            final int action = (int) ((w1 >>> 56) & 0xFFL);
            final int actorId = (int) ((w1 >>> 32) & 0xFFFFFFL);
            final int fieldA = (int) ((w1 >>> 16) & 0xFFFFL);
            final int fieldB = (int) (w1 & 0xFFFFL);
            final long tick = tickEpochBase + ((w2 >>> 32) & 0xFFFF_FFFFL);
            final long rootCauseId = w2 & 0xFFFF_FFFFL;

            final boolean isContainer = action == LcauArchiveFormat.ACTION_CONTAINER_ADD
                || action == LcauArchiveFormat.ACTION_CONTAINER_REMOVE;
            final int oldState = fieldA;
            final int newState = isContainer ? 0 : fieldB;
            final int amount = isContainer ? (short) fieldB : 0;
            final byte[] rawMeta = mp != null ? mp[slotIdx] : null;
            if (mp != null && rawMeta != null) {
                mp[slotIdx] = null;
            }

            target.add(new AuditEvent(
                tick,
                this.worldId,
                x,
                y,
                z,
                actorId,
                action,
                oldState,
                newState,
                amount,
                rawMeta,
                rootCauseId
            ));
            r++;
        }
        this.readSeq.setRelease(r);
        return avail;
    }

    /**
     * Reusable caller-owned primitive SoA batch for zero-boxing off-tick ring draining
     * ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-055}, {@code S-005}).
     */
    public static final class SoaAuditBatch {
        public long[] ticks;
        public int[] xs;
        public int[] ys;
        public int[] zs;
        public int[] actors;
        public byte[] actions;
        public int[] oldStates;
        public int[] newStates;
        public int[] amounts;
        public int[] metaIds;
        public byte[][] rawMetaPayloads;
        public long[] causeIds;

        public SoaAuditBatch(final int initialCapacity) {
            final int cap = Math.max(16, initialCapacity);
            this.ticks = new long[cap];
            this.xs = new int[cap];
            this.ys = new int[cap];
            this.zs = new int[cap];
            this.actors = new int[cap];
            this.actions = new byte[cap];
            this.oldStates = new int[cap];
            this.newStates = new int[cap];
            this.amounts = new int[cap];
            this.metaIds = new int[cap];
            this.rawMetaPayloads = new byte[cap][];
            this.causeIds = new long[cap];
        }

        public void ensureCapacity(final int needed) {
            if (this.ticks.length >= needed) {
                return;
            }
            int next = this.ticks.length;
            while (next < needed) {
                next = Math.max(needed, next << 1);
            }
            this.ticks = new long[next];
            this.xs = new int[next];
            this.ys = new int[next];
            this.zs = new int[next];
            this.actors = new int[next];
            this.actions = new byte[next];
            this.oldStates = new int[next];
            this.newStates = new int[next];
            this.amounts = new int[next];
            this.metaIds = new int[next];
            this.rawMetaPayloads = new byte[next][];
            this.causeIds = new long[next];
        }
    }

    /**
     * Drains up to {@code maxEvents} packed entries directly into a reusable primitive
     * {@link SoaAuditBatch} with zero {@link AuditEvent} allocations on the off-tick flush path
     * ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-055}, {@code S-005}).
     */
    public int drainToSoa(final SoaAuditBatch target, final int maxEvents, final long tickEpochBase) {
        Objects.requireNonNull(target, "target");
        if (maxEvents <= 0) {
            return 0;
        }
        long r = this.readSeq.getPlain();
        final long w = this.writeSeq.getAcquire();
        final int avail = (int) Math.min(w - r, maxEvents);
        if (avail <= 0) {
            return 0;
        }
        target.ensureCapacity(avail);
        final long[] ticks = target.ticks;
        final int[] xs = target.xs;
        final int[] ys = target.ys;
        final int[] zs = target.zs;
        final int[] actors = target.actors;
        final byte[] actions = target.actions;
        final int[] oldStates = target.oldStates;
        final int[] newStates = target.newStates;
        final int[] amounts = target.amounts;
        final int[] metaIds = target.metaIds;
        final byte[][] rawMetas = target.rawMetaPayloads;
        final long[] causeIds = target.causeIds;
        final byte[][] mp = this.metaPayloads.get();
        for (int i = 0; i < avail; i++) {
            final int slotIdx = (int) (r & this.mask);
            final int base = slotIdx * 3;
            final long w0 = this.slots[base];
            final long w1 = this.slots[base + 1];
            final long w2 = this.slots[base + 2];

            final int action = (int) ((w1 >>> 56) & 0xFFL);
            final int fieldA = (int) ((w1 >>> 16) & 0xFFFFL);
            final int fieldB = (int) (w1 & 0xFFFFL);
            final boolean isContainer = action == LcauArchiveFormat.ACTION_CONTAINER_ADD
                || action == LcauArchiveFormat.ACTION_CONTAINER_REMOVE;

            ticks[i] = tickEpochBase + ((w2 >>> 32) & 0xFFFF_FFFFL);
            xs[i] = unpackX(w0);
            ys[i] = unpackY(w0);
            zs[i] = unpackZ(w0);
            actors[i] = (int) ((w1 >>> 32) & 0xFFFFFFL);
            actions[i] = (byte) action;
            oldStates[i] = fieldA;
            newStates[i] = isContainer ? 0 : fieldB;
            amounts[i] = isContainer ? (short) fieldB : 0;
            metaIds[i] = 0;
            if (mp != null) {
                final byte[] rawMeta = mp[slotIdx];
                rawMetas[i] = rawMeta;
                if (rawMeta != null) {
                    mp[slotIdx] = null;
                }
            } else {
                rawMetas[i] = null;
            }
            causeIds[i] = w2 & 0xFFFF_FFFFL;
            r++;
        }
        this.readSeq.setRelease(r);
        return avail;
    }

    /**
     * Lock-free, non-destructive reverse peek for the block state at {@code (x, y, z)} at or before
     * {@code targetTick} without advancing {@code readSeq} or interfering with off-tick drains
     * ({@code goldleaf-ADR-044}, {@code goldleaf-ADR-055}, {@code S-004}, {@code S-005}).
     *
     * <p>Guards every slot read with a seqlock-style {@code writeSeq} distance check so concurrent
     * wrap-around writes fail closed with {@link PeekStatus#INCONCLUSIVE} rather than returning
     * torn coordinates or states.</p>
     */
    public PeekResult peekBlockStateAtTick(
        final int x,
        final int y,
        final int z,
        final long targetTick,
        final long tickEpochBase
    ) {
        final long wBefore = this.writeSeq.getAcquire();
        if (wBefore <= 0L) {
            return INCONCLUSIVE_RESULT;
        }
        final long dropsBefore = this.droppedEvents.get();
        if (dropsBefore != 0L) {
            return INCONCLUSIVE_RESULT;
        }
        final long oldestIdx = Math.max(0L, wBefore - this.capacity + 1L);
        final long targetCoord = packCoords(x, y, z);

        boolean foundAfter = false;
        int stateBeforeEarliestAfter = -1;
        long oldestSeenTick = Long.MAX_VALUE;

        for (long idx = wBefore - 1L; idx >= oldestIdx; idx--) {
            final int base = ((int) (idx & this.mask)) * 3;
            final long w0 = this.slots[base];
            final long w1 = this.slots[base + 1];
            final long w2 = this.slots[base + 2];
            VarHandle.loadLoadFence();
            final long wCheck = this.writeSeq.getAcquire();
            if (wCheck - idx >= this.capacity - 1L) {
                return INCONCLUSIVE_RESULT;
            }
            final long tick = tickEpochBase + ((w2 >>> 32) & 0xFFFF_FFFFL);
            if (tick < oldestSeenTick) {
                oldestSeenTick = tick;
            }
            if (w0 != targetCoord) {
                continue;
            }
            final int action = (int) ((w1 >>> 56) & 0xFFL);
            if (action != LcauArchiveFormat.ACTION_BLOCK_BREAK
                && action != LcauArchiveFormat.ACTION_BLOCK_PLACE
                && action != LcauArchiveFormat.ACTION_BLOCK_CHANGE) {
                continue;
            }
            final int oldState = (int) ((w1 >>> 16) & 0xFFFFL);
            final int newState = (int) (w1 & 0xFFFFL);
            if (tick <= targetTick) {
                if (this.droppedEvents.get() != 0L) {
                    return INCONCLUSIVE_RESULT;
                }
                return new PeekResult(PeekStatus.EXACT_STATE, newState, tick);
            }
            foundAfter = true;
            stateBeforeEarliestAfter = oldState;
        }

        if (this.droppedEvents.get() != 0L) {
            return INCONCLUSIVE_RESULT;
        }
        final long wFinal = this.writeSeq.getAcquire();
        if (wFinal - oldestIdx >= this.capacity - 1L) {
            return INCONCLUSIVE_RESULT;
        }
        if (oldestSeenTick <= targetTick) {
            if (foundAfter) {
                return new PeekResult(PeekStatus.EXACT_STATE, stateBeforeEarliestAfter, targetTick);
            }
            return new PeekResult(PeekStatus.UNMODIFIED_SINCE_TARGET, -1, targetTick);
        }
        return INCONCLUSIVE_RESULT;
    }

    static long packCoords(final int x, final int y, final int z) {
        final long ux = ((long) x) & 0x3FFFFFFL;
        final long uz = ((long) z) & 0x3FFFFFFL;
        final long uy = ((long) (y + 2048)) & 0xFFFL;
        return (ux << 38) | (uz << 12) | uy;
    }

    static int unpackX(final long w0) {
        return (int) (w0 >> 38); // Arithmetic shift sign-extends 26-bit coordinate
    }

    static int unpackZ(final long w0) {
        return (int) ((w0 << 26) >> 38); // Sign-extends 26-bit coordinate
    }

    static int unpackY(final long w0) {
        return ((int) (w0 & 0xFFFL)) - 2048;
    }
}
