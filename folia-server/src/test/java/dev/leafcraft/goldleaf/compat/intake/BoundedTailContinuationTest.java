package dev.leafcraft.goldleaf.compat.intake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.intake.BoundedTailContinuationLifter.LiftAssessment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate 3A tests for {@link BoundedTailContinuationLifter} verifying strict bounded
 * {@code void}-method single-teleport eligibility and fail-closed
 * {@code COMPAT_UNLIFTABLE_SYNC_CONTINUATION} rejection on non-void returns, multi-teleport loops,
 * synchronized monitors, crossing {@code try/catch}, and mutable local captures
 * ({@code goldleaf-ADR-044} §5.3, §12 Gate 3A, {@code COMPAT-05}, {@code S-004}).
 */
final class BoundedTailContinuationTest {

    @Test
    void acceptsBoundedVoidSingleTeleportAndRejectsAllUnsafeControlFlowShapes(@TempDir final Path tempDir)
        throws IOException {
        final String src = ""
            + "package cont.sample;\n"
            + "import java.util.List;\n"
            + "import org.bukkit.Location;\n"
            + "import org.bukkit.entity.Player;\n"
            + "public class TeleportCases {\n"
            + "  public void safeTail(Player p, Location loc, String msg) {\n"
            + "    if (p.teleport(loc)) { p.sendMessage(msg); }\n"
            + "  }\n"
            + "  public boolean unsafeNonVoid(Player p, Location loc) {\n"
            + "    return p.teleport(loc);\n"
            + "  }\n"
            + "  public void unsafeMultiTeleport(Player p, Location a, Location b) {\n"
            + "    p.teleport(a); p.teleport(b);\n"
            + "  }\n"
            + "  public synchronized void unsafeSynchronized(Player p, Location loc) {\n"
            + "    p.teleport(loc);\n"
            + "  }\n"
            + "  public void unsafeTryCatch(Player p, Location loc) {\n"
            + "    try { p.teleport(loc); } catch (RuntimeException ex) { p.sendMessage(ex.getMessage()); }\n"
            + "  }\n"
            + "  public void unsafeMutableParam(Player p, Location loc, List<String> mutableLog) {\n"
            + "    if (p.teleport(loc)) { mutableLog.add(\"ok\"); }\n"
            + "  }\n"
            + "}\n";

        final byte[] bytes = compileWithTestClasspath(tempDir, "cont.sample.TeleportCases", src);
        final List<LiftAssessment> assessments = BoundedTailContinuationLifter.assessClass(bytes);
        final Map<String, LiftAssessment> byName = assessments.stream()
            .collect(Collectors.toMap(LiftAssessment::methodName, a -> a));

        assertEquals(6, byName.size());
        assertTrue(byName.get("safeTail").eligible());

        for (final String rejected : List.of(
            "unsafeNonVoid", "unsafeMultiTeleport", "unsafeSynchronized", "unsafeTryCatch", "unsafeMutableParam"
        )) {
            final LiftAssessment a = byName.get(rejected);
            assertFalse(a.eligible(), rejected + " must be rejected as unliftable");
            assertEquals(BoundedTailContinuationLifter.CODE_UNLIFTABLE, a.rejectionCode());
        }
    }

    private static byte[] compileWithTestClasspath(
        final Path tempDir,
        final String fqcn,
        final String source
    ) throws IOException {
        final Path srcDir = tempDir.resolve("src");
        final Path outDir = tempDir.resolve("out");
        final Path javaFile = srcDir.resolve(fqcn.replace('.', '/') + ".java");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(outDir);
        Files.writeString(javaFile, source, StandardCharsets.UTF_8);

        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final String cp = System.getProperty("java.class.path");
        final int rc = compiler.run(null, null, null, "-cp", cp, "-d", outDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Failed to compile " + fqcn);
        return Files.readAllBytes(outDir.resolve(fqcn.replace('.', '/') + ".class"));
    }
}
