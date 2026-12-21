package dev.leafcraft.goldleaf.telemetry;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Zero-allocation Netty inbound decode timing and outbound transaction watermark tracker
 * ({@code goldleaf-ADR-056} {@code KTELEM-02}, {@code KTELEM-04}, {@code REQ-GL-OPS-010}).
 *
 * <p>Each tracked player owns one pre-allocated {@link NettyTimingSlot} updated in place on the
 * Netty event loop with {@code 0} per-packet heap allocations, recording monotonic
 * {@code arrivalNanoTime}, acknowledged transaction sequence, smoothed RTT/EWMA jitter, and
 * outbound {@code TransactionWatermark16B} watermarks ({@code S-002}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-056
 * @governedBy goldleaf-ADR-050
 * @governedBy ADR-115
 * @trace REQ-GL-OPS-010
 * @trace S-002
 * @trace S-005
 */
public final class NettyKinematicTimingHook implements AutoCloseable {

    /** Mutable pre-allocated per-player Netty timing state (0 per-packet heap allocations). */
    public static final class NettyTimingSlot {
        private volatile long lastArrivalNanoTime;
        private volatile int lastAckedTransactionSeq;
        private volatile int rttMicros;
        private final AtomicInteger rttJitterMicros = new AtomicInteger();
        private final AtomicInteger nextOutboundTransactionSeq = new AtomicInteger(1);

        public long lastArrivalNanoTime() {
            return this.lastArrivalNanoTime;
        }

        public int lastAckedTransactionSeq() {
            return this.lastAckedTransactionSeq;
        }

        public int rttMicros() {
            return this.rttMicros;
        }

        public int rttJitterMicros() {
            return this.rttJitterMicros.get();
        }

        public int allocateOutboundTransactionSeq() {
            return this.nextOutboundTransactionSeq.getAndIncrement();
        }

        void recordInbound(
            final long arrivalNanoTime,
            final int ackedTransactionSeq,
            final int observedRttMicros,
            final int observedJitterMicros
        ) {
            this.lastArrivalNanoTime = arrivalNanoTime;
            if (ackedTransactionSeq != 0) {
                this.lastAckedTransactionSeq = ackedTransactionSeq;
            }
            if (observedRttMicros >= 0) {
                final int prevRtt = this.rttMicros;
                this.rttMicros = observedRttMicros;
                if (observedJitterMicros >= 0) {
                    this.rttJitterMicros.set(observedJitterMicros);
                } else if (prevRtt > 0) {
                    final int diff = Math.abs(observedRttMicros - prevRtt);
                    this.rttJitterMicros.updateAndGet(prev -> (prev * 7 + diff) >>> 3);
                }
            }
        }
    }

    private final ConcurrentHashMap<UUID, NettyTimingSlot> slots = new ConcurrentHashMap<>();

    /** Pre-allocates a {@link NettyTimingSlot} on player enrollment. */
    public NettyTimingSlot attachPlayer(final UUID playerUuid) {
        Objects.requireNonNull(playerUuid, "playerUuid");
        return this.slots.computeIfAbsent(playerUuid, ignored -> new NettyTimingSlot());
    }

    /** Removes and releases the player's slot on disconnect ({@code S-002}). */
    public void detachPlayer(final UUID playerUuid) {
        if (playerUuid != null) {
            this.slots.remove(playerUuid);
        }
    }

    public @Nullable NettyTimingSlot slotFor(final UUID playerUuid) {
        return playerUuid == null ? null : this.slots.get(playerUuid);
    }

    public int trackedPlayerCount() {
        return this.slots.size();
    }

    /** Records inbound packet arrival timing on the Netty event loop with {@code 0} allocations. */
    public void onInboundPacketArrival(
        final UUID playerUuid,
        final long arrivalNanoTime,
        final int ackedTransactionSeq,
        final int rttMicros,
        final int rttJitterMicros
    ) {
        final NettyTimingSlot slot = this.slots.get(playerUuid);
        if (slot != null) {
            slot.recordInbound(arrivalNanoTime, ackedTransactionSeq, rttMicros, rttJitterMicros);
        }
    }

    /**
     * Records an outbound {@code transactionSeq -> regionMutationSeq} watermark into {@code service}
     * at Netty flush time ({@code KTELEM-04}).
     */
    public void onOutboundTransactionSent(
        final GoldLeafKinematicTelemetryService service,
        final UUID playerUuid,
        final int outboundTransactionSeq,
        final int pendingBlockInteractionSeq,
        final long regionMutationSeqAtSend,
        final int watermarkFlags
    ) {
        final int actorSlot = service.actorSlotFor(playerUuid);
        if (actorSlot <= 0) {
            return;
        }
        service.recordOutboundTransactionWatermark(
            actorSlot,
            outboundTransactionSeq,
            pendingBlockInteractionSeq,
            regionMutationSeqAtSend,
            watermarkFlags
        );
    }

    @Override
    public void close() {
        this.slots.clear();
    }
}
