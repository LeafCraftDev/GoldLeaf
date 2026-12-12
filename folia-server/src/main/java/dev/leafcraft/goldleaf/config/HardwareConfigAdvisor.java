package dev.leafcraft.goldleaf.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Strictly informational hardware-envelope drift and configuration conflict advisor
 * ({@code goldleaf-ADR-014} §2.2).
 *
 * <p>Compares {@link HardwareEnvelope} against active {@link GoldLeafConfig} and Paper/Spigot
 * settings to emit plain-language, actionable startup advisories without ever mutating
 * operator-edited YAML files.</p>
 */
public final class HardwareConfigAdvisor {

    public enum Severity {
        INFO,
        WARN
    }

    public record Advisory(
        String code,
        Severity severity,
        String message
    ) {
    }

    private static final int COMPACT_HEADERS_MIN_JAVA_FEATURE = 25;
    private static final long SMALL_HOST_RAM_BYTES = 8L * 1024L * 1024L * 1024L;
    private static final double MIN_RECOMMENDED_CHUNK_RATE = 150.0D;

    public record EvaluationInput(
        HardwareEnvelope hardware,
        GoldLeafConfig config,
        int configuredTickThreads,
        int spigotHopperCheck,
        boolean aggressiveEntityActivation,
        boolean hasRecentVerifiedBackup,
        List<String> jvmInputArguments,
        int javaFeatureVersion,
        long hostTotalRamBytes,
        double playerMaxChunkSendRate,
        double playerMaxChunkLoadRate
    ) {
        public EvaluationInput {
            jvmInputArguments = jvmInputArguments == null ? List.of() : List.copyOf(jvmInputArguments);
        }

        public EvaluationInput(
            final HardwareEnvelope hardware,
            final GoldLeafConfig config,
            final int configuredTickThreads,
            final int spigotHopperCheck,
            final boolean aggressiveEntityActivation,
            final boolean hasRecentVerifiedBackup,
            final List<String> jvmInputArguments,
            final int javaFeatureVersion,
            final long hostTotalRamBytes
        ) {
            this(
                hardware,
                config,
                configuredTickThreads,
                spigotHopperCheck,
                aggressiveEntityActivation,
                hasRecentVerifiedBackup,
                jvmInputArguments,
                javaFeatureVersion,
                hostTotalRamBytes,
                -1.0D,
                -1.0D
            );
        }

        public EvaluationInput(
            final HardwareEnvelope hardware,
            final GoldLeafConfig config,
            final int configuredTickThreads,
            final int spigotHopperCheck,
            final boolean aggressiveEntityActivation,
            final boolean hasRecentVerifiedBackup
        ) {
            this(
                hardware,
                config,
                configuredTickThreads,
                spigotHopperCheck,
                aggressiveEntityActivation,
                hasRecentVerifiedBackup,
                List.of(),
                0,
                0L,
                -1.0D,
                -1.0D
            );
        }
    }

    private HardwareConfigAdvisor() {
    }

