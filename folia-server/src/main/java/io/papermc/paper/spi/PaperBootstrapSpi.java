package io.papermc.paper.spi;

import io.papermc.paper.threadedregions.spi.RegionLocalRegistry;
import io.papermc.paper.threadedregions.spi.RegionTickPhaseSpi;
import java.nio.file.Path;
import java.util.ServiceLoader;

/**
 * Layer 1 upstream-candidate early bootstrap SPI invoked from {@code net.minecraft.server.Main}
 * before plugin preflight ({@code goldleaf-ADR-001}, {@code goldleaf-ADR-007}).
 *
 * <p>Zero product or config coupling: discovers Layer 2 providers via {@link ServiceLoader} and
 * acts as a no-op when no provider is present on the classpath.</p>
 */
public final class PaperBootstrapSpi {

    /**
     * Service provider interface implemented by Layer 2 distributions to initialize configuration
     * and register Layer 1 SPI providers during early server boot.
     */
    public interface Provider {
        void bootstrap(Path configDir) throws Exception;
    }

    private PaperBootstrapSpi() {
    }

    /**
     * Invokes all registered {@link Provider} implementations in service-loader order.
     *
     * @param configDir server configuration directory passed to each bootstrap provider
     * @throws Exception if a registered bootstrap provider fails to initialize
     */
    public static void bootstrap(final Path configDir) throws Exception {
        for (final Provider provider : ServiceLoader.load(Provider.class, PaperBootstrapSpi.class.getClassLoader())) {
            provider.bootstrap(configDir);
        }
        RegionLocalRegistry.freeze();
        RegionTickPhaseSpi.freeze();
    }
}
