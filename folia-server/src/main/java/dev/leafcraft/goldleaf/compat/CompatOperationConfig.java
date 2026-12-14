package dev.leafcraft.goldleaf.compat;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Immutable Configuration-Then-Completion specification for non-blocking cross-region mutations
 * ({@code goldleaf-ADR-044} §5.1, {@code COMPAT-05}).
 *
 * <p>Callers configure an immutable {@code CompatOperationConfig} on their originating thread
 * without blocking or acquiring locks; the Completion stage runs strictly on the target's
 * inter-tick / tick-boundary inbox (never on read-only {@code MidTickReadDrain}).</p>
 */
public record CompatOperationConfig(
    CausalTicket ticket,
    String targetKey,
    long expectedEpoch,
    BooleanSupplier precondition,
    Runnable completionAction,
    @Nullable Runnable rollbackAction,
    @Nullable Consumer<CompletionOutcome> completionCallback
) {
    public enum CompletionOutcome {
        COMMITTED,
        PRECONDITION_FAILED,
        EPOCH_MISMATCH,
        ABORTED_ROLLBACK,
        FAILED_CLOSED
    }

    public CompatOperationConfig {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(targetKey, "targetKey");
        if (targetKey.isBlank()) {
            throw new IllegalArgumentException("targetKey must not be blank");
        }
        Objects.requireNonNull(precondition, "precondition");
        Objects.requireNonNull(completionAction, "completionAction");
    }
}
