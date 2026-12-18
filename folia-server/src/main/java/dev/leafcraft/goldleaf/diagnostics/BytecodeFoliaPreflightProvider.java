package dev.leafcraft.goldleaf.diagnostics;

import dev.leafcraft.goldleaf.compat.intake.CompatIntakeCache;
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
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 zero-classloading Folia compatibility preflight scanner ({@code goldleaf-ADR-001} Stage 5,
 * {@code goldleaf-ADR-007} §2.1).
 *
 * <p>Inspects plugin archive descriptors ({@code plugin.yml} / {@code paper-plugin.yml}) and raw
 * {@code .class} bytecode on the off-thread bootstrap executor ({@code S-005}) without creating
 * classloaders or triggering static initializers. Combines Folia descriptor/API checks with
 * {@code :bytecode-api}'s {@link BytecodeCausalGraphScanner#scanJar(Path)} (covering
 * {@code BytecodeParityAnalyzers} sync tick-thread I/O contagion, unmanaged thread/executor spawns,
 * unclosed resource leaks, shared-state races, and {@code BytecodeCweAnalyzers} checks).</p>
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
    public static final String BUNDLED_OWNERSHIP_SNAPSHOT_RESOURCE = "META-INF/goldleaf/server-ownership-contracts.bin";

    private static final int MAX_CLASS_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CAUSAL_FINDINGS_PER_JAR = 32;
    private static final int MAX_REPORT_CACHE_ENTRIES = 512;
    private static final ConcurrentHashMap<String, CompatStaticAnalysisReport> REPORT_CACHE_BY_SHA256 =
        new ConcurrentHashMap<>();
    private static final Object SNAPSHOT_LOCK = new Object();
    private static volatile boolean bundledSnapshotAttempted;
    private static volatile ServerOwnershipSnapshot bundledSnapshot;
    private static volatile ServerOwnershipSnapshot overrideSnapshot;
    private static volatile CompatIntakeCache defaultDiskCache;
    private static final BytecodeFoliaPreflightProvider INSTANCE = new BytecodeFoliaPreflightProvider();

    public record ArchiveClassification(
        CompatStaticAnalysisReport report,
        boolean cacheHit,
        long elapsedNanos
    ) {
    }

    public static BytecodeFoliaPreflightProvider instance() {
        return INSTANCE;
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
    }

    @Override
    public List<PreflightFinding> inspectArchive(final Path archivePath) throws IOException {
        final List<PreflightFinding> findings = new ArrayList<>();
        boolean declaredFoliaSupported = false;
        boolean hasPluginDescriptor = false;
        boolean foundBukkitScheduler = false;
        boolean foundSyncChunkLoad = false;
        String schedulerCaller = null;
        String syncChunkCaller = null;

        try (ZipFile zip = new ZipFile(archivePath.toFile())) {
            final ZipEntry paperPluginYml = zip.getEntry("paper-plugin.yml");
            final ZipEntry pluginYml = zip.getEntry("plugin.yml");
            if (paperPluginYml != null) {
                hasPluginDescriptor = true;
                declaredFoliaSupported |= descriptorDeclaresFoliaSupported(zip, paperPluginYml);
            }
            if (pluginYml != null) {
                hasPluginDescriptor = true;
                declaredFoliaSupported |= descriptorDeclaresFoliaSupported(zip, pluginYml);
            }

            final Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements() && !(foundBukkitScheduler && foundSyncChunkLoad)) {
                final ZipEntry entry = entries.nextElement();
                final String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                if (entry.getSize() > MAX_CLASS_BYTES) {
                    continue;
                }
                final byte[] classBytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    classBytes = in.readNBytes(MAX_CLASS_BYTES);
                }
                final BytecodeScanResult scan = scanClassBytes(classBytes);
                if (!foundBukkitScheduler && scan.usesBukkitScheduler) {
                    foundBukkitScheduler = true;
                    schedulerCaller = name;
                }
                if (!foundSyncChunkLoad && scan.usesSyncChunkLoad) {
                    foundSyncChunkLoad = true;
                    syncChunkCaller = name;
                }
            }
        }

        final CompatStaticAnalysisReport compatReport = classifyArchive(archivePath);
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

        appendBytecodeApiFindings(archivePath, findings);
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
        Objects.requireNonNull(archivePath, "archivePath");
        final long startNanos = System.nanoTime();
        final ServerOwnershipSnapshot serverContracts = activeOwnershipSnapshot();
        final String snapshotKey = snapshotCacheKey(serverContracts);
        final String sha256;
        try {
            sha256 = computeSha256Hex(archivePath);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("Failed computing SHA-256 for plugin archive {} (failing closed per S-004)", archivePath, ex);
            final CompatStaticAnalysisReport fallback = CompatStaticAnalyzer.analyzeJar(archivePath, serverContracts);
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
        final CompatStaticAnalysisReport computed = CompatStaticAnalyzer.analyzeJar(archivePath, serverContracts);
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
        final List<PreflightFinding> findings
    ) {
        final CausalGraphReport report;
        try {
            report = BytecodeCausalGraphScanner.scanJar(archivePath);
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
        if (report == null || report.findings() == null || report.findings().isEmpty()) {
            return;
        }
        final Set<String> dedupe = new LinkedHashSet<>();
        int added = 0;
        for (final CausalFinding cf : report.findings()) {
            if (cf == null || added >= MAX_CAUSAL_FINDINGS_PER_JAR) {
                break;
            }
            final PreflightFinding mapped = mapCausalFinding(archivePath, cf);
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
        final FindingKind kind = cf.kind();
        final String code;
        final FindingSeverity severity;
        String suffix = "";
        switch (kind) {
            case CAUSAL_ASYNC_MAIN_THREAD_SINK -> {
                code = CODE_ASYNC_MAIN_THREAD_SINK;
                if (isOnlyAdr044BridgedSchedulerSink(cf.causalDefect())) {
                    severity = FindingSeverity.INFO;
                    suffix = " [ADR-044 bridged via AffinitySchedulerBridge]";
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

    /**
     * Reconciles {@code BytecodeCausalGraphScanner} legacy Folia {@code BukkitScheduler} sinks
     * against GoldLeaf's active {@code goldleaf-ADR-044} {@code AffinitySchedulerBridge} so
     * bridged scheduler calls are reported as {@code INFO} while genuine unbridged async
     * world/chunk/entity mutators remain {@code CRITICAL}.
     */
    private static boolean isOnlyAdr044BridgedSchedulerSink(final String causalDefect) {
        if (causalDefect == null || causalDefect.isEmpty()) {
            return false;
        }
        final int open = causalDefect.indexOf('[');
        final int close = causalDefect.indexOf(']', open + 1);
        if (open < 0 || close <= open + 1) {
            return false;
        }
        final String[] sinks = causalDefect.substring(open + 1, close).split(",");
        boolean sawSchedulerSink = false;
        for (final String rawSink : sinks) {
            final String sink = rawSink.trim();
            if (sink.isEmpty()) {
                continue;
            }
            if (sink.startsWith("BukkitScheduler#")
                || sink.startsWith("BukkitRunnable#")
                || "Bukkit#getScheduler".equals(sink)
                || "Server#getScheduler".equals(sink)) {
                sawSchedulerSink = true;
            } else {
                return false;
            }
        }
        return sawSchedulerSink;
    }

    private static boolean descriptorDeclaresFoliaSupported(final ZipFile zip, final ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            final String text = new String(in.readNBytes(65536), StandardCharsets.UTF_8);
            for (final String rawLine : text.split("\\R")) {
                final String line = rawLine.trim();
                if (line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("folia-supported:")) {
                    final String value = line.substring("folia-supported:".length()).trim();
                    if ("true".equalsIgnoreCase(value) || "'true'".equalsIgnoreCase(value) || "\"true\"".equalsIgnoreCase(value)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static BytecodeScanResult scanClassBytes(final byte[] classBytes) {
        final BytecodeScanResult result = new BytecodeScanResult();
        final ClassReader reader = new ClassReader(classBytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                final int access,
                final String name,
                final String descriptor,
                final String signature,
                final String[] exceptions
            ) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                        final int opcode,
                        final String owner,
                        final String methodName,
                        final String methodDescriptor,
                        final boolean isInterface
                    ) {
                        if (("org/bukkit/Bukkit".equals(owner) || "org/bukkit/Server".equals(owner))
                            && "getScheduler".equals(methodName)) {
                            result.usesBukkitScheduler = true;
                        } else if ("org/bukkit/World".equals(owner) && "getChunkAt".equals(methodName)) {
                            result.usesSyncChunkLoad = true;
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return result;
    }

    private static final class BytecodeScanResult {
        boolean usesBukkitScheduler;
        boolean usesSyncChunkLoad;
    }
}
