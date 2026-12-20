package dev.leafcraft.goldleaf.audit;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipBaker;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Off-tick server-native archival service for {@code LCTK-ICD-1.0} ({@code .lctk}) kinematic
 * clip data ({@code goldleaf-ADR-057} {@code LCTK-03}, {@code LCTK-04}, {@code LCTK-06},
 * {@code LCTK-07}, {@code REQ-GL-STOR-012}).
 *
 * <p>Writes sealed {@code 64}-tick off-heap GOP slabs directly via {@link LctkClipWriter},
 * enforces {@code max-archive-gb}, {@code retention-days} / {@code pinned-retention-days}, and
 * {@code max-write-mbps} write pacing off-tick ({@code S-005}), supports verbatim zero-copy
 * {@code bake-on-pin} via {@link LctkClipBaker}, and reserves disjoint virtual entity IDs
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

    private static final long MILLIS_PER_DAY = 86_400_000L;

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
    private final Path archiveRoot;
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
        this(config, archiveRoot, (long) Objects.requireNonNull(config, "config").maxArchiveGb * 1024L * 1024L * 1024L);
    }

    /** Package-private constructor allowing deterministic small byte-cap tests. */
    GoldLeafClipArchiveService(
        final GoldLeafConfig.History.Clips config,
        final Path archiveRoot,
        final long maxArchiveBytesOverride
    ) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.archiveRoot = Objects.requireNonNull(archiveRoot, "archiveRoot").toAbsolutePath().normalize();
        if (maxArchiveBytesOverride < 1024L) {
            throw new IllegalArgumentException("maxArchiveBytes must be >= 1024");
        }
        this.maxArchiveBytes = maxArchiveBytesOverride;
        this.maxBytesPerSecond = (long) Math.max(1, config.maxWriteMbps) * 1024L * 1024L;
        Files.createDirectories(this.archiveRoot);
    }

    public static boolean isReservedVirtualReplayEntityId(final int entityId) {
        return entityId >= VIRTUAL_REPLAY_ENTITY_ID_MIN && entityId <= VIRTUAL_REPLAY_ENTITY_ID_MAX;
    }

    public Path archiveRoot() {
        return this.archiveRoot;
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

        final Path clipPath = clipPathFor(clipId);
        try (LctkClipWriter writer =
            LctkClipWriter.create(
                clipPath,
                clipId,
                originNodeId,
                leaseEpoch,
                startWallMs,
                fidelityMode,
                gopTicks,
                trackMask64,
                actors,
                worldLink,
                null
            )) {
            for (final ByteBuffer gop : alignedGops) {
                writer.appendGop(gop);
            }
            if (markers != null) {
                for (final LctkClipWriter.ChapterMarker marker : markers) {
                    writer.addChapterMarker(marker);
                }
            }
            writer.finish(endWallMs, fsync);
        }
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
        final Path clipPath = clipPathFor(clipId);
        if (!Files.isRegularFile(clipPath)) {
            throw new IllegalArgumentException("Unknown clipId: " + clipId);
        }
        if ((lcpSlabBytes != null && lcpSlabBytes.length > 0)
            || (lcauBlockBytes != null && lcauBlockBytes.length > 0)) {
            final Path bakedTemp = this.archiveRoot.resolve(clipId + ".baked.lctk");
            LctkClipBaker.bakeToFile(clipPath, bakedTemp, lcpSlabBytes, lcauBlockBytes, fsync);
            Files.move(
                bakedTemp,
                clipPath,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            );
        }
        final Path pinMarker = pinMarkerFor(clipId);
        if (!Files.exists(pinMarker)) {
            Files.writeString(pinMarker, "pinned\n");
        }
        return clipPath;
    }

    public boolean unpinClip(final UUID clipId) throws IOException {
        ensureOpen();
        return Files.deleteIfExists(pinMarkerFor(clipId));
    }

    public boolean isPinned(final UUID clipId) {
        return Files.exists(pinMarkerFor(clipId));
    }

    public boolean purgeClip(final UUID clipId) throws IOException {
        ensureOpen();
        Files.deleteIfExists(pinMarkerFor(clipId));
        return Files.deleteIfExists(clipPathFor(clipId));
    }

    public List<ClipSummary> listClips() throws IOException {
        ensureOpen();
        final List<ClipSummary> summaries = new ArrayList<>();
        try (Stream<Path> walk = Files.list(this.archiveRoot)) {
            final List<Path> files =
                walk.filter(p -> p.getFileName().toString().endsWith(".lctk"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (final Path file : files) {
                try (LctkClipReader reader = LctkClipReader.open(file)) {
                    final LctkClipReader.ClipHeader hdr = reader.header();
                    summaries.add(
                        new ClipSummary(
                            hdr.clipId(),
                            file,
                            isPinned(hdr.clipId()),
                            Files.size(file),
                            hdr.startWallMs(),
                            hdr.endWallMs(),
                            hdr.fidelityMode(),
                            hdr.worldMode(),
                            reader.gopCount(),
                            hdr.actorCount()
                        )
                    );
                } catch (final IllegalStateException ignoredCorrupt) {
                    // Corrupt clips are excluded from healthy listings; offline verify/heal handles them.
                }
            }
        }
        summaries.sort(Comparator.comparingLong(ClipSummary::endWallMs));
        return summaries;
    }

    /**
     * Unlinks expired clips in {@code O(1)} per clip and evicts oldest unpinned clips when total
     * archive size exceeds {@code max-archive-gb} ({@code LCTK-03}).
     */
    public RetentionSweepReport enforceRetentionAndCap(final long nowWallMs) throws IOException {
        ensureOpen();
        final long autoCutoff = nowWallMs - this.config.retentionDays * MILLIS_PER_DAY;
        final long pinnedCutoff = nowWallMs - this.config.pinnedRetentionDays * MILLIS_PER_DAY;

        int expired = 0;
        int evicted = 0;
        final List<ClipSummary> survivingUnpinned = new ArrayList<>();
        long totalBytes = 0L;

        for (final ClipSummary summary : listClips()) {
            final long cutoff = summary.pinned() ? pinnedCutoff : autoCutoff;
            if (summary.endWallMs() < cutoff) {
                purgeClip(summary.clipId());
                expired++;
                continue;
            }
            totalBytes += summary.sizeBytes();
            if (!summary.pinned()) {
                survivingUnpinned.add(summary);
            }
        }

        // Evict oldest unpinned clips until within maxArchiveBytes.
        for (final ClipSummary unpinned : survivingUnpinned) {
            if (totalBytes <= this.maxArchiveBytes) {
                break;
            }
            purgeClip(unpinned.clipId());
            totalBytes -= unpinned.sizeBytes();
            evicted++;
        }
        return new RetentionSweepReport(expired, evicted, Math.max(0L, totalBytes));
    }

    public Path clipPathFor(final UUID clipId) {
        return this.archiveRoot.resolve(Objects.requireNonNull(clipId, "clipId") + ".lctk");
    }

    private Path pinMarkerFor(final UUID clipId) {
        return this.archiveRoot.resolve(clipId + ".pin");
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
    }

    @Override
    public void close() {
        this.closed.set(true);
    }
}
