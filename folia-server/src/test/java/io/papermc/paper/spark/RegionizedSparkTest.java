package io.papermc.paper.spark;

import ca.spottedleaf.common.time.TickData;
import ca.spottedleaf.common.time.TickTime;
import io.papermc.paper.SparksFly;
import io.papermc.paper.datapack.Datapack;
import io.papermc.paper.datapack.DatapackManager;
import io.papermc.paper.datapack.DatapackSource;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import me.lucko.spark.api.statistic.misc.DoubleAverageInfo;
import me.lucko.spark.paper.api.PaperClassLookup;
import me.lucko.spark.paper.api.PaperScheduler;
import me.lucko.spark.paper.common.platform.world.WorldInfoProvider;
import me.lucko.spark.paper.proto.SparkSamplerProtos;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gate 1 unit verification for Folia's built-in region-aware Spark profiler
 * ({@code goldleaf-ADR-011}, {@code goldleaf-ADR-001}, {@code REQ-RTP-S-004}, {@code REQ-RTP-S-005}).
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
class RegionizedSparkTest {

    @Test
    @DisplayName("RegionThreadDumper dynamically dumps alive region scheduler threads and matches region prefix")
    void regionThreadDumperMatchesAndDumpsAliveRegionThreads() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread regionThread = new Thread(() -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }, RegionThreadDumper.REGION_THREAD_PREFIX + "0");
        regionThread.start();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            final RegionThreadDumper dumper = new RegionThreadDumper(() -> new Thread[] {regionThread, null});

            assertTrue(dumper.isThreadIncluded(regionThread.threadId(), regionThread.getName()));
            assertTrue(dumper.isThreadIncluded(999999L, RegionThreadDumper.REGION_THREAD_PREFIX + "7"));
            assertFalse(dumper.isThreadIncluded(999998L, "Netty Epoll Server IO #0"));

            final ThreadInfo[] infos = dumper.dumpThreads(ManagementFactory.getThreadMXBean());
            assertEquals(1, infos.length);
            assertEquals(regionThread.threadId(), infos[0].getThreadId());

            final SparkSamplerProtos.SamplerMetadata.ThreadDumper meta = dumper.getMetadata();
            assertEquals(SparkSamplerProtos.SamplerMetadata.ThreadDumper.Type.REGEX, meta.getType());
            assertEquals(1, meta.getPatternsCount());
        } finally {
            release.countDown();
            regionThread.join(5000L);
        }
    }

    @Test
    @DisplayName("RegionTickStatistics reports worst-case (min) TPS and worst-case (max mean) MSPT across active regions")
    void regionTickStatisticsReportsWorstCaseAcrossRegions() {
        final TickData healthyData = new TickData(TimeUnit.SECONDS.toNanos(15));
        final TickData hotspotData = new TickData(TimeUnit.SECONDS.toNanos(15));
        final long interval = TickRegionScheduler.TIME_BETWEEN_TICKS; // 50ms
        long healthyT = 1_000_000_000L;
        long hotspotT = 1_000_000_000L;
        for (int i = 0; i < 20; i++) {
            healthyData.addDataFrom(new TickTime(healthyT - interval, healthyT, healthyT, 0L, healthyT + 5_000_000L, 0L, 0L, 0L, false));
            healthyT += interval;
            // Hotspot region taking 80ms per tick (~12.5 TPS, 80ms MSPT)
            hotspotData.addDataFrom(new TickTime(hotspotT - 80_000_000L, hotspotT, hotspotT, 0L, hotspotT + 80_000_000L, 0L, 0L, 0L, false));
            hotspotT += 80_000_000L;
        }
        final TickData.TickReportData healthyReport = healthyData.generateTickReport(null, healthyT, interval);
        final TickData.TickReportData hotspotReport = hotspotData.generateTickReport(null, hotspotT, interval);
        assertNotNull(healthyReport);
        assertNotNull(hotspotReport);

        final TickRegionScheduler.RegionScheduleHandle healthyHandle = mock(TickRegionScheduler.RegionScheduleHandle.class);
        final TickRegionScheduler.RegionScheduleHandle hotspotHandle = mock(TickRegionScheduler.RegionScheduleHandle.class);
        when(healthyHandle.getTickReport5s(anyLong())).thenReturn(healthyReport);
        when(healthyHandle.getTickReport15s(anyLong())).thenReturn(healthyReport);
        when(healthyHandle.getTickReport1m(anyLong())).thenReturn(healthyReport);
        when(healthyHandle.getTickReport5m(anyLong())).thenReturn(healthyReport);
        when(healthyHandle.getTickReport15m(anyLong())).thenReturn(healthyReport);
        when(hotspotHandle.getTickReport5s(anyLong())).thenReturn(hotspotReport);
        when(hotspotHandle.getTickReport15s(anyLong())).thenReturn(hotspotReport);
        when(hotspotHandle.getTickReport1m(anyLong())).thenReturn(hotspotReport);
        when(hotspotHandle.getTickReport5m(anyLong())).thenReturn(hotspotReport);
        when(hotspotHandle.getTickReport15m(anyLong())).thenReturn(hotspotReport);

        final RegionTickStatistics stats = new RegionTickStatistics(() -> List.of(healthyHandle, hotspotHandle));
        assertEquals(20, stats.gameTargetTps());
        assertTrue(stats.isDurationSupported());
        assertTrue(stats.tps5Sec() < 15.0d, "Worst-case TPS should reflect hotspot region, got " + stats.tps5Sec());
        assertTrue(stats.tps10Sec() < 15.0d);
        assertTrue(stats.tps1Min() < 15.0d);

        final DoubleAverageInfo mspt10s = stats.duration10Sec();
        assertTrue(mspt10s.mean() >= 75.0d && mspt10s.mean() <= 85.0d, "Expected ~80ms hotspot MSPT, got " + mspt10s.mean());
        assertTrue(mspt10s.percentile95th() >= 75.0d);
        assertTrue(mspt10s.max() >= mspt10s.mean());

        // Empty handles gracefully return 20.0 TPS and 0.0 MSPT
        final RegionTickStatistics empty = new RegionTickStatistics(List::of);
        assertEquals(20.0d, empty.tps5Sec(), 0.001d);
        assertEquals(0.0d, empty.duration10Sec().mean(), 0.001d);
    }

    @Test
    @DisplayName("RegionWorldInfoProvider is lock-free (mustCallSync=false), omits off-region chunks, and avoids datapack disk refresh (S-005)")
    void regionWorldInfoProviderObeysRegionAndIoSafety() {
        final Server server = mock(Server.class);
        final DatapackManager dpManager = mock(DatapackManager.class);
        final Datapack pack = mock(Datapack.class);
        when(pack.getTitle()).thenReturn(Component.text("vanilla"));
        when(pack.getDescription()).thenReturn(Component.text("Default data"));
        when(pack.getSource()).thenReturn(DatapackSource.BUILT_IN);
        when(dpManager.getPacks()).thenReturn(List.of(pack));
        when(server.getDatapackManager()).thenReturn(dpManager);
        when(server.getWorlds()).thenReturn(List.of());
        when(server.getOnlinePlayers()).thenReturn(List.of());

        final RegionWorldInfoProvider provider = new RegionWorldInfoProvider(server);
        assertFalse(provider.mustCallSync(), "RegionWorldInfoProvider must be lock-free off-tick safe (S-005)");
        assertTrue(provider.pollChunks().getWorlds().isEmpty(), "pollChunks() must omit off-region chunk iteration (F-001)");

        final WorldInfoProvider.CountsResult counts = provider.pollCounts();
        assertEquals(0, counts.players());
        assertEquals(0, counts.entities());
        assertEquals(0, counts.chunks());

        final Collection<WorldInfoProvider.DataPackInfo> packs = provider.pollDataPacks();
        assertEquals(1, packs.size());
        verify(dpManager, never()).refreshPacks();
    }

    @Test
    @DisplayName("RegionizedSparkPlugin wires region providers cleanly and dispatches coherent global ticks")
    void regionizedSparkPluginLifecycleAndTickDispatch(@TempDir final Path tempDir) {
        final Server server = mock(Server.class);
        final PluginManager pm = mock(PluginManager.class);
        final ConsoleCommandSender console = mock(ConsoleCommandSender.class);
        when(server.getPluginsFolder()).thenReturn(new File(tempDir.toFile(), "plugins"));
        when(server.getPluginManager()).thenReturn(pm);
        when(pm.getPlugins()).thenReturn(new Plugin[0]);
        when(server.getOnlinePlayers()).thenReturn(List.of());
        when(server.getConsoleSender()).thenReturn(console);

        final PaperScheduler scheduler = new PaperScheduler() {
            @Override
            public void executeAsync(final Runnable runnable) {
                runnable.run();
            }

            @Override
            public void executeSync(final Runnable runnable) {
                runnable.run();
            }
        };
        final PaperClassLookup lookup = Class::forName;
        final RegionThreadDumper dumper = new RegionThreadDumper(() -> new Thread[0]);
        final RegionTickStatistics stats = new RegionTickStatistics(List::of);
        final RegionWorldInfoProvider worldInfo = new RegionWorldInfoProvider(server);

        final RegionizedSparkPlugin plugin = new RegionizedSparkPlugin(
            server,
            Logger.getLogger("spark-test"),
            scheduler,
            lookup,
            dumper,
            stats,
            worldInfo
        );

        assertEquals("spark", plugin.getCommandName());
        assertTrue(plugin.getDefaultThreadDumper() == dumper);
        assertTrue(plugin.createWorldInfoProvider() == worldInfo);
        assertFalse(plugin.getPermissions().isEmpty());

        final AtomicInteger tickCount = new AtomicInteger();
        final AtomicReference<Double> lastDuration = new AtomicReference<>();
        plugin.createTickHook().start();
        plugin.createTickHook().addCallback(t -> tickCount.incrementAndGet());
        plugin.createTickReporter().start();
        plugin.createTickReporter().addCallback(lastDuration::set);

        plugin.onServerTickStart();
        plugin.onServerTickEnd(12.5d);
        assertEquals(1, tickCount.get());
        assertEquals(12.5d, lastDuration.get(), 0.0001d);

        plugin.createTickHook().close();
        plugin.createTickReporter().close();
        plugin.onServerTickStart();
        plugin.onServerTickEnd(99.0d);
        assertEquals(1, tickCount.get(), "Closed tick hook must ignore ticks");
        assertEquals(12.5d, lastDuration.get(), 0.0001d, "Closed tick reporter must ignore ticks");

        // SparksFly.isPluginPreferred() must honor paper.preferSparkPlugin property (false by default)
        assertFalse(SparksFly.isPluginPreferred());
    }
}
