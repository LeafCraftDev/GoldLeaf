package dev.leafcraft.goldleaf.diagnostics;

import dev.leafcraft.goldleaf.compat.intake.CompatIntakeCache;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.ArchiveVerdict;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.FindingSeverity;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.PreflightFinding;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalGraphReport;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.ConfidenceTier;
import io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.FindingKind;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatDiagnostic;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatTier;
import io.github.dailystruggle.bytecode.CompatStaticAnalyzer;
import io.github.dailystruggle.bytecode.PluginArchiveIndex;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshot;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshotCodec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 zero-classloading Folia compatibility preflight scanner ({@code goldleaf-ADR-001} Stage 5,
 * {@code goldleaf-ADR-007} §2.1).
 *
 * <p>Inspects plugin archive descriptors ({@code plugin.yml} / {@code paper-plugin.yml}) and raw
 * {@code .class} bytecode on the off-thread bootstrap executor ({@code S-005}) without creating
 * classloaders or triggering static initializers. Indexes each archive once via
 * {@link PluginArchiveIndex} and combines Folia descriptor/API checks with {@code :bytecode-api}'s
 * {@link CompatStaticAnalyzer#analyzeArchive} and {@link BytecodeCausalGraphScanner#scanArchive}
 * (covering {@code BytecodeParityAnalyzers} sync tick-thread I/O contagion, unmanaged thread/executor
 * spawns, unclosed resource leaks, shared-state races, and {@code BytecodeCweAnalyzers} checks).</p>
 */
public final class BytecodeFoliaPreflightProvider implements PluginPreflightDiscoveryHook.PreflightProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(BytecodeFoliaPreflightProvider.class);

    public static final String CODE_FOLIA_UNDECLARED = "FOLIA_UNDECLARED";
    public static final String CODE_BUKKIT_SCHEDULER_CALL = "BUKKIT_SCHEDULER_CALL";
    public static final String CODE_SYNC_CHUNK_LOAD = "SYNC_CHUNK_LOAD_CALL";
    public static final String CODE_ASYNC_MAIN_THREAD_SINK = "ASYNC_MAIN_THREAD_SINK";
    public static final String CODE_SYNC_MAIN_THREAD_IO = "SYNC_MAIN_THREAD_IO";
    public static final String CODE_UNMANAGED_THREAD_SPAWN = "UNMANAGED_THREAD_SPAWN";
    public static final String CODE_UNCLOSED_RESOURCE_LEAK = "UNCLOSED_RESOURCE_LEAK";
    public static final String CODE_SHARED_STATE_RACE = "SHARED_STATE_RACE";
    public static final String CODE_SECURITY_MALICIOUS_BACKDOOR = "SECURITY_MALICIOUS_BACKDOOR";
    public static final String CODE_SECURITY_FORCE_OP_BACKDOOR = "SEC-FORCE-OP-BACKDOOR";
    public static final String CODE_SECURITY_COVERT_CLASSLOADER_DROPPER = "SEC-COVERT-CLASSLOADER-DROPPER";
    public static final String CODE_SECURITY_VULNERABILITY = "SECURITY_VULNERABILITY";
    public static final String BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE = "META-INF/goldleaf/server-ownership-contracts.bin";

    private static final int MAX_CAUSAL_FINDINGS_PER_JAR = 32;
    private static final int MAX_REPORT_CACHE_ENTRIES = 512;
    private static final ConcurrentHashMap<String, CompatStaticAnalysisReport> REPORT_CACHE_BY_SHA256 =
        new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, SecurityScanSummary> SECURITY_CACHE_BY_SHA256 =
        new ConcurrentHashMap<>();
    private static final Object SNAPSHOT_LOCK = new Object();
    private static volatile boolean bundledSnapshotAttempted;
    private static volatile ServerOwnershipSnapshot bundledSnapshot;
    private static volatile ServerOwnershipSnapshot overrideSnapshot;
    private static volatile CompatIntakeCache defaultDiskCache;
    private static final BytecodeFoliaPreflightProvider INSTANCE = new BytecodeFoliaPreflightProvider(null);
    private static final BytecodeFoliaPreflightProvider INSTANCE_SECURITY_ENABLED = new BytecodeFoliaPreflightProvider(Boolean.TRUE);
    private static final BytecodeFoliaPreflightProvider INSTANCE_SECURITY_DISABLED = new BytecodeFoliaPreflightProvider(Boolean.FALSE);

    private final @Nullable Boolean securityPreflightOverride;

    private BytecodeFoliaPreflightProvider(final @Nullable Boolean securityPreflightOverride) {
        this.securityPreflightOverride = securityPreflightOverride;
    }

    public record ArchiveClassification(
        CompatStaticAnalysisReport report,
        boolean cacheHit,
        long elapsedNanos
    ) {
    }

    public record SecurityScanSummary(
        String archiveSha256,
        List<CausalFinding> confirmedBackdoors
    ) {
        public SecurityScanSummary {
            archiveSha256 = archiveSha256 == null ? "" : archiveSha256;
            confirmedBackdoors = confirmedBackdoors == null ? List.of() : List.copyOf(confirmedBackdoors);
        }

        public boolean hasConfirmedBackdoors() {
            return !this.confirmedBackdoors.isEmpty();
        }
    }

    public static BytecodeFoliaPreflightProvider instance() {
        return INSTANCE;
    }

    /**
     * Returns an immutable provider instance with security finding emission explicitly enabled
     * or disabled (used by {@link OfflinePluginAuditCli} without mutating static global state).
     */
    public static BytecodeFoliaPreflightProvider withSecurityPreflight(final boolean enabled) {
        return enabled ? INSTANCE_SECURITY_ENABLED : INSTANCE_SECURITY_DISABLED;
    }

    public boolean isSecurityPreflightEnabled() {
        if (this.securityPreflightOverride != null) {
            return this.securityPreflightOverride;
        }
        final GoldLeafConfig config = GoldLeafConfig.get();
        return config != null
            && config.diagnostics != null
            && config.diagnostics.pluginSecurityPreflight;
    }

    /**
     * Loads the bundled {@link #BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE} once off-tick ({@code S-005})
     * or returns the active CLI/test override snapshot if configured.
     *
     * <p>Corrupt or checksum-failing bundled snapshots log a {@code WARN} and fail closed to
     * {@code null} ({@code S-004}); absent resources in isolated unit test classpaths fall back
     * cleanly to static rules.</p>
     */
    public static ServerOwnershipSnapshot activeOwnershipSnapshot() {
        final ServerOwnershipSnapshot override = overrideSnapshot;
        if (override != null) {
            return override;
        }
        if (bundledSnapshotAttempted) {
            return bundledSnapshot;
        }
        synchronized (SNAPSHOT_LOCK) {
            if (bundledSnapshotAttempted) {
                return bundledSnapshot;
            }
            bundledSnapshotAttempted = true;
            final ClassLoader loader = BytecodeFoliaPreflightProvider.class.getClassLoader();
            if (loader == null) {
                return null;
            }
            try (InputStream in = loader.getResourceAsStream(BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE)) {
                if (in == null) {
                    LOGGER.debug(
                        "Bundled server ownership snapshot '{}' not present on classpath; using static compatibility rules.",
                        BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE
                    );
                    return null;
                }
                final ServerOwnershipSnapshot loaded = ServerOwnershipSnapshotCodec.readBinary(in);
                bundledSnapshot = loaded;
                LOGGER.info(
                    "Loaded bundled server ownership snapshot '{}' ({} classes, {} methods).",
                    BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE,
                    loaded.classes().size(),
                    loaded.methodsByKey().size()
                );
                return loaded;
            } catch (final IOException | RuntimeException ex) {
                LOGGER.warn(
                    "Failed to load bundled server ownership snapshot '{}' (integrity/codec error per S-004); falling back to static rules.",
                    BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE,
                    ex
                );
                bundledSnapshot = null;
                return null;
            }
        }
    }

    /**
     * Loads an external server ownership snapshot override from disk (used by {@link OfflinePluginAuditCli}
     * {@code --ownership-snapshot <path>}) and invalidates the preflight report cache.
     */
    public static ServerOwnershipSnapshot loadOwnershipSnapshotOverride(final Path snapshotPath) throws IOException {
        Objects.requireNonNull(snapshotPath, "snapshotPath");
        final ServerOwnershipSnapshot loaded = ServerOwnershipSnapshotCodec.readBinary(snapshotPath);
        setOwnershipSnapshotOverride(loaded);
        return loaded;
    }

    /**
     * Installs or clears an explicit {@link ServerOwnershipSnapshot} override and invalidates
     * cached archive classification reports so subsequent scans reflect the active contract table.
     */
    public static void setOwnershipSnapshotOverride(final ServerOwnershipSnapshot snapshot) {
        overrideSnapshot = snapshot;
        REPORT_CACHE_BY_SHA256.clear();
        SECURITY_CACHE_BY_SHA256.clear();
    }

    /**
     * Clears any active external snapshot override and resets the archive report cache.
     */
    public static void clearOwnershipSnapshotOverride() {
        setOwnershipSnapshotOverride(null);
    }

    /**
     * Configures the optional disk cache used to persist first-load analysis reports across restarts.
     */
    public static void setDefaultDiskCache(final CompatIntakeCache cache) {
        defaultDiskCache = cache;
    }

    /**
     * Clears the in-memory archive report cache (used by tests to verify cold disk-cache reload).
     */
    public static void clearReportCacheForTest() {
        REPORT_CACHE_BY_SHA256.clear();
        SECURITY_CACHE_BY_SHA256.clear();
    }

    @Override
    public List<PreflightFinding> inspectArchive(final Path archivePath) throws IOException {
        final List<PreflightFinding> findings = new ArrayList<>();
        final ServerOwnershipSnapshot serverContracts = activeOwnershipSnapshot();
        final PluginArchiveIndex index = PluginArchiveIndex.indexJar(archivePath, serverContracts);

        if (index.corruptArchive()) {
            final CompatStaticAnalysisReport corruptReport = CompatStaticAnalyzer.analyzeArchive(index, serverContracts);
            appendCompatDeviationFindings(archivePath, corruptReport, findings);
            return findings;
        }

        final boolean hasPluginDescriptor = index.embeddedConfigs().containsKey("plugin.yml")
            || index.embeddedConfigs().containsKey("paper-plugin.yml");
        final boolean declaredFoliaSupported = index.declaredFoliaSupported();

        final String schedulerCaller = index.firstCallerOfBukkitScheduler();
        final String syncChunkCaller = index.firstCallerOfSyncChunkLoad();
        final boolean foundBukkitScheduler = schedulerCaller != null;
        final boolean foundSyncChunkLoad = syncChunkCaller != null;

        final CompatStaticAnalysisReport compatReport = classifyArchiveWithCache(
            archivePath, defaultDiskCache, index, serverContracts).report();
        final CompatTier compatTier = compatReport.compatTier();

        if (hasPluginDescriptor && !declaredFoliaSupported) {
            final FindingSeverity severity = compatTier == CompatTier.COMPAT_AUTO_BRIDGED
                ? FindingSeverity.INFO
                : FindingSeverity.WARNING;
            findings.add(new PreflightFinding(
                archivePath,
                CODE_FOLIA_UNDECLARED,
                severity,
                "Plugin descriptor does not declare 'folia-supported: true'"
            ));
        }
        if (foundBukkitScheduler) {
            final FindingSeverity severity = (compatTier == CompatTier.NATIVE_FOLIA
                || compatTier == CompatTier.COMPAT_AUTO_BRIDGED)
                ? FindingSeverity.INFO
                : FindingSeverity.WARNING;
            findings.add(new PreflightFinding(
                archivePath,
                CODE_BUKKIT_SCHEDULER_CALL,
                severity,
                "References legacy BukkitScheduler in " + schedulerCaller + " (incompatible with Folia region threading)"
            ));
        }
        if (foundSyncChunkLoad) {
            findings.add(new PreflightFinding(
                archivePath,
                CODE_SYNC_CHUNK_LOAD,
                FindingSeverity.INFO,
                "References synchronous World#getChunkAt in " + syncChunkCaller + " (prefer async chunk APIs)"
            ));
        }

        String archiveSha256 = "";
        try {
            archiveSha256 = computeSha256Hex(archivePath);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("Failed computing SHA-256 for plugin archive {} during preflight (S-004)", archivePath, ex);
        }
        appendBytecodeApiFindings(
            archivePath,
            archiveSha256,
            index,
            serverContracts,
            findings,
            this.isSecurityPreflightEnabled()
        );
        appendCompatDeviationFindings(archivePath, compatReport, findings);
        return findings;
    }

    /**
     * Classifies an archive into GoldLeaf ADR-044's deterministic 5-tier model, {@code DEVIATION_*}
     * codes, and additive {@code clusterCompatibility} without classloading ({@code COMPAT-08},
     * {@code COMPAT-09}, {@code COMPAT-10}).
     *
     * <p>Results are content-addressed in a bounded in-memory cache keyed by the archive's SHA-256
     * digest so preflight, JSON/Markdown serialization, and intake share a single ZIP scan per
     * unchanged archive while invalidating reliably on same-timestamp overwrites. Unreadable or
     * corrupt archives fail closed ({@code S-004}) without polluting the cache.</p>
     */
    public static CompatStaticAnalysisReport classifyArchive(final Path archivePath) {
        return classifyArchiveWithCache(archivePath, defaultDiskCache).report();
    }

    /**
     * Classifies an archive using a two-level content-addressed cache: in-memory SHA-256 cache
     * backed by an optional disk-persisted {@link CompatIntakeCache} keyed by
     * {@code (jarSha256, snapshotKey, mcVersion, schemaVersion)} so each plugin JAR is analyzed
     * once on first load and reloaded in sub-millisecond time on subsequent boots.
     */
    public static ArchiveClassification classifyArchiveWithCache(
        final Path archivePath,
        final CompatIntakeCache diskCache
    ) {
        return classifyArchiveWithCache(archivePath, diskCache, null, activeOwnershipSnapshot());
    }

    private static ArchiveClassification classifyArchiveWithCache(
        final Path archivePath,
        final CompatIntakeCache diskCache,
        final PluginArchiveIndex prebuiltIndex,
        final ServerOwnershipSnapshot serverContracts
    ) {
        Objects.requireNonNull(archivePath, "archivePath");
        final long startNanos = System.nanoTime();
        final String snapshotKey = snapshotCacheKey(serverContracts);
        final String sha256;
        try {
            sha256 = computeSha256Hex(archivePath);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("Failed computing SHA-256 for plugin archive {} (failing closed per S-004)", archivePath, ex);
            final CompatStaticAnalysisReport fallback = prebuiltIndex != null
                ? CompatStaticAnalyzer.analyzeArchive(prebuiltIndex, serverContracts)
                : CompatStaticAnalyzer.analyzeJar(archivePath, serverContracts);
            return new ArchiveClassification(fallback, false, System.nanoTime() - startNanos);
        }
        final String memKey = sha256 + "|" + snapshotKey;
        final CompatStaticAnalysisReport memCached = REPORT_CACHE_BY_SHA256.get(memKey);
        if (memCached != null) {
            return new ArchiveClassification(memCached, true, System.nanoTime() - startNanos);
        }
        if (diskCache != null) {
            final CompatStaticAnalysisReport diskCached = diskCache.getCachedAnalysisReport(sha256, snapshotKey);
            if (diskCached != null) {
                putMemoryCache(memKey, diskCached);
                return new ArchiveClassification(diskCached, true, System.nanoTime() - startNanos);
            }
        }
        final PluginArchiveIndex index = prebuiltIndex != null
            ? prebuiltIndex
            : PluginArchiveIndex.indexJar(archivePath, serverContracts);
        final CompatStaticAnalysisReport computed = CompatStaticAnalyzer.analyzeArchive(index, serverContracts);
        if (!computed.corruptArchive()) {
            putMemoryCache(memKey, computed);
            if (diskCache != null) {
                diskCache.putCachedAnalysisReportOffTick(sha256, snapshotKey, computed);
            }
        }
        return new ArchiveClassification(computed, false, System.nanoTime() - startNanos);
    }

    private static void putMemoryCache(final String memKey, final CompatStaticAnalysisReport report) {
        if (REPORT_CACHE_BY_SHA256.size() >= MAX_REPORT_CACHE_ENTRIES) {
            REPORT_CACHE_BY_SHA256.clear();
        }
        REPORT_CACHE_BY_SHA256.put(memKey, report);
    }

    private static void putSecurityCache(final String memKey, final SecurityScanSummary summary) {
        if (SECURITY_CACHE_BY_SHA256.size() >= MAX_REPORT_CACHE_ENTRIES) {
            SECURITY_CACHE_BY_SHA256.clear();
        }
        SECURITY_CACHE_BY_SHA256.put(memKey, summary);
    }

    /**
     * Evaluates or retrieves cached confirmed malicious backdoor/dropper findings for {@code archivePath}
     * without plugin classloading ({@code goldleaf-ADR-007}, {@code goldleaf-ADR-044}, {@code S-005}).
     */
    public static SecurityScanSummary evaluateSecurityScanWithCache(final Path archivePath) throws IOException {
        Objects.requireNonNull(archivePath, "archivePath");
        final ServerOwnershipSnapshot serverContracts = activeOwnershipSnapshot();
        final String snapshotKey = snapshotCacheKey(serverContracts);
        final String sha256 = computeSha256Hex(archivePath);
        final String memKey = sha256 + "|" + snapshotKey;
        final SecurityScanSummary cached = SECURITY_CACHE_BY_SHA256.get(memKey);
        if (cached != null) {
            return cached;
        }
        final PluginArchiveIndex index = PluginArchiveIndex.indexJar(archivePath, serverContracts);
        if (index.corruptArchive()) {
            return new SecurityScanSummary(sha256, List.of());
        }
        final CausalGraphReport report = BytecodeCausalGraphScanner.scanArchive(index, serverContracts);
        final SecurityScanSummary computed = extractSecuritySummary(sha256, report);
        putSecurityCache(memKey, computed);
        return computed;
    }

    /**
     * Returns {@code true} if {@code archiveSha256} matches an operator-pinned digest in
     * {@code diagnostics.plugin-security-allowlist-sha256}.
     */
    public static boolean isSha256Allowlisted(final String archiveSha256) {
        if (archiveSha256 == null || archiveSha256.isBlank()) {
            return false;
        }
        final GoldLeafConfig config = GoldLeafConfig.get();
        if (config == null || config.diagnostics == null || config.diagnostics.pluginSecurityAllowlistSha256 == null) {
            return false;
        }
        final String normalizedTarget = archiveSha256.trim().toLowerCase(java.util.Locale.ROOT);
        for (final String entry : config.diagnostics.pluginSecurityAllowlistSha256) {
            if (entry != null && normalizedTarget.equals(entry.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extracts the canonical {@code SEC-*} rule identifier from a {@link CausalFinding}'s declared
     * surface (for example {@code "[SEC-FORCE-OP-BACKDOOR | CWE-269] ..."}), returning
     * {@code fallbackCode} when absent.
     */
    public static String extractSecurityRuleCode(final CausalFinding cf, final String fallbackCode) {
        if (cf == null || cf.declaredSurface() == null || cf.declaredSurface().isBlank()) {
            return fallbackCode;
        }
        final String surface = cf.declaredSurface().trim();
        if (surface.startsWith("[")) {
            final int closeBracket = surface.indexOf(']');
            final String inside = closeBracket > 1 ? surface.substring(1, closeBracket) : surface.substring(1);
            final int pipe = inside.indexOf('|');
            final String rule = (pipe > 0 ? inside.substring(0, pipe) : inside).trim();
            if (!rule.isEmpty()) {
                return rule;
            }
        }
        final int space = surface.indexOf(' ');
        final String head = (space > 0 ? surface.substring(0, space) : surface).trim();
        return head.startsWith("SEC-") ? head : fallbackCode;
    }

    private static SecurityScanSummary extractSecuritySummary(
        final String archiveSha256,
        final CausalGraphReport report
    ) {
        if (report == null || report.findings() == null || report.findings().isEmpty()) {
            return new SecurityScanSummary(archiveSha256, List.of());
        }
        final List<CausalFinding> confirmedBackdoors = new ArrayList<>();
        for (final CausalFinding cf : report.findings()) {
            if (cf != null
                && cf.kind() == FindingKind.CAUSAL_MALICIOUS_BACKDOOR
                && cf.confidenceTier() == ConfidenceTier.CONFIRMED) {
                confirmedBackdoors.add(cf);
            }
        }
        return new SecurityScanSummary(archiveSha256, confirmedBackdoors);
    }

    static String snapshotCacheKey(final ServerOwnershipSnapshot snapshot) {
        if (snapshot == null) {
            return "static";
        }
        final String raw = snapshot.schemaVersion()
            + "|" + snapshot.gitRev()
            + "|" + snapshot.buildTimestampEpochMs()
            + "|" + snapshot.classes().size()
            + "|" + snapshot.methodsByKey().size();
        return CompatIntakeCache.sha256Hex(raw.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    private static String computeSha256Hex(final Path archivePath) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
        try (InputStream in = Files.newInputStream(archivePath)) {
            final byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Maps a 5-tier {@link CompatTier} onto the existing backward-compatible {@link ArchiveVerdict}
     * ({@code goldleaf-ADR-044} §10.3).
     */
    public static ArchiveVerdict toArchiveVerdict(final CompatTier tier) {
        return switch (tier) {
            case NATIVE_FOLIA, COMPAT_AUTO_BRIDGED -> ArchiveVerdict.SAFE;
            case COMPAT_INTAKE_REWRITTEN, COMPAT_ESCALATED_WARN -> ArchiveVerdict.WARN;
            case COMPAT_REJECTED_UNSAFE -> ArchiveVerdict.HAZARD;
        };
    }

    private static void appendCompatDeviationFindings(
        final Path archivePath,
        final CompatStaticAnalysisReport compatReport,
        final List<PreflightFinding> findings
    ) {
        final Set<String> seen = new LinkedHashSet<>();
        boolean hasCritical = false;
        boolean hasWarnOrHigher = false;
        for (final CompatDiagnostic diag : compatReport.diagnostics()) {
            final String key = diag.code() + "|" + diag.className() + "#" + diag.memberName();
            if (!seen.add(key)) {
                continue;
            }
            final FindingSeverity severity = switch (diag.severity()) {
                case "CRITICAL" -> FindingSeverity.CRITICAL;
                case "WARNING" -> FindingSeverity.WARNING;
                default -> FindingSeverity.INFO;
            };
            if (severity == FindingSeverity.CRITICAL) {
                hasCritical = true;
                hasWarnOrHigher = true;
            } else if (severity == FindingSeverity.WARNING) {
                hasWarnOrHigher = true;
            }
            findings.add(new PreflightFinding(archivePath, diag.code(), severity, diag.message()));
        }
        final CompatTier tier = compatReport.compatTier();
        if (tier == CompatTier.COMPAT_REJECTED_UNSAFE && !hasCritical) {
            findings.add(new PreflightFinding(
                archivePath,
                "COMPAT_REJECTED_UNSAFE",
                FindingSeverity.CRITICAL,
                "Archive classified COMPAT_REJECTED_UNSAFE (rejected fail-closed per COMPAT-08)"
            ));
        } else if ((tier == CompatTier.COMPAT_INTAKE_REWRITTEN || tier == CompatTier.COMPAT_ESCALATED_WARN)
            && !hasWarnOrHigher
            && findings.stream().noneMatch(f -> f.severity() != FindingSeverity.INFO)) {
            findings.add(new PreflightFinding(
                archivePath,
                tier.name(),
                FindingSeverity.WARNING,
                "Archive classified " + tier.name() + " by GoldLeaf compatibility analyzer"
            ));
        }
    }

    private static void appendBytecodeApiFindings(
        final Path archivePath,
        final String archiveSha256,
        final PluginArchiveIndex index,
        final ServerOwnershipSnapshot serverContracts,
        final List<PreflightFinding> findings,
        final boolean includeSecurityFindings
    ) {
        final CausalGraphReport report;
        try {
            report = BytecodeCausalGraphScanner.scanArchive(index, serverContracts);
        } catch (final Throwable t) {
            LOGGER.warn(
                "GoldLeaf :bytecode-api causal scan failed on archive {} (fault isolated)",
                archivePath,
                t
            );
            findings.add(new PreflightFinding(
                archivePath,
                "BYTECODE_API_SCAN_ERROR",
                FindingSeverity.WARNING,
                ":bytecode-api scan error: " + t.getClass().getSimpleName() + ": " + t.getMessage()
            ));
            return;
        }
        if (archiveSha256 != null && !archiveSha256.isEmpty()) {
            final String memKey = archiveSha256 + "|" + snapshotCacheKey(serverContracts);
            putSecurityCache(memKey, extractSecuritySummary(archiveSha256, report));
        }
        if (report == null || report.findings() == null || report.findings().isEmpty()) {
            return;
        }
        final boolean allowlisted = includeSecurityFindings && isSha256Allowlisted(archiveSha256);
        final Set<String> dedupe = new LinkedHashSet<>();
        int added = 0;
        for (final CausalFinding cf : report.findings()) {
            if (cf == null) {
                continue;
            }
            if (!includeSecurityFindings
                && (cf.kind() == FindingKind.CAUSAL_MALICIOUS_BACKDOOR
                    || cf.kind() == FindingKind.CAUSAL_SECURITY_VULNERABILITY)) {
                continue;
            }
            if (cf.kind() != FindingKind.CAUSAL_MALICIOUS_BACKDOOR && added >= MAX_CAUSAL_FINDINGS_PER_JAR) {
                continue;
            }
            final PreflightFinding mapped = mapCausalFinding(archivePath, cf, archiveSha256, allowlisted);
            if (mapped == null) {
                continue;
            }
            final String key = mapped.code() + "|" + cf.entryPointSymbol();
            if (dedupe.add(key)) {
                findings.add(mapped);
                added++;
            }
        }
    }

    static PreflightFinding mapCausalFinding(final Path archivePath, final CausalFinding cf) {
        return mapCausalFinding(archivePath, cf, "", false);
    }

    static PreflightFinding mapCausalFinding(
        final Path archivePath,
        final CausalFinding cf,
        final String archiveSha256,
        final boolean allowlisted
    ) {
        final FindingKind kind = cf.kind();
        final String code;
        final FindingSeverity severity;
        String suffix = "";
        switch (kind) {
            case CAUSAL_MALICIOUS_BACKDOOR -> {
                code = extractSecurityRuleCode(cf, CODE_SECURITY_MALICIOUS_BACKDOOR);
                if (allowlisted) {
                    LOGGER.warn(
                        "[GoldLeaf Security Preflight] Archive {} matched {} at {} but is exempted via diagnostics.plugin-security-allowlist-sha256 (sha256={}, S-004).",
                        archivePath.getFileName() != null ? archivePath.getFileName() : archivePath,
                        code,
                        cf.entryPointSymbol(),
                        archiveSha256
                    );
                    severity = FindingSeverity.INFO;
                    suffix = " [ALLOWLISTED sha256=" + archiveSha256 + "]";
                } else {
                    severity = cf.confidenceTier() == ConfidenceTier.CONFIRMED
                        ? FindingSeverity.CRITICAL
                        : FindingSeverity.WARNING;
                    if (archiveSha256 != null && !archiveSha256.isEmpty()) {
                        suffix = " [sha256=" + archiveSha256 + "]";
                    }
                }
            }
            case CAUSAL_SECURITY_VULNERABILITY -> {
                code = extractSecurityRuleCode(cf, CODE_SECURITY_VULNERABILITY);
                severity = FindingSeverity.WARNING;
            }
            case CAUSAL_ASYNC_MAIN_THREAD_SINK -> {
                code = CODE_ASYNC_MAIN_THREAD_SINK;
                if (cf.adr044Bridged()) {
                    severity = FindingSeverity.INFO;
                    suffix = " [ADR-044 bridged]";
                } else {
                    severity = cf.confidenceTier() == ConfidenceTier.CONFIRMED
                        ? FindingSeverity.CRITICAL
                        : FindingSeverity.WARNING;
                }
            }
            case CAUSAL_SYNC_MAIN_THREAD_IO -> {
                code = CODE_SYNC_MAIN_THREAD_IO;
                severity = FindingSeverity.WARNING;
            }
            case CAUSAL_UNMANAGED_THREAD_SPAWN -> {
                code = CODE_UNMANAGED_THREAD_SPAWN;
                severity = FindingSeverity.WARNING;
            }
            case CAUSAL_UNCLOSED_RESOURCE_LEAK -> {
                code = CODE_UNCLOSED_RESOURCE_LEAK;
                severity = FindingSeverity.WARNING;
            }
            case CAUSAL_SHARED_STATE_RACE -> {
                code = CODE_SHARED_STATE_RACE;
                severity = FindingSeverity.WARNING;
            }
            case CAUSAL_SWALLOWED_FAILURE -> {
                code = "SWALLOWED_FAILURE";
                severity = FindingSeverity.INFO;
            }
            default -> {
                return null;
            }
        }
        final String msg = "[" + cf.confidenceTier().badge() + "] "
            + cf.entryPointSymbol() + " -> " + cf.causalDefect() + suffix;
        return new PreflightFinding(archivePath, code, severity, msg);
    }
}
