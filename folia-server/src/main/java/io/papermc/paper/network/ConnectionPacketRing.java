package io.papermc.paper.network;

import io.netty.channel.ChannelFutureListener;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

/**
 * Zero-allocation bounded per-connection MPSC packet ring buffer with strict FIFO overflow
 * fencing, protocol barriers ({@code MC-308621}), atomic {@code extraPackets} batching,
 * {@link Packet#isReady()} head-of-line stalling, and deterministic disconnect resource release
 * ({@code goldleaf-ADR-050} {@code NETVFS-01}, {@code NETVFS-02}, {@code S-002}, {@code S-005}).
 *
 * <p>Layer 1 upstream-candidate class with zero {@code dev.leafcraft.goldleaf} imports.</p>
 *
 * @governedBy goldleaf-ADR-050
 * @governedBy goldleaf-ADR-039
 * @governedBy goldleaf-ADR-045
 * @trace REQ-GL-NET-008
 * @trace REQ-RTP-S-002
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class ConnectionPacketRing extends ConnectionPacketRingPadding.ConsumerPad {

    public static final int DEFAULT_RING_CAPACITY = 256;
    public static final int MIN_RING_CAPACITY = 16;
    public static final int MAX_RING_CAPACITY = 4096;

    public static final byte KIND_PACKET = 1;
    public static final byte KIND_CONSUMER_BARRIER = 2;
    public static final byte KIND_TASK_BARRIER = 3;
    public static final byte KIND_FLUSH_BARRIER = 4;

    public static final int PEEK_EMPTY = 0;
    public static final int PEEK_READY = 1;
    public static final int PEEK_STALLED_NOT_READY = 2;
    public static final int PEEK_PUBLISHING = 3;

    private static final byte KIND_MASK = 0x07;
    private static final byte FLAG_FLUSH = 0x08;

    private static final long OVERFLOW_FENCE_BIT = 1L << 63;
    private static final long SEQ_MASK = Long.MAX_VALUE;
    private static final Object FLUSH_SENTINEL = new Object();
    private static final int OVERFLOW_DRAIN_BATCH_SIZE = 64;

    private static final VarHandle PRODUCER_STATE;
    private static final VarHandle CONSUMER_INDEX;
    private static final VarHandle SEQUENCES_VH = MethodHandles.arrayElementVarHandle(long[].class).withInvokeExactBehavior();
    private static final VarHandle PAYLOADS_VH = MethodHandles.arrayElementVarHandle(Object[].class).withInvokeExactBehavior();

    static {
        try {
            final MethodHandles.Lookup lookup = MethodHandles.lookup();
            PRODUCER_STATE = lookup.findVarHandle(
                ConnectionPacketRingPadding.ProducerFields.class, "producerState", long.class
            ).withInvokeExactBehavior();
            CONSUMER_INDEX = lookup.findVarHandle(
                ConnectionPacketRingPadding.ConsumerFields.class, "consumerIndex", long.class
            ).withInvokeExactBehavior();
        } catch (final ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    /**
     * Zero-allocation single-consumer drain callback invoked on the Netty event loop.
     */
    public interface DrainConsumer {
        void onPacket(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush);

        void onConsumerBarrier(Consumer<Connection> barrier);

        void onTaskBarrier(Runnable task);

        void onFlushBarrier();
    }

    private record OverflowEntry(Object payload, @Nullable ChannelFutureListener listener, byte flags) {
    }

    private final int capacity;
    private final int mask;
    private final Object[] payloads;
    private final @Nullable ChannelFutureListener[] listeners;
    private final byte[] flags;
    private final long[] sequences;

    private final Object overflowLock = new Object();
    private final ArrayDeque<OverflowEntry> overflowQueue = new ArrayDeque<>();
    private final @Nullable OverflowEntry[] overflowDrainBatch = new OverflowEntry[OVERFLOW_DRAIN_BATCH_SIZE];

    public ConnectionPacketRing() {
        this(DEFAULT_RING_CAPACITY);
    }

    public ConnectionPacketRing(final int capacity) {
        if (!isValidCapacity(capacity)) {
            throw new IllegalArgumentException(
                "ConnectionPacketRing capacity must be a power of two in ["
                    + MIN_RING_CAPACITY + ", " + MAX_RING_CAPACITY + "], got " + capacity
            );
        }
        this.capacity = capacity;
        this.mask = capacity - 1;
        this.payloads = new Object[capacity];
        this.listeners = new ChannelFutureListener[capacity];
        this.flags = new byte[capacity];
        this.sequences = new long[capacity];
        for (int i = 0; i < capacity; i++) {
            this.sequences[i] = i;
        }
    }

    private long getProducerStateAcquire() {
        return (long) PRODUCER_STATE.getAcquire((ConnectionPacketRingPadding.ProducerFields) this);
    }

    private boolean casProducerState(final long expected, final long updated) {
        return PRODUCER_STATE.compareAndSet((ConnectionPacketRingPadding.ProducerFields) this, expected, updated);
    }

    private void setProducerStateRelease(final long value) {
        PRODUCER_STATE.setRelease((ConnectionPacketRingPadding.ProducerFields) this, value);
    }

    private long getConsumerIndexAcquire() {
        return (long) CONSUMER_INDEX.getAcquire((ConnectionPacketRingPadding.ConsumerFields) this);
    }

    private void setConsumerIndexRelease(final long value) {
        CONSUMER_INDEX.setRelease((ConnectionPacketRingPadding.ConsumerFields) this, value);
    }

    public static boolean isValidCapacity(final int capacity) {
        return capacity >= MIN_RING_CAPACITY
            && capacity <= MAX_RING_CAPACITY
            && (capacity & (capacity - 1)) == 0;
    }

    public int capacity() {
        return this.capacity;
    }

    public boolean isEmpty() {
        final long c = this.getConsumerIndexAcquire();
        final long pState = this.getProducerStateAcquire();
        if (c < (pState & SEQ_MASK)) {
            return false;
        }
        if ((pState & OVERFLOW_FENCE_BIT) == 0L) {
            return true;
        }
        synchronized (this.overflowLock) {
            final long lockedP = this.getProducerStateAcquire();
            final long lockedC = this.getConsumerIndexAcquire();
            return lockedC >= (lockedP & SEQ_MASK) && this.overflowQueue.isEmpty();
        }
    }

    public int overflowSize() {
        synchronized (this.overflowLock) {
            return this.overflowQueue.size();
        }
    }

    /**
     * Enqueues a single packet with zero steady-state heap allocation.
     *
     * @param packet   packet to enqueue
     * @param listener optional send completion listener
     * @param flush    whether the channel should flush after this packet
     */
    public void enqueuePacket(
        final Packet<?> packet,
        final @Nullable ChannelFutureListener listener,
        final boolean flush
    ) {
        Objects.requireNonNull(packet, "packet");
        this.enqueueSingle(KIND_PACKET, packet, listener, flush);
    }

    /**
     * Atomically enqueues a primary packet plus {@code extraPackets} with zero cross-thread
     * interleaving and without splitting across the ring/overflow boundary ({@code NETVFS-01}).
     *
     * @param primary      primary packet enqueued first
     * @param extraPackets optional extra packets enqueued atomically after {@code primary}
     * @param listener     optional send completion listener attached to the final packet
     * @param flush        whether the channel should flush after the final packet
     */
    public void enqueuePacketBatch(
        final Packet<?> primary,
        final @Nullable List<Packet<?>> extraPackets,
        final @Nullable ChannelFutureListener listener,
        final boolean flush
    ) {
        Objects.requireNonNull(primary, "primary");
        if (extraPackets == null || extraPackets.isEmpty()) {
            this.enqueuePacket(primary, listener, flush);
            return;
        }
        final int extraCount = extraPackets.size();
        final int total = 1 + extraCount;
        for (int i = 0; i < extraCount; i++) {
            Objects.requireNonNull(extraPackets.get(i), "extraPacket");
        }
        if (total <= this.capacity) {
            final int cap = this.capacity;
            for (;;) {
                final long p = this.getProducerStateAcquire();
                if ((p & OVERFLOW_FENCE_BIT) != 0L) {
                    break;
                }
                final long c = this.getConsumerIndexAcquire();
                if ((p - c) + total > cap) {
                    break;
                }
                if (this.casProducerState(p, p + total)) {
                    this.publishSlot(p, primary, null, encodeFlags(KIND_PACKET, false));
                    for (int i = 0; i < extraCount; i++) {
                        final boolean end = (i + 1 == extraCount);
                        this.publishSlot(
                            p + 1L + i,
                            extraPackets.get(i),
                            end ? listener : null,
                            encodeFlags(KIND_PACKET, end && flush)
                        );
                    }
                    return;
                }
                Thread.onSpinWait();
            }
        }
        synchronized (this.overflowLock) {
            this.activateOverflowFenceLocked();
            this.overflowQueue.addLast(new OverflowEntry(primary, null, encodeFlags(KIND_PACKET, false)));
            for (int i = 0; i < extraCount; i++) {
                final boolean end = (i + 1 == extraCount);
                this.overflowQueue.addLast(
                    new OverflowEntry(
                        extraPackets.get(i),
                        end ? listener : null,
                        encodeFlags(KIND_PACKET, end && flush)
                    )
                );
            }
        }
    }

    /**
     * Enqueues a {@link Consumer} protocol barrier in strict FIFO order ({@code MC-308621}).
     *
     * @param barrier connection consumer executed in order on the event loop
     */
    public void enqueueConsumerBarrier(final Consumer<Connection> barrier) {
        Objects.requireNonNull(barrier, "barrier");
        this.enqueueSingle(KIND_CONSUMER_BARRIER, barrier, null, false);
    }

    /**
     * Enqueues an event-loop {@link Runnable} protocol barrier in strict FIFO order ({@code MC-308621}).
     *
     * @param task runnable executed in order on the event loop
     */
    public void enqueueTaskBarrier(final Runnable task) {
        Objects.requireNonNull(task, "task");
        this.enqueueSingle(KIND_TASK_BARRIER, task, null, false);
    }

    /**
     * Enqueues a zero-allocation flush barrier in strict FIFO order.
     */
    public void enqueueFlushBarrier() {
        this.enqueueSingle(KIND_FLUSH_BARRIER, FLUSH_SENTINEL, null, true);
    }

    private void enqueueSingle(
        final byte kind,
        final Object payload,
        final @Nullable ChannelFutureListener listener,
        final boolean flush
    ) {
        final byte entryFlags = encodeFlags(kind, flush);
        final long[] seqs = this.sequences;
        final int mask = this.mask;
        for (;;) {
            final long p = this.getProducerStateAcquire();
            if ((p & OVERFLOW_FENCE_BIT) != 0L) {
                this.enqueueOverflowSingle(payload, listener, entryFlags);
                return;
            }
            final int idx = (int) (p & mask);
            final long slotSeq = (long) SEQUENCES_VH.getAcquire(seqs, idx);
            final long diff = slotSeq - p;
            if (diff == 0L) {
                if (this.casProducerState(p, p + 1L)) {
                    this.publishSlot(p, payload, listener, entryFlags);
                    return;
                }
            } else if (diff < 0L) {
                this.enqueueOverflowSingle(payload, listener, entryFlags);
                return;
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private void publishSlot(
        final long seq,
        final Object payload,
        final @Nullable ChannelFutureListener listener,
        final byte entryFlags
    ) {
        final int idx = (int) (seq & this.mask);
        this.listeners[idx] = listener;
        this.flags[idx] = entryFlags;
        PAYLOADS_VH.setRelease(this.payloads, idx, payload);
        SEQUENCES_VH.setRelease(this.sequences, idx, seq + 1L);
    }

    private void enqueueOverflowSingle(
        final Object payload,
        final @Nullable ChannelFutureListener listener,
        final byte entryFlags
    ) {
        synchronized (this.overflowLock) {
            this.activateOverflowFenceLocked();
            this.overflowQueue.addLast(new OverflowEntry(payload, listener, entryFlags));
        }
    }

    private void activateOverflowFenceLocked() {
        for (;;) {
            final long p = this.getProducerStateAcquire();
            if ((p & OVERFLOW_FENCE_BIT) != 0L) {
                return;
            }
            if (this.casProducerState(p, p | OVERFLOW_FENCE_BIT)) {
                return;
            }
            Thread.onSpinWait();
        }
    }

    /**
     * Peeks head readiness without advancing {@code consumerIndex}.
     *
     * @return one of {@link #PEEK_EMPTY}, {@link #PEEK_READY}, {@link #PEEK_STALLED_NOT_READY}, or {@link #PEEK_PUBLISHING}
     */
    public int peekState() {
        final long c = this.getConsumerIndexAcquire();
        final long pState = this.getProducerStateAcquire();
        final long p = pState & SEQ_MASK;
        if (c < p) {
            final int idx = (int) (c & this.mask);
            final long slotSeq = (long) SEQUENCES_VH.getAcquire(this.sequences, idx);
            if (slotSeq != c + 1L) {
                return PEEK_PUBLISHING;
            }
            final Object payload = PAYLOADS_VH.getAcquire(this.payloads, idx);
            final byte entryFlags = this.flags[idx];
            if ((entryFlags & KIND_MASK) == KIND_PACKET) {
                return payload != null && ((Packet<?>) payload).isReady()
                    ? PEEK_READY
                    : PEEK_STALLED_NOT_READY;
            }
            return PEEK_READY;
        }
        if ((pState & OVERFLOW_FENCE_BIT) == 0L) {
            return PEEK_EMPTY;
        }
        synchronized (this.overflowLock) {
            final long lockedP = this.getProducerStateAcquire();
            if (c < (lockedP & SEQ_MASK)) {
                return PEEK_PUBLISHING;
            }
            final OverflowEntry head = this.overflowQueue.peekFirst();
            if (head == null) {
                return PEEK_EMPTY;
            }
            if ((head.flags & KIND_MASK) == KIND_PACKET) {
                return ((Packet<?>) head.payload).isReady()
                    ? PEEK_READY
                    : PEEK_STALLED_NOT_READY;
            }
            return PEEK_READY;
        }
    }

    /**
     * Returns {@code true} if the current head slot is a published, ready {@link #KIND_PACKET}
     * (used to coalesce consecutive {@code channel.flush()} calls during a single event-loop burst).
     *
     * @return {@code true} if the head slot is a ready packet
     */
    public boolean hasNextReadyPacket() {
        final long c = this.consumerIndex;
        final long pState = this.getProducerStateAcquire();
        final long p = pState & SEQ_MASK;
        if (c < p) {
            final int idx = (int) (c & this.mask);
            if ((long) SEQUENCES_VH.getAcquire(this.sequences, idx) != c + 1L) {
                return false;
            }
            if ((this.flags[idx] & KIND_MASK) != KIND_PACKET) {
                return false;
            }
            final Object payload = PAYLOADS_VH.getAcquire(this.payloads, idx);
            return payload != null && ((Packet<?>) payload).isReady();
        }
        return false;
    }

    /**
     * Single-consumer drain loop: peeks head before advancing {@code consumerIndex}, stalls
     * immediately on {@code !packet.isReady()}, nulls slot references before releasing slots, and
     * drains overflow in strict FIFO before clearing {@code OVERFLOW_FENCE_BIT}.
     *
     * <p>Caller must enforce single-consumer mutual exclusion (e.g., {@code Connection#flushingQueue}).</p>
     *
     * @param consumer single-consumer drain callback
     * @return number of entries drained in this pass
     */
    public int drainReady(final DrainConsumer consumer) {
        return this.drainReady(consumer, Integer.MAX_VALUE);
    }

    /**
     * Drains up to {@code maxItems} ready packets and barriers in strict FIFO order on the Netty
     * event loop, stopping early at the first {@link Packet#isReady() non-ready} packet or once
     * {@code maxItems} entries have been dispatched so sibling channels sharing the event loop
     * never starve ({@code goldleaf-ADR-050}, {@code S-004}, {@code S-005}).
     *
     * @param consumer single-consumer drain callback
     * @param maxItems positive maximum entries to drain in this turn
     * @return number of entries drained in this pass
     * @throws IllegalArgumentException if {@code maxItems < 1}
     */
    public int drainReady(final DrainConsumer consumer, final int maxItems) {
        Objects.requireNonNull(consumer, "consumer");
        if (maxItems < 1) {
            throw new IllegalArgumentException("maxItems must be >= 1, got " + maxItems);
        }
        final long[] seqs = this.sequences;
        final Object[] payloadsArr = this.payloads;
        final ChannelFutureListener[] listenersArr = this.listeners;
        final byte[] flagsArr = this.flags;
        final int mask = this.mask;
        final int cap = this.capacity;
        int drained = 0;

        for (;;) {
            if (drained >= maxItems) {
                return drained;
            }
            long c = this.consumerIndex;
            final long pState = this.getProducerStateAcquire();
            final long p = pState & SEQ_MASK;
            if (c < p) {
                final int idx = (int) (c & mask);
                awaitSlotPublished(seqs, idx, c + 1L);
                final Object payload = PAYLOADS_VH.getAcquire(payloadsArr, idx);
                final byte entryFlags = flagsArr[idx];
                final byte kind = (byte) (entryFlags & KIND_MASK);
                if (kind == KIND_PACKET && !((Packet<?>) payload).isReady()) {
                    return drained;
                }
                final ChannelFutureListener listener = listenersArr[idx];
                listenersArr[idx] = null;
                flagsArr[idx] = 0;
                PAYLOADS_VH.setRelease(payloadsArr, idx, (Object) null);
                SEQUENCES_VH.setRelease(seqs, idx, c + cap);
                this.setConsumerIndexRelease(c + 1L);
                drained++;
                dispatchEntry(consumer, kind, payload, listener, (entryFlags & FLAG_FLUSH) != 0);
                continue;
            }
            if ((pState & OVERFLOW_FENCE_BIT) == 0L) {
                return drained;
            }
            int batchCount = 0;
            boolean stalled = false;
            boolean clearedFence = false;
            boolean preFenceRingRemaining = false;
            final int batchCap = Math.min(OVERFLOW_DRAIN_BATCH_SIZE, maxItems - drained);
            synchronized (this.overflowLock) {
                final long lockedP = this.getProducerStateAcquire();
                if (c < (lockedP & SEQ_MASK)) {
                    preFenceRingRemaining = true;
                } else {
                    while (batchCount < batchCap) {
                        final OverflowEntry head = this.overflowQueue.peekFirst();
                        if (head == null) {
                            this.setProducerStateRelease(c);
                            clearedFence = true;
                            break;
                        }
                        if ((head.flags & KIND_MASK) == KIND_PACKET && !((Packet<?>) head.payload).isReady()) {
                            stalled = true;
                            break;
                        }
                        this.overflowDrainBatch[batchCount++] = this.overflowQueue.pollFirst();
                    }
                }
            }
            if (batchCount > 0) {
                try {
                    for (int i = 0; i < batchCount; i++) {
                        final OverflowEntry entry = this.overflowDrainBatch[i];
                        this.overflowDrainBatch[i] = null;
                        if (entry != null) {
                            drained++;
                            final byte kind = (byte) (entry.flags & KIND_MASK);
                            dispatchEntry(
                                consumer,
                                kind,
                                entry.payload,
                                entry.listener,
                                (entry.flags & FLAG_FLUSH) != 0
                            );
                        }
                    }
                } finally {
                    for (int i = 0; i < batchCount; i++) {
                        this.overflowDrainBatch[i] = null;
                    }
                }
            }
            if (stalled) {
                return drained;
            }
            if (preFenceRingRemaining || clearedFence) {
                continue;
            }
        }
    }

    /**
     * Deterministically purges all unconsumed ring and overflow entries on disconnect, nulling
     * every slot reference and invoking {@code droppedPacketHandler} for every dropped
     * {@link Packet} without executing queued listeners or barriers ({@code NETVFS-02}, {@code S-002}).
     *
     * <p>Caller must hold single-consumer mutual exclusion ({@code Connection#flushingQueue}).</p>
     *
     * @param droppedPacketHandler callback invoked once for each dropped packet
     * @return number of dropped packets passed to {@code droppedPacketHandler}
     */
    public int clearAll(final Consumer<Packet<?>> droppedPacketHandler) {
        Objects.requireNonNull(droppedPacketHandler, "droppedPacketHandler");
        final long[] seqs = this.sequences;
        final Object[] payloadsArr = this.payloads;
        final ChannelFutureListener[] listenersArr = this.listeners;
        final byte[] flagsArr = this.flags;
        final int mask = this.mask;
        final int cap = this.capacity;
        List<Packet<?>> dropped = null;

        for (;;) {
            long c = this.consumerIndex;
            final long pState = this.getProducerStateAcquire();
            final long p = pState & SEQ_MASK;
            while (c < p) {
                final int idx = (int) (c & mask);
                awaitSlotPublished(seqs, idx, c + 1L);
                final Object payload = PAYLOADS_VH.getAcquire(payloadsArr, idx);
                final byte entryFlags = flagsArr[idx];
                listenersArr[idx] = null;
                flagsArr[idx] = 0;
                PAYLOADS_VH.setRelease(payloadsArr, idx, (Object) null);
                SEQUENCES_VH.setRelease(seqs, idx, c + cap);
                c++;
                this.setConsumerIndexRelease(c);
                if ((entryFlags & KIND_MASK) == KIND_PACKET && payload instanceof Packet<?> packet) {
                    if (dropped == null) {
                        dropped = new ArrayList<>();
                    }
                    dropped.add(packet);
                }
            }
            if ((pState & OVERFLOW_FENCE_BIT) == 0L) {
                // Re-check once in case a concurrent producer claimed a slot during the loop
                final long verifyP = this.getProducerStateAcquire();
                if (c >= (verifyP & SEQ_MASK) && (verifyP & OVERFLOW_FENCE_BIT) == 0L) {
                    break;
                }
                continue;
            }
            boolean preFenceRingRemaining = false;
            synchronized (this.overflowLock) {
                final long lockedP = this.getProducerStateAcquire();
                if (c < (lockedP & SEQ_MASK)) {
                    preFenceRingRemaining = true;
                } else {
                    OverflowEntry entry;
                    while ((entry = this.overflowQueue.pollFirst()) != null) {
                        if ((entry.flags & KIND_MASK) == KIND_PACKET && entry.payload instanceof Packet<?> packet) {
                            if (dropped == null) {
                                dropped = new ArrayList<>();
                            }
                            dropped.add(packet);
                        }
                    }
                    this.setProducerStateRelease(c);
                }
            }
            if (!preFenceRingRemaining) {
                break;
            }
        }

        if (dropped == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0, len = dropped.size(); i < len; i++) {
            droppedPacketHandler.accept(dropped.get(i));
            count++;
        }
        return count;
    }

    private static void awaitSlotPublished(final long[] seqs, final int idx, final long expectedSeq) {
        long slotSeq = (long) SEQUENCES_VH.getAcquire(seqs, idx);
        int spins = 0;
        while (slotSeq != expectedSeq) {
            if (++spins < 64) {
                Thread.onSpinWait();
            } else {
                Thread.yield();
            }
            slotSeq = (long) SEQUENCES_VH.getAcquire(seqs, idx);
        }
    }

    @SuppressWarnings("unchecked")
    private static void dispatchEntry(
        final DrainConsumer consumer,
        final byte kind,
        final Object payload,
        final @Nullable ChannelFutureListener listener,
        final boolean flush
    ) {
        switch (kind) {
            case KIND_PACKET -> consumer.onPacket((Packet<?>) payload, listener, flush);
            case KIND_CONSUMER_BARRIER -> consumer.onConsumerBarrier((Consumer<Connection>) payload);
            case KIND_TASK_BARRIER -> consumer.onTaskBarrier((Runnable) payload);
            case KIND_FLUSH_BARRIER -> consumer.onFlushBarrier();
            default -> throw new IllegalStateException("Unknown ConnectionPacketRing entry kind: " + kind);
        }
    }

    private static byte encodeFlags(final byte kind, final boolean flush) {
        return flush ? (byte) (kind | FLAG_FLUSH) : kind;
    }
}
