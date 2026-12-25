package dev.leafcraft.goldleaf.compute;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in GoldLeaf K4 {@code PathFinder} diagnostic trace recorder ({@code goldleaf-ADR-035}).
 *
 * <p>Zero overhead when {@code -Dgoldleaf.k4.trace.file} is unset. When enabled, {@link #record}
 * captures trace frames on the calling region tick thread without locks or blocking disk I/O
 * ({@code S-005}) and enqueues them onto a bounded lock-free queue drained by a dedicated off-tick
 * daemon writer thread.</p>
 *
 * @governedBy goldleaf-ADR-035
 * @trace S-002, S-004, S-005
 */
public final class K4PathTraceRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(K4PathTraceRecorder.class);

    static final int DEFAULT_QUEUE_CAPACITY = 4096;
    static final long DEFAULT_DROP_WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long WRITER_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long SHUTDOWN_AWAIT_MILLIS = 2000L;
    private static final byte[] FILE_MAGIC = "GLK4TR01".getBytes(StandardCharsets.US_ASCII);

    private static final @Nullable String TRACE_FILE = System.getProperty("goldleaf.k4.trace.file");
    private static final int TRACE_MAX = Integer.getInteger("goldleaf.k4.trace.max", 200000);
    public static final boolean ENABLED =
        TRACE_FILE != null && !TRACE_FILE.isEmpty() && TRACE_MAX > 0;

    private static final @Nullable AsyncTraceSink DEFAULT_SINK = ENABLED
        ? new AsyncTraceSink(
            Path.of(TRACE_FILE),
            Path.of(TRACE_FILE + ".terrain.bin"),
            TRACE_MAX,
            DEFAULT_QUEUE_CAPACITY,
            DEFAULT_DROP_WARN_INTERVAL_NANOS,
            true,
            true
        )
        : null;

    private K4PathTraceRecorder() {
    }

    private static byte classifyBlock(final Level level, final BlockPos.MutableBlockPos pos) {
        final BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return 0;
        }
        if (!state.getFluidState().isEmpty()) {
            return 3;
        }
        if (state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS) || state.is(BlockTags.FENCE_GATES)
            || state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS)) {
            return 2;
        }
        final VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return 0;
        }
        final double maxY = shape.max(Direction.Axis.Y);
        return maxY <= 0.75 ? (byte) 4 : (byte) 1;
    }

    private static byte archetype(final Mob mob) {
        final String key = mob.getType().toShortString();
        return switch (key) {
            case "villager" -> 0;
            case "zombie" -> 1;
            case "skeleton" -> 2;
            case "creeper" -> 3;
            case "cow" -> 4;
            case "sheep" -> 5;
            case "pig" -> 6;
            default -> 7;
        };
    }

    private static byte clampI8(final int v) {
        return (byte) Math.max(-127, Math.min(127, v));
    }

    public static void record(
        final Level level,
        final Mob mob,
        final int navTick,
        final BlockPos fromPos,
        final Set<BlockPos> targets,
        final @Nullable Entity targetEntity,
        final boolean above,
        final int reachRange,
        final net.minecraft.world.level.pathfinder.@Nullable Path path
    ) {
        final AsyncTraceSink sink = DEFAULT_SINK;
        if (sink == null || sink.isClosed()) {
            return;
        }
        final int bx = fromPos.getX();
        final int by = fromPos.getY();
        final int bz = fromPos.getZ();
        if (by < 99 || by > 106 || bx < -48 || bx > 48 || bz < -48 || bz > 48) {
            return;
        }
        final BlockPos goal = (path != null && path.getTarget() != null)
            ? path.getTarget()
            : (targets.isEmpty() ? fromPos : targets.iterator().next());

        final byte[] rec = new byte[128];
        final ByteBuffer bb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(navTick);
        bb.putInt(mob.getId());
        bb.put(archetype(mob));
        final int flags = (mob.onGround() ? 1 : 0)
            | (mob.isInWater() ? 2 : 0)
            | (mob.horizontalCollision ? 4 : 0)
            | (above ? 8 : 0)
            | ((path != null && path.getNodeCount() > 0) ? 16 : 0)
            | ((path != null && path.canReach()) ? 32 : 0)
            | (targetEntity != null ? 64 : 0);
        bb.put((byte) flags);
        bb.put((byte) Math.min(255, Math.max(0, reachRange)));
        final int nodeCount = path != null ? path.getNodeCount() : 0;
        bb.put((byte) Math.min(255, nodeCount));
        bb.putInt(bx);
        bb.putInt(by);
        bb.putInt(bz);
        bb.putInt(goal.getX());
        bb.putInt(goal.getY());
        bb.putInt(goal.getZ());
        bb.putFloat((float) mob.getX());
        bb.putFloat((float) mob.getY());
        bb.putFloat((float) mob.getZ());
        final Vec3 vel = mob.getDeltaMovement();
        bb.putFloat((float) vel.x);
        bb.putFloat((float) vel.y);
        bb.putFloat((float) vel.z);
        bb.putFloat((float) Math.toRadians(mob.getYRot()));

        int startIdx = 0;
        if (path != null && nodeCount > 0) {
            final Node n0 = path.getNode(0);
            if (n0.x == bx && n0.y == by && n0.z == bz) {
                startIdx = 1;
            }
        }
        for (int k = 0; k < 3; k++) {
            final int idx = startIdx + k;
            if (path != null && idx < nodeCount) {
                final Node nk = path.getNode(idx);
                bb.put(clampI8(nk.x - bx));
                bb.put(clampI8(nk.y - by));
                bb.put(clampI8(nk.z - bz));
            } else {
                bb.put((byte) 0);
                bb.put((byte) 0);
                bb.put((byte) 0);
            }
        }
        bb.put((byte) 0);
        bb.put((byte) 0);
        bb.put((byte) 0);

        final BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        final byte[] patchFloor = new byte[25];
        final byte[] patchType = new byte[25];
        final int[] scanDy = {0, 1, -1, 2, -2};
        int pIdx = 0;
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                final int cx = bx + dx;
                final int cz = bz + dz;
                mpos.set(cx, by, cz);
                patchType[pIdx] = classifyBlock(level, mpos);
                byte foundDy = (byte) -128;
                for (final int dy : scanDy) {
                    final int fy = by + dy;
                    mpos.set(cx, fy - 1, cz);
                    final byte below = classifyBlock(level, mpos);
                    if (below != 1 && below != 4) {
                        continue;
                    }
                    mpos.set(cx, fy, cz);
                    final byte feet = classifyBlock(level, mpos);
                    mpos.set(cx, fy + 1, cz);
                    final byte head = classifyBlock(level, mpos);
                    if (feet == 0 && head == 0) {
                        foundDy = (byte) dy;
                        break;
                    }
                }
                patchFloor[pIdx] = foundDy;
                pIdx++;
            }
        }
        bb.put(patchFloor);
        bb.put(patchType);
        bb.put((byte) 0);
        bb.put((byte) 0);

        if (sink.tryClaimTerrainCapture()) {
            final byte[] terrain = new byte[97 * 8 * 97];
            int tIdx = 0;
            for (int ty = 99; ty <= 106; ty++) {
                for (int tz = -48; tz <= 48; tz++) {
                    for (int tx = -48; tx <= 48; tx++) {
                        mpos.set(tx, ty, tz);
                        terrain[tIdx++] = classifyBlock(level, mpos);
                    }
                }
            }
            sink.submitTerrain(terrain);
        }
        sink.offerRecord(rec);
    }

    /**
     * Deterministically drains queued trace records and closes the off-tick writer thread
     * during server teardown ({@code S-002}). Safe and allocation-free when tracing is disabled.
     */
    public static void shutdown() {
        final AsyncTraceSink sink = DEFAULT_SINK;
        if (sink != null) {
            sink.shutdown();
        }
    }

    /**
     * Bounded lock-free off-tick trace writer isolating all filesystem I/O from region tick threads
     * ({@code S-005}). Package-private for deterministic Gate 1 unit testing.
     */
    static final class AsyncTraceSink {

        private final Path tracePath;
        private final Path terrainPath;
        private final int maxRecords;
        private final int queueCapacity;
        private final long dropWarnIntervalNanos;
        private final boolean registerShutdownHook;
        private final boolean autoStartWriter;

        private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger queueDepth = new AtomicInteger(0);
        private final AtomicInteger acceptedRecords = new AtomicInteger(0);
        private final AtomicInteger inFlightProducers = new AtomicInteger(0);
        private final AtomicLong droppedRecords = new AtomicLong(0);
        private final AtomicLong dropWarningsEmitted = new AtomicLong(0);
        private final AtomicLong lastDropWarnNanos = new AtomicLong(0);
        private final AtomicReference<byte @Nullable []> pendingTerrain = new AtomicReference<>(null);
        private final AtomicBoolean terrainCaptured = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean writerStarted = new AtomicBoolean(false);
        private final CountDownLatch writerDone = new CountDownLatch(1);
        private volatile @Nullable Thread writerThread = null;

        AsyncTraceSink(
            final Path tracePath,
            final Path terrainPath,
            final int maxRecords,
            final int queueCapacity,
            final long dropWarnIntervalNanos,
            final boolean registerShutdownHook,
            final boolean autoStartWriter
        ) {
            this.tracePath = Objects.requireNonNull(tracePath, "tracePath");
            this.terrainPath = Objects.requireNonNull(terrainPath, "terrainPath");
            if (maxRecords <= 0) {
                throw new IllegalArgumentException("maxRecords must be positive: " + maxRecords);
            }
            if (queueCapacity <= 0) {
                throw new IllegalArgumentException("queueCapacity must be positive: " + queueCapacity);
            }
            this.maxRecords = maxRecords;
            this.queueCapacity = queueCapacity;
            this.dropWarnIntervalNanos = Math.max(0L, dropWarnIntervalNanos);
            this.registerShutdownHook = registerShutdownHook;
            this.autoStartWriter = autoStartWriter;
        }

        boolean isClosed() {
            return this.closed.get();
        }

        boolean tryClaimTerrainCapture() {
            return !this.closed.get() && this.terrainCaptured.compareAndSet(false, true);
        }

        boolean submitTerrain(final byte[] terrain) {
            Objects.requireNonNull(terrain, "terrain");
            this.inFlightProducers.incrementAndGet();
            try {
                if (this.closed.get()) {
                    return false;
                }
                this.pendingTerrain.set(terrain);
                if (this.autoStartWriter) {
                    startWriter();
                }
                return true;
            } finally {
                this.inFlightProducers.decrementAndGet();
                wakeWriter();
            }
        }

        boolean offerRecord(final byte[] rec) {
            Objects.requireNonNull(rec, "rec");
            this.inFlightProducers.incrementAndGet();
            try {
                if (this.closed.get()) {
                    return false;
                }
                while (true) {
                    final int cur = this.acceptedRecords.get();
                    if (cur >= this.maxRecords) {
                        this.closed.set(true);
                        return false;
                    }
                    if (this.acceptedRecords.compareAndSet(cur, cur + 1)) {
                        break;
                    }
                }
                while (true) {
                    final int depth = this.queueDepth.get();
                    if (depth >= this.queueCapacity) {
                        this.acceptedRecords.decrementAndGet();
                        recordDrop();
                        return false;
                    }
                    if (this.queueDepth.compareAndSet(depth, depth + 1)) {
                        break;
                    }
                }
                this.queue.add(rec);
                if (this.autoStartWriter) {
                    startWriter();
                }
                if (this.acceptedRecords.get() >= this.maxRecords) {
                    this.closed.set(true);
                }
                return true;
            } finally {
                this.inFlightProducers.decrementAndGet();
                wakeWriter();
            }
        }

        void startWriter() {
            if (!this.writerStarted.compareAndSet(false, true)) {
                return;
            }
            final Thread t = new Thread(this::writerLoop, "GoldLeaf-K4TraceWriter");
            t.setDaemon(true);
            this.writerThread = t;
            if (this.registerShutdownHook) {
                try {
                    Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "GoldLeaf-K4TraceFlush"));
                } catch (final IllegalStateException e) {
                    LOGGER.warn("JVM already shutting down; skipping K4 trace shutdown hook registration", e);
                }
            }
            t.start();
        }

        long droppedCount() {
            return this.droppedRecords.get();
        }

        long dropWarningCount() {
            return this.dropWarningsEmitted.get();
        }

        int acceptedCount() {
            return this.acceptedRecords.get();
        }

        void shutdown() {
            this.closed.set(true);
            final long spinDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100L);
            while (this.inFlightProducers.get() > 0 && System.nanoTime() < spinDeadline) {
                Thread.onSpinWait();
            }
            if (!this.writerStarted.get()) {
                return;
            }
            wakeWriter();
            try {
                if (!this.writerDone.await(SHUTDOWN_AWAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                    LOGGER.warn(
                        "GoldLeaf K4 trace writer did not finish flushing within {} ms",
                        SHUTDOWN_AWAIT_MILLIS
                    );
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.warn("Interrupted while waiting for GoldLeaf K4 trace writer shutdown", e);
            }
        }

        private void recordDrop() {
            final long totalDropped = this.droppedRecords.incrementAndGet();
            final long now = System.nanoTime();
            final long prev = this.lastDropWarnNanos.get();
            if ((prev == 0L || now - prev >= this.dropWarnIntervalNanos)
                && this.lastDropWarnNanos.compareAndSet(prev, now)) {
                this.dropWarningsEmitted.incrementAndGet();
                LOGGER.warn(
                    "GoldLeaf K4 trace queue full (capacity={}); dropped {} record(s) without blocking region tick",
                    this.queueCapacity,
                    totalDropped
                );
            }
        }

        private void wakeWriter() {
            final Thread t = this.writerThread;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }

        @SuppressWarnings("java:S2095") // out is lazily created on first record and always closed in finally
        private void writerLoop() {
            BufferedOutputStream out = null;
            try {
                while (true) {
                    boolean didWork = false;
                    final byte[] terrain = this.pendingTerrain.getAndSet(null);
                    if (terrain != null) {
                        didWork = true;
                        final Path parent = this.terrainPath.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        Files.write(this.terrainPath, terrain);
                    }
                    byte[] rec;
                    while ((rec = this.queue.poll()) != null) {
                        this.queueDepth.decrementAndGet();
                        didWork = true;
                        if (out == null) {
                            final Path parent = this.tracePath.getParent();
                            if (parent != null) {
                                Files.createDirectories(parent);
                            }
                            out = new BufferedOutputStream(Files.newOutputStream(this.tracePath), 1 << 16);
                            out.write(FILE_MAGIC);
                        }
                        out.write(rec);
                    }
                    if (this.closed.get()
                        && this.inFlightProducers.get() == 0
                        && this.queue.isEmpty()
                        && this.pendingTerrain.get() == null) {
                        break;
                    }
                    if (!didWork) {
                        LockSupport.parkNanos(WRITER_PARK_NANOS);
                    }
                }
            } catch (final IOException e) {
                LOGGER.warn("GoldLeaf K4 trace write failed; disabling trace recorder", e);
                this.closed.set(true);
                this.pendingTerrain.set(null);
                while (this.queue.poll() != null) {
                    this.queueDepth.decrementAndGet();
                }
            } finally {
                if (out != null) {
                    try (BufferedOutputStream toClose = out) {
                        toClose.flush();
                    } catch (final IOException e) {
                        LOGGER.warn("GoldLeaf K4 trace flush/close failed", e);
                    }
                }
                this.writerDone.countDown();
            }
        }
    }
}
