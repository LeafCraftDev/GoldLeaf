package io.papermc.paper.spi;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 upstream-candidate load-time plugin compatibility intake SPI ({@code goldleaf-ADR-044}
 * {@code COMPAT-01}, {@code COMPAT-04}, {@code COMPAT-08}, {@code COMPAT-10}).
 *
 * <p>Native {@code folia-supported: true} plugins still pass fail-closed archive evaluation
 * ({@code COMPAT-08}) at load time to reject hard {@code DEVIATION_*} archives, while clean native
 * plugins bypass class transformation at {@code ~0 ns}. Non-Folia Paper archives pass through
 * deterministic, verified, disk-cached load-time transformation before {@code ClassLoader#defineClass},
 * failing closed ({@code S-004}) on any verification error or encapsulation-bypassing deviation.</p>
 */
public final class PaperCompatIntakeSpi {

    public record IntakeDecision(
        boolean allowed,
        String compatTier,
        List<String> deviationCodes,
        @Nullable String rejectionReason
    ) {
        public IntakeDecision {
            Objects.requireNonNull(compatTier, "compatTier");
            deviationCodes = List.copyOf(deviationCodes);
        }

        public static IntakeDecision nativeFolia() {
            return new IntakeDecision(true, "NATIVE_FOLIA", List.of(), null);
        }

        public static IntakeDecision rejected(
            final String reason,
            final List<String> deviationCodes
        ) {
            return new IntakeDecision(false, "COMPAT_REJECTED_UNSAFE", deviationCodes, reason);
        }
    }

    public interface Provider {
        default boolean allowNonFoliaPlugins() {
            return !PaperCompatLocalitySpi.isStrictLocalityMode();
        }

        IntakeDecision evaluateArchive(Path jarPath, boolean foliaSupported);

        byte[] transformClassIfNeeded(
            @Nullable Path jarPath,
            String internalClassName,
            byte[] originalClassBytes,
            boolean foliaSupported
        );
    }

    private static volatile @Nullable Provider provider;

    private PaperCompatIntakeSpi() {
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

    public static boolean allowNonFoliaPlugins() {
        if (PaperCompatLocalitySpi.isStrictLocalityMode()) {
            return false;
        }
        final Provider p = provider;
        return p != null && p.allowNonFoliaPlugins();
    }

    public static IntakeDecision evaluateArchive(final Path jarPath, final boolean foliaSupported) {
        if (!foliaSupported && PaperCompatLocalitySpi.isStrictLocalityMode()) {
            return IntakeDecision.rejected(
                "Non-Folia plugin blocked under -Dgoldleaf.locality.strict=true",
                List.of()
            );
        }
        final Provider p = provider;
        if (p == null) {
            return foliaSupported
                ? IntakeDecision.nativeFolia()
                : IntakeDecision.rejected("No compatibility intake provider registered", List.of());
        }
        return p.evaluateArchive(jarPath, foliaSupported);
    }

    public static boolean isPaperLibEnvironmentClassName(final @Nullable String internalClassName) {
        return internalClassName != null
            && (internalClassName.endsWith("/environments/Environment")
                || "io/papermc/lib/environments/Environment".equals(internalClassName));
    }

    public static byte[] transformClassIfNeeded(
        final @Nullable Path jarPath,
        final String internalClassName,
        final byte[] originalClassBytes,
        final boolean foliaSupported
    ) {
        if (PaperCompatLocalitySpi.isStrictLocalityMode()) {
            return originalClassBytes;
        }
        final Provider p = provider;
        if (p == null) {
            return originalClassBytes;
        }
        if (foliaSupported && !isPaperLibEnvironmentClassName(internalClassName)) {
            return originalClassBytes;
        }
        return p.transformClassIfNeeded(jarPath, internalClassName, originalClassBytes, foliaSupported);
    }
}
