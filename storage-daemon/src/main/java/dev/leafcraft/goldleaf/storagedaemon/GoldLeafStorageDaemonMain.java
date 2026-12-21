package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.pitr.LcpArchiveFormat.EpochTier;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Always-on {@code :GoldLeaf:storage-daemon} runtime container and CLI entrypoint
 * ({@code JDK25-Serial-32m}, {@code goldleaf-ADR-043}, {@code goldleaf-ADR-054},
 * {@code goldleaf-ADR-055}, {@code S-002}, {@code S-004}).
 *
 * <p>Acquires {@link StorageDaemonLock} ({@code .goldleaf-storage.lock}), recovers
 * {@link SingleSegmentChunkWal} ({@code GWAL}), starts {@link DaemonPitrArchiver} and
 * {@link DaemonAuditArchiver} (linked automatically when {@code link-snapshots = true}), schedules
 * periodic WAL archival + tiered compaction + cursor-safe WAL segment reclamation, and binds
 * {@link DaemonHistoryRpcServer} on {@code .goldleaf-storage.sock}.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004
 */
public final class GoldLeafStorageDaemonMain implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafStorageDaemonMain.class);

    private final StorageDaemonConfig config;
    private final StorageDaemonLock lock;
    private final SingleSegmentChunkWal wal;
    private final RegionWalCompactor compactor;
    private final LanStorageReplicationService lanReplication;
    private final @Nullable DaemonPitrArchiver pitrArchiver;
    private final @Nullable DaemonAuditArchiver auditArchiver;
    private final DaemonClipGopStagingSink clipGopSink;
    private final @Nullable DaemonClipArchiver clipArchiver;
    private final DaemonHistoryRpcServer rpcServer;
    private final ScheduledExecutorService scheduler;
    private final Object cycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private GoldLeafStorageDaemonMain(
        final StorageDaemonConfig config,
        final StorageDaemonLock lock,
        final SingleSegmentChunkWal wal,
        final RegionWalCompactor compactor,
        final LanStorageReplicationService lanReplication,
        final @Nullable DaemonPitrArchiver pitrArchiver,
        final @Nullable DaemonAuditArchiver auditArchiver,
        final DaemonClipGopStagingSink clipGopSink,
        final @Nullable DaemonClipArchiver clipArchiver,
        final DaemonHistoryRpcServer rpcServer
    ) {
        this.config = config;
        this.lock = lock;
        this.wal = wal;
        this.compactor = compactor;
        this.lanReplication = lanReplication;
        this.pitrArchiver = pitrArchiver;
        this.auditArchiver = auditArchiver;
        this.clipGopSink = clipGopSink;
        this.clipArchiver = clipArchiver;
        this.rpcServer = rpcServer;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            final Thread t = new Thread(r, "GoldLeaf-StorageDaemon-Archiver");
            t.setDaemon(true);
            return t;
        });
    }

    /** Boots a fully wired storage daemon instance under {@code .goldleaf-storage.lock}. */
    @SuppressWarnings("java:S2095") // lan and rpc ownership transfers to GoldLeafStorageDaemonMain#close()
    public static GoldLeafStorageDaemonMain start(
        final StorageDaemonConfig config,
        final boolean bindUnixSocket
    ) throws IOException {
        return start(config, bindUnixSocket, false);
    }

    /**
     * Boots a fully wired storage daemon instance under {@code .goldleaf-storage.lock}, optionally
     * binding both the loopback Unix-domain IPC socket and the dedicated LAN UDP {@code storagePort}.
     */
    @SuppressWarnings("java:S2095") // lan and rpc ownership transfers to GoldLeafStorageDaemonMain#close()
    public static GoldLeafStorageDaemonMain start(
        final StorageDaemonConfig config,
        final boolean bindUnixSocket,
        final boolean bindUdpStoragePort
    ) throws IOException {
        Objects.requireNonNull(config, "config");
        final Path root = config.resolvedStorageRoot();
        StorageDaemonLock lock = null;
        SingleSegmentChunkWal wal = null;
        RegionWalCompactor compactor = null;
        LanStorageReplicationService lan = null;
        DaemonPitrArchiver pitr = null;
        DaemonAuditArchiver audit = null;
        DaemonClipGopStagingSink clipSink = null;
        DaemonClipArchiver clipArchiver = null;
        DaemonHistoryRpcServer rpc = null;
        try {
            lock = StorageDaemonLock.acquire(root);
            wal = SingleSegmentChunkWal.open(root, config.wal());
            compactor = new RegionWalCompactor(config, lock, wal);
            lan = new LanStorageReplicationService(config, wal, compactor);
            if (bindUdpStoragePort) {
                lan.startUdpListener();
            }
            if (config.snapshots().enabled()) {
                pitr = new DaemonPitrArchiver(config, lock, wal);
            }
            if (config.actions().enabled()) {
                audit = new DaemonAuditArchiver(config, lock, wal, pitr);
            }
            clipSink = new DaemonClipGopStagingSink(config, lock, wal);
            if (config.clips().enabled()) {
                clipArchiver = new DaemonClipArchiver(config, lock);
            }
            rpc = new DaemonHistoryRpcServer(config, wal, pitr, audit, compactor, lan, clipArchiver);
            if (bindUnixSocket) {
                rpc.startUnixSocketServer(config.resolvedIpcSocketPath());
            }
            final GoldLeafStorageDaemonMain instance =
                new GoldLeafStorageDaemonMain(
                    config, lock, wal, compactor, lan, pitr, audit, clipSink, clipArchiver, rpc);
            final long syncSec = Math.max(5L, config.wal().replicaSyncIntervalSec());
            instance.scheduler.scheduleAtFixedRate(
                instance::runBackgroundCycleSafe,
                syncSec,
                syncSec,
                TimeUnit.SECONDS
            );
            return instance;
        } catch (final Throwable ex) {
            closeQuietly(rpc, ex);
            closeQuietly(clipArchiver, ex);
            closeQuietly(clipSink, ex);
            closeQuietly(audit, ex);
            closeQuietly(pitr, ex);
            closeQuietly(lan, ex);
            closeQuietly(compactor, ex);
            closeQuietly(wal, ex);
            closeQuietly(lock, ex);
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            if (ex instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Storage daemon startup failed", ex);
        }
    }

    /**
     * Executes one serialized WAL flush, size/pressure compaction, heartbeat/heal pass, PITR +
     * Audit archive cycle, and cursor-safe WAL reclamation ({@code STORAGE-04..06}).
     */
    public void runArchiveAndReclaimCycleNow(final long nowMs) throws IOException {
        synchronized (this.cycleLock) {
            if (this.closed.get()) {
                throw new IllegalStateException("GoldLeafStorageDaemonMain is closed");
            }
            this.wal.flushIfDirty(nowMs);
            // SUB-05: ingest PITR (0x02), Audit (0x03), and Clip GOP (0x04) records BEFORE STORAGE-05 compaction/reclamation.
            if (this.pitrArchiver != null) {
                this.pitrArchiver.archivePendingFromWal(nowMs, EpochTier.HOT, 4_096);
            }
            if (this.auditArchiver != null) {
                this.auditArchiver.archivePendingFromWal(4_096);
            }
            this.clipGopSink.archivePendingFromWal(4_096);
            this.compactor.compactEligibleRegions();
            this.lanReplication.emitStorageHeartbeat(nowMs);
            this.lanReplication.evaluatePeerHealth(nowMs);
            this.lanReplication.healDegradedBlobs(nowMs);
            if (this.pitrArchiver != null) {
                final Set<Long> pinned = this.auditArchiver != null
                    ? this.auditArchiver.pinnedPitrEpochIds()
                    : Set.of();
                this.pitrArchiver.runTieredCompaction(nowMs, pinned);
            }
            final long safeReclaimSeq = computeMinConsumerCursor();
            if (safeReclaimSeq > 0L) {
                this.wal.reclaimSegmentsUpTo(safeReclaimSeq);
            }
        }
    }

    public StorageDaemonConfig config() {
        return this.config;
    }

    public SingleSegmentChunkWal wal() {
        return this.wal;
    }

    public RegionWalCompactor compactor() {
        return this.compactor;
    }

    public LanStorageReplicationService lanReplication() {
        return this.lanReplication;
    }

    public @Nullable DaemonPitrArchiver pitrArchiver() {
        return this.pitrArchiver;
    }

    public @Nullable DaemonAuditArchiver auditArchiver() {
        return this.auditArchiver;
    }

    public DaemonClipGopStagingSink clipGopSink() {
        return this.clipGopSink;
    }

    public @Nullable DaemonClipArchiver clipArchiver() {
        return this.clipArchiver;
    }

    public DaemonHistoryRpcServer rpcServer() {
        return this.rpcServer;
    }

    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.scheduler.shutdown();
        try {
            this.scheduler.awaitTermination(5L, TimeUnit.SECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        IOException firstError = null;
        synchronized (this.cycleLock) {
            firstError = closeCapturing(this.rpcServer, firstError);
            firstError = closeCapturing(this.clipArchiver, firstError);
            firstError = closeCapturing(this.clipGopSink, firstError);
            firstError = closeCapturing(this.auditArchiver, firstError);
            firstError = closeCapturing(this.pitrArchiver, firstError);
            firstError = closeCapturing(this.lanReplication, firstError);
            firstError = closeCapturing(this.compactor, firstError);
            firstError = closeCapturing(this.wal, firstError);
            firstError = closeCapturing(this.lock, firstError);
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    public static void main(final String[] args) throws Exception {
        Path configPath = Path.of("storage-daemon.toml");
        for (int i = 0; i < args.length; i++) {
            if ("--config".equals(args[i]) && i + 1 < args.length) {
                configPath = Path.of(args[++i]);
            }
        }
        final StorageDaemonConfig cfg = StorageDaemonConfig.load(configPath);
        final GoldLeafStorageDaemonMain daemon = start(cfg, true, true);
        LOGGER.info(
            "[GoldLeaf-StorageDaemon] Started node={} root={} ipc={} udpPort={} snapshots={} actions={}",
            cfg.daemon().nodeId(),
            cfg.resolvedStorageRoot(),
            cfg.resolvedIpcSocketPath(),
            daemon.lanReplication().boundStoragePort(),
            cfg.snapshots().enabled(),
            cfg.actions().enabled()
        );
        final Object keepAlive = new Object();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                daemon.close();
            } catch (final IOException ex) {
                LOGGER.warn("[GoldLeaf-StorageDaemon S-002] Shutdown error", ex);
            }
            synchronized (keepAlive) {
                keepAlive.notifyAll();
            }
        }, "GoldLeaf-StorageDaemon-Shutdown"));
        synchronized (keepAlive) {
            keepAlive.wait();
        }
    }

    private long computeMinConsumerCursor() {
        long minCursor = Math.min(this.wal.lastWalSeq(), this.compactor.safeCompactedWalSeq());
        if (this.pitrArchiver != null) {
            minCursor = Math.min(minCursor, this.pitrArchiver.lastArchivedWalSeq());
        }
        if (this.auditArchiver != null) {
            minCursor = Math.min(minCursor, this.auditArchiver.lastArchivedWalSeq());
        }
        minCursor = Math.min(minCursor, this.clipGopSink.lastArchivedWalSeq());
        return minCursor;
    }

    private void runBackgroundCycleSafe() {
        if (this.closed.get()) {
            return;
        }
        try {
            runArchiveAndReclaimCycleNow(System.currentTimeMillis());
        } catch (final Throwable ex) {
            LOGGER.warn("[GoldLeaf-StorageDaemon S-004] Background archive cycle failed", ex);
        }
    }

    private static void closeQuietly(final @Nullable AutoCloseable c, final Throwable primary) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (final Throwable suppressed) {
            primary.addSuppressed(suppressed);
        }
    }

    private static @Nullable IOException closeCapturing(
        final @Nullable AutoCloseable c,
        final @Nullable IOException prev
    ) {
        if (c == null) {
            return prev;
        }
        try {
            c.close();
            return prev;
        } catch (final Exception ex) {
            final IOException io = ex instanceof IOException e ? e : new IOException(ex);
            if (prev != null) {
                prev.addSuppressed(io);
                return prev;
            }
            return io;
        }
    }
}
