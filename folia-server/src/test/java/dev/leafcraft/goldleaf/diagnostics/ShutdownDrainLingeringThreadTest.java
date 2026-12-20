package dev.leafcraft.goldleaf.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.destroystokyo.paper.Metrics;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import net.minecraft.server.ServerInterface;
import net.minecraft.server.rcon.thread.GenericThread;
import net.minecraft.server.rcon.thread.QueryThreadGs4;
import net.minecraft.server.rcon.thread.RconClient;
import net.minecraft.server.rcon.thread.RconThread;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Gate 1 reproduction and regression tests for lingering non-daemon threads reported by
 * {@link BootShutdownTelemetry} during GoldLeaf shutdown drain ({@code goldleaf-ADR-016},
 * {@code REQ-RTP-S-002}, {@code REQ-RTP-S-004}).
 *
 * @governedBy goldleaf-ADR-016
 * @trace REQ-RTP-S-002, REQ-RTP-S-004
 */
final class ShutdownDrainLingeringThreadTest {

    @Test
    void paperMetricsUsesNamedDaemonThreadAndDoesNotLeakNonDaemonPoolThread() throws Exception {
        final Set<String> beforeLingering = BootShutdownTelemetry.auditLingeringNonDaemonThreads().stream()
            .map(BootShutdownTelemetry.LingeringThread::name)
            .collect(Collectors.toSet());

        final Metrics metrics = new Metrics(
            "Folia",
            UUID.randomUUID().toString(),
            false,
            Logger.getLogger("ShutdownDrainLingeringThreadTest")
        );
        try {
            final List<BootShutdownTelemetry.LingeringThread> addedNonDaemon =
                BootShutdownTelemetry.auditLingeringNonDaemonThreads().stream()
                    .filter(t -> !beforeLingering.contains(t.name()))
                    .toList();

            assertTrue(
                addedNonDaemon.isEmpty(),
                () -> "Metrics should not spawn non-daemon threads, but audit found: " + addedNonDaemon
            );

            final boolean hasNamedDaemon = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.isAlive() && t.isDaemon() && "bStats-Metrics".equals(t.getName()));
            assertTrue(hasNamedDaemon, "Expected live daemon thread named 'bStats-Metrics'");

            metrics.shutdown();
            final Field schedulerField = Metrics.class.getDeclaredField("scheduler");
            schedulerField.setAccessible(true);
            final ScheduledExecutorService exec = (ScheduledExecutorService) schedulerField.get(metrics);
            assertTrue(exec.isShutdown(), "Metrics#shutdown() must shut down its scheduler");
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS), "Metrics scheduler should terminate promptly");
            Metrics.PaperMetrics.stopMetrics(); // idempotent no-op when no active metrics registered
        } finally {
            metrics.shutdown();
        }
    }

    @Test
    void genericThreadIsDaemonAndRconStopNonBlockingClosesSocketImmediately() throws Exception {
        final ServerSocket serverSocket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
        serverSocket.setSoTimeout(500);

        final Constructor<RconThread> ctor = RconThread.class.getDeclaredConstructor(
            ServerInterface.class,
            ServerSocket.class,
            String.class
        );
        ctor.setAccessible(true);
        final RconThread rcon = ctor.newInstance(null, serverSocket, "test-secret");
        assertTrue(rcon.start(), "RconThread should start");

        final Field threadField = GenericThread.class.getDeclaredField("thread");
        threadField.setAccessible(true);
        final Thread rconThread = (Thread) threadField.get(rcon);
        try {
            assertTrue(rconThread.isDaemon(), "GenericThread/RconThread must be daemon so it cannot block JVM exit");

            final List<BootShutdownTelemetry.LingeringThread> lingering =
                BootShutdownTelemetry.auditLingeringNonDaemonThreads();
            assertFalse(
                lingering.stream().anyMatch(t -> t.name().startsWith("RCON Listener")),
                () -> "RCON Listener should not be reported as a lingering non-daemon thread: " + lingering
            );

            final long stopStartNanos = System.nanoTime();
            rcon.stopNonBlocking();
            assertTrue(serverSocket.isClosed(), "stopNonBlocking() must close the RCON ServerSocket immediately");

            rconThread.join(400L);
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStartNanos);
            assertFalse(
                rconThread.isAlive(),
                "RconThread should exit promptly after stopNonBlocking() closes its ServerSocket (elapsed=" + elapsedMs + "ms)"
            );
        } finally {
            rcon.stopNonBlocking();
            try {
                serverSocket.close();
            } catch (final IOException ignored) {
                // idempotent test cleanup
            }
            if (rconThread != null) {
                rconThread.join(1_000L);
            }
        }
    }

    @Test
    void auditStillDetectsGenuineDefaultPoolNonDaemonLeaks() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread fakePoolLeak = new Thread(() -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "pool-99-thread-1");
        fakePoolLeak.setDaemon(false);
        fakePoolLeak.start();
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            final List<BootShutdownTelemetry.LingeringThread> found = BootShutdownTelemetry.filterLingeringThreads(
                Map.of(fakePoolLeak, new StackTraceElement[0]),
                Thread.currentThread()
            );
            assertEquals(1, found.size());
            assertEquals("pool-99-thread-1", found.get(0).name());
        } finally {
            release.countDown();
            fakePoolLeak.join(1_000L);
        }
    }

    @Test
    void auditIgnoresSparkCachedHealthReportSocketWorkerThreads() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread sparkWorker = new Thread(() -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "spark-heath-report-socket-worker-3-thread-1");
        sparkWorker.setDaemon(false);
        sparkWorker.start();
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            final List<BootShutdownTelemetry.LingeringThread> found = BootShutdownTelemetry.filterLingeringThreads(
                Map.of(sparkWorker, new StackTraceElement[0]),
                Thread.currentThread()
            );
            assertTrue(found.isEmpty(), () -> "Expected Spark cached socket worker to be ignored, got: " + found);
        } finally {
            release.countDown();
            sparkWorker.join(1_000L);
        }
    }

    @Test
    void queryThreadGs4IsDaemonAndStopNonBlockingClosesSocketImmediately() throws Exception {
        final ServerInterface serverInterface = Mockito.mock(ServerInterface.class);
        Mockito.when(serverInterface.getServerIp()).thenReturn("127.0.0.1");
        Mockito.when(serverInterface.getServerPort()).thenReturn(25565);
        Mockito.when(serverInterface.getServerName()).thenReturn("GoldLeafTest");
        Mockito.when(serverInterface.getMaxPlayers()).thenReturn(20);
        Mockito.when(serverInterface.getLevelIdName()).thenReturn("world");

        final Constructor<QueryThreadGs4> ctor = QueryThreadGs4.class.getDeclaredConstructor(
            ServerInterface.class,
            int.class
        );
        ctor.setAccessible(true);
        final QueryThreadGs4 query = ctor.newInstance(serverInterface, 0);
        assertTrue(query.start(), "QueryThreadGs4 should bind an ephemeral UDP port and start");

        final Field threadField = GenericThread.class.getDeclaredField("thread");
        threadField.setAccessible(true);
        final Thread queryThread = (Thread) threadField.get(query);

        final Field socketField = QueryThreadGs4.class.getDeclaredField("socket");
        socketField.setAccessible(true);
        final DatagramSocket udpSocket = (DatagramSocket) socketField.get(query);
        try {
            assertTrue(queryThread.isDaemon(), "QueryThreadGs4 must run on a daemon thread");
            assertFalse(
                BootShutdownTelemetry.auditLingeringNonDaemonThreads().stream()
                    .anyMatch(t -> t.name().startsWith("Query Listener")),
                "Query Listener must not appear as a lingering non-daemon thread"
            );

            query.stopNonBlocking();
            assertTrue(udpSocket.isClosed(), "QueryThreadGs4#stopNonBlocking() must close its DatagramSocket");
            queryThread.join(400L);
            assertFalse(queryThread.isAlive(), "QueryThreadGs4 should exit promptly after stopNonBlocking()");
        } finally {
            query.stopNonBlocking();
            if (queryThread != null) {
                queryThread.join(1_000L);
            }
        }
    }

    @Test
    void rconClientStopNonBlockingClosesConnectedSocketPromptly() throws Exception {
        final Field bukkitServerField = Bukkit.class.getDeclaredField("server");
        bukkitServerField.setAccessible(true);
        final Object previousServer = bukkitServerField.get(null);
        final Server mockServer = Mockito.mock(Server.class);
        final PluginManager mockPm = Mockito.mock(PluginManager.class);
        Mockito.when(mockServer.getPluginManager()).thenReturn(mockPm);
        bukkitServerField.set(null, mockServer);
        try (ServerSocket listener = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
             Socket clientSide = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
             Socket serverSide = listener.accept()) {
            final RconClient rconClient = new RconClient(null, "secret", serverSide);
            assertTrue(rconClient.start(), "RconClient should start");

            final Field threadField = GenericThread.class.getDeclaredField("thread");
            threadField.setAccessible(true);
            final Thread clientThread = (Thread) threadField.get(rconClient);
            try {
                assertTrue(clientThread.isDaemon(), "RconClient must run on a daemon thread");
                rconClient.stopNonBlocking();
                assertTrue(serverSide.isClosed(), "RconClient#stopNonBlocking() must close its Socket");
                clientThread.join(400L);
                assertFalse(clientThread.isAlive(), "RconClient should exit promptly after stopNonBlocking()");
            } finally {
                rconClient.stopNonBlocking();
                if (clientThread != null) {
                    clientThread.join(1_000L);
                }
            }
        } finally {
            bukkitServerField.set(null, previousServer);
        }
    }
}
