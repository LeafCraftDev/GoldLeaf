package dev.leafcraft.goldleaf.audit;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkArchiveEngine;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Off-tick server-native archival service for {@code LCTK-ICD-1.0} ({@code .lctk}) kinematic
 * clip data backed by pure-Java 17 {@link LctkArchiveEngine} ({@code goldleaf-ADR-057}
 * {@code LCTK-03..07}, {@code REQ-GL-STOR-012}).
 *
 * <p>Writes sealed {@code 64}-tick off-heap GOP slabs directly via {@link LctkArchiveEngine},
 * enforces {@code max-archive-gb}, {@code retention-days} / {@code pinned-retention-days}, and
 * {@code max-write-mbps} write pacing off-tick ({@code S-005}), supports verbatim zero-copy
 * {@code bake-on-pin}, and reserves disjoint virtual entity IDs
 * {@code [0x7000_0000, 0x7FFF_FFFE]} for external replay plugins while excluding all in-game
 * replay playback from server core ({@code LCTK-07}).</p>
 *
 * @governedBy goldleaf-ADR-057
 * @governedBy goldleaf-ADR-056
 * @governedBy ADR-115
 * @trace REQ-GL-STOR-012
 * @trace S-001
 * @trace S-002
 * @trace S-004
 * @trace S-005
 */
public final class GoldLeafClipArchiveService implements AutoCloseable {

    /** Inclusive lower bound of disjoint virtual entity IDs reserved for external replay plugins ({@code LCTK-07}, {@code S-001}). */
    public static final int VIRTUAL_REPLAY_ENTITY_ID_MIN = 0x7000_0000;

    /** Inclusive upper bound of disjoint virtual entity IDs reserved for external replay plugins ({@code LCTK-07}, {@code S-001}). */
    public static final int VIRTUAL_REPLAY_ENTITY_ID_MAX = 0x7FFF_FFFE;

    private static volatile @Nullable GoldLeafClipArchiveService globalInstance;

    /** Read-only summary of an archived {@code .lctk} clip on disk. */
    public record ClipSummary(
        UUID clipId,
        Path path,
        boolean pinned,
        long sizeBytes,
        long startWallMs,
        long endWallMs,
        LctkFormat.FidelityMode fidelityMode,
        LctkFormat.WorldMode worldMode,
        int gopCount,
        int actorCount
    ) {
    }

    /** Result of a retention and disk-cap enforcement sweep. */
    public record RetentionSweepReport(
        int expiredDeleted,
        int capEvicted,
        long remainingBytes
    ) {
    }

    private final GoldLeafConfig.History.Clips config;
    private final LctkArchiveEngine engine;
    private final long maxArchiveBytes;
    private final long maxBytesPerSecond;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong totalBytesWritten = new AtomicLong();
    private final Object rateLock = new Object();
    private long rateWindowStartMs = System.currentTimeMillis();
    private long rateWindowBytes = 0L;

    public GoldLeafClipArchiveService(
        final GoldLeafConfig.History.Clips config,
        final Path archiveRoot
    ) throws IOException {
        this(
            config,
            archiveRoot,
            (long) Objects.requireNonNull(config, "config").maxArchiveGb * 1024L * 1024L * 1024L
        );
    }

