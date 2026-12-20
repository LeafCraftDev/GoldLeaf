package dev.leafcraft.goldleaf.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.ArchiveVerdict;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.FindingSeverity;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.PreflightFinding;
import dev.leafcraft.goldleaf.diagnostics.PluginPreflightDiscoveryHook.PreflightReport;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.CompatTier;
import io.github.dailystruggle.bytecode.CompatStaticAnalysisReport.DeviationCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Gate 4A tests for deterministic preflight / {@code --audit-plugins} parity, all 6
 * {@code DEVIATION_*} detectors, {@code --sharded} {@code clusterCompatibility} JSON/Markdown
 * columns, and zero-overhead {@code NATIVE_FOLIA} classification
 * ({@code goldleaf-ADR-044} §8, §10.3, §12 Gate 4A, {@code COMPAT-01}, {@code COMPAT-08},
 * {@code COMPAT-10}).
 */
final class DeviationBoundaryPreflightTest {

    @Test
    void auditCliAndPreflightRejectAllHardDeviationPluginsAndReportShardedCompatibility(@TempDir final Path tempDir)
        throws IOException {
        final Path pluginsDir = tempDir.resolve("plugins");
        Files.createDirectories(pluginsDir);

        // 1. Native Folia plugin -> SAFE / NATIVE_FOLIA / SHARD_READY
        final Path nativeJar = writePluginJar(
            pluginsDir.resolve("native-folia.jar"),
            "name: NativeFolia\nfolia-supported: true\n",
            Map.of("dev/test/NativeMain.class", compile(tempDir, "dev.test.NativeMain",
                "package dev.test; public class NativeMain { public void onEnable() {} }"))
        );

        // 2. FAWE-style PalettedContainer/sections reflection -> HAZARD / COMPAT_REJECTED_UNSAFE / DEVIATION_SPARSE_LCA_RESIDENCY
        final Path faweJar = writePluginJar(
            pluginsDir.resolve("fawe-synth.jar"),
            "name: FaweSynth\n",
            Map.of("dev/test/FaweSynth.class", compile(tempDir, "dev.test.FaweSynth",
                "package dev.test; public class FaweSynth { public Object x(Object c) throws Exception {"
                    + " return Class.forName(\"net.minecraft.world.level.chunk.PalettedContainer\")"
                    + ".getDeclaredField(\"data\").get(c); } }"))
        );

        // 3. Raw .mca write-mode disk mutator -> HAZARD / DEVIATION_LCA_DISK_FORMAT
        final Path mcaJar = writePluginJar(
            pluginsDir.resolve("mca-synth.jar"),
            "name: McaSynth\n",
            Map.of("dev/test/McaSynth.class", compile(tempDir, "dev.test.McaSynth",
                "package dev.test; import java.io.RandomAccessFile; public class McaSynth { public void r() throws Exception {"
                    + " try (RandomAccessFile f = new RandomAccessFile(\"region/r.0.0.mca\", \"rw\")) { f.length(); } } }"))
        );

        // 3b. Read-only .mca reader (Chunky/BlueMap shape) -> WARN / COMPAT_ESCALATED_WARN / DEVIATION_LCA_READ_ONLY_MCA
        final Path mcaReadOnlyJar = writePluginJar(
            pluginsDir.resolve("mca-readonly-synth.jar"),
            "name: McaReadOnlySynth\nfolia-supported: true\n",
            Map.of("dev/test/McaReadOnlySynth.class", compile(tempDir, "dev.test.McaReadOnlySynth",
                "package dev.test; import java.nio.channels.FileChannel; import java.nio.file.Path; import java.nio.file.StandardOpenOption;"
                    + " public class McaReadOnlySynth { public long r(Path dir) throws Exception {"
                    + " try (FileChannel ch = FileChannel.open(dir.resolve(\"region/r.0.0.mca\"), StandardOpenOption.READ)) { return ch.size(); } } }"))
        );

        // 4. Connection#pendingActions reflection -> HAZARD / DEVIATION_ZERO_ALLOC_CONNECTION
        final Path protoJar = writePluginJar(
            pluginsDir.resolve("proto-synth.jar"),
            "name: ProtoSynth\n",
            Map.of("dev/test/ProtoSynth.class", compile(tempDir, "dev.test.ProtoSynth",
                "package dev.test; public class ProtoSynth { public Object p(Object conn) throws Exception {"
                    + " return conn.getClass().getDeclaredField(\"pendingActions\").get(conn); } }"))
        );

        // 5. Moonrise ThreadedRegionizer reflection -> HAZARD / DEVIATION_REGIONIZER_INTERNALS
        final Path regionizerJar = writePluginJar(
            pluginsDir.resolve("regionizer-synth.jar"),
            "name: RegionizerSynth\n",
            Map.of("dev/test/RegionizerSynth.class", compile(tempDir, "dev.test.RegionizerSynth",
                "package dev.test; public class RegionizerSynth { public Object r() throws Exception {"
                    + " return Class.forName(\"io.papermc.paper.threadedregions.ThreadedRegionizer\"); } }"))
        );

        // 6. NMS Worldgen NoiseChunk reflection -> HAZARD / DEVIATION_NATIVE_WORLDGEN_PIPELINE
        final Path irisJar = writePluginJar(
            pluginsDir.resolve("iris-synth.jar"),
            "name: IrisSynth\n",
            Map.of("dev/test/IrisSynth.class", compile(tempDir, "dev.test.IrisSynth",
                "package dev.test; public class IrisSynth { public Object w() throws Exception {"
                    + " return Class.forName(\"net.minecraft.world.level.levelgen.NoiseChunk\"); } }"))
        );

        // 7. Custom AI Brain#memories reflection -> WARN / COMPAT_ESCALATED_WARN + autoDisableAiBitmaskGate
        final Path aiJar = writePluginJar(
            pluginsDir.resolve("ai-synth.jar"),
            "name: AiSynth\n",
            Map.of("dev/test/AiSynth.class", compile(tempDir, "dev.test.AiSynth",
                "package dev.test; public class AiSynth { public Object b(Object brain) throws Exception {"
                    + " return Class.forName(\"net.minecraft.world.entity.ai.Brain\")"
                    + ".getDeclaredField(\"memories\").get(brain); } }"))
        );

        final Path jsonOut = tempDir.resolve("audit.json");
        final Path mdOut = tempDir.resolve("audit.md");
        final OfflinePluginAuditCli.Options opts = OfflinePluginAuditCli.parseArgs(new String[] {
            "--dir", pluginsDir.toString(),
            "--json", jsonOut.toString(),
            "--markdown", mdOut.toString(),
            "--sharded"
        });
        assertTrue(opts.sharded());

        final OfflinePluginAuditCli.AuditResult res = OfflinePluginAuditCli.run(opts);
        assertNotEquals(0, res.exitCode(), "Hard-reject deviation JARs must yield non-zero CLI exit code");

        final Map<Path, ArchiveVerdict> verdicts = res.report().verdictsByArchive();
        assertEquals(ArchiveVerdict.SAFE, verdicts.get(nativeJar));
        assertEquals(ArchiveVerdict.HAZARD, verdicts.get(faweJar));
        assertEquals(ArchiveVerdict.HAZARD, verdicts.get(mcaJar));
        assertEquals(ArchiveVerdict.WARN, verdicts.get(mcaReadOnlyJar));
        assertEquals(ArchiveVerdict.HAZARD, verdicts.get(protoJar));
        assertEquals(ArchiveVerdict.HAZARD, verdicts.get(regionizerJar));
        assertEquals(ArchiveVerdict.HAZARD, verdicts.get(irisJar));
        assertEquals(ArchiveVerdict.WARN, verdicts.get(aiJar));

        final CompatStaticAnalysisReport aiReport = BytecodeFoliaPreflightProvider.classifyArchive(aiJar);
        assertEquals(CompatTier.COMPAT_ESCALATED_WARN, aiReport.compatTier());
        assertTrue(aiReport.autoDisableAiBitmaskGate());
        assertTrue(aiReport.deviationCodes().contains(DeviationCode.DEVIATION_ENTITY_AI_BITMASK));
        assertEquals(ArchiveVerdict.WARN, BytecodeFoliaPreflightProvider.toArchiveVerdict(aiReport.compatTier()));

        final CompatStaticAnalysisReport mcaReport = BytecodeFoliaPreflightProvider.classifyArchive(mcaJar);
        assertTrue(mcaReport.deviationCodes().contains(DeviationCode.DEVIATION_LCA_DISK_FORMAT));
        assertTrue(mcaReport.diagnostics().stream().anyMatch(d ->
            d.message().contains("PaperChunkDataReadSpi")
                && d.message().contains("LeafMap")
                && d.message().contains(".lca")
        ), "DEVIATION_LCA_DISK_FORMAT diagnostic must guide operators to PaperChunkDataReadSpi / LeafMap / .lca adapters");

        final CompatStaticAnalysisReport readOnlyReport = BytecodeFoliaPreflightProvider.classifyArchive(mcaReadOnlyJar);
        assertEquals(CompatTier.COMPAT_ESCALATED_WARN, readOnlyReport.compatTier());
        assertTrue(readOnlyReport.deviationCodes().contains(DeviationCode.DEVIATION_LCA_READ_ONLY_MCA));

        final String json = Files.readString(jsonOut, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"compatTier\": \"NATIVE_FOLIA\""));
        assertTrue(json.contains("\"clusterCompatibility\": \"SHARD_READY\""));
        assertTrue(json.contains("DEVIATION_SPARSE_LCA_RESIDENCY"));
        assertTrue(json.contains("DEVIATION_LCA_DISK_FORMAT"));
        assertTrue(json.contains("DEVIATION_ZERO_ALLOC_CONNECTION"));
        assertTrue(json.contains("DEVIATION_REGIONIZER_INTERNALS"));
        assertTrue(json.contains("DEVIATION_NATIVE_WORLDGEN_PIPELINE"));
        assertTrue(json.contains("DEVIATION_ENTITY_AI_BITMASK"));

