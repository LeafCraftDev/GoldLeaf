package io.papermc.paper.spi;

import java.util.concurrent.CompletableFuture;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate region-safe dynamic world lifecycle SPI ({@code goldleaf-ADR-044}
 * {@code COMPAT-03}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Provides first-class async lifecycle operations ({@link #createWorldAsync(WorldCreator)} and
 * {@link #unloadWorldAsync(World, boolean)}) paired with global-thread-fenced synchronous
 * {@link #createWorldSync(WorldCreator)} and cooperative non-deadlocking
 * {@link #unloadWorldSync(World, boolean)} semantics.</p>
 */
public final class PaperWorldLifecycleSpi {

    public interface Provider {
        CompletableFuture<@Nullable World> createWorldAsync(WorldCreator creator);

        CompletableFuture<Boolean> unloadWorldAsync(World world, boolean save);

        @Nullable World createWorldSync(WorldCreator creator);

        boolean unloadWorldSync(World world, boolean save);
    }

    private static volatile @Nullable Provider provider;

    private PaperWorldLifecycleSpi() {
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

    public static CompletableFuture<@Nullable World> createWorldAsync(final WorldCreator creator) {
        final Provider p = provider;
        if (p == null) {
            return CompletableFuture.failedFuture(
                new UnsupportedOperationException("No PaperWorldLifecycleSpi provider registered")
            );
        }
        return p.createWorldAsync(creator);
    }

    public static CompletableFuture<Boolean> unloadWorldAsync(final World world, final boolean save) {
        final Provider p = provider;
        if (p == null) {
            return CompletableFuture.failedFuture(
                new UnsupportedOperationException("No PaperWorldLifecycleSpi provider registered")
            );
        }
        return p.unloadWorldAsync(world, save);
    }

    public static @Nullable World createWorldSync(final WorldCreator creator) {
        final Provider p = provider;
        if (p == null) {
            throw new UnsupportedOperationException("No PaperWorldLifecycleSpi provider registered");
        }
        return p.createWorldSync(creator);
    }

    public static boolean unloadWorldSync(final World world, final boolean save) {
        final Provider p = provider;
        if (p == null) {
            throw new UnsupportedOperationException("No PaperWorldLifecycleSpi provider registered");
        }
        return p.unloadWorldSync(world, save);
    }
}
