package dev.leafcraft.goldleaf.bluemap;

import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.world.ChunkConsumer;
import de.bluecolored.bluemap.core.world.Region;
import de.bluecolored.bluemap.core.world.mca.ChunkLoader;
import io.papermc.paper.spi.PaperChunkDataReadSpi;
import io.papermc.paper.spi.PaperChunkDataReadSpi.ChunkNbtData;
import io.papermc.paper.spi.PaperChunkDataReadSpi.RegionNbtSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * BlueMap {@link Region} backed directly by {@link PaperChunkDataReadSpi} for zero-hydration,
 * uncompressed ({@link Compression#NONE}) reads of GoldLeaf {@code .lca} worlds
 * ({@code goldleaf-ADR-005}, {@code goldleaf-ADR-044} §8.1, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * @param <T> BlueMap chunk model type loaded by {@link ChunkLoader}
 * @governedBy goldleaf-ADR-005, goldleaf-ADR-044
 * @trace S-002, S-004, S-005
 */
public final class LcaBlueMapRegion<T> implements Region<T> {

    private final ChunkLoader<T> chunkLoader;
    private final Path regionFile;
    private final Vector2i regionPos;

    public LcaBlueMapRegion(final ChunkLoader<T> chunkLoader, final Path regionFile) {
        this.chunkLoader = Objects.requireNonNull(chunkLoader, "chunkLoader");
        this.regionFile = Objects.requireNonNull(regionFile, "regionFile");
        final Path fileName = regionFile.getFileName();
        final Vector2i parsed = fileName != null
            ? LcaRegionType.INSTANCE.getRegionFromFileName(fileName.toString())
            : null;
        if (parsed == null) {
            throw new IllegalArgumentException("Not a valid .lca region file name: " + regionFile);
        }
        this.regionPos = parsed;
    }

    @Override
    public T loadChunk(final int chunkX, final int chunkZ) throws IOException {
        if (!exists()) {
            return this.chunkLoader.emptyChunk();
        }
        final Optional<String> worldName = resolveWorldName();
        if (worldName.isEmpty()) {
            return this.chunkLoader.emptyChunk();
        }
        final Optional<ChunkNbtData> data;
        try {
            data = PaperChunkDataReadSpi.readChunkNbtAsync(worldName.get(), chunkX, chunkZ).join();
        } catch (final CompletionException ex) {
            throw unwrapIoException("Failed reading .lca chunk (" + chunkX + "," + chunkZ + ") from " + this.regionFile, ex);
        }
        if (data.isEmpty()) {
            return this.chunkLoader.emptyChunk();
        }
        final byte[] nbt = data.get().uncompressedNbtBytes();
        if (nbt.length == 0) {
            return this.chunkLoader.emptyChunk();
        }
        return this.chunkLoader.load(nbt, 0, nbt.length, Compression.NONE);
    }

    @Override
    public void iterateAllChunks(final ChunkConsumer<T> consumer) throws IOException {
        Objects.requireNonNull(consumer, "consumer");
        if (!exists()) {
            return;
        }
        final Optional<String> worldName = resolveWorldName();
        if (worldName.isEmpty()) {
            return;
        }
        final int timestampSeconds = readTimestampSeconds();
        final RegionNbtSnapshot snapshot;
        try {
            snapshot = PaperChunkDataReadSpi.readRegionNbtAsync(
                worldName.get(),
                this.regionPos.getX(),
                this.regionPos.getY()
            ).join();
        } catch (final CompletionException ex) {
            throw unwrapIoException("Failed reading .lca region " + this.regionPos + " from " + this.regionFile, ex);
        }

        final int baseChunkX = this.regionPos.getX() << 5;
        final int baseChunkZ = this.regionPos.getY() << 5;
        for (final Map.Entry<Integer, byte[]> entry : snapshot.chunksByLocalIndex().entrySet()) {
            final int localIndex = entry.getKey();
            final byte[] nbt = entry.getValue();
            if (nbt == null || nbt.length == 0) {
                continue;
            }
            final int chunkX = baseChunkX + (localIndex & 31);
            final int chunkZ = baseChunkZ + ((localIndex >>> 5) & 31);
            if (!consumer.filter(chunkX, chunkZ, timestampSeconds)) {
                continue;
            }
            try {
                final T chunk = this.chunkLoader.load(nbt, 0, nbt.length, Compression.NONE);
                consumer.accept(chunkX, chunkZ, chunk);
            } catch (final IOException ex) {
                consumer.fail(chunkX, chunkZ, ex);
            }
        }
    }

    @Override
    public long fingerprint() throws IOException {
        if (Files.notExists(this.regionFile)) {
            return 0L;
        }
        final BasicFileAttributes attrs = Files.readAttributes(this.regionFile, BasicFileAttributes.class);
        if (!attrs.isRegularFile() || attrs.size() <= 0L) {
            return 0L;
        }
        final Instant mtime = attrs.lastModifiedTime().toInstant();
        long hash = mtime.getEpochSecond() * 0x9E3779B97F4A7C15L;
        hash ^= ((long) mtime.getNano()) * 0xBF58476D1CE4E5B9L;
        hash ^= attrs.size() * 0x94D049BB133111EBL;
        hash ^= (hash >>> 30);
        return hash == 0L ? 1L : hash;
    }

    @Override
    public T emptyChunk() {
        return this.chunkLoader.emptyChunk();
    }

    @Override
    public boolean exists() {
        try {
            return Files.isRegularFile(this.regionFile) && Files.size(this.regionFile) > 0L;
        } catch (final IOException ignored) {
            return false;
        }
    }

    public Path getRegionFile() {
        return this.regionFile;
    }

    public Vector2i getRegionPos() {
        return this.regionPos;
    }

    private Optional<String> resolveWorldName() {
        return PaperChunkDataReadSpi.resolveWorldNameForRegionFolder(this.regionFile.getParent());
    }

    private int readTimestampSeconds() throws IOException {
        final long seconds = Files.getLastModifiedTime(this.regionFile).to(TimeUnit.SECONDS);
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, seconds));
    }

    private static IOException unwrapIoException(final String message, final CompletionException ex) {
        final Throwable cause = ex.getCause();
        if (cause instanceof IOException io) {
            return io;
        }
        if (cause instanceof UncheckedIOException uio && uio.getCause() != null) {
            return uio.getCause();
        }
        return new IOException(message, cause != null ? cause : ex);
    }
}
