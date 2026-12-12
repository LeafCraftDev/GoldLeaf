package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.VulkanSpirvBackendEmitter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JNI bridge to {@code libgoldleaf_vulkan.so} ({@code goldleaf-ADR-029} §3).
 *
 * <p>Provides portable Vulkan 1.1+ Compute ({@code SPIR-V}) execution across Linux, Windows, and
 * macOS (MoltenVK) using the uniform 3-SSBO + 64-byte push-constant ABI emitted by
 * {@link VulkanSpirvBackendEmitter}. Lazily initialized so CPU-only servers pay zero Vulkan driver
 * RSS, with deterministic {@link AutoCloseable} teardown ({@code S-002}) and fail-soft fallback
 * ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-029
 * @trace S-001, S-002, S-004, S-005
 */
public final class GoldLeafVulkanBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafVulkanBridge.class);
    private static final String NATIVE_LIB_PROPERTY = "goldleaf.vulkan.lib";

    private static final Object INIT_LOCK = new Object();
    private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);
    private static final AtomicBoolean SHUTDOWN_DONE = new AtomicBoolean(false);
    private static volatile boolean loadCompleted;
    private static volatile boolean nativeLoaded;
    private static volatile int initResult = -99;

    private GoldLeafVulkanBridge() {
    }

    public static int initialize() {
        if (!loadCompleted) {
            synchronized (INIT_LOCK) {
                if (!loadCompleted) {
                    final boolean loaded = loadNativeLibrary();
                    if (loaded) {
                        try {
                            final int res = nativeInit();
                            initResult = res;
                            nativeLoaded = true;
                            if (res > 0) {
                                if (SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
                                    Runtime.getRuntime().addShutdownHook(
                                        new Thread(GoldLeafVulkanBridge::shutdown, "GoldLeaf-Vulkan-Shutdown")
                                    );
                                }
                                LOGGER.info(
                                    "[GoldLeaf-Vulkan] Initialized {} Vulkan compute device(s); primary='{}' unifiedMemory={} int64={} fp64={}",
                                    res,
                                    nativeDeviceName(0),
                                    nativeDeviceIsUnifiedMemory(0),
                                    nativeDeviceSupportsInt64(0),
                                    nativeDeviceSupportsFp64(0)
                                );
                            } else {
                                LOGGER.info("[GoldLeaf-Vulkan] No usable Vulkan compute devices found (initResult={}, err={}).", res, lastError());
                            }
                        } catch (final UnsatisfiedLinkError err) {
                            LOGGER.warn("[GoldLeaf-Vulkan S-004] JNI link error during nativeInit: {}", err.getMessage());
                            nativeLoaded = false;
                            initResult = -3;
                        }
                    } else {
                        nativeLoaded = false;
                        initResult = -1;
                    }
                    loadCompleted = true;
                }
            }
        }
        return nativeLoaded ? Math.max(0, initResult) : 0;
    }

    public static boolean isAvailable() {
        return initialize() > 0;
    }

    public static boolean isInitializedAndAvailable() {
        return loadCompleted && nativeLoaded && initResult > 0;
    }

    public static int deviceCount() {
        return isAvailable() ? nativeDeviceCount() : 0;
    }

    public static @Nullable String deviceName(final int deviceIndex) {
        return isAvailable() ? nativeDeviceName(deviceIndex) : null;
    }

    public static int deviceType(final int deviceIndex) {
        return isAvailable() ? nativeDeviceType(deviceIndex) : 0;
    }

    public static boolean deviceIsUnifiedMemory(final int deviceIndex) {
        return isAvailable() && nativeDeviceIsUnifiedMemory(deviceIndex);
    }

    public static boolean deviceSupportsInt64(final int deviceIndex) {
        return isAvailable() && nativeDeviceSupportsInt64(deviceIndex);
    }

    public static boolean deviceSupportsFp64(final int deviceIndex) {
        return isAvailable() && nativeDeviceSupportsFp64(deviceIndex);
    }

    public static long deviceDispatchCount(final int deviceIndex) {
        return isInitializedAndAvailable() ? nativeDeviceDispatchCount(deviceIndex) : 0L;
    }

    /**
     * Releases native Vulkan compute devices and instance cleanly on JVM shutdown ({@code S-002}).
     */
    public static void shutdown() {
        if (!nativeLoaded || !SHUTDOWN_DONE.compareAndSet(false, true)) {
            return;
        }
        synchronized (INIT_LOCK) {
            try {
                nativeShutdown();
            } catch (final UnsatisfiedLinkError err) {
                LOGGER.warn("[GoldLeaf-Vulkan S-004] JNI link error during nativeShutdown: {}", err.getMessage());
            }
            initResult = 0;
        }
    }

    public static String lastError() {
        if (!nativeLoaded) {
            return "";
        }
        final String err = nativeLastError();
        return err != null ? err : "";
    }

    /**
     * Compiles GLSL 450 compute shader source via {@link VulkanSpirvBackendEmitter#compileGlslToSpirv}
     * and creates a ready-to-dispatch Vulkan compute pipeline on {@code deviceIndex}.
     */
    public static @Nullable CompiledPipeline compileGlsl(
        final int deviceIndex,
        final String glslSource
    ) {
        Objects.requireNonNull(glslSource, "glslSource");
        if (!isAvailable() || !VulkanSpirvBackendEmitter.isSpirvCompilerAvailable()) {
            return null;
        }
        try {
            final byte[] spirv = VulkanSpirvBackendEmitter.compileGlslToSpirv(glslSource);
            return compileSpirv(deviceIndex, spirv, "main");
        } catch (final IOException err) {
            LOGGER.warn("[GoldLeaf-Vulkan S-004] GLSL -> SPIR-V compilation failed: {}", err.getMessage());
            return null;
        }
    }

    public static @Nullable CompiledPipeline compileSpirv(
        final int deviceIndex,
        final byte[] spirvBytes,
        final String entryPoint
    ) {
        Objects.requireNonNull(spirvBytes, "spirvBytes");
        Objects.requireNonNull(entryPoint, "entryPoint");
        if (!isAvailable() || !VulkanSpirvBackendEmitter.isValidSpirv(spirvBytes)) {
            return null;
        }
        final long handle = nativeCompileSpirv(deviceIndex, spirvBytes, entryPoint);
        if (handle == 0L) {
            LOGGER.warn("[GoldLeaf-Vulkan S-004] Vulkan pipeline creation failed on device {}: {}", deviceIndex, lastError());
            return null;
        }
        return new CompiledPipeline(handle, deviceIndex, entryPoint);
    }

    public static final class CompiledPipeline implements AutoCloseable {
        private final AtomicLong nativeHandle;
        private final int deviceIndex;
        private final String entryPoint;

        private CompiledPipeline(final long nativeHandle, final int deviceIndex, final String entryPoint) {
            this.nativeHandle = new AtomicLong(nativeHandle);
            this.deviceIndex = deviceIndex;
            this.entryPoint = entryPoint;
        }

        public int deviceIndex() {
            return this.deviceIndex;
        }

        public String entryPoint() {
            return this.entryPoint;
        }

        public boolean isClosed() {
            return this.nativeHandle.get() == 0L;
        }

        public int dispatch(
            final @Nullable ByteBuffer inDirectBuf,
            final int inBytes,
            final ByteBuffer outDirectBuf,
            final int outBytes,
            final @Nullable ByteBuffer auxDirectBuf,
            final int auxBytes,
            final int @Nullable [] pushConsts,
            final int groupX,
            final int groupY,
            final int groupZ,
            final long @Nullable [] outTimingsNs
        ) {
            final long handle = this.nativeHandle.get();
            if (handle == 0L) {
                throw new IllegalStateException("CompiledPipeline has been closed");
            }
            Objects.requireNonNull(outDirectBuf, "outDirectBuf");
            if (!outDirectBuf.isDirect()
                || (inDirectBuf != null && inBytes > 0 && !inDirectBuf.isDirect())
                || (auxDirectBuf != null && auxBytes > 0 && !auxDirectBuf.isDirect())) {
                throw new IllegalArgumentException("Vulkan compute SSBO buffers must be direct ByteBuffers");
            }
            return nativeDispatchCompute(
                handle,
                inDirectBuf,
                inBytes,
                outDirectBuf,
                outBytes,
                auxDirectBuf,
                auxBytes,
                pushConsts,
                groupX,
                groupY,
                groupZ,
                outTimingsNs
            );
        }

        @Override
        public void close() {
            final long handle = this.nativeHandle.getAndSet(0L);
            if (handle != 0L) {
                nativeReleasePipeline(handle);
            }
        }
    }

    private static boolean loadNativeLibrary() {
        final String explicitPath = System.getProperty(NATIVE_LIB_PROPERTY);
        if (explicitPath != null && !explicitPath.isBlank()) {
            final Path path = Path.of(explicitPath);
            if (Files.isRegularFile(path)) {
                try {
                    System.load(path.toAbsolutePath().toString());
                    return true;
                } catch (final UnsatisfiedLinkError err) {
                    LOGGER.warn("[GoldLeaf-Vulkan S-004] Failed loading {}: {}", path, err.getMessage());
                    return false;
                }
            }
        }
        final String resourcePath = resolveBundledResourcePath();
        final String suffix = resourcePath.endsWith(".dll")
            ? ".dll"
            : (resourcePath.endsWith(".dylib") ? ".dylib" : ".so");
        try (InputStream in = GoldLeafVulkanBridge.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                return false;
            }
            final Path tmp;
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                final FileAttribute<Set<PosixFilePermission>> attrs =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
                tmp = Files.createTempFile("goldleaf-vulkan-", suffix, attrs);
            } else {
                tmp = Files.createTempFile("goldleaf-vulkan-", suffix);
            }
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            System.load(tmp.toAbsolutePath().toString());
            return true;
        } catch (final IOException | UnsatisfiedLinkError err) {
            LOGGER.warn("[GoldLeaf-Vulkan S-004] Unable to load bundled Vulkan bridge '{}': {}", resourcePath, err.getMessage());
            return false;
        }
    }

    static String resolveBundledResourcePath() {
        final String osRaw = System.getProperty("os.name", "linux").toLowerCase(Locale.ROOT);
        final String archRaw = System.getProperty("os.arch", "x86_64").toLowerCase(Locale.ROOT);
        final String arch = switch (archRaw) {
            case "amd64", "x86_64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> archRaw;
        };
        if (osRaw.contains("win")) {
            return "META-INF/native/windows-" + arch + "/goldleaf_vulkan.dll";
        }
        if (osRaw.contains("mac") || osRaw.contains("darwin")) {
            return "META-INF/native/macos-" + arch + "/libgoldleaf_vulkan.dylib";
        }
        return "META-INF/native/linux-" + arch + "/libgoldleaf_vulkan.so";
    }

    private static native int nativeInit();

    private static native int nativeDeviceCount();

    private static native @Nullable String nativeDeviceName(int deviceIndex);

    private static native int nativeDeviceType(int deviceIndex);

    private static native boolean nativeDeviceIsUnifiedMemory(int deviceIndex);

    private static native boolean nativeDeviceSupportsInt64(int deviceIndex);

    private static native boolean nativeDeviceSupportsFp64(int deviceIndex);

    private static native long nativeDeviceDispatchCount(int deviceIndex);

    private static native @Nullable String nativeLastError();

    private static native long nativeCompileSpirv(int deviceIndex, byte[] spirvBytes, String entryPoint);

    private static native void nativeReleasePipeline(long pipelineHandle);

    private static native int nativeDispatchCompute(
        long pipelineHandle,
        @Nullable ByteBuffer inDirectBuf,
        int inBytes,
        ByteBuffer outDirectBuf,
        int outBytes,
        @Nullable ByteBuffer auxDirectBuf,
        int auxBytes,
        int @Nullable [] pushConsts,
        int groupX,
        int groupY,
        int groupZ,
        long @Nullable [] outTimingsNs
    );

    private static native void nativeShutdown();
}
