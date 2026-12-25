package dev.leafcraft.goldleaf.netclient;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the standalone universal Fabric + NeoForge {@code goldleaf-net} client JAR contains
 * both loader descriptors, all {@code dev.leafcraft.goldleaf.netclient} classes, zero mixins,
 * and zero {@code LeafAnvil} or server-plugin classes ({@code goldleaf-ADR-063}, {@code ADR-126}).
 *
 * @governedBy goldleaf-ADR-063, ADR-126
 * @trace S-004
 */
@DisplayName("goldleaf-ADR-063: goldleaf-net Universal Fabric+NeoForge JAR Packaging Verification")
class GoldLeafNetJarPackagingTest {

    @Test
    void universalClientJarHasBothLoaderDescriptorsAndZeroBloat() throws Exception {
        String jarPath = System.getProperty("goldleaf.net.jar.path");
        assertNotNull(jarPath, "goldleaf.net.jar.path system property must be set by Gradle");
        Path path = Path.of(jarPath);
        assertTrue(Files.isRegularFile(path), "Built JAR must exist: " + path);
        assertTrue(Files.size(path) < 256 * 1024, "Thin client JAR must stay under 256 KiB; got " + Files.size(path));

        try (JarFile jar = new JarFile(path.toFile())) {
            assertNotNull(jar.getEntry("fabric.mod.json"), "Missing fabric.mod.json");
            assertNotNull(jar.getEntry("META-INF/neoforge.mods.toml"), "Missing META-INF/neoforge.mods.toml");
            assertNotNull(jar.getEntry("dev/leafcraft/goldleaf/netclient/GlEntV4ClientReceiver.class"));
            assertNotNull(jar.getEntry("dev/leafcraft/goldleaf/netclient/MinecraftGlEntV4Applier.class"));
            assertNotNull(jar.getEntry("dev/leafcraft/goldleaf/netclient/GoldLeafRawPayload.class"));
            assertNotNull(jar.getEntry("dev/leafcraft/goldleaf/netclient/fabric/FabricGoldLeafNetClientMod.class"));
            assertNotNull(jar.getEntry("dev/leafcraft/goldleaf/netclient/neoforge/NeoForgeGoldLeafNetClientMod.class"));
            assertNull(jar.getEntry("plugin.yml"), "Client-only JAR must not contain plugin.yml");
            assertNull(jar.getEntry("paper-plugin.yml"), "Client-only JAR must not contain paper-plugin.yml");

            boolean hasLeafAnvilClass = jar.stream().anyMatch(e -> e.getName().startsWith("net/leaf/anvil/"));
            boolean hasMixinJson = jar.stream().anyMatch(e -> e.getName().endsWith(".mixins.json"));
            assertTrue(!hasLeafAnvilClass, "goldleaf-net must have zero net.leaf.anvil classes");
            assertTrue(!hasMixinJson, "goldleaf-net must have zero mixin descriptors");
        }
    }
}
