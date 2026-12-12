package dev.leafcraft.goldleaf.storage;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;

/**
 * Shared POSIX / NFS / CephFS / local-directory implementation of {@link ColdRegionBlobStore}
 * ({@code goldleaf-ADR-034}, {@code S-004}, {@code S-005}).
 *
 * <p>Uses temp-file staging plus {@link StandardCopyOption#ATOMIC_MOVE} (with clean fallback to
 * {@link StandardCopyOption#REPLACE_EXISTING} across filesystems) so concurrent readers never
 * observe a half-written {@code .lca} region blob.</p>
 */
public final class FileSystemColdRegionBlobStore implements ColdRegionBlobStore {

    private final Path rootDir;

    public FileSystemColdRegionBlobStore(final Path rootDir) throws IOException {
        this.rootDir = Objects.requireNonNull(rootDir, "rootDir").toAbsolutePath().normalize();
        Files.createDirectories(this.rootDir);
    }

    public Path rootDir() {
        return this.rootDir;
    }

    @Override
    public boolean fetchRegionIfPresent(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localDestination
    ) throws IOException {
        Objects.requireNonNull(localDestination, "localDestination");
        final Path coldPath = resolveColdPath(worldId, storageCategory, regionX, regionZ);
        if (!Files.isRegularFile(coldPath)) {
            return false;
        }
        final Path parent = localDestination.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final Path tmp = (parent != null ? parent : localDestination.getParent())
            .resolve(localDestination.getFileName() + ".hydrate." + UUID.randomUUID() + ".tmp");
        try {
            Files.copy(coldPath, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomicOrReplace(tmp, localDestination);
            return true;
        } catch (final IOException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }

    @Override
    public void uploadRegionAtomic(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ,
        final Path localSource
    ) throws IOException {
        Objects.requireNonNull(localSource, "localSource");
        if (!Files.isRegularFile(localSource)) {
            return;
        }
        final Path coldPath = resolveColdPath(worldId, storageCategory, regionX, regionZ);
        final Path coldParent = coldPath.getParent();
        if (coldParent != null) {
            Files.createDirectories(coldParent);
        }
        final Path tmp = coldParent.resolve(coldPath.getFileName() + ".upload." + UUID.randomUUID() + ".tmp");
        try {
            Files.copy(localSource, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomicOrReplace(tmp, coldPath);
        } catch (final IOException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }

    @Override
    public boolean hasRegion(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final Path coldPath = resolveColdPath(worldId, storageCategory, regionX, regionZ);
        return Files.isRegularFile(coldPath);
    }

    public Path resolveColdPath(
        final String worldId,
        final String storageCategory,
        final int regionX,
        final int regionZ
    ) {
        final String safeWorld = sanitizeSegment(worldId == null || worldId.isBlank()
            ? LcaResidencyManager.DEFAULT_WORLD_ID
            : worldId);
        final String safeCategory = sanitizeSegment(storageCategory == null || storageCategory.isBlank()
            ? "region"
            : storageCategory);
        return this.rootDir
            .resolve(safeWorld)
            .resolve(safeCategory)
            .resolve("r." + regionX + "." + regionZ + ".lca");
    }

    private static String sanitizeSegment(final String raw) {
        return raw.replace(':', '_').replace('/', '_').replace('\\', '_');
    }

    private static void moveAtomicOrReplace(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
