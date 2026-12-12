package dev.leafcraft.goldleaf.nativeaccel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.io.IOException;
import java.lang.foreign.SymbolLookup;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit and live Linux JDK 25 FFM integration tests for {@link LinuxPageCacheAdvisor}
 * ({@code goldleaf-ADR-038}): real {@code posix_fadvise(POSIX_FADV_DONTNEED)} execution with
 * descriptor-leak verification ({@code S-002}), cgroup v2 {@code memory.max} parsing, fail-closed
 * non-Linux and missing-symbol handling ({@code S-004}), minimum-size gating, and strict
 * {@link TickThread} enforcement ({@code S-005}).
 */
public final class LinuxPageCacheAdvisorTest {

    @Test
    void defaultsAreOptInAndConfigRejectsNegativeMinBytes() {
        final LinuxPageCacheAdvisor.Config defaults = LinuxPageCacheAdvisor.Config.defaults();
        assertFalse(defaults.enabled(), "LinuxPageCacheAdvisor must default to opt-in disabled");
        assertTrue(defaults.autoDetectCgroupV2());
        assertEquals(LinuxPageCacheAdvisor.DEFAULT_MIN_FILE_BYTES, defaults.minFileBytes());

        final LinuxPageCacheAdvisor advisor = new LinuxPageCacheAdvisor();
        assertFalse(advisor.isActive());
        assertNotNull(advisor.disableReason());

        assertThrows(IllegalArgumentException.class, () ->
            new LinuxPageCacheAdvisor.Config(true, true, -1L));
        // Zero minFileBytes is valid
        assertEquals(0L, new LinuxPageCacheAdvisor.Config(true, false, 0L).minFileBytes());
    }

    @Test
    void realLinuxFfmPosixFadviseSucceedsAndLeaksZeroFileDescriptors(@TempDir final Path tempDir) throws Exception {
        assumeTrue(
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux"),
            "Live posix_fadvise test requires a Linux host"
        );

        final Path lcaFile = tempDir.resolve("r.0.0.lca");
        final byte[] payload = new byte[131_072]; // 128 KiB >= 64 KiB default minFileBytes
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        Files.write(lcaFile, payload);
        final Path canonicalTarget = lcaFile.toRealPath();

        final LinuxPageCacheAdvisor.Config cfg = new LinuxPageCacheAdvisor.Config(
            true,
            true,
            LinuxPageCacheAdvisor.DEFAULT_MIN_FILE_BYTES
        );
        final LinuxPageCacheAdvisor advisor = new LinuxPageCacheAdvisor(cfg);
        assertTrue(advisor.isActive(), () -> "Advisor should be active on Linux, disableReason=" + advisor.disableReason());
        assertNull(advisor.disableReason());

        assertTrue(advisor.adviseDontNeedOffThread(lcaFile));
        assertEquals(1L, advisor.advisedCount());
        assertEquals(payload.length, advisor.advisedBytes());
        assertEquals(0L, advisor.failedCount());

        // Exercise adviseEvictedRegion alias and repeated calls to prove zero FD leaks (S-002)
        for (int i = 0; i < 64; i++) {
            assertTrue(advisor.adviseEvictedRegion(lcaFile));
        }
        assertEquals(65L, advisor.advisedCount());
        assertEquals(65L * payload.length, advisor.advisedBytes());
        assertEquals(0L, advisor.failedCount());
        assertEquals(0, countOpenFdsPointingTo(canonicalTarget), "No file descriptor may remain open after advise");
    }

