package dev.leafcraft.goldleaf.nativeaccel;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Off-thread Linux page-cache eviction advisor using JDK 25 FFM {@code libc} downcalls
 * ({@code open}, {@code posix_fadvise(POSIX_FADV_DONTNEED)}, {@code close}) for evicted
 * {@code .lca} region files ({@code goldleaf-ADR-038}).
 *
 * <p>Uses a {@link ReentrantLock}-guarded once-only initializer probing Linux host OS, optional
 * cgroup v2 finite memory limits ({@code /sys/fs/cgroup/memory.max}), and
 * {@link Linker#defaultLookup()} symbols. Enforces a strict tick-thread guard ({@code S-005}),
 * guarantees descriptor closure and confined-arena release on all paths ({@code S-002}), and
 * fails closed with a single explicit {@code WARNING} on non-Linux platforms, missing symbols,
 * denied native access, or syscall faults ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-038, goldleaf-ADR-028, goldleaf-ADR-005
 * @trace S-002, S-004, S-005
 */
public final class LinuxPageCacheAdvisor {

    public static final long DEFAULT_MIN_FILE_BYTES = 65_536L;
    public static final String DEFAULT_CGROUP_MEMORY_MAX_PATH = "/sys/fs/cgroup/memory.max";

    private static final int POSIX_O_RDONLY = 0;
    private static final int POSIX_FADV_DONTNEED = 4;

    private static final Logger LOGGER = LogUtils.getClassLogger();

    /**
     * Immutable validated configuration snapshot for {@link LinuxPageCacheAdvisor}.
     *
     * <p>Defaults to opt-in disabled ({@code enabled = false}) until live soak sign-off.</p>
     */
    public record Config(
        boolean enabled,
        boolean autoDetectCgroupV2,
        long minFileBytes
    ) {
        public Config {
            if (minFileBytes < 0L) {
                throw new IllegalArgumentException("minFileBytes must be >= 0, got " + minFileBytes);
            }
        }

        /**
         * Returns the default opt-in configuration ({@code enabled = false}).
         */
        public static Config defaults() {
            return new Config(false, true, DEFAULT_MIN_FILE_BYTES);
        }
    }

    private record NativeHandles(
        MethodHandle open,
        MethodHandle posixFadvise,
        MethodHandle close
    ) {
    }

    private final Supplier<Config> configSupplier;
    private final String osName;
    private final Path cgroupMemoryMaxPath;
    private final @Nullable SymbolLookup symbolLookupOverride;

    private final ReentrantLock initLock = new ReentrantLock();
    private final AtomicBoolean warnedInitFailure = new AtomicBoolean();
    private final AtomicBoolean warnedCallFailure = new AtomicBoolean();
    private final LongAdder advisedCount = new LongAdder();
    private final LongAdder advisedBytes = new LongAdder();
    private final LongAdder failedCount = new LongAdder();

    private volatile boolean cgroupProbed;
    private volatile boolean cgroupV2MemoryLimited;
    private volatile boolean nativeInitialized;
    private volatile @Nullable NativeHandles handles;
    private volatile @Nullable String disableReason;

    public LinuxPageCacheAdvisor() {
        this(Config.defaults());
    }

    public LinuxPageCacheAdvisor(final Config config) {
        final Config nonNull = Objects.requireNonNull(config, "config");
        this.configSupplier = () -> nonNull;
        this.osName = System.getProperty("os.name", "");
        this.cgroupMemoryMaxPath = Path.of(DEFAULT_CGROUP_MEMORY_MAX_PATH);
        this.symbolLookupOverride = null;
    }

    public LinuxPageCacheAdvisor(final Supplier<Config> configSupplier) {
        this(
            configSupplier,
            System.getProperty("os.name", ""),
            Path.of(DEFAULT_CGROUP_MEMORY_MAX_PATH),
            null
        );
    }

    LinuxPageCacheAdvisor(
        final Supplier<Config> configSupplier,
        final @Nullable String osName,
        final @Nullable Path cgroupMemoryMaxPath,
        final @Nullable SymbolLookup symbolLookupOverride
    ) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.osName = osName != null ? osName : "";
        this.cgroupMemoryMaxPath = cgroupMemoryMaxPath != null
            ? cgroupMemoryMaxPath
            : Path.of(DEFAULT_CGROUP_MEMORY_MAX_PATH);
        this.symbolLookupOverride = symbolLookupOverride;
    }

    /**
     * Parses a cgroup v2 {@code memory.max} file and returns {@code true} if a finite positive
     * container memory cap is configured, or {@code false} for {@code "max"}, missing files, or
     * unreadable/malformed content (fail-closed, {@code S-004}).
     */
    public static boolean detectCgroupV2MemoryLimit(final @Nullable Path memoryMaxPath) {
        if (memoryMaxPath == null || !Files.isRegularFile(memoryMaxPath)) {
            return false;
        }
        try {
            final String raw = Files.readString(memoryMaxPath, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty() || "max".equalsIgnoreCase(raw)) {
                return false;
            }
            final long parsed = Long.parseLong(raw);
            return parsed > 0L;
        } catch (final IOException | NumberFormatException | SecurityException ex) {
            LOGGER.warn(
                "[GoldLeafPageCache] Could not parse cgroup v2 memory.max at {}; treating as unlimited ({})",
                memoryMaxPath,
                ex.getMessage()
            );
            return false;
        }
    }

    public Config currentConfig() {
        final Config cfg = this.configSupplier.get();
        return cfg != null ? cfg : Config.defaults();
    }

    /**
     * Returns {@code true} if advising is enabled in configuration and Linux FFM {@code libc}
     * bindings initialized cleanly.
     */
    public boolean isActive() {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return false;
        }
        return ensureNativeInitialized(cfg) != null;
    }

    /**
     * Returns {@code true} if cgroup v2 auto-detection is enabled and a finite positive memory cap
     * has been observed via {@link #probeCgroupV2MemoryLimitOffThread()}.
     *
     * <p>Non-blocking volatile read safe from any thread ({@code S-005}).</p>
     */
    public boolean isCgroupV2MemoryLimited() {
        final Config cfg = currentConfig();
        if (!cfg.autoDetectCgroupV2()) {
            return false;
        }
        return this.cgroupV2MemoryLimited;
    }

    /**
     * Probes the configured cgroup v2 {@code memory.max} file off tick threads ({@code S-005}) and
     * caches whether a finite positive container memory limit is active.
     */
    public boolean probeCgroupV2MemoryLimitOffThread() {
        if (TickThread.isTickThread()) {
            throw new IllegalStateException(
                "S-005: LinuxPageCacheAdvisor cgroup probe must never run on a tick thread"
            );
        }
        final Config cfg = currentConfig();
        if (!cfg.autoDetectCgroupV2()) {
            return false;
        }
        ensureCgroupProbed();
        return this.cgroupV2MemoryLimited;
    }

    /**
     * Returns the human-readable reason why advising is inactive, or {@code null} when active.
     */
    public @Nullable String disableReason() {
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return "disabled by configuration";
        }
        ensureNativeInitialized(cfg);
        return this.disableReason;
    }

    /**
     * Alias for {@link #adviseDontNeedOffThread(Path)} intended for storage-eviction callbacks.
     */
    public boolean adviseEvictedRegion(final @Nullable Path lcaRegionFile) {
        return adviseDontNeedOffThread(lcaRegionFile);
    }

    /**
     * Advises the Linux kernel via {@code posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED)} that
     * cached pages for {@code lcaRegionFile} may be dropped from the OS page cache.
     *
     * <p>Must never be called from a Minecraft/Folia {@link TickThread} ({@code S-005}); throws
     * {@link IllegalStateException} immediately if violated. All native allocations and file
     * descriptors are released deterministically on every exit path ({@code S-002}).</p>
     *
     * @return {@code true} if {@code posix_fadvise} succeeded; {@code false} if inactive, file is
     *         missing/smaller than {@link Config#minFileBytes()}, or a syscall fault occurred
     */
    public boolean adviseDontNeedOffThread(final @Nullable Path lcaRegionFile) {
        if (TickThread.isTickThread()) {
            throw new IllegalStateException(
                "S-005: LinuxPageCacheAdvisor must never run on a tick thread"
            );
        }
        if (lcaRegionFile == null) {
            return false;
        }
        final Config cfg = currentConfig();
        if (!cfg.enabled()) {
            return false;
        }
        final NativeHandles h = ensureNativeInitialized(cfg);
        if (h == null) {
            return false;
        }
        if (cfg.autoDetectCgroupV2() && !this.cgroupProbed) {
            ensureCgroupProbed();
        }

        final Path normalizedPath = lcaRegionFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalizedPath)) {
            return false;
        }

        final long fileSize;
        try {
            fileSize = Files.size(normalizedPath);
        } catch (final IOException ioe) {
            this.failedCount.increment();
            warnCallOnce("Failed to read file size before posix_fadvise for " + normalizedPath, ioe);
            return false;
        }
        if (fileSize < cfg.minFileBytes()) {
            return false;
        }

        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment cPath = arena.allocateFrom(normalizedPath.toString());
            final int fd = (int) h.open().invokeExact(cPath, POSIX_O_RDONLY);
            if (fd < 0) {
                this.failedCount.increment();
                warnCallOnce("libc open(O_RDONLY) failed for " + normalizedPath + " (rc=" + fd + ")", null);
                return false;
            }
            try {
                final int rc = (int) h.posixFadvise().invokeExact(fd, 0L, 0L, POSIX_FADV_DONTNEED);
                if (rc != 0) {
                    this.failedCount.increment();
                    warnCallOnce(
                        "libc posix_fadvise(POSIX_FADV_DONTNEED) returned errno=" + rc + " for " + normalizedPath,
                        null
                    );
                    return false;
                }
                this.advisedCount.increment();
                this.advisedBytes.add(fileSize);
                return true;
            } finally {
                final int closeRc = (int) h.close().invokeExact(fd);
                if (closeRc != 0) {
                    warnCallOnce(
                        "libc close(fd=" + fd + ") returned " + closeRc + " for " + normalizedPath,
                        null
                    );
                }
            }
        } catch (final Throwable t) {
            this.failedCount.increment();
            warnCallOnce("JDK 25 FFM posix_fadvise invocation failed for " + normalizedPath, t);
            return false;
        }
    }

    public long advisedCount() {
        return this.advisedCount.sum();
    }

    public long advisedBytes() {
        return this.advisedBytes.sum();
    }

    public long failedCount() {
        return this.failedCount.sum();
    }

    private void ensureCgroupProbed() {
        if (this.cgroupProbed) {
            return;
        }
        this.initLock.lock();
        try {
            if (!this.cgroupProbed) {
                this.cgroupV2MemoryLimited = detectCgroupV2MemoryLimit(this.cgroupMemoryMaxPath);
                this.cgroupProbed = true;
            }
        } finally {
            this.initLock.unlock();
        }
    }

    private @Nullable NativeHandles ensureNativeInitialized(final Config cfg) {
        if (this.nativeInitialized) {
            return this.handles;
        }
        this.initLock.lock();
        try {
            if (this.nativeInitialized) {
                return this.handles;
            }
            if (!isLinuxOs(this.osName)) {
                final String reason = "unsupported non-Linux OS: " + this.osName;
                this.disableReason = reason;
                this.handles = null;
                this.nativeInitialized = true;
                warnInitOnce("LinuxPageCacheAdvisor disabled (" + reason + "); failing closed", null);
                return null;
            }
            try {
                final Linker linker = Linker.nativeLinker();
                final SymbolLookup lookup = this.symbolLookupOverride != null
                    ? this.symbolLookupOverride
                    : linker.defaultLookup();

                final MemorySegment openSym = requireSymbol(lookup, "open");
                final MemorySegment fadviseSym = requireSymbol(lookup, "posix_fadvise");
                final MemorySegment closeSym = requireSymbol(lookup, "close");

                // POSIX open(const char *, int, ...) is variadic; mark index 2 so SysV/ARM64 ABI registers are valid.
                final MethodHandle openHandle = linker.downcallHandle(
                    openSym,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
                    Linker.Option.firstVariadicArg(2)
                );
                final MethodHandle fadviseHandle = linker.downcallHandle(
                    fadviseSym,
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT
                    )
                );
                final MethodHandle closeHandle = linker.downcallHandle(
                    closeSym,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
                );

                final NativeHandles bound = new NativeHandles(openHandle, fadviseHandle, closeHandle);
                this.handles = bound;
                this.disableReason = null;
                this.nativeInitialized = true;
                return bound;
            } catch (final Throwable t) {
                final String reason = t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
                this.disableReason = reason;
                this.handles = null;
                this.nativeInitialized = true;
                warnInitOnce("LinuxPageCacheAdvisor FFM initialization failed (" + reason + "); failing closed", t);
                return null;
            }
        } finally {
            this.initLock.unlock();
        }
    }

    private static MemorySegment requireSymbol(final SymbolLookup lookup, final String name) {
        return lookup.find(name)
            .orElseThrow(() -> new UnsatisfiedLinkError("Missing libc symbol: " + name));
    }

    private static boolean isLinuxOs(final String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).startsWith("linux");
    }

    private void warnInitOnce(final String message, final @Nullable Throwable cause) {
        if (this.warnedInitFailure.compareAndSet(false, true)) {
            if (cause != null) {
                LOGGER.warn("[GoldLeafPageCache] {}", message, cause);
            } else {
                LOGGER.warn("[GoldLeafPageCache] {}", message);
            }
        }
    }

    private void warnCallOnce(final String message, final @Nullable Throwable cause) {
        if (this.warnedCallFailure.compareAndSet(false, true)) {
            if (cause != null) {
                LOGGER.warn("[GoldLeafPageCache] {}", message, cause);
            } else {
                LOGGER.warn("[GoldLeafPageCache] {}", message);
            }
        }
    }
}
