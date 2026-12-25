package ca.spottedleaf.moonrise.spi;

import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Layer-1-pure service provider interface exposing unified off-heap memory pressure
 * ({@code [0.0, 1.0]}) to Moonrise chunk loading and simulation-distance controllers without
 * coupling Layer 1 directly to Layer 2 allocators ({@code goldleaf-ADR-038}, {@code goldleaf-ADR-045},
 * {@code GL-PATCH-001}, {@code S-006}).
 *
 * <p>Defaults to a safe {@code 0.0d} no-op supplier so early bootstrap, unit tests, and non-GoldLeaf
 * environments operate cleanly before Layer 2 registers its Global CAS Ledger supplier.</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-045
 * @trace S-001, S-002, S-004, S-006, F-001
 */
public final class OffHeapMemoryPressureSpi {

    private static final DoubleSupplier DEFAULT_SUPPLIER = () -> 0.0d;
    private static volatile DoubleSupplier occupancySupplier = DEFAULT_SUPPLIER;

    private OffHeapMemoryPressureSpi() {
    }

    /**
     * Registers the Layer 2 supplier returning global off-heap budget occupancy in {@code [0.0, 1.0]}.
     *
     * @param supplier non-null supplier returning global off-heap occupancy ratio
     */
    public static void registerOccupancySupplier(final DoubleSupplier supplier) {
        occupancySupplier = Objects.requireNonNull(supplier, "supplier");
    }

    /**
     * Restores the default {@code 0.0d} no-op supplier (for shutdown or isolated tests).
     */
    public static void resetDefault() {
        occupancySupplier = DEFAULT_SUPPLIER;
    }

    /**
     * Returns the current unified off-heap occupancy ratio clamped to {@code [0.0, 1.0]}, failing
     * closed to {@code 0.0d} if the supplier returns a non-finite value or throws.
     *
     * @return clamped off-heap budget occupancy ratio in {@code [0.0, 1.0]}
     */
    public static double globalOccupancyRatio() {
        final double raw;
        try {
            raw = occupancySupplier.getAsDouble();
        } catch (RuntimeException _) {
            return 0.0d;
        }
        if (!Double.isFinite(raw) || raw <= 0.0d) {
            return 0.0d;
        }
        return Math.min(1.0d, raw);
    }
}
