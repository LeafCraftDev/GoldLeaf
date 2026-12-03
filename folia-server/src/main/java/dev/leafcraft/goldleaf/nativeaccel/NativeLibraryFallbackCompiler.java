package dev.leafcraft.goldleaf.nativeaccel;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
        final String resourcePath = resolveBundledResourcePath(libraryBaseName, osName, osArch);
        if (resourcePath != null) {
            try (InputStream in = resourceAnchor.getResourceAsStream(resourcePath)) {
                if (in != null) {
                    final byte[] bytes = in.readAllBytes();
                    final String fileName = resourcePath.substring(resourcePath.lastIndexOf('/') + 1);
                    return extractToDeterministicCache(bytes, fileName);
                }
            }
        }
        if (Boolean.getBoolean("goldleaf.native.disableSourceFallback")) {
            return null;
        }
        return compileFromBundledSources(libraryBaseName, resourceAnchor, osName, osArch, defaultCacheRoot());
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
        final boolean isX86_64 = "x86_64".equals(normArch);
        final String libFileName = sharedLibraryFileName(libraryBaseName, osName);

        final String cacheHash = computeBuildHash(libraryBaseName, normOs, normArch, compiler, files);
        final Path cacheDir = cacheRoot.resolve("src-" + cacheHash);
        final Path targetLib = cacheDir.resolve(libFileName);
        if (Files.isRegularFile(targetLib) && Files.size(targetLib) > 0L) {
            return targetLib;
        }

        Files.createDirectories(cacheDir);
        final Path workDir = Files.createTempDirectory(cacheDir, ".build_");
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
                if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, false, null)) {
                    return null;
                }
                objectFiles.add(obj);
            }

            if (isX86_64) {
                for (final String rel : avx2Sources) {
                    final Path obj = workDir.resolve("obj_" + (objSeq++) + ".o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), obj, isWindows, true, null)) {
                        return null;
                    }
                    objectFiles.add(obj);
                }
            }

            for (final String rel : dualIsaSources) {
                final Path scalarObj = workDir.resolve("obj_" + (objSeq++) + "_scalar.o");
                if (!compileTranslationUnit(compiler, workDir.resolve(rel), scalarObj, isWindows, false, "-DGL_VANILLA_ISA_SUFFIX=_scalar")) {
                    return null;
                }
                objectFiles.add(scalarObj);

                if (isX86_64) {
                    final Path avx2Obj = workDir.resolve("obj_" + (objSeq++) + "_avx2.o");
                    if (!compileTranslationUnit(compiler, workDir.resolve(rel), avx2Obj, isWindows, true, "-DGL_VANILLA_ISA_SUFFIX=_avx2")) {
                        return null;
                    }
                    objectFiles.add(avx2Obj);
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
                linkCmd.add("-lpthread");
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

            try {
                Files.move(tmpLib, targetLib, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException ignored) {
                if (!Files.isRegularFile(targetLib) || Files.size(targetLib) == 0L) {
                    Files.move(tmpLib, targetLib, StandardCopyOption.REPLACE_EXISTING);
                }
            }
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

    private static boolean compileTranslationUnit(
        final String compiler,
        final Path srcPath,
        final Path objPath,
        final boolean isWindows,
        final boolean enableAvx2,
        final String extraDefine
    ) throws IOException {
        final List<String> cmd = buildCompileArgs(compiler, srcPath, objPath, isWindows, enableAvx2, extraDefine, !enableAvx2);
        ProcessResult res = runProcess(cmd, srcPath.getParent());
        if (res.exitCode != 0 && !enableAvx2) {
            // Some cross/embedded gcc/clang toolchains (e.g. certain riscv64/arm64 builds) reject -march=native.
            final List<String> portableCmd = buildCompileArgs(compiler, srcPath, objPath, isWindows, false, extraDefine, false);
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
        final boolean enableAvx2,
        final String extraDefine,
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
        if (enableAvx2) {
            cmd.add("-mavx2");
            cmd.add("-mbmi2");
            cmd.add("-mfma");
        } else if (useMarchNative) {
            cmd.add("-march=native");
        }
        if (extraDefine != null && !extraDefine.isBlank()) {
            cmd.add(extraDefine);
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
        final String hash;
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            hash = HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (final NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 unavailable", ex);
        }
        final Path cacheDir = defaultCacheRoot().resolve(hash);
        Files.createDirectories(cacheDir);
        final Path target = cacheDir.resolve(fileName);
        if (Files.isRegularFile(target) && Files.size(target) == bytes.length) {
            return target;
        }
        final Path tmp = Files.createTempFile(cacheDir, ".tmp_", "_" + fileName);
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException ignored) {
                if (!Files.isRegularFile(target) || Files.size(target) != bytes.length) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return target;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path defaultCacheRoot() {
        return Path.of(System.getProperty("java.io.tmpdir", "."), "goldleaf-native-cache");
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
