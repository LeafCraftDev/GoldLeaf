package dev.leafcraft.goldleaf.diagnostics;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootShutdownTelemetryCoverageTest {

    @Test
    void bootShutdownTelemetryCoversPhasesSlowPluginsLingeringAuditAndLogging() {
        final AtomicLong nanos = new AtomicLong(10_000_000L);
        final BootShutdownTelemetry tel = new BootShutdownTelemetry(nanos::get);

        assertThrows(IllegalArgumentException.class, () -> new BootShutdownTelemetry.PluginTiming("p", -1L));
        assertEquals(2.5d, new BootShutdownTelemetry.PluginTiming("p", 2_500_000L).durationMs(), 0.001d);

        // Complete before start is a no-op
        tel.markBootComplete();
        tel.markShutdownComplete();
        assertEquals(-1L, tel.phaseDurationNanos(BootShutdownTelemetry.PHASE_TOTAL_BOOT));
        assertEquals(-1L, tel.endPhase("missing"));

        tel.markBootStart();
        tel.startPhase(BootShutdownTelemetry.PHASE_BOOTSTRAP);
        nanos.addAndGet(5_000_000L);
        assertEquals(5_000_000L, tel.endPhase(BootShutdownTelemetry.PHASE_BOOTSTRAP));
        tel.markBootComplete();
        assertEquals(5_000_000L, tel.phaseDurationNanos(BootShutdownTelemetry.PHASE_TOTAL_BOOT));

        tel.recordPluginEnable(null, 100L);
        tel.recordPluginEnable("   ", 100L);
        for (int i = 0; i < 12; i++) {
            tel.recordPluginEnable("Plugin" + i, (i + 1) * 5_000_000L);
        }
        assertEquals(10, tel.slowPlugins(1L).size());

        final String bootSummary = tel.formatBootSummary(1L);
        assertTrue(bootSummary.contains("bootstrap="));
        assertTrue(bootSummary.contains("Slow plugins"));

        tel.markShutdownStart();
        tel.startPhase(BootShutdownTelemetry.PHASE_SHUTDOWN_IO_FLUSH);
        nanos.addAndGet(2_000_000L);
        tel.endPhase(BootShutdownTelemetry.PHASE_SHUTDOWN_IO_FLUSH);
        tel.markShutdownComplete();

        final String emptyShutdown = tel.formatShutdownSummary(null);
        assertTrue(emptyShutdown.contains("io-flush="));
        final String withLingering = tel.formatShutdownSummary(List.of(
            new BootShutdownTelemetry.LingeringThread("Worker-1", Thread.State.RUNNABLE, List.of("a.B.c(B.java:1)")),
            new BootShutdownTelemetry.LingeringThread("Worker-2", Thread.State.WAITING, List.of())
        ));
        assertTrue(withLingering.contains("Worker-1"));
        assertTrue(withLingering.contains("Worker-2"));

        // filterLingeringThreads with current, daemon, dead, ignored JVM, ignored runtime prefix, and live non-daemon
        final Thread liveWorker = new Thread(() -> {
            try {
                Thread.sleep(5_000L);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "GoldLeafTestLingeringWorker");
        liveWorker.setDaemon(false);
        liveWorker.start();
        final Thread daemonWorker = new Thread(() -> {
            try {
                Thread.sleep(5_000L);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "GoldLeafTestDaemonWorker");
        daemonWorker.setDaemon(true);
        daemonWorker.start();
        final Thread ignoredPrefixWorker = new Thread(() -> {
            try {
                Thread.sleep(5_000L);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "Craft Scheduler Thread - 99");
        ignoredPrefixWorker.setDaemon(false);
        ignoredPrefixWorker.start();
        final Thread ignoredJvmWorker = new Thread(() -> {
            try {
                Thread.sleep(5_000L);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "Server thread");
        ignoredJvmWorker.setDaemon(false);
        ignoredJvmWorker.start();
        final Thread deadWorker = new Thread(() -> {}, "DeadWorker");

        try {
            final Map<Thread, StackTraceElement[]> traces = new LinkedHashMap<>();
            traces.put(Thread.currentThread(), new StackTraceElement[0]);
            traces.put(daemonWorker, new StackTraceElement[0]);
            traces.put(deadWorker, new StackTraceElement[0]);
            traces.put(ignoredPrefixWorker, new StackTraceElement[0]);
            traces.put(ignoredJvmWorker, new StackTraceElement[0]);
            traces.put(liveWorker, new StackTraceElement[]{
                new StackTraceElement("C1", "m1", "C1.java", 1),
                new StackTraceElement("C2", "m2", "C2.java", 2),
                new StackTraceElement("C3", "m3", "C3.java", 3),
                new StackTraceElement("C4", "m4", "C4.java", 4)
            });
            final List<BootShutdownTelemetry.LingeringThread> filtered = BootShutdownTelemetry.filterLingeringThreads(
                traces,
                Thread.currentThread()
            );
            assertEquals(1, filtered.size());
            assertEquals("GoldLeafTestLingeringWorker", filtered.get(0).name());
            assertEquals(3, filtered.get(0).topFrames().size());

            // Exercise logBootSummary and logShutdownSummaryAndAudit
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final boolean prevBoot = cfg.diagnostics.bootTelemetryEnabled;
            final boolean prevAudit = cfg.diagnostics.shutdownNonDaemonThreadAudit;
            try {
                cfg.diagnostics.bootTelemetryEnabled = false;
                cfg.diagnostics.shutdownNonDaemonThreadAudit = false;
                tel.logBootSummary();
                tel.logShutdownSummaryAndAudit();

                cfg.diagnostics.bootTelemetryEnabled = true;
                cfg.diagnostics.shutdownNonDaemonThreadAudit = false;
                tel.logBootSummary();
                tel.logShutdownSummaryAndAudit();

                cfg.diagnostics.shutdownNonDaemonThreadAudit = true;
                tel.logShutdownSummaryAndAudit();
            } finally {
                cfg.diagnostics.bootTelemetryEnabled = prevBoot;
                cfg.diagnostics.shutdownNonDaemonThreadAudit = prevAudit;
            }
        } finally {
            liveWorker.interrupt();
            daemonWorker.interrupt();
            ignoredPrefixWorker.interrupt();
            ignoredJvmWorker.interrupt();
        }
        tel.reset();
        assertEquals(-1L, tel.phaseDurationNanos(BootShutdownTelemetry.PHASE_TOTAL_BOOT));
    }
}
