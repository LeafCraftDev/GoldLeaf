package io.papermc.paper.spi;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate runtime hook SPI bridging internal Netty, movement, combat,
 * impulse/teleport, entity-lifecycle, and block-mutation seams into Layer 2 kinematic telemetry
 * ({@code goldleaf-ADR-056} {@code KTELEM-01..09}, {@code GL-PATCH-001}, {@code REQ-GL-ARCH-002}).
 *
 * <p>Zero product or config coupling: when disabled or unsubscribed, {@link #isActive()} executes
 * a single {@code volatile boolean} read ({@code ~0 ns}, {@code 0 B/tick} allocation).</p>
 */
public final class PaperKinematicTelemetrySpi {

    /** Layer 2 provider contract registered at server bootstrap. */
    public interface Provider {

        /**
         * Returns whether kinematic telemetry currently has active capture consumers.
         *
         * @return {@code true} if active
         */
        default boolean isActive() {
            return false;
        }

        default void onPlayerJoin(final UUID playerUuid, final int clientProtocolVersion, final int clientFlags) {
        }

        default void onPlayerDisconnect(final UUID playerUuid) {
        }

        default void onEntityRemoved(final UUID entityUuid) {
        }

        default void onWorldLoad(final String worldId, final int minSectionY) {
        }

        default void onWorldUnload(final String worldId) {
        }

        default void onInboundPacketArrival(
            final UUID playerUuid,
            final long arrivalNanoTime,
            final int ackedTransactionSeq,
            final int rttMicros,
            final int rttJitterMicros
        ) {
        }

        default void onOutboundTransactionSent(
            final UUID playerUuid,
            final int outboundTransactionSeq,
            final int pendingBlockInteractionSeq,
            final long regionMutationSeqAtSend,
            final int watermarkFlags
        ) {
        }

        default void onPlayerMoveCapture(
            final UUID playerUuid,
            final long serverTick,
            final int frameFlags,
            final double x,
            final double y,
            final double z,
            final float yaw,
            final float pitch,
            final long inputAndPoseMask56,
            final byte headYawDelta8,
            final long physicsContextMask64,
            final int residualDx,
            final int residualDy,
            final int residualDz,
            final int regionMutationSeqLow28
        ) {
        }

        default void onHitboxSample(
            final UUID actorUuid,
            final long sampleNanoTime,
            final double minX,
            final double minY,
            final double minZ,
            final double maxX,
            final double maxY,
            final double maxZ
        ) {
        }

        default void onSetbackOrTeleport(
            final UUID actorUuid,
            final long issueNanoTime,
            final long serverTick,
            final int outboundTransactionSeq,
            final int teleportId,
            final int targetQx,
            final int targetQy,
            final int targetQz,
            final int relativeAxisMask
        ) {
        }

        default void onVelocityImpulse(
            final UUID actorUuid,
            final long issueNanoTime,
            final long serverTick,
            final int impulseKind,
            final int impulseSeq12,
            final int flags4,
            final int outboundTransactionSeq,
            final float vx,
            final float vy,
            final float vz,
            final int sourceActorSlotId
        ) {
        }

        default void onCombatExchange(
            final long attackNanoTime,
            final long serverTick,
            final UUID attackerUuid,
            final UUID victimUuid,
            final int attackerEyeQx,
            final int attackerEyeQy,
            final int attackerEyeQz,
            final long regionMutationSeqLow40,
            final float attackerYaw,
            final float attackerPitch,
            final int rewoundCenterDxQ12,
            final int rewoundCenterDyQ12,
            final int rewoundCenterDzQ12,
            final int rewoundHalfWidthQ12,
            final int rewoundHeightQ12,
            final int attackCooldownScaled,
            final int rayEntryDistQ12,
            final int angularMissMilliDeg,
            final int rewindAppliedMicros,
            final int combatFlags,
            final int kbTransactionSeq,
            final short kbVx,
            final short kbVy,
            final short kbVz,
            final int rangedProjectileKind
        ) {
        }

        default void onNearbyHardCollidingVehicle(
            final UUID vehicleUuid,
            final double distanceSq,
            final long sampleNanoTime,
            final double minX,
            final double minY,
            final double minZ,
            final double maxX,
            final double maxY,
            final double maxZ
        ) {
        }

        default void onVoxelDelta(
            final String worldId,
            final long serverTick,
            final int x,
            final int y,
            final int z,
            final int oldStateId,
            final int newStateId,
            final int flags
        ) {
        }
    }

    private static volatile @Nullable Provider provider;
    private static volatile boolean active;

    private PaperKinematicTelemetrySpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
        refreshActive();
    }

    public static void refreshActive() {
        final Provider p = provider;
        active = p != null && p.isActive();
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
        active = false;
    }

    /**
     * Single volatile read fast path ({@code ~0 ns} when disabled or unsubscribed).
     *
     * @return {@code true} if active
     */
    public static boolean isActive() {
        return active;
    }

    public static void onPlayerJoin(final UUID playerUuid, final int clientProtocolVersion, final int clientFlags) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerJoin(playerUuid, clientProtocolVersion, clientFlags);
        }
    }

    public static void onPlayerDisconnect(final UUID playerUuid) {
        final Provider p = provider;
        if (p != null) {
            p.onPlayerDisconnect(playerUuid);
        }
    }

    public static void onEntityRemoved(final UUID entityUuid) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onEntityRemoved(entityUuid);
        }
    }

    public static void onWorldLoad(final String worldId, final int minSectionY) {
        final Provider p = provider;
        if (p != null) {
            p.onWorldLoad(worldId, minSectionY);
        }
    }

    public static void onWorldUnload(final String worldId) {
        final Provider p = provider;
        if (p != null) {
            p.onWorldUnload(worldId);
        }
    }

    public static void onInboundPacketArrival(
        final UUID playerUuid,
        final long arrivalNanoTime,
        final int ackedTransactionSeq,
        final int rttMicros,
        final int rttJitterMicros
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onInboundPacketArrival(playerUuid, arrivalNanoTime, ackedTransactionSeq, rttMicros, rttJitterMicros);
        }
    }

    public static void onOutboundTransactionSent(
        final UUID playerUuid,
        final int outboundTransactionSeq,
        final int pendingBlockInteractionSeq,
        final long regionMutationSeqAtSend,
        final int watermarkFlags
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onOutboundTransactionSent(
                playerUuid,
                outboundTransactionSeq,
                pendingBlockInteractionSeq,
                regionMutationSeqAtSend,
                watermarkFlags
            );
        }
    }

    public static void onPlayerMoveCapture(
        final UUID playerUuid,
        final long serverTick,
        final int frameFlags,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch,
        final long inputAndPoseMask56,
        final byte headYawDelta8,
        final long physicsContextMask64,
        final int residualDx,
        final int residualDy,
        final int residualDz,
        final int regionMutationSeqLow28
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onPlayerMoveCapture(
                playerUuid,
                serverTick,
                frameFlags,
                x,
                y,
                z,
                yaw,
                pitch,
                inputAndPoseMask56,
                headYawDelta8,
                physicsContextMask64,
                residualDx,
                residualDy,
                residualDz,
                regionMutationSeqLow28
            );
        }
    }

    public static void onHitboxSample(
        final UUID actorUuid,
        final long sampleNanoTime,
        final double minX,
        final double minY,
        final double minZ,
        final double maxX,
        final double maxY,
        final double maxZ
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onHitboxSample(actorUuid, sampleNanoTime, minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    public static void onSetbackOrTeleport(
        final UUID actorUuid,
        final long issueNanoTime,
        final long serverTick,
        final int outboundTransactionSeq,
        final int teleportId,
        final int targetQx,
        final int targetQy,
        final int targetQz,
        final int relativeAxisMask
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onSetbackOrTeleport(
                actorUuid,
                issueNanoTime,
                serverTick,
                outboundTransactionSeq,
                teleportId,
                targetQx,
                targetQy,
                targetQz,
                relativeAxisMask
            );
        }
    }

    public static void onVelocityImpulse(
        final UUID actorUuid,
        final long issueNanoTime,
        final long serverTick,
        final int impulseKind,
        final int impulseSeq12,
        final int flags4,
        final int outboundTransactionSeq,
        final float vx,
        final float vy,
        final float vz,
        final int sourceActorSlotId
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onVelocityImpulse(
                actorUuid,
                issueNanoTime,
                serverTick,
                impulseKind,
                impulseSeq12,
                flags4,
                outboundTransactionSeq,
                vx,
                vy,
                vz,
                sourceActorSlotId
            );
        }
    }

    public static void onCombatExchange(
        final long attackNanoTime,
        final long serverTick,
        final UUID attackerUuid,
        final UUID victimUuid,
        final int attackerEyeQx,
        final int attackerEyeQy,
        final int attackerEyeQz,
        final long regionMutationSeqLow40,
        final float attackerYaw,
        final float attackerPitch,
        final int rewoundCenterDxQ12,
        final int rewoundCenterDyQ12,
        final int rewoundCenterDzQ12,
        final int rewoundHalfWidthQ12,
        final int rewoundHeightQ12,
        final int attackCooldownScaled,
        final int rayEntryDistQ12,
        final int angularMissMilliDeg,
        final int rewindAppliedMicros,
        final int combatFlags,
        final int kbTransactionSeq,
        final short kbVx,
        final short kbVy,
        final short kbVz,
        final int rangedProjectileKind
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onCombatExchange(
                attackNanoTime,
                serverTick,
                attackerUuid,
                victimUuid,
                attackerEyeQx,
                attackerEyeQy,
                attackerEyeQz,
                regionMutationSeqLow40,
                attackerYaw,
                attackerPitch,
                rewoundCenterDxQ12,
                rewoundCenterDyQ12,
                rewoundCenterDzQ12,
                rewoundHalfWidthQ12,
                rewoundHeightQ12,
                attackCooldownScaled,
                rayEntryDistQ12,
                angularMissMilliDeg,
                rewindAppliedMicros,
                combatFlags,
                kbTransactionSeq,
                kbVx,
                kbVy,
                kbVz,
                rangedProjectileKind
            );
        }
    }

    public static void onNearbyHardCollidingVehicle(
        final UUID vehicleUuid,
        final double distanceSq,
        final long sampleNanoTime,
        final double minX,
        final double minY,
        final double minZ,
        final double maxX,
        final double maxY,
        final double maxZ
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onNearbyHardCollidingVehicle(
                vehicleUuid, distanceSq, sampleNanoTime, minX, minY, minZ, maxX, maxY, maxZ
            );
        }
    }

    public static void onVoxelDelta(
        final String worldId,
        final long serverTick,
        final int x,
        final int y,
        final int z,
        final int oldStateId,
        final int newStateId,
        final int flags
    ) {
        if (!active) {
            return;
        }
        final Provider p = provider;
        if (p != null) {
            p.onVoxelDelta(worldId, serverTick, x, y, z, oldStateId, newStateId, flags);
        }
    }
}
