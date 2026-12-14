package dev.leafcraft.goldleaf.nativeaccel;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;

/**
 * Shared loader and unrecognized-architecture source-compile fallback for GoldLeaf Tier 1
 * native libraries ({@code goldleaf-ADR-028}, {@code goldleaf-ADR-029}).
 *
 * <p>Resolution order:
 * <ol>
 *   <li>Bundled precompiled binary at {@code /META-INF/native/<os>-<arch>/<libFileName>}
 *       extracted to a deterministic SHA-256 cache directory (Windows locked-DLL safe).</li>
 *   <li>On unrecognized architectures (e.g. {@code arm64}/{@code aarch64}, {@code riscv64},
 *       macOS) or when no prebuilt binary exists for the host, compiles the bundled portable C11
 *       sources under {@code /META-INF/native/src/<libName>/} using host {@code gcc} or
 *       {@code clang}, caching the compiled shared library by SHA-256 of sources + platform +
 *       compiler so subsequent restarts load in {@code < 1 ms}.</li>
 *   <li>Fails closed ({@code null}) with an explicit {@code WARNING} when neither a prebuilt
 *       binary nor a working C compiler is available ({@code S-004}).</li>
 * </ol>
 *
 * @governedBy goldleaf-ADR-028, goldleaf-ADR-029
 * @trace S-002, S-004, S-005
 */
public final class NativeLibraryFallbackCompiler {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final long COMPILE_TIMEOUT_SEC = 120L;
    private static final Set<PosixFilePermission> OWNER_ONLY_DIR_PERMS =
        PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_ONLY_FILE_PERMS =
        PosixFilePermissions.fromString("rwx------");
    private static volatile Path fallbackPrivateTempCacheRoot;

    private NativeLibraryFallbackCompiler() {
    }

