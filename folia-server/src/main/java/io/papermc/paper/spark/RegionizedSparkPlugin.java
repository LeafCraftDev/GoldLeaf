package io.papermc.paper.spark;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import me.lucko.spark.api.Spark;
import me.lucko.spark.paper.PaperClassSourceLookup;
import me.lucko.spark.paper.PaperCommandSender;
import me.lucko.spark.paper.PaperPlatformInfo;
import me.lucko.spark.paper.PaperPlayerPingProvider;
import me.lucko.spark.paper.PaperServerConfigProvider;
import me.lucko.spark.paper.api.PaperClassLookup;
import me.lucko.spark.paper.api.PaperScheduler;
import me.lucko.spark.paper.api.PaperSparkModule;
import me.lucko.spark.paper.common.SparkPlatform;
import me.lucko.spark.paper.common.SparkPlugin;
import me.lucko.spark.paper.common.metric.Metrics;
import me.lucko.spark.paper.common.monitor.ping.PlayerPingProvider;
import me.lucko.spark.paper.common.monitor.tick.TickStatistics;
import me.lucko.spark.paper.common.platform.PlatformInfo;
import me.lucko.spark.paper.common.platform.serverconfig.ServerConfigProvider;
import me.lucko.spark.paper.common.platform.world.WorldInfoProvider;
import me.lucko.spark.paper.common.sampler.ThreadDumper;
import me.lucko.spark.paper.common.sampler.source.ClassSourceLookup;
import me.lucko.spark.paper.common.sampler.source.SourceMetadata;
import me.lucko.spark.paper.common.tick.AbstractTickHook;
import me.lucko.spark.paper.common.tick.AbstractTickReporter;
import me.lucko.spark.paper.common.tick.TickHook;
import me.lucko.spark.paper.common.tick.TickReporter;
import me.lucko.spark.paper.common.util.classfinder.ClassFinder;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

