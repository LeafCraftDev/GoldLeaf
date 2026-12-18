package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * Per-region zero-latency Section-Epoch &amp; Environmental Waitqueue mapping watched
 * {@code (chunkX, sectionY, chunkZ)} coordinates, chunk sky-light columns, sunrise/weather
 * sensitivity, and {@code dayTime}-scheduled transitions to dormant timer-wheel slot IDs
 * ({@code goldleaf-ADR-049}, {@code TICKLESS-03}).
 *
 * <p>Uses flat primitive reverse-index arrays per slot (up to {@code 27} watched sections in a
 * {@code 3x3x3} bounding-box neighborhood) and pooled {@link IntArrayList} buckets so sleep,
 * wakeup, and section-mutation drains avoid steady-state heap allocation. Strictly owned by a
 * single Folia region {@code TickThread} ({@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-008, ADR-115
 * @trace TICKLESS-03, S-001, S-002, F-001
 */
public final class SectionEpochWaitQueue {

    public static final int MAX_WATCHED_SECTIONS = 27;
    private static final int UNINDEXED = -1;
    private static final int INITIAL_SLOT_CAPACITY = 64;
    private static final int MAX_POOLED_LISTS = 256;

    private static final class SlotBucket {
        int[] slots = new int[4];
        byte[] subIndices = new byte[4];
        int size;

        int add(final int slot, final byte subIdx) {
            final int pos = this.size;
            if (pos >= this.slots.length) {
                final int next = this.slots.length << 1;
                this.slots = Arrays.copyOf(this.slots, next);
                this.subIndices = Arrays.copyOf(this.subIndices, next);
            }
            this.slots[pos] = slot;
            this.subIndices[pos] = subIdx;
            this.size = pos + 1;
            return pos;
        }

        void clear() {
            this.size = 0;
        }
    }

    private final Long2ObjectOpenHashMap<SlotBucket> sectionBuckets = new Long2ObjectOpenHashMap<>(64, 0.75F);
    private final Long2ObjectOpenHashMap<SlotBucket> sunColumnBuckets = new Long2ObjectOpenHashMap<>(16, 0.75F);
    private final IntArrayList sunSensitiveSlots = new IntArrayList(16);
    private final IntArrayList dayTimeScheduledSlots = new IntArrayList(16);
    private final ArrayDeque<SlotBucket> bucketPool = new ArrayDeque<>(32);

    private long[] slotSectionKeys = new long[INITIAL_SLOT_CAPACITY * MAX_WATCHED_SECTIONS];
    private int[] slotSectionPos = new int[INITIAL_SLOT_CAPACITY * MAX_WATCHED_SECTIONS];
    private byte[] slotSectionCounts = new byte[INITIAL_SLOT_CAPACITY];
    private long[] slotSunColumnKeys = new long[INITIAL_SLOT_CAPACITY];
    private int[] slotSunColumnPos = new int[INITIAL_SLOT_CAPACITY];
    private int[] slotSunListIndex = new int[INITIAL_SLOT_CAPACITY];
    private int[] slotDayTimeListIndex = new int[INITIAL_SLOT_CAPACITY];
    private int[] drainScratch = new int[32];

    public SectionEpochWaitQueue() {
        Arrays.fill(this.slotSectionPos, UNINDEXED);
        Arrays.fill(this.slotSunColumnPos, UNINDEXED);
        Arrays.fill(this.slotSunListIndex, UNINDEXED);
        Arrays.fill(this.slotDayTimeListIndex, UNINDEXED);
    }

    /**
     * Collision-free 64-bit key for {@code (chunkX, sectionY, chunkZ)} covering all vanilla
     * Minecraft coordinates ({@code 22} signed bits each for chunk X/Z, {@code 20} signed bits
     * for {@code sectionY}).
     */
    public static long packSectionKey(final int chunkX, final int sectionY, final int chunkZ) {
        return (((long) chunkX & 0x3FFFFFL) << 42)
            | (((long) chunkZ & 0x3FFFFFL) << 20)
            | ((long) sectionY & 0xFFFFFL);
    }

    public int watchedBucketCount() {
        return this.sectionBuckets.size();
    }

    public int sunSensitiveCount() {
        return this.sunSensitiveSlots.size();
    }

    public int dayTimeScheduledCount() {
        return this.dayTimeScheduledSlots.size();
    }

    /**
     * Registers {@code slot} in all {@code 27} sections of the {@code 3x3x3} neighborhood
     * centered on {@code (centerChunkX, centerSectionY, centerChunkZ)}, plus optional
     * sun-sensitive and {@code dayTime}-schedule waitqueues.
     */
    public void register(
        final int slot,
        final int centerChunkX,
        final int centerSectionY,
        final int centerChunkZ,
        final boolean sunSensitive,
        final boolean dayTimeScheduled
    ) {
        this.ensureSlotCapacity(slot + 1);
        if (this.slotSectionCounts[slot] > 0
            || this.slotSunListIndex[slot] != UNINDEXED
            || this.slotDayTimeListIndex[slot] != UNINDEXED) {
            this.unlink(slot);
        }

        final int base = slot * MAX_WATCHED_SECTIONS;
        int idx = 0;
        for (int dz = -1; dz <= 1; dz++) {
            final int cz = centerChunkZ + dz;
            for (int dx = -1; dx <= 1; dx++) {
                final int cx = centerChunkX + dx;
                for (int dy = -1; dy <= 1; dy++) {
                    final long key = packSectionKey(cx, centerSectionY + dy, cz);
                    this.slotSectionKeys[base + idx] = key;
                    this.slotSectionPos[base + idx] = this.addToBucket(this.sectionBuckets, key, slot, (byte) idx);
                    idx++;
                }
            }
        }
        this.slotSectionCounts[slot] = (byte) idx;

        if (sunSensitive) {
            final int sunIdx = this.sunSensitiveSlots.size();
            this.sunSensitiveSlots.add(slot);
            this.slotSunListIndex[slot] = sunIdx;
            final long colKey = CoordinateUtils.getChunkKey(centerChunkX, centerChunkZ);
            this.slotSunColumnKeys[slot] = colKey;
            this.slotSunColumnPos[slot] = this.addToBucket(this.sunColumnBuckets, colKey, slot, (byte) 0);
        }
        if (dayTimeScheduled) {
            final int dtIdx = this.dayTimeScheduledSlots.size();
            this.dayTimeScheduledSlots.add(slot);
            this.slotDayTimeListIndex[slot] = dtIdx;
        }
    }

    /**
     * Deterministically removes {@code slot} from every section bucket and environmental
     * waitqueue ({@code S-002}).
     */
    public void unlink(final int slot) {
        if (slot < 0 || slot >= this.slotSectionCounts.length) {
            return;
        }
        final int count = this.slotSectionCounts[slot];
        if (count > 0) {
            final int base = slot * MAX_WATCHED_SECTIONS;
            for (int i = 0; i < count; i++) {
                final long key = this.slotSectionKeys[base + i];
                final int pos = this.slotSectionPos[base + i];
                this.slotSectionPos[base + i] = UNINDEXED;
                if (pos != UNINDEXED) {
                    this.removeFromSectionBucketO1(key, pos);
                }
            }
            this.slotSectionCounts[slot] = 0;
        }
        final int sunIdx = this.slotSunListIndex[slot];
        if (sunIdx != UNINDEXED) {
            this.swapRemove(this.sunSensitiveSlots, this.slotSunListIndex, slot, sunIdx);
            final int colPos = this.slotSunColumnPos[slot];
            this.slotSunColumnPos[slot] = UNINDEXED;
            if (colPos != UNINDEXED) {
                this.removeFromSunColumnBucketO1(this.slotSunColumnKeys[slot], colPos);
            }
            this.slotSunColumnKeys[slot] = 0L;
        }
        final int dtIdx = this.slotDayTimeListIndex[slot];
        if (dtIdx != UNINDEXED) {
            this.swapRemove(this.dayTimeScheduledSlots, this.slotDayTimeListIndex, slot, dtIdx);
        }
    }

    /**
     * Invokes {@code slotConsumer} for every dormant slot watching {@code (chunkX, sectionY, chunkZ)}.
     * Copies slot IDs into a scratch buffer before invoking callbacks so callbacks may safely
     * call {@link #unlink(int)}.
     */
    public int drainSection(
        final int chunkX,
        final int sectionY,
        final int chunkZ,
        final IntConsumer slotConsumer
    ) {
        final SlotBucket bucket = this.sectionBuckets.get(packSectionKey(chunkX, sectionY, chunkZ));
        return this.dispatchSlotBucketSnapshot(bucket, slotConsumer);
    }

    /**
     * Wakes all sun-sensitive dormant slots residing in chunk column {@code (chunkX, chunkZ)}
     * (used when a sky-column block/roof edit changes light properties above a mob,
     * {@code TICKLESS-03}).
     */
    public int drainSunColumn(final int chunkX, final int chunkZ, final IntConsumer slotConsumer) {
        final SlotBucket bucket = this.sunColumnBuckets.get(CoordinateUtils.getChunkKey(chunkX, chunkZ));
        return this.dispatchSlotBucketSnapshot(bucket, slotConsumer);
    }

    /**
     * Wakes all sun-sensitive dormant slots in the region (sunrise, rain/thunder clear, or
     * {@code dayTime} jump).
     */
    public int drainAllSunSensitive(final IntConsumer slotConsumer) {
        return this.dispatchBucketSnapshot(this.sunSensitiveSlots, slotConsumer);
    }

    /**
     * Wakes all {@code dayTime}-scheduled dormant slots in the region (non-monotonic
     * {@code /time set} or night-sleep time skip).
     */
    public int drainAllDayTimeScheduled(final IntConsumer slotConsumer) {
        return this.dispatchBucketSnapshot(this.dayTimeScheduledSlots, slotConsumer);
    }

    /**
     * Clears all waitqueues and resets reverse-index arrays ({@code S-002}).
     */
    public void clear() {
        for (final SlotBucket bucket : this.sectionBuckets.values()) {
            this.recycleBucket(bucket);
        }
        this.sectionBuckets.clear();
        for (final SlotBucket bucket : this.sunColumnBuckets.values()) {
            this.recycleBucket(bucket);
        }
        this.sunColumnBuckets.clear();
        this.sunSensitiveSlots.clear();
        this.dayTimeScheduledSlots.clear();
        Arrays.fill(this.slotSectionCounts, (byte) 0);
        Arrays.fill(this.slotSectionPos, UNINDEXED);
        Arrays.fill(this.slotSunColumnPos, UNINDEXED);
        Arrays.fill(this.slotSunListIndex, UNINDEXED);
        Arrays.fill(this.slotDayTimeListIndex, UNINDEXED);
    }

    private int dispatchSlotBucketSnapshot(final SlotBucket bucket, final IntConsumer slotConsumer) {
        if (bucket == null || bucket.size == 0) {
            return 0;
        }
        final int n = bucket.size;
        if (n > this.drainScratch.length) {
            this.drainScratch = new int[Math.max(n, this.drainScratch.length << 1)];
        }
        System.arraycopy(bucket.slots, 0, this.drainScratch, 0, n);
        for (int i = 0; i < n; i++) {
            slotConsumer.accept(this.drainScratch[i]);
        }
        return n;
    }

    private int dispatchBucketSnapshot(final IntArrayList bucket, final IntConsumer slotConsumer) {
        if (bucket == null || bucket.isEmpty()) {
            return 0;
        }
        final int n = bucket.size();
        if (n > this.drainScratch.length) {
            this.drainScratch = new int[Math.max(n, this.drainScratch.length << 1)];
        }
        final int[] raw = bucket.elements();
        System.arraycopy(raw, 0, this.drainScratch, 0, n);
        for (int i = 0; i < n; i++) {
            slotConsumer.accept(this.drainScratch[i]);
        }
        return n;
    }

    private int addToBucket(
        final Long2ObjectOpenHashMap<SlotBucket> map,
        final long key,
        final int slot,
        final byte subIdx
    ) {
        SlotBucket bucket = map.get(key);
        if (bucket == null) {
            bucket = this.acquireBucket();
            map.put(key, bucket);
        }
        return bucket.add(slot, subIdx);
    }

    private void removeFromSectionBucketO1(final long key, final int pos) {
        final SlotBucket bucket = this.sectionBuckets.get(key);
        if (bucket == null || pos >= bucket.size) {
            return;
        }
        final int lastIdx = bucket.size - 1;
        if (pos != lastIdx) {
            final int movedSlot = bucket.slots[lastIdx];
            final byte movedSub = bucket.subIndices[lastIdx];
            bucket.slots[pos] = movedSlot;
            bucket.subIndices[pos] = movedSub;
            this.slotSectionPos[movedSlot * MAX_WATCHED_SECTIONS + movedSub] = pos;
        }
        bucket.size = lastIdx;
        if (lastIdx == 0) {
            this.sectionBuckets.remove(key);
            this.recycleBucket(bucket);
        }
    }

    private void removeFromSunColumnBucketO1(final long key, final int pos) {
        final SlotBucket bucket = this.sunColumnBuckets.get(key);
        if (bucket == null || pos >= bucket.size) {
            return;
        }
        final int lastIdx = bucket.size - 1;
        if (pos != lastIdx) {
            final int movedSlot = bucket.slots[lastIdx];
            bucket.slots[pos] = movedSlot;
            this.slotSunColumnPos[movedSlot] = pos;
        }
        bucket.size = lastIdx;
        if (lastIdx == 0) {
            this.sunColumnBuckets.remove(key);
            this.recycleBucket(bucket);
        }
    }

    private void swapRemove(
        final IntArrayList list,
        final int[] indexMap,
        final int slot,
        final int idx
    ) {
        final int lastIdx = list.size() - 1;
        if (idx != lastIdx) {
            final int movedSlot = list.getInt(lastIdx);
            list.set(idx, movedSlot);
            indexMap[movedSlot] = idx;
        }
        list.size(lastIdx);
        indexMap[slot] = UNINDEXED;
    }

    private SlotBucket acquireBucket() {
        final SlotBucket pooled = this.bucketPool.pollFirst();
        if (pooled != null) {
            pooled.clear();
            return pooled;
        }
        return new SlotBucket();
    }

    private void recycleBucket(final SlotBucket bucket) {
        bucket.clear();
        if (this.bucketPool.size() < MAX_POOLED_LISTS) {
            this.bucketPool.addFirst(bucket);
        }
    }

    private void ensureSlotCapacity(final int needed) {
        final int oldCap = this.slotSectionCounts.length;
        if (needed <= oldCap) {
            return;
        }
        int newCap = oldCap;
        while (newCap < needed) {
            newCap <<= 1;
        }
        this.slotSectionKeys = Arrays.copyOf(this.slotSectionKeys, newCap * MAX_WATCHED_SECTIONS);
        this.slotSectionPos = Arrays.copyOf(this.slotSectionPos, newCap * MAX_WATCHED_SECTIONS);
        this.slotSectionCounts = Arrays.copyOf(this.slotSectionCounts, newCap);
        this.slotSunColumnKeys = Arrays.copyOf(this.slotSunColumnKeys, newCap);
        this.slotSunColumnPos = Arrays.copyOf(this.slotSunColumnPos, newCap);
        this.slotSunListIndex = Arrays.copyOf(this.slotSunListIndex, newCap);
        this.slotDayTimeListIndex = Arrays.copyOf(this.slotDayTimeListIndex, newCap);
        Arrays.fill(this.slotSectionPos, oldCap * MAX_WATCHED_SECTIONS, newCap * MAX_WATCHED_SECTIONS, UNINDEXED);
        Arrays.fill(this.slotSunColumnPos, oldCap, newCap, UNINDEXED);
        Arrays.fill(this.slotSunListIndex, oldCap, newCap, UNINDEXED);
        Arrays.fill(this.slotDayTimeListIndex, oldCap, newCap, UNINDEXED);
    }
}
