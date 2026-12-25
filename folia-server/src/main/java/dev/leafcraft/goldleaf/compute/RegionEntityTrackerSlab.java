package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.ref.Cleaner;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.util.Mth;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Region-thread-confined ({@code F-001}) persistent 64-byte-aligned off-heap tracker delta slab
 * evaluated via Tier-1 C11 ({@code gl_entity_tracker_eval_batch}) before
 * {@link net.minecraft.server.level.ChunkMap}'s tracker loop ({@code goldleaf-ADR-028},
 * {@code goldleaf-ADR-035}).
 *
 * <p>Computes exact vanilla position ({@code >= 7.62939453125E-6}), yaw/pitch ({@code >= 1}),
 * and head-yaw ({@code >= 1}) deltas for eligible tracked entities in one contiguous C11 pass so
 * stationary entities can skip {@code PositionPath}, {@code Mth.packDegrees},
 * {@code createMovePacket}, and {@code sendDirtyEntityData} with 100% vanilla packet parity.</p>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-035
 * @trace F-001, S-001, S-002, S-005
 */
@NullMarked
public final class RegionEntityTrackerSlab implements AutoCloseable {

    public static final int RECORD_STRIDE = 64;
    public static final int MAX_CAPACITY = 65536;
    public static final byte FLAG_POS_CHANGED = 1;
    public static final byte FLAG_ROT_CHANGED = 2;
    public static final byte FLAG_HEAD_ROT_CHANGED = 4;

    private static final double POS_EPS_SQ = 7.62939453125E-6D;
    private static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final NativeOffHeapAllocator.SegmentPool TRACKER_POOL = new NativeOffHeapAllocator.SegmentPool(
        64L * 1024L,
        8L * 1024L * 1024L,
        16,
        32L * 1024L * 1024L,
        4096L
    );
    private static final AtomicLong TOTAL_BATCH_EVALUATED = new AtomicLong(0L);
    private static final AtomicLong TOTAL_FAST_PATH_SKIPS = new AtomicLong(0L);

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private NativeOffHeapAllocator.@Nullable NativeBlock backingBlock;
    private @Nullable AtomicBoolean blockReleased;
    private Cleaner.@Nullable Cleanable blockCleanable;
    private @Nullable MemorySegment inRecords;
    private @Nullable MemorySegment outFlags;
    private int[] scratchBatchIndices = new int[0];
    private int capacity;

    public RegionEntityTrackerSlab() {
    }

    public static long totalBatchEvaluated() {
        return TOTAL_BATCH_EVALUATED.get();
    }

    public static long totalFastPathSkips() {
        return TOTAL_FAST_PATH_SKIPS.get();
    }

    public static void recordFastPathSkip() {
        TOTAL_FAST_PATH_SKIPS.incrementAndGet();
    }

    public static void recordInlineTickStats(final int evaluated, final int skipped) {
        if (evaluated > 0) {
            TOTAL_BATCH_EVALUATED.addAndGet(evaluated);
        }
        if (skipped > 0) {
            TOTAL_FAST_PATH_SKIPS.addAndGet(skipped);
        }
    }

    public static void shutdownAll() {
        TRACKER_POOL.drainAll();
    }

    public int capacity() {
        return this.capacity;
    }

    public boolean isClosed() {
        return this.closed.get();
    }

    /**
     * Reusable region-thread-local index map from {@code trackerEntities} slot to batch slot.
     */
    public int[] scratchBatchIndices(final int minLen) {
        if (this.scratchBatchIndices.length < minLen) {
            this.scratchBatchIndices = new int[Math.max(minLen, this.scratchBatchIndices.length << 1)];
        }
        return this.scratchBatchIndices;
    }

    /**
     * Ensures off-heap storage for at least {@code minCount} 64-byte records (clamped to
     * {@link #MAX_CAPACITY}). Returns the usable capacity, or {@code 0} if closed.
     */
    public int ensureCapacity(final int minCount) {
        if (this.closed.get() || minCount <= 0) {
            return 0;
        }
        final int target = Math.min(MAX_CAPACITY, minCount);
        if (this.capacity >= target && this.inRecords != null && this.outFlags != null) {
            return this.capacity;
        }
        int nextCap = Math.max(256, this.capacity == 0 ? 512 : this.capacity);
        while (nextCap < target && nextCap < MAX_CAPACITY) {
            nextCap = Math.min(MAX_CAPACITY, nextCap << 1);
        }
        final NativeOffHeapAllocator.NativeBlock oldBlock = this.backingBlock;
        final AtomicBoolean oldReleased = this.blockReleased;
        final Cleaner.Cleanable oldCleanable = this.blockCleanable;
        final long inBytes = (((long) nextCap * RECORD_STRIDE) + 4095L) & ~4095L;
        final long outBytes = ((long) nextCap + 63L) & ~63L;
        final long totalBytes = inBytes + outBytes;
        final NativeOffHeapAllocator.NativeBlock newBlock = TRACKER_POOL.acquire(totalBytes);
        final AtomicBoolean newReleased = new AtomicBoolean(false);
        final Cleaner.Cleanable newCleanable;
        try {
            final MemorySegment seg = newBlock.segment();
            final MemorySegment newIn = seg.asSlice(0L, inBytes);
            final MemorySegment newOut = seg.asSlice(inBytes, outBytes);
            newCleanable = NativeOffHeapAllocator.registerOwnerReleaseCleaner(
                this,
                newBlock,
                TRACKER_POOL,
                newReleased
            );
            this.backingBlock = newBlock;
            this.blockReleased = newReleased;
            this.blockCleanable = newCleanable;
            this.inRecords = newIn;
            this.outFlags = newOut;
            this.capacity = nextCap;
        } catch (final RuntimeException ex) {
            if (newReleased.compareAndSet(false, true)) {
                TRACKER_POOL.release(newBlock);
            }
            throw ex;
        }
        if (oldBlock != null && oldReleased != null && oldReleased.compareAndSet(false, true)) {
            TRACKER_POOL.release(oldBlock);
        }
        if (oldCleanable != null) {
            oldCleanable.clean();
        }
        return this.capacity;
    }

