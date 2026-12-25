package dev.leafcraft.goldleaf.compute;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Arrays;
import java.util.function.IntConsumer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * Per-region zero-allocation primitive intrusive Hashed Hierarchical Timer Wheel
 * (Varghese &amp; Lauck, <em>SOSP '87</em>) for dormant entity wakeup deadlines
 * ({@code goldleaf-ADR-049}, {@code TICKLESS-02}).
 *
 * <p>Uses a {@code 256}-slot Level-0 wheel ({@code 1}-tick granularity, covering {@code 1..255}
 * ticks) cascaded from a {@code 64}-slot Level-1 wheel ({@code 256}-tick granularity, covering
 * {@code 256..16,383} ticks). All list links live in parallel primitive arrays indexed by dense
 * slot IDs, yielding {@code O(1)} amortized insert, unlink, and per-tick advancement with zero
 * per-tick heap allocation. Strictly owned by a single Folia region {@code TickThread}
 * ({@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-049, ADR-115
 * @trace TICKLESS-02, S-001, S-002, F-001
 */
public final class HashedEntityTimerWheel {

    public static final int L0_SIZE = 256;
    public static final int L0_MASK = L0_SIZE - 1;
    public static final int L1_SHIFT = 8;
    public static final int L1_SIZE = 64;
    public static final int L1_MASK = L1_SIZE - 1;
    public static final int MAX_DELAY_TICKS = (L0_SIZE * L1_SIZE) - 1; // 16,383 ticks
    private static final int UNLINKED = -1;
    private static final int INITIAL_CAPACITY = 64;

    private final int[] l0Heads = new int[L0_SIZE];
    private final int[] l1Heads = new int[L1_SIZE];

    private int[] prev = new int[INITIAL_CAPACITY];
    private int[] next = new int[INITIAL_CAPACITY];
    private int[] bucket = new int[INITIAL_CAPACITY]; // 0..255 = L0, 256..319 = L1, -1 = free/unlinked
    private long[] deadlines = new long[INITIAL_CAPACITY];
    private long[] sleepStartTicks = new long[INITIAL_CAPACITY];
    private int[] entityIds = new int[INITIAL_CAPACITY];
    private @Nullable Entity[] entities = new Entity[INITIAL_CAPACITY];

    private int[] freeSlots = new int[INITIAL_CAPACITY];
    private int freeTop = 0;
    private int highWater = 0;
    private int activeCount = 0;

    private final Int2IntOpenHashMap entityIdToSlot;
    private int[] expireScratch = new int[32];

    private long currentTick;
    private boolean initialized;

    public HashedEntityTimerWheel() {
        Arrays.fill(this.l0Heads, UNLINKED);
        Arrays.fill(this.l1Heads, UNLINKED);
        Arrays.fill(this.prev, UNLINKED);
        Arrays.fill(this.next, UNLINKED);
        Arrays.fill(this.bucket, UNLINKED);
        this.entityIdToSlot = new Int2IntOpenHashMap(INITIAL_CAPACITY, 0.75F);
        this.entityIdToSlot.defaultReturnValue(UNLINKED);
    }

    public int size() {
        return this.activeCount;
    }

    public boolean isEmpty() {
        return this.activeCount == 0;
    }

    public long currentTick() {
        return this.currentTick;
    }

    public int capacity() {
        return this.entities.length;
    }

    public int slotOf(final int entityId) {
        return this.entityIdToSlot.get(entityId);
    }

    public boolean containsEntityId(final int entityId) {
        return this.entityIdToSlot.get(entityId) != UNLINKED;
    }

    public @Nullable Entity entityAt(final int slot) {
        return slot >= 0 && slot < this.highWater ? this.entities[slot] : null;
    }

    public long sleepStartTickAt(final int slot) {
        return this.sleepStartTicks[slot];
    }

    public long deadlineAt(final int slot) {
        return this.deadlines[slot];
    }

    public int entityIdAt(final int slot) {
        return this.entityIds[slot];
    }

    /**
     * Synchronizes the wheel clock on first tick if idle.
     */
    public void syncClockIfEmpty(final long gameTime) {
        if (!this.initialized || this.activeCount == 0) {
            this.currentTick = gameTime;
            this.initialized = true;
        }
    }

    /**
     * Inserts or reschedules {@code entity} to wake at {@code deadlineTick}.
     *
     * @return dense primitive slot ID assigned to {@code entity}
     */
    public int schedule(final Entity entity, final long sleepStartTick, final long deadlineTick) {
        if (!this.initialized) {
            this.currentTick = sleepStartTick;
            this.initialized = true;
        }
        final int entityId = entity.getId();
        int slot = this.entityIdToSlot.get(entityId);
        if (slot != UNLINKED) {
            this.detachFromBucket(slot);
        } else {
            slot = this.allocateSlot();
            this.entityIdToSlot.put(entityId, slot);
            this.activeCount++;
        }

        final long clampedDeadline = this.clampDeadline(deadlineTick);
        this.entities[slot] = entity;
        this.entityIds[slot] = entityId;
        this.sleepStartTicks[slot] = sleepStartTick;
        this.deadlines[slot] = clampedDeadline;
        this.linkIntoWheel(slot, clampedDeadline);
        return slot;
    }

    /**
     * Unlinks and frees {@code slot} in {@code O(1)} time, clearing its entity reference
     * ({@code S-002}).
     *
     * @return the removed {@link Entity}, or {@code null} if {@code slot} was already unlinked
     */
    public @Nullable Entity unlinkSlot(final int slot) {
        if (slot < 0 || slot >= this.highWater) {
            return null;
        }
        final Entity entity = this.entities[slot];
        if (entity == null) {
            return null;
        }
        this.detachFromBucket(slot);
        final int eid = this.entityIds[slot];
        this.entityIdToSlot.remove(eid);
        this.entities[slot] = null;
        this.entityIds[slot] = 0;
        this.deadlines[slot] = 0L;
        this.sleepStartTicks[slot] = 0L;
        this.activeCount--;
        this.releaseSlot(slot);
        return entity;
    }

    /**
     * Unlinks {@code entityId} in {@code O(1)} time if present.
     */
    public @Nullable Entity unlinkEntityId(final int entityId) {
        final int slot = this.entityIdToSlot.get(entityId);
        return slot == UNLINKED ? null : this.unlinkSlot(slot);
    }

    /**
     * Advances the wheel clock to {@code targetTick} and invokes {@code expiredSlotConsumer}
     * once for every slot whose deadline {@code <= targetTick}. Each expired slot is still
     * readable via {@link #entityAt(int)} / {@link #sleepStartTickAt(int)} during the callback
     * and must be unlinked by the caller (or will be unlinked immediately afterward if untouched).
     *
     * @return number of expired slots dispatched
     */
    public int advanceTo(final long targetTick, final IntConsumer expiredSlotConsumer) {
        if (!this.initialized) {
            this.currentTick = targetTick;
            this.initialized = true;
            return 0;
        }
        if (this.activeCount == 0) {
            this.currentTick = targetTick;
            return 0;
        }
        if (targetTick <= this.currentTick) {
            return 0;
        }
        final long delta = targetTick - this.currentTick;
        if (delta > MAX_DELAY_TICKS) {
            // Large non-monotonic clock jump: expire all due slots in one bounded pass.
            this.currentTick = targetTick;
            return this.collectAndDispatchAllDue(targetTick, expiredSlotConsumer);
        }

        int totalExpired = 0;
        while (this.currentTick < targetTick && this.activeCount > 0) {
            this.currentTick++;
            final int l0Idx = (int) (this.currentTick & L0_MASK);
            if (l0Idx == 0) {
                final int l1Idx = (int) ((this.currentTick >>> L1_SHIFT) & L1_MASK);
                this.cascadeL1Bucket(l1Idx);
            }
            totalExpired += this.drainL0Bucket(l0Idx, expiredSlotConsumer);
        }
        this.currentTick = targetTick;
        return totalExpired;
    }

    /**
     * Collects all currently active slot IDs into {@code slotConsumer} without mutating during
     * traversal (used on region {@code merge}/{@code split}, {@code DSN-2}).
     */
    public int collectAllActiveSlots(final IntConsumer slotConsumer) {
        if (this.activeCount == 0) {
            return 0;
        }
        int count = 0;
        for (int slot = 0; slot < this.highWater; slot++) {
            if (this.entities[slot] != null) {
                if (count >= this.expireScratch.length) {
                    this.expireScratch = Arrays.copyOf(this.expireScratch, this.expireScratch.length << 1);
                }
                this.expireScratch[count++] = slot;
            }
        }
        for (int i = 0; i < count; i++) {
            slotConsumer.accept(this.expireScratch[i]);
        }
        return count;
    }

    /**
     * Clears all scheduled slots and releases all entity references ({@code S-002}).
     */
    public void clear() {
        if (this.highWater > 0) {
            Arrays.fill(this.entities, 0, this.highWater, null);
            Arrays.fill(this.prev, 0, this.highWater, UNLINKED);
            Arrays.fill(this.next, 0, this.highWater, UNLINKED);
            Arrays.fill(this.bucket, 0, this.highWater, UNLINKED);
        }
        Arrays.fill(this.l0Heads, UNLINKED);
        Arrays.fill(this.l1Heads, UNLINKED);
        this.entityIdToSlot.clear();
        this.freeTop = 0;
        this.highWater = 0;
        this.activeCount = 0;
        this.currentTick = 0L;
        this.initialized = false;
    }

    private long clampDeadline(final long deadlineTick) {
        final long minTick = this.currentTick + 1L;
        if (deadlineTick <= minTick) {
            return minTick;
        }
        final long maxTick = this.currentTick + MAX_DELAY_TICKS;
        return Math.min(deadlineTick, maxTick);
    }

    private void linkIntoWheel(final int slot, final long deadlineTick) {
        final long delta = deadlineTick - this.currentTick;
        if (delta < L0_SIZE) {
            final int l0Idx = (int) (deadlineTick & L0_MASK);
            this.linkIntoL0(slot, l0Idx);
        } else {
            final int l1Idx = (int) ((deadlineTick >>> L1_SHIFT) & L1_MASK);
            this.linkIntoL1(slot, l1Idx);
        }
    }

    private void linkIntoL0(final int slot, final int l0Idx) {
        final int oldHead = this.l0Heads[l0Idx];
        this.prev[slot] = UNLINKED;
        this.next[slot] = oldHead;
        if (oldHead != UNLINKED) {
            this.prev[oldHead] = slot;
        }
        this.l0Heads[l0Idx] = slot;
        this.bucket[slot] = l0Idx;
    }

    private void linkIntoL1(final int slot, final int l1Idx) {
        final int oldHead = this.l1Heads[l1Idx];
        this.prev[slot] = UNLINKED;
        this.next[slot] = oldHead;
        if (oldHead != UNLINKED) {
            this.prev[oldHead] = slot;
        }
        this.l1Heads[l1Idx] = slot;
        this.bucket[slot] = L0_SIZE + l1Idx;
    }

    private void detachFromBucket(final int slot) {
        final int b = this.bucket[slot];
        if (b == UNLINKED) {
            return;
        }
        final int p = this.prev[slot];
        final int n = this.next[slot];
        if (p != UNLINKED) {
            this.next[p] = n;
        } else if (b < L0_SIZE) {
            this.l0Heads[b] = n;
        } else {
            this.l1Heads[b - L0_SIZE] = n;
        }
        if (n != UNLINKED) {
            this.prev[n] = p;
        }
        this.prev[slot] = UNLINKED;
        this.next[slot] = UNLINKED;
        this.bucket[slot] = UNLINKED;
    }

    private void cascadeL1Bucket(final int l1Idx) {
        int slot = this.l1Heads[l1Idx];
        if (slot == UNLINKED) {
            return;
        }
        this.l1Heads[l1Idx] = UNLINKED;
        while (slot != UNLINKED) {
            final int nextSlot = this.next[slot];
            this.prev[slot] = UNLINKED;
            this.next[slot] = UNLINKED;
            this.bucket[slot] = UNLINKED;
            final long deadline = this.deadlines[slot];
            final int l0Idx = deadline <= this.currentTick
                ? (int) (this.currentTick & L0_MASK)
                : (int) (deadline & L0_MASK);
            this.linkIntoL0(slot, l0Idx);
            slot = nextSlot;
        }
    }

    private int drainL0Bucket(final int l0Idx, final IntConsumer expiredSlotConsumer) {
        int slot = this.l0Heads[l0Idx];
        if (slot == UNLINKED) {
            return 0;
        }
        int count = 0;
        while (slot != UNLINKED) {
            final int nextSlot = this.next[slot];
            if (count >= this.expireScratch.length) {
                this.expireScratch = Arrays.copyOf(this.expireScratch, this.expireScratch.length << 1);
            }
            this.expireScratch[count++] = slot;
            slot = nextSlot;
        }
        int dispatched = 0;
        for (int i = 0; i < count; i++) {
            final int s = this.expireScratch[i];
            if (this.entities[s] != null) {
                expiredSlotConsumer.accept(s);
                dispatched++;
            }
        }
        return dispatched;
    }

    private int collectAndDispatchAllDue(final long targetTick, final IntConsumer expiredSlotConsumer) {
        int count = 0;
        for (int slot = 0; slot < this.highWater; slot++) {
            if (this.entities[slot] != null && this.deadlines[slot] <= targetTick) {
                if (count >= this.expireScratch.length) {
                    this.expireScratch = Arrays.copyOf(this.expireScratch, this.expireScratch.length << 1);
                }
                this.expireScratch[count++] = slot;
            }
        }
        int dispatched = 0;
        for (int i = 0; i < count; i++) {
            final int s = this.expireScratch[i];
            if (this.entities[s] != null) {
                expiredSlotConsumer.accept(s);
                dispatched++;
            }
        }
        return dispatched;
    }

    private int allocateSlot() {
        if (this.freeTop > 0) {
            return this.freeSlots[--this.freeTop];
        }
        final int slot = this.highWater;
        if (slot >= this.entities.length) {
            this.grow(this.entities.length << 1);
        }
        this.highWater = slot + 1;
        return slot;
    }

    private void releaseSlot(final int slot) {
        if (this.freeTop >= this.freeSlots.length) {
            this.freeSlots = Arrays.copyOf(this.freeSlots, this.freeSlots.length << 1);
        }
        this.freeSlots[this.freeTop++] = slot;
    }

    private void grow(final int newCap) {
        final int oldCap = this.entities.length;
        this.prev = Arrays.copyOf(this.prev, newCap);
        this.next = Arrays.copyOf(this.next, newCap);
        this.bucket = Arrays.copyOf(this.bucket, newCap);
        Arrays.fill(this.prev, oldCap, newCap, UNLINKED);
        Arrays.fill(this.next, oldCap, newCap, UNLINKED);
        Arrays.fill(this.bucket, oldCap, newCap, UNLINKED);
        this.deadlines = Arrays.copyOf(this.deadlines, newCap);
        this.sleepStartTicks = Arrays.copyOf(this.sleepStartTicks, newCap);
        this.entityIds = Arrays.copyOf(this.entityIds, newCap);
        this.entities = Arrays.copyOf(this.entities, newCap);
    }
}