        final String md = Files.readString(mdOut, StandardCharsets.UTF_8);
        assertTrue(md.contains("Cluster Compatibility"));
        assertFalse(md.isBlank());
    }

    @Test
    void alignsVerdictsWithCompatTiersAndInvalidatesSha256CacheOnSamePathRewrite(@TempDir final Path tempDir)
        throws IOException {
        final Path pluginsDir = tempDir.resolve("plugins");
        Files.createDirectories(pluginsDir);

        // 1. Clean non-Folia COMPAT_AUTO_BRIDGED JAR -> SAFE, CODE_FOLIA_UNDECLARED at INFO.
        final Path autoBridgedJar = writePluginJar(
            pluginsDir.resolve("clean-paper-bridged.jar"),
            "name: CleanPaperBridged\nversion: 1.0\n",
            Map.of("dev/test/CleanPaper.class", compile(tempDir, "dev.test.CleanPaper",
                "package dev.test; public class CleanPaper { public void onEnable() {} }"))
        );

        // 2. Dual Paper+Folia NATIVE_FOLIA JAR referencing BukkitScheduler -> SAFE, CODE_BUKKIT_SCHEDULER_CALL at INFO.
        final Path dualFoliaJar = writePluginJar(
            pluginsDir.resolve("dual-paper-folia.jar"),
            "name: DualPaperFolia\nversion: 1.0\nfolia-supported: true\n",
            Map.of("dev/test/DualSchedulerBridge.class", buildBukkitSchedulerCallerClass("dev/test/DualSchedulerBridge"))
        );

        // 3. folia-supported: true JAR with hard DEVIATION_ZERO_ALLOC_CONNECTION -> HAZARD / COMPAT_REJECTED_UNSAFE.
        final Path unsafeFoliaJar = writePluginJar(
            pluginsDir.resolve("unsafe-folia-proto.jar"),
            "name: UnsafeFoliaProto\nversion: 1.0\nfolia-supported: true\n",
            Map.of("dev/test/UnsafeFoliaProto.class", compile(tempDir, "dev.test.UnsafeFoliaProto",
                "package dev.test; public class UnsafeFoliaProto { public Object p(Object conn) throws Exception {"
                    + " return conn.getClass().getDeclaredField(\"pendingActions\").get(conn); } }"))
        );

        PluginPreflightDiscoveryHook.clearProviders();
        PluginPreflightDiscoveryHook.registerProvider(BytecodeFoliaPreflightProvider.instance());
        try {
            final PreflightReport report = PluginPreflightDiscoveryHook.runPreflight(
                List.of(autoBridgedJar, dualFoliaJar, unsafeFoliaJar),
                false
            );
            final Map<Path, ArchiveVerdict> verdicts = report.verdictsByArchive();
            assertEquals(ArchiveVerdict.SAFE, verdicts.get(autoBridgedJar));
            assertEquals(ArchiveVerdict.SAFE, verdicts.get(dualFoliaJar));
            assertEquals(ArchiveVerdict.HAZARD, verdicts.get(unsafeFoliaJar));

            final PreflightFinding foliaUndeclared = report.findings().stream()
                .filter(f -> autoBridgedJar.equals(f.archivePath())
                    && BytecodeFoliaPreflightProvider.CODE_FOLIA_UNDECLARED.equals(f.code()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected CODE_FOLIA_UNDECLARED finding for autoBridgedJar"));
            assertEquals(FindingSeverity.INFO, foliaUndeclared.severity());

            final PreflightFinding dualScheduler = report.findings().stream()
                .filter(f -> dualFoliaJar.equals(f.archivePath())
                    && BytecodeFoliaPreflightProvider.CODE_BUKKIT_SCHEDULER_CALL.equals(f.code()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected CODE_BUKKIT_SCHEDULER_CALL finding for dualFoliaJar"));
            assertEquals(FindingSeverity.INFO, dualScheduler.severity());

            assertEquals(
                CompatTier.COMPAT_REJECTED_UNSAFE,
                BytecodeFoliaPreflightProvider.classifyArchive(unsafeFoliaJar).compatTier()
            );

            // 4. SHA-256 cache hits on unchanged JAR and invalidates cleanly on same-path + same-mtime rewrite.
            final Path mutableJar = pluginsDir.resolve("mutable-plugin.jar");
            writePluginJar(
                mutableJar,
                "name: MutablePlugin\nversion: 1.0\n",
                Map.of("dev/test/MutClean.class", compile(tempDir, "dev.test.MutClean",
                    "package dev.test; public class MutClean { public void ok() {} }"))
            );
            final FileTime originalMtime = Files.getLastModifiedTime(mutableJar);
            final CompatStaticAnalysisReport first = BytecodeFoliaPreflightProvider.classifyArchive(mutableJar);
            final CompatStaticAnalysisReport second = BytecodeFoliaPreflightProvider.classifyArchive(mutableJar);
            assertEquals(CompatTier.COMPAT_AUTO_BRIDGED, first.compatTier());
            assertSame(first, second, "Unchanged archive must hit the SHA-256 report cache");

            writePluginJar(
                mutableJar,
                "name: MutablePlugin\nversion: 1.1\nfolia-supported: true\n",
                Map.of("dev/test/MutUnsafe.class", compile(tempDir, "dev.test.MutUnsafe",
                    "package dev.test; public class MutUnsafe { public Object x(Object c) throws Exception {"
                        + " return Class.forName(\"net.minecraft.world.level.chunk.PalettedContainer\")"
                        + ".getDeclaredField(\"data\").get(c); } }"))
            );
            Files.setLastModifiedTime(mutableJar, originalMtime);
            final CompatStaticAnalysisReport third = BytecodeFoliaPreflightProvider.classifyArchive(mutableJar);
            assertEquals(CompatTier.COMPAT_REJECTED_UNSAFE, third.compatTier());
            assertTrue(third.deviationCodes().contains(DeviationCode.DEVIATION_SPARSE_LCA_RESIDENCY));
        } finally {
            PluginPreflightDiscoveryHook.clearProviders();
        }
    }

    private static byte[] buildBukkitSchedulerCallerClass(final String internalName) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        // Dual Paper+Folia scheduler bridge: calls Folia GlobalRegionScheduler on Folia and falls back to BukkitScheduler on Paper.
        final MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "scheduleFallback", "(Z)Ljava/lang/Object;", null, null);
        mv.visitCode();
        final org.objectweb.asm.Label paperBranch = new org.objectweb.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFEQ, paperBranch);
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "org/bukkit/Bukkit",
            "getGlobalRegionScheduler",
            "()Lio/papermc/paper/threadedregions/scheduler/GlobalRegionScheduler;",
            false
        );
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(paperBranch);
        mv.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "org/bukkit/Bukkit",
            "getScheduler",
            "()Lorg/bukkit/scheduler/BukkitScheduler;",
            false
        );
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] compile(final Path tempDir, final String fqcn, final String source) throws IOException {
        final Path srcDir = tempDir.resolve("src_" + fqcn.replace('.', '_'));
        final Path outDir = tempDir.resolve("out_" + fqcn.replace('.', '_'));
        final Path javaFile = srcDir.resolve(fqcn.replace('.', '/') + ".java");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(outDir);
        Files.writeString(javaFile, source, StandardCharsets.UTF_8);
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final int rc = compiler.run(null, null, null, "-d", outDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Failed to compile " + fqcn);
        return Files.readAllBytes(outDir.resolve(fqcn.replace('.', '/') + ".class"));
    }

    private static Path writePluginJar(
        final Path jarPath,
        final String pluginYml,
        final Map<String, byte[]> entries
    ) throws IOException {
        final Map<String, byte[]> all = new LinkedHashMap<>();
        all.put("plugin.yml", pluginYml.getBytes(StandardCharsets.UTF_8));
        all.putAll(entries);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (final Map.Entry<String, byte[]> e : all.entrySet()) {
                jos.putNextEntry(new JarEntry(e.getKey()));
                jos.write(e.getValue());
                jos.closeEntry();
            }
        }
        return jarPath;
    }
}
