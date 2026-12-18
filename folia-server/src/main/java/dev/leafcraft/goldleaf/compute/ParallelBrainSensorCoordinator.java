package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.entity.ai.sensing.PlayerSensor;
import net.minecraft.world.entity.ai.sensing.SecondaryPoiSensor;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Phase-Split Read-Only parallel pre-pass for vanilla {@link Brain} sensors
 * ({@link NearestLivingEntitySensor}, {@link PlayerSensor}, {@link SecondaryPoiSensor};
 * {@code goldleaf-ADR-039}, {@code goldleaf-ADR-041}).
 *
 * <p><b>Strict thread-safety ({@code F-001}, {@code DSN-3}):</b> Worker slices execute pure
 * math over snapshotted primitive arrays and immutable region-owned {@link LevelChunk}
 * references only. Workers never invoke any Mojang {@link Sensor} method, never touch shared
 * static {@code Sensor.TARGET_CONDITIONS}, and never mutate {@link Brain} or {@code Sensing}.
 * All memory writes, {@code NearestVisibleLivingEntities} construction, and {@link PlayerSensor}
 * visibility checks commit serially on the owning {@code TickThread}. Unconsumed 1-tick slots
 * are unconditionally cleared in {@link #clearTickPrecomputedSlots()} from {@code ServerLevel#tick}'s
 * {@code finally} block ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-039, goldleaf-ADR-041, goldleaf-ADR-008
 * @trace F-001, S-002, S-004, S-005
 */
public final class ParallelBrainSensorCoordinator {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MIN_SLICE_TASKS = 8;
    private static final byte TASK_NEAREST_LIVING = 1;
    private static final byte TASK_PLAYER = 2;
    private static final byte TASK_SECONDARY_POI = 3;

    private static final ParallelBrainSensorCoordinator GLOBAL = new ParallelBrainSensorCoordinator(false, 16, null);

    @FunctionalInterface
    public interface RangeDispatcher {
        boolean dispatch(int totalWork, int minSlice, RegionReadFanOutSpi.RangeTask task);
    }

    private volatile boolean enabled;
    private volatile int minMobs;
    private final @Nullable RangeDispatcher customDispatcher;

    private final AtomicLong totalPasses = new AtomicLong();
    private final AtomicLong totalSensorsPrecomputed = new AtomicLong();
    private final AtomicLong totalFailedClosed = new AtomicLong();

    private final ThreadLocal<ThreadScratch> threadScratch = ThreadLocal.withInitial(ThreadScratch::new);

    private static final class ThreadScratch {
        // Snapshotted region LivingEntity spatial grid
        LivingEntity[] livingRefs = new LivingEntity[256];
        double[] lx = new double[256];
        double[] ly = new double[256];
        double[] lz = new double[256];
        double[] bMinX = new double[256];
        double[] bMinY = new double[256];
        double[] bMinZ = new double[256];
        double[] bMaxX = new double[256];
        double[] bMaxY = new double[256];
        double[] bMaxZ = new double[256];
        int[] entityNext = new int[256];
        int livingCount;
        double maxHalfWidth;

        // Open-addressed chunk-cell hash table (key = chunkKey, head = index into livingRefs or -1)
        long[] cellKeys = new long[512];
        int[] cellHead = new int[512];
        int cellMask = 511;

        // Snapshotted localPlayers
        Player[] playerRefs = new Player[32];
        double[] px = new double[32];
        double[] py = new double[32];
        double[] pz = new double[32];
        boolean[] pSpectator = new boolean[32];
        int playerCount;

        // Due sensor task arrays
        byte[] taskKind = new byte[128];
        Sensor<?>[] taskSensors = new Sensor<?>[128];
        int[] taskLivingIdx = new int[128];
        double[] taskFollowRange = new double[128];
        int[] taskCenterX = new int[128];
        int[] taskCenterY = new int[128];
        int[] taskCenterZ = new int[128];
        @SuppressWarnings("unchecked")
        Set<Block>[] taskSecondaryBlocks = new Set[128];
        LevelChunk[][] taskNeighborChunks = new LevelChunk[128][];
        Object[] taskOutputs = new Object[128];
        int taskCount;

        // Cleanup tracker for installed 1-tick slots
        final ArrayList<Sensor<?>> installedSensors = new ArrayList<>(128);

        void ensureLivingCapacity(final int needed) {
            if (needed <= this.livingRefs.length) {
                return;
            }
            int next = this.livingRefs.length;
            while (next < needed) {
                next <<= 1;
            }
            this.livingRefs = Arrays.copyOf(this.livingRefs, next);
            this.lx = Arrays.copyOf(this.lx, next);
            this.ly = Arrays.copyOf(this.ly, next);
            this.lz = Arrays.copyOf(this.lz, next);
            this.bMinX = Arrays.copyOf(this.bMinX, next);
            this.bMinY = Arrays.copyOf(this.bMinY, next);
            this.bMinZ = Arrays.copyOf(this.bMinZ, next);
            this.bMaxX = Arrays.copyOf(this.bMaxX, next);
            this.bMaxY = Arrays.copyOf(this.bMaxY, next);
            this.bMaxZ = Arrays.copyOf(this.bMaxZ, next);
            this.entityNext = Arrays.copyOf(this.entityNext, next);
        }

        void ensureCellCapacity(final int minBuckets) {
            if (minBuckets <= this.cellKeys.length) {
                return;
            }
            int next = this.cellKeys.length;
            while (next < minBuckets) {
                next <<= 1;
            }
            this.cellKeys = new long[next];
            this.cellHead = new int[next];
            this.cellMask = next - 1;
        }

        void ensurePlayerCapacity(final int needed) {
            if (needed <= this.playerRefs.length) {
                return;
            }
            int next = this.playerRefs.length;
            while (next < needed) {
                next <<= 1;
            }
            this.playerRefs = Arrays.copyOf(this.playerRefs, next);
            this.px = Arrays.copyOf(this.px, next);
            this.py = Arrays.copyOf(this.py, next);
            this.pz = Arrays.copyOf(this.pz, next);
            this.pSpectator = Arrays.copyOf(this.pSpectator, next);
        }

        @SuppressWarnings("unchecked")
        void ensureTaskCapacity(final int needed) {
            if (needed <= this.taskKind.length) {
                return;
            }
            int next = this.taskKind.length;
            while (next < needed) {
                next <<= 1;
            }
            this.taskKind = Arrays.copyOf(this.taskKind, next);
            this.taskSensors = Arrays.copyOf(this.taskSensors, next);
            this.taskLivingIdx = Arrays.copyOf(this.taskLivingIdx, next);
            this.taskFollowRange = Arrays.copyOf(this.taskFollowRange, next);
            this.taskCenterX = Arrays.copyOf(this.taskCenterX, next);
            this.taskCenterY = Arrays.copyOf(this.taskCenterY, next);
            this.taskCenterZ = Arrays.copyOf(this.taskCenterZ, next);
            this.taskSecondaryBlocks = Arrays.copyOf(this.taskSecondaryBlocks, next);
            this.taskNeighborChunks = Arrays.copyOf(this.taskNeighborChunks, next);
            this.taskOutputs = Arrays.copyOf(this.taskOutputs, next);
        }

        void releaseTransientRefs() {
            Arrays.fill(this.livingRefs, 0, this.livingCount, null);
            Arrays.fill(this.playerRefs, 0, this.playerCount, null);
            Arrays.fill(this.taskSensors, 0, this.taskCount, null);
            Arrays.fill(this.taskSecondaryBlocks, 0, this.taskCount, null);
            Arrays.fill(this.taskNeighborChunks, 0, this.taskCount, null);
            Arrays.fill(this.taskOutputs, 0, this.taskCount, null);
            this.livingCount = 0;
            this.playerCount = 0;
            this.taskCount = 0;
        }
    }

    public ParallelBrainSensorCoordinator(
        final boolean enabled,
        final int minMobs,
        final @Nullable RangeDispatcher customDispatcher
    ) {
        this.customDispatcher = customDispatcher;
        this.reconfigure(enabled, minMobs);
    }

    public static ParallelBrainSensorCoordinator global() {
        return GLOBAL;
    }

    public void reconfigure(final boolean enabled, final int minMobs) {
        this.enabled = enabled;
        this.minMobs = Math.max(4, minMobs);
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long totalPasses() {
        return this.totalPasses.get();
    }

    public long totalSensorsPrecomputed() {
        return this.totalSensorsPrecomputed.get();
    }

    public long totalFailedClosed() {
        return this.totalFailedClosed.get();
    }

    /**
     * Runs one Phase-Split Read-Only parallel Brain sensor pre-pass for the current region tick.
     *
     * @return number of due sensors whose pure-math pre-results were installed for this tick
     */
    public int runPrePass(final @Nullable ServerLevel level, final @Nullable RegionizedWorldData worldData) {
        if (!this.enabled || level == null || worldData == null) {
            return 0;
        }
        if (this.customDispatcher == null
            && !RegionReadFanOutSpi.isFanOutActive(level, Math.max(this.minMobs, worldData.getEntityCount()))) {
            return 0;
        }

        final ThreadScratch ts = this.threadScratch.get();
        this.clearInstalledSensors(ts);
        ts.livingCount = 0;
        ts.playerCount = 0;
        ts.taskCount = 0;
        ts.maxHalfWidth = 0.0D;

        boolean needLivingGrid = false;
        boolean needPlayers = false;
        int dueBrainMobs = 0;

        try {
            // Serial TickThread snapshot (F-001): capture loaded LivingEntities + collect due sensors
            final int loadedLivingCount = worldData.goldleaf$getLoadedLivingEntityCount();
            final LivingEntity[] loadedLivingRaw = loadedLivingCount > 0 ? worldData.goldleaf$getLoadedLivingEntitiesRaw() : null;
            if (loadedLivingRaw != null) {
                for (int li = 0; li < loadedLivingCount; li++) {
                    final LivingEntity living = loadedLivingRaw[li];
                    if (living == null || !living.isAlive() || living.isRemoved()) {
                        continue;
                    }
                    final int idx = ts.livingCount++;
                    ts.ensureLivingCapacity(ts.livingCount);
                    ts.livingRefs[idx] = living;
                    final double x = living.getX();
                    final double y = living.getY();
                    final double z = living.getZ();
                    ts.lx[idx] = x;
                    ts.ly[idx] = y;
                    ts.lz[idx] = z;
                    final AABB box = living.getBoundingBox();
                    ts.bMinX[idx] = box.minX;
                    ts.bMinY[idx] = box.minY;
                    ts.bMinZ[idx] = box.minZ;
                    ts.bMaxX[idx] = box.maxX;
                    ts.bMaxY[idx] = box.maxY;
                    ts.bMaxZ[idx] = box.maxZ;
                    final double hw = Math.max(
                        Math.max(box.maxX - x, x - box.minX),
                        Math.max(box.maxZ - z, z - box.minZ)
                    );
                    if (hw > ts.maxHalfWidth) {
                        ts.maxHalfWidth = hw;
                    }

                    // Never force-materialize lazy empty Brains on non-Brain mobs (ADR-037)
                    final Brain<?> brain = living.goldleaf$getBrainIfInitialized();
                    if (brain == null) {
                        continue;
                    }
                    final Collection<? extends Sensor<?>> sensors = brain.goldleaf$getSensors();
                    if (sensors.isEmpty()) {
                        continue;
                    }
                    boolean mobHasDueSensor = false;
                    for (final Sensor<?> sensor : sensors) {
                        if (!sensor.goldleaf$isDueThisTick()) {
                            continue;
                        }
                        final Class<?> sCls = sensor.getClass();
                        if (sCls == NearestLivingEntitySensor.class) {
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_NEAREST_LIVING;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskFollowRange[t] = living.getAttributeValue(Attributes.FOLLOW_RANGE);
                            ts.taskOutputs[t] = null;
                            needLivingGrid = true;
                            mobHasDueSensor = true;
                        } else if (sCls == PlayerSensor.class) {
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_PLAYER;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskFollowRange[t] = living.getAttributeValue(Attributes.FOLLOW_RANGE);
                            ts.taskOutputs[t] = null;
                            needPlayers = true;
                            mobHasDueSensor = true;
                        } else if (sCls == SecondaryPoiSensor.class && living instanceof Villager villager) {
                            final Set<Block> secondaryPoi = villager.getVillagerData().profession().value().secondaryPoi();
                            if (secondaryPoi.isEmpty()) {
                                continue;
                            }
                            final BlockPos center = villager.blockPosition();
                            final int baseCx = center.getX() >> 4;
                            final int baseCz = center.getZ() >> 4;
                            final LevelChunk[] chunks = new LevelChunk[9];
                            boolean allLoadedOwned = true;
                            for (int dz = -1; dz <= 1 && allLoadedOwned; dz++) {
                                for (int dx = -1; dx <= 1; dx++) {
                                    final int cx = baseCx + dx;
                                    final int cz = baseCz + dz;
                                    if (!TickThread.isTickThreadFor(level, cx, cz)) {
                                        allLoadedOwned = false;
                                        break;
                                    }
                                    final ChunkAccess ca = level.getChunkIfLoadedImmediately(cx, cz);
                                    if (!(ca instanceof LevelChunk lc)) {
                                        allLoadedOwned = false;
                                        break;
                                    }
                                    chunks[(dz + 1) * 3 + (dx + 1)] = lc;
                                }
                            }
                            if (!allLoadedOwned) {
                                continue;
                            }
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_SECONDARY_POI;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskCenterX[t] = center.getX();
                            ts.taskCenterY[t] = center.getY();
                            ts.taskCenterZ[t] = center.getZ();
                            ts.taskSecondaryBlocks[t] = secondaryPoi;
                            ts.taskNeighborChunks[t] = chunks;
                            ts.taskOutputs[t] = null;
                            mobHasDueSensor = true;
                        }
                    }
                    if (mobHasDueSensor) {
                        dueBrainMobs++;
                    }
                }
            } else {
                for (final Entity entity : worldData.getLoadedEntities()) {
                    if (!(entity instanceof LivingEntity living) || !living.isAlive() || living.isRemoved()) {
                        continue;
                    }
                    final int idx = ts.livingCount++;
                    ts.ensureLivingCapacity(ts.livingCount);
                    ts.livingRefs[idx] = living;
                    final double x = living.getX();
                    final double y = living.getY();
                    final double z = living.getZ();
                    ts.lx[idx] = x;
                    ts.ly[idx] = y;
                    ts.lz[idx] = z;
                    final AABB box = living.getBoundingBox();
                    ts.bMinX[idx] = box.minX;
                    ts.bMinY[idx] = box.minY;
                    ts.bMinZ[idx] = box.minZ;
                    ts.bMaxX[idx] = box.maxX;
                    ts.bMaxY[idx] = box.maxY;
                    ts.bMaxZ[idx] = box.maxZ;
                    final double hw = Math.max(
                        Math.max(box.maxX - x, x - box.minX),
                        Math.max(box.maxZ - z, z - box.minZ)
                    );
                    if (hw > ts.maxHalfWidth) {
                        ts.maxHalfWidth = hw;
                    }
                    final Brain<?> brain = living.goldleaf$getBrainIfInitialized();
                    if (brain == null) {
                        continue;
                    }
                    final Collection<? extends Sensor<?>> sensors = brain.goldleaf$getSensors();
                    if (sensors.isEmpty()) {
                        continue;
                    }
                    boolean mobHasDueSensor = false;
                    for (final Sensor<?> sensor : sensors) {
                        if (!sensor.goldleaf$isDueThisTick()) {
                            continue;
                        }
                        final Class<?> sCls = sensor.getClass();
                        if (sCls == NearestLivingEntitySensor.class) {
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_NEAREST_LIVING;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskFollowRange[t] = living.getAttributeValue(Attributes.FOLLOW_RANGE);
                            ts.taskOutputs[t] = null;
                            needLivingGrid = true;
                            mobHasDueSensor = true;
                        } else if (sCls == PlayerSensor.class) {
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_PLAYER;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskFollowRange[t] = living.getAttributeValue(Attributes.FOLLOW_RANGE);
                            ts.taskOutputs[t] = null;
                            needPlayers = true;
                            mobHasDueSensor = true;
                        } else if (sCls == SecondaryPoiSensor.class && living instanceof Villager villager) {
                            final Set<Block> secondaryPoi = villager.getVillagerData().profession().value().secondaryPoi();
                            if (secondaryPoi.isEmpty()) {
                                continue;
                            }
                            final BlockPos center = villager.blockPosition();
                            final int baseCx = center.getX() >> 4;
                            final int baseCz = center.getZ() >> 4;
                            final LevelChunk[] chunks = new LevelChunk[9];
                            boolean allLoadedOwned = true;
                            for (int dz = -1; dz <= 1 && allLoadedOwned; dz++) {
                                for (int dx = -1; dx <= 1; dx++) {
                                    final int cx = baseCx + dx;
                                    final int cz = baseCz + dz;
                                    if (!TickThread.isTickThreadFor(level, cx, cz)) {
                                        allLoadedOwned = false;
                                        break;
                                    }
                                    final ChunkAccess ca = level.getChunkIfLoadedImmediately(cx, cz);
                                    if (!(ca instanceof LevelChunk lc)) {
                                        allLoadedOwned = false;
                                        break;
                                    }
                                    chunks[(dz + 1) * 3 + (dx + 1)] = lc;
                                }
                            }
                            if (!allLoadedOwned) {
                                continue;
                            }
                            final int t = ts.taskCount++;
                            ts.ensureTaskCapacity(ts.taskCount);
                            ts.taskKind[t] = TASK_SECONDARY_POI;
                            ts.taskSensors[t] = sensor;
                            ts.taskLivingIdx[t] = idx;
                            ts.taskCenterX[t] = center.getX();
                            ts.taskCenterY[t] = center.getY();
                            ts.taskCenterZ[t] = center.getZ();
                            ts.taskSecondaryBlocks[t] = secondaryPoi;
                            ts.taskNeighborChunks[t] = chunks;
                            ts.taskOutputs[t] = null;
                            mobHasDueSensor = true;
                        }
                    }
                    if (mobHasDueSensor) {
                        dueBrainMobs++;
                    }
                }
            }

            final int taskCount = ts.taskCount;
            if (dueBrainMobs < this.minMobs || taskCount < MIN_SLICE_TASKS) {
                return 0;
            }

            if (needLivingGrid) {
                buildLivingSpatialGrid(ts);
            }
            if (needPlayers) {
                final List<ServerPlayer> localPlayers = worldData.getLocalPlayers();
                final int pLen = localPlayers.size();
                ts.ensurePlayerCapacity(pLen);
                for (int i = 0; i < pLen; i++) {
                    final ServerPlayer sp = localPlayers.get(i);
                    ts.playerRefs[i] = sp;
                    ts.px[i] = sp.getX();
                    ts.py[i] = sp.getY();
                    ts.pz[i] = sp.getZ();
                    ts.pSpectator[i] = sp.isSpectator();
                }
                ts.playerCount = pLen;
            }

            final ResourceKey<Level> dimension = level.dimension();
            final int minY = level.getMinY();
            final int maxYExclusive = minY + level.getHeight();

            // Parallel strictly read-only pure-math fan-out (F-001, DSN-3; zero Mojang Sensor/Brain/Sensing calls)
            final RegionReadFanOutSpi.RangeTask worker = (start, end) -> {
                for (int t = start; t < end; t++) {
                    final byte kind = ts.taskKind[t];
                    if (kind == TASK_NEAREST_LIVING) {
                        ts.taskOutputs[t] = queryLivingSpatialGrid(ts, ts.taskLivingIdx[t], ts.taskFollowRange[t]);
                    } else if (kind == TASK_PLAYER) {
                        ts.taskOutputs[t] = queryPlayerDistanceList(ts, ts.taskLivingIdx[t], ts.taskFollowRange[t]);
                    } else if (kind == TASK_SECONDARY_POI) {
                        ts.taskOutputs[t] = scanSecondaryPoiNeighborhood(
                            dimension,
                            ts.taskCenterX[t],
                            ts.taskCenterY[t],
                            ts.taskCenterZ[t],
                            minY,
                            maxYExclusive,
                            ts.taskSecondaryBlocks[t],
                            ts.taskNeighborChunks[t]
                        );
                    }
                }
            };

            final boolean ok = this.customDispatcher != null
                ? this.customDispatcher.dispatch(taskCount, MIN_SLICE_TASKS, worker)
                : RegionReadFanOutSpi.dispatchRange(taskCount, MIN_SLICE_TASKS, worker);
            if (!ok) {
                this.totalFailedClosed.incrementAndGet();
                return 0;
            }

            // Serial TickThread commit (F-001): install 1-tick precomputed sensor results
            final long gameTime = level.getGameTime();
            int installed = 0;
            for (int t = 0; t < taskCount; t++) {
                final Object out = ts.taskOutputs[t];
                if (out == null) {
                    continue;
                }
                final Sensor<?> sensor = ts.taskSensors[t];
                if (sensor instanceof NearestLivingEntitySensor<?> nles) {
                    @SuppressWarnings("unchecked")
                    final List<LivingEntity> list = (List<LivingEntity>) out;
                    nles.goldleaf$installPrecomputed(gameTime, list);
                    ts.installedSensors.add(sensor);
                    installed++;
                } else if (sensor instanceof PlayerSensor ps) {
                    @SuppressWarnings("unchecked")
                    final List<Player> list = (List<Player>) out;
                    ps.goldleaf$installPrecomputed(gameTime, list);
                    ts.installedSensors.add(sensor);
                    installed++;
                } else if (sensor instanceof SecondaryPoiSensor sps) {
                    @SuppressWarnings("unchecked")
                    final List<GlobalPos> list = (List<GlobalPos>) out;
                    sps.goldleaf$installPrecomputed(gameTime, list);
                    ts.installedSensors.add(sensor);
                    installed++;
                }
            }

            this.totalPasses.incrementAndGet();
            this.totalSensorsPrecomputed.addAndGet(installed);
            return installed;
        } catch (final Throwable t) {
            this.totalFailedClosed.incrementAndGet();
            this.clearInstalledSensors(ts);
            LOGGER.warn("[GoldLeafParallelSensors] Sensor pre-pass failed; failing closed to vanilla serial tick", t);
            return 0;
        } finally {
            ts.releaseTransientRefs();
        }
    }

    /**
     * Unconditionally clears any unconsumed 1-tick precomputed sensor slots after
     * {@code forEachTickingEntity} completes ({@code S-002}).
     */
    public void clearTickPrecomputedSlots() {
        final ThreadScratch ts = this.threadScratch.get();
        this.clearInstalledSensors(ts);
    }

    public void shutdown() {
        this.enabled = false;
        this.threadScratch.remove();
        final long passes = this.totalPasses.get();
        if (passes > 0L || this.totalFailedClosed.get() > 0L) {
            LOGGER.info(
                "[GoldLeafParallelSensors] shutdown stats: passes={} sensorsPrecomputed={} failedClosed={}",
                passes,
                this.totalSensorsPrecomputed.get(),
                this.totalFailedClosed.get()
            );
        }
    }

    private void clearInstalledSensors(final ThreadScratch ts) {
        final ArrayList<Sensor<?>> list = ts.installedSensors;
        for (int i = 0, len = list.size(); i < len; i++) {
            final Sensor<?> sensor = list.get(i);
            if (sensor instanceof NearestLivingEntitySensor<?> nles) {
                nles.goldleaf$clearPrecomputed();
            } else if (sensor instanceof PlayerSensor ps) {
                ps.goldleaf$clearPrecomputed();
            } else if (sensor instanceof SecondaryPoiSensor sps) {
                sps.goldleaf$clearPrecomputed();
            }
        }
        list.clear();
    }

    private static void buildLivingSpatialGrid(final ThreadScratch ts) {
        final int n = ts.livingCount;
        int buckets = 64;
        while (buckets < n * 2) {
            buckets <<= 1;
        }
        ts.ensureCellCapacity(buckets);
        Arrays.fill(ts.cellKeys, Long.MIN_VALUE);
        Arrays.fill(ts.cellHead, -1);
        final int mask = ts.cellMask;
        final long[] keys = ts.cellKeys;
        final int[] head = ts.cellHead;
        final int[] next = ts.entityNext;

        for (int i = 0; i < n; i++) {
            final int cx = Mth.floor(ts.lx[i]) >> 4;
            final int cz = Mth.floor(ts.lz[i]) >> 4;
            final long key = CoordinateUtils.getChunkKey(cx, cz);
            int slot = mixChunkKey(key) & mask;
            while (true) {
                final long existing = keys[slot];
                if (existing == Long.MIN_VALUE) {
                    keys[slot] = key;
                    next[i] = -1;
                    head[slot] = i;
                    break;
                }
                if (existing == key) {
                    next[i] = head[slot];
                    head[slot] = i;
                    break;
                }
                slot = (slot + 1) & mask;
            }
        }
    }

    private static int mixChunkKey(final long key) {
        long h = key * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 32);
        return (int) h;
    }

    /**
     * Pure-math AABB query + exact {@code distanceToSqr} ascending sort matching
     * {@link NearestLivingEntitySensor} bit-for-bit.
     */
    static ArrayList<LivingEntity> queryLivingSpatialGrid(
        final ThreadScratch ts,
        final int bodyIdx,
        final double followRange
    ) {
        final double bx = ts.lx[bodyIdx];
        final double by = ts.ly[bodyIdx];
        final double bz = ts.lz[bodyIdx];
        final double qMinX = ts.bMinX[bodyIdx] - followRange;
        final double qMinY = ts.bMinY[bodyIdx] - followRange;
        final double qMinZ = ts.bMinZ[bodyIdx] - followRange;
        final double qMaxX = ts.bMaxX[bodyIdx] + followRange;
        final double qMaxY = ts.bMaxY[bodyIdx] + followRange;
        final double qMaxZ = ts.bMaxZ[bodyIdx] + followRange;

        final double pad = ts.maxHalfWidth + 1.0E-4D;
        final int minCx = Mth.floor(qMinX - pad) >> 4;
        final int maxCx = Mth.floor(qMaxX + pad) >> 4;
        final int minCz = Mth.floor(qMinZ - pad) >> 4;
        final int maxCz = Mth.floor(qMaxZ + pad) >> 4;

        final long[] keys = ts.cellKeys;
        final int[] head = ts.cellHead;
        final int[] next = ts.entityNext;
        final int mask = ts.cellMask;

        final ArrayList<LivingEntity> result = new ArrayList<>(16);
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final long key = CoordinateUtils.getChunkKey(cx, cz);
                int slot = mixChunkKey(key) & mask;
                int eIdx = -1;
                while (true) {
                    final long existing = keys[slot];
                    if (existing == Long.MIN_VALUE) {
                        break;
                    }
                    if (existing == key) {
                        eIdx = head[slot];
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                while (eIdx >= 0) {
                    if (eIdx != bodyIdx
                        && ts.bMaxX[eIdx] > qMinX && ts.bMinX[eIdx] < qMaxX
                        && ts.bMaxY[eIdx] > qMinY && ts.bMinY[eIdx] < qMaxY
                        && ts.bMaxZ[eIdx] > qMinZ && ts.bMinZ[eIdx] < qMaxZ) {
                        result.add(ts.livingRefs[eIdx]);
                    }
                    eIdx = next[eIdx];
                }
            }
        }
        if (result.size() > 1) {
            result.sort((a, b) -> Double.compare(
                distSq(a.getX(), a.getY(), a.getZ(), bx, by, bz),
                distSq(b.getX(), b.getY(), b.getZ(), bx, by, bz)
            ));
        }
        return result;
    }

    private static double distSq(
        final double ax,
        final double ay,
        final double az,
        final double bx,
        final double by,
        final double bz
    ) {
        final double dx = ax - bx;
        final double dy = ay - by;
        final double dz = az - bz;
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * Pure-math spectator + Euclidean range filter + ascending {@code distanceToSqr} sort
     * matching {@link PlayerSensor} bit-for-bit without touching {@code Sensor.TARGET_CONDITIONS}.
     */
    static ArrayList<Player> queryPlayerDistanceList(
        final ThreadScratch ts,
        final int bodyIdx,
        final double followRange
    ) {
        final double bx = ts.lx[bodyIdx];
        final double by = ts.ly[bodyIdx];
        final double bz = ts.lz[bodyIdx];
        final double rangeSq = followRange * followRange;
        final int pCount = ts.playerCount;
        final ArrayList<Player> result = new ArrayList<>(Math.min(4, pCount));
        for (int p = 0; p < pCount; p++) {
            if (ts.pSpectator[p]) {
                continue;
            }
            final double dx = ts.px[p] - bx;
            final double dy = ts.py[p] - by;
            final double dz = ts.pz[p] - bz;
            if (dx * dx + dy * dy + dz * dz < rangeSq) {
                result.add(ts.playerRefs[p]);
            }
        }
        if (result.size() > 1) {
            result.sort((a, b) -> Double.compare(
                distSq(a.getX(), a.getY(), a.getZ(), bx, by, bz),
                distSq(b.getX(), b.getY(), b.getZ(), bx, by, bz)
            ));
        }
        return result;
    }

    /**
     * Pure read-only {@code 9x5x9} block scan over snapshotted region-owned {@link LevelChunk}s
     * matching {@link SecondaryPoiSensor} bit-for-bit.
     */
    static ArrayList<GlobalPos> scanSecondaryPoiNeighborhood(
        final ResourceKey<Level> dimension,
        final int centerX,
        final int centerY,
        final int centerZ,
        final int minY,
        final int maxYExclusive,
        final Set<Block> secondaryPoi,
        final LevelChunk[] chunks3x3
    ) {
        final int baseCx = centerX >> 4;
        final int baseCz = centerZ >> 4;
        final ArrayList<GlobalPos> jobSites = new ArrayList<>(4);
        for (int dx = -4; dx <= 4; dx++) {
            final int bx = centerX + dx;
            final int chunkDx = (bx >> 4) - baseCx + 1;
            for (int dy = -2; dy <= 2; dy++) {
                final int by = centerY + dy;
                if (by < minY || by >= maxYExclusive) {
                    continue;
                }
                for (int dz = -4; dz <= 4; dz++) {
                    final int bz = centerZ + dz;
                    final int chunkDz = (bz >> 4) - baseCz + 1;
                    final LevelChunk chunk = chunks3x3[chunkDz * 3 + chunkDx];
                    if (chunk != null && secondaryPoi.contains(chunk.getBlockState(bx, by, bz).getBlock())) {
                        jobSites.add(GlobalPos.of(dimension, new BlockPos(bx, by, bz)));
                    }
                }
            }
        }
        return jobSites;
    }
}
