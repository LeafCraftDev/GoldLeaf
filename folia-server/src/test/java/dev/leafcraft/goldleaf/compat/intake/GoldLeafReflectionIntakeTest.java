package dev.leafcraft.goldleaf.compat.intake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.GlobalStatusPlane;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 3A tests for {@link GoldLeafReflectionIntake} and {@link GoldLeafVirtualMemberAnchor}:
 * versioned CraftBukkit normalization, sentinel {@link Field}/{@link Method} handles dispatched
 * via rewritten bytecode onto {@link GlobalStatusPlane}, fail-closed {@link IllegalArgumentException}
 * when a sentinel escapes to an untransformed external helper, and fail-closed
 * {@link SecurityException} on protected internal Folia/Moonrise/Connection reflection
 * ({@code goldleaf-ADR-044} §4.2, §12 Gate 3A, {@code COMPAT-04}, {@code S-004}).
 */
final class GoldLeafReflectionIntakeTest {

    private static final class ByteArrayClassLoader extends ClassLoader {
        ByteArrayClassLoader(final ClassLoader parent) {
            super(parent);
        }

        Class<?> define(final String fqcn, final byte[] bytes) {
            return defineClass(fqcn, bytes, 0, bytes.length);
        }
    }

    // Synthetic stub classes named like Paper/NMS targets for testing sentinel lookup without server boot.
    public static final class CraftServer {
    }

    public static final class ServerLevel {
    }

    @BeforeEach
    void setUp() {
        final GlobalStatusPlane plane = new GlobalStatusPlane();
        plane.seedPlayerJoin(new PaperCompatStatusSpi.EntityStatusSnapshot(
            UUID.randomUUID(), "Online1", "world", 0.0d, 64.0d, 0.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 0, true, true, false, null, 1L
        ));
        plane.recordRegionTickMetrics(1L, "world", 10_000_000L, 1, 16);
        PaperCompatStatusSpi.register(plane);
    }

    @AfterEach
    void tearDown() {
        PaperCompatStatusSpi.resetDefault();
    }

    @Test
    void normalizesVersionedCraftBukkitAndDispatchesSentinelHandlesViaRewrittenBytecode(@TempDir final Path tempDir)
        throws Exception {
        assertEquals(
            "org.bukkit.craftbukkit.CraftServer",
            GoldLeafReflectionIntake.normalizeClassName("org.bukkit.craftbukkit.v1_20_R3.CraftServer")
        );

        // Compile a synthetic plugin class using reflection and transform it with PaperCompatIntakeTransformer.
        final byte[] raw = compileClass(
            tempDir,
            "reflect.sample.ReflectProbe",
            "package reflect.sample;\n"
                + "import java.lang.reflect.*;\n"
                + "public class ReflectProbe {\n"
                + "  public Field fetchSentinelField(Class<?> cls) throws Exception {\n"
                + "    return cls.getDeclaredField(\"entityTickList\");\n"
                + "  }\n"
                + "  public Object readField(Field f, Object target) throws Exception {\n"
                + "    return f.get(target);\n"
                + "  }\n"
                + "  public Object invokeTps(Class<?> cls, Object target) throws Exception {\n"
                + "    Method m = cls.getMethod(\"getTPS\");\n"
                + "    return m.invoke(target);\n"
                + "  }\n"
                + "}\n"
        );
        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache"), "26.3", "adr044-v1"));
        final byte[] rewritten = transformer.transformClassBytes(null, "reflect/sample/ReflectProbe", raw, Map.of(), false);

        final Class<?> probeCls = new ByteArrayClassLoader(getClass().getClassLoader())
            .define("reflect.sample.ReflectProbe", rewritten);
        final Object probe = probeCls.getDeclaredConstructor().newInstance();

        final Field sentinel = (Field) probeCls.getMethod("fetchSentinelField", Class.class).invoke(probe, ServerLevel.class);
        assertNotNull(sentinel);
        assertTrue(GoldLeafReflectionIntake.isSentinelField(sentinel));

        // Inside rewritten bytecode, sentinel Field#get returns live GlobalStatusPlane online list!
        final Object list = probeCls.getMethod("readField", Field.class, Object.class).invoke(probe, sentinel, new ServerLevel());
        assertTrue(list instanceof List<?>);
        assertEquals(1, ((List<?>) list).size());

        // Inside rewritten bytecode, sentinel Method#invoke returns live TPS array!
        final double[] tps = (double[]) probeCls.getMethod("invokeTps", Class.class, Object.class)
            .invoke(probe, CraftServer.class, new CraftServer());
        assertEquals(3, tps.length);
        assertEquals(20.0d, tps[0], 0.01d);

        // Escaping sentinel Field into UNTRANSFORMED external code calling Field#get fails closed (IllegalArgumentException)!
        assertThrows(IllegalArgumentException.class, () -> sentinel.get(new ServerLevel()));
        assertThrows(IllegalArgumentException.class, () -> sentinel.set(new ServerLevel(), "corrupt"));
    }

    @Test
    void forNameResolvesCallerPluginClassLoaderClasses(@TempDir final Path tempDir) throws Exception {
        final byte[] targetBytes = compileClass(
            tempDir,
            "plugin.isolated.ManifestTarget",
            "package plugin.isolated;\n"
                + "public final class ManifestTarget {}\n"
        );
        final byte[] callerRaw = compileClass(
            tempDir,
            "plugin.isolated.ManifestDeserializer",
            "package plugin.isolated;\n"
                + "public final class ManifestDeserializer {\n"
                + "  public Class<?> resolve(String name) throws ClassNotFoundException {\n"
                + "    return Class.forName(name);\n"
                + "  }\n"
                + "}\n"
        );
        final PaperCompatIntakeTransformer transformer =
            new PaperCompatIntakeTransformer(new CompatIntakeCache(tempDir.resolve("cache"), "26.3", "adr044-v1"));
        final byte[] callerRewritten =
            transformer.transformClassBytes(null, "plugin/isolated/ManifestDeserializer", callerRaw, Map.of(), false);

        final ByteArrayClassLoader pluginLoader = new ByteArrayClassLoader(getClass().getClassLoader());
        final Class<?> expectedTarget = pluginLoader.define("plugin.isolated.ManifestTarget", targetBytes);
        final Class<?> deserializerCls = pluginLoader.define("plugin.isolated.ManifestDeserializer", callerRewritten);
        final Object deserializer = deserializerCls.getDeclaredConstructor().newInstance();

        final Class<?> resolved = (Class<?>) deserializerCls.getMethod("resolve", String.class)
            .invoke(deserializer, "plugin.isolated.ManifestTarget");
        assertEquals(expectedTarget, resolved);
    }

    @Test
    void blocksForbiddenRegionizerAndConnectionReflectionFailClosed() {
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.forName("io.papermc.paper.threadedregions.ThreadedRegionizer")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.forName("net.minecraft.network.Connection")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.setFieldValue(
                GoldLeafVirtualMemberAnchor.SENTINEL_ENTITY_TICK_LIST, new ServerLevel(), List.of()
            )
        );
    }

    private static byte[] compileClass(final Path tempDir, final String fqcn, final String source) throws Exception {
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