/**
 * Built-in region-aware {@link PaperSparkModule} implementation for Folia servers.
 *
 * <p>Implements {@link SparkPlugin} directly (initializing all region-aware providers before
 * constructing {@link SparkPlatform}) and wires {@link RegionThreadDumper},
 * {@link RegionTickStatistics}, and {@link RegionWorldInfoProvider}. Layer 1 upstream-candidate
 * class with zero {@code dev.leafcraft.goldleaf} imports.</p>
 *
 * @governedBy goldleaf-ADR-011
 * @governedBy goldleaf-ADR-001
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class RegionizedSparkPlugin implements PaperSparkModule, SparkPlugin {

    private static final String BUNDLED_SPARK_VERSION = "1.10.191";

    private final Server server;
    private final Logger logger;
    private final PaperScheduler scheduler;
    private final PaperClassLookup classLookup;
    private final GlobalTickHook tickHook;
    private final GlobalTickReporter tickReporter;
    private final ThreadDumper regionThreadDumper;
    private final TickStatistics tickStatistics;
    private final WorldInfoProvider worldInfoProvider;
    private final SparkPlatform platform;

    public RegionizedSparkPlugin(
        final Server server,
        final Logger logger,
        final PaperScheduler scheduler,
        final PaperClassLookup classLookup
    ) {
        this(
            server,
            logger,
            scheduler,
            classLookup,
            new RegionThreadDumper(),
            new RegionTickStatistics(server),
            new RegionWorldInfoProvider(server)
        );
    }

    public RegionizedSparkPlugin(
        final Server server,
        final Logger logger,
        final PaperScheduler scheduler,
        final PaperClassLookup classLookup,
        final ThreadDumper regionThreadDumper,
        final TickStatistics tickStatistics,
        final WorldInfoProvider worldInfoProvider
    ) {
        this.server = Objects.requireNonNull(server, "server");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.classLookup = Objects.requireNonNull(classLookup, "classLookup");
        this.tickHook = new GlobalTickHook();
        this.tickReporter = new GlobalTickReporter();
        this.regionThreadDumper = Objects.requireNonNull(regionThreadDumper, "regionThreadDumper");
        this.tickStatistics = Objects.requireNonNull(tickStatistics, "tickStatistics");
        this.worldInfoProvider = Objects.requireNonNull(worldInfoProvider, "worldInfoProvider");
        this.platform = new SparkPlatform(this);
    }

    @Override
    public void enable() {
        this.platform.enable();
    }

    @Override
    public void disable() {
        this.platform.disable();
    }

    @Override
    public void executeCommand(final CommandSender sender, final String[] args) {
        this.platform.executeCommand(new PaperCommandSender(sender), args);
    }

    @Override
    public List<String> tabComplete(final CommandSender sender, final String[] args) {
        return this.platform.tabCompleteCommand(new PaperCommandSender(sender), args);
    }

    @Override
    public boolean hasPermission(final CommandSender sender) {
        return this.platform.hasPermissionForAnyCommand(new PaperCommandSender(sender));
    }

    @Override
    public Collection<String> getPermissions() {
        return this.platform.getCommandManager().getAllSparkPermissions();
    }

    @Override
    public void onServerTickStart() {
        this.tickHook.dispatchTick();
    }

    @Override
    public void onServerTickEnd(final double durationMs) {
        this.tickReporter.dispatchTick(durationMs);
    }

    @Override
    public String getVersion() {
        return BUNDLED_SPARK_VERSION;
    }

    @Override
    public Path getPluginDirectory() {
        return this.server.getPluginsFolder().toPath().resolve("spark");
    }

    @Override
    public String getCommandName() {
        return "spark";
    }

    @Override
    public Stream<PaperCommandSender> getCommandSenders() {
        return Stream.concat(
            this.server.getOnlinePlayers().stream(),
            Stream.of(this.server.getConsoleSender())
        ).map(PaperCommandSender::new);
    }

    @Override
    public void executeAsync(final Runnable task) {
        this.scheduler.executeAsync(task);
    }

    @Override
    public void executeSync(final Runnable task) {
        this.scheduler.executeSync(task);
    }

    @Override
    public void log(final Level level, final String msg) {
        this.logger.log(level, msg);
    }

    @Override
    public void log(final Level level, final String msg, final Throwable throwable) {
        this.logger.log(level, msg, throwable);
    }

    @Override
    public ThreadDumper getDefaultThreadDumper() {
        return this.regionThreadDumper;
    }

    @Override
    public TickHook createTickHook() {
        return this.tickHook;
    }

    @Override
    public TickReporter createTickReporter() {
        return this.tickReporter;
    }

    @Override
    public TickStatistics createTickStatistics(final Metrics metrics) {
        return this.tickStatistics;
    }

    @Override
    public ClassSourceLookup createClassSourceLookup() {
        return new PaperClassSourceLookup();
    }

    @Override
    public ClassFinder createClassFinder() {
        return className -> {
            try {
                return this.classLookup.lookup(className);
            } catch (ClassNotFoundException _) {
                return null;
            } catch (final Exception ex) {
                this.logger.log(Level.WARNING, "Spark class lookup failed for " + className, ex);
                return null;
            }
        };
    }

    @Override
    public Collection<SourceMetadata> getKnownSources() {
        return SourceMetadata.gather(
            Arrays.asList(this.server.getPluginManager().getPlugins()),
            Plugin::getName,
            plugin -> plugin.getPluginMeta().getVersion(),
            plugin -> String.join(", ", plugin.getPluginMeta().getAuthors()),
            plugin -> plugin.getPluginMeta().getDescription()
        );
    }

    @Override
    public PlayerPingProvider createPlayerPingProvider() {
        return new PaperPlayerPingProvider(this.server);
    }

    @Override
    public ServerConfigProvider createServerConfigProvider() {
        return new PaperServerConfigProvider();
    }

    @Override
    public WorldInfoProvider createWorldInfoProvider() {
        return this.worldInfoProvider;
    }

    @Override
    public PlatformInfo getPlatformInfo() {
        return PaperPlatformInfo.INSTANCE;
    }

    @Override
    public void registerApi(final Spark api) {
        // Bundled Paper Spark module registers API through SparkPlatform lifecycle
    }

    /**
     * Thread-safe 20 Hz tick hook driven by {@link io.papermc.paper.threadedregions.RegionizedServer}'s
     * serialized global tick.
     */
    static final class GlobalTickHook extends AbstractTickHook {
        private volatile boolean open;

        @Override
        public void start() {
            this.open = true;
        }

        @Override
        public void close() {
            this.open = false;
        }

        void dispatchTick() {
            if (this.open) {
                this.onTick();
            }
        }
    }

    /**
     * Thread-safe 20 Hz tick duration reporter driven by
     * {@link io.papermc.paper.threadedregions.RegionizedServer}'s serialized global tick.
     */
    static final class GlobalTickReporter extends AbstractTickReporter {
        private volatile boolean open;

        @Override
        public void start() {
            this.open = true;
        }

        @Override
        public void close() {
            this.open = false;
        }

        void dispatchTick(final double durationMs) {
            if (this.open) {
                this.onTick(durationMs);
            }
        }
    }
}
