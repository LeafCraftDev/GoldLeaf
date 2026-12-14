package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.util.Objects;

/**
 * Pure precondition &amp; post-event re-validation evaluator for the intra-region synchronous
 * {@code CraftEntity#teleport0} / {@code CraftPlayer#teleport0} fast path
 * ({@code goldleaf-ADR-044} §3.3.4, {@code COMPAT-03}).
 *
 * <p>Eliminates unnecessary {@code UnsupportedOperationException} throws and async hops when the
 * calling tick thread already owns both the source entity and the loaded {@code ChunkStatus.FULL}
 * destination chunk with no active remote {@link RegionShardFence} lease, while re-validating
 * every precondition against {@code event.getTo()} after {@code EntityTeleportEvent} /
 * {@code PlayerTeleportEvent} fires.</p>
 */
public final class IntraRegionTeleportEvaluator {

    public enum Decision {
        EXECUTE_SYNC_FAST_PATH,
        DELEGATE_ASYNC_OR_REJECT_STRICT,
        REJECT_ENTITY_INVALID_OR_PENDING,
        REJECT_DIFFERENT_REGION_OR_WORLD,
        REJECT_DESTINATION_UNLOADED,
        REJECT_REMOTE_SHARD_LEASE
    }

    public record TeleportPreconditions(
        boolean ownsSourceEntity,
        boolean ownsDestinationChunk,
        boolean destinationChunkFull,
        boolean entityAliveAndValid,
        boolean pendingTeleport,
        boolean remoteShardLeased,
        boolean strictLocalityMode
    ) {
        public static TeleportPreconditions evaluateWithFence(
            final boolean ownsSourceEntity,
            final boolean ownsDestinationChunk,
            final boolean destinationChunkFull,
            final boolean entityAliveAndValid,
            final boolean pendingTeleport,
            final int destChunkX,
            final int destChunkZ
        ) {
            final RegionShardFence fence = RegionShardFence.get();
            final boolean remote = fence != null && fence.isRemoteLeasedSection(null, destChunkX >> 4, destChunkZ >> 4);
            return new TeleportPreconditions(
                ownsSourceEntity,
                ownsDestinationChunk,
                destinationChunkFull,
                entityAliveAndValid,
                pendingTeleport,
                remote,
                PaperCompatLocalitySpi.isStrictLocalityMode()
            );
        }
    }

    private IntraRegionTeleportEvaluator() {
    }

    public static Decision evaluate(final TeleportPreconditions p) {
        Objects.requireNonNull(p, "preconditions");
        if (p.strictLocalityMode()) {
            return Decision.DELEGATE_ASYNC_OR_REJECT_STRICT;
        }
        if (!p.entityAliveAndValid() || p.pendingTeleport()) {
            return Decision.REJECT_ENTITY_INVALID_OR_PENDING;
        }
        if (!p.ownsSourceEntity() || !p.ownsDestinationChunk()) {
            return Decision.REJECT_DIFFERENT_REGION_OR_WORLD;
        }
        if (!p.destinationChunkFull()) {
            return Decision.REJECT_DESTINATION_UNLOADED;
        }
        if (p.remoteShardLeased()) {
            return Decision.REJECT_REMOTE_SHARD_LEASE;
        }
        return Decision.EXECUTE_SYNC_FAST_PATH;
    }

    /**
     * Re-validates post-{@code TeleportEvent} preconditions after listeners may have mutated
     * {@code event.getTo()} to a different region, unloaded chunk, or remote-leased section.
     */
    public static Decision revalidatePostEvent(
        final boolean eventCancelled,
        final TeleportPreconditions postEventPreconditions
    ) {
        if (eventCancelled) {
            return Decision.REJECT_ENTITY_INVALID_OR_PENDING;
        }
        return evaluate(postEventPreconditions);
    }
}