    public static String normalizeOs(final String osName) {
        final String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            return "linux";
        }
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "macos";
        }
        return sanitizeToken(os, "unknown");
    }

    public static String normalizeArch(final String osArch) {
        final String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT).trim();
        return switch (arch) {
            case "amd64", "x86_64", "x64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            case "riscv64", "riscv" -> "riscv64";
            default -> sanitizeToken(arch, "unknown");
        };
    }

    public static String sharedLibraryFileName(final String libraryBaseName, final String osName) {
        final String normOs = normalizeOs(osName);
        if ("windows".equals(normOs)) {
            return libraryBaseName + ".dll";
        }
        if ("macos".equals(normOs)) {
            return "lib" + libraryBaseName + ".dylib";
        }
        return "lib" + libraryBaseName + ".so";
    }

    public static String resolveBundledResourcePath(
        final String libraryBaseName,
        final String osName,
        final String osArch
    ) {
        final String normOs = normalizeOs(osName);
        final String normArch = normalizeArch(osArch);
        if ("unknown".equals(normOs) || "unknown".equals(normArch)) {
            return null;
        }
        return "/META-INF/native/" + normOs + "-" + normArch + "/" + sharedLibraryFileName(libraryBaseName, osName);
    }

    @FunctionalInterface
    public interface LibraryLoader<T> {
        T load(Path libraryPath) throws IOException;
    }

    public record LoadedLibrary<T>(Path path, T handle, boolean compiledFromSource) {
    }

    /**
     * Extracts the bundled precompiled binary for the host OS/arch into the deterministic cache,
     * or returns {@code null} if no prebuilt resource is bundled for this platform.
     */
    public static Path extractBundledPrebuilt(
        final String libraryBaseName,
        final Class<?> resourceAnchor,
        final String osName,
        final String osArch,
        final Path cacheRoot
    ) throws IOException {
        final String resourcePath = resolveBundledResourcePath(libraryBaseName, osName, osArch);
        if (resourcePath != null) {
            try (InputStream in = resourceAnchor.getResourceAsStream(resourcePath)) {
                if (in != null) {
                    final byte[] bytes = in.readAllBytes();
                    final String fileName = resourcePath.substring(resourcePath.lastIndexOf('/') + 1);
                    return extractToPrivateCache(cacheRoot, bytes, fileName);
                }
            }
        }
        return null;
    }

    /**
     * Loads a bundled precompiled native library using {@code loader}, automatically retrying by
     * compiling the bundled C11 sources when the prebuilt fails to load with
     * {@link UnsatisfiedLinkError} (for example, on older glibc or musl Linux distributions).
     */
    public static <T> LoadedLibrary<T> loadWithSourceFallback(
        final String libraryBaseName,
        final Class<?> resourceAnchor,
        final String osName,
        final String osArch,
        final LibraryLoader<T> loader
    ) throws IOException {
        return loadWithSourceFallback(libraryBaseName, resourceAnchor, osName, osArch, defaultCacheRoot(), loader);
    }

    public static <T> LoadedLibrary<T> loadWithSourceFallback(
        final String libraryBaseName,
        final Class<?> resourceAnchor,
        final String osName,
        final String osArch,
        final Path cacheRoot,
        final LibraryLoader<T> loader
    ) throws IOException {
        if (loader == null) {
            throw new IllegalArgumentException("loader must not be null");
        }
        final Path prebuilt = extractBundledPrebuilt(libraryBaseName, resourceAnchor, osName, osArch, cacheRoot);
        if (prebuilt != null) {
            try {
                final T handle = loader.load(prebuilt);
                if (handle != null) {
                    return new LoadedLibrary<>(prebuilt, handle, false);
                }
            } catch (final UnsatisfiedLinkError ule) {
                if (Boolean.getBoolean("goldleaf.native.disableSourceFallback")) {
                    throw ule;
                }
                LOGGER.warn(
                    "[GoldLeafNative S-004] Precompiled {} binary {} failed to load on {}/{} ({}); retrying by compiling bundled C11 sources.",
                    libraryBaseName, prebuilt, osName, osArch, ule.getMessage()
                );
            }
        }
        if (Boolean.getBoolean("goldleaf.native.disableSourceFallback")) {
            return null;
        }
        final Path compiled = compileFromBundledSources(libraryBaseName, resourceAnchor, osName, osArch, cacheRoot);
        if (compiled == null) {
            return null;
        }
        final T handle = loader.load(compiled);
        return handle == null ? null : new LoadedLibrary<>(compiled, handle, true);
    }

    /**
     * Resolves a bundled precompiled binary for the host OS/arch, falling back to compiling
     * bundled portable C11 sources via host {@code gcc} or {@code clang} on unrecognized
     * architectures.
     */
    public static Path resolveOrCompile(
        final String libraryBaseName,
        final Class<?> resourceAnchor,
        final String osName,
        final String osArch
    ) throws IOException {
        final Path cacheRoot = defaultCacheRoot();
        final Path prebuilt = extractBundledPrebuilt(libraryBaseName, resourceAnchor, osName, osArch, cacheRoot);
        if (prebuilt != null) {
            return prebuilt;
        }
        if (Boolean.getBoolean("goldleaf.native.disableSourceFallback")) {
            return null;
        }
        return compileFromBundledSources(libraryBaseName, resourceAnchor, osName, osArch, cacheRoot);
    }

    /**
     * Compiles bundled C11 sources from {@code /META-INF/native/src/<libraryBaseName>/manifest.txt}
     * using host {@code gcc} or {@code clang} and stores the result in a content-addressed cache.
     */
    public static Path compileFromBundledSources(
        final String libraryBaseName,
        final Class<?> resourceAnchor,
        final String osName,
        final String osArch,
        final Path cacheRoot
    ) throws IOException {
        final String srcPrefix = "/META-INF/native/src/" + libraryBaseName + "/";
        final String manifestText;
        try (InputStream in = resourceAnchor.getResourceAsStream(srcPrefix + "manifest.txt")) {
            if (in == null) {
                return null;
            }
            manifestText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        final String compiler = resolveHostCompiler(osName);
        if (compiler == null) {
            LOGGER.warn(
                "[GoldLeafNative S-004] No precompiled {} binary for {}/{} and neither gcc nor clang was found on host; using pure-Java fallback.",
                libraryBaseName, osName, osArch
            );
            return null;
        }

        final List<String> headers = new ArrayList<>();
        final List<String> commonSources = new ArrayList<>();
        final List<String> avx2Sources = new ArrayList<>();
        final List<String> avx512Sources = new ArrayList<>();
        final List<String> neonSources = new ArrayList<>();
        final List<String> dualIsaSources = new ArrayList<>();
        final Map<String, byte[]> files = new LinkedHashMap<>();

        for (final String rawLine : manifestText.split("\n")) {
            final String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final int colon = line.indexOf(':');
            if (colon <= 0 || colon + 1 >= line.length()) {
                continue;
            }
            final String kind = line.substring(0, colon).trim();
            final String relPath = line.substring(colon + 1).trim();
            if (relPath.contains("..") || relPath.startsWith("/")) {
                continue;
            }
            try (InputStream in = resourceAnchor.getResourceAsStream(srcPrefix + relPath)) {
                if (in == null) {
                    LOGGER.warn("[GoldLeafNative S-004] Missing bundled source resource {}{}", srcPrefix, relPath);
                    return null;
                }
                files.put(relPath, in.readAllBytes());
            }
            switch (kind) {
                case "header" -> headers.add(relPath);
                case "common" -> commonSources.add(relPath);
                case "avx2" -> avx2Sources.add(relPath);
                case "avx512" -> avx512Sources.add(relPath);
                case "neon" -> neonSources.add(relPath);
                case "dual_isa" -> dualIsaSources.add(relPath);
                default -> {
                    // Ignore unknown manifest tag
                }
            }
        }
        if (commonSources.isEmpty()) {
            return null;
        }

        final String normOs = normalizeOs(osName);
        final String normArch = normalizeArch(osArch);
        final boolean isWindows = "windows".equals(normOs);
        final boolean isLinux = "linux".equals(normOs);
        final boolean isX86_64 = "x86_64".equals(normArch);
        final boolean isAarch64 = "aarch64".equals(normArch);
        final String libFileName = sharedLibraryFileName(libraryBaseName, osName);

        final String cacheHash = computeBuildHash(libraryBaseName, normOs, normArch, compiler, files);
        final Path safeCacheRoot = ensurePrivateCacheDirectory(cacheRoot);
        final Path cacheDir = ensurePrivateSubdirectory(safeCacheRoot, "src-" + cacheHash);
        final Path targetLib = cacheDir.resolve(libFileName);
        final Path digestFile = cacheDir.resolve(libFileName + ".sha256");
        if (isVerifiedCachedCompiledLib(targetLib, digestFile)) {
            return targetLib;
        }

        final Path workDir = createPrivateTempDir(cacheDir, ".build_");
        final long startNanos = System.nanoTime();
        try {
            for (final Map.Entry<String, byte[]> entry : files.entrySet()) {
                final Path dst = workDir.resolve(entry.getKey()).normalize();
                if (!dst.startsWith(workDir)) {
                    throw new IOException("Refusing path traversal in native source manifest: " + entry.getKey());
                }
                Files.createDirectories(dst.getParent());
                Files.write(dst, entry.getValue());
            }

            final List<Path> objectFiles = new ArrayList<>();
            int objSeq = 0;

            for (final String rel : commonSources) {
                final Path obj = workDir.resolve("obj_" + (objSeq++) + ".o");
                if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, SIMD_PORTABLE, List.of())) {
                    return null;
                }
                objectFiles.add(obj);
            }

            if (isX86_64) {
                for (final String rel : avx2Sources) {
                    final Path obj = workDir.resolve("obj_" + (objSeq++) + ".o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, SIMD_AVX2, List.of())) {
                        return null;
                    }
                    objectFiles.add(obj);
                }
                for (final String rel : avx512Sources) {
                    final Path obj = workDir.resolve("obj_" + (objSeq++) + ".o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, SIMD_AVX512, List.of())) {
                        return null;
                    }
                    objectFiles.add(obj);
                }
            } else if (isAarch64) {
                for (final String rel : neonSources) {
                    final Path obj = workDir.resolve("obj_" + (objSeq++) + ".o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, SIMD_PORTABLE, List.of())) {
                        return null;
                    }
                    objectFiles.add(obj);
                }
            }

            for (final String rel : dualIsaSources) {
                final Path scalarObj = workDir.resolve("obj_" + (objSeq++) + "_scalar.o");
                final List<String> scalarDefs = isAarch64
                    ? List.of("-DGL_VANILLA_ISA_SUFFIX=_scalar", "-DGL_FORCE_SCALAR")
                    : List.of("-DGL_VANILLA_ISA_SUFFIX=_scalar");
                if (!compileTranslationUnit(compiler, workDir.resolve(rel), scalarObj, isWindows, SIMD_PORTABLE, scalarDefs)) {
                    return null;
                }
                objectFiles.add(scalarObj);

                if (isX86_64) {
                    final Path avx2Obj = workDir.resolve("obj_" + (objSeq++) + "_avx2.o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), avx2Obj, isWindows, SIMD_AVX2, List.of("-DGL_VANILLA_ISA_SUFFIX=_avx2"))) {
                        return null;
                    }
                    objectFiles.add(avx2Obj);

                    final Path avx512Obj = workDir.resolve("obj_" + (objSeq++) + "_avx512.o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), avx512Obj, isWindows, SIMD_AVX512, List.of("-DGL_VANILLA_ISA_SUFFIX=_avx512"))) {
                        return null;
                    }
                    objectFiles.add(avx512Obj);
                } else if (isAarch64) {
                    final Path neonObj = workDir.resolve("obj_" + (objSeq++) + "_neon.o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), neonObj, isWindows, SIMD_PORTABLE, List.of("-DGL_VANILLA_ISA_SUFFIX=_neon"))) {
                        return null;
                    }
                    objectFiles.add(neonObj);
                }
            }

            final Path tmpLib = workDir.resolve(libFileName);
            final List<String> linkCmd = new ArrayList<>();
            linkCmd.add(compiler);
            linkCmd.add("-shared");
            if (isWindows) {
                linkCmd.add("-static-libgcc");
            } else {
                linkCmd.add("-fPIC");
            }
            for (final Path obj : objectFiles) {
                linkCmd.add(obj.toString());
            }
            linkCmd.add("-lm");
            if (!isWindows) {
                if ("goldleaf_native".equals(libraryBaseName)) {
                    linkCmd.add("-lpthread");
                    if (isLinux) {
                        linkCmd.add("-ldl");
                    }
                } else if (!"goldleaf_worldgen_vanilla".equals(libraryBaseName)) {
                    linkCmd.add("-lpthread");
                }
            }
            linkCmd.add("-o");
            linkCmd.add(tmpLib.toString());

            final ProcessResult linkRes = runProcess(linkCmd, workDir);
            if (linkRes.exitCode != 0) {
                LOGGER.warn(
                    "[GoldLeafNative S-004] Fallback link failed for {} ({}/{}, exit={}): {}",
                    libraryBaseName, normOs, normArch, linkRes.exitCode, linkRes.output.trim()
                );
                return null;
            }

            restrictOwnerOnlyIfPosix(tmpLib);
            final String builtSha256 = sha256Hex(tmpLib);
            try {
                Files.move(tmpLib, targetLib, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException ignored) {
                if (!isVerifiedCachedCompiledLib(targetLib, digestFile)) {
                    Files.move(tmpLib, targetLib, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            restrictOwnerOnlyIfPosix(targetLib);
            writeDigestFileAtomically(cacheDir, digestFile, builtSha256);
            LOGGER.info(
                "[GoldLeafNative] Compiled fallback {} for {}/{} using {} in {} ms (cached at {})",
                libraryBaseName, normOs, normArch, compiler,
                (System.nanoTime() - startNanos) / 1_000_000L, targetLib
            );
            return targetLib;
        } finally {
            deleteRecursiveQuietly(workDir);
        }
    }

    private static final int SIMD_PORTABLE = 0;
    private static final int SIMD_AVX2 = 1;
    private static final int SIMD_AVX512 = 2;

    private static boolean compileTranslationUnit(
        final String compiler,
        final Path srcPath,
        final Path objPath,
        final boolean isWindows,
        final int simdMode,
        final List<String> extraDefines
    ) throws IOException {
        final boolean isPortable = simdMode == SIMD_PORTABLE;
        final List<String> cmd = buildCompileArgs(compiler, srcPath, objPath, isWindows, simdMode, extraDefines, isPortable);
        ProcessResult res = runProcess(cmd, srcPath.getParent());
        if (res.exitCode != 0 && isPortable) {
            // Some cross/embedded gcc/clang toolchains (e.g. certain riscv64/arm64 builds) reject -march=native.
            final List<String> portableCmd = buildCompileArgs(compiler, srcPath, objPath, isWindows, SIMD_PORTABLE, extraDefines, false);
            res = runProcess(portableCmd, srcPath.getParent());
        }
        if (res.exitCode != 0) {
            LOGGER.warn(
                "[GoldLeafNative S-004] Fallback compile failed for {} (exit={}): {}",
                srcPath.getFileName(), res.exitCode, res.output.trim()
            );
            return false;
        }
        return true;
    }

    private static List<String> buildCompileArgs(
        final String compiler,
        final Path srcPath,
        final Path objPath,
        final boolean isWindows,
        final int simdMode,
        final List<String> extraDefines,
        final boolean useMarchNative
    ) {
        final List<String> cmd = new ArrayList<>();
        cmd.add(compiler);
        cmd.add("-std=c11");
        cmd.add("-O3");
        cmd.add("-ftree-vectorize");
        cmd.add("-ffp-contract=off");
        cmd.add("-fno-math-errno");
        cmd.add("-fno-trapping-math");
        if (!isWindows) {
            cmd.add("-fPIC");
            cmd.add("-fvisibility=hidden");
        }
        if (simdMode == SIMD_AVX512) {
            cmd.add("-mavx512f");
            cmd.add("-mavx512bw");
            cmd.add("-mavx512dq");
            cmd.add("-mavx512vl");
            cmd.add("-mavx512cd");
            cmd.add("-mbmi2");
            cmd.add("-mfma");
        } else if (simdMode == SIMD_AVX2) {
            cmd.add("-mavx2");
            cmd.add("-mbmi2");
            cmd.add("-mfma");
        } else if (useMarchNative) {
            cmd.add("-march=native");
        }
        if (extraDefines != null) {
            for (final String def : extraDefines) {
                if (def != null && !def.isBlank()) {
                    cmd.add(def);
                }
            }
        }
        cmd.add("-c");
        cmd.add(srcPath.toString());
        cmd.add("-o");
        cmd.add(objPath.toString());
        return cmd;
    }

    public static String resolveHostCompiler(final String osName) {
        final String explicit = System.getProperty("goldleaf.native.compiler");
        if (explicit != null && !explicit.isBlank()) {
            final Path p = Path.of(explicit.trim());
            return Files.isExecutable(p) ? p.toString() : null;
        }
        final boolean isWindows = "windows".equals(normalizeOs(osName));
        final List<String> candidates = new ArrayList<>();
        if (isWindows) {
            candidates.add("C:\\Program Files\\LLVM\\bin\\clang.exe");
            candidates.add("C:\\msys64\\ucrt64\\bin\\clang.exe");
            candidates.add("C:\\msys64\\ucrt64\\bin\\gcc.exe");
            candidates.add("C:\\msys64\\mingw64\\bin\\gcc.exe");
        } else {
            candidates.add("/usr/bin/gcc");
            candidates.add("/usr/bin/clang");
            candidates.add("/usr/local/bin/gcc");
            candidates.add("/usr/local/bin/clang");
        }
        final String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            final String sep = isWindows ? ";" : ":";
            final String[] names = isWindows ? new String[]{"clang.exe", "gcc.exe"} : new String[]{"gcc", "clang"};
            for (final String dir : pathEnv.split(java.util.regex.Pattern.quote(sep))) {
                if (!dir.isBlank()) {
                    for (final String name : names) {
                        candidates.add(dir + (isWindows ? "\\" : "/") + name);
                    }
                }
            }
        }
        for (final String candidate : candidates) {
            try {
                if (Files.isExecutable(Path.of(candidate))) {
                    return candidate;
                }
            } catch (final RuntimeException ignored) {
                // Ignore invalid PATH segment
            }
        }
        return null;
    }

    public static Path extractToDeterministicCache(final byte[] bytes, final String fileName) throws IOException {
        return extractToPrivateCache(defaultCacheRoot(), bytes, fileName);
    }

    static Path extractToPrivateCache(
        final Path cacheRoot,
        final byte[] bytes,
        final String fileName
    ) throws IOException {
        final byte[] expectedDigest;
        final String hash;
        try {
            expectedDigest = MessageDigest.getInstance("SHA-256").digest(bytes);
            hash = HexFormat.of().formatHex(expectedDigest).substring(0, 16);
        } catch (final NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
        final Path safeRoot = ensurePrivateCacheDirectory(cacheRoot);
        final Path cacheDir = ensurePrivateSubdirectory(safeRoot, hash);
        final Path target = cacheDir.resolve(fileName);
        if (isVerifiedExtractedFile(target, bytes.length, expectedDigest)) {
            return target;
        }
        final Path tmp = createPrivateTempFile(cacheDir, ".tmp_", "_" + fileName);
        try {
            Files.write(tmp, bytes);
            restrictOwnerOnlyIfPosix(tmp);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException ignored) {
                if (!isVerifiedExtractedFile(target, bytes.length, expectedDigest)) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            restrictOwnerOnlyIfPosix(target);
            if (!isVerifiedExtractedFile(target, bytes.length, expectedDigest)) {
                throw new IOException("Cached native library failed SHA-256 verification after extraction (S-004): " + target);
            }
            return target;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path defaultCacheRoot() {
        final String override = System.getProperty("goldleaf.native.cache.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim());
        }
        return Path.of(System.getProperty("user.dir", "."), ".goldleaf-native-cache");
    }

    private static boolean isPosixFs() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static Path ensurePrivateCacheDirectory(final Path preferredRoot) throws IOException {
        try {
            return createOrVerifyOwnerOnlyDir(preferredRoot);
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeafNative S-004] Refusing unsafe or unwritable native cache root {} ({}); falling back to private temp dir",
                preferredRoot,
                ex.getMessage()
            );
            Path fallback = fallbackPrivateTempCacheRoot;
            if (fallback != null && isSafePrivateDirectory(fallback)) {
                return fallback;
            }
            fallback = createPrivateTempDir(null, "goldleaf-native-cache-");
            fallbackPrivateTempCacheRoot = fallback;
            return fallback;
        }
    }

    private static Path ensurePrivateSubdirectory(final Path parent, final String childName) throws IOException {
        return createOrVerifyOwnerOnlyDir(parent.resolve(childName));
    }

    private static Path createOrVerifyOwnerOnlyDir(final Path dir) throws IOException {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Native cache path is a symlink or non-directory: " + dir);
            }
            if (isPosixFs()) {
                verifyPosixOwnerAndRestrictMode(dir);
            }
            return dir;
        }
        if (isPosixFs()) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR_PERMS));
            verifyPosixOwnerAndRestrictMode(dir);
        } else {
            Files.createDirectories(dir);
        }
        return dir;
    }

    private static boolean isSafePrivateDirectory(final Path dir) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(dir)
            || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!isPosixFs()) {
            return true;
        }
        try {
            verifyPosixOwnerAndRestrictMode(dir);
            return true;
        } catch (final IOException ex) {
            return false;
        }
    }

    private static void verifyPosixOwnerAndRestrictMode(final Path path) throws IOException {
        final String currentUser = System.getProperty("user.name");
        final String owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).getName();
        if (currentUser != null && !currentUser.isBlank() && owner != null && !owner.isBlank() && !currentUser.equals(owner)) {
            throw new IOException("Native cache directory owner mismatch (expected " + currentUser + ", got " + owner + "): " + path);
        }
        final Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (perms.contains(PosixFilePermission.GROUP_WRITE) || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
            Files.setPosixFilePermissions(path, OWNER_ONLY_DIR_PERMS);
            final Set<PosixFilePermission> updated = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (updated.contains(PosixFilePermission.GROUP_WRITE) || updated.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("Native cache directory remains group/world writable: " + path);
            }
        }
    }

    private static void restrictOwnerOnlyIfPosix(final Path file) throws IOException {
        if (isPosixFs()) {
            Files.setPosixFilePermissions(file, OWNER_ONLY_FILE_PERMS);
        }
    }

    private static Path resolveNonPosixFallbackParent() throws IOException {
        final String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            return createOrVerifyOwnerOnlyDir(Path.of(home, ".goldleaf-native-cache"));
        }
        throw new IOException("No private user-home directory available for native cache fallback");
    }

    private static Path createPrivateTempDir(final Path parent, final String prefix) throws IOException {
        if (isPosixFs()) {
            final var attr = PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR_PERMS);
            return parent != null ? Files.createTempDirectory(parent, prefix, attr) : Files.createTempDirectory(prefix, attr);
        }
        final Path safeParent = parent != null ? parent : resolveNonPosixFallbackParent();
        return Files.createTempDirectory(safeParent, prefix);
    }

    private static Path createPrivateTempFile(final Path parent, final String prefix, final String suffix) throws IOException {
        if (isPosixFs()) {
            final var attr = PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE_PERMS);
            return Files.createTempFile(parent, prefix, suffix, attr);
        }
        return Files.createTempFile(parent, prefix, suffix);
    }

    private static boolean isVerifiedExtractedFile(
        final Path target,
        final int expectedLength,
        final byte[] expectedSha256
    ) {
        try {
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || Files.size(target) != expectedLength) {
                return false;
            }
            if (isPosixFs()) {
                final Set<PosixFilePermission> perms = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
                if (perms.contains(PosixFilePermission.GROUP_WRITE) || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                    return false;
                }
            }
            return MessageDigest.isEqual(sha256File(target), expectedSha256);
        } catch (final IOException ex) {
            return false;
        }
    }

    private static boolean isVerifiedCachedCompiledLib(final Path targetLib, final Path digestFile) {
        try {
            if (!Files.exists(targetLib, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(targetLib)
                || !Files.isRegularFile(targetLib, LinkOption.NOFOLLOW_LINKS)
                || Files.size(targetLib) <= 0L
                || !Files.exists(digestFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(digestFile)
                || !Files.isRegularFile(digestFile, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            if (isPosixFs()) {
                final Set<PosixFilePermission> perms = Files.getPosixFilePermissions(targetLib, LinkOption.NOFOLLOW_LINKS);
                if (perms.contains(PosixFilePermission.GROUP_WRITE) || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                    return false;
                }
            }
            final String recorded = Files.readString(digestFile, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            if (recorded.length() != 64) {
                return false;
            }
            final byte[] expected = HexFormat.of().parseHex(recorded);
            return MessageDigest.isEqual(sha256File(targetLib), expected);
        } catch (final IOException | IllegalArgumentException ex) {
            return false;
        }
    }

    private static void writeDigestFileAtomically(
        final Path cacheDir,
        final Path digestFile,
        final String hexDigest
    ) throws IOException {
        final Path tmp = createPrivateTempFile(cacheDir, ".sha_", ".tmp");
        try {
            Files.writeString(tmp, hexDigest + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tmp, digestFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException ignored) {
                Files.move(tmp, digestFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] sha256File(final Path file) throws IOException {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                final byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return md.digest();
        } catch (final NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
    }

    private static String sha256Hex(final Path file) throws IOException {
        return HexFormat.of().formatHex(sha256File(file));
    }

    private static String computeBuildHash(
        final String libraryBaseName,
        final String normOs,
        final String normArch,
        final String compiler,
        final Map<String, byte[]> files
    ) throws IOException {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((libraryBaseName + "\n" + normOs + "\n" + normArch + "\n" + compiler + "\n").getBytes(StandardCharsets.UTF_8));
            for (final Map.Entry<String, byte[]> e : files.entrySet()) {
                md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(e.getValue());
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest()).substring(0, 16);
        } catch (final NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
    }

    private record ProcessResult(int exitCode, String output) {
    }

    private static ProcessResult runProcess(final List<String> cmd, final Path workDir) throws IOException {
        final Process proc = new ProcessBuilder(cmd)
            .directory(workDir.toFile())
            .redirectErrorStream(true)
            .start();
        final String output;
        try {
            output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!proc.waitFor(COMPILE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return new ProcessResult(-1, "Timed out after " + COMPILE_TIMEOUT_SEC + "s");
            }
            return new ProcessResult(proc.exitValue(), output);
        } catch (final InterruptedException ex) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while compiling native fallback library", ex);
        }
    }

    private static void deleteRecursiveQuietly(final Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (final IOException ignored) {
                    // Best-effort temp cleanup
                }
            });
        } catch (final IOException ignored) {
            // Best-effort temp cleanup
        }
    }

    private static String sanitizeToken(final String raw, final String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        final StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? fallback : sb.toString();
    }
}
