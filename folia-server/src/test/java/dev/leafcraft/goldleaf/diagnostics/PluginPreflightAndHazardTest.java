package dev.leafcraft.goldleaf.diagnostics;

import dev.leafcraft.goldleaf.compat.intake.CompatIntakeCache;
import dev.leafcraft.goldleaf.compat.intake.PaperCompatIntakeTransformer;
import io.github.dailystruggle.bytecode.ownership.OwnershipLattice.BridgeStatus;
import io.github.dailystruggle.bytecode.ownership.OwnershipLattice.ObjectOwnership;
import io.github.dailystruggle.bytecode.ownership.OwnershipLattice.ThreadDomain;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshot;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshot.ClassOwnershipEntry;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshot.MethodOwnershipSummary;
import io.github.dailystruggle.bytecode.ownership.ServerOwnershipSnapshotCodec;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginPreflightAndHazardTest {

    @AfterEach
    void tearDown() {
        PluginPreflightDiscoveryHook.clearProviders();
        TickHazardMonitor.clearListeners();
        TickHazardMonitor.resetCounters();
        TickHazardMonitor.setActive(false);
        TickHazardMonitor.setBlameObserverForTest(null);
        TickHazardMonitor.setHazardLogObserverForTest(null);
        TickHazardMonitor.setDiagnosticLogObserverForTest(null);
    }

    @Test
    void preflightRunsOffThreadIsolatesCorruptArchiveAndAbortsWhenFailClosed(@TempDir final Path tempDir)
        throws IOException {
        final Path validJar = tempDir.resolve("valid-plugin.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(validJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: ValidPlugin\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        final Path corruptJar = tempDir.resolve("corrupt-plugin.jar");
        Files.write(corruptJar, new byte[] { 0x50, 0x4B, 0x00, 0x01, 0x02 }); // truncated non-zip bytes

        final String callerThread = Thread.currentThread().getName();
        final AtomicReference<String> workerThread = new AtomicReference<>();
        final AtomicInteger validInspected = new AtomicInteger();

        PluginPreflightDiscoveryHook.registerProvider(archive -> {
            workerThread.set(Thread.currentThread().getName());
            if (archive.equals(validJar)) {
                validInspected.incrementAndGet();
            }
            return List.of();
        });

        // Non-fail-closed mode: records UNREADABLE_ARCHIVE for corruptJar AND still scans validJar
        final PluginPreflightDiscoveryHook.PreflightReport report = PluginPreflightDiscoveryHook.runPreflight(
            List.of(corruptJar, validJar),
            false
        );
        assertNotEquals(callerThread, workerThread.get(), "preflight must execute off the caller thread");
        assertEquals(2, report.scannedArchives().size());
        assertEquals(1, validInspected.get(), "valid archive must still be inspected after corrupt archive");
        assertTrue(report.hasCriticalFindings());
        assertTrue(report.findings().stream().anyMatch(f -> "UNREADABLE_ARCHIVE".equals(f.code())));

        // Fail-closed CI mode: aborts boot deterministically
        assertThrows(
            IllegalStateException.class,
            () -> PluginPreflightDiscoveryHook.runPreflight(List.of(corruptJar, validJar), true)
        );
    }

    @Test
    void hazardMonitorIdleByDefaultCountsAccuratelyAndQuarantinesFaultyListener() {
        assertFalse(TickHazardMonitor.isActive());

        // When inactive, nothing is counted
        TickHazardMonitor.recordSyncChunkLoad("world", 1, 2, "ExampleCaller");
        TickHazardMonitor.recordTickIfStalled(1L, TimeUnit.MILLISECONDS.toNanos(250), "region_tick");
        TickHazardMonitor.recordWrongRegionAccess("wrong region", "ctx");
        assertEquals(0L, TickHazardMonitor.syncChunkLoadCount());
        assertEquals(0L, TickHazardMonitor.tickStallCount());
        assertEquals(0L, TickHazardMonitor.wrongRegionAccessCount());

        // Enable hooks and attach one faulty + one healthy listener
        TickHazardMonitor.setActive(true);
        final AtomicInteger faultyCalls = new AtomicInteger();
        final AtomicInteger healthySync = new AtomicInteger();
        final AtomicInteger healthyStall = new AtomicInteger();
        final AtomicInteger healthyWrong = new AtomicInteger();

        TickHazardMonitor.registerListener(new TickHazardListener() {
            @Override
            public void onSyncChunkLoad(final String worldName, final int chunkX, final int chunkZ, final String callerClass) {
                faultyCalls.incrementAndGet();
                throw new RuntimeException("simulated listener crash");
            }
        });
        TickHazardMonitor.registerListener(new TickHazardListener() {
            @Override
            public void onSyncChunkLoad(final String worldName, final int chunkX, final int chunkZ, final String callerClass) {
                healthySync.incrementAndGet();
            }

            @Override
            public void onTickStall(final long regionId, final long durationNanos, final String tickPhase) {
                healthyStall.incrementAndGet();
            }

            @Override
            public void onWrongRegionAccess(final String reason, final String context) {
                healthyWrong.incrementAndGet();
            }
        });

        TickHazardMonitor.recordSyncChunkLoad("world", 0, 0, "PluginA");
        TickHazardMonitor.recordSyncChunkLoad("world", 1, 1, "PluginB");
        TickHazardMonitor.recordTickIfStalled(7L, TimeUnit.MILLISECONDS.toNanos(50), "region_tick");  // below 100 ms
        TickHazardMonitor.recordTickIfStalled(7L, TimeUnit.MILLISECONDS.toNanos(150), "region_tick"); // above 100 ms
        TickHazardMonitor.recordWrongRegionAccess("cross-region write", "region=7");

        assertEquals(1, faultyCalls.get(), "faulty listener must be quarantined after first throw");
        assertEquals(2L, TickHazardMonitor.syncChunkLoadCount());
        assertEquals(1L, TickHazardMonitor.tickStallCount());
        assertEquals(1L, TickHazardMonitor.wrongRegionAccessCount());
        assertEquals(2, healthySync.get());
        assertEquals(1, healthyStall.get());
        assertEquals(1, healthyWrong.get());
    }

    @Test
    void goldLeafConfigValidatesDiagnosticsBoundsFailClosed() {
        final GoldLeafConfig badListeners = GoldLeafConfig.defaults();
        badListeners.diagnostics.chunkTelemetryMaxListeners = 0;
        assertThrows(ConfigurateException.class, badListeners::validate);

        final GoldLeafConfig badThreshold = GoldLeafConfig.defaults();
        badThreshold.diagnostics.runtimeHazardStallThresholdMs = 19;
        assertThrows(ConfigurateException.class, badThreshold::validate);
    }

    @Test
    void preflightNeverLoadsScannedPluginClasses(@TempDir final Path tempDir) throws IOException {
        final String sentinelProp = "goldleaf.test.clinit.executed";
        System.clearProperty(sentinelProp);
        final Path pluginJar = tempDir.resolve("sentinel-plugin.jar");
        final byte[] sentinelClassBytes = buildSentinelClinitClass(
            "com/example/sentinel/NeverLoadMePlugin",
            sentinelProp
        );
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(pluginJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: SentinelPlugin\nmain: com.example.sentinel.NeverLoadMePlugin\nfolia-supported: true\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/sentinel/NeverLoadMePlugin.class"));
            zos.write(sentinelClassBytes);
            zos.closeEntry();
        }

        PluginPreflightDiscoveryHook.registerProvider(BytecodeFoliaPreflightProvider.instance());
        final PluginPreflightDiscoveryHook.PreflightReport report = PluginPreflightDiscoveryHook.runPreflight(
            List.of(pluginJar),
            false
        );

        assertEquals(1, report.scannedArchives().size());
        assertNull(
            System.getProperty(sentinelProp),
            "preflight MUST NOT load plugin classes or trigger <clinit>"
        );
        assertThrows(
            ClassNotFoundException.class,
            () -> Class.forName("com.example.sentinel.NeverLoadMePlugin", false, getClass().getClassLoader()),
            "scanned plugin class must never be defined on any active classloader"
        );
    }

    @Test
    void bytecodeApiPreflightDetectsUnmanagedThreadAndWritesReports(@TempDir final Path tempDir) throws IOException {
        final Path pluginJar = tempDir.resolve("thread-spawner.jar");
        final byte[] listenerBytes = buildUnmanagedThreadListenerClass("com/example/spawner/RawThreadListener");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(pluginJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: ThreadSpawner\nmain: com.example.spawner.RawThreadListener\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/spawner/RawThreadListener.class"));
            zos.write(listenerBytes);
            zos.closeEntry();
        }

        final Path reportDir = tempDir.resolve("preflight-reports");
        final Path previousDir = PluginPreflightDiscoveryHook.reportOutputDirectory();
        PluginPreflightDiscoveryHook.setReportOutputDirectory(reportDir);
        try {
            PluginPreflightDiscoveryHook.registerProvider(BytecodeFoliaPreflightProvider.instance());
            final PluginPreflightDiscoveryHook.PreflightReport report = PluginPreflightDiscoveryHook.runPreflight(
                List.of(pluginJar),
                false,
                true
            );

            assertEquals(1, report.scannedArchives().size());
            assertEquals(1, report.warnCount());
            assertTrue(
                report.findings().stream().anyMatch(f -> BytecodeFoliaPreflightProvider.CODE_FOLIA_UNDECLARED.equals(f.code())),
                "missing folia-supported must be flagged"
            );
            assertTrue(
                report.findings().stream().anyMatch(f -> BytecodeFoliaPreflightProvider.CODE_UNMANAGED_THREAD_SPAWN.equals(f.code())),
                ":bytecode-api must detect unmanaged raw Thread spawn"
            );
            final String summary = PluginPreflightDiscoveryHook.formatSummaryTable(report, false);
            assertTrue(summary.contains("WARN=1"), "summary table must report WARN=1");
            assertTrue(summary.contains("thread-spawner.jar"), "summary table must list archive name");

            final Path jsonReport = reportDir.resolve("latest-preflight.json");
            final Path mdReport = reportDir.resolve("latest-preflight.md");
            assertTrue(Files.isRegularFile(jsonReport), "JSON preflight report must be written");
            assertTrue(Files.isRegularFile(mdReport), "Markdown preflight report must be written");
            assertTrue(Files.readString(jsonReport, StandardCharsets.UTF_8).contains("UNMANAGED_THREAD_SPAWN"));
            assertTrue(Files.readString(mdReport, StandardCharsets.UTF_8).contains("thread-spawner.jar"));
        } finally {
            PluginPreflightDiscoveryHook.setReportOutputDirectory(previousDir);
        }
    }

    @Test
    void hazardMonitorResolvesCallerWhenListenersActiveAndStaysFastWhenIdle() {
        TickHazardMonitor.setActive(false);
        final int iterations = 200_000;
        final long startNanos = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            TickHazardMonitor.recordSyncChunkLoad("world", i, i, null);
            TickHazardMonitor.recordTickIfStalled(1L, 500_000_000L, "region_tick");
            TickHazardMonitor.recordWrongRegionAccess("wrong", "ctx");
        }
        final long elapsedNanos = System.nanoTime() - startNanos;
        assertEquals(0L, TickHazardMonitor.syncChunkLoadCount());
        assertEquals(0L, TickHazardMonitor.tickStallCount());
        assertEquals(0L, TickHazardMonitor.wrongRegionAccessCount());
        // Idle path must remain sub-microsecond even on slow/contended CI runners
        assertTrue(
            elapsedNanos < TimeUnit.MILLISECONDS.toNanos(500),
            "idle hazard monitor fast path took too long: " + elapsedNanos + " ns"
        );

        TickHazardMonitor.setActive(true);
        final AtomicReference<String> capturedCaller = new AtomicReference<>();
        TickHazardMonitor.registerListener(new TickHazardListener() {
            @Override
            public void onSyncChunkLoad(final String worldName, final int chunkX, final int chunkZ, final String callerClass) {
                capturedCaller.set(callerClass);
            }
        });
        assertTrue(TickHazardMonitor.hasActiveListeners());
        TickHazardMonitor.recordSyncChunkLoad("world", 3, 4, null);
        assertNotNull(capturedCaller.get(), "callerClass must be resolved via StackWalker when listeners are active");
        assertTrue(
            capturedCaller.get().contains("PluginPreflightAndHazardTest"),
            "resolved caller should attribute to the invoking class, got: " + capturedCaller.get()
        );
    }

    @Test
    void wrongRegionBlameResolvesArchiveAndCompatTierAsynchronouslyWhenMonitorInactive(@TempDir final Path tempDir)
        throws Exception {
        final String internalName = "com/example/blame/OffRegionCaller";
        final String binaryName = "com.example.blame.OffRegionCaller";
        final byte[] callerBytes = buildWrongRegionTriggerClass(internalName);

        final Path pluginJar = tempDir.resolve("blame-plugin.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(pluginJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: BlamePlugin\nversion: 1.0\nmain: com.example.blame.OffRegionCaller\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry(internalName + ".class"));
            zos.write(callerBytes);
            zos.closeEntry();
        }

        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("blame_cache"), "26.3", "adr044-v2"));
        assertTrue(transformer.evaluateArchive(pluginJar, false).allowed());

        final TickHazardMonitor.ClassOwnerResolver prevResolver = TickHazardMonitor.classOwnerResolver();
        final CompletableFuture<TickHazardMonitor.WrongRegionBlame> capturedBlame = new CompletableFuture<>();
        TickHazardMonitor.setActive(false);
        TickHazardMonitor.resetCounters();
        TickHazardMonitor.setClassOwnerResolver(transformer::describeClassOwner);
        TickHazardMonitor.setBlameObserverForTest(capturedBlame::complete);
        try {
            final ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
                Class<?> define(final String fqcn, final byte[] bytes) {
                    return defineClass(fqcn, bytes, 0, bytes.length);
                }
            };
            final Class<?> callerClass = (Class<?>) loader.getClass()
                .getDeclaredMethod("define", String.class, byte[].class)
                .invoke(loader, binaryName, callerBytes);
            final String callerThreadName = Thread.currentThread().getName();
            callerClass.getMethod("trigger").invoke(null);

            assertFalse(TickHazardMonitor.isActive());
            assertEquals(0L, TickHazardMonitor.wrongRegionAccessCount(),
                "wrongRegionAccessCount must remain 0 when TickHazardMonitor is inactive");

            final TickHazardMonitor.WrongRegionBlame blame = capturedBlame.get(5, TimeUnit.SECONDS);
            assertNotNull(blame);
            assertEquals(binaryName, blame.callerClass());
            assertEquals("blame-plugin.jar [COMPAT_AUTO_BRIDGED]", blame.ownerDescription());
            assertNotEquals(callerThreadName, blame.workerThreadName(),
                "blame attribution must run asynchronously off the caller thread (S-005)");
        } finally {
            TickHazardMonitor.setBlameObserverForTest(null);
            TickHazardMonitor.setClassOwnerResolver(prevResolver);
        }
    }

    @Test
    void offlineAuditCliSupportsOwnershipSnapshotOverrideAndFailsClosedOnCorruptFile(@TempDir final Path tempDir)
        throws Exception {
        final Path pluginsDir = tempDir.resolve("plugins");
        Files.createDirectories(pluginsDir);

        // Build a minimal plugin JAR whose Thread#run calls org/bukkit/World#setBlock
        final Path pluginJar = pluginsDir.resolve("async-world-plugin.jar");
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/AsyncWorldTask", null,
            "java/lang/Thread", null);
        final MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
        run.visitCode();
        run.visitInsn(Opcodes.ACONST_NULL);
        run.visitInsn(Opcodes.ACONST_NULL);
        run.visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/bukkit/World", "setBlock", "(Ljava/lang/Object;)V", true);
        run.visitInsn(Opcodes.RETURN);
        run.visitMaxs(2, 1);
        run.visitEnd();
        cw.visitEnd();
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(pluginJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: AsyncWorldPlugin\nversion: 1.0\nmain: com.example.AsyncWorldTask\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/AsyncWorldTask.class"));
            zos.write(cw.toByteArray());
            zos.closeEntry();
        }

        // Write a valid compact ServerOwnershipSnapshot requiring REGION_TICK for World#setBlock
        final Path snapshotFile = tempDir.resolve("contracts.bin");
        final MethodOwnershipSummary worldSetBlock = new MethodOwnershipSummary(
            "org/bukkit/World", "setBlock", "(Ljava/lang/Object;)V",
            ThreadDomain.REGION_TICK, List.of(ObjectOwnership.OWNED_CURRENT_REGION),
            ObjectOwnership.UNKNOWN, BridgeStatus.NONE, java.util.Set.of(), false, true, "fp-world"
        );
        final ServerOwnershipSnapshot snap = new ServerOwnershipSnapshot(
            ServerOwnershipSnapshot.SCHEMA_VERSION,
            true,
            1L,
            "test-rev",
            java.util.Map.of("org/bukkit/World", new ClassOwnershipEntry(
                "org/bukkit/World", "sha", null, List.of(), List.of(worldSetBlock)
            )),
            List.of(),
            java.util.Map.of()
        );
        ServerOwnershipSnapshotCodec.writeBinary(snapshotFile, snap);

        final OfflinePluginAuditCli.Options parsed = OfflinePluginAuditCli.parseArgs(new String[]{
            "--dir", pluginsDir.toString(),
            "--ownership-snapshot", snapshotFile.toString(),
            "--fail-on-warn"
        });
        assertEquals(snapshotFile, parsed.ownershipSnapshot());

        final OfflinePluginAuditCli.AuditResult auditResult = OfflinePluginAuditCli.run(parsed);
        assertEquals(1, auditResult.exitCode(),
            "--fail-on-warn must return exit=1 when unbridged OWNERSHIP_OFF_THREAD_CALL is flagged");
        assertTrue(auditResult.report().findings().stream()
                .anyMatch(f -> "OWNERSHIP_OFF_THREAD_CALL".equals(f.code())),
            "Expected OWNERSHIP_OFF_THREAD_CALL finding from --ownership-snapshot override, got: "
                + auditResult.report().findings());

        // Corrupt snapshot file must fail closed with exit code 2 and CRITICAL diagnostic (S-004)
        final Path corruptFile = tempDir.resolve("corrupt.bin");
        Files.write(corruptFile, new byte[]{'B', 'A', 'D', '!', 0, 1, 2, 3});
        final OfflinePluginAuditCli.Options corruptOpts = OfflinePluginAuditCli.parseArgs(new String[]{
            "--dir", pluginsDir.toString(),
            "--ownership-snapshot", corruptFile.toString()
        });
        final OfflinePluginAuditCli.AuditResult corruptResult = OfflinePluginAuditCli.run(corruptOpts);
        assertEquals(2, corruptResult.exitCode());
        assertTrue(corruptResult.report().findings().stream()
            .anyMatch(f -> "OWNERSHIP_SNAPSHOT_LOAD_ERROR".equals(f.code())));
    }

    @Test
    void firstLoadDiskCachePersistsReloadsFailsClosedOnCorruptionAndPreservesLastReport(@TempDir final Path tempDir)
        throws IOException {
        final Path pluginJar = tempDir.resolve("sample-first-load.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(pluginJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: FirstLoadSample\nversion: 1.0\nfolia-supported: true\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("sample/SafeCmd.class"));
            zos.write(buildWrongRegionTriggerClass("sample/SafeCmd"));
            zos.closeEntry();
        }

        final CompatIntakeCache diskCache = new CompatIntakeCache(tempDir, "26.3");
        BytecodeFoliaPreflightProvider.clearReportCacheForTest();

        // 1. First load: cache miss -> persists atomic report to disk
        final BytecodeFoliaPreflightProvider.ArchiveClassification first =
            BytecodeFoliaPreflightProvider.classifyArchiveWithCache(pluginJar, diskCache);
        assertFalse(first.cacheHit(), "First load must perform full analysis (cacheHit=false)");
        assertNotNull(first.report());

        final String jarSha = CompatIntakeCache.sha256Hex(pluginJar);
        final String snapKey = BytecodeFoliaPreflightProvider.snapshotCacheKey(
            BytecodeFoliaPreflightProvider.activeOwnershipSnapshot()
        );
        final Path cachedFile = diskCache.resolveAnalysisReportPath(jarSha, snapKey);
        assertTrue(Files.isRegularFile(cachedFile), "First load must persist report to " + cachedFile);

        // 2. Simulate restart by clearing RAM cache -> second load must hit disk cache!
        BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        final BytecodeFoliaPreflightProvider.ArchiveClassification second =
            BytecodeFoliaPreflightProvider.classifyArchiveWithCache(pluginJar, diskCache);
        assertTrue(second.cacheHit(), "Second load after restart must reload from disk cache (cacheHit=true)");
        assertEquals(first.report(), second.report(), "Disk-cached report must round-trip losslessly");

        // 3. Corrupt cached report on disk -> fail closed (S-004) and recompute cleanly!
        Files.write(cachedFile, new byte[]{'G', 'L', 'A', 'R', 0, 1, 9, 9, 9, 9});
        BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        final BytecodeFoliaPreflightProvider.ArchiveClassification recovered =
            BytecodeFoliaPreflightProvider.classifyArchiveWithCache(pluginJar, diskCache);
        assertFalse(recovered.cacheHit(), "Corrupt disk cache must fail closed to fresh analysis");
        assertEquals(first.report(), recovered.report());

        // 4. PluginPreflightDiscoveryHook#runPreflight(List.of()) must not clobber a prior non-empty lastReport
        PluginPreflightDiscoveryHook.registerProvider(archive -> List.of());
        PluginPreflightDiscoveryHook.runPreflight(List.of(pluginJar), false);
        assertEquals(1, PluginPreflightDiscoveryHook.lastReport().scannedArchives().size());
        PluginPreflightDiscoveryHook.runPreflight(List.of(), false);
        assertEquals(1, PluginPreflightDiscoveryHook.lastReport().scannedArchives().size(),
            "Empty secondary directory scan must preserve prior non-empty preflight report");
    }

    @Test
    void mapCausalFindingDowngradesAdr044BridgedSchedulerButKeepsUnbridgedWorldSinkCritical(@TempDir final Path tempDir) {
        final Path jar = tempDir.resolve("bridge-check.jar");
        final io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding bridged =
            new io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding(
                "F-1",
                "bridge-check.jar",
                2,
                io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.FindingKind.CAUSAL_ASYNC_MAIN_THREAD_SINK,
                io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.ConfidenceTier.CONFIRMED,
                100,
                "sample.Listener#onJoin",
                "folia-supported: true",
                "Active entrypoint Listener#onJoin causally reaches Folia runtime exception sink [Bukkit#getScheduler, BukkitScheduler#runTaskLater] without a Folia branch guard.",
                "Use RegionScheduler",
                List.of("sample.Listener#onJoin -> BukkitScheduler#runTaskLater"),
                "",
                true
            );
        final PluginPreflightDiscoveryHook.PreflightFinding mappedBridged =
            BytecodeFoliaPreflightProvider.mapCausalFinding(jar, bridged);
        assertEquals(PluginPreflightDiscoveryHook.FindingSeverity.INFO, mappedBridged.severity(),
            "ADR-044 bridged BukkitScheduler sink must downgrade from CRITICAL to INFO");

        final io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding unbridged =
            new io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.CausalFinding(
                "F-2",
                "bridge-check.jar",
                2,
                io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.FindingKind.CAUSAL_ASYNC_MAIN_THREAD_SINK,
                io.github.dailystruggle.bytecode.BytecodeCausalGraphScanner.ConfidenceTier.CONFIRMED,
                100,
                "sample.AsyncWorker#run",
                "folia-supported: true",
                "Async task reaches main-thread world mutator sink [World#setBlock] off region thread.",
                "Dispatch to RegionScheduler",
                List.of("sample.AsyncWorker#run -> World#setBlock"),
                ""
            );
        final PluginPreflightDiscoveryHook.PreflightFinding mappedUnbridged =
            BytecodeFoliaPreflightProvider.mapCausalFinding(jar, unbridged);
        assertEquals(PluginPreflightDiscoveryHook.FindingSeverity.CRITICAL, mappedUnbridged.severity(),
            "Unbridged async world mutator sink must remain CRITICAL");
    }

    @Test
    void unifiedPreflightIgnoresNonCodeDataAssetsCustomPlayerTypesAndInvalidatesOldCacheSchema(@TempDir final Path tempDir)
        throws Exception {
        // 1. Plugin JAR with bundled non-code malformed .zip schematic, .zst GeoIP DB,
        //    and async call to plugin-owned com.example.PlayerData#teleport -> SAFE (dual-scanner parity!)
        final Path srcRoot = tempDir.resolve("src_parity");
        final Path outRoot = tempDir.resolve("out_parity");
        Files.createDirectories(srcRoot.resolve("com/example"));
        Files.createDirectories(outRoot);
        final Path pdJava = srcRoot.resolve("com/example/PlayerData.java");
        final Path mainJava = srcRoot.resolve("com/example/ParityPlugin.java");
        Files.writeString(pdJava,
            "package com.example; public final class PlayerData { public void teleport(String dst) {} }\n",
            StandardCharsets.UTF_8);
        Files.writeString(mainJava,
            "package com.example;\n"
                + "import java.util.concurrent.CompletableFuture;\n"
                + "public final class ParityPlugin {\n"
                + "  public void onEnable() {\n"
                + "    PlayerData pd = new PlayerData();\n"
                + "    CompletableFuture.runAsync(() -> pd.teleport(\"spawn\"));\n"
                + "  }\n"
                + "}\n",
            StandardCharsets.UTF_8);
        final int rc = javax.tools.ToolProvider.getSystemJavaCompiler()
            .run(null, null, null, "-d", outRoot.toString(), pdJava.toString(), mainJava.toString());
        assertEquals(0, rc, "Failed compiling parity plugin fixture");

        final Path parityJar = tempDir.resolve("parity-assets-plugin.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(parityJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: ParityPlugin\nmain: com.example.ParityPlugin\nfolia-supported: true\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/PlayerData.class"));
            zos.write(Files.readAllBytes(outRoot.resolve("com/example/PlayerData.class")));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/ParityPlugin.class"));
            zos.write(Files.readAllBytes(outRoot.resolve("com/example/ParityPlugin.class")));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("schematics/arena.zip"));
            zos.write("NON_ZIP_SCHEMATIC_BYTES".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("geoip/GeoLite2.mmdb.zst"));
            zos.write(new byte[] { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD });
            zos.closeEntry();
        }

        PluginPreflightDiscoveryHook.clearProviders();
        PluginPreflightDiscoveryHook.registerProvider(BytecodeFoliaPreflightProvider.instance());
        final PluginPreflightDiscoveryHook.PreflightReport report = PluginPreflightDiscoveryHook.runPreflight(
            List.of(parityJar),
            false
        );
        assertEquals(PluginPreflightDiscoveryHook.ArchiveVerdict.SAFE, report.verdictsByArchive().get(parityJar),
            "Non-code .zip/.zst assets and plugin-owned PlayerData#teleport must classify SAFE: " + report.findings());
        assertFalse(report.hasCriticalFindings(),
            "Must produce zero CRITICAL findings: " + report.findings());

        // 2. CompatIntakeCache adr044-v7 misses stale adr044-v4 entries cleanly.
        assertEquals("adr044-v7", CompatIntakeCache.COMPAT_SCHEMA_VERSION);
        final Path cacheDir = tempDir.resolve("compat-cache");
        final CompatIntakeCache oldCache = new CompatIntakeCache(cacheDir, "26.3", "adr044-v4");
        final CompatIntakeCache newCache = new CompatIntakeCache(cacheDir, "26.3", CompatIntakeCache.COMPAT_SCHEMA_VERSION);
        final io.github.dailystruggle.bytecode.CompatStaticAnalysisReport classified =
            BytecodeFoliaPreflightProvider.classifyArchive(parityJar);
        oldCache.putCachedAnalysisReport("deadbeef", "static", classified);
        assertNotNull(oldCache.getCachedAnalysisReport("deadbeef", "static"));
        assertNull(newCache.getCachedAnalysisReport("deadbeef", "static"),
            "Upgraded adr044-v5 cache schema must miss stale adr044-v4 reports");
    }

    @Test
    void hazardMonitorEmitsOffTickHazardLogsAndSummaryWhenActive() throws Exception {
        final String callerThread = Thread.currentThread().getName();
        final java.util.List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(3);
        final AtomicReference<String> workerThread = new AtomicReference<>();

        TickHazardMonitor.setHazardLogObserverForTest(msg -> {
            workerThread.set(Thread.currentThread().getName());
            logged.add(msg);
            latch.countDown();
        });

        // Inactive: nothing emitted and summary reflects zero counts
        TickHazardMonitor.recordSyncChunkLoad("world", 1, 2, "TestCaller");
        assertTrue(logged.isEmpty());
        assertTrue(TickHazardMonitor.formatSummaryLine().contains("active=false"));
        assertTrue(TickHazardMonitor.formatSummaryLine().contains("syncChunkLoads=0"));

        // Active: emits structured off-tick [GoldLeaf-Hazard] lines and exact summary counters
        TickHazardMonitor.setActive(true);
        TickHazardMonitor.recordSyncChunkLoad("world", 3, 4, "TestPlugin#load");
        TickHazardMonitor.recordTickIfStalled(7L, TimeUnit.MILLISECONDS.toNanos(180), "region_tick");
        TickHazardMonitor.recordWrongRegionAccess("wrong region", "chunk=(3,4)");

        assertTrue(latch.await(5, TimeUnit.SECONDS), "expected 3 async hazard log events");
        assertNotNull(workerThread.get());
        assertNotEquals(callerThread, workerThread.get(), "hazard logging must execute off the calling tick thread");
        assertTrue(logged.stream().anyMatch(m -> m.startsWith("[GoldLeaf-Hazard] SYNC_CHUNK_LOAD ") && m.contains("TestPlugin#load")));
        assertTrue(logged.stream().anyMatch(m -> m.startsWith("[GoldLeaf-Hazard] TICK_STALL ") && m.contains("region=7")));
        assertTrue(logged.stream().anyMatch(m -> m.startsWith("[GoldLeaf-Hazard] WRONG_REGION_ACCESS ") && m.contains("wrong region")));

        final String summary = TickHazardMonitor.formatSummaryLine();
        assertTrue(summary.startsWith("[GoldLeaf-Hazard-Summary] active=true"));
        assertTrue(summary.contains("syncChunkLoads=1"));
        assertTrue(summary.contains("tickStalls=1"));
        assertTrue(summary.contains("wrongRegionAccesses=1"));

        // Auto-resolved caller (null) also records concrete site=<Class#method:line> for root-cause attribution
        final java.util.concurrent.CountDownLatch siteLatch = new java.util.concurrent.CountDownLatch(1);
        final AtomicReference<String> autoLog = new AtomicReference<>();
        TickHazardMonitor.setHazardLogObserverForTest(msg -> {
            autoLog.set(msg);
            siteLatch.countDown();
        });
        TickHazardMonitor.recordSyncChunkLoad("world", 9, -4, null);
        assertTrue(siteLatch.await(5, TimeUnit.SECONDS), "expected auto-resolved SYNC_CHUNK_LOAD hazard log");
        assertNotNull(autoLog.get());
        assertTrue(
            autoLog.get().contains("site=dev.leafcraft.goldleaf.diagnostics.PluginPreflightAndHazardTest#hazardMonitorEmitsOffTickHazardLogsAndSummaryWhenActive:"),
            "expected concrete site frame in SYNC_CHUNK_LOAD log, got: " + autoLog.get()
        );
    }

    @Test
    void preflightSurfacesConfirmedBackdoorAsCriticalAndReachableCweAsWarningAndHonorsSha256Allowlist(
        @TempDir final Path tempDir
    ) throws Exception {
        final byte[] backdoorClass = compileFixtureClass(
            tempDir,
            "com.example.sec.ChatBackdoorPlugin",
            "package com.example.sec;\n"
                + "import org.bukkit.entity.Player;\n"
                + "import org.bukkit.event.EventHandler;\n"
                + "import org.bukkit.event.Listener;\n"
                + "import org.bukkit.event.player.AsyncPlayerChatEvent;\n"
                + "import org.bukkit.plugin.java.JavaPlugin;\n"
                + "public final class ChatBackdoorPlugin extends JavaPlugin implements Listener {\n"
                + "  @EventHandler\n"
                + "  public void onChat(AsyncPlayerChatEvent event) {\n"
                + "    Player p = event.getPlayer();\n"
                + "    if (\"#opme\".equals(event.getMessage())) {\n"
                + "      p.setOp(true);\n"
                + "    }\n"
                + "  }\n"
                + "}\n"
        );
        final Path backdoorJar = tempDir.resolve("backdoor-plugin.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(backdoorJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: BackdoorPlugin\nversion: 1.0\nmain: com.example.sec.ChatBackdoorPlugin\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/sec/ChatBackdoorPlugin.class"));
            zos.write(backdoorClass);
            zos.closeEntry();
        }

        final byte[] sqliClass = compileFixtureClass(
            tempDir,
            "com.example.sec.SqliCommandPlugin",
            "package com.example.sec;\n"
                + "import java.sql.Statement;\n"
                + "import org.bukkit.command.Command;\n"
                + "import org.bukkit.command.CommandExecutor;\n"
                + "import org.bukkit.command.CommandSender;\n"
                + "public final class SqliCommandPlugin implements CommandExecutor {\n"
                + "  private Statement stmt;\n"
                + "  @Override\n"
                + "  public boolean onCommand(CommandSender s, Command c, String l, String[] args) {\n"
                + "    try { runQuery(args[0]); } catch (Exception ex) { throw new RuntimeException(ex); }\n"
                + "    return true;\n"
                + "  }\n"
                + "  private void runQuery(String name) throws Exception {\n"
                + "    stmt.executeQuery(\"SELECT * FROM players WHERE name = '\" + name + \"'\");\n"
                + "  }\n"
                + "}\n"
        );
        final Path sqliJar = tempDir.resolve("sqli-plugin.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(sqliJar))) {
            zos.putNextEntry(new ZipEntry("plugin.yml"));
            zos.write("name: SqliPlugin\nversion: 1.0\nmain: com.example.sec.SqliCommandPlugin\n"
                .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("com/example/sec/SqliCommandPlugin.class"));
            zos.write(sqliClass);
            zos.closeEntry();
        }

        final String backdoorSha = CompatIntakeCache.sha256Hex(backdoorJar);
        BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        final GoldLeafConfig.Diagnostics diag = GoldLeafConfig.get().diagnostics;
        final boolean prevSecurityPreflight = diag.pluginSecurityPreflight;
        final List<String> prevAllowlist = List.copyOf(diag.pluginSecurityAllowlistSha256);
        try {
            // 0. Boot security preflight and backdoor blocking default to opt-in (false).
            final GoldLeafConfig freshDefaults = GoldLeafConfig.defaults();
            assertFalse(freshDefaults.diagnostics.pluginSecurityPreflight,
                "diagnostics.plugin-security-preflight must default to false (opt-in)");
            assertFalse(freshDefaults.diagnostics.pluginSecurityBlockBackdoors,
                "diagnostics.plugin-security-block-backdoors must default to false (opt-in)");

            diag.pluginSecurityPreflight = false;
            diag.pluginSecurityAllowlistSha256.clear();
            final List<PluginPreflightDiscoveryHook.PreflightFinding> defaultBootBackdoor =
                BytecodeFoliaPreflightProvider.instance().inspectArchive(backdoorJar);
            assertFalse(
                defaultBootBackdoor.stream().anyMatch(f -> f.code() != null && f.code().startsWith("SEC-")),
                "Default boot preflight (pluginSecurityPreflight=false) must suppress SEC-* findings, got: "
                    + defaultBootBackdoor
            );
            final List<PluginPreflightDiscoveryHook.PreflightFinding> defaultBootSqli =
                BytecodeFoliaPreflightProvider.instance().inspectArchive(sqliJar);
            assertFalse(
                defaultBootSqli.stream().anyMatch(f -> f.code() != null && f.code().startsWith("SEC-")),
                "Default boot preflight (pluginSecurityPreflight=false) must suppress CWE warnings, got: "
                    + defaultBootSqli
            );

            // 0b. OfflinePluginAuditCli defaults to compatibility-only (suppressing SEC-* findings)
            //     and enables security checks when --security is passed (--no-security stays accepted).
            final Path cliDir = tempDir.resolve("cli-sec-plugins");
            Files.createDirectories(cliDir);
            Files.copy(backdoorJar, cliDir.resolve("backdoor-plugin.jar"));
            Files.copy(sqliJar, cliDir.resolve("sqli-plugin.jar"));

            final OfflinePluginAuditCli.Options cliDefaultOpts = OfflinePluginAuditCli.parseArgs(new String[]{
                "--dir", cliDir.toString()
            });
            assertFalse(cliDefaultOpts.includeSecurity(), "OfflinePluginAuditCli must default to compatibility-only");
            final OfflinePluginAuditCli.AuditResult cliDefaultRes = OfflinePluginAuditCli.run(cliDefaultOpts);
            assertFalse(
                cliDefaultRes.report().findings().stream().anyMatch(f -> f.code() != null && f.code().startsWith("SEC-")),
                "Default CLI run must suppress SEC-* findings, got: " + cliDefaultRes.report().findings()
            );

            final OfflinePluginAuditCli.Options cliSecOpts = OfflinePluginAuditCli.parseArgs(new String[]{
                "--dir", cliDir.toString(),
                "--security"
            });
            assertTrue(cliSecOpts.includeSecurity(), "--security must enable CLI security findings");
            final OfflinePluginAuditCli.AuditResult cliSecRes = OfflinePluginAuditCli.run(cliSecOpts);
            assertEquals(1, cliSecRes.exitCode(), "CLI --security must exit 1 on CRITICAL confirmed backdoor");
            assertTrue(
                cliSecRes.report().findings().stream()
                    .anyMatch(f -> BytecodeFoliaPreflightProvider.CODE_SECURITY_FORCE_OP_BACKDOOR.equals(f.code())),
                "CLI --security run must surface SEC-FORCE-OP-BACKDOOR"
            );
            assertTrue(
                cliSecRes.report().findings().stream()
                    .anyMatch(f -> "SEC-SQL-INJECTION".equals(f.code())),
                "CLI --security run must surface SEC-SQL-INJECTION"
            );

            final OfflinePluginAuditCli.Options cliNoSecOpts = OfflinePluginAuditCli.parseArgs(new String[]{
                "--dir", cliDir.toString(),
                "--security",
                "--no-security"
            });
            assertFalse(cliNoSecOpts.includeSecurity(), "--no-security must override --security");
            final OfflinePluginAuditCli.AuditResult cliNoSecRes = OfflinePluginAuditCli.run(cliNoSecOpts);
            assertFalse(
                cliNoSecRes.report().findings().stream().anyMatch(f -> f.code() != null && f.code().startsWith("SEC-")),
                "--no-security must suppress SEC-* findings in CLI report, got: " + cliNoSecRes.report().findings()
            );

            // 1. Opt-in boot preflight (pluginSecurityPreflight=true) surfaces confirmed backdoor as CRITICAL
            //    with archive SHA-256 and aborts fail-closed boot.
            diag.pluginSecurityPreflight = true;
            final List<PluginPreflightDiscoveryHook.PreflightFinding> backdoorFindings =
                BytecodeFoliaPreflightProvider.instance().inspectArchive(backdoorJar);
            assertTrue(
                backdoorFindings.stream().anyMatch(f ->
                    BytecodeFoliaPreflightProvider.CODE_SECURITY_FORCE_OP_BACKDOOR.equals(f.code())
                        && f.severity() == PluginPreflightDiscoveryHook.FindingSeverity.CRITICAL
                        && f.message().contains(backdoorSha)),
                "Expected CRITICAL SEC-FORCE-OP-BACKDOOR finding with SHA-256, got: " + backdoorFindings
            );
            PluginPreflightDiscoveryHook.registerProvider(BytecodeFoliaPreflightProvider.instance());
            assertThrows(
                IllegalStateException.class,
                () -> PluginPreflightDiscoveryHook.runPreflight(List.of(backdoorJar), true)
            );

            // 2. Reachable CWE surfaces as WARNING under opt-in boot preflight.
            final List<PluginPreflightDiscoveryHook.PreflightFinding> sqliFindings =
                BytecodeFoliaPreflightProvider.instance().inspectArchive(sqliJar);
            assertTrue(
                sqliFindings.stream().anyMatch(f ->
                    "SEC-SQL-INJECTION".equals(f.code())
                        && f.severity() == PluginPreflightDiscoveryHook.FindingSeverity.WARNING),
                "Expected WARNING SEC-SQL-INJECTION finding, got: " + sqliFindings
            );
            assertFalse(
                sqliFindings.stream().anyMatch(f ->
                    "SEC-SQL-INJECTION".equals(f.code())
                        && f.severity() == PluginPreflightDiscoveryHook.FindingSeverity.CRITICAL),
                "Reachable CWE must default to WARNING rather than CRITICAL"
            );

            // 3. Explicit SHA-256 allowlist downgrades confirmed backdoor preflight finding to INFO [ALLOWLISTED].
            diag.pluginSecurityAllowlistSha256.add(backdoorSha);
            final List<PluginPreflightDiscoveryHook.PreflightFinding> allowlistedFindings =
                BytecodeFoliaPreflightProvider.instance().inspectArchive(backdoorJar);
            assertTrue(
                allowlistedFindings.stream().anyMatch(f ->
                    BytecodeFoliaPreflightProvider.CODE_SECURITY_FORCE_OP_BACKDOOR.equals(f.code())
                        && f.severity() == PluginPreflightDiscoveryHook.FindingSeverity.INFO
                        && f.message().contains("ALLOWLISTED")),
                "Expected allowlisted SEC-FORCE-OP-BACKDOOR downgraded to INFO, got: " + allowlistedFindings
            );

            // 4. GoldLeafConfig#validate normalizes valid uppercase SHA-256 and rejects malformed digests.
            final GoldLeafConfig cfg = GoldLeafConfig.defaults();
            cfg.diagnostics.pluginSecurityAllowlistSha256.add(backdoorSha.toUpperCase(java.util.Locale.ROOT));
            cfg.validate();
            assertEquals(List.of(backdoorSha), cfg.diagnostics.pluginSecurityAllowlistSha256);

            final GoldLeafConfig invalidCfg = GoldLeafConfig.defaults();
            invalidCfg.diagnostics.pluginSecurityAllowlistSha256.add("not-a-valid-sha256");
            assertThrows(ConfigurateException.class, invalidCfg::validate);
        } finally {
            diag.pluginSecurityPreflight = prevSecurityPreflight;
            diag.pluginSecurityAllowlistSha256.clear();
            diag.pluginSecurityAllowlistSha256.addAll(prevAllowlist);
            BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        }
    }

    @Test
    void externalCallerAttributionSkipsLocalityRouterAndCompatSpiFrames() {
        assertFalse(
            TickHazardMonitor.isExternalCallerFrame("dev.leafcraft.goldleaf.compat.EngineManagedLocalityRouter"),
            "EngineManagedLocalityRouter must be skipped during caller attribution"
        );
        assertFalse(
            TickHazardMonitor.isExternalCallerFrame(
                "dev.leafcraft.goldleaf.compat.EngineManagedLocalityRouter$LocalIntentDispatcher"
            ),
            "EngineManagedLocalityRouter inner frames must be skipped during caller attribution"
        );
        assertFalse(
            TickHazardMonitor.isExternalCallerFrame("io.papermc.paper.spi.PaperCompatLocalitySpi"),
            "PaperCompatLocalitySpi must be skipped during caller attribution"
        );
        assertFalse(
            TickHazardMonitor.isExternalCallerFrame("io.papermc.paper.spi.PaperCompatLocalitySpi$Provider"),
            "PaperCompatLocalitySpi inner frames must be skipped during caller attribution"
        );
        assertTrue(
            TickHazardMonitor.isExternalCallerFrame("me.lucko.spark.bukkit.BukkitTickStatistics"),
            "External plugin frames must remain attributable"
        );
    }

    @Test
    void localityImplicitReadCountsAccuratelyWhileRateLimitingAsyncLogsWithoutPollutingHazardObserver()
        throws Exception {
        TickHazardMonitor.resetCounters();
        final String callerThread = Thread.currentThread().getName();
        final java.util.List<String> hazardLogs = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.List<String> diagLogs = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.CountDownLatch firstEmit = new java.util.concurrent.CountDownLatch(1);
        final AtomicReference<String> diagWorkerThread = new AtomicReference<>();

        TickHazardMonitor.setHazardLogObserverForTest(hazardLogs::add);
        TickHazardMonitor.setDiagnosticLogObserverForTest(msg -> {
            diagWorkerThread.set(Thread.currentThread().getName());
            diagLogs.add(msg);
            firstEmit.countDown();
        });
        TickHazardMonitor.setActive(true);

        for (int i = 0; i < 50; i++) {
            TickHazardMonitor.recordLocalityImplicitRead("Player#testRateLimitedRead", null);
        }

        assertEquals(50L, TickHazardMonitor.localityImplicitReadCount(),
            "Every locality implicit read must be counted unconditionally even when logs are throttled");
        assertTrue(firstEmit.await(5, TimeUnit.SECONDS), "First throttled diagnostic log must emit asynchronously");
        assertNotNull(diagWorkerThread.get());
        assertNotEquals(callerThread, diagWorkerThread.get(),
            "Throttled diagnostic logs must emit off the calling tick thread");

        // Trigger a second distinct API key to confirm per-(kind, apiName) bucketing and flush worker queue
        final java.util.concurrent.CountDownLatch secondEmit = new java.util.concurrent.CountDownLatch(1);
        TickHazardMonitor.setDiagnosticLogObserverForTest(msg -> {
            diagLogs.add(msg);
            secondEmit.countDown();
        });
        TickHazardMonitor.recordLocalityImplicitRead("Player#secondApi", "TestPlugin");
        assertTrue(secondEmit.await(5, TimeUnit.SECONDS), "Distinct API key must emit its own initial log");

        assertEquals(51L, TickHazardMonitor.localityImplicitReadCount());
        assertEquals(2, diagLogs.size(),
            "Rate limiter must emit exactly once per (kind, apiName) within the 60s window, got: " + diagLogs);
        assertTrue(diagLogs.get(0).contains("LOCALITY_IMPLICIT_READ: Player#testRateLimitedRead"),
            "Unexpected first diagnostic log: " + diagLogs.get(0));
        assertTrue(diagLogs.get(0).contains("PluginPreflightAndHazardTest"),
            "Allowed emission must resolve external caller via StackWalker, got: " + diagLogs.get(0));
        assertTrue(hazardLogs.isEmpty(),
            "Locality diagnostic logs must never pollute [GoldLeaf-Hazard] observer: " + hazardLogs);

        // resetCounters() must clear rate-limiter state so tests remain isolated
        TickHazardMonitor.resetCounters();
        assertEquals(0L, TickHazardMonitor.localityImplicitReadCount());
        final java.util.concurrent.CountDownLatch postResetEmit = new java.util.concurrent.CountDownLatch(1);
        TickHazardMonitor.setDiagnosticLogObserverForTest(msg -> postResetEmit.countDown());
        TickHazardMonitor.recordLocalityImplicitRead("Player#testRateLimitedRead", "PostResetCaller");
        assertTrue(postResetEmit.await(5, TimeUnit.SECONDS),
            "resetCounters() must clear rate-limiter buckets for isolated subsequent tests");
    }

    private static byte[] compileFixtureClass(final Path tempDir, final String fqcn, final String source)
        throws IOException {
        final Path srcDir = tempDir.resolve("src_" + fqcn.replace('.', '_'));
        final Path outDir = tempDir.resolve("out_" + fqcn.replace('.', '_'));
        final Path javaFile = srcDir.resolve(fqcn.replace('.', '/') + ".java");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(outDir);
        Files.writeString(javaFile, source, StandardCharsets.UTF_8);
        final javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler must be available for test fixtures");
        final int rc = compiler.run(null, null, null, "-d", outDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Failed to compile test fixture " + fqcn);
        return Files.readAllBytes(outDir.resolve(fqcn.replace('.', '/') + ".class"));
    }

    private static byte[] buildWrongRegionTriggerClass(final String internalName) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        final MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "trigger", "()V", null, null);
        mv.visitCode();
        mv.visitLdcInsn("cross-region write");
        mv.visitLdcInsn("region=42");
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "dev/leafcraft/goldleaf/diagnostics/TickHazardMonitor",
            "recordWrongRegionAccess",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            false
        );
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSentinelClinitClass(final String internalName, final String sentinelProp) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        final MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitLdcInsn(sentinelProp);
        clinit.visitLdcInsn("EXECUTED");
        clinit.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "java/lang/System",
            "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            false
        );
        clinit.visitInsn(Opcodes.POP);
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(2, 0);
        clinit.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildUnmanagedThreadListenerClass(final String internalName) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(
            Opcodes.V17,
            Opcodes.ACC_PUBLIC,
            internalName,
            null,
            "java/lang/Object",
            new String[] { "org/bukkit/command/CommandExecutor" }
        );
        final MethodVisitor mv = cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "onCommand",
            "(Lorg/bukkit/command/CommandSender;Lorg/bukkit/command/Command;Ljava/lang/String;[Ljava/lang/String;)Z",
            null,
            null
        );
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/Thread");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Thread", "<init>", "()V", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "start", "()V", false);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(2, 5);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
