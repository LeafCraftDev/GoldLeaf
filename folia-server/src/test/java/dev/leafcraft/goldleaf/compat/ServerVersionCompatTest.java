package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.craftbukkit.CraftServer;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link CraftServer} version formatting and Bukkit version normalization so
 * Folia-aware plugins (such as Iris {@code CapabilitySnapshot} and VolmLib
 * {@code NativeVersion}) recognize GoldLeaf as a Folia-family server without breaking
 * GoldLeaf brand identity or bStats Minecraft-version parsing ({@code goldleaf-ADR-044}).
 */
final class ServerVersionCompatTest {

    private static final Pattern VOLMLIB_NATIVE_VERSION_RELEASE = Pattern.compile(
        "([0-9]+\\.[0-9]+(?:\\.[0-9]+)?)(?:\\.build\\.[0-9]+)?(?:-[0-9A-Za-z.+-]+)?"
    );

    private static final Pattern ESSENTIALSX_BUKKIT_VERSION = Pattern.compile(
        "^(\\d+)\\.(\\d+)\\.?([0-9]*)?(?:-snapshot-(\\d+))?(?:-pre-?(\\d+))?(?:-rc-?(\\d+))?"
            + "(?:\\.build\\.(\\d+)(?:-([a-z]+))?)?(?:-?R?([\\d.]+))?(?:(?:\\.local)?-SNAPSHOT)?$"
    );

    @Test
    void formatServerVersionIncludesFoliaFamilyMarkerAndPreservesBStatsAndTokens() throws Exception {
        final Method format = CraftServer.class.getDeclaredMethod(
            "formatServerVersion", String.class, String.class, String.class
        );
        format.setAccessible(true);

        final String version = (String) format.invoke(null, "GoldLeaf", "26.3-99-60a7c4b", "26.3");
        assertEquals("26.3-99-60a7c4b [Folia] (MC: 26.3)", version);
        assertTrue(version.toLowerCase(Locale.ROOT).contains("folia"));
        assertEquals("26.3-99-60a7c4b", version.split(" ")[0]);

        // Preserve exact bStats Metrics.java extraction and single-parenthesis parsers.
        assertEquals(1, version.chars().filter(ch -> ch == '(').count());
        assertEquals(1, version.chars().filter(ch -> ch == ')').count());
        final String bStatsMcVersion = version.substring(version.indexOf("MC: ") + 4, version.length() - 1);
        assertEquals("26.3", bStatsMcVersion);

        // Do not duplicate [Folia] when brand or version already declares Folia.
        final String stockFolia = (String) format.invoke(null, "Folia", "26.3-99-60a7c4b", "26.3");
        assertEquals("26.3-99-60a7c4b (MC: 26.3)", stockFolia);
        assertFalse(stockFolia.contains("[Folia]"));
    }

    @Test
    void normalizeBukkitVersionMakesLocalSnapshotSemverAndVolmLibCompatible() throws Exception {
        final Method normalize = CraftServer.class.getDeclaredMethod("normalizeBukkitVersion", String.class);
        normalize.setAccessible(true);

        final String local = (String) normalize.invoke(null, "26.3.local-SNAPSHOT");
        assertEquals("26.3-R0.1-SNAPSHOT", local);
        final Matcher localMatch = VOLMLIB_NATIVE_VERSION_RELEASE.matcher(local);
        assertTrue(localMatch.matches());
        assertEquals("26.3", localMatch.group(1));
        assertTrue(ESSENTIALSX_BUKKIT_VERSION.matcher(local).matches());

        final String ciBuild = (String) normalize.invoke(null, "26.3.build.99-alpha");
        assertEquals("26.3.build.99-alpha", ciBuild);
        final Matcher ciMatch = VOLMLIB_NATIVE_VERSION_RELEASE.matcher(ciBuild);
        assertTrue(ciMatch.matches());
        assertEquals("26.3", ciMatch.group(1));
        assertTrue(ESSENTIALSX_BUKKIT_VERSION.matcher(ciBuild).matches());

        assertEquals("Unknown-Version", normalize.invoke(null, "Unknown-Version"));
        assertNull(normalize.invoke(null, new Object[] {null}));
    }
}
