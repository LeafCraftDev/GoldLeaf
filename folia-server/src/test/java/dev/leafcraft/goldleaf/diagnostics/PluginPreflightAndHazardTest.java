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

        // Build a minimal plugin JAR whose Runnable#run calls org/bukkit/World#setBlock
        final Path pluginJar = pluginsDir.resolve("async-world-plugin.jar");
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/AsyncWorldTask", null,
            "java/lang/Object", new String[]{"java/lang/Runnable"});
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
                ""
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
