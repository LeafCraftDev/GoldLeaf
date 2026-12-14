package dev.leafcraft.goldleaf.compat.intake;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic disk cache under {@code .goldleaf/compat-cache/} keyed by
 * {@code (jarSha256, minecraftVersion, compatSchemaVersion)} plus multi-release JAR entry
 * resolution up to runtime JDK 25 ({@code goldleaf-ADR-044} §4, §10.2, {@code COMPAT-04},
 * {@code COMPAT-08}).
 */
public final class CompatIntakeCache {

    public static final String DEFAULT_CACHE_DIR_NAME = ".goldleaf/compat-cache";
    public static final String COMPAT_SCHEMA_VERSION = "adr044-v2";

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
