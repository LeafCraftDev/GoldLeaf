package dev.leafcraft.goldleaf.commands;

import io.papermc.paper.spi.PaperCommandContinuationSpi;

/**
 * Zero-config Layer 2 bootstrap registrar wiring GoldLeaf's region-safe command continuation and
 * multi-region tick-rate engine into {@link PaperCommandContinuationSpi} ({@code goldleaf-ADR-060}).
 *
 * @governedBy goldleaf-ADR-060
 * @trace REQ-GL-COMPAT-009, REQ-GL-COMPAT-010, REQ-GL-COMPAT-011, REQ-GL-COMPAT-012
 */
public final class CommandContinuationBootstrapRegistrar {

    private CommandContinuationBootstrapRegistrar() {
    }

    public static void register() {
        PaperCommandContinuationSpi.register(RegionSafeExecutionCoordinator.global());
    }

    public static void shutdown() {
        PaperCommandContinuationSpi.resetDefault();
        RegionSafeExecutionCoordinator.global().shutdown();
    }

    public static void resetDefaultForTest() {
        PaperCommandContinuationSpi.resetDefault();
        RegionSafeExecutionCoordinator.global().resetForTest();
    }
}
