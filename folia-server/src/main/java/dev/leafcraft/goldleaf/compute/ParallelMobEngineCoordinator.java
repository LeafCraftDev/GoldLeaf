package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.papermc.paper.spi.ParallelMobEngineSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.IntUnaryOperator;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 Hybrid C11 Slab Parallel Mob Engine coordinator ({@code goldleaf-ADR-041}).
 *
 * <p>Owns thread-confined pooled off-heap {@link NativeOffHeapAllocator.NativeBlock} arenas,
 * RAII-pins live {@link GoldLeafOffHeapBlockSectionBacking} {@code FLAT_BITPACK} slabs via
 * {@link GoldLeafOffHeapBlockSectionBacking#tryPinForNativeRead} (released unconditionally
 * in {@code finally} per {@code S-002}), builds an immutable {@code GlSparseVoxelGrid} before
 * worker handoff ({@code DSN-1}), dispatches {@link GoldLeafNativeBridge#parallelMobStepRange}
 * slices across idle workers, and replays {@code GL_MOB_OUT_COMMIT_OK} updates deterministically
 * on the owning Folia {@code TickThread}.</p>
 */
public final class ParallelMobEngineCoordinator implements ParallelMobEngineSpi.Provider {

    private static final Logger LOGGER = LoggerFactory.getLogger(ParallelMobEngineCoordinator.class);

    private static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final int MIN_SLICE_MOBS = 32;
    private static final int INITIAL_MOB_CAP = 512;
    private static final int INITIAL_PLAYER_CAP = 64;
    private static final int INITIAL_GRID_CAP = 1024;
    private static final int INITIAL_FALLBACK_TILES = 256;
    private static final int MAX_CACHED_FALLBACK_TILES = 32768;

    private static final ParallelMobEngineCoordinator GLOBAL = new ParallelMobEngineCoordinator(
        false, 35.0D, 25.0D, 128, 4
    );

    @FunctionalInterface
    public interface RangeDispatcher {
        boolean dispatch(int totalWork, int minSlice, RegionReadFanOutSpi.RangeTask task);
    }

    private static final class ThreadScratch {
        NativeOffHeapAllocator.NativeBlock inMobsBlock;
        NativeOffHeapAllocator.NativeBlock outMobsBlock;
        int mobCap;

        NativeOffHeapAllocator.NativeBlock inKinBlock;
        NativeOffHeapAllocator.NativeBlock outKinBlock;
        int kinCap;

        NativeOffHeapAllocator.NativeBlock playersBlock;
        int playerCap;

        NativeOffHeapAllocator.NativeBlock sparseKeysBlock;
        NativeOffHeapAllocator.NativeBlock sparseDescsBlock;
        int gridTableCap;

        NativeOffHeapAllocator.NativeBlock sparseGridBlock;

        NativeOffHeapAllocator.NativeBlock nibbleFallbackBlock;
        int fallbackTileCap;
        int fallbackTileUsed;
        long[] fallbackEpochs;
        byte[] fallbackSummaries;
        final Long2IntOpenHashMap fallbackSlotBySecPos = new Long2IntOpenHashMap(512);

        final ArrayList<Mob> eligibleMobs = new ArrayList<>(256);
        final ArrayList<Entity> eligibleKinematics = new ArrayList<>(128);
        final ArrayList<GoldLeafOffHeapBlockSectionBacking> pinnedBackings = new ArrayList<>(128);
        final LongOpenHashSet seenSectionKeys = new LongOpenHashSet(512);
        final LongArrayList sectionCoords = new LongArrayList(512);
        final byte[] stage2048 = new byte[SectionVoxelTileArena.TILE_BYTES];
        final Reference2ByteOpenHashMap<BlockState> classifyCache = new Reference2ByteOpenHashMap<>(64);
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView liveViewTmp =
            new GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView();

        boolean hysteresisActive;
        boolean closed;

        ThreadScratch() {
            this.mobCap = INITIAL_MOB_CAP;
            this.inMobsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.mobCap * GoldLeafNativeBridge.GL_PARALLEL_MOB_IN_BYTES, 64L, true
            );
            this.outMobsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.mobCap * GoldLeafNativeBridge.GL_PARALLEL_MOB_OUT_BYTES, 64L, true
            );
            this.kinCap = INITIAL_MOB_CAP;
            this.inKinBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.kinCap * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_IN_BYTES, 64L, true
            );
            this.outKinBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.kinCap * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_OUT_BYTES, 64L, true
            );
            this.playerCap = INITIAL_PLAYER_CAP;
            this.playersBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.playerCap * GoldLeafNativeBridge.GL_PARALLEL_PLAYER_BYTES, 64L, true
            );
            this.gridTableCap = INITIAL_GRID_CAP;
            this.sparseKeysBlock = NativeOffHeapAllocator.allocateZeroed((long) this.gridTableCap * 8L, 64L, true);
            this.sparseDescsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.gridTableCap * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L, true
            );
            this.sparseGridBlock = NativeOffHeapAllocator.allocateZeroed(
                GoldLeafNativeBridge.GL_SPARSE_VOXEL_GRID_BYTES, 64L, true
            );
            this.fallbackTileCap = INITIAL_FALLBACK_TILES;
            this.nibbleFallbackBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) this.fallbackTileCap * SectionVoxelTileArena.TILE_BYTES, 64L, true
            );
            this.fallbackEpochs = new long[this.fallbackTileCap];
            this.fallbackSummaries = new byte[this.fallbackTileCap];
            this.fallbackSlotBySecPos.defaultReturnValue(-1);
        }

        void ensureMobCapacity(final int needed) {
            if (needed <= this.mobCap) {
                return;
            }
            int next = this.mobCap;
            while (next < needed) {
                next <<= 1;
            }
            this.inMobsBlock.freeNow();
            this.outMobsBlock.freeNow();
            this.mobCap = next;
            this.inMobsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_PARALLEL_MOB_IN_BYTES, 64L, true
            );
            this.outMobsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_PARALLEL_MOB_OUT_BYTES, 64L, true
            );
        }

        void ensureKinematicCapacity(final int needed) {
            if (needed <= this.kinCap) {
                return;
            }
            int next = this.kinCap;
            while (next < needed) {
                next <<= 1;
            }
            this.inKinBlock.freeNow();
            this.outKinBlock.freeNow();
            this.kinCap = next;
            this.inKinBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_IN_BYTES, 64L, true
            );
            this.outKinBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_OUT_BYTES, 64L, true
            );
        }

        void ensurePlayerCapacity(final int needed) {
            if (needed <= this.playerCap) {
                return;
            }
            int next = this.playerCap;
            while (next < needed) {
                next <<= 1;
            }
            this.playersBlock.freeNow();
            this.playerCap = next;
            this.playersBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * GoldLeafNativeBridge.GL_PARALLEL_PLAYER_BYTES, 64L, true
            );
        }

        void ensureGridTableCapacity(final int pow2Needed) {
            if (pow2Needed <= this.gridTableCap) {
                return;
            }
            this.sparseKeysBlock.freeNow();
            this.sparseDescsBlock.freeNow();
            this.gridTableCap = pow2Needed;
            this.sparseKeysBlock = NativeOffHeapAllocator.allocateZeroed((long) pow2Needed * 8L, 64L, true);
            this.sparseDescsBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) pow2Needed * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L, true
            );
        }

        void ensureFallbackTileCapacity(final int needed) {
            if (needed <= this.fallbackTileCap) {
                return;
            }
            int next = this.fallbackTileCap;
            while (next < needed) {
                next <<= 1;
            }
            final NativeOffHeapAllocator.NativeBlock nextBlock = NativeOffHeapAllocator.allocateZeroed(
                (long) next * SectionVoxelTileArena.TILE_BYTES, 64L, true
            );
            MemorySegment.copy(
                this.nibbleFallbackBlock.segment(), 0L,
                nextBlock.segment(), 0L,
                (long) Math.min(this.fallbackTileUsed, this.fallbackTileCap) * SectionVoxelTileArena.TILE_BYTES
            );
            this.nibbleFallbackBlock.freeNow();
            this.nibbleFallbackBlock = nextBlock;
            this.fallbackEpochs = java.util.Arrays.copyOf(this.fallbackEpochs, next);
            this.fallbackSummaries = java.util.Arrays.copyOf(this.fallbackSummaries, next);
            this.fallbackTileCap = next;
        }

        int getOrBuildCachedFallbackSlot(final long secPosLong, final LevelChunkSection section) {
            final long epoch = section.paper$getSectionEpoch();
            int slot = this.fallbackSlotBySecPos.get(secPosLong);
            if (slot >= 0 && this.fallbackEpochs[slot] == epoch) {
                return slot;
            }
            if (slot < 0) {
                if (this.fallbackTileUsed >= MAX_CACHED_FALLBACK_TILES) {
                    return -1;
                }
                this.ensureFallbackTileCapacity(this.fallbackTileUsed + 1);
                slot = this.fallbackTileUsed++;
                this.fallbackSlotBySecPos.put(secPosLong, slot);
            }
            final byte summary = SectionVoxelTileArena.encodeSectionIntoBytes(section, this.stage2048, this.classifyCache);
            final long tileOffsetBytes = (long) slot * SectionVoxelTileArena.TILE_BYTES;
            MemorySegment.copy(
                this.stage2048, 0,
                this.nibbleFallbackBlock.segment(), ValueLayout.JAVA_BYTE, tileOffsetBytes,
                SectionVoxelTileArena.TILE_BYTES
            );
            this.fallbackEpochs[slot] = epoch;
            this.fallbackSummaries[slot] = summary;
            return slot;
        }

        synchronized void close() {
            if (!this.closed) {
                this.closed = true;
                this.inMobsBlock.freeNow();
                this.outMobsBlock.freeNow();
                this.inKinBlock.freeNow();
                this.outKinBlock.freeNow();
                this.playersBlock.freeNow();
                this.sparseKeysBlock.freeNow();
                this.sparseDescsBlock.freeNow();
                this.sparseGridBlock.freeNow();
                this.nibbleFallbackBlock.freeNow();
            }
        }
    }

    private volatile boolean enabled;
    private volatile double enterMspt;
    private volatile double exitMspt;
    private volatile int minMobs;
    private volatile int maxWorkers;

    private final IntUnaryOperator idleTickThreadsSupplier;
    private final DoubleSupplier rollingMsptSupplier;
    private final BooleanSupplier hasMoveListenersSupplier;
    private final @Nullable RangeDispatcher customDispatcher;

    private final List<ThreadScratch> allScratches = new ArrayList<>();
    private final List<NativeComputeRing> ownedRings = new ArrayList<>();
    private final ThreadLocal<ThreadScratch> threadScratch = ThreadLocal.withInitial(() -> {
        final ThreadScratch ts = new ThreadScratch();
        synchronized (this.allScratches) {
            this.allScratches.add(ts);
        }
        return ts;
    });
    private final ThreadLocal<@Nullable NativeComputeRing> workerRing = new ThreadLocal<>();

    private NativeComputeRing getOwnedRing() {
        NativeComputeRing ring = this.workerRing.get();
        if (ring == null || ring.isClosed()) {
            ring = NativeComputeRing.createUnpooled(16, 16);
            synchronized (this.ownedRings) {
                this.ownedRings.add(ring);
            }
            this.workerRing.set(ring);
        }
        return ring;
    }

    private volatile @Nullable ExecutorService ownedExecutor;
    private final AtomicInteger workerSeq = new AtomicInteger();

    private final AtomicLong totalPasses = new AtomicLong();
    private final AtomicLong totalCommitted = new AtomicLong();
    private final AtomicLong totalDeferred = new AtomicLong();
    private final AtomicLong totalKinematicCommitted = new AtomicLong();
    private final AtomicLong totalKinematicDeferred = new AtomicLong();
    private final AtomicLong totalLiveFlatReads = new AtomicLong();
    private final AtomicLong totalLiveDeltaRoaringReads = new AtomicLong();
    private final AtomicLong totalUniformReads = new AtomicLong();
    private final AtomicLong totalFallbackTileReads = new AtomicLong();
    private final AtomicLong totalFailedClosed = new AtomicLong();

    public ParallelMobEngineCoordinator(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int minMobs,
        final int maxWorkers
    ) {
        this(
            enabled,
            enterMspt,
            exitMspt,
            minMobs,
            maxWorkers,
            TickRegionScheduler::getAvailableIdleTickThreads,
            TickRegionScheduler::getCurrentRegionRollingMspt5s,
            ParallelMobEligibility::hasEntityMoveListeners,
            null
        );
    }

    public ParallelMobEngineCoordinator(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int minMobs,
        final int maxWorkers,
        final IntUnaryOperator idleTickThreadsSupplier,
        final DoubleSupplier rollingMsptSupplier,
        final BooleanSupplier hasMoveListenersSupplier,
        final @Nullable RangeDispatcher customDispatcher
    ) {
        this.idleTickThreadsSupplier = idleTickThreadsSupplier;
        this.rollingMsptSupplier = rollingMsptSupplier;
        this.hasMoveListenersSupplier = hasMoveListenersSupplier;
        this.customDispatcher = customDispatcher;
        this.reconfigure(enabled, enterMspt, exitMspt, minMobs, maxWorkers);
    }

    public static ParallelMobEngineCoordinator global() {
        return GLOBAL;
    }

    public void reconfigure(
        final boolean enabled,
        final double enterMspt,
        final double exitMspt,
        final int minMobs,
        final int maxWorkers
    ) {
        this.enabled = enabled;
        this.enterMspt = enterMspt;
        this.exitMspt = exitMspt;
        this.minMobs = Math.max(16, minMobs);
        this.maxWorkers = Math.max(0, Math.min(32, maxWorkers));
    }

    private int effectiveMaxWorkers() {
        return dev.leafcraft.goldleaf.threading.RegionReadOnlyFanOut.resolveEffectiveMaxWorkers(this.maxWorkers);
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long totalPasses() {
        return this.totalPasses.get();
    }

    public long totalCommitted() {
        return this.totalCommitted.get();
    }

    public long totalDeferred() {
        return this.totalDeferred.get();
    }

    public long totalKinematicCommitted() {
        return this.totalKinematicCommitted.get();
    }

    public long totalKinematicDeferred() {
        return this.totalKinematicDeferred.get();
    }

    public long totalLiveFlatReads() {
        return this.totalLiveFlatReads.get();
    }

    public long totalLiveDeltaRoaringReads() {
        return this.totalLiveDeltaRoaringReads.get();
    }

    public long totalFailedClosed() {
        return this.totalFailedClosed.get();
    }

    @Override
    public int runParallelEntityPrePasses(final ServerLevel level, final RegionizedWorldData worldData) {
        int total = 0;
        final ParallelBrainSensorCoordinator sensors = ParallelBrainSensorCoordinator.global();
        if (sensors.isEnabled()) {
            total += sensors.runPrePass(level, worldData);
        }
        final ParallelPathfindingCoordinator pathfinding = ParallelPathfindingCoordinator.global();
        if (pathfinding.isEnabled()) {
            total += pathfinding.runPrePass(level, worldData);
        }
        return total;
    }

    @Override
    public void clearParallelEntityPrePasses() {
        ParallelBrainSensorCoordinator.global().clearTickPrecomputedSlots();
        ParallelPathfindingCoordinator.global().clearTickPrecomputedSlots();
    }

    @Override
    public int runParallelMobPass(final ServerLevel level, final RegionizedWorldData worldData) {
        if (!this.enabled || level == null || worldData == null || !GoldLeafNativeBridge.isAvailable()) {
            return 0;
        }
        if (this.hasMoveListenersSupplier.getAsBoolean()) {
            return 0;
        }
        final int effectiveMax = this.effectiveMaxWorkers();
        final int availIdle = this.idleTickThreadsSupplier.applyAsInt(effectiveMax);
        final ThreadScratch ts = this.threadScratch.get();
        if (ts.closed) {
            return 0;
        }
        if (availIdle <= 0) {
            ts.hysteresisActive = false;
            return 0;
        }
        final double mspt = this.rollingMsptSupplier.getAsDouble();
        if (ts.hysteresisActive) {
            if (mspt < this.exitMspt) {
                ts.hysteresisActive = false;
                return 0;
            }
        } else {
            if (mspt < this.enterMspt) {
                return 0;
            }
            ts.hysteresisActive = true;
        }

        // Gather eligible !isFarmExempt ground mobs + kinematic items/XP orbs/in-ground arrows on owning TickThread
        final ArrayList<Mob> eligible = ts.eligibleMobs;
        final ArrayList<Entity> kinematics = ts.eligibleKinematics;
        eligible.clear();
        kinematics.clear();
        final TickRateManager tickRateManager = level.tickRateManager();
        worldData.forEachTickingEntity(entity -> {
            if (entity instanceof Mob mob) {
                if (ParallelMobEligibility.isEligible(mob, tickRateManager)) {
                    eligible.add(mob);
                }
            } else if (ParallelMobEligibility.isEligibleKinematic(entity, level, tickRateManager)) {
                kinematics.add(entity);
            }
        });
        if (eligible.size() + kinematics.size() < this.minMobs) {
            eligible.clear();
            kinematics.clear();
            return 0;
        }

        final List<ServerPlayer> localPlayers = worldData.getLocalPlayers();
        return this.executeBatch(level, eligible, kinematics, localPlayers, ts, availIdle);
    }

    /**
     * Direct batch entry point (also exercised by unit/parity tests) running RAII slab pinning,
     * {@code GlSparseVoxelGrid} build, parallel C11 {@code gl_parallel_mob_step_range}, and
     * deterministic serial commit on the calling {@code TickThread}.
     */
    int executeBatchOnMobs(
        final ServerLevel level,
        final List<Mob> eligibleMobs,
        final List<ServerPlayer> localPlayers,
        final @Nullable ThreadScratch scratchOverride,
        final int idleWorkers
    ) {
        return this.executeBatch(level, eligibleMobs, List.of(), localPlayers, scratchOverride, idleWorkers);
    }

    int executeBatch(
        final ServerLevel level,
        final List<Mob> eligibleMobs,
        final List<Entity> eligibleKinematics,
        final List<ServerPlayer> localPlayers,
        final @Nullable ThreadScratch scratchOverride,
        final int idleWorkers
    ) {
        final int nEligible = eligibleMobs != null ? eligibleMobs.size() : 0;
        final int nKin = eligibleKinematics != null ? eligibleKinematics.size() : 0;
        if ((nEligible == 0 && nKin == 0) || !GoldLeafNativeBridge.isAvailable()) {
            return 0;
        }
        final ThreadScratch ts = scratchOverride != null ? scratchOverride : this.threadScratch.get();
        if (ts.closed) {
            return 0;
        }
        if (nEligible > 0) {
            ts.ensureMobCapacity(nEligible);
        }
        if (nKin > 0) {
            ts.ensureKinematicCapacity(nKin);
        }
        final MemorySegment inSeg = ts.inMobsBlock.segment();
        final MemorySegment outSeg = ts.outMobsBlock.segment();
        final MemorySegment inKinSeg = ts.inKinBlock.segment();
        final MemorySegment outKinSeg = ts.outKinBlock.segment();

        // Pack players
        final int nPlayers = localPlayers != null ? localPlayers.size() : 0;
        if (nPlayers > 0) {
            ts.ensurePlayerCapacity(nPlayers);
            final MemorySegment pSeg = ts.playersBlock.segment();
            for (int p = 0; p < nPlayers; p++) {
                final ServerPlayer sp = localPlayers.get(p);
                final long off = (long) p * GoldLeafNativeBridge.GL_PARALLEL_PLAYER_BYTES;
                pSeg.set(DOUBLE_LE, off, sp.getX());
                pSeg.set(DOUBLE_LE, off + 8L, sp.getY());
                pSeg.set(DOUBLE_LE, off + 16L, sp.getZ());
                final boolean targetable = sp.isAlive() && !sp.isRemoved() && !sp.isSpectator() && !sp.isCreative();
                pSeg.set(INT_LE, off + 24L, targetable ? GoldLeafNativeBridge.GL_PLAYER_FLAG_TARGETABLE : 0);
                pSeg.set(INT_LE, off + 28L, 0);
            }
        }

        // Pack eligible mobs & collect touched section coordinates (±1 section margin)
        final int minSecY = level.getMinSectionY();
        final int maxSecY = level.getMaxSectionY();
        ts.seenSectionKeys.clear();
        ts.sectionCoords.clear();

        for (int i = 0; i < nEligible; i++) {
            final Mob mob = eligibleMobs.get(i);
            final double x = mob.getX();
            final double y = mob.getY();
            final double z = mob.getZ();
            final Vec3 vel = mob.getDeltaMovement();
            final Class<?> cls = mob.getClass();
            int flags = 0;
            if (ParallelMobEligibility.isHostileMobClass(cls)) {
                flags |= GoldLeafNativeBridge.GL_MOB_FLAG_HOSTILE;
            }
            if (mob.onGround()) {
                flags |= GoldLeafNativeBridge.GL_MOB_FLAG_ON_GROUND;
            }
            if (ParallelMobEligibility.isSunSensitiveMobClass(cls)) {
                flags |= GoldLeafNativeBridge.GL_MOB_FLAG_SUN_SENSITIVE;
            }
            if (mob.paper$c11HasGoal) {
                flags |= GoldLeafNativeBridge.GL_MOB_FLAG_HAS_GOAL_POS;
            }

            final float moveSpeed = (float) mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
            final float followRange = (flags & GoldLeafNativeBridge.GL_MOB_FLAG_HOSTILE) != 0
                ? (float) mob.getAttributeValue(Attributes.FOLLOW_RANGE)
                : 0.0F;
            final int rngSeed = mob.paper$c11RngSeed != 0
                ? mob.paper$c11RngSeed
                : (mob.getId() * 0x9E3779B9) ^ (mob.tickCount + 1);

            final long base = (long) i * GoldLeafNativeBridge.GL_PARALLEL_MOB_IN_BYTES;
            inSeg.set(DOUBLE_LE, base, x);
            inSeg.set(DOUBLE_LE, base + 8L, y);
            inSeg.set(DOUBLE_LE, base + 16L, z);
            inSeg.set(FLOAT_LE, base + 24L, (float) vel.x);
            inSeg.set(FLOAT_LE, base + 28L, (float) vel.y);
            inSeg.set(FLOAT_LE, base + 32L, (float) vel.z);
            inSeg.set(FLOAT_LE, base + 36L, mob.getYRot());
            inSeg.set(FLOAT_LE, base + 40L, mob.getXRot());
            inSeg.set(FLOAT_LE, base + 44L, mob.getBbWidth());
            inSeg.set(FLOAT_LE, base + 48L, mob.getBbHeight());
            inSeg.set(FLOAT_LE, base + 52L, moveSpeed);
            inSeg.set(FLOAT_LE, base + 56L, followRange);
            inSeg.set(FLOAT_LE, base + 60L, mob.paper$c11GoalX);
            inSeg.set(FLOAT_LE, base + 64L, mob.paper$c11GoalY);
            inSeg.set(FLOAT_LE, base + 68L, mob.paper$c11GoalZ);
            inSeg.set(INT_LE, base + 72L, mob.getId());
            inSeg.set(INT_LE, base + 76L, mob.getNoActionTime());
            inSeg.set(INT_LE, base + 80L, mob.paper$c11WanderCooldown);
            inSeg.set(INT_LE, base + 84L, flags);
            inSeg.set(INT_LE, base + 88L, rngSeed);
            inSeg.set(INT_LE, base + 92L, 0);

            final int floorX = Mth.floor(x);
            final int floorY = Mth.floor(y);
            final int floorZ = Mth.floor(z);
            final int secX = SectionPos.blockToSectionCoord(floorX);
            final int secY = SectionPos.blockToSectionCoord(floorY);
            final int secZ = SectionPos.blockToSectionCoord(floorZ);
            final int localY = floorY & 15;
            final boolean isHostile = (flags & GoldLeafNativeBridge.GL_MOB_FLAG_HOSTILE) != 0;
            boolean playerInFollowRange = false;
            if (isHostile && nPlayers > 0 && followRange > 0.0F) {
                final double fr2 = (double) followRange * (double) followRange;
                final MemorySegment pSeg = ts.playersBlock.segment();
                for (int p = 0; p < nPlayers; p++) {
                    final long pOff = (long) p * GoldLeafNativeBridge.GL_PARALLEL_PLAYER_BYTES;
                    if (pSeg.get(INT_LE, pOff + 24L) == 0) {
                        continue;
                    }
                    final double pdx = pSeg.get(DOUBLE_LE, pOff) - x;
                    final double pdy = pSeg.get(DOUBLE_LE, pOff + 8L) - y;
                    final double pdz = pSeg.get(DOUBLE_LE, pOff + 16L) - z;
                    if (pdx * pdx + pdy * pdy + pdz * pdz <= fr2) {
                        playerInFollowRange = true;
                        break;
                    }
                }
            }
            final int dyMin = ((playerInFollowRange || localY <= 1) && secY > minSecY) ? -1 : 0;
            final int dyMax = ((playerInFollowRange || localY >= 13) && secY < maxSecY) ? 1 : 0;
            final int localX = floorX & 15;
            final int localZ = floorZ & 15;
            final int dxMin = (playerInFollowRange || localX <= 2) ? -1 : 0;
            final int dxMax = (playerInFollowRange || localX >= 13) ? 1 : 0;
            final int dzMin = (playerInFollowRange || localZ <= 2) ? -1 : 0;
            final int dzMax = (playerInFollowRange || localZ >= 13) ? 1 : 0;
            for (int dy = dyMin; dy <= dyMax; dy++) {
                final int sy = secY + dy;
                for (int dz = dzMin; dz <= dzMax; dz++) {
                    final int sz = secZ + dz;
                    for (int dx = dxMin; dx <= dxMax; dx++) {
                        final int sx = secX + dx;
                        final long packedKey = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
                        if (ts.seenSectionKeys.add(packedKey)) {
                            ts.sectionCoords.add(SectionPos.asLong(sx, sy, sz));
                        }
                    }
                }
            }
        }

        // Pack eligible kinematic entities (ItemEntity, ExperienceOrb, in-ground AbstractArrow) & collect sections
        for (int i = 0; i < nKin; i++) {
            final Entity entity = eligibleKinematics.get(i);
            final double x = entity.getX();
            final double y = entity.getY();
            final double z = entity.getZ();
            final Vec3 vel = entity.getDeltaMovement();
            final int kind;
            final float gravity;
            final float airDrag;
            int kFlags = entity.onGround() ? GoldLeafNativeBridge.GL_KIN_FLAG_ON_GROUND : 0;
            if (entity instanceof ItemEntity item) {
                kind = GoldLeafNativeBridge.GL_KIN_KIND_ITEM;
                gravity = (float) item.getDefaultGravity();
                airDrag = 0.98F;
                if (item.onGround()
                    && vel.horizontalDistanceSqr() <= 1.0E-5D
                    && ((item.tickCount + item.getId()) % 4) != 0) {
                    kFlags |= GoldLeafNativeBridge.GL_KIN_FLAG_STATIONARY_ITEM;
                }
            } else if (entity instanceof ExperienceOrb orb) {
                kind = GoldLeafNativeBridge.GL_KIN_KIND_XP_ORB;
                gravity = (float) orb.getDefaultGravity();
                airDrag = orb.getAirDrag();
            } else {
                kind = GoldLeafNativeBridge.GL_KIN_KIND_ARROW_IN_GROUND;
                gravity = 0.0F;
                airDrag = 0.99F;
            }
            final long base = (long) i * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_IN_BYTES;
            inKinSeg.set(DOUBLE_LE, base, x);
            inKinSeg.set(DOUBLE_LE, base + 8L, y);
            inKinSeg.set(DOUBLE_LE, base + 16L, z);
            inKinSeg.set(FLOAT_LE, base + 24L, (float) vel.x);
            inKinSeg.set(FLOAT_LE, base + 28L, (float) vel.y);
            inKinSeg.set(FLOAT_LE, base + 32L, (float) vel.z);
            inKinSeg.set(FLOAT_LE, base + 36L, entity.getBbWidth());
            inKinSeg.set(FLOAT_LE, base + 40L, entity.getBbHeight());
            inKinSeg.set(FLOAT_LE, base + 44L, gravity);
            inKinSeg.set(FLOAT_LE, base + 48L, airDrag);
            inKinSeg.set(INT_LE, base + 52L, kind);
            inKinSeg.set(INT_LE, base + 56L, kFlags);
            inKinSeg.set(INT_LE, base + 60L, 0);

            final int floorX = Mth.floor(x);
            final int floorY = Mth.floor(y);
            final int floorZ = Mth.floor(z);
            final int secX = SectionPos.blockToSectionCoord(floorX);
            final int secY = SectionPos.blockToSectionCoord(floorY);
            final int secZ = SectionPos.blockToSectionCoord(floorZ);
            final int localX = floorX & 15;
            final int localY = floorY & 15;
            final int localZ = floorZ & 15;
            final int dyMin = (localY <= 1 && secY > minSecY) ? -1 : 0;
            final int dyMax = (localY >= 14 && secY < maxSecY) ? 1 : 0;
            final int dxMin = localX <= 1 ? -1 : 0;
            final int dxMax = localX >= 14 ? 1 : 0;
            final int dzMin = localZ <= 1 ? -1 : 0;
            final int dzMax = localZ >= 14 ? 1 : 0;
            for (int dy = dyMin; dy <= dyMax; dy++) {
                final int sy = secY + dy;
                for (int dz = dzMin; dz <= dzMax; dz++) {
                    final int sz = secZ + dz;
                    for (int dx = dxMin; dx <= dxMax; dx++) {
                        final int sx = secX + dx;
                        final long packedKey = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
                        if (ts.seenSectionKeys.add(packedKey)) {
                            ts.sectionCoords.add(SectionPos.asLong(sx, sy, sz));
                        }
                    }
                }
            }
        }

        // Build immutable GlSparseVoxelGrid with RAII ActiveSlab pins (DSN-1, S-002)
        final int nSections = ts.sectionCoords.size();
        int tableSize = 64;
        while (tableSize < nSections * 2) {
            tableSize <<= 1;
        }
        ts.ensureGridTableCapacity(tableSize);
        final int tableMask = tableSize - 1;
        final MemorySegment keysSeg = ts.sparseKeysBlock.segment();
        final MemorySegment descsSeg = ts.sparseDescsBlock.segment();
        for (int k = 0; k < tableSize; k++) {
            keysSeg.set(LONG_LE, (long) k * 8L, GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY);
        }

        ts.pinnedBackings.clear();
        if (ts.fallbackTileUsed >= MAX_CACHED_FALLBACK_TILES - 2048) {
            ts.fallbackSlotBySecPos.clear();
            ts.fallbackTileUsed = 0;
        }
        int fallbackTileCount = 0;
        final int worldMinY = level.getMinY();
        final int worldMaxY = worldMinY + level.getHeight();
        final int daytimeSunFlag = (!level.isDarkOutside() && !level.isRaining()) ? 1 : 0;

        try {
            // Note: track fallback offsets as indices first in case nibbleFallbackBlock grows mid-build
            long liveFlatCnt = 0L;
            long liveDeltaRoaringCnt = 0L;
            long uniformCnt = 0L;
            long fallbackCnt = 0L;
            for (int s = 0; s < nSections; s++) {
                final long secPosLong = ts.sectionCoords.getLong(s);
                final int sx = SectionPos.x(secPosLong);
                final int sy = SectionPos.y(secPosLong);
                final int sz = SectionPos.z(secPosLong);
                final ChunkAccess rawChunk = level.getChunkIfLoadedImmediately(sx, sz);
                if (!(rawChunk instanceof LevelChunk chunk)) {
                    continue;
                }
                final int secIdx = chunk.getSectionIndexFromSectionY(sy);
                if (secIdx < 0 || secIdx >= chunk.paper$getSectionCountRaw()) {
                    continue;
                }

                final long key = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
                int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & tableMask;
                while (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
                    slot = (slot + 1) & tableMask;
                }
                final long descOff = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;

                if (chunk.paper$isSectionEmpty(secIdx)) {
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeUniformDesc(descsSeg, descOff, (byte) 0);
                    uniformCnt++;
                    continue;
                }
                final ColdSectionBackingSpi<BlockState> directSpi = chunk.paper$getDirectBacking(secIdx);
                if (directSpi instanceof GoldLeafOffHeapBlockSectionBacking offHeap
                    && offHeap.tryPinForNativeRead(ts.liveViewTmp)) {
                    ts.pinnedBackings.add(offHeap);
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeLiveFlatDesc(descsSeg, descOff, ts.liveViewTmp);
                    if (ts.liveViewTmp.tileMode == SectionVoxelTileArena.TILE_MODE_LIVE_DELTA_ROARING) {
                        liveDeltaRoaringCnt++;
                    } else if (ts.liveViewTmp.tileMode == SectionVoxelTileArena.TILE_MODE_UNIFORM) {
                        uniformCnt++;
                    } else {
                        liveFlatCnt++;
                    }
                    continue;
                }
                final BlockState uniformState = chunk.paper$getUniformState(secIdx);
                if (uniformState != null) {
                    keysSeg.set(LONG_LE, (long) slot * 8L, key);
                    writeUniformDesc(descsSeg, descOff, SectionVoxelTileArena.classifyBlockState(uniformState));
                    uniformCnt++;
                    continue;
                }
                final LevelChunkSection matSec = chunk.paper$getSectionIfMaterialized(secIdx);
                final LevelChunkSection section = matSec != null ? matSec : chunk.getSection(secIdx);
                final int cachedSlot = ts.getOrBuildCachedFallbackSlot(secPosLong, section);
                if (cachedSlot < 0) {
                    continue;
                }
                final long tileOffsetBytes = (long) cachedSlot * SectionVoxelTileArena.TILE_BYTES;
                keysSeg.set(LONG_LE, (long) slot * 8L, key);
                // Store relative tile offset in payload_ptr slot temporarily; resolve to final base address below
                writeNibbleDescRelative(descsSeg, descOff, tileOffsetBytes, ts.fallbackSummaries[cachedSlot]);
                fallbackTileCount++;
                fallbackCnt++;
            }

            if (fallbackTileCount > 0) {
                final long fallbackBaseAddr = ts.nibbleFallbackBlock.segment().address();
                for (int slot = 0; slot < tableSize; slot++) {
                    if (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
                        final long descOff = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;
                        if (descsSeg.get(ValueLayout.JAVA_BYTE, descOff + 29L) == SectionVoxelTileArena.TILE_MODE_NIBBLE_2KIB) {
                            final long relOff = descsSeg.get(LONG_LE, descOff);
                            descsSeg.set(LONG_LE, descOff, fallbackBaseAddr + relOff);
                        }
                    }
                }
            }

            this.totalLiveFlatReads.addAndGet(liveFlatCnt);
            this.totalLiveDeltaRoaringReads.addAndGet(liveDeltaRoaringCnt);
            this.totalUniformReads.addAndGet(uniformCnt);
            this.totalFallbackTileReads.addAndGet(fallbackCnt);

            // Finalize GlSparseVoxelGrid struct before worker handoff (happens-before immutable, DSN-1)
            final MemorySegment gridSeg = ts.sparseGridBlock.segment();
            gridSeg.set(LONG_LE, 0L, keysSeg.address());
            gridSeg.set(LONG_LE, 8L, descsSeg.address());
            gridSeg.set(INT_LE, 16L, tableMask);
            gridSeg.set(INT_LE, 20L, 0);

            final MemorySegment playersArg = nPlayers > 0 ? ts.playersBlock.segment() : null;
            final AtomicInteger nativeErr = new AtomicInteger(0);
            boolean dispatched = true;
            final boolean canCoalesceInline = this.customDispatcher == null
                && !RegionReadFanOutSpi.isFanOutActive(level, Math.max(nEligible, nKin))
                && (idleWorkers <= 0 || Math.max(nEligible, nKin) < MIN_SLICE_MOBS * 2);

            if (canCoalesceInline && nEligible > 0 && nKin > 0) {
                /* Coalesce GL_OP_MOB_STEP + GL_OP_KINEMATIC_STEP into ONE NativeComputeRing doorbell (TICKLESS-05). */
                final NativeComputeRing ring = this.getOwnedRing();
                final boolean enqMob = ring.enqueueMobStep(
                    1L, inSeg, outSeg, 0, nEligible, playersArg, nPlayers, gridSeg, worldMinY, worldMaxY, daytimeSunFlag
                );
                final boolean enqKin = enqMob && ring.enqueueKinematicStep(
                    2L, inKinSeg, outKinSeg, 0, nKin, playersArg, nPlayers, gridSeg, worldMinY, worldMaxY
                );
                if (!enqKin) {
                    ring.submit();
                    ring.drainCompletions(null);
                    nativeErr.compareAndSet(0, GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL);
                } else {
                    final int rc = ring.submit();
                    if (rc != GoldLeafNativeBridge.GL_OK) {
                        nativeErr.compareAndSet(0, rc);
                    } else {
                        ring.drainCompletions((userData, status, resultCount) -> {
                            if (status != GoldLeafNativeBridge.GL_OK) {
                                nativeErr.compareAndSet(0, status);
                            }
                        });
                    }
                }
            } else {
                if (nEligible > 0) {
                    dispatched = this.dispatchSlices(
                        level,
                        nEligible,
                        idleWorkers,
                        (startIdx, endIdx) -> {
                            final NativeComputeRing ring = this.getOwnedRing();
                            final int rc = ring.enqueueMobStep(
                                1L, inSeg, outSeg, startIdx, endIdx, playersArg, nPlayers, gridSeg, worldMinY, worldMaxY, daytimeSunFlag
                            ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
                            if (rc != GoldLeafNativeBridge.GL_OK) {
                                nativeErr.compareAndSet(0, rc);
                            }
                        }
                    );
                }
                if (dispatched && nativeErr.get() == 0 && nKin > 0) {
                    dispatched = this.dispatchSlices(
                        level,
                        nKin,
                        idleWorkers,
                        (startIdx, endIdx) -> {
                            final NativeComputeRing ring = this.getOwnedRing();
                            final int rc = ring.enqueueKinematicStep(
                                2L, inKinSeg, outKinSeg, startIdx, endIdx, playersArg, nPlayers, gridSeg, worldMinY, worldMaxY
                            ) ? ring.submitSingleAndPollStatus() : GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL;
                            if (rc != GoldLeafNativeBridge.GL_OK) {
                                nativeErr.compareAndSet(0, rc);
                            }
                        }
                    );
                }
            }
            if (!dispatched || nativeErr.get() != 0) {
                this.totalFailedClosed.incrementAndGet();
                return 0;
            }
        } catch (final Throwable t) {
            this.totalFailedClosed.incrementAndGet();
            LOGGER.warn("[GoldLeafParallelMob] Parallel mob pass failed; failing closed to serial vanilla tick", t);
            return 0;
        } finally {
            // Unconditionally release every RAII ActiveSlab pin (S-002)
            for (int i = 0, len = ts.pinnedBackings.size(); i < len; i++) {
                ts.pinnedBackings.get(i).releaseGatherWritePin();
            }
            ts.pinnedBackings.clear();
        }

        // Deterministic serial commit on owning TickThread
        int committed = 0;
        int deferred = 0;
        for (int i = 0; i < nEligible; i++) {
            final long base = (long) i * GoldLeafNativeBridge.GL_PARALLEL_MOB_OUT_BYTES;
            final int status = outSeg.get(INT_LE, base + 64L);
            if ((status & GoldLeafNativeBridge.GL_MOB_OUT_COMMIT_OK) == 0
                || (status & GoldLeafNativeBridge.GL_MOB_OUT_DEFER_TO_SERIAL) != 0) {
                deferred++;
                continue;
            }
            final Mob mob = eligibleMobs.get(i);
            final double outX = outSeg.get(DOUBLE_LE, base);
            final double outY = outSeg.get(DOUBLE_LE, base + 8L);
            final double outZ = outSeg.get(DOUBLE_LE, base + 16L);
            final float outVx = outSeg.get(FLOAT_LE, base + 24L);
            final float outVy = outSeg.get(FLOAT_LE, base + 28L);
            final float outVz = outSeg.get(FLOAT_LE, base + 32L);
            final float outYRot = outSeg.get(FLOAT_LE, base + 36L);
            final float outXRot = outSeg.get(FLOAT_LE, base + 40L);
            final float outGoalX = outSeg.get(FLOAT_LE, base + 44L);
            final float outGoalY = outSeg.get(FLOAT_LE, base + 48L);
            final float outGoalZ = outSeg.get(FLOAT_LE, base + 52L);
            final int outCooldownSigned = outSeg.get(INT_LE, base + 56L);
            final int outRngSeed = outSeg.get(INT_LE, base + 68L);

            mob.setOldPosAndRot();
            // setPosRaw(..., true) updates position, blockPosition, chunkPosition, boundingBox, and levelCallback.onMove()
            mob.setPosRaw(outX, outY, outZ, true);
            mob.setDeltaMovement(outVx, outVy, outVz);
            mob.setYRot(outYRot);
            mob.setYHeadRot(outYRot);
            mob.setYBodyRot(outYRot);
            mob.setXRot(outXRot);
            mob.setOnGround((status & GoldLeafNativeBridge.GL_MOB_OUT_ON_GROUND) != 0);
            mob.tickCount++;
            mob.setNoActionTime(mob.getNoActionTime() + 1);

            mob.paper$c11GoalX = outGoalX;
            mob.paper$c11GoalY = outGoalY;
            mob.paper$c11GoalZ = outGoalZ;
            mob.paper$c11HasGoal = outCooldownSigned >= 0;
            mob.paper$c11WanderCooldown = Math.abs(outCooldownSigned);
            mob.paper$c11RngSeed = outRngSeed;
            mob.paper$setParallelC11Ticked(true);
            committed++;
        }

        int kinCommitted = 0;
        int kinDeferred = 0;
        for (int i = 0; i < nKin; i++) {
            final long base = (long) i * GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_OUT_BYTES;
            final int status = outKinSeg.get(INT_LE, base + 36L);
            if ((status & GoldLeafNativeBridge.GL_KIN_OUT_COMMIT_OK) == 0
                || (status & GoldLeafNativeBridge.GL_KIN_OUT_DEFER_TO_SERIAL) != 0) {
                kinDeferred++;
                continue;
            }
            final Entity entity = eligibleKinematics.get(i);
            if (entity instanceof AbstractArrow arrow) {
                arrow.paper$commitInGroundTick();
                arrow.paper$setParallelC11Ticked(true);
                kinCommitted++;
                continue;
            }
            final double outX = outKinSeg.get(DOUBLE_LE, base);
            final double outY = outKinSeg.get(DOUBLE_LE, base + 8L);
            final double outZ = outKinSeg.get(DOUBLE_LE, base + 16L);
            final float outVx = outKinSeg.get(FLOAT_LE, base + 24L);
            final float outVy = outKinSeg.get(FLOAT_LE, base + 28L);
            final float outVz = outKinSeg.get(FLOAT_LE, base + 32L);
            final boolean onGround = (status & GoldLeafNativeBridge.GL_KIN_OUT_ON_GROUND) != 0;
            entity.setOldPosAndRot();
            entity.setPosRaw(outX, outY, outZ, true);
            entity.setDeltaMovement(outVx, outVy, outVz);
            entity.setOnGround(onGround);
            entity.verticalCollisionBelow = (status & GoldLeafNativeBridge.GL_KIN_OUT_VERTICAL_BELOW) != 0;
            entity.tickCount++;
            if (entity instanceof ItemEntity item) {
                if (item.pickupDelay > 0 && item.pickupDelay != 32767) {
                    item.pickupDelay--;
                }
                if (item.age != -32768) {
                    item.age++;
                }
            } else if (entity instanceof ExperienceOrb orb) {
                orb.paper$incrementAge();
            }
            entity.paper$setParallelC11Ticked(true);
            kinCommitted++;
        }

        this.totalPasses.incrementAndGet();
        this.totalCommitted.addAndGet(committed);
        this.totalDeferred.addAndGet(deferred);
        this.totalKinematicCommitted.addAndGet(kinCommitted);
        this.totalKinematicDeferred.addAndGet(kinDeferred);
        return committed + kinCommitted;
    }

    private boolean dispatchSlices(
        final ServerLevel level,
        final int totalWork,
        final int idleWorkers,
        final RegionReadFanOutSpi.RangeTask task
    ) {
        if (this.customDispatcher != null) {
            return this.customDispatcher.dispatch(totalWork, MIN_SLICE_MOBS, task);
        }
        if (RegionReadFanOutSpi.isFanOutActive(level, totalWork)) {
            return RegionReadFanOutSpi.dispatchRange(totalWork, MIN_SLICE_MOBS, task);
        }
        final int effectiveMax = this.effectiveMaxWorkers();
        final int workers = Math.min(Math.max(1, idleWorkers), effectiveMax);
        final int slices = Math.min(workers + 1, Math.max(1, totalWork / MIN_SLICE_MOBS));
        if (slices <= 1) {
            task.accept(0, totalWork);
            return true;
        }
        final ExecutorService exec = this.getOrCreateExecutor(effectiveMax);
        final int sliceSize = (totalWork + slices - 1) / slices;
        final CountDownLatch latch = new CountDownLatch(slices - 1);
        final AtomicInteger errCount = new AtomicInteger();

        for (int s = 1; s < slices; s++) {
            final int start = s * sliceSize;
            final int end = Math.min(totalWork, start + sliceSize);
            if (start >= end) {
                latch.countDown();
                continue;
            }
            exec.execute(() -> {
                try {
                    task.accept(start, end);
                } catch (final Throwable t) {
                    errCount.incrementAndGet();
                    LOGGER.warn("[GoldLeafParallelMob] Worker slice [{}, {}) failed", start, end, t);
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            task.accept(0, Math.min(totalWork, sliceSize));
        } catch (final Throwable t) {
            errCount.incrementAndGet();
            LOGGER.warn("[GoldLeafParallelMob] Calling-thread slice failed", t);
        } finally {
            boolean interrupted = false;
            while (true) {
                try {
                    latch.await();
                    break;
                } catch (final InterruptedException ie) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return errCount.get() == 0;
    }

    private volatile int ownedExecutorThreads;

    private ExecutorService getOrCreateExecutor(final int desiredThreads) {
        final int threads = Math.max(1, desiredThreads);
        ExecutorService exec = this.ownedExecutor;
        if (exec != null && !exec.isShutdown() && this.ownedExecutorThreads == threads) {
            return exec;
        }
        synchronized (this) {
            exec = this.ownedExecutor;
            if (exec != null && !exec.isShutdown() && this.ownedExecutorThreads == threads) {
                return exec;
            }
            if (exec != null) {
                exec.shutdown();
            }
            final ThreadFactory tf = r -> {
                final Thread t = new Thread(r, "GoldLeaf-ParallelMob-" + this.workerSeq.incrementAndGet());
                t.setDaemon(true);
                return t;
            };
            exec = Executors.newFixedThreadPool(threads, tf);
            this.ownedExecutor = exec;
            this.ownedExecutorThreads = threads;
            return exec;
        }
    }

    private static void writeUniformDesc(final MemorySegment descsSeg, final long base, final byte uniformFlags4) {
        descsSeg.set(LONG_LE, base, 0L);
        descsSeg.set(LONG_LE, base + 8L, 0L);
        descsSeg.set(LONG_LE, base + 16L, 0L);
        descsSeg.set(SHORT_LE, base + 24L, (short) 0);
        descsSeg.set(SHORT_LE, base + 26L, (short) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_UNIFORM);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, uniformFlags4);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    private static void writeLiveFlatDesc(
        final MemorySegment descsSeg,
        final long base,
        final GoldLeafOffHeapBlockSectionBacking.NativeLiveFlatView view
    ) {
        descsSeg.set(LONG_LE, base, view.payloadAddr);
        descsSeg.set(LONG_LE, base + 8L, view.paletteFlagsAddr);
        descsSeg.set(LONG_LE, base + 16L, view.dirtyEntriesAddr);
        descsSeg.set(SHORT_LE, base + 24L, (short) view.dirtySlotCap);
        descsSeg.set(SHORT_LE, base + 26L, (short) view.palLen);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) view.flatBits);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, view.tileMode);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, view.summaryMask);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, view.dirtyIsLinear);
    }

    private static void writeNibbleDescRelative(
        final MemorySegment descsSeg,
        final long base,
        final long relativeOffsetBytes,
        final byte summaryMask
    ) {
        descsSeg.set(LONG_LE, base, relativeOffsetBytes);
        descsSeg.set(LONG_LE, base + 8L, 0L);
        descsSeg.set(LONG_LE, base + 16L, 0L);
        descsSeg.set(SHORT_LE, base + 24L, (short) 0);
        descsSeg.set(SHORT_LE, base + 26L, (short) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 28L, (byte) 0);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_NIBBLE_2KIB);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, summaryMask);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 31L, (byte) 0);
    }

    /**
     * Releases all per-thread pooled off-heap {@link NativeOffHeapAllocator.NativeBlock} arenas
     * and shuts down any owned daemon worker pool cleanly ({@code S-002}).
     */
    public void shutdown() {
        this.enabled = false;
        final long passes = this.totalPasses.get();
        if (passes > 0L || this.totalFailedClosed.get() > 0L) {
            LOGGER.info(
                "[GoldLeafParallelMob] shutdown stats: passes={} committed={} deferred={} liveFlat={} liveDeltaRoaring={} uniform={} fallback={} failedClosed={}",
                passes,
                this.totalCommitted.get(),
                this.totalDeferred.get(),
                this.totalLiveFlatReads.get(),
                this.totalLiveDeltaRoaringReads.get(),
                this.totalUniformReads.get(),
                this.totalFallbackTileReads.get(),
                this.totalFailedClosed.get()
            );
        }
        final ExecutorService exec;
        synchronized (this) {
            exec = this.ownedExecutor;
            this.ownedExecutor = null;
        }
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(2L, java.util.concurrent.TimeUnit.SECONDS);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this.ownedRings) {
            for (int i = 0, len = this.ownedRings.size(); i < len; i++) {
                this.ownedRings.get(i).close();
            }
            this.ownedRings.clear();
        }
        this.workerRing.remove();
        synchronized (this.allScratches) {
            for (int i = 0, len = this.allScratches.size(); i < len; i++) {
                this.allScratches.get(i).close();
            }
            this.allScratches.clear();
        }
        this.threadScratch.remove();
    }
}