    public void writeRecord(
        final int index,
        final double curX,
        final double curY,
        final double curZ,
        final double baseX,
        final double baseY,
        final double baseZ,
        final float yRot,
        final float xRot,
        final float yHeadRot,
        final byte lastYRot,
        final byte lastXRot,
        final byte lastYHeadRot
    ) {
        final MemorySegment in = this.inRecords;
        if (in == null || index < 0 || index >= this.capacity) {
            return;
        }
        final long off = (long) index * RECORD_STRIDE;
        in.set(DOUBLE_LE, off, curX);
        in.set(DOUBLE_LE, off + 8L, curY);
        in.set(DOUBLE_LE, off + 16L, curZ);
        in.set(DOUBLE_LE, off + 24L, baseX);
        in.set(DOUBLE_LE, off + 32L, baseY);
        in.set(DOUBLE_LE, off + 40L, baseZ);
        in.set(FLOAT_LE, off + 48L, yRot);
        in.set(FLOAT_LE, off + 52L, xRot);
        in.set(FLOAT_LE, off + 56L, yHeadRot);
        in.set(ValueLayout.JAVA_BYTE, off + 60L, lastYRot);
        in.set(ValueLayout.JAVA_BYTE, off + 61L, lastXRot);
        in.set(ValueLayout.JAVA_BYTE, off + 62L, lastYHeadRot);
        in.set(ValueLayout.JAVA_BYTE, off + 63L, (byte) 0);
    }

    /**
     * Evaluates {@code count} records via Tier-1 C11 ({@code gl_entity_tracker_eval_batch}),
     * falling back transparently to the bit-exact Java reference loop if native is unavailable.
     */
    public boolean evaluateBatch(final int count) {
        if (this.closed.get() || count <= 0 || count > this.capacity) {
            return false;
        }
        final MemorySegment in = this.inRecords;
        final MemorySegment out = this.outFlags;
        if (in == null || out == null) {
            return false;
        }
        TOTAL_BATCH_EVALUATED.addAndGet(count);
        final NativeComputeRing ring = NativeComputeRing.forCurrentThread();
        final int rc = ring.enqueueTrackerDelta(20L, in, out, count)
            ? ring.submitSingleAndPollStatus()
            : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
        if (rc == GoldLeafNativeBridge.GL_OK) {
            return true;
        }
        evaluateJavaReference(in, out, count);
        return true;
    }

    public static void evaluateJavaReference(
        final MemorySegment in,
        final MemorySegment out,
        final int count
    ) {
        for (int i = 0; i < count; i++) {
            final long off = (long) i * RECORD_STRIDE;
            final double dx = in.get(DOUBLE_LE, off) - in.get(DOUBLE_LE, off + 24L);
            final double dy = in.get(DOUBLE_LE, off + 8L) - in.get(DOUBLE_LE, off + 32L);
            final double dz = in.get(DOUBLE_LE, off + 16L) - in.get(DOUBLE_LE, off + 40L);
            int flags = 0;
            if (dx * dx + dy * dy + dz * dz >= POS_EPS_SQ) {
                flags |= FLAG_POS_CHANGED;
            }
            final byte yr = Mth.packDegrees(in.get(FLOAT_LE, off + 48L));
            final byte xr = Mth.packDegrees(in.get(FLOAT_LE, off + 52L));
            final byte lastYr = in.get(ValueLayout.JAVA_BYTE, off + 60L);
            final byte lastXr = in.get(ValueLayout.JAVA_BYTE, off + 61L);
            if (Math.abs(yr - lastYr) >= 1 || Math.abs(xr - lastXr) >= 1) {
                flags |= FLAG_ROT_CHANGED;
            }
            final byte hr = Mth.packDegrees(in.get(FLOAT_LE, off + 56L));
            final byte lastHr = in.get(ValueLayout.JAVA_BYTE, off + 62L);
            if (Math.abs(hr - lastHr) >= 1) {
                flags |= FLAG_HEAD_ROT_CHANGED;
            }
            out.set(ValueLayout.JAVA_BYTE, i, (byte) flags);
        }
    }

    public byte readFlags(final int index) {
        final MemorySegment out = this.outFlags;
        if (out == null || index < 0 || index >= this.capacity) {
            return (byte) (FLAG_POS_CHANGED | FLAG_ROT_CHANGED | FLAG_HEAD_ROT_CHANGED);
        }
        return out.get(ValueLayout.JAVA_BYTE, index);
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            final NativeOffHeapAllocator.NativeBlock block = this.backingBlock;
            final AtomicBoolean guard = this.blockReleased;
            final Cleaner.Cleanable cleanable = this.blockCleanable;
            this.backingBlock = null;
            this.blockReleased = null;
            this.blockCleanable = null;
            this.inRecords = null;
            this.outFlags = null;
            this.capacity = 0;
            this.scratchBatchIndices = new int[0];
            if (block != null && guard != null && guard.compareAndSet(false, true)) {
                TRACKER_POOL.release(block);
            }
            if (cleanable != null) {
                cleanable.clean();
            }
        }
    }
}
