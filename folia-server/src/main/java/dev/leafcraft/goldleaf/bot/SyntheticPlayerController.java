package dev.leafcraft.goldleaf.bot;

/**
 * Region-owned per-tick AI / fuzz controller interface for a synthetic player
 * ({@code goldleaf-ADR-015}).
 *
 * <p>Scheduled directly on the synthetic player's entity-following Folia scheduler so region
 * migrations happen transparently and zero cross-thread tasks are allocated per tick
 * ({@code F-001}..{@code F-003}, {@code S-005}).</p>
 */
public interface SyntheticPlayerController {

    /**
     * Tick cadence in region ticks (clamped to {@code >= 1}).
     */
    default int tickInterval() {
        return 1;
    }

    /**
     * Whether this controller needs the player-only visible-surface 3D voxel patch populated in
     * {@link SyntheticPlayerObservation#visiblePatch()}.
     */
    default boolean needsVisibleVoxelPatch() {
        return false;
    }

    /**
     * Maximum entity scan radius in blocks (clamped to {@code [0.0, 32.0]}).
     */
    default double entityScanRadius() {
        return 16.0;
    }

    /**
     * Invoked strictly on the synthetic player's owning Folia region thread.
     *
     * <p>Implementations MUST NOT perform blocking I/O or sleep on this thread ({@code S-005}).</p>
     */
    void onRegionTick(
        SyntheticPlayerHandle handle,
        SyntheticPlayerObservation observation,
        SyntheticPlayerActionSink actions
    );

    /**
     * Optional teardown hook invoked idempotently when the controller is replaced or the bot
     * despawns ({@code S-002}).
     */
    default void onDetach(final SyntheticPlayerHandle handle) {
    }
}
