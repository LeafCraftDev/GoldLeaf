package dev.leafcraft.goldleaf.compute;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for off-tick asynchronous {@link K4PathTraceRecorder} ({@code goldleaf-ADR-035}).
 *
 * @governedBy goldleaf-ADR-035
 * @trace S-002, S-004, S-005
 */
public final class K4PathTraceRecorderTest {

    private static final Set<String> FORBIDDEN_BLOCKING_OWNERS = Set.of(
        "java/nio/file/Files",
        "java/io/BufferedOutputStream",
        "java/io/OutputStream",
        "java/io/FileOutputStream"
    );

    @Test
    void asyncSinkWritesHeaderRecordsAndTerrainOffTickAndFlushesOnShutdown(@TempDir final Path tempDir)
        throws IOException {
        final Path tracePath = tempDir.resolve("nested/k4.trace.bin");
        final Path terrainPath = tempDir.resolve("nested/k4.trace.bin.terrain.bin");
        final K4PathTraceRecorder.AsyncTraceSink sink = new K4PathTraceRecorder.AsyncTraceSink(
            tracePath,
            terrainPath,
            100,
            64,
            TimeUnit.SECONDS.toNanos(5L),
            false,
            true
        );

        assertTrue(sink.tryClaimTerrainCapture());
        assertFalse(sink.tryClaimTerrainCapture());

        final byte[] terrain = new byte[] {1, 2, 3, 4, 0, 4, 1};
        assertTrue(sink.submitTerrain(terrain));

        final int recordCount = 24;
        for (int i = 0; i < recordCount; i++) {
            final byte[] rec = new byte[128];
            rec[0] = (byte) i;
            rec[127] = (byte) (i ^ 0x5A);
            assertTrue(sink.offerRecord(rec));
        }

        sink.shutdown();

        assertTrue(Files.isRegularFile(terrainPath), "Terrain dump must be written by off-tick writer");
        assertArrayEquals(terrain, Files.readAllBytes(terrainPath));

        assertTrue(Files.isRegularFile(tracePath), "Trace file must be written by off-tick writer");
        final byte[] written = Files.readAllBytes(tracePath);
        assertEquals(8 + recordCount * 128, written.length);
        assertEquals("GLK4TR01", new String(written, 0, 8, StandardCharsets.US_ASCII));
        for (int i = 0; i < recordCount; i++) {
            assertEquals((byte) i, written[8 + i * 128]);
            assertEquals((byte) (i ^ 0x5A), written[8 + i * 128 + 127]);
        }
        assertEquals(0L, sink.droppedCount());
    }

    @Test
    void asyncSinkDropsExcessRecordsWithoutBlockingAndRateLimitsWarnings(@TempDir final Path tempDir)
        throws IOException {
        final Path tracePath = tempDir.resolve("overflow.trace.bin");
        final Path terrainPath = tempDir.resolve("overflow.terrain.bin");
        // Defer writer start so queue saturation is deterministic without timing races.
        final K4PathTraceRecorder.AsyncTraceSink sink = new K4PathTraceRecorder.AsyncTraceSink(
            tracePath,
            terrainPath,
            100,
            3,
            TimeUnit.SECONDS.toNanos(60L),
            false,
            false
        );

        for (int i = 0; i < 3; i++) {
            final byte[] rec = new byte[128];
            rec[0] = (byte) (i + 1);
            assertTrue(sink.offerRecord(rec), "Record within queue capacity should be accepted");
        }
        for (int i = 0; i < 5; i++) {
            assertFalse(sink.offerRecord(new byte[128]), "Excess record must be dropped without blocking");
        }

        assertEquals(3, sink.acceptedCount());
        assertEquals(5L, sink.droppedCount());
        assertEquals(1L, sink.dropWarningCount(), "Drop warning must be rate-limited within the window");

        sink.startWriter();
        sink.shutdown();

        final byte[] written = Files.readAllBytes(tracePath);
        assertEquals(8 + 3 * 128, written.length);
        assertEquals(1, written[8]);
        assertEquals(2, written[8 + 128]);
        assertEquals(3, written[8 + 2 * 128]);
    }

    @Test
    void asyncSinkEnforcesMaxRecordsAndStopsAccepting(@TempDir final Path tempDir) throws IOException {
        final Path tracePath = tempDir.resolve("maxcap.trace.bin");
        final Path terrainPath = tempDir.resolve("maxcap.terrain.bin");
        final K4PathTraceRecorder.AsyncTraceSink sink = new K4PathTraceRecorder.AsyncTraceSink(
            tracePath,
            terrainPath,
            5,
            32,
            TimeUnit.SECONDS.toNanos(5L),
            false,
            true
        );

        for (int i = 0; i < 5; i++) {
            final byte[] rec = new byte[128];
            rec[0] = (byte) (10 + i);
            assertTrue(sink.offerRecord(rec));
        }
        assertTrue(sink.isClosed(), "Sink must auto-close once maxRecords is reached");
        assertFalse(sink.offerRecord(new byte[128]), "Records beyond maxRecords must be rejected");

        sink.shutdown();

        final byte[] written = Files.readAllBytes(tracePath);
        assertEquals(8 + 5 * 128, written.length);
        for (int i = 0; i < 5; i++) {
            assertEquals((byte) (10 + i), written[8 + i * 128]);
        }
    }

    @Test
    void recordMethodBytecodeContainsZeroBlockingIoOrMonitorLocks() throws IOException {
        final byte[] classBytes;
        try (InputStream in = K4PathTraceRecorder.class.getResourceAsStream("K4PathTraceRecorder.class")) {
            assertNotNull(in, "K4PathTraceRecorder.class must be readable on test classpath");
            classBytes = in.readAllBytes();
        }
        final ClassModel model = ClassFile.of().parse(classBytes);
        MethodModel recordMethod = null;
        for (final MethodModel m : model.methods()) {
            if ("record".equals(m.methodName().stringValue())) {
                recordMethod = m;
                break;
            }
        }
        assertNotNull(recordMethod, "K4PathTraceRecorder#record must exist");
        final CodeModel code = recordMethod.code().orElseThrow();
        final List<String> violations = new ArrayList<>();
        for (final CodeElement el : code) {
            if (el instanceof final MonitorInstruction mon && mon.opcode() == Opcode.MONITORENTER) {
                violations.add("MONITORENTER in K4PathTraceRecorder#record");
            }
            if (el instanceof final InvokeInstruction inv) {
                final String owner = inv.owner().asInternalName();
                final String name = inv.name().stringValue();
                if (FORBIDDEN_BLOCKING_OWNERS.contains(owner)) {
                    violations.add(owner + "#" + name);
                }
                if (("java/lang/Thread".equals(owner) && "sleep".equals(name))
                    || ("java/util/concurrent/CountDownLatch".equals(owner) && "await".equals(name))) {
                    violations.add(owner + "#" + name);
                }
            }
        }
        assertTrue(
            violations.isEmpty(),
            "K4PathTraceRecorder#record runs on REGION_TICK and must not invoke blocking I/O or monitors (S-005): "
                + violations
        );
    }
}
