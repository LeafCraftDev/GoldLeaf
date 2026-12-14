package dev.leafcraft.goldleaf.compat;

import dev.leafcraft.goldleaf.compat.intake.PaperCompatIntakeTransformer;
import io.papermc.paper.spi.PaperBulkBlockEditSpi;
import io.papermc.paper.spi.PaperCompatIntakeSpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperScoreboardSpi;
import io.papermc.paper.spi.PaperWorldLifecycleSpi;

/**
 * Zero-config Layer 2 bootstrap registrar wiring GoldLeaf's Paper Plugin Compatibility &amp;
 * Engine-Managed Locality services into Layer 1 {@code io.papermc.paper.spi.*} registries
 * ({@code goldleaf-ADR-044} §9, §10.1, {@code COMPAT-01..10}).
 *
 * <p>Requires zero {@code config/goldleaf.yml} keys: registers automatically on every boot,
 * honoring developer/CI JVM flags {@code -Dgoldleaf.locality.strict=true} and
 * {@code -Dgoldleaf.compat.strict=true}.</p>
 */
public final class CompatBootstrapRegistrar {

    private CompatBootstrapRegistrar() {
    }

    public static void register() {
        PaperCompatStatusSpi.register(GlobalStatusPlane.global());
        PaperCompatLocalitySpi.register(EngineManagedLocalityRouter.global());
        PaperCompatIntakeSpi.register(PaperCompatIntakeTransformer.global());
        PaperScoreboardSpi.register(GoldLeafVirtualScoreboardManager.global());
        PaperWorldLifecycleSpi.register(GoldLeafWorldLifecycleService.global());
        PaperBulkBlockEditSpi.register(GoldLeafBulkBlockEditService.global());
    }

    public static void resetDefaultForTest() {
        PaperCompatStatusSpi.resetDefault();
        PaperCompatLocalitySpi.resetDefault();
        PaperCompatIntakeSpi.resetDefault();
        PaperScoreboardSpi.resetDefault();
        PaperWorldLifecycleSpi.resetDefault();
        PaperBulkBlockEditSpi.resetDefault();
    }
}
