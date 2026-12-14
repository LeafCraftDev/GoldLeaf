package io.papermc.paper.threadedregions.spi;

import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for Folia {@code TickThread} quiescent-state reclamation boundaries
 * ({@code goldleaf-ADR-045}, {@code S-002}).
 *
 * <p>Zero product coupling: defaults to no-op so upstream Paper/Folia behavior is preserved
 * verbatim until Layer 2 registers a {@link Provider} (for example {@code QsbrReclaimer}).</p>
 *
 * @governedBy goldleaf-ADR-045
 * @trace REQ-RTP-S-002, REQ-RTP-S-004, F-001
 */
public final class TickThreadQuiescentSpi {

    public interface Provider {
        /**
         * Marks the calling {@code TickThread} online for a tick or intermediate-task slice
         * (re-entrant via per-thread depth tracking).
         */
        void enterOnline();

        /**
         * Transitions the calling {@code TickThread} to its quiescent state (when nesting depth
         * reaches zero) and opportunistically advances the epoch and drains a bounded batch of
         * retired native blocks strictly after going offline.
         */
        void exitToQuiescentAndReclaim();
    }

    private static volatile @Nullable Provider provider;

    private TickThreadQuiescentSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static void enterOnline() {
        final Provider p = provider;
        if (p != null) {
            p.enterOnline();
        }
    }

    public static void exitToQuiescentAndReclaim() {
        final Provider p = provider;
        if (p != null) {
            p.exitToQuiescentAndReclaim();
        }
    }
}
