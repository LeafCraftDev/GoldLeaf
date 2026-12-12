package dev.leafcraft.goldleaf.worldgen;

import io.github.dailystruggle.bytecode.transpile.VulkanSpirvBackendEmitter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Content-addressed on-disk and in-memory Vulkan {@code SPIR-V} compute pipeline cache
 * ({@code goldleaf-ADR-029} §3).
 *
 * <p>Persists compiled {@code .spv} binaries under {@code <cacheDir>/} keyed by
 * {@code (deviceIndex, deviceSignatureHash, glslSha256)}. Temporary files are always created
 * inside {@code cacheDir} so {@link StandardCopyOption#ATOMIC_MOVE} stays on the same filesystem
 * ({@code DSN-1}), and live {@link GoldLeafVulkanBridge.CompiledPipeline} handles are populated
 * under per-key single-flight lock stripes only after successful persistence and pipeline creation.
 * Corrupt or truncated {@code .spv} files are deleted with a {@code WARN} log and transparently
 * recompiled ({@code S-004}). {@link #close()} is idempotent ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-004, goldleaf-ADR-029
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class VulkanSpirvKernelCache implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VulkanSpirvKernelCache.class);

    private final Path cacheDir;
    private final ConcurrentHashMap<String, Object> keyLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GoldLeafVulkanBridge.CompiledPipeline> livePipelines = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final AtomicLong memoryHits = new AtomicLong();
    private final AtomicLong diskSpirvHits = new AtomicLong();
    private final AtomicLong sourceCompiles = new AtomicLong();
    private final AtomicLong corruptRejections = new AtomicLong();

    public VulkanSpirvKernelCache(final Path cacheDir) {
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
    }

    public Path cacheDir() {
        return this.cacheDir;
    }

    public long memoryHits() {
        return this.memoryHits.get();
    }

    public long diskSpirvHits() {
        return this.diskSpirvHits.get();
    }

    public long sourceCompiles() {
        return this.sourceCompiles.get();
    }

    public long corruptRejections() {
        return this.corruptRejections.get();
    }

    /**
     * Resolves a live {@link GoldLeafVulkanBridge.CompiledPipeline} for {@code glslSource} on
     * {@code deviceIndex}, consulting in-memory cache -> on-disk {@code .spv} -> {@code glslc}/
     * {@code glslangValidator} compilation in order.
     */
    public GoldLeafVulkanBridge.@Nullable CompiledPipeline getOrCompile(
        final int deviceIndex,
        final String kernelKey,
        final String glslSource
    ) {
        Objects.requireNonNull(kernelKey, "kernelKey");
        Objects.requireNonNull(glslSource, "glslSource");
        if (this.closed.get() || !GoldLeafVulkanBridge.isAvailable()) {
            return null;
        }
        final String devName = GoldLeafVulkanBridge.deviceName(deviceIndex);
        final String deviceSig = sha256Hex(
            deviceIndex + ":" + (devName != null ? devName : "vk")
                + ":" + GoldLeafVulkanBridge.deviceSupportsInt64(deviceIndex)
                + ":" + GoldLeafVulkanBridge.deviceSupportsFp64(deviceIndex)
        ).substring(0, 16);
        final String srcDigest = sha256Hex(glslSource).substring(0, 24);
        final String cacheKey = sanitizeKey(kernelKey) + "_" + deviceSig + "_" + srcDigest;

        final GoldLeafVulkanBridge.CompiledPipeline fast = this.livePipelines.get(cacheKey);
        if (fast != null && !fast.isClosed()) {
            this.memoryHits.incrementAndGet();
            return fast;
        }

        final Object lock = this.keyLocks.computeIfAbsent(cacheKey, ignored -> new Object());
        synchronized (lock) {
            if (this.closed.get()) {
                return null;
            }
            final GoldLeafVulkanBridge.CompiledPipeline again = this.livePipelines.get(cacheKey);
            if (again != null && !again.isClosed()) {
                this.memoryHits.incrementAndGet();
                return again;
            }

            final Path spvPath = this.cacheDir.resolve(cacheKey + ".spv");
            if (Files.isRegularFile(spvPath)) {
                try {
                    final byte[] cachedSpirv = Files.readAllBytes(spvPath);
                    if (VulkanSpirvBackendEmitter.isValidSpirv(cachedSpirv)) {
                        final GoldLeafVulkanBridge.CompiledPipeline fromDisk =
                            GoldLeafVulkanBridge.compileSpirv(deviceIndex, cachedSpirv, "main");
                        if (fromDisk != null) {
                            this.diskSpirvHits.incrementAndGet();
                            this.livePipelines.put(cacheKey, fromDisk);
                            return fromDisk;
                        }
                    }
                    this.corruptRejections.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-VulkanCache S-004] Rejected corrupt/stale SPIR-V cache entry '{}'; deleting and recompiling",
                        spvPath.getFileName()
                    );
                    Files.deleteIfExists(spvPath);
                } catch (final IOException ex) {
                    LOGGER.warn(
                        "[GoldLeaf-VulkanCache S-004] Failed reading cached SPIR-V '{}': {}",
                        spvPath.getFileName(),
                        ex.getMessage()
                    );
                }
            }

            if (!VulkanSpirvBackendEmitter.isSpirvCompilerAvailable()) {
                return null;
            }
            final byte[] spirv;
            try {
                spirv = VulkanSpirvBackendEmitter.compileGlslToSpirv(glslSource);
            } catch (final IOException ex) {
                LOGGER.warn(
                    "[GoldLeaf-VulkanCache S-004] GLSL->SPIR-V compilation failed for '{}': {}",
                    kernelKey,
                    ex.getMessage()
                );
                return null;
            }
            this.sourceCompiles.incrementAndGet();
            writeSpirvAtomically(spvPath, spirv);

            final GoldLeafVulkanBridge.CompiledPipeline compiled =
                GoldLeafVulkanBridge.compileSpirv(deviceIndex, spirv, "main");
            if (compiled != null) {
                this.livePipelines.put(cacheKey, compiled);
            }
            return compiled;
        }
    }

    private void writeSpirvAtomically(final Path targetPath, final byte[] spirvBytes) {
        Path tmp = null;
        try {
            Files.createDirectories(this.cacheDir);
            tmp = Files.createTempFile(this.cacheDir, ".vk-", ".spv.tmp");
            Files.write(tmp, spirvBytes);
            try {
                Files.move(tmp, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (final IOException ex) {
            LOGGER.warn(
                "[GoldLeaf-VulkanCache S-004] Failed persisting SPIR-V binary '{}': {}",
                targetPath.getFileName(),
                ex.getMessage()
            );
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (final IOException cleanupEx) {
                    LOGGER.warn(
                        "[GoldLeaf-VulkanCache S-004] Failed cleaning temp SPIR-V file '{}': {}",
                        tmp.getFileName(),
                        cleanupEx.getMessage()
                    );
                }
            }
        }
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        for (final GoldLeafVulkanBridge.CompiledPipeline pipe : this.livePipelines.values()) {
            try {
                pipe.close();
            } catch (final RuntimeException ex) {
                LOGGER.warn("[GoldLeaf-VulkanCache S-004] Failed closing Vulkan pipeline", ex);
            }
        }
        this.livePipelines.clear();
    }

    static String sanitizeKey(final String raw) {
        final StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.toString();
    }

    static String sha256Hex(final String input) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            final byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(digest.length * 2);
            for (final byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
