package dev.leafcraft.goldleaf.storagedaemon;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-writer advisory POSIX file lock fencing {@code <storage-root>/.goldleaf-storage.lock}
 * between the local Folia compute JVM and {@code :GoldLeaf:storage-daemon}
 * ({@code goldleaf-ADR-043} {@code STORAGE-03}, {@code goldleaf-ADR-054} {@code PITR-05},
 * {@code goldleaf-ADR-055} {@code AUDIT-07}, {@code S-002}, {@code S-004}).
 *
 * <p>Fails closed with {@link IllegalStateException} when another process or instance already holds
 * the storage root lock, and deterministically releases both the {@link FileLock} and underlying
 * {@link FileChannel} in {@link #close()}.</p>
 *
 * @governedBy goldleaf-ADR-043, goldleaf-ADR-054, goldleaf-ADR-055
 * @trace REQ-GL-SHARD-008, REQ-GL-STOR-010, REQ-GL-STOR-011, S-002, S-004
 */
public final class StorageDaemonLock implements AutoCloseable {

    public static final String LOCK_FILE_NAME = ".goldleaf-storage.lock";

    private final Path lockPath;
    private final FileChannel channel;
    private final FileLock lock;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private StorageDaemonLock(final Path lockPath, final FileChannel channel, final FileLock lock) {
        this.lockPath = lockPath;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Acquires an exclusive non-blocking advisory lock on {@code <storageRoot>/.goldleaf-storage.lock}.
     *
     * @throws IllegalStateException if another writer already holds the lock ({@code S-004})
     */
    @SuppressWarnings("java:S2095") // channel ownership transfers to returned StorageDaemonLock#close()
    public static StorageDaemonLock acquire(final Path storageRoot) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        Files.createDirectories(storageRoot);
        final Path lockPath = storageRoot.resolve(LOCK_FILE_NAME).toAbsolutePath().normalize();
        final FileChannel channel = FileChannel.open(
            lockPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        );
        try {
            final FileLock acquired;
            try {
                acquired = channel.tryLock();
            } catch (final OverlappingFileLockException ex) {
                throw new IllegalStateException(
                    "Concurrent storage-daemon writer detected inside JVM on " + lockPath + " (STORAGE-03, S-004)",
                    ex
                );
            }
            if (acquired == null) {
                throw new IllegalStateException(
                    "Concurrent storage-daemon writer holds " + lockPath + " (STORAGE-03, S-004)"
                );
            }
            return new StorageDaemonLock(lockPath, channel, acquired);
        } catch (final Throwable ex) {
            try {
                channel.close();
            } catch (final IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            if (ex instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Lock acquisition failed", ex);
        }
    }

    /**
     * Probes whether {@code <storageRoot>/.goldleaf-storage.lock} is currently held by another
     * live writer without retaining the lock.
     */
    public static boolean isLocked(final Path storageRoot) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        final Path lockPath = storageRoot.resolve(LOCK_FILE_NAME).toAbsolutePath().normalize();
        if (!Files.exists(lockPath)) {
            return false;
        }
        try (FileChannel probe = FileChannel.open(
            lockPath,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        )) {
            try {
                final FileLock trial = probe.tryLock();
                if (trial == null) {
                    return true;
                }
                trial.release();
                return false;
            } catch (final OverlappingFileLockException ex) {
                return true;
            }
        }
    }

    public Path lockPath() {
        return this.lockPath;
    }

    public boolean isHeld() {
        return !this.closed.get() && this.lock.isValid();
    }

    @Override
    public void close() throws IOException {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        IOException firstError = null;
        try {
            if (this.lock.isValid()) {
                this.lock.release();
            }
        } catch (final IOException ex) {
            firstError = ex;
        } finally {
            try {
                this.channel.close();
            } catch (final IOException ex) {
                if (firstError != null) {
                    firstError.addSuppressed(ex);
                } else {
                    firstError = ex;
                }
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }
}
