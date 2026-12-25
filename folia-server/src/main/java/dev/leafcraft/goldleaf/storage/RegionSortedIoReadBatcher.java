package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.concurrentutil.util.Priority;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Cross-region FIFO-of-regions coalescing batcher for asynchronous {@code CHUNK_DATA} read I/O tasks.
 *
 * <p>When multiple Folia tick regions submit concurrent {@code Priority.NORMAL} (or lower) async
 * reads into a shared {@code MoonriseRegionFileIO.RegionDataController}, interleaving dozens of
 * {@code .lca} region files thrashes both spinning-disk actuators and {@code LcaRegionFileStorage}'s
 * bounded 32-region read-ahead direct buffer cache. This batcher coalesces queued reads by packed
 * {@code (regionX, regionZ)} key in FIFO region-arrival order and drains up to
 * {@code maxBurstPerRegion} reads for each active region back-to-back while its read-ahead buffer
 * stays resident, preventing both cache thrashing and C-SCAN wrap starvation.</p>
 *
 * <p>Urgent reads ({@code Priority >= HIGHER}) bypass the batcher immediately, and any queued read
 * whose priority is raised to {@code >= HIGHER} via {@link QueuedReadHandle#updatePriority(Priority)}
 * detaches and dispatches directly with an exact-once execution guarantee ({@code S-002}, {@code S-004}).
 * Zero blocking I/O occurs on calling tick threads ({@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-038, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001, F-002, F-003
 */
@NullMarked
public final class RegionSortedIoReadBatcher {

    private static final Logger LOGGER = Logger.getLogger(RegionSortedIoReadBatcher.class.getName());
    private static final Path DEFAULT_MOUNTINFO = Path.of("/proc/self/mountinfo");
    private static final Path DEFAULT_SYS_BLOCK = Path.of("/sys/block");
    private static final ConcurrentHashMap<Path, Boolean> ROTATIONAL_CACHE = new ConcurrentHashMap<>();
    private static final Set<Path> ROTATIONAL_PROBES_IN_FLIGHT = ConcurrentHashMap.newKeySet();

    /**
     * Optional priority-bump callback returned by {@link IoTaskDispatcher#dispatch} so raising the
     * priority of a chunk already claimed into an in-flight burst also raises the underlying
     * {@code PrioritisedTask} without re-running the read.
     */
    @FunctionalInterface
    public interface PrioritySink {
        void raisePriority(Priority priority);
    }

    /**
     * Dispatch sink bridging into {@code RegionDataController#createRegionIoTask} without coupling
     * unit tests to Moonrise's internal executor pool.
     */
    @FunctionalInterface
    public interface IoTaskDispatcher {
        @Nullable PrioritySink dispatch(int chunkX, int chunkZ, Runnable task, Priority priority);
    }

    /**
     * Immutable elevator batcher configuration.
     */
    public record Config(
        boolean enabled,
        int maxBurstPerRegion,
        int maxConcurrentRegions
    ) {
        public Config {
            if (maxBurstPerRegion < 1) {
                throw new IllegalArgumentException("maxBurstPerRegion must be >= 1, got " + maxBurstPerRegion);
            }
            if (maxConcurrentRegions < 1) {
                throw new IllegalArgumentException("maxConcurrentRegions must be >= 1, got " + maxConcurrentRegions);
            }
        }

        public static Config defaults(final boolean enabled) {
            return new Config(enabled, 32, 2);
        }
    }

    /**
     * Handle returned for each enqueued async read allowing live priority promotion to bypass the
     * elevator cleanly while preserving exact-once execution.
     */
    public static final class QueuedReadHandle {
        private final RegionSortedIoReadBatcher owner;
        private final long regionKey;
        private final int chunkX;
        private final int chunkZ;
        private final Runnable action;
        private final AtomicBoolean claimed = new AtomicBoolean(false);
        private volatile Priority priority;
        private volatile @Nullable DispatchedBurst assignedBurst;

        private QueuedReadHandle(
            final RegionSortedIoReadBatcher owner,
            final long regionKey,
            final int chunkX,
            final int chunkZ,
            final Runnable action,
            final Priority priority
        ) {
            this.owner = owner;
            this.regionKey = regionKey;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.action = action;
            this.priority = priority;
        }

        /**
         * Updates the priority of this queued read. If promoted to {@code Priority.HIGHER} or above
         * while still waiting in the elevator queue, detaches it and dispatches it immediately; if
         * already claimed into an in-flight burst, propagates the priority raise to the burst task.
         *
         * @return {@code true} if the read was promoted out of the elevator into direct dispatch
         */
        public boolean updatePriority(final Priority newPriority) {
            Objects.requireNonNull(newPriority, "newPriority");
            this.priority = newPriority;
            if (!shouldBatchPriority(newPriority)) {
                if (this.owner.promoteHandleToDirect(this, newPriority)) {
                    return true;
                }
                final DispatchedBurst burst = this.assignedBurst;
                if (burst != null) {
                    burst.raisePriority(newPriority);
                }
            }
            return false;
        }

        boolean tryClaim() {
            return this.claimed.compareAndSet(false, true);
        }

        boolean isClaimed() {
            return this.claimed.get();
        }
    }

    private final Config config;
    private final IoTaskDispatcher dispatcher;
    private final Object lock = new Object();
    private final LinkedHashMap<Long, ArrayDeque<QueuedReadHandle>> pendingByRegion = new LinkedHashMap<>();
    private long lastRegionKey = Long.MIN_VALUE;
    private int activeDrains;

    private final AtomicLong batchedReadsEnqueued = new AtomicLong();
    private final AtomicLong batchedReadsExecuted = new AtomicLong();
    private final AtomicLong urgentPromotions = new AtomicLong();
    private final AtomicLong regionSwitches = new AtomicLong();
    private final AtomicLong regionBurstsDispatched = new AtomicLong();

    public RegionSortedIoReadBatcher(final Config config, final IoTaskDispatcher dispatcher) {
        this.config = Objects.requireNonNull(config, "config");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    /**
     * Returns {@code true} when {@code priority} is eligible for region-elevator batching
     * ({@code Priority.NORMAL} or lower). Urgent priorities ({@code HIGHER}, {@code HIGHEST},
     * {@code COMPLETING}, {@code BLOCKING}) always bypass immediately.
     */
    public static boolean shouldBatchPriority(final Priority priority) {
        return !priority.isHigherOrEqualPriority(Priority.HIGHER);
    }

    /**
     * Enqueues a {@code Priority <= NORMAL} read into the C-SCAN region elevator and immediately
     * triggers an off-thread drain if fewer than {@code maxConcurrentRegions} drains are active.
     */
    public QueuedReadHandle enqueue(
        final int chunkX,
        final int chunkZ,
        final Runnable action,
        final Priority priority
    ) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(priority, "priority");
        final long regionKey = RegionRecallBatchSorter.packRegionKey(chunkX >> 5, chunkZ >> 5);
        final QueuedReadHandle handle = new QueuedReadHandle(this, regionKey, chunkX, chunkZ, action, priority);

        final @Nullable DispatchedBurst toDispatch;
        synchronized (this.lock) {
            this.pendingByRegion.computeIfAbsent(regionKey, k -> new ArrayDeque<>()).addLast(handle);
            this.batchedReadsEnqueued.incrementAndGet();
            toDispatch = this.pollNextBurstLocked();
        }
        if (toDispatch != null) {
            this.dispatchBurst(toDispatch);
        }
        return handle;
    }

    private boolean promoteHandleToDirect(final QueuedReadHandle handle, final Priority newPriority) {
        if (!handle.tryClaim()) {
            return false;
        }
        synchronized (this.lock) {
            final ArrayDeque<QueuedReadHandle> q = this.pendingByRegion.get(handle.regionKey);
            if (q != null) {
                q.remove(handle);
                if (q.isEmpty()) {
                    this.pendingByRegion.remove(handle.regionKey);
                }
            }
        }
        this.urgentPromotions.incrementAndGet();
        this.dispatcher.dispatch(handle.chunkX, handle.chunkZ, handle.action, newPriority);
        return true;
    }

    private @Nullable DispatchedBurst pollNextBurstLocked() {
        if (this.activeDrains >= this.config.maxConcurrentRegions() || this.pendingByRegion.isEmpty()) {
            return null;
        }

        while (!this.pendingByRegion.isEmpty()) {
            // Fair FIFO-of-regions coalescing: pop the oldest waiting region bucket, drain up to
            // maxBurstPerRegion contiguous reads for that region, and re-append any remainder to
            // the tail so no player region is starved while keeping .lca read-ahead hot.
            final Iterator<Map.Entry<Long, ArrayDeque<QueuedReadHandle>>> it =
                this.pendingByRegion.entrySet().iterator();
            final Map.Entry<Long, ArrayDeque<QueuedReadHandle>> entry = it.next();
            final long regionKey = entry.getKey();
            final ArrayDeque<QueuedReadHandle> queue = entry.getValue();
            it.remove();

            final List<QueuedReadHandle> burst = new ArrayList<>(Math.min(queue.size(), this.config.maxBurstPerRegion()));
            Priority highestPriority = Priority.IDLE;

            while (burst.size() < this.config.maxBurstPerRegion() && !queue.isEmpty()) {
                final QueuedReadHandle h = queue.pollFirst();
                if (h != null && h.tryClaim()) {
                    burst.add(h);
                    final Priority hp = h.priority;
                    if (hp.isHigherPriority(highestPriority)) {
                        highestPriority = hp;
                    }
                }
            }
            if (!queue.isEmpty()) {
                // Re-insert remainder at tail for round-robin fairness across active regions.
                this.pendingByRegion.put(regionKey, queue);
            }
            if (burst.isEmpty()) {
                continue;
            }
            if (regionKey != this.lastRegionKey) {
                this.regionSwitches.incrementAndGet();
                this.lastRegionKey = regionKey;
            }
            this.activeDrains++;
            this.regionBurstsDispatched.incrementAndGet();
            final DispatchedBurst dispatched = new DispatchedBurst(
                burst,
                highestPriority == Priority.IDLE ? Priority.NORMAL : highestPriority
            );
            for (int i = 0, len = burst.size(); i < len; i++) {
                burst.get(i).assignedBurst = dispatched;
            }
            return dispatched;
        }
        return null;
    }

    private void dispatchBurst(final DispatchedBurst burst) {
        final QueuedReadHandle lead = burst.handles.get(0);
        try {
            final PrioritySink sink = this.dispatcher.dispatch(
                lead.chunkX,
                lead.chunkZ,
                () -> this.executeBurst(burst),
                burst.priority
            );
            burst.attachSink(sink);
        } catch (final Throwable thr) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-IoElevator] Failed to dispatch region read burst; releasing drain slot", thr);
            final @Nullable DispatchedBurst next;
            synchronized (this.lock) {
                this.activeDrains = Math.max(0, this.activeDrains - 1);
                next = this.pollNextBurstLocked();
            }
            if (next != null) {
                this.dispatchBurst(next);
            }
            throw thr;
        }
    }

    private void executeBurst(final DispatchedBurst burst) {
        try {
            for (int i = 0, len = burst.handles.size(); i < len; i++) {
                final QueuedReadHandle handle = burst.handles.get(i);
                try {
                    handle.action.run();
                } catch (final Throwable thr) {
                    LOGGER.log(
                        Level.WARNING,
                        "[GoldLeaf-IoElevator] Uncaught error in batched chunk read ("
                            + handle.chunkX + ", " + handle.chunkZ + ")",
                        thr
                    );
                } finally {
                    this.batchedReadsExecuted.incrementAndGet();
                }
            }
        } finally {
            final @Nullable DispatchedBurst next;
            synchronized (this.lock) {
                this.activeDrains = Math.max(0, this.activeDrains - 1);
                next = this.pollNextBurstLocked();
            }
            if (next != null) {
                this.dispatchBurst(next);
            }
        }
    }

    public Config config() {
        return this.config;
    }

    public long batchedReadsEnqueued() {
        return this.batchedReadsEnqueued.get();
    }

    public long batchedReadsExecuted() {
        return this.batchedReadsExecuted.get();
    }

    public long urgentPromotions() {
        return this.urgentPromotions.get();
    }

    public long regionSwitches() {
        return this.regionSwitches.get();
    }

    public long regionBurstsDispatched() {
        return this.regionBurstsDispatched.get();
    }

    public int pendingRegions() {
        synchronized (this.lock) {
            return this.pendingByRegion.size();
        }
    }

    public int activeDrains() {
        synchronized (this.lock) {
            return this.activeDrains;
        }
    }

    private static final class DispatchedBurst {
        final List<QueuedReadHandle> handles;
        volatile Priority priority;
        volatile @Nullable PrioritySink sink;

        DispatchedBurst(final List<QueuedReadHandle> handles, final Priority priority) {
            this.handles = handles;
            this.priority = priority;
        }

        void attachSink(final @Nullable PrioritySink attached) {
            this.sink = attached;
            if (attached != null) {
                attached.raisePriority(this.priority);
            }
        }

        void raisePriority(final Priority newPriority) {
            if (newPriority.isHigherPriority(this.priority)) {
                this.priority = newPriority;
                final PrioritySink attached = this.sink;
                if (attached != null) {
                    attached.raisePriority(newPriority);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Rotational storage auto-detection (Linux /proc/self/mountinfo + /sys/block)
    // -------------------------------------------------------------------------

    /**
     * Non-blocking resolution of whether the region-coalesced read batcher should be enabled for
     * {@code storageFolder} given {@code mode} ({@code "auto"}, {@code "true"}, or {@code "false"}).
     *
     * <p>In {@code "auto"} mode, returns {@code null} while an off-tick rotational probe is still in
     * flight so callers on tick threads never perform synchronous procfs/sysfs I/O ({@code S-005}).</p>
     */
    public static @Nullable Boolean tryResolveEnabledNonBlocking(final @Nullable String mode, final @Nullable Path storageFolder) {
        final String normalized = mode == null ? "auto" : mode.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized) || "on".equals(normalized) || "always".equals(normalized)) {
            return Boolean.TRUE;
        }
        if ("false".equals(normalized) || "off".equals(normalized) || "never".equals(normalized)) {
            return Boolean.FALSE;
        }
        if (storageFolder == null) {
            return Boolean.FALSE;
        }
        final Path key = storageFolder.toAbsolutePath().normalize();
        final Boolean cached = ROTATIONAL_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        prewarmRotationalProbeAsync(key);
        return null;
    }

    /**
     * Schedules a single off-tick probe of whether {@code path} resides on a Linux rotational block
     * device ({@code /sys/block/<dev>/queue/rotational == 1}) and caches the result under
     * {@code path.toAbsolutePath().normalize()} ({@code S-005}).
     */
    public static void prewarmRotationalProbeAsync(final @Nullable Path path) {
        if (path == null) {
            return;
        }
        final Path key = path.toAbsolutePath().normalize();
        if (ROTATIONAL_CACHE.containsKey(key) || !ROTATIONAL_PROBES_IN_FLIGHT.add(key)) {
            return;
        }
        final String os = System.getProperty("os.name", "");
        if (!os.toLowerCase(Locale.ROOT).contains("linux")) {
            ROTATIONAL_CACHE.put(key, Boolean.FALSE);
            ROTATIONAL_PROBES_IN_FLIGHT.remove(key);
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                final Path anchor = normalizeExistingAnchor(key);
                final boolean rotational = detectRotationalLinux(anchor, DEFAULT_MOUNTINFO, DEFAULT_SYS_BLOCK);
                ROTATIONAL_CACHE.put(key, rotational);
            } catch (final Exception ex) {
                LOGGER.log(Level.WARNING, "[GoldLeaf-IoElevator] Async rotational storage probe failed for " + key + "; failing closed to false", ex);
                ROTATIONAL_CACHE.put(key, Boolean.FALSE);
            } finally {
                ROTATIONAL_PROBES_IN_FLIGHT.remove(key);
            }
        });
    }

    /**
     * Resolves whether the region-coalesced read batcher is currently enabled for
     * {@code storageFolder} given {@code mode} ({@code "auto"}, {@code "true"}, or {@code "false"}).
     * Strictly non-blocking ({@code S-005}): in {@code "auto"} mode with a cold cache, schedules
     * an off-tick probe and returns {@code false} until the cached result is available.
     */
    public static boolean resolveEnabledForPath(final String mode, final @Nullable Path storageFolder) {
        return Boolean.TRUE.equals(tryResolveEnabledNonBlocking(mode, storageFolder));
    }

    static boolean detectRotationalLinux(final Path targetPath, final Path mountInfoPath, final Path sysBlockRoot) {
        try {
            if (!Files.isReadable(mountInfoPath) || !Files.isDirectory(sysBlockRoot)) {
                return false;
            }
            final String mountSource = findMountSource(targetPath, Files.readAllLines(mountInfoPath));
            if (mountSource == null || !mountSource.startsWith("/dev/")) {
                return false;
            }
            Path devPath = Path.of(mountSource);
            try {
                if (Files.exists(devPath)) {
                    devPath = devPath.toRealPath();
                }
            } catch (final IOException ignored) {
                // Keep mountSource device name if /dev symlink cannot be resolved
            }
            final Path fileName = devPath.getFileName();
            if (fileName == null) {
                return false;
            }
            return isBlockDeviceRotational(fileName.toString(), sysBlockRoot, 0);
        } catch (final Exception ex) {
            LOGGER.log(Level.WARNING, "[GoldLeaf-IoElevator] Rotational storage probe failed for " + targetPath + "; failing closed to false", ex);
            return false;
        }
    }

    static @Nullable String findMountSource(final Path targetPath, final List<String> mountInfoLines) {
        final String target = targetPath.toAbsolutePath().normalize().toString();
        String bestMountPoint = null;
        String bestSource = null;

        for (final String line : mountInfoLines) {
            final int sepIdx = line.indexOf(" - ");
            if (sepIdx < 0) {
                continue;
            }
            final String left = line.substring(0, sepIdx);
            final String right = line.substring(sepIdx + 3);
            final String[] leftTokens = left.split(" ");
            if (leftTokens.length < 5) {
                continue;
            }
            final String mountPoint = unescapeMountPath(leftTokens[4]);
            if (!matchesMountPoint(target, mountPoint)) {
                continue;
            }
            final String[] rightTokens = right.split(" ");
            if (rightTokens.length < 2) {
                continue;
            }
            if (bestMountPoint == null || mountPoint.length() > bestMountPoint.length()) {
                bestMountPoint = mountPoint;
                bestSource = rightTokens[1];
            }
        }
        return bestSource;
    }

    private static boolean matchesMountPoint(final String target, final String mountPoint) {
        if ("/".equals(mountPoint)) {
            return target.startsWith("/");
        }
        return target.equals(mountPoint) || target.startsWith(mountPoint + "/");
    }

    private static String unescapeMountPath(final String raw) {
        if (raw.indexOf('\\') < 0) {
            return raw;
        }
        final StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if (c == '\\' && i + 3 < raw.length()) {
                final char d1 = raw.charAt(i + 1);
                final char d2 = raw.charAt(i + 2);
                final char d3 = raw.charAt(i + 3);
                if (d1 >= '0' && d1 <= '7' && d2 >= '0' && d2 <= '7' && d3 >= '0' && d3 <= '7') {
                    final int code = ((d1 - '0') << 6) | ((d2 - '0') << 3) | (d3 - '0');
                    sb.append((char) code);
                    i += 3;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isBlockDeviceRotational(final String devName, final Path sysBlockRoot, final int depth) throws IOException {
        if (depth > 4 || devName.isEmpty()) {
            return false;
        }
        final Path directBlockDir = sysBlockRoot.resolve(devName);
        if (Files.isDirectory(directBlockDir)) {
            final Boolean directFlag = readRotationalFlag(directBlockDir.resolve("queue/rotational"));
            // Device-mapper / MD raid devices may have underlying slaves; inspect slaves if present.
            final Path slavesDir = directBlockDir.resolve("slaves");
            if (Files.isDirectory(slavesDir)) {
                boolean anySlave = false;
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(slavesDir)) {
                    for (final Path slave : ds) {
                        anySlave = true;
                        final Path slaveName = slave.getFileName();
                        if (slaveName != null && isBlockDeviceRotational(slaveName.toString(), sysBlockRoot, depth + 1)) {
                            return true;
                        }
                    }
                }
                if (anySlave) {
                    return false;
                }
            }
            return Boolean.TRUE.equals(directFlag);
        }

        // Partition device (e.g. sdd3 -> /sys/block/sdd/sdd3, nvme0n1p3 -> /sys/block/nvme0n1/nvme0n1p3).
        try (DirectoryStream<Path> blocks = Files.newDirectoryStream(sysBlockRoot)) {
            for (final Path blockDir : blocks) {
                if (Files.exists(blockDir.resolve(devName))) {
                    final Path parentName = blockDir.getFileName();
                    if (parentName != null) {
                        return isBlockDeviceRotational(parentName.toString(), sysBlockRoot, depth + 1);
                    }
                }
            }
        }
        return false;
    }

    private static @Nullable Boolean readRotationalFlag(final Path rotationalFile) {
        if (!Files.isReadable(rotationalFile)) {
            return null;
        }
        try {
            final String content = Files.readString(rotationalFile).trim();
            if ("1".equals(content)) {
                return Boolean.TRUE;
            }
            if ("0".equals(content)) {
                return Boolean.FALSE;
            }
            return null;
        } catch (final IOException ex) {
            return null;
        }
    }

    private static Path normalizeExistingAnchor(final Path path) {
        Path p = path.toAbsolutePath().normalize();
        while (p != null && !Files.exists(p)) {
            p = p.getParent();
        }
        if (p == null) {
            return path.toAbsolutePath().normalize();
        }
        try {
            return p.toRealPath();
        } catch (final IOException ex) {
            return p;
        }
    }
}
