package dev.leafcraft.goldleaf.storagedaemon;

import io.github.dailystruggle.anvil.kinematics.lctk.LctkArchiveEngine;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipReader;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkClipWriter;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkFormat;
import io.github.dailystruggle.anvil.kinematics.lctk.LctkOffHeapGopView;
import io.github.dailystruggle.anvil.substrate.LeafSubstrateFormat;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Clustered {@code S_storage} {@code .lctk} clip assembler consuming {@code GWAL} {@code 0x04}
 * fragments staged by {@link DaemonClipGopStagingSink} under {@link StorageDaemonLock}
 * ({@code goldleaf-ADR-057} {@code LCTK-05}, {@code goldleaf-ADR-058} {@code SUB-05}).
 *
 * <p>Stitches multi-shard {@code "LCGP"} GOP fragments ordered by {@code gopIndex} into atomic
 * {@code 256 B}-aligned {@code LCTK-ICD-1.0} archives under
 * {@code <storage-root>/<history.clips.archive-root>/<clipId>.lctk}, verifying every fragment's
 * {@code CRC-32C} fail-closed ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-057
 * @governedBy goldleaf-ADR-058
 * @governedBy goldleaf-ADR-043
 * @governedBy ADR-115
 * @trace REQ-GL-STOR-012
 * @trace S-002
 * @trace S-004
 */
public final class DaemonClipArchiver implements AutoCloseable {

    /** Result of stitching staged GOP fragments for a clip into a finalized {@code .lctk} file. */
    public record StitchResult(
        UUID clipId,
        Path clipPath,
        int gopsStitched,
        long highestLeaseEpoch,
        long fileSizeBytes
    ) {
    }

    private final StorageDaemonConfig config;
    private final Path stagingRoot;
    private final LctkArchiveEngine archiveEngine;
    private final AtomicBoolean closed = new AtomicBoolean();