    private static boolean hasJvmFlag(final List<String> args, final String flag) {
        for (final String arg : args) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    public static List<Advisory> evaluate(final EvaluationInput input) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(input.hardware(), "hardware");
        Objects.requireNonNull(input.config(), "config");

        final List<Advisory> advisories = new ArrayList<>();
        final HardwareEnvelope hw = input.hardware();
        final GoldLeafConfig cfg = input.config();

        if (input.configuredTickThreads() > 0 && input.configuredTickThreads() > hw.logicalCores()) {
            advisories.add(new Advisory(
                "THREAD_OVERPROVISION",
                Severity.WARN,
                "paper-global.yml threaded-regions.threads (" + input.configuredTickThreads()
                    + ") exceeds host logical cores (" + hw.logicalCores()
                    + "); risk of region-scheduler context-switch thrashing (ADR-003). Set to -1 for auto-tuning."
            ));
        }

        final boolean anyTechnicalProtocolEnabled = cfg.protocols.servuxEnabled
            || cfg.protocols.syncmaticaEnabled
            || cfg.protocols.jadeEnabled
            || cfg.protocols.appleskinEnabled
            || cfg.protocols.mapWorldIdEnabled;

        if (anyTechnicalProtocolEnabled && input.spigotHopperCheck() > 1) {
            advisories.add(new Advisory(
                "HOPPER_CHECK_PARITY",
                Severity.WARN,
                "spigot.yml hopper-check=" + input.spigotHopperCheck()
                    + " while technical client protocols are enabled; hopper-check > 1 alters vanilla"
                    + " item-sorter/comparator timing (set hopper-check: 1 for technical-vanilla parity)."
            ));
        }

        if (anyTechnicalProtocolEnabled && input.aggressiveEntityActivation()) {
            advisories.add(new Advisory(
                "ACTIVATION_RANGE_PARITY",
                Severity.WARN,
                "Aggressive spigot.yml entity-activation-range detected with technical protocols enabled;"
                    + " reduced activation ranges can disrupt iron, raid, and trading farms (ADR-008/ADR-014)."
            ));
        }

        if ("lca".equalsIgnoreCase(cfg.storage.format) && !input.hasRecentVerifiedBackup()) {
            advisories.add(new Advisory(
                "LCA_BACKUP_REMINDER",
                Severity.INFO,
                "storage.format=lca is active without a recent verified backup marker; run"
                    + " LcaMigrationCli --verify periodically to confirm lossless .lca <-> .mca parity (ADR-014)."
            ));
        }

        if (input.javaFeatureVersion() >= COMPACT_HEADERS_MIN_JAVA_FEATURE
            && !hasJvmFlag(input.jvmInputArguments(), "-XX:+UseCompactObjectHeaders")) {
            advisories.add(new Advisory(
                "COMPACT_OBJECT_HEADERS_AVAILABLE",
                Severity.INFO,
                "Running on JDK " + input.javaFeatureVersion()
                    + " without -XX:+UseCompactObjectHeaders; adding it (or using scripts/goldleaf-launch.py)"
                    + " shrinks object headers from 12-16B to 8B for ~10-20% lower active heap (ADR-037)."
            ));
        }

        if (input.hostTotalRamBytes() > 0L
            && input.hostTotalRamBytes() <= SMALL_HOST_RAM_BYTES
            && hasJvmFlag(input.jvmInputArguments(), "-XX:+AlwaysPreTouch")) {
            final long hostGiB = Math.max(1L, input.hostTotalRamBytes() / (1024L * 1024L * 1024L));
            advisories.add(new Advisory(
                "PRETOUCH_SMALL_HOST",
                Severity.INFO,
                "-XX:+AlwaysPreTouch is active on a ~" + hostGiB
                    + " GiB host; pre-touching forces the entire heap into physical RSS at startup and"
                    + " increases OOM-killer risk on constrained hosts (ADR-037)."
            ));
        }

        final boolean lowSendRate = input.playerMaxChunkSendRate() > 0.0D
            && input.playerMaxChunkSendRate() < MIN_RECOMMENDED_CHUNK_RATE;
        final boolean lowLoadRate = input.playerMaxChunkLoadRate() > 0.0D
            && input.playerMaxChunkLoadRate() < MIN_RECOMMENDED_CHUNK_RATE;
        if (lowSendRate || lowLoadRate) {
            advisories.add(new Advisory(
                "LOW_CHUNK_RATE_CAP",
                Severity.INFO,
                "paper-global.yml chunk-loading-basic caps (send=" + input.playerMaxChunkSendRate()
                    + ", load=" + input.playerMaxChunkLoadRate()
                    + ") bottleneck high view-distance flight on GoldLeaf (.lca/SIMD/GPU sustains 250-370+ ch/s);"
                    + " consider raising to 250.0 / 300.0 (or -1.0) in config/paper-global.yml (ADR-014)."
            ));
        }

        return Collections.unmodifiableList(advisories);
    }
}
