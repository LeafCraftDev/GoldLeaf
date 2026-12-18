package dev.leafcraft.goldleaf.compat.intake;

import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.ClusterCompatibility;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatDiagnostic;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatTier;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.DeviationCode;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.HardeningFieldCandidate;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.OwnershipCausalDiagnostic;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deterministic disk cache under {@code .goldleaf/compat-cache/} keyed by
 * {@code (jarSha256, minecraftVersion, compatSchemaVersion)} plus multi-release JAR entry
 * resolution up to runtime JDK 25 ({@code goldleaf-ADR-044} §4, §10.2, {@code COMPAT-04},
 * {@code COMPAT-08}).
 */
public final class CompatIntakeCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(CompatIntakeCache.class);
    public static final String DEFAULT_CACHE_DIR_NAME = ".goldleaf/compat-cache";
    public static final String COMPAT_SCHEMA_VERSION = "adr044-v4";
    private static final byte[] REPORT_MAGIC = new byte[]{'G', 'L', 'A', 'R'};
    private static final short REPORT_CODEC_VERSION = 1;
    private static final ExecutorService OFF_TICK_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "GoldLeaf-Compat-Cache-IO");
        t.setDaemon(true);
        return t;
    });

    private final Path cacheRoot;
    private final String minecraftVersion;
    private final String schemaVersion;

    public CompatIntakeCache(final Path serverRoot, final String minecraftVersion) {
        this(serverRoot.resolve(DEFAULT_CACHE_DIR_NAME), minecraftVersion, COMPAT_SCHEMA_VERSION);
    }

    public CompatIntakeCache(
        final Path cacheRoot,
        final String minecraftVersion,
        final String schemaVersion
    ) {
        this.cacheRoot = Objects.requireNonNull(cacheRoot, "cacheRoot");
        this.minecraftVersion = sanitizeKeySegment(Objects.requireNonNull(minecraftVersion, "minecraftVersion"));
        this.schemaVersion = sanitizeKeySegment(Objects.requireNonNull(schemaVersion, "schemaVersion"));
    }

    public Path cacheRoot() {
        return this.cacheRoot;
    }

    public String minecraftVersion() {
        return this.minecraftVersion;
    }

    public String schemaVersion() {
        return this.schemaVersion;
    }

    public Path resolveClassCachePath(final String jarSha256, final String internalClassName) {
        Objects.requireNonNull(jarSha256, "jarSha256");
        Objects.requireNonNull(internalClassName, "internalClassName");
        final String safeName = internalClassName.replace('/', '_').replace('\\', '_');
        return this.cacheRoot
            .resolve(this.minecraftVersion + "_" + this.schemaVersion)
            .resolve(sanitizeKeySegment(jarSha256))
            .resolve(safeName + ".class");
    }

    public byte @Nullable [] getCachedClass(final String jarSha256, final String internalClassName) {
        final Path p = resolveClassCachePath(jarSha256, internalClassName);
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            return Files.readAllBytes(p);
        } catch (final IOException ignored) {
            return null;
        }
    }

    public void putCachedClass(
        final String jarSha256,
        final String internalClassName,
        final byte[] verifiedClassBytes
    ) throws IOException {
        Objects.requireNonNull(verifiedClassBytes, "verifiedClassBytes");
        final Path target = resolveClassCachePath(jarSha256, internalClassName);
        Files.createDirectories(target.getParent());
        final Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, verifiedClassBytes);
        Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Resolves the disk path for a persisted first-load {@link CompatStaticAnalysisReport}
     * keyed by {@code (jarSha256, minecraftVersion, schemaVersion, snapshotKey)}.
     */
    public Path resolveAnalysisReportPath(final String jarSha256, final String snapshotKey) {
        Objects.requireNonNull(jarSha256, "jarSha256");
        Objects.requireNonNull(snapshotKey, "snapshotKey");
        return this.cacheRoot
            .resolve(this.minecraftVersion + "_" + this.schemaVersion)
            .resolve(sanitizeKeySegment(jarSha256))
            .resolve("analysis-" + sanitizeKeySegment(snapshotKey) + ".bin");
    }

    /**
     * Reads and integrity-verifies a cached first-load {@link CompatStaticAnalysisReport}.
     * Fails closed ({@code S-004}) to {@code null} with a warning on any checksum or codec error.
     */
    public @Nullable CompatStaticAnalysisReport getCachedAnalysisReport(
        final String jarSha256,
        final String snapshotKey
    ) {
        final Path path = resolveAnalysisReportPath(jarSha256, snapshotKey);
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            final byte[] raw = Files.readAllBytes(path);
            return decodeAnalysisReport(raw);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("Corrupt or unreadable cached plugin analysis report {} (failing closed per S-004)", path, ex);
            return null;
        }
    }

    /**
     * Atomically writes a first-load {@link CompatStaticAnalysisReport} with SHA-256 checksum
     * verification via temp file + POSIX {@code ATOMIC_MOVE} ({@code S-004}).
     *
     * <p>When invoked on a Folia {@code TickThread} ({@code S-005}, {@code DSN-1}), automatically
     * offloads the write asynchronously onto {@link #OFF_TICK_IO_EXECUTOR} so region tick threads
     * never perform blocking filesystem I/O.</p>
     */
    public void putCachedAnalysisReportOffTick(
        final String jarSha256,
        final String snapshotKey,
        final CompatStaticAnalysisReport report
    ) {
        Objects.requireNonNull(report, "report");
        if (isCurrentThreadTickThread()) {
            OFF_TICK_IO_EXECUTOR.execute(() -> {
                try {
                    putCachedAnalysisReport(jarSha256, snapshotKey, report);
                } catch (final IOException | RuntimeException ex) {
                    LOGGER.warn("Async disk persistence failed for plugin analysis report {} (S-004)", jarSha256, ex);
                }
            });
            return;
        }
        try {
            putCachedAnalysisReport(jarSha256, snapshotKey, report);
        } catch (final IOException | RuntimeException ex) {
            LOGGER.warn("Failed persisting first-load plugin analysis report {} (S-004)", jarSha256, ex);
        }
    }

    public void putCachedAnalysisReport(
        final String jarSha256,
        final String snapshotKey,
        final CompatStaticAnalysisReport report
    ) throws IOException {
        Objects.requireNonNull(report, "report");
        final byte[] encoded = encodeAnalysisReport(report);
        final Path target = resolveAnalysisReportPath(jarSha256, snapshotKey);
        Files.createDirectories(target.getParent());
        final Path tmp = target.resolveSibling(target.getFileName() + "." + Thread.currentThread().threadId() + ".tmp");
        try {
            Files.write(tmp, encoded);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException cleanupEx) {
                ex.addSuppressed(cleanupEx);
            }
            throw ex;
        }
    }

    private static boolean isCurrentThreadTickThread() {
        try {
            return ca.spottedleaf.moonrise.common.util.TickThread.isTickThread();
        } catch (final LinkageError ignored) {
            return false;
        }
    }

    private static byte[] encodeAnalysisReport(final CompatStaticAnalysisReport r) throws IOException {
        final ByteArrayOutputStream payloadOut = new ByteArrayOutputStream(1024);
        try (DataOutputStream out = new DataOutputStream(payloadOut)) {
            out.writeUTF(r.artifactName());
            out.writeBoolean(r.declaredFoliaSupported());
            out.writeUTF(r.compatTier().name());
            out.writeUTF(r.clusterCompatibility().name());
            out.writeInt(r.deviationCodes().size());
            for (final DeviationCode dc : r.deviationCodes()) {
                out.writeUTF(dc.name());
            }
            out.writeInt(r.diagnostics().size());
            for (final CompatDiagnostic d : r.diagnostics()) {
                out.writeUTF(d.code());
                out.writeUTF(d.severity());
                out.writeUTF(d.className());
                out.writeUTF(d.memberName());
                out.writeUTF(d.message());
            }
            out.writeInt(r.safeInterfaceCollections().size());
            for (final HardeningFieldCandidate h : r.safeInterfaceCollections()) {
                out.writeUTF(h.ownerClass());
                out.writeUTF(h.fieldName());
                out.writeUTF(h.fieldDescriptor());
                out.writeUTF(h.recommendedAdapter());
            }
            writeStringList(out, r.escalatedCollectionFields());
            writeStringList(out, r.cancellableEventHandlers());
            out.writeBoolean(r.usesVersionedCraftBukkit());
            out.writeBoolean(r.usesBukkitScheduler());
            out.writeBoolean(r.usesSyncTeleport());
            out.writeBoolean(r.usesReflection());
            out.writeBoolean(r.usesUnsafeOrJni());
            out.writeBoolean(r.autoDisableAiBitmaskGate());
            out.writeBoolean(r.corruptArchive());
            out.writeInt(r.ownershipDiagnostics().size());
            for (final OwnershipCausalDiagnostic od : r.ownershipDiagnostics()) {
                out.writeUTF(od.code());
                out.writeUTF(od.severity());
                out.writeUTF(od.entrypoint());
                writeStringList(out, od.callChain());
                out.writeUTF(od.targetServerMethod());
                out.writeUTF(od.bridgeStatus());
                out.writeUTF(od.message());
            }
        }
        final byte[] payload = payloadOut.toByteArray();
        final byte[] sha256 = newSha256().digest(payload);
        final ByteArrayOutputStream frameOut = new ByteArrayOutputStream(4 + 2 + 32 + 4 + payload.length);
        try (DataOutputStream out = new DataOutputStream(frameOut)) {
            out.write(REPORT_MAGIC);
            out.writeShort(REPORT_CODEC_VERSION);
            out.write(sha256);
            out.writeInt(payload.length);
            out.write(payload);
        }
        return frameOut.toByteArray();
    }

    private static CompatStaticAnalysisReport decodeAnalysisReport(final byte[] raw) throws IOException {
        if (raw.length < 4 + 2 + 32 + 4) {
            throw new IOException("Truncated analysis report header (" + raw.length + " bytes)");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            final byte[] magic = in.readNBytes(4);
            if (!Arrays.equals(REPORT_MAGIC, magic)) {
                throw new IOException("Invalid analysis report magic header");
            }
            final short version = in.readShort();
            if (version != REPORT_CODEC_VERSION) {
                throw new IOException("Unsupported analysis report codec version: " + version);
            }
            final byte[] expectedSha = in.readNBytes(32);
            final int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > 32 * 1024 * 1024) {
                throw new IOException("Invalid analysis report payload length: " + payloadLen);
            }
            final byte[] payload = in.readNBytes(payloadLen);
            if (payload.length != payloadLen) {
                throw new IOException("Truncated analysis report payload");
            }
            final byte[] actualSha = newSha256().digest(payload);
            if (!Arrays.equals(expectedSha, actualSha)) {
                throw new IOException("SHA-256 checksum mismatch on cached analysis report");
            }
            try (DataInputStream pin = new DataInputStream(new ByteArrayInputStream(payload))) {
                final String artifactName = pin.readUTF();
                final boolean declaredFolia = pin.readBoolean();
                final CompatTier tier = CompatTier.valueOf(pin.readUTF());
                final ClusterCompatibility cluster = ClusterCompatibility.valueOf(pin.readUTF());
                final int devCount = pin.readInt();
                final Set<DeviationCode> deviations = EnumSet.noneOf(DeviationCode.class);
                for (int i = 0; i < devCount; i++) {
                    deviations.add(DeviationCode.valueOf(pin.readUTF()));
                }
                final int diagCount = pin.readInt();
                final List<CompatDiagnostic> diags = new ArrayList<>(diagCount);
                for (int i = 0; i < diagCount; i++) {
                    diags.add(new CompatDiagnostic(
                        pin.readUTF(), pin.readUTF(), pin.readUTF(), pin.readUTF(), pin.readUTF()
                    ));
                }
                final int hardCount = pin.readInt();
                final List<HardeningFieldCandidate> hard = new ArrayList<>(hardCount);
                for (int i = 0; i < hardCount; i++) {
                    hard.add(new HardeningFieldCandidate(
                        pin.readUTF(), pin.readUTF(), pin.readUTF(), pin.readUTF()
                    ));
                }
                final List<String> escalated = readStringList(pin);
                final List<String> cancellable = readStringList(pin);
                final boolean usesVersionedCb = pin.readBoolean();
                final boolean usesBukkitScheduler = pin.readBoolean();
                final boolean usesSyncTeleport = pin.readBoolean();
                final boolean usesReflection = pin.readBoolean();
                final boolean usesUnsafeOrJni = pin.readBoolean();
                final boolean autoDisableAi = pin.readBoolean();
                final boolean corrupt = pin.readBoolean();
                final int ownCount = pin.readInt();
                final List<OwnershipCausalDiagnostic> ownDiags = new ArrayList<>(ownCount);
                for (int i = 0; i < ownCount; i++) {
                    ownDiags.add(new OwnershipCausalDiagnostic(
                        pin.readUTF(), pin.readUTF(), pin.readUTF(), readStringList(pin),
                        pin.readUTF(), pin.readUTF(), pin.readUTF()
                    ));
                }
                return new CompatStaticAnalysisReport(
                    artifactName, declaredFolia, tier, cluster, deviations, diags, hard,
                    escalated, cancellable, usesVersionedCb, usesBukkitScheduler, usesSyncTeleport,
                    usesReflection, usesUnsafeOrJni, autoDisableAi, corrupt, ownDiags
                );
            }
        }
    }

    private static void writeStringList(final DataOutputStream out, final List<String> list) throws IOException {
        out.writeInt(list.size());
        for (final String s : list) {
            out.writeUTF(s);
        }
    }

    private static List<String> readStringList(final DataInputStream in) throws IOException {
        final int count = in.readInt();
        final List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(in.readUTF());
        }
        return out;
    }

    public static String sha256Hex(final Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        final MessageDigest digest = newSha256();
        try (InputStream in = Files.newInputStream(file)) {
            final byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String sha256Hex(final byte[] bytes) {
        final MessageDigest digest = newSha256();
        return HexFormat.of().formatHex(digest.digest(bytes));
    }

    /**
     * Resolves a class entry inside a standard or multi-release JAR ({@code META-INF/versions/<N>/...})
     * up to the active runtime JVM feature version (JDK 25).
     */
    public static byte @Nullable [] readMultiReleaseClassBytes(
        final Path jarPath,
        final String internalClassName
    ) throws IOException {
        return readMultiReleaseClassBytes(jarPath, internalClassName, Runtime.version().feature());
    }

    public static byte @Nullable [] readMultiReleaseClassBytes(
        final Path jarPath,
        final String internalClassName,
        final int targetFeatureVersion
    ) throws IOException {
        final String entryPath = internalClassName + ".class";
        try (JarFile jar = new JarFile(jarPath.toFile(), false, java.util.zip.ZipFile.OPEN_READ,
            Runtime.Version.parse(Integer.toString(targetFeatureVersion)))) {
            final JarEntry entry = jar.getJarEntry(entryPath);
            if (entry == null) {
                return null;
            }
            try (InputStream in = jar.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String sanitizeKeySegment(final String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
