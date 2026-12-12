package dev.leafcraft.goldleaf.compute;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tier-2 Hybrid {@code K4} ({@code INT8} MLP + {@code A*} stuck-fallback) path planner
 * ({@code goldleaf-ADR-035} §2.4, §2.6).
 *
 * <p>Executes exclusively on the owning Folia region thread ({@code F-001}). Extracts the
 * 32-byte {@code Model S} feature vector directly from loaded chunk sections (zero
 * {@code PathNavigationRegion} or {@code BinaryHeap} allocation), evaluates up to
 * {@code entity-k4-max-horizon} steps via Tier-1 C11 FFM ({@code ~0.5 us}/step), and
 * validates every emitted {@link Node} against actual walkable floor/feet/head blocks and
 * diagonal corner clearance ({@code S-001}). Any stall, wall, farm-exempt mob, or unreachable
 * prediction falls back cleanly to exact vanilla {@code PathFinder.findPath()}.</p>
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-008, goldleaf-ADR-028, goldleaf-ADR-029
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class K4PathPlanner {

    private static final Logger LOGGER = LoggerFactory.getLogger(K4PathPlanner.class);

    private static final int[] ACTION_DX = {-1, 0, 1, -1, 0, 1, -1, 0, 1};
    private static final int[] ACTION_DZ = {-1, -1, -1, 0, 0, 0, 1, 1, 1};
    private static final int[] SCAN_DY = {0, 1, -1, 2, -2};

    // Pre-quantized int8 lookup tables matching scripts/train_k4_path_mlp.py bit-for-bit:
    // pf: -128 -> -127; dy in [-2..2] -> clamp(round(clamp(0.35 + dy*0.25, -0.5, 1.0) * 127), -127, 127)
    // dy=-2 -> -0.15 -> -19; dy=-1 -> 0.10 -> 13; dy=0 -> 0.35 -> 44; dy=1 -> 0.60 -> 76; dy=2 -> 0.85 -> 108
    private static final byte[] PF_DY_I8_LUT = {-19, 13, 44, 76, 108};
    // pt: 0(open)->-127, 1(solid)->127, 2(fence)->76, 3(fluid)->102, 4(partial)->25
    private static final byte[] PT_I8_LUT = {-127, 127, 76, 102, 25};

    private static final AtomicLong TOTAL_K4_CALLS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_HITS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_FARM_EXEMPTS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_STUCK_FALLBACKS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_BLOCKED_FALLBACKS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_STEPS_EMITTED = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_CPU_SIMD_EVALS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_GPU_EVALS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_NPU_EVALS = new AtomicLong(0L);
    private static final AtomicLong TOTAL_K4_JAVA_EVALS = new AtomicLong(0L);

    private static final ConcurrentHashMap<Thread, ThreadScratch> ALL_SCRATCH = new ConcurrentHashMap<>();
    private static final ThreadLocal<ThreadScratch> SCRATCH = ThreadLocal.withInitial(() -> {
        final ThreadScratch s = new ThreadScratch();
        ALL_SCRATCH.put(Thread.currentThread(), s);
        return s;
    });

    private static final class ThreadScratch implements AutoCloseable {
        final Arena arena;
        final MemorySegment x32Seg;
        final MemorySegment outPacked1Seg;
        final byte[] fallbackX32 = new byte[32];
        final int[] fallbackOut1 = new int[1];
        final byte[] patchFloor = new byte[9];
        final byte[] patchType = new byte[9];
        final BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        @Nullable K4Int8BatchDispatcher batchDispatcher;
        boolean closed;

        ThreadScratch() {
            this.arena = Arena.ofShared();
            this.x32Seg = this.arena.allocate(32L, 32L);
            this.outPacked1Seg = this.arena.allocate(4L, 4L);
        }

        K4Int8BatchDispatcher getOrCreateDispatcher(final int minSamples, final int dIn, final int dOut) {
            if (this.batchDispatcher == null || this.batchDispatcher.isClosed()
                || minSamples > this.batchDispatcher.maxSamples()) {
                if (this.batchDispatcher != null) {
                    this.batchDispatcher.close();
                }
                final int cap = Math.max(256, minSamples);
                this.batchDispatcher = new K4Int8BatchDispatcher(cap, Math.max(32, dIn), Math.max(64, dOut));
            }
            return this.batchDispatcher;
        }

        @Override
        public void close() {
            if (!this.closed) {
                this.closed = true;
                if (this.batchDispatcher != null) {
                    this.batchDispatcher.close();
                    this.batchDispatcher = null;
                }
                this.arena.close();
            }
        }
    }

    private K4PathPlanner() {
    }

    public static long totalCalls() {
        return TOTAL_K4_CALLS.get();
    }

    public static long totalHits() {
        return TOTAL_K4_HITS.get();
    }

    public static long totalFarmExempts() {
        return TOTAL_K4_FARM_EXEMPTS.get();
    }

    public static long totalStuckFallbacks() {
        return TOTAL_K4_STUCK_FALLBACKS.get();
    }

    public static long totalBlockedFallbacks() {
        return TOTAL_K4_BLOCKED_FALLBACKS.get();
    }

    public static long totalStepsEmitted() {
        return TOTAL_K4_STEPS_EMITTED.get();
    }

    public static long totalCpuSimdEvals() {
        return TOTAL_K4_CPU_SIMD_EVALS.get();
    }

    public static long totalGpuEvals() {
        return TOTAL_K4_GPU_EVALS.get();
    }

    public static long totalNpuEvals() {
        return TOTAL_K4_NPU_EVALS.get();
    }

    public static long totalJavaEvals() {
        return TOTAL_K4_JAVA_EVALS.get();
    }

    public static String activeInt8TierName() {
        if (K4Int8BatchDispatcher.hasExecutableNpuBackend()) {
            return K4Int8BatchDispatcher.ResolvedTier.NPU_XDNA_OR_INTEL_OR_COREML.name();
        }
        return K4Int8BatchDispatcher.detectNativeCpuInt8Tier().name();
    }

    /**
     * Evaluates a region-level batch of {@code sampleCount} {@code K4} feature vectors through the
     * thread-confined {@link K4Int8BatchDispatcher}, honoring {@code entities.advanced.k4-backend}
     * (or an explicit {@code backendOverride}) and recording per-tier telemetry ({@code S-002}).
     */
    public static K4Int8BatchDispatcher.DispatchResult evalBatchForRegion(
        final K4PathMlpModel model,
        final byte[] xIn,
        final int sampleCount,
        final boolean packedMode,
        final int[] outInts,
        final @Nullable String backendOverride
    ) {
        final String pref = backendOverride != null && !backendOverride.isBlank()
            ? backendOverride
            : GoldLeafWorkloadArbiter.global().currentPolicy().entityK4Backend();
        final ThreadScratch sc = SCRATCH.get();
        final K4Int8BatchDispatcher dispatcher = sc.getOrCreateDispatcher(sampleCount, model.dIn(), model.dOut());
        final K4Int8BatchDispatcher.DispatchResult res = dispatcher.evalBatch(
            K4Int8BatchDispatcher.WorkloadClass.DENSE_INT8_K4_MLP,
            model,
            xIn,
            sampleCount,
            packedMode,
            outInts,
            pref
        );
        recordTierTelemetry(res.executedTier(), sampleCount);
        return res;
    }

    private static void recordTierTelemetry(final K4Int8BatchDispatcher.ResolvedTier tier, final int count) {
        switch (tier) {
            case NPU_XDNA_OR_INTEL_OR_COREML -> TOTAL_K4_NPU_EVALS.addAndGet(count);
            case GPU_OPENCL, GPU_VULKAN -> TOTAL_K4_GPU_EVALS.addAndGet(count);
            case JAVA_FALLBACK -> TOTAL_K4_JAVA_EVALS.addAndGet(count);
            default -> TOTAL_K4_CPU_SIMD_EVALS.addAndGet(count);
        }
    }

    static int evalStepPacked(
        final K4PathMlpModel model,
        final ThreadScratch sc,
        final String k4Backend
    ) {
        // Fast zero-copy FFM path for single-step CPU/auto evaluation (zero extra copy or dispatch overhead).
        if ("auto".equals(k4Backend) || "cpu".equals(k4Backend) || "vnni".equals(k4Backend)) {
            if (!model.isClosed() && model.evalNativeC11(sc.x32Seg, null, sc.outPacked1Seg, 1)) {
                TOTAL_K4_CPU_SIMD_EVALS.incrementAndGet();
                return sc.outPacked1Seg.get(ValueLayout.JAVA_INT_UNALIGNED, 0L);
            }
            MemorySegment.copy(sc.x32Seg, ValueLayout.JAVA_BYTE, 0L, sc.fallbackX32, 0, model.dIn());
            model.evalJava(sc.fallbackX32, 1, null, sc.fallbackOut1);
            TOTAL_K4_JAVA_EVALS.incrementAndGet();
            return sc.fallbackOut1[0];
        }
        // Explicit backend routing (vulkan | gpu | npu | java) via K4Int8BatchDispatcher.
        MemorySegment.copy(sc.x32Seg, ValueLayout.JAVA_BYTE, 0L, sc.fallbackX32, 0, model.dIn());
        final K4Int8BatchDispatcher dispatcher = sc.getOrCreateDispatcher(1, model.dIn(), model.dOut());
        final K4Int8BatchDispatcher.DispatchResult res = dispatcher.evalBatch(
            K4Int8BatchDispatcher.WorkloadClass.DENSE_INT8_K4_MLP,
            model,
            sc.fallbackX32,
            1,
            true,
            sc.fallbackOut1,
            k4Backend
        );
        recordTierTelemetry(res.executedTier(), 1);
        return sc.fallbackOut1[0];
    }

    public static void shutdownAll() {
        for (final ThreadScratch s : ALL_SCRATCH.values()) {
            try {
                s.close();
            } catch (final Throwable t) {
                LOGGER.warn("[GoldLeaf-K4 S-004] Failed closing thread-local K4 scratch arena during shutdown", t);
            }
        }
        ALL_SCRATCH.clear();
        SCRATCH.remove();
        K4PathMlpModel.shutdownGlobal();
    }

    /**
     * Attempts to generate a short, block-validated {@link Path} using Tier-2 Hybrid {@code K4}
     * ({@code INT8} MLP + {@code A*} stuck-fallback).
     *
     * <p>Returns {@code null} whenever the mob is ineligible, farm-exempt, stuck, or blocked so
     * {@link PathNavigation#createPath} immediately falls through to exact vanilla {@code A*}.</p>
     */
    public static @Nullable Path tryCreatePath(
        final PathNavigation nav,
        final Level level,
        final Mob mob,
        final BlockPos fromPos,
        final Set<BlockPos> targets,
        final @Nullable Entity targetEntity,
        final int reachRange,
        final int navTick
    ) {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = GoldLeafWorkloadArbiter.global().currentPolicy();
        if (!policy.entityK4PathEnabled()) {
            return null;
        }
        if (!(nav instanceof GroundPathNavigation) || targets.isEmpty() || targets.size() > 8) {
            return null;
        }
        final boolean multiTarget = targets.size() > 1;
        if (!"always".equals(policy.entityK4Mode()) && !EntitySlabTickCoordinator.isRegionK4OverflowActive()) {
            return null;
        }
        if (navTick < nav.goldleafK4FallbackUntilTick) {
            return null;
        }
        if (mob.isInWater() || mob.isInLava() || !mob.onGround()) {
            return null;
        }
        if (reachRange > 4) {
            return null;
        }

        TOTAL_K4_CALLS.incrementAndGet();

        if (policy.entityK4FarmExempt() && EntityOverflowGovernor.isFarmExempt(mob)) {
            TOTAL_K4_FARM_EXEMPTS.incrementAndGet();
            return null;
        }

        final BlockPos goal = selectNearestTarget(fromPos, targets);
        if (goal == null) {
            return null;
        }
        final int gx = goal.getX();
        final int gy = goal.getY();
        final int gz = goal.getZ();
        final int startX = fromPos.getX();
        final int startY = fromPos.getY();
        final int startZ = fromPos.getZ();

        if (Math.abs(gy - startY) > 6) {
            return null;
        }

        final long goalLong = goal.asLong();
        final int dx0 = gx - startX;
        final int dy0 = gy - startY;
        final int dz0 = gz - startZ;
        final int curDistSq = dx0 * dx0 + dy0 * dy0 + dz0 * dz0;

        // Already within reach range: trivial 1-node path.
        if (Math.abs(dx0) <= reachRange && Math.abs(dz0) <= reachRange && Math.abs(dy0) <= 1) {
            final ArrayList<Node> nodes = new ArrayList<>(1);
            nodes.add(new Node(startX, startY, startZ));
            TOTAL_K4_HITS.incrementAndGet();
            return new Path(nodes, goal, true);
        }

        // Per-navigation stuck detection: if mob isn't closing distance to the same goal across
        // 2 consecutive K4 replans (or hits a wall), hand off to exact vanilla A* for cooldown ticks.
        if (goalLong == nav.goldleafK4LastGoalLong) {
            if (curDistSq >= nav.goldleafK4LastDistSq || mob.horizontalCollision) {
                nav.goldleafK4StuckCount++;
                if (nav.goldleafK4StuckCount >= 2) {
                    nav.goldleafK4FallbackUntilTick = navTick + policy.entityK4StuckCooldownTicks();
                    nav.goldleafK4StuckCount = 0;
                    TOTAL_K4_STUCK_FALLBACKS.incrementAndGet();
                    return null;
                }
            } else {
                nav.goldleafK4StuckCount = 0;
                nav.goldleafK4LastDistSq = curDistSq;
            }
        } else {
            nav.goldleafK4LastGoalLong = goalLong;
            nav.goldleafK4LastDistSq = curDistSq;
            nav.goldleafK4StuckCount = 0;
        }

        final K4PathMlpModel model = K4PathMlpModel.getLoadedOrScheduleAsync(policy.entityK4WeightsPath());
        if (model == null || model.isClosed()) {
            return null;
        }

        final ThreadScratch sc = SCRATCH.get();
        if (sc.closed) {
            return null;
        }

        final int arch = classifyArchetype(mob);
        final byte isVillI8 = arch == 0 ? (byte) 127 : (byte) -127;
        final byte isHostileI8 = (arch >= 1 && arch <= 3) ? (byte) 127 : (byte) -127;
        final byte isPassiveI8 = (arch >= 4 && arch <= 6) ? (byte) 127 : (byte) -127;
        final byte hasTentI8 = targetEntity != null ? (byte) 127 : (byte) -127;
        final byte horizColI8 = mob.horizontalCollision ? (byte) 127 : (byte) -127;
        final double yawRad = Math.toRadians(mob.getYRot());
        final byte sinYawI8 = quantizeUnit(Math.sin(yawRad));
        final byte cosYawI8 = quantizeUnit(Math.cos(yawRad));

        final int maxHorizon = multiTarget ? Math.max(policy.entityK4MaxHorizon(), 16) : policy.entityK4MaxHorizon();
        final ArrayList<Node> nodes = new ArrayList<>(maxHorizon + 1);
        nodes.add(new Node(startX, startY, startZ));

        int curX = startX;
        int curY = startY;
        int curZ = startZ;
        int prevX = Integer.MIN_VALUE;
        int prevZ = Integer.MIN_VALUE;
        boolean reached = false;

        int cachedChunkX = Integer.MIN_VALUE;
        int cachedChunkZ = Integer.MIN_VALUE;
        ChunkAccess cachedChunk = null;

        for (int step = 0; step < maxHorizon; step++) {
            final int gdx = gx - curX;
            final int gdy = gy - curY;
            final int gdz = gz - curZ;
            if (Math.abs(gdx) <= reachRange && Math.abs(gdz) <= reachRange && Math.abs(gdy) <= 1) {
                reached = true;
                break;
            }

            // Sample 3x3 local passability patch directly from loaded chunks (zero PathNavigationRegion).
            int pIdx = 0;
            for (int dz = -1; dz <= 1; dz++) {
                final int cz = curZ + dz;
                final int chunkZ = cz >> 4;
                for (int dx = -1; dx <= 1; dx++) {
                    final int cx = curX + dx;
                    final int chunkX = cx >> 4;
                    if (chunkX != cachedChunkX || chunkZ != cachedChunkZ) {
                        cachedChunk = level.getChunkIfLoadedImmediately(chunkX, chunkZ);
                        cachedChunkX = chunkX;
                        cachedChunkZ = chunkZ;
                    }
                    if (cachedChunk == null) {
                        sc.patchType[pIdx] = 1;
                        sc.patchFloor[pIdx] = (byte) -128;
                        pIdx++;
                        continue;
                    }
                    sc.mpos.set(cx, curY, cz);
                    final BlockState curState = cachedChunk.getBlockState(sc.mpos);
                    if (curState.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock) {
                        nav.goldleafK4FallbackUntilTick = navTick + 20;
                        TOTAL_K4_FARM_EXEMPTS.incrementAndGet();
                        return null;
                    }
                    sc.patchType[pIdx] = classifyBlock(level, sc.mpos, curState);
                    byte foundDy = (byte) -128;
                    for (int dy : SCAN_DY) {
                        final int fy = curY + dy;
                        sc.mpos.set(cx, fy - 1, cz);
                        final BlockState belowState = cachedChunk.getBlockState(sc.mpos);
                        if (belowState.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock) {
                            nav.goldleafK4FallbackUntilTick = navTick + 20;
                            TOTAL_K4_FARM_EXEMPTS.incrementAndGet();
                            return null;
                        }
                        final byte below = classifyBlock(level, sc.mpos, belowState);
                        if (below != 1 && below != 4) {
                            continue;
                        }
                        sc.mpos.set(cx, fy, cz);
                        final byte feet = classifyBlock(level, sc.mpos, cachedChunk.getBlockState(sc.mpos));
                        if (feet != 0) {
                            continue;
                        }
                        sc.mpos.set(cx, fy + 1, cz);
                        final byte head = classifyBlock(level, sc.mpos, cachedChunk.getBlockState(sc.mpos));
                        if (head == 0) {
                            foundDy = (byte) dy;
                            break;
                        }
                    }
                    sc.patchFloor[pIdx] = foundDy;
                    pIdx++;
                }
            }

            // Fill 32-byte int8 feature vector directly in pinned off-heap scratch segment.
            final double dist = Math.sqrt((double) gdx * gdx + (double) gdz * gdz + 1.0e-6D);
            final MemorySegment xSeg = sc.x32Seg;
            xSeg.set(ValueLayout.JAVA_BYTE, 0L, quantizeUnit(gdx / dist));
            xSeg.set(ValueLayout.JAVA_BYTE, 1L, quantizeUnit(gdz / dist));
            xSeg.set(ValueLayout.JAVA_BYTE, 2L, quantizeUnit(clamp(gdx / 16.0D, -1.0D, 1.0D)));
            xSeg.set(ValueLayout.JAVA_BYTE, 3L, quantizeUnit(clamp(gdz / 16.0D, -1.0D, 1.0D)));
            xSeg.set(ValueLayout.JAVA_BYTE, 4L, quantizeUnit(clamp(gdy / 4.0D, -1.0D, 1.0D)));
            xSeg.set(ValueLayout.JAVA_BYTE, 5L, quantizeUnit(clamp(dist / 32.0D, 0.0D, 1.0D) * 2.0D - 1.0D));
            xSeg.set(ValueLayout.JAVA_BYTE, 6L, (byte) 127); // on_ground
            xSeg.set(ValueLayout.JAVA_BYTE, 7L, step == 0 ? horizColI8 : (byte) -127);
            xSeg.set(ValueLayout.JAVA_BYTE, 8L, hasTentI8);
            xSeg.set(ValueLayout.JAVA_BYTE, 9L, isVillI8);
            xSeg.set(ValueLayout.JAVA_BYTE, 10L, isHostileI8);
            xSeg.set(ValueLayout.JAVA_BYTE, 11L, isPassiveI8);
            xSeg.set(ValueLayout.JAVA_BYTE, 12L, sinYawI8);
            xSeg.set(ValueLayout.JAVA_BYTE, 13L, cosYawI8);

            for (int i = 0; i < 9; i++) {
                final int pf = sc.patchFloor[i];
                final byte pfI8 = (pf < -2 || pf > 2) ? (byte) -127 : PF_DY_I8_LUT[pf + 2];
                xSeg.set(ValueLayout.JAVA_BYTE, 14L + i, pfI8);
                final int pt = sc.patchType[i] & 0xFF;
                xSeg.set(ValueLayout.JAVA_BYTE, 23L + i, PT_I8_LUT[Math.min(4, pt)]);
            }

            final int packed = evalStepPacked(model, sc, policy.entityK4Backend());
            if (step == 0 && !K4PathMlpModel.unpackCanReach(packed)) {
                nav.goldleafK4FallbackUntilTick = navTick + policy.entityK4StuckCooldownTicks();
                TOTAL_K4_BLOCKED_FALLBACKS.incrementAndGet();
                return null;
            }

            int chosen = K4PathMlpModel.unpackBestAction(packed);
            int stepDy = validateStepAction(chosen, sc.patchFloor, curX, curZ, prevX, prevZ);
            if (stepDy == Integer.MIN_VALUE) {
                final int second = K4PathMlpModel.unpackSecondAction(packed);
                stepDy = validateStepAction(second, sc.patchFloor, curX, curZ, prevX, prevZ);
                if (stepDy != Integer.MIN_VALUE) {
                    chosen = second;
                }
            }

            if (stepDy == Integer.MIN_VALUE) {
                if (step == 0) {
                    nav.goldleafK4FallbackUntilTick = navTick + policy.entityK4StuckCooldownTicks();
                    TOTAL_K4_BLOCKED_FALLBACKS.incrementAndGet();
                    return null;
                }
                break;
            }

            prevX = curX;
            prevZ = curZ;
            curX += ACTION_DX[chosen];
            curY += stepDy;
            curZ += ACTION_DZ[chosen];
            nodes.add(new Node(curX, curY, curZ));
            TOTAL_K4_STEPS_EMITTED.incrementAndGet();

            if (Math.abs(gx - curX) <= reachRange && Math.abs(gz - curZ) <= reachRange && Math.abs(gy - curY) <= 1) {
                reached = true;
                break;
            }
        }

        if (nodes.size() <= 1 || (multiTarget && !reached)) {
            if (!multiTarget) {
                nav.goldleafK4FallbackUntilTick = navTick + policy.entityK4StuckCooldownTicks();
            }
            TOTAL_K4_BLOCKED_FALLBACKS.incrementAndGet();
            return null;
        }

        TOTAL_K4_HITS.incrementAndGet();
        return new Path(nodes, goal, reached);
    }

    /**
     * Selects the closest candidate target by squared Euclidean distance from {@code fromPos}.
     */
    static @Nullable BlockPos selectNearestTarget(final BlockPos fromPos, final Set<BlockPos> targets) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (final BlockPos candidate : targets) {
            final double d2 = fromPos.distSqr(candidate);
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * Validates a candidate 9-way action against the sampled {@code 3x3} walkable floor heights
     * and vanilla diagonal corner clearance ({@code S-001}).
     *
     * @return step {@code dy} in {@code [-1, 1]}, or {@link Integer#MIN_VALUE} if blocked/unsafe
     */
    static int validateStepAction(
        final int actionIdx,
        final byte[] patchFloor,
        final int curX,
        final int curZ,
        final int prevX,
        final int prevZ
    ) {
        if (actionIdx < 0 || actionIdx >= 9 || actionIdx == 4) {
            return Integer.MIN_VALUE;
        }
        final int dx = ACTION_DX[actionIdx];
        final int dz = ACTION_DZ[actionIdx];
        if (curX + dx == prevX && curZ + dz == prevZ) {
            return Integer.MIN_VALUE;
        }
        final int dy = patchFloor[actionIdx];
        if (dy < -1 || dy > 1) {
            return Integer.MIN_VALUE;
        }
        if (dx != 0 && dz != 0) {
            final int c1 = patchFloor[4 + dx];
            final int c2 = patchFloor[4 + dz * 3];
            if (c1 < -1 || c1 > 1 || c2 < -1 || c2 > 1) {
                return Integer.MIN_VALUE;
            }
        }
        return dy;
    }

    private static byte classifyBlock(final Level level, final BlockPos.MutableBlockPos pos, final BlockState state) {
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
        final net.minecraft.world.phys.shapes.VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return 0;
        }
        final double maxY = shape.max(net.minecraft.core.Direction.Axis.Y);
        return maxY <= 0.75D ? (byte) 4 : (byte) 1;
    }

    private static int classifyArchetype(final Mob mob) {
        if (mob instanceof Villager) return 0;
        if (mob instanceof Zombie) return 1;
        if (mob instanceof Skeleton) return 2;
        if (mob instanceof Creeper) return 3;
        if (mob instanceof Cow) return 4;
        if (mob instanceof Sheep) return 5;
        if (mob instanceof Pig) return 6;
        return 7;
    }

    private static double clamp(final double v, final double lo, final double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static byte quantizeUnit(final double v) {
        final int q = (int) Math.rint(v * 127.0D);
        return (byte) (q < -127 ? -127 : (q > 127 ? 127 : q));
    }
}
