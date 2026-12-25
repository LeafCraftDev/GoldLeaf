package io.papermc.paper.threadedregions.spi;

import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate cross-seam arbitration SPI for multi-node region sharding.
 *
 * <p>Provides zero-overhead (volatile {@code null}-checked) NMS hooks for arbitrating the three
 * cross-seam gameplay surfaces when a Folia world spans multiple shard nodes:</p>
 * <ul>
 *   <li>Cross-seam scheduled block/fluid ticks targeting remotely leased sections</li>
 *   <li>Cross-seam / in-handoff player damage arbitration</li>
 *   <li>Single-owner container open locking across shard borders and during handoff</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-034
 */
public interface RegionShardArbitrator {

    /**
     * Called when a scheduled block or fluid tick targets a position inside a remotely leased
     * region section.
     *
     * @param world       server level scheduling the tick
     * @param isBlock     whether this is a block tick ({@code true}) or fluid tick ({@code false})
     * @param pos         target block position
     * @param triggerTick target redstone/world trigger tick
     * @param priority    tick priority value
     * @param tickType    scheduled block or fluid object
     * @return {@code true} if the tick was accepted/forwarded across the seam
     */
    default boolean onCrossSeamScheduledTick(
        final @Nullable ServerLevel world,
        final boolean isBlock,
        final BlockPos pos,
        final long triggerTick,
        final int priority,
        final Object tickType
    ) {
        return false;
    }

    /**
     * Consulted before applying damage to a player on the local shard.
     *
     * @param world      server level where damage is evaluated
     * @param victimId   victim player UUID
     * @param attackerId attacking entity/player UUID, or {@code null} for non-entity sources
     * @param damage     raw damage amount
     * @param damageType damage source message/type identifier
     * @return {@code true} to allow local damage application, {@code false} if deferred/blocked
     *         for cross-seam arbitration or active player handoff
     */
    default boolean allowDamage(
        final @Nullable ServerLevel world,
        final UUID victimId,
        final @Nullable UUID attackerId,
        final float damage,
        final String damageType
    ) {
        return true;
    }

    /**
     * Consulted before opening a container menu for a player on the local shard.
     *
     * @param world        server level containing the player/container
     * @param playerId     player UUID opening the container
     * @param containerPos block position of the container if block-backed, or {@code null}
     * @return {@code true} to allow opening locally, {@code false} to deny (e.g., container is
     *         owned by a remote shard or player handoff is in flight)
     */
    default boolean allowContainerOpen(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final @Nullable BlockPos containerPos
    ) {
        return true;
    }

    /**
     * Called when a player breaks or places a block optimistically on a shard that may not own
     * the target region lease. Implementations forward a compact intent frame to the lease owner
     * for authoritative execution and packed-update reconciliation.
     *
     * @param world         server level containing the target block
     * @param playerId      acting player UUID
     * @param pos           target block position
     * @param faceOrdinal   clicked block face ordinal ({@code 0..5})
     * @param isPlace       whether this is a block placement/use ({@code true}) or block break ({@code false})
     * @param itemOrBlockId namespaced item or block identifier
     * @return {@code true} if the target position is remotely leased and an intent was forwarded
     */
    default boolean onOptimisticBlockAction(
        final @Nullable ServerLevel world,
        final UUID playerId,
        final BlockPos pos,
        final int faceOrdinal,
        final boolean isPlace,
        final String itemOrBlockId
    ) {
        return false;
    }

    static @Nullable RegionShardArbitrator get() {
        return Holder.current;
    }

    static boolean isActive() {
        return Holder.current != null;
    }

    static void register(final @Nullable RegionShardArbitrator arbitrator) {
        Holder.current = arbitrator;
    }

    static void resetDefault() {
        Holder.current = null;
    }

    final class Holder {
        private static volatile @Nullable RegionShardArbitrator current;

        private Holder() {
        }
    }
}