    /** Package-private constructor allowing deterministic small byte-cap tests. */
    GoldLeafClipArchiveService(
        final GoldLeafConfig.History.Clips config,
        final Path archiveRoot,
        final long maxArchiveBytesOverride
    ) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        if (maxArchiveBytesOverride < 1024L) {
            throw new IllegalArgumentException("maxArchiveBytes must be >= 1024");
        }
        this.engine = new LctkArchiveEngine(Objects.requireNonNull(archiveRoot, "archiveRoot"));
        this.maxArchiveBytes = maxArchiveBytesOverride;
        this.maxBytesPerSecond = (long) Math.max(1, config.maxWriteMbps) * 1024L * 1024L;
    }

    /** Returns the globally registered standalone clip archive service, or {@code null} when disabled. */
    public static @Nullable GoldLeafClipArchiveService global() {
        return globalInstance;
    }

    /** Registers or replaces the global clip archive service, closing any previous instance ({@code S-002}). */
    public static synchronized void registerGlobal(final @Nullable GoldLeafClipArchiveService service) {
        final GoldLeafClipArchiveService previous = globalInstance;
        globalInstance = service;
        if (previous != null && previous != service) {
            previous.close();
        }
    }

    /** Configures the global clip archive service from {@code config} during server bootstrap. */
    public static synchronized @Nullable GoldLeafClipArchiveService configureGlobal(
        final @Nullable GoldLeafConfig config,
        final Path baseDir,
        final boolean daemonEnabled
    ) throws IOException {
        final GoldLeafConfig.History.Clips clipsCfg =
            config != null && config.history != null && config.history.clips != null
                ? config.history.clips
                : new GoldLeafConfig.History.Clips();
        if (!clipsCfg.enabled || daemonEnabled) {
            registerGlobal(null);
            return null;
        }
        final Path archiveRoot = baseDir.resolve("goldleaf-history").resolve("clips");
        final GoldLeafClipArchiveService fresh = new GoldLeafClipArchiveService(clipsCfg, archiveRoot);
        registerGlobal(fresh);
        return fresh;
    }

    public static boolean isReservedVirtualReplayEntityId(final int entityId) {
        return entityId >= VIRTUAL_REPLAY_ENTITY_ID_MIN && entityId <= VIRTUAL_REPLAY_ENTITY_ID_MAX;
    }

    public boolean isEnabled() {
        return this.config.enabled && !this.closed.get();
    }

    public GoldLeafConfig.History.Clips config() {
        return this.config;
    }

    public Path archiveRoot() {
        return this.engine.archiveRoot();
    }

    public long totalBytesWritten() {
        return this.totalBytesWritten.get();
    }

    /**
     * Writes a triggered clip directly from pre-encoded {@code 256 B}-aligned off-heap
     * {@code "LCGP"} GOP buffers into {@code <archiveRoot>/<clipId>.lctk} off-tick
     * ({@code LCTK-03}, {@code S-005}).
     */
    public Path archiveClipOffTick(
        final UUID clipId,
        final int originNodeId,
        final long leaseEpoch,
        final long startWallMs,
        final long endWallMs,
        final LctkFormat.FidelityMode fidelityMode,
        final int gopTicks,
        final long trackMask64,
        final List<LctkClipWriter.ActorManifestEntry> actors,
        final LctkClipWriter.WorldLinkDescriptor worldLink,
        final List<ByteBuffer> alignedGops,
        final List<LctkClipWriter.ChapterMarker> markers,
        final boolean fsync
    ) throws IOException {
        ensureOpen();
        if (!this.config.enabled) {
            throw new IllegalStateException("history.clips.enabled is false");
        }
        Objects.requireNonNull(clipId, "clipId");
        Objects.requireNonNull(alignedGops, "alignedGops");

        long estimatedBytes = LctkFormat.FILE_HEADER_TOTAL_BYTES * 4L;
        for (final ByteBuffer gop : alignedGops) {
            estimatedBytes += gop.capacity();
        }
        if (!tryConsumeWriteBudget(estimatedBytes, System.currentTimeMillis())) {
            throw new IllegalStateException("Clip archive write-rate ceiling (max-write-mbps) exceeded (LCTK-03)");
        }

        final Path clipPath =
            this.engine.writeClip(
                clipId,
                originNodeId,
                leaseEpoch,
                startWallMs,
                endWallMs,
                fidelityMode,
                gopTicks,
                trackMask64,
                actors,
                worldLink,
                alignedGops,
                markers,
                fsync
            );
        this.totalBytesWritten.addAndGet(Files.size(clipPath));
        return clipPath;
    }

    /**
     * Pins {@code clipId} and optionally runs verbatim zero-copy {@code bake-on-pin}
     * ({@code LCTK-04}) when {@code lcpSlabBytes} or {@code lcauBlockBytes} are supplied.
     */
    public Path pinClip(
        final UUID clipId,
        final byte @Nullable [] lcpSlabBytes,
        final byte @Nullable [] lcauBlockBytes,
        final boolean fsync
    ) throws IOException {
        ensureOpen();
        return this.engine.pinAndBake(clipId, lcpSlabBytes, lcauBlockBytes, fsync);
    }

    public boolean unpinClip(final UUID clipId) throws IOException {
        ensureOpen();
        return this.engine.unpin(clipId);
    }

    public boolean isPinned(final UUID clipId) {
        return this.engine.isPinned(clipId);
    }

    public boolean purgeClip(final UUID clipId) throws IOException {
        ensureOpen();
        return this.engine.purge(clipId);
    }

    /** Opens a read-only {@link LctkClipReader} for {@code clipId} off-tick. */
    public LctkClipReader openClipReader(final UUID clipId) throws IOException {
        ensureOpen();
        return this.engine.openClip(clipId);
    }

    /** Returns the metadata summary for {@code clipId}, or {@code null} if not found. */
    public @Nullable ClipSummary summaryFor(final UUID clipId) throws IOException {
        ensureOpen();
        final Path clipPath = clipPathFor(clipId);
        if (!Files.isRegularFile(clipPath)) {
            return null;
        }
        try (LctkClipReader reader = LctkClipReader.open(clipPath)) {
            final LctkClipReader.ClipHeader hdr = reader.header();
            return new ClipSummary(
                hdr.clipId(),
                clipPath,
                isPinned(hdr.clipId()),
                Files.size(clipPath),
                hdr.startWallMs(),
                hdr.endWallMs(),
                hdr.fidelityMode(),
                hdr.worldMode(),
                reader.gopCount(),
                hdr.actorCount()
            );
        }
    }

    public List<ClipSummary> listClips() throws IOException {
        ensureOpen();
        final List<LctkArchiveEngine.ClipMetadata> raw = this.engine.listClips();
        final List<ClipSummary> out = new ArrayList<>(raw.size());
        for (final LctkArchiveEngine.ClipMetadata m : raw) {
            out.add(
                new ClipSummary(
                    m.clipId(),
                    m.path(),
                    m.pinned(),
                    m.sizeBytes(),
                    m.startWallMs(),
                    m.endWallMs(),
                    m.fidelityMode(),
                    m.worldMode(),
                    m.gopCount(),
                    m.actorCount()
                )
            );
        }
        return out;
    }

    /**
     * Unlinks expired clips in {@code O(1)} per clip and evicts oldest unpinned clips when total
     * archive size exceeds {@code max-archive-gb} ({@code LCTK-03}).
     */
    public RetentionSweepReport enforceRetentionAndCap(final long nowWallMs) throws IOException {
        ensureOpen();
        final LctkArchiveEngine.RetentionReport rep =
            this.engine.enforceRetentionAndCap(
                nowWallMs,
                this.config.retentionDays,
                this.config.pinnedRetentionDays,
                this.maxArchiveBytes
            );
        return new RetentionSweepReport(rep.expiredDeleted(), rep.capEvicted(), rep.remainingBytes());
    }

    public Path clipPathFor(final UUID clipId) {
        return this.engine.clipPathFor(clipId);
    }

    private boolean tryConsumeWriteBudget(final long bytes, final long nowMs) {
        synchronized (this.rateLock) {
            if (nowMs - this.rateWindowStartMs >= 1_000L) {
                this.rateWindowStartMs = nowMs;
                this.rateWindowBytes = 0L;
            }
            if (this.rateWindowBytes + bytes > this.maxBytesPerSecond) {
                return false;
            }
            this.rateWindowBytes += bytes;
            return true;
        }
    }

    private void ensureOpen() {
        if (this.closed.get()) {
            throw new IllegalStateException("GoldLeafClipArchiveService is closed");
        }
        if (TickThread.isTickThread()) {
            throw new IllegalStateException(
                "GoldLeafClipArchiveService blocking disk I/O must run off-tick (goldleaf-ADR-057, S-005)"
            );
        }
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.engine.close();
        }
    }
}
