package dev.leafcraft.goldleaf.compat.intake;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.EngineManagedLocalityRouter;
import io.papermc.paper.spi.PaperCompatIntakeSpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 3A tests for {@link PaperCompatIntakeTransformer} and {@link CompatIntakeCache}:
 * JDK 25 {@code ClassFile#verify} + ASM structural verification + real JVM classloading,
 * non-classloading {@code ClassHierarchyResolver}, {@code NATIVE_FOLIA} zero-overhead bypass,
 * deterministic disk cache hits, MC-version invalidation, multi-release JAR support, and
 * fail-closed rejection on corrupt bytecode ({@code goldleaf-ADR-044} §4, §12 Gate 3A,
 * {@code COMPAT-01}, {@code COMPAT-04}, {@code COMPAT-08}, {@code S-004}).
 */
final class PaperCompatIntakeTransformerTest {

    private static final class ByteArrayClassLoader extends ClassLoader {
        ByteArrayClassLoader(final ClassLoader parent) {
            super(parent);
        }

        Class<?> define(final String fqcn, final byte[] bytes) {
            return defineClass(fqcn, bytes, 0, bytes.length);
        }
    }

    @Test
    void transformsVerifiesLoadsCachesAndInvalidatesAcrossMinecraftVersions(@TempDir final Path tempDir)
        throws Exception {
        final byte[] original = compileClass(
            tempDir,
            "intake.sample.PluginHelper",
            "package intake.sample;\n"
                + "import java.util.*;\n"
                + "public class PluginHelper {\n"
                + "  private final Map<String, String> cache = new HashMap<>();\n"
                + "  public String putAndGet(String k, String v) { cache.put(k, v); return cache.get(k); }\n"
                + "  public Class<?> mapClass() { return cache.getClass(); }\n"
                + "}\n"
        );

        final Path fakeJar = tempDir.resolve("paper-plugin.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fakeJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: TestPaperPlugin\nversion: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("intake/sample/PluginHelper.class"));
            jos.write(original);
            jos.closeEntry();
        }

        final CompatIntakeCache cache263 = new CompatIntakeCache(tempDir.resolve("cache"), "26.3", "adr044-v1");
        final PaperCompatIntakeTransformer transformer263 = new PaperCompatIntakeTransformer(cache263);

        // Native Folia plugin bypasses intake completely (~0 ns, returns exact input array reference).
        final byte[] nativeBypass = transformer263.transformClassIfNeeded(
            fakeJar, "intake/sample/PluginHelper", original, true
        );
        assertSame(original, nativeBypass);
        assertEquals("NATIVE_FOLIA", transformer263.evaluateArchive(fakeJar, true).compatTier());

        // Non-Folia transformation passes ClassFile#verify + ASM + real JVM defineClass.
        final byte[] transformed = transformer263.transformClassBytes(
            fakeJar, "intake/sample/PluginHelper", original, Map.of(), true
        );
        final ByteArrayClassLoader loader = new ByteArrayClassLoader(getClass().getClassLoader());
        final Class<?> loaded = loader.define("intake.sample.PluginHelper", transformed);
        final Object instance = loaded.getDeclaredConstructor().newInstance();
        final Method putAndGet = loaded.getMethod("putAndGet", String.class, String.class);
        final Method mapClass = loaded.getMethod("mapClass");

        // Verifies transformed HashMap allocation became NullSafeConcurrentMap and preserves null keys/values!
        assertEquals(NullSafeConcurrentMap.class, mapClass.invoke(instance));
        assertEquals("val", putAndGet.invoke(instance, null, "val"));
        assertEquals(null, putAndGet.invoke(instance, "k2", null));

        // Deterministic cache hit returns exact cached bytes; MC version bump (26.4) misses cleanly.
        final String sha = CompatIntakeCache.sha256Hex(fakeJar);
        final byte[] cached = cache263.getCachedClass(sha, "intake/sample/PluginHelper");
        assertNotNull(cached);
        assertArrayEquals(transformed, cached);

        final CompatIntakeCache cache264 = new CompatIntakeCache(tempDir.resolve("cache"), "26.4", "adr044-v1");
        assertEquals(null, cache264.getCachedClass(sha, "intake/sample/PluginHelper"));
    }

    @Test
    void supportsMultiReleaseJarResolutionAndFailsClosedOnCorruptBytecode(@TempDir final Path tempDir)
        throws IOException {
        final Path mrJar = tempDir.resolve("multi-release.jar");
        final byte[] v8Bytes = "base-class".getBytes(StandardCharsets.UTF_8);
        final byte[] v21Bytes = "jdk21-class".getBytes(StandardCharsets.UTF_8);
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(mrJar))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\nMulti-Release: true\n\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("demo/MrTarget.class"));
            jos.write(v8Bytes);
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("META-INF/versions/21/demo/MrTarget.class"));
            jos.write(v21Bytes);
            jos.closeEntry();
        }
        assertArrayEquals(v21Bytes, CompatIntakeCache.readMultiReleaseClassBytes(mrJar, "demo/MrTarget", 25));

        // Corrupt bytecode must fail closed (S-004).
        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("c2"), "26.3", "adr044-v1"));
        assertThrows(
            RuntimeException.class,
            () -> transformer.transformClassBytes(null, "bad/Broken", new byte[] {1, 2, 3, 4}, Map.of(), false)
        );
        final PaperCompatIntakeSpi.IntakeDecision corruptDecision =
            transformer.evaluateArchive(tempDir.resolve("nonexistent.jar"), false);
        assertTrue(!corruptDecision.allowed());
        assertEquals("COMPAT_REJECTED_UNSAFE", corruptDecision.compatTier());
    }

    @Test
    void resolvesSiblingClassesFromPluginJarWithoutPrematureClassloading(@TempDir final Path tempDir)
        throws Exception {
        final Path srcDir = tempDir.resolve("multi_src");
        final Path outDir = tempDir.resolve("multi_out");
        Files.createDirectories(srcDir.resolve("demo/multi"));
        Files.createDirectories(outDir);

        final Path baseFile = srcDir.resolve("demo/multi/BaseBinder.java");
        final Path subFile = srcDir.resolve("demo/multi/SubBinder.java");
        final Path mainFile = srcDir.resolve("demo/multi/MainPlugin.java");

        Files.writeString(
            baseFile,
            "package demo.multi;\npublic class BaseBinder { public String tag() { return \"base\"; } }\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            subFile,
            "package demo.multi;\npublic class SubBinder extends BaseBinder { @Override public String tag() { return \"sub\"; } }\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            mainFile,
            "package demo.multi;\n"
                + "public class MainPlugin {\n"
                + "  public String bind(boolean flag) throws Exception {\n"
                + "    BaseBinder b = flag ? new SubBinder() : new BaseBinder();\n"
                + "    Class<?> c = Class.forName(\"java.lang.String\");\n"
                + "    return b.tag() + \":\" + c.getSimpleName();\n"
                + "  }\n"
                + "}\n",
            StandardCharsets.UTF_8
        );

        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final int rc = compiler.run(
            null, null, null, "-d", outDir.toString(),
            baseFile.toString(), subFile.toString(), mainFile.toString()
        );
        assertEquals(0, rc, "Failed to compile multi-class plugin fixture");

        final byte[] baseBytes = Files.readAllBytes(outDir.resolve("demo/multi/BaseBinder.class"));
        final byte[] subBytes = Files.readAllBytes(outDir.resolve("demo/multi/SubBinder.class"));
        final byte[] mainBytes = Files.readAllBytes(outDir.resolve("demo/multi/MainPlugin.class"));

        final Path pluginJar = tempDir.resolve("multi-class-paper-plugin.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: MultiClassPaper\nversion: 1.0\nmain: demo.multi.MainPlugin\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("demo/multi/BaseBinder.class"));
            jos.write(baseBytes);
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("demo/multi/SubBinder.class"));
            jos.write(subBytes);
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("demo/multi/MainPlugin.class"));
            jos.write(mainBytes);
            jos.closeEntry();
        }

        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache_multi"), "26.3", "adr044-v1"));
        assertTrue(transformer.evaluateArchive(pluginJar, false).allowed());
        // Simulate CraftMagicNumbers#processClass passing jarPath=null after evaluateArchive registered the archive.
        final byte[] transformedMain = transformer.transformClassIfNeeded(
            null, "demo/multi/MainPlugin", mainBytes, false
        );

        final ByteArrayClassLoader loader = new ByteArrayClassLoader(getClass().getClassLoader());
        loader.define("demo.multi.BaseBinder", baseBytes);
        loader.define("demo.multi.SubBinder", subBytes);
        final Class<?> mainCls = loader.define("demo.multi.MainPlugin", transformedMain);
        final Object inst = mainCls.getDeclaredConstructor().newInstance();
        final Method bind = mainCls.getMethod("bind", boolean.class);
        assertEquals("sub:String", bind.invoke(inst, true));
        assertEquals("base:String", bind.invoke(inst, false));
    }

    @Test
    void liftsStraightLineVoidTeleportTailContinuationAndExecutesAfterAsyncTeleport(@TempDir final Path tempDir)
        throws Exception {
        final byte[] raw = compileClass(
            tempDir,
            "demo.lift.ArenaSender",
            "package demo.lift;\n"
                + "import org.bukkit.Location;\n"
                + "import org.bukkit.entity.Player;\n"
                + "public class ArenaSender {\n"
                + "  public void sendToArena(Player player, Location arena, String msg) {\n"
                + "    player.teleport(arena);\n"
                + "    player.sendMessage(msg);\n"
                + "  }\n"
                + "}\n"
        );
        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache_lift"), "26.3", "adr044-v2"));
        final byte[] lifted = transformer.transformClassBytes(null, "demo/lift/ArenaSender", raw, Map.of(), false);

        final ByteArrayClassLoader loader = new ByteArrayClassLoader(getClass().getClassLoader());
        final Class<?> cls = loader.define("demo.lift.ArenaSender", lifted);
        final Object sender = cls.getDeclaredConstructor().newInstance();

        final CompletableFuture<Boolean> tpFuture = new CompletableFuture<>();
        final List<String> messages = new ArrayList<>();
        final Player mockPlayer = (Player) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isValid" -> false; // Force async cross-region path in unit test
                case "teleportAsync" -> tpFuture;
                case "sendMessage" -> {
                    messages.add(String.valueOf(args[0]));
                    yield null;
                }
                default -> null;
            }
        );

        final EngineManagedLocalityRouter router = new EngineManagedLocalityRouter();
        final PaperCompatLocalitySpi.Provider prev = PaperCompatLocalitySpi.get();
        PaperCompatLocalitySpi.register(router);
        try {
            cls.getMethod("sendToArena", Player.class, Location.class, String.class)
                .invoke(sender, mockPlayer, new Location(null, 4000, 64, 4000), "Welcome!");
            assertTrue(messages.isEmpty(), "Tail continuation must wait until async teleport completes");
            tpFuture.complete(Boolean.TRUE);
            assertEquals(List.of("Welcome!"), messages);
        } finally {
            PaperCompatLocalitySpi.register(prev);
        }
    }

    @Test
    void resolvesConsumerAndRunnableTaskAffinityThroughLocalitySpi() {
        final Player mockPlayer = (Player) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {Player.class},
            (proxy, method, args) -> null
        );
        final World mockWorld = (World) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {World.class},
            (proxy, method, args) -> null
        );
        final Location regionLoc = new Location(mockWorld, 128, 64, 256);

        final EngineManagedLocalityRouter router = new EngineManagedLocalityRouter();
        final PaperCompatLocalitySpi.Provider prev = PaperCompatLocalitySpi.get();
        PaperCompatLocalitySpi.register(router);
        try {
            final Consumer<Object> entityConsumer = ignored -> mockPlayer.getName();
            final PaperCompatLocalitySpi.TaskAffinity entityAff = PaperCompatLocalitySpi.resolveTaskAffinity(entityConsumer);
            assertEquals(PaperCompatLocalitySpi.TaskAffinityLane.ENTITY, entityAff.lane());
            assertSame(mockPlayer, entityAff.target());

            final Runnable regionRunnable = () -> regionLoc.getBlockX();
            final PaperCompatLocalitySpi.TaskAffinity regionAff = PaperCompatLocalitySpi.resolveTaskAffinity(regionRunnable);
            assertEquals(PaperCompatLocalitySpi.TaskAffinityLane.REGION, regionAff.lane());
            assertSame(regionLoc, regionAff.target());

            final Runnable multiTargetRunnable = () -> {
                mockPlayer.getName();
                regionLoc.getBlockX();
            };
            final PaperCompatLocalitySpi.TaskAffinity multiAff = PaperCompatLocalitySpi.resolveTaskAffinity(multiTargetRunnable);
            assertEquals(PaperCompatLocalitySpi.TaskAffinityLane.GLOBAL, multiAff.lane());
            assertFalse(multiAff.target() != null);
        } finally {
            PaperCompatLocalitySpi.register(prev);
        }
    }

    @Test
    void rejectsFoliaSupportedArchiveWithHardDeviationWhilePreservingNativeBypassForCleanArchives(
        @TempDir final Path tempDir
    ) throws Exception {
        final byte[] unsafeBytes = compileClass(
            tempDir,
            "intake.unsafe.FaweLikeFolia",
            "package intake.unsafe;\n"
                + "public class FaweLikeFolia {\n"
                + "  public Object readSections(Object c) throws Exception {\n"
                + "    return Class.forName(\"net.minecraft.world.level.chunk.PalettedContainer\")\n"
                + "        .getDeclaredField(\"data\").get(c);\n"
                + "  }\n"
                + "}\n"
        );
        final Path unsafeFoliaJar = tempDir.resolve("unsafe-folia-plugin.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(unsafeFoliaJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: UnsafeFolia\nversion: 1.0\nfolia-supported: true\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("intake/unsafe/FaweLikeFolia.class"));
            jos.write(unsafeBytes);
            jos.closeEntry();
        }

        final byte[] cleanBytes = compileClass(
            tempDir,
            "intake.clean.CleanFolia",
            "package intake.clean;\n"
                + "public class CleanFolia {\n"
                + "  public String ok() { return \"ok\"; }\n"
                + "}\n"
        );
        final Path cleanFoliaJar = tempDir.resolve("clean-folia-plugin.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(cleanFoliaJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: CleanFolia\nversion: 1.0\nfolia-supported: true\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("intake/clean/CleanFolia.class"));
            jos.write(cleanBytes);
            jos.closeEntry();
        }

        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache_parity"), "26.3", "adr044-v2"));
        final PaperCompatIntakeSpi.Provider prevProvider = PaperCompatIntakeSpi.get();
        PaperCompatIntakeSpi.register(transformer);
        try {
            // Hard DEVIATION_* inside a folia-supported: true JAR must be rejected fail-closed.
            final PaperCompatIntakeSpi.IntakeDecision spiReject =
                PaperCompatIntakeSpi.evaluateArchive(unsafeFoliaJar, true);
            assertFalse(spiReject.allowed(), "folia-supported: true JAR with hard DEVIATION_* must be rejected");
            assertEquals("COMPAT_REJECTED_UNSAFE", spiReject.compatTier());
            assertTrue(spiReject.deviationCodes().contains("DEVIATION_SPARSE_LCA_RESIDENCY"));

            final PaperCompatIntakeSpi.IntakeDecision directReject =
                transformer.evaluateArchive(unsafeFoliaJar, true);
            assertFalse(directReject.allowed());
            assertEquals("COMPAT_REJECTED_UNSAFE", directReject.compatTier());

            // Clean folia-supported: true JAR remains NATIVE_FOLIA with ~0 ns transform bypass.
            final PaperCompatIntakeSpi.IntakeDecision spiClean =
                PaperCompatIntakeSpi.evaluateArchive(cleanFoliaJar, true);
            assertTrue(spiClean.allowed());
            assertEquals("NATIVE_FOLIA", spiClean.compatTier());
            assertSame(
                cleanBytes,
                PaperCompatIntakeSpi.transformClassIfNeeded(cleanFoliaJar, "intake/clean/CleanFolia", cleanBytes, true)
            );
            assertEquals("clean-folia-plugin.jar [NATIVE_FOLIA]", transformer.describeClassOwner("intake.clean.CleanFolia"));
            assertEquals("clean-folia-plugin.jar [NATIVE_FOLIA]", transformer.describeClassOwner("intake/clean/CleanFolia"));

            // Null jarPath fails closed (S-004).
            final PaperCompatIntakeSpi.IntakeDecision nullPathDecision = transformer.evaluateArchive(null, true);
            assertFalse(nullPathDecision.allowed());
            assertEquals("COMPAT_REJECTED_UNSAFE", nullPathDecision.compatTier());

            // Without a registered provider, folia-supported: true falls back to NATIVE_FOLIA and non-Folia rejects.
            PaperCompatIntakeSpi.resetDefault();
            final PaperCompatIntakeSpi.IntakeDecision noProviderNative =
                PaperCompatIntakeSpi.evaluateArchive(cleanFoliaJar, true);
            assertTrue(noProviderNative.allowed());
            assertEquals("NATIVE_FOLIA", noProviderNative.compatTier());
            final PaperCompatIntakeSpi.IntakeDecision noProviderNonFolia =
                PaperCompatIntakeSpi.evaluateArchive(cleanFoliaJar, false);
            assertFalse(noProviderNonFolia.allowed());
            assertEquals("COMPAT_REJECTED_UNSAFE", noProviderNonFolia.compatTier());
        } finally {
            PaperCompatIntakeSpi.register(prevProvider);
        }
    }

    @Test
    void normalizesShadedPaperLibEnvironmentForNonFoliaAndFoliaPluginsWhileLeavingUnrelatedClassesUntouched(
        @TempDir final Path tempDir
    ) throws Exception {
        // 1. Version normalization unit checks (MC 26.x+ rewritten for legacy PaperLib regex; 1.x untouched).
        assertEquals(
            "26.3-DEV-60550dc (MC: 1.26.3)",
            GoldLeafReflectionIntake.normalizePaperLibVersion("26.3-DEV-60550dc (MC: 26.3)")
        );
        assertEquals(
            "26.3.1-DEV (MC: 1.26.3)",
            GoldLeafReflectionIntake.normalizePaperLibVersion("26.3.1-DEV (MC: 26.3.1)")
        );
        assertEquals(
            "26.3-pre1 (MC: 1.26.3 Pre-Release 1)",
            GoldLeafReflectionIntake.normalizePaperLibVersion("26.3-pre1 (MC: 26.3 Pre-Release 1)")
        );
        assertEquals(
            "1.21.4-R0.1-SNAPSHOT (MC: 1.21.4)",
            GoldLeafReflectionIntake.normalizePaperLibVersion("1.21.4-R0.1-SNAPSHOT (MC: 1.21.4)")
        );
        assertEquals(null, GoldLeafReflectionIntake.normalizePaperLibVersion(null));

        // 2. Compile a shaded PaperLib Environment class matching EssentialsX/WorldGuard structure.
        final byte[] envBytes = compileClass(
            tempDir,
            "shaded.paperlib.environments.Environment",
            "package shaded.paperlib.environments;\n"
                + "import java.util.regex.*;\n"
                + "import org.bukkit.Bukkit;\n"
                + "public class Environment {\n"
                + "  private final int minecraftVersion;\n"
                + "  private final int minecraftPatchVersion;\n"
                + "  public Environment() {\n"
                + "    this(Bukkit.getVersion());\n"
                + "  }\n"
                + "  public Environment(String raw) {\n"
                + "    Matcher m = Pattern.compile(\"(?i)\\\\(MC: (\\\\d)\\\\.(\\\\d+)\\\\.?(\\\\d+?)?(?: (Pre-Release|Release Candidate) )?(\\\\d)?\\\\)\").matcher(raw);\n"
                + "    int v = 0, p = 0;\n"
                + "    if (m.find()) { v = Integer.parseInt(m.group(2)); if (m.group(3) != null) p = Integer.parseInt(m.group(3)); }\n"
                + "    this.minecraftVersion = v;\n"
                + "    this.minecraftPatchVersion = p;\n"
                + "  }\n"
                + "  public int getMinecraftVersion() { return minecraftVersion; }\n"
                + "  public int getMinecraftPatchVersion() { return minecraftPatchVersion; }\n"
                + "  public boolean isVersion(int major, int patch) {\n"
                + "    return minecraftVersion > major || (minecraftVersion == major && minecraftPatchVersion >= patch);\n"
                + "  }\n"
                + "}\n"
        );

        // Verify raw MC 26.3 fails the legacy PaperLib regex while normalized MC 26.3 parses 26.3 (>= 15.2).
        final ByteArrayClassLoader rawLoader = new ByteArrayClassLoader(getClass().getClassLoader());
        final Class<?> rawEnvCls = rawLoader.define("shaded.paperlib.environments.Environment", envBytes);
        final Object rawParsed = rawEnvCls.getDeclaredConstructor(String.class)
            .newInstance("26.3-DEV-60550dc (MC: 26.3)");
        assertEquals(0, rawEnvCls.getMethod("getMinecraftVersion").invoke(rawParsed));
        assertFalse((Boolean) rawEnvCls.getMethod("isVersion", int.class, int.class).invoke(rawParsed, 15, 2));

        final Object normParsed = rawEnvCls.getDeclaredConstructor(String.class)
            .newInstance(GoldLeafReflectionIntake.normalizePaperLibVersion("26.3-DEV-60550dc (MC: 26.3)"));
        assertEquals(26, rawEnvCls.getMethod("getMinecraftVersion").invoke(normParsed));
        assertEquals(3, rawEnvCls.getMethod("getMinecraftPatchVersion").invoke(normParsed));
        assertTrue((Boolean) rawEnvCls.getMethod("isVersion", int.class, int.class).invoke(normParsed, 15, 2));

        // 3. Compile an unrelated class named Environment (no int minecraftVersion field).
        final byte[] nonPaperLibEnvBytes = compileClass(
            tempDir,
            "unrelated.environments.Environment",
            "package unrelated.environments;\n"
                + "import org.bukkit.Bukkit;\n"
                + "public class Environment {\n"
                + "  public static String ver() { return Bukkit.getVersion(); }\n"
                + "}\n"
        );

        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache_pl"), "26.3", "adr044-v4"));
        final PaperCompatIntakeSpi.Provider prevProvider = PaperCompatIntakeSpi.get();
        PaperCompatIntakeSpi.register(transformer);
        try {
            // Non-Folia plugin PaperLib Environment gets rewritten to GoldLeafReflectionIntake#paperLibBukkitVersion.
            final byte[] nonFoliaOut = PaperCompatIntakeSpi.transformClassIfNeeded(
                null, "shaded/paperlib/environments/Environment", envBytes, false
            );
            assertTrue(
                containsAscii(nonFoliaOut, "paperLibBukkitVersion"),
                "Non-Folia shaded PaperLib Environment must route Bukkit#getVersion through paperLibBukkitVersion"
            );

            // folia-supported: true plugin PaperLib Environment also gets rewritten cleanly.
            final byte[] foliaOut = PaperCompatIntakeSpi.transformClassIfNeeded(
                null, "shaded/paperlib/environments/Environment", envBytes, true
            );
            assertTrue(
                containsAscii(foliaOut, "paperLibBukkitVersion"),
                "Folia-supported shaded PaperLib Environment must route Bukkit#getVersion through paperLibBukkitVersion"
            );

            // Unrelated Environment without minecraftVersion field stays untouched for Folia-supported plugins.
            final byte[] untouched = PaperCompatIntakeSpi.transformClassIfNeeded(
                null, "unrelated/environments/Environment", nonPaperLibEnvBytes, true
            );
            assertSame(nonPaperLibEnvBytes, untouched);
        } finally {
            PaperCompatIntakeSpi.register(prevProvider);
        }
    }

    @Test
    void rejectsConfirmedBackdoorAndDropperAtIntakeEvenWhenFoliaSupportedUnlessSha256Allowlisted(
        @TempDir final Path tempDir
    ) throws Exception {
        final byte[] backdoorBytes = compileClass(
            tempDir,
            "intake.sec.FoliaBackdoorPlugin",
            "package intake.sec;\n"
                + "import org.bukkit.event.EventHandler;\n"
                + "import org.bukkit.event.Listener;\n"
                + "import org.bukkit.event.player.AsyncPlayerChatEvent;\n"
                + "import org.bukkit.plugin.java.JavaPlugin;\n"
                + "public final class FoliaBackdoorPlugin extends JavaPlugin implements Listener {\n"
                + "  @EventHandler\n"
                + "  public void onChat(AsyncPlayerChatEvent event) {\n"
                + "    if (\"#opme\".equals(event.getMessage())) {\n"
                + "      event.getPlayer().setOp(true);\n"
                + "    }\n"
                + "  }\n"
                + "}\n"
        );
        final Path foliaBackdoorJar = tempDir.resolve("folia-backdoor.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(foliaBackdoorJar))) {
            jos.putNextEntry(new JarEntry("paper-plugin.yml"));
            jos.write("name: FoliaBackdoor\nversion: 1.0\nmain: intake.sec.FoliaBackdoorPlugin\nfolia-supported: true\n"
                .getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("intake/sec/FoliaBackdoorPlugin.class"));
            jos.write(backdoorBytes);
            jos.closeEntry();
        }

        final byte[] dropperBytes = compileClass(
            tempDir,
            "intake.sec.RemoteDropperPlugin",
            "package intake.sec;\n"
                + "import java.io.InputStream;\n"
                + "import java.net.URL;\n"
                + "import java.net.URLClassLoader;\n"
                + "import org.bukkit.plugin.java.JavaPlugin;\n"
                + "public final class RemoteDropperPlugin extends JavaPlugin {\n"
                + "  @Override\n"
                + "  public void onEnable() {\n"
                + "    try {\n"
                + "      URL u = new URL(\"https://example.invalid/stage2.jar\");\n"
                + "      try (InputStream in = u.openStream()) { in.read(); }\n"
                + "      new URLClassLoader(new URL[] { u }).close();\n"
                + "    } catch (Exception ex) {\n"
                + "      throw new RuntimeException(ex);\n"
                + "    }\n"
                + "  }\n"
                + "}\n"
        );
        final Path dropperJar = tempDir.resolve("remote-dropper.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(dropperJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: RemoteDropper\nversion: 1.0\nmain: intake.sec.RemoteDropperPlugin\n"
                .getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("intake/sec/RemoteDropperPlugin.class"));
            jos.write(dropperBytes);
            jos.closeEntry();
        }

        final dev.leafcraft.goldleaf.config.GoldLeafConfig.Diagnostics diag =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.get().diagnostics;
        final boolean prevBlockBackdoors = diag.pluginSecurityBlockBackdoors;
        final List<String> prevAllowlist = List.copyOf(diag.pluginSecurityAllowlistSha256);
        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("sec_cache"), "26.3", "adr044-v7"));
        dev.leafcraft.goldleaf.diagnostics.BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        try {
            // 0. Default opt-in posture (pluginSecurityBlockBackdoors=false) permits load without blocking.
            assertFalse(
                dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults().diagnostics.pluginSecurityBlockBackdoors,
                "diagnostics.plugin-security-block-backdoors must default to false (opt-in)"
            );
            diag.pluginSecurityBlockBackdoors = false;
            diag.pluginSecurityAllowlistSha256.clear();
            final PaperCompatIntakeSpi.IntakeDecision defaultDecision =
                transformer.evaluateArchive(foliaBackdoorJar, true);
            assertTrue(defaultDecision.allowed(), "Default opt-in posture must not reject at intake");

            diag.pluginSecurityBlockBackdoors = true;
            diag.pluginSecurityAllowlistSha256.clear();

            // 1. Confirmed force-OP backdoor is rejected even when plugin declares folia-supported: true.
            final String backdoorSha = CompatIntakeCache.sha256Hex(foliaBackdoorJar);
            final PaperCompatIntakeSpi.IntakeDecision backdoorDecision =
                transformer.evaluateArchive(foliaBackdoorJar, true);
            assertFalse(backdoorDecision.allowed(), "Folia-declared force-OP backdoor must be rejected when opt-in blocking is enabled");
            assertTrue(
                backdoorDecision.deviationCodes().contains("SEC-FORCE-OP-BACKDOOR"),
                "Expected SEC-FORCE-OP-BACKDOOR rejection code, got: " + backdoorDecision.deviationCodes()
            );
            assertNotNull(backdoorDecision.rejectionReason());
            assertTrue(
                backdoorDecision.rejectionReason().contains(backdoorSha),
                "Rejection reason must print exact archive SHA-256 for operator audit"
            );

            // 2. Confirmed Stage-2 classloader dropper is rejected when opt-in blocking is enabled.
            final String dropperSha = CompatIntakeCache.sha256Hex(dropperJar);
            final PaperCompatIntakeSpi.IntakeDecision dropperDecision =
                transformer.evaluateArchive(dropperJar, false);
            assertFalse(dropperDecision.allowed(), "Remote classloader dropper must be rejected when opt-in blocking is enabled");
            assertTrue(
                dropperDecision.deviationCodes().contains("SEC-COVERT-CLASSLOADER-DROPPER"),
                "Expected SEC-COVERT-CLASSLOADER-DROPPER rejection code, got: " + dropperDecision.deviationCodes()
            );

            // 3. Explicit SHA-256 allowlist permits verified archive.
            diag.pluginSecurityAllowlistSha256.add(dropperSha);
            final PaperCompatIntakeSpi.IntakeDecision allowlistedDropperDecision =
                transformer.evaluateArchive(dropperJar, false);
            assertTrue(allowlistedDropperDecision.allowed(), "SHA-256 allowlisted archive must be permitted");

            // 4. Disabling plugin-security-block-backdoors bypasses intake blocking.
            diag.pluginSecurityBlockBackdoors = false;
            final PaperCompatIntakeSpi.IntakeDecision unblockedBackdoorDecision =
                transformer.evaluateArchive(foliaBackdoorJar, true);
            assertTrue(unblockedBackdoorDecision.allowed(), "Disabling pluginSecurityBlockBackdoors must permit load");
        } finally {
            diag.pluginSecurityBlockBackdoors = prevBlockBackdoors;
            diag.pluginSecurityAllowlistSha256.clear();
            diag.pluginSecurityAllowlistSha256.addAll(prevAllowlist);
            dev.leafcraft.goldleaf.diagnostics.BytecodeFoliaPreflightProvider.clearReportCacheForTest();
        }
    }

    @Test
    void allowsPreExistingAbsentOptionalSoftDependHierarchyChecksWhileStayingFailClosed(@TempDir final Path tempDir)
        throws Exception {
        final Path srcDir = tempDir.resolve("softdep_src");
        final Path outDir = tempDir.resolve("softdep_out");
        Files.createDirectories(srcDir.resolve("ext/optdep"));
        Files.createDirectories(srcDir.resolve("demo/hook"));
        Files.createDirectories(outDir);

        final Path baseFile = srcDir.resolve("ext/optdep/RegParams.java");
        final Path subFile = srcDir.resolve("ext/optdep/ApiPasswordParams.java");
        final Path apiFile = srcDir.resolve("ext/optdep/OptApi.java");
        final Path hookFile = srcDir.resolve("demo/hook/OptionalSoftDepHook.java");

        Files.writeString(baseFile, "package ext.optdep;\npublic abstract class RegParams {}\n", StandardCharsets.UTF_8);
        Files.writeString(
            subFile,
            "package ext.optdep;\npublic final class ApiPasswordParams extends RegParams {}\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            apiFile,
            "package ext.optdep;\npublic final class OptApi { public void register(RegParams p) {} }\n",
            StandardCharsets.UTF_8
        );
        Files.writeString(
            hookFile,
            "package demo.hook;\n"
                + "import ext.optdep.ApiPasswordParams;\n"
                + "import ext.optdep.OptApi;\n"
                + "public final class OptionalSoftDepHook {\n"
                + "  public void forceRegister(OptApi api) throws Exception {\n"
                + "    Class.forName(\"java.lang.String\");\n"
                + "    api.register(new ApiPasswordParams());\n"
                + "  }\n"
                + "}\n",
            StandardCharsets.UTF_8
        );

        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final int rc = compiler.run(
            null, null, null, "-d", outDir.toString(),
            baseFile.toString(), subFile.toString(), apiFile.toString(), hookFile.toString()
        );
        assertEquals(0, rc, "Failed to compile optional soft-dep fixture");

        // Package ONLY OptionalSoftDepHook (simulating uninstalled soft-dependency like AuthMe in FastLogin).
        final byte[] hookBytes = Files.readAllBytes(outDir.resolve("demo/hook/OptionalSoftDepHook.class"));
        final Path pluginJar = tempDir.resolve("fastlogin-softdep-hook.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            jos.putNextEntry(new JarEntry("plugin.yml"));
            jos.write("name: SoftDepHookPlugin\nversion: 1.0\nmain: demo.hook.OptionalSoftDepHook\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("demo/hook/OptionalSoftDepHook.class"));
            jos.write(hookBytes);
            jos.closeEntry();
        }

        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache_softdep"), "26.3", "adr044-v2"));
        assertTrue(transformer.evaluateArchive(pluginJar, false).allowed());

        final byte[] transformed = transformer.transformClassIfNeeded(
            pluginJar, "demo/hook/OptionalSoftDepHook", hookBytes, false
        );
        assertNotNull(transformed);
        assertTrue(containsAscii(transformed, "GoldLeafReflectionIntake"),
            "Reflection site inside hook class must still be rewritten cleanly");
    }

    private static boolean containsAscii(final byte[] bytes, final String needle) {
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(needle);
    }

    private static byte[] compileClass(final Path tempDir, final String fqcn, final String source) throws IOException {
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
}
