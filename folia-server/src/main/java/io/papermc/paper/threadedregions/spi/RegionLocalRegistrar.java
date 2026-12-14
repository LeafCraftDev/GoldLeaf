package io.papermc.paper.threadedregions.spi;

/**
 * Layer 1 {@link java.util.ServiceLoader} SPI discovered by {@link RegionLocalRegistry} before
 * the first {@link io.papermc.paper.threadedregions.RegionizedWorldData} is allocated or before
 * {@link RegionLocalRegistry#freeze()} seals the slot table ({@code goldleaf-ADR-046},
 * {@code REGION-01}).
 *
 * <p>Preserves strict Layer 1 / Layer 2 decoupling ({@code goldleaf-ADR-001}): Layer 1 never
 * imports distribution-specific classes while ensuring all Layer 2 {@link RegionLocal} slots are
 * registered deterministically both in full server boot and headless unit tests.</p>
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-001, ADR-115
 * @trace REGION-01, S-004
 */
@FunctionalInterface
public interface RegionLocalRegistrar {

    /**
     * Registers all {@link RegionLocal} descriptors owned by this provider into {@code registry}.
     * Implementations must be idempotent when invoked more than once.
     *
     * @param registry target registry to populate before bootstrap freeze
     */
    void register(RegionLocalRegistry registry);
}