    @Test
    void cgroupV2MemoryMaxParserDetectsFiniteLimitsAndFailsClosed(@TempDir final Path tempDir) throws Exception {
        final Path limitedFile = tempDir.resolve("memory.max.limited");
        Files.writeString(limitedFile, "4294967296\n", StandardCharsets.UTF_8);

        final Path unlimitedFile = tempDir.resolve("memory.max.unlimited");
        Files.writeString(unlimitedFile, "max\n", StandardCharsets.UTF_8);

        final Path malformedFile = tempDir.resolve("memory.max.malformed");
        Files.writeString(malformedFile, "not-a-number\n", StandardCharsets.UTF_8);

        final Path zeroFile = tempDir.resolve("memory.max.zero");
        Files.writeString(zeroFile, "0\n", StandardCharsets.UTF_8);

        final Path missingFile = tempDir.resolve("memory.max.missing");

        assertTrue(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(limitedFile));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(unlimitedFile));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(malformedFile));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(zeroFile));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(missingFile));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(tempDir));
        assertFalse(LinuxPageCacheAdvisor.detectCgroupV2MemoryLimit(null));

        final LinuxPageCacheAdvisor limitedAdvisor = new LinuxPageCacheAdvisor(
            LinuxPageCacheAdvisor.Config::defaults,
            "Linux",
            limitedFile,
            null
        );
        assertTrue(limitedAdvisor.probeCgroupV2MemoryLimitOffThread());
        assertTrue(limitedAdvisor.isCgroupV2MemoryLimited());

        final LinuxPageCacheAdvisor autoDetectDisabledAdvisor = new LinuxPageCacheAdvisor(
            () -> new LinuxPageCacheAdvisor.Config(false, false, LinuxPageCacheAdvisor.DEFAULT_MIN_FILE_BYTES),
            "Linux",
            limitedFile,
            null
        );
        assertFalse(autoDetectDisabledAdvisor.probeCgroupV2MemoryLimitOffThread());
        assertFalse(autoDetectDisabledAdvisor.isCgroupV2MemoryLimited());

        final LinuxPageCacheAdvisor unlimitedAdvisor = new LinuxPageCacheAdvisor(
            LinuxPageCacheAdvisor.Config::defaults,
            "Linux",
            unlimitedFile,
            null
        );
        assertFalse(unlimitedAdvisor.probeCgroupV2MemoryLimitOffThread());
        assertFalse(unlimitedAdvisor.isCgroupV2MemoryLimited());
    }

    @Test
    void nonLinuxOsMissingSymbolsAndInvalidOrSmallFilesFailClosed(@TempDir final Path tempDir) throws Exception {
        final Path largeFile = tempDir.resolve("r.1.1.lca");
        Files.write(largeFile, new byte[80_000]);
        final Path smallFile = tempDir.resolve("r.small.lca");
        Files.write(smallFile, new byte[1024]);
        final Path missingFile = tempDir.resolve("r.missing.lca");

        final LinuxPageCacheAdvisor.Config enabledCfg = new LinuxPageCacheAdvisor.Config(true, true, 65_536L);

        // Non-Linux OS fails closed without throwing
        final LinuxPageCacheAdvisor windowsAdvisor = new LinuxPageCacheAdvisor(
            () -> enabledCfg,
            "Windows 11",
            tempDir.resolve("no-cgroup"),
            null
        );
        assertFalse(windowsAdvisor.isActive());
        assertNotNull(windowsAdvisor.disableReason());
        assertFalse(windowsAdvisor.adviseDontNeedOffThread(largeFile));
        assertEquals(0L, windowsAdvisor.advisedCount());
        assertEquals(0L, windowsAdvisor.failedCount());

        // Missing libc symbol fails closed without throwing
        final SymbolLookup emptyLookup = name -> Optional.empty();
        final LinuxPageCacheAdvisor missingSymAdvisor = new LinuxPageCacheAdvisor(
            () -> enabledCfg,
            "Linux",
            tempDir.resolve("no-cgroup"),
            emptyLookup
        );
        assertFalse(missingSymAdvisor.isActive());
        assertNotNull(missingSymAdvisor.disableReason());
        assertFalse(missingSymAdvisor.adviseDontNeedOffThread(largeFile));
        assertEquals(0L, missingSymAdvisor.advisedCount());

        // Valid Linux advisor rejects null, missing, directory, and below-threshold files cleanly
        final LinuxPageCacheAdvisor liveAdvisor = new LinuxPageCacheAdvisor(enabledCfg);
        assertFalse(liveAdvisor.adviseDontNeedOffThread(null));
        assertFalse(liveAdvisor.adviseDontNeedOffThread(missingFile));
        assertFalse(liveAdvisor.adviseDontNeedOffThread(tempDir));
        assertFalse(liveAdvisor.adviseDontNeedOffThread(smallFile));
        assertEquals(0L, liveAdvisor.advisedCount());
        assertEquals(0L, liveAdvisor.failedCount());
    }

    @Test
    void tickThreadInvocationThrowsIllegalStateExceptionPerS005(@TempDir final Path tempDir) throws Exception {
        final Path file = tempDir.resolve("r.tick.lca");
        Files.write(file, new byte[80_000]);

        final LinuxPageCacheAdvisor enabledAdvisor = new LinuxPageCacheAdvisor(
            new LinuxPageCacheAdvisor.Config(true, true, 65_536L)
        );
        final LinuxPageCacheAdvisor disabledAdvisor = new LinuxPageCacheAdvisor(
            LinuxPageCacheAdvisor.Config.defaults()
        );

        final AtomicReference<Throwable> enabledErr = new AtomicReference<>();
        final AtomicReference<Throwable> disabledErr = new AtomicReference<>();
        final AtomicReference<Throwable> aliasErr = new AtomicReference<>();

        final TickThread tickThread = new TickThread(() -> {
            try {
                enabledAdvisor.adviseDontNeedOffThread(file);
            } catch (final Throwable t) {
                enabledErr.set(t);
            }
            try {
                disabledAdvisor.adviseDontNeedOffThread(file);
            } catch (final Throwable t) {
                disabledErr.set(t);
            }
            try {
                enabledAdvisor.adviseEvictedRegion(file);
            } catch (final Throwable t) {
                aliasErr.set(t);
            }
        }, "goldleaf-s005-test-tick-thread");
        tickThread.start();
        tickThread.join(5_000L);

        assertTrue(enabledErr.get() instanceof IllegalStateException,
            () -> "Expected IllegalStateException on TickThread, got " + enabledErr.get());
        assertTrue(disabledErr.get() instanceof IllegalStateException,
            () -> "Expected IllegalStateException even when disabled on TickThread, got " + disabledErr.get());
        assertTrue(aliasErr.get() instanceof IllegalStateException,
            () -> "Expected IllegalStateException from adviseEvictedRegion on TickThread, got " + aliasErr.get());
        assertEquals(0L, enabledAdvisor.advisedCount());
    }

    private static int countOpenFdsPointingTo(final Path canonicalTarget) throws IOException {
        final Path procFd = Path.of("/proc/self/fd");
        if (!Files.isDirectory(procFd)) {
            return 0;
        }
        int matches = 0;
        try (Stream<Path> fds = Files.list(procFd)) {
            for (final Path fd : fds.toList()) {
                try {
                    final Path resolved = Files.readSymbolicLink(fd);
                    if (resolved.equals(canonicalTarget)) {
                        matches++;
                    }
                } catch (final IOException ignored) {
                    // Transient FD (such as the directory stream itself) closed while inspecting /proc/self/fd.
                }
            }
        }
        return matches;
    }
}
