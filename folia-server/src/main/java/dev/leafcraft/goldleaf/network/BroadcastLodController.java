package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * Auto pressure-gated 3-ring cosmetic broadcast Level-of-Detail (LOD) controller for
 * {@link SharedBroadcastPacketEncoder} ({@code goldleaf-ADR-036}, {@code goldleaf-ADR-051}).
 *
 * <p>Remains in {@link Mode#NORMAL} with zero overhead during standard gameplay. When viewer
 * density or region EWMA MSPT crosses the enter threshold, transitions with hysteresis into
 * {@link Mode#CROWD_LOD} and decimates strictly cosmetic movement/look/velocity packets by
 * horizontal distance while pinning close-range ({@code 0–24b}), combat-active, and vehicle
 * interactions at full {@code 20 Hz} and always bypassing critical state packets (spawn/destroy,
 * teleport, position sync, metadata, equipment, damage, animations; {@code S-001}).</p>
 *
 * <p>Strictly confined to the owning Folia region {@code TickThread} ({@code F-001}). Holds no
 * entity or connection references ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-036, goldleaf-ADR-051, goldleaf-ADR-009, ADR-115
 * @trace S-001, S-002, S-004, F-001
 */
public final class BroadcastLodController {

    public enum Mode {
        NORMAL,
        CROWD_LOD
    }

    public static final byte PACKET_CRITICAL = 0;
    public static final byte PACKET_COSMETIC_POS = 1;
    public static final byte PACKET_COSMETIC_STATELESS = 2;

    public static final int RING_1 = 1;
    public static final int RING_2 = 2;
    public static final int RING_3 = 3;

    private static final int COMBAT_PIN_WINDOW_TICKS = 100;
    private static final int MSPT_ENTER_DEBOUNCE_TICKS = 40; // 2 s sustained overload before MSPT-only LOD entry
    private static final int RING2_MODERATE_STRIDE = 2;     // 10 Hz stateless
    private static final int RING2_SEVERE_STRIDE = 4;       // 5 Hz stateless
    private static final int RING2_POS_MODERATE_STRIDE = 4; // 5 Hz (41B sync / 4 = 10.2B < 13B delta)
    private static final int RING2_POS_SEVERE_STRIDE = 6;   // 3.3 Hz (41B sync / 6 = 6.8B, -48% wire)
    private static final int RING2_POS_UPLINK_STRIDE = 8;   // 2.5 Hz under >=90% WAN pressure (5.1B, -61%)
    private static final int RING3_STRIDE = 10;             // 2 Hz
    private static final long BANDWIDTH_SAMPLE_INTERVAL_NANOS = 250_000_000L;

    private Mode mode = Mode.NORMAL;
    private boolean severeLoad;
    private boolean uplinkSevereActive;
    private boolean enabled = true;
    private int enterViewers = 128;
    private int exitViewers = 96;
    private double enterMspt = 30.0D;
    private double exitMspt = 22.0D;
    private double ring1RadiusSq = 24.0D * 24.0D;
    private double ring2RadiusSq = 64.0D * 64.0D;
    private double combatPinRadiusSq = 24.0D * 24.0D;
    private int uplinkBudgetMbps;

    private int peakViewersInTick;
    private double lastEwmaMspt;
    private int msptOverloadTicks;
    private long lastBandwidthSampleNanos;
    private long lastBandwidthSampleBytes;
    private double recentBroadcastMbps;

    /**
     * Classifies a broadcast-eligible packet as critical (never decimated), cosmetic relative
     * position (uses drift-free position sync on Ring 2/3 stride ticks), or cosmetic stateless.
     */
    public static byte classifyPacket(final Packet<?> packet) {
        if (packet instanceof ClientboundMoveEntityPacket move) {
            return move.hasPosition() ? PACKET_COSMETIC_POS : PACKET_COSMETIC_STATELESS;
        }
        if (packet instanceof ClientboundRotateHeadPacket
            || packet instanceof ClientboundSetEntityMotionPacket) {
            return PACKET_COSMETIC_STATELESS;
        }
        return PACKET_CRITICAL;
    }

    /**
     * Load-aware packet classification: under {@link #isSevereLoad()}, pure-visual arm-swing and
     * animation packets beyond Ring 1 ({@code >24b}) are classified as stateless cosmetic so close
     * interactions remain lossless {@code 20 Hz} while distant crowd swings decimate cleanly.
     */
    public byte classifyPacketForCurrentLoad(final Packet<?> packet) {
        if (this.severeLoad
            && (packet instanceof ClientboundSwingAnimationPacket
                || packet instanceof ClientboundAnimatePacket)) {
            return PACKET_COSMETIC_STATELESS;
        }
        return classifyPacket(packet);
    }

    /**
     * Returns {@code true} if {@code source} is actively engaged in combat or riding/carrying
     * passengers and should receive Ring-1 priority out to {@code ring2Radius}.
     */
    public static boolean isCombatOrVehiclePinned(final Entity source) {
        if (source == null) {
            return false;
        }
        if (source.isPassenger() && source instanceof LivingEntity) {
            return true;
        }
        if (source.isVehicle()) {
            final java.util.List<Entity> passengers = source.getPassengers();
            for (int i = 0, n = passengers.size(); i < n; i++) {
                if (passengers.get(i) instanceof LivingEntity) {
                    return true;
                }
            }
        }
        if (source instanceof LivingEntity living) {
            if (living.hurtTime > 0 || living.isSwinging()) {
                return true;
            }
            final int lastHurtBy = living.getLastHurtByMobTimestamp();
            if (lastHurtBy > 0 && (living.tickCount - lastHurtBy) <= COMBAT_PIN_WINDOW_TICKS) {
                return true;
            }
            final int lastHurt = living.getLastHurtMobTimestamp();
            if (lastHurt > 0 && (living.tickCount - lastHurt) <= COMBAT_PIN_WINDOW_TICKS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Updates hysteresis state at the start of a region tracker tick using {@link GoldLeafConfig}.
     * Requires {@value #MSPT_ENTER_DEBOUNCE_TICKS} consecutive overloaded ticks for MSPT-only
     * entry when viewer count is below {@code enterViewers} so transient join-ramp spikes do not
     * self-trap moderate crowds in {@link Mode#CROWD_LOD} ({@code goldleaf-ADR-051}).
     */
    public void beginTrackerTick(final int regionPlayerCount, final double ewmaMspt) {
        final GoldLeafConfig.Network net = GoldLeafConfig.get().network;
        if (net == null) {
            return;
        }
        final OutboundBandwidthTelemetry.UplinkSnapshot snap = OutboundBandwidthTelemetry.global().snapshot();
        final int effBudget = snap.effectiveWanBudgetMbps() > 0.0D
            ? (int) Math.round(snap.effectiveWanBudgetMbps())
            : (snap.effectiveLanBudgetMbps() > 0.0D ? (int) Math.round(snap.effectiveLanBudgetMbps()) : net.uplinkBudgetMbps);
        final double observedMbps = snap.isBudgetConstrained()
            ? Math.max(snap.effectiveWanMbps(), snap.effectiveLanMbps())
            : (net.uplinkBudgetMbps > 0 ? this.sampleOutboundBroadcastMbps() : 0.0D);
        this.recentBroadcastMbps = observedMbps;
        this.beginTrackerTickInternal(
            regionPlayerCount,
            ewmaMspt,
            net.broadcastLodEnabled,
            net.broadcastLodEnterViewers,
            net.broadcastLodExitViewers,
            net.broadcastLodEnterMspt,
            net.broadcastLodExitMspt,
            net.broadcastLodRing1Radius,
            net.broadcastLodRing2Radius,
            net.broadcastLodCombatPinRadius,
            effBudget,
            observedMbps,
            MSPT_ENTER_DEBOUNCE_TICKS
        );
    }

    private double sampleOutboundBroadcastMbps() {
        final long now = System.nanoTime();
        final long bytes = SharedBroadcastPacketEncoder.totalWaveOutboundBytes();
        if (this.lastBandwidthSampleNanos == 0L) {
            this.lastBandwidthSampleNanos = now;
            this.lastBandwidthSampleBytes = bytes;
            return this.recentBroadcastMbps;
        }
        final long deltaNanos = now - this.lastBandwidthSampleNanos;
        if (deltaNanos >= BANDWIDTH_SAMPLE_INTERVAL_NANOS) {
            final long deltaBytes = Math.max(0L, bytes - this.lastBandwidthSampleBytes);
            final double instantMbps = (deltaBytes * 8.0D) / (deltaNanos * 1.0E-3D);
            this.recentBroadcastMbps = this.recentBroadcastMbps <= 0.0D
                ? instantMbps
                : (0.5D * this.recentBroadcastMbps + 0.5D * instantMbps);
            this.lastBandwidthSampleNanos = now;
            this.lastBandwidthSampleBytes = bytes;
        }
        return this.recentBroadcastMbps;
    }

    /**
     * Deterministic config-parameterized hysteresis update for production and unit tests.
     */
    public void beginTrackerTickWithConfig(
        final int observedViewers,
        final double ewmaMspt,
        final boolean enabled,
        final int enterViewers,
        final int exitViewers,
        final double enterMspt,
        final double exitMspt,
        final int ring1Radius,
        final int ring2Radius
    ) {
        this.beginTrackerTickInternal(
            observedViewers,
            ewmaMspt,
            enabled,
            enterViewers,
            exitViewers,
            enterMspt,
            exitMspt,
            ring1Radius,
            ring2Radius,
            ring2Radius,
            0,
            0.0D,
            1
        );
    }

    /**
     * Deterministic config-parameterized hysteresis update including combat-pin radius and
     * uplink bandwidth budget feedback for unit tests and telemetry probes.
     */
    public void beginTrackerTickWithBandwidth(
        final int observedViewers,
        final double ewmaMspt,
        final boolean enabled,
        final int enterViewers,
        final int exitViewers,
        final double enterMspt,
        final double exitMspt,
        final int ring1Radius,
        final int ring2Radius,
        final int combatPinRadius,
        final int uplinkBudgetMbps,
        final double observedBroadcastMbps
    ) {
        this.recentBroadcastMbps = Math.max(0.0D, observedBroadcastMbps);
        this.beginTrackerTickInternal(
            observedViewers,
            ewmaMspt,
            enabled,
            enterViewers,
            exitViewers,
            enterMspt,
            exitMspt,
            ring1Radius,
            ring2Radius,
            combatPinRadius,
            uplinkBudgetMbps,
            this.recentBroadcastMbps,
            1
        );
    }

    private void beginTrackerTickInternal(
        final int observedViewers,
        final double ewmaMspt,
        final boolean enabled,
        final int enterViewers,
        final int exitViewers,
        final double enterMspt,
        final double exitMspt,
        final int ring1Radius,
        final int ring2Radius,
        final int combatPinRadius,
        final int uplinkBudgetMbps,
        final double observedBroadcastMbps,
        final int msptEnterDebounceTicks
    ) {
        this.enabled = enabled;
        this.enterViewers = Math.max(16, enterViewers);
        this.exitViewers = Math.max(8, Math.min(exitViewers, this.enterViewers));
        this.enterMspt = Math.max(5.0D, enterMspt);
        this.exitMspt = Math.max(1.0D, Math.min(exitMspt, this.enterMspt));
        final double r1 = Math.max(8.0D, ring1Radius);
        final double r2 = Math.max(r1 + 8.0D, ring2Radius);
        final double rCombat = Math.max(r1, Math.min(r2, combatPinRadius));
        this.ring1RadiusSq = r1 * r1;
        this.ring2RadiusSq = r2 * r2;
        this.combatPinRadiusSq = rCombat * rCombat;
        this.uplinkBudgetMbps = Math.max(0, uplinkBudgetMbps);
        this.lastEwmaMspt = ewmaMspt;

        final int effectiveViewers = Math.max(observedViewers, this.peakViewersInTick);
        this.peakViewersInTick = observedViewers;

        if (!this.enabled) {
            this.mode = Mode.NORMAL;
            this.severeLoad = false;
            this.msptOverloadTicks = 0;
            return;
        }

        if (ewmaMspt >= this.enterMspt) {
            this.msptOverloadTicks = Math.min(Integer.MAX_VALUE - 1, this.msptOverloadTicks + 1);
        } else {
            this.msptOverloadTicks = 0;
        }

        final boolean uplinkEnter = this.uplinkBudgetMbps > 0
            && observedBroadcastMbps >= (this.uplinkBudgetMbps * 0.75D);
        final boolean uplinkSevere = this.uplinkBudgetMbps > 0
            && observedBroadcastMbps >= (this.uplinkBudgetMbps * 0.90D);
        final boolean uplinkClear = this.uplinkBudgetMbps <= 0
            || observedBroadcastMbps <= (this.uplinkBudgetMbps * 0.60D);

        if (uplinkSevere) {
            final double tightenedR1 = Math.max(14.0D, Math.min(r1, r1 * 0.70D));
            this.ring1RadiusSq = tightenedR1 * tightenedR1;
        }

        if (this.mode == Mode.NORMAL) {
            if (effectiveViewers >= this.enterViewers
                || this.msptOverloadTicks >= Math.max(1, msptEnterDebounceTicks)
                || uplinkEnter) {
                this.mode = Mode.CROWD_LOD;
            }
        } else {
            if (effectiveViewers <= this.exitViewers && ewmaMspt <= this.exitMspt && uplinkClear) {
                this.mode = Mode.NORMAL;
                this.msptOverloadTicks = 0;
            }
        }
        this.uplinkSevereActive = uplinkSevere;
        this.severeLoad = this.mode == Mode.CROWD_LOD
            && (effectiveViewers >= (this.enterViewers << 1)
                || ewmaMspt >= (this.enterMspt + 10.0D)
                || uplinkSevere);
    }

    /**
     * Checks whether LOD is active for a broadcast wave targeting {@code viewerCount} viewers;
     * engages immediately mid-tick if a sudden spike crosses {@code enterViewers}.
     */
    public boolean isLodActiveForViewerCount(final int viewerCount) {
        if (!this.enabled) {
            return false;
        }
        if (viewerCount > this.peakViewersInTick) {
            this.peakViewersInTick = viewerCount;
        }
        if (this.mode == Mode.NORMAL && viewerCount >= this.enterViewers) {
            this.mode = Mode.CROWD_LOD;
            this.severeLoad = viewerCount >= (this.enterViewers << 1) || this.lastEwmaMspt >= (this.enterMspt + 10.0D);
        }
        return this.mode == Mode.CROWD_LOD;
    }

    /** Returns the most recently sampled region EWMA MSPT. */
    public double lastEwmaMspt() {
        return this.lastEwmaMspt;
    }

    /** Returns the current hysteresis mode. */
    public Mode mode() {
        return this.mode;
    }

    /** Returns {@code true} when Ring 2 uses severe 5 Hz stride instead of moderate 10 Hz stride. */
    public boolean isSevereLoad() {
        return this.severeLoad;
    }

    /** Returns the active Ring 2 tick stride ({@code 2} at moderate load, {@code 4} at severe load). */
    public int ring2Stride() {
        return this.severeLoad ? RING2_SEVERE_STRIDE : RING2_MODERATE_STRIDE;
    }

    /**
     * Returns the Ring 2 tick stride for {@link #PACKET_COSMETIC_POS} updates where skipped delta
     * moves are replaced by a {@code 41 B} {@code ClientboundEntityPositionSyncPacket}
     * ({@code goldleaf-ADR-063}): keeps {@code stride >= 4} so decimation strictly reduces wire bytes
     * instead of amplifying {@code 13 B} move packets into {@code 41 B} sync packets.
     */
    public int ring2PosStride() {
        if (this.uplinkSevereActive) {
            return RING2_POS_UPLINK_STRIDE;
        }
        return this.severeLoad ? RING2_POS_SEVERE_STRIDE : RING2_POS_MODERATE_STRIDE;
    }

    /** Returns the squared horizontal radius in blocks² for lossless Ring 1 ({@code 20 Hz}). */
    public double ring1RadiusSq() {
        return this.ring1RadiusSq;
    }

    /** Returns the squared horizontal radius in blocks² for Ring 2. */
    public double ring2RadiusSq() {
        return this.ring2RadiusSq;
    }

    /** Returns the squared horizontal radius in blocks² for combat-pinned lossless Ring 1 ({@code 20 Hz}). */
    public double combatPinRadiusSq() {
        return this.combatPinRadiusSq;
    }

    /** Returns the most recently sampled EWMA outbound broadcast rate in Mbps. */
    public double recentBroadcastMbps() {
        return this.recentBroadcastMbps;
    }

    /** Classifies horizontal squared distance into Ring 1, Ring 2, or Ring 3. */
    public int ringForDistanceSq(final double horizontalDistSq, final boolean combatPinned) {
        final double losslessSq = combatPinned ? this.combatPinRadiusSq : this.ring1RadiusSq;
        if (horizontalDistSq <= losslessSq) {
            return RING_1;
        }
        if (horizontalDistSq <= this.ring2RadiusSq) {
            return RING_2;
        }
        return combatPinned ? RING_2 : RING_3;
    }

    /**
     * Deterministic per-entity stride decision so entity updates spread uniformly across ticks
     * rather than synchronizing into periodic burst spikes.
     */
    public boolean shouldDeliverToRing(final int ring, final int entityId, final long gameTime) {
        return this.shouldDeliverToRing(ring, entityId, gameTime, PACKET_COSMETIC_STATELESS);
    }

    /**
     * Packet-kind-aware Ring 1/2/3 stride decision: uses {@link #ring2PosStride()} for
     * {@link #PACKET_COSMETIC_POS} so {@code 41 B} {@code EntityPositionSyncPacket} catch-ups
     * strictly reduce outbound wire bandwidth ({@code goldleaf-ADR-063}).
     */
    public boolean shouldDeliverToRing(final int ring, final int entityId, final long gameTime, final byte pktKind) {
        if (ring <= RING_1) {
            return true;
        }
        if (ring == RING_2) {
            final int stride = pktKind == PACKET_COSMETIC_POS ? this.ring2PosStride() : this.ring2Stride();
            final long phase = Math.floorMod(gameTime + (long) entityId, (long) stride);
            return phase == 0L;
        }
        final long phase = Math.floorMod(gameTime + (long) entityId, (long) RING3_STRIDE);
        return phase == 0L;
    }

    private static final double TIER2_RING1_RADIUS_SQ = 16.0D * 16.0D;
    private static final double TIER3_RING1_RADIUS_SQ = 12.0D * 12.0D; // S-001 close-combat 20 Hz floor

    /**
     * Returns the Ring-1 lossless radius² for a per-client predictive QoS tier ({@code 0..3},
     * {@code goldleaf-ADR-063}): preserves {@code >= 12b} close-combat {@code 20 Hz} even at
     * {@code TIER_3} ({@code S-001}).
     */
    public double ring1RadiusSqForTier(final byte qosTier, final boolean combatPinned) {
        final double base = combatPinned ? this.combatPinRadiusSq : this.ring1RadiusSq;
        return switch (qosTier) {
            case RegionBandwidthLimiter.TIER_3_SEVERE -> Math.min(base, TIER3_RING1_RADIUS_SQ);
            case RegionBandwidthLimiter.TIER_2_TIGHT -> Math.min(base, TIER2_RING1_RADIUS_SQ);
            default -> base;
        };
    }

    /** Classifies horizontal squared distance into Ring 1/2/3 using per-client {@code qosTier}. */
    public int ringForDistanceSqForTier(
        final double horizontalDistSq,
        final boolean combatPinned,
        final byte qosTier
    ) {
        final double losslessSq = this.ring1RadiusSqForTier(qosTier, combatPinned);
        if (horizontalDistSq <= losslessSq) {
            return RING_1;
        }
        if (horizontalDistSq <= this.ring2RadiusSq) {
            return RING_2;
        }
        return combatPinned ? RING_2 : RING_3;
    }

    /** Returns the Ring-2 tick stride for a per-client {@code qosTier} and packet class. */
    public static int ring2StrideForTier(final byte qosTier, final byte pktKind) {
        if (pktKind == PACKET_COSMETIC_POS) {
            return switch (qosTier) {
                case RegionBandwidthLimiter.TIER_3_SEVERE -> RING2_POS_UPLINK_STRIDE; // 8 (2.5 Hz)
                case RegionBandwidthLimiter.TIER_2_TIGHT -> RING2_POS_SEVERE_STRIDE;  // 6 (3.3 Hz)
                case RegionBandwidthLimiter.TIER_1_MODERATE -> RING2_POS_MODERATE_STRIDE; // 4 (5 Hz)
                default -> 1;
            };
        }
        return switch (qosTier) {
            case RegionBandwidthLimiter.TIER_3_SEVERE, RegionBandwidthLimiter.TIER_2_TIGHT -> RING2_SEVERE_STRIDE; // 4 (5 Hz)
            case RegionBandwidthLimiter.TIER_1_MODERATE -> RING2_MODERATE_STRIDE; // 2 (10 Hz)
            default -> 1;
        };
    }

    /** Per-client {@code qosTier} ring delivery check preserving {@code S-001} Ring-1 lossless delivery. */
    public static boolean shouldDeliverToRingForTier(
        final int ring,
        final int entityId,
        final long gameTime,
        final byte pktKind,
        final byte qosTier
    ) {
        if (ring <= RING_1 || qosTier <= RegionBandwidthLimiter.TIER_0_FULL) {
            return true;
        }
        if (ring == RING_2) {
            final int stride = ring2StrideForTier(qosTier, pktKind);
            return stride <= 1 || Math.floorMod(gameTime + (long) entityId, (long) stride) == 0L;
        }
        final long phase = Math.floorMod(gameTime + (long) entityId, (long) RING3_STRIDE);
        return phase == 0L;
    }

    /** Returns the ambient broadcast recipient cap for a per-client {@code qosTier} ({@code S-001}). */
    public static int ambientBroadcastMaxRecipientsForTier(final byte qosTier) {
        return switch (qosTier) {
            case RegionBandwidthLimiter.TIER_3_SEVERE -> 12;
            case RegionBandwidthLimiter.TIER_2_TIGHT -> 20;
            case RegionBandwidthLimiter.TIER_1_MODERATE -> 32;
            default -> Integer.MAX_VALUE;
        };
    }

    /**
     * Returns the progressive recipient cap for dense ambient broadcasts ({@code BLOCK_DESTRUCTION},
     * ambient {@code SOUND} within {@code <= 32b}; {@code goldleaf-ADR-063}). Listeners within
     * {@code <= 8b} always bypass this cap ({@code S-001}).
     */
    public static int ambientBroadcastMaxRecipients(final int nearbyCount, final double uplinkHeadroom) {
        if (nearbyCount > 160 || uplinkHeadroom < 0.25D) {
            return 12;
        }
        if (nearbyCount > 96 || uplinkHeadroom < 0.45D) {
            return 20;
        }
        if (nearbyCount > 32 || uplinkHeadroom < 0.75D) {
            return 32;
        }
        return Integer.MAX_VALUE;
    }

    /**
     * Returns the progressive radius scale in {@code (0.0, 1.0]} for dense ambient broadcasts
     * ({@code goldleaf-ADR-063}). Callers clamp effective range to at least {@code 8b} ({@code S-001}).
     */
    public static double ambientBroadcastRadiusScale(final int nearbyCount, final double uplinkHeadroom) {
        if (nearbyCount > 160 || uplinkHeadroom < 0.25D) {
            return 0.3125D;
        }
        if (nearbyCount > 96 || uplinkHeadroom < 0.45D) {
            return 0.4375D;
        }
        if (nearbyCount > 32 || uplinkHeadroom < 0.75D) {
            return 0.625D;
        }
        return 1.0D;
    }

    /** Resets hysteresis state on region merge/split/reset ({@code S-002}). */
    public void reset() {
        this.mode = Mode.NORMAL;
        this.severeLoad = false;
        this.uplinkSevereActive = false;
        this.peakViewersInTick = 0;
        this.lastEwmaMspt = 0.0D;
        this.msptOverloadTicks = 0;
        this.lastBandwidthSampleNanos = 0L;
        this.lastBandwidthSampleBytes = 0L;
        this.recentBroadcastMbps = 0.0D;
    }
}