    public DaemonClipArchiver(
        final StorageDaemonConfig config,
        final StorageDaemonLock daemonLock
    ) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(daemonLock, "daemonLock");
        if (!daemonLock.isHeld()) {
            throw new IllegalStateException(
                "StorageDaemonLock must be held before opening DaemonClipArchiver (LCTK-05, S-004)"
            );
        }
        this.stagingRoot = config.resolvedStorageRoot().resolve("history").resolve("clips").resolve("staging");
        final Path archiveRoot = config.resolvedStorageRoot().resolve(config.clips().archiveRoot()).normalize();
        this.archiveEngine = new LctkArchiveEngine(archiveRoot);
    }

    public Path archiveRoot() {
        return this.archiveEngine.archiveRoot();
    }

    public LctkArchiveEngine archiveEngine() {
        return this.archiveEngine;
    }

    /**
     * Stitches all verified staged {@code .lcgp} fragments for {@code clipId} (across one or more
     * origin shards) in ascending {@code gopIndex} order into an atomic {@code .lctk} archive.
     */
    public StitchResult stitchStagedClip(
        final UUID clipId,
        final int originNodeId,
        final long startWallMs,
        final long endWallMs,
        final LctkFormat.FidelityMode fidelityMode,
        final int gopTicks,
        final long trackMask64,
        final List<LctkClipWriter.ActorManifestEntry> actors,
        final LctkClipWriter.WorldLinkDescriptor worldLink,
        final List<LctkClipWriter.ChapterMarker> markers,
        final boolean fsync
    ) throws IOException {
        ensureOpen();
        Objects.requireNonNull(clipId, "clipId");
        final Path clipStagingDir = this.stagingRoot.resolve(clipId.toString());
        if (!Files.isDirectory(clipStagingDir)) {
            throw new IOException("No staged GOP fragments found for clipId=" + clipId);
        }

        final List<DaemonClipGopStagingSink.StagedGopFragment> fragments = new ArrayList<>();
        try (Stream<Path> walk = Files.list(clipStagingDir)) {
            final List<Path> fragFiles =
                walk.filter(p -> p.getFileName().toString().endsWith(".lcgp"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (final Path fragFile : fragFiles) {
                fragments.add(readVerifiedStagedFragment(fragFile));
            }
        }
        if (fragments.isEmpty()) {
            throw new IOException("Empty staging directory for clipId=" + clipId);
        }
        fragments.sort(Comparator.comparingInt(DaemonClipGopStagingSink.StagedGopFragment::gopIndex));

        long highestLease = 0L;
        for (final var frag : fragments) {
            if (frag.leaseEpoch() > highestLease) {
                highestLease = frag.leaseEpoch();
            }
        }

        final List<ByteBuffer> directGops = new ArrayList<>(fragments.size());
        for (final var frag : fragments) {
            final byte[] payload = frag.gopPayload();
            final ByteBuffer direct =
                ByteBuffer.allocateDirect(payload.length).order(ByteOrder.LITTLE_ENDIAN);
            direct.put(0, payload);
            direct.position(0).limit(payload.length);
            // Validates LCGP magic + CRC-32C fail-closed before appending.
            LctkOffHeapGopView.wrapAndVerify(direct);
            directGops.add(direct);
        }
        final Path targetPath =
            this.archiveEngine.writeClip(
                clipId,
                originNodeId,
                highestLease,
                startWallMs,
                endWallMs,
                fidelityMode,
                gopTicks,
                trackMask64,
                actors,
                worldLink,
                directGops,
                markers,
                fsync
            );

        return new StitchResult(
            clipId, targetPath, fragments.size(), highestLease, Files.size(targetPath));
    }

    /** Lists full metadata summaries for archived {@code .lctk} clips under {@link #archiveRoot()}. */
    public List<LctkArchiveEngine.ClipMetadata> listClipMetadata() throws IOException {
        ensureOpen();
        return this.archiveEngine.listClips();
    }

    /** Reads raw verified {@code .lctk} clip bytes for {@code clipId}, or {@code null} if absent. */
    public byte[] readClipBytes(final UUID clipId) throws IOException {
        ensureOpen();
        final Path path = this.archiveEngine.clipPathFor(clipId);
        if (!Files.isRegularFile(path)) {
            return null;
        }
        return Files.readAllBytes(path);
    }

    public Path pinClip(
        final UUID clipId,
        final byte[] lcpSlabBytes,
        final byte[] lcauBlockBytes,
        final boolean fsync
    ) throws IOException {
        ensureOpen();
        return this.archiveEngine.pinAndBake(clipId, lcpSlabBytes, lcauBlockBytes, fsync);
    }

    public boolean unpinClip(final UUID clipId) throws IOException {
        ensureOpen();
        return this.archiveEngine.unpin(clipId);
    }

    public boolean purgeClip(final UUID clipId) throws IOException {
        ensureOpen();
        return this.archiveEngine.purge(clipId);
    }

    public LctkArchiveEngine.RetentionReport enforceRetentionAndCap(final long nowWallMs) throws IOException {
        ensureOpen();
        final long maxBytes = (long) Math.max(1, this.config.clips().maxArchiveGb()) * 1024L * 1024L * 1024L;
        return this.archiveEngine.enforceRetentionAndCap(
            nowWallMs,
            this.config.clips().retentionDays(),
            this.config.clips().pinnedRetentionDays(),
            maxBytes
        );
    }

    /** Lists archived clip UUIDs under {@link #archiveRoot()}. */
    public List<UUID> listArchivedClips() throws IOException {
        ensureOpen();
        final List<LctkArchiveEngine.ClipMetadata> clips = this.archiveEngine.listClips();
        final List<UUID> out = new ArrayList<>(clips.size());
        for (final LctkArchiveEngine.ClipMetadata clip : clips) {
            out.add(clip.clipId());
        }
        return out;
    }

    private static DaemonClipGopStagingSink.StagedGopFragment readVerifiedStagedFragment(
        final Path path
    ) throws IOException {
        final byte[] framed = Files.readAllBytes(path);
        if (framed.length < 44) {
            throw new IOException("Truncated staged GOP fragment: " + path);
        }
        final int envelopeLen = framed.length - 4;
        final int expectedCrc =
            ByteBuffer.wrap(framed, envelopeLen, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        final int actualCrc = LeafSubstrateFormat.crc32c(framed, 0, envelopeLen);
        if (actualCrc != expectedCrc) {
            throw new IOException("CRC-32C mismatch in staged GOP fragment " + path + " (S-004)");
        }
        try (DataInputStream in =
            new DataInputStream(new ByteArrayInputStream(framed, 0, envelopeLen))) {
            final int magic = in.readInt();
            if (magic != DaemonClipGopStagingSink.WAL_CLIP_GOP_MAGIC) {
                throw new IOException("Invalid staged GOP magic: 0x" + Integer.toHexString(magic));
            }
            final UUID clipId = new UUID(in.readLong(), in.readLong());
            final int gopIndex = in.readInt();
            final String origin = in.readUTF();
            final long lease = in.readLong();
            final long startTick = in.readLong();
            final long endTick = in.readLong();
            final int len = in.readInt();
            final byte[] payload = in.readNBytes(len);
            if (payload.length != len) {
                throw new IOException("Truncated GOP payload in " + path);
            }
            return new DaemonClipGopStagingSink.StagedGopFragment(
                clipId, gopIndex, origin, lease, startTick, endTick, payload);
        }
    }

    private void ensureOpen() {
        if (this.closed.get()) {
            throw new IllegalStateException("DaemonClipArchiver is closed");
        }
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.archiveEngine.close();
        }
    }
}
