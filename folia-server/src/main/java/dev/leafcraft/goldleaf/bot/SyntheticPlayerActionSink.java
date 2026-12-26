package dev.leafcraft.goldleaf.bot;

/**
 * Direct region-thread action sink passed to {@link SyntheticPlayerController#onRegionTick}
 * ({@code goldleaf-ADR-015}).
 *
 * <p>Executes actions immediately on the synthetic player's owning Folia region thread without
 * queuing cross-thread tasks or allocating {@code CompletableFuture} instances ({@code F-001}..{@code F-003}).</p>
 */
@FunctionalInterface
public interface SyntheticPlayerActionSink {

    /**
     * Executes {@code action} immediately on the owning region thread.
     *
     * @return {@code true} if the action was applied to the live or headless synthetic player
     */
    boolean execute(SyntheticPlayerAction action);
}
