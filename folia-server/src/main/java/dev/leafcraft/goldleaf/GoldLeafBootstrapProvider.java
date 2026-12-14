package dev.leafcraft.goldleaf;

import io.papermc.paper.spi.PaperBootstrapSpi;
import java.nio.file.Path;

/**
 * {@link java.util.ServiceLoader}-discovered {@link PaperBootstrapSpi.Provider} that initializes
 * {@link GoldLeafBootstrap} during early server startup ({@code goldleaf-ADR-001},
 * {@code goldleaf-ADR-007}).
 */
public final class GoldLeafBootstrapProvider implements PaperBootstrapSpi.Provider {

    @Override
    public void bootstrap(final Path configDir) throws Exception {
        GoldLeafBootstrap.init(configDir);
    }
}
