package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.threadedregions.RegionizedServer;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pure server-side per-chunk cross-region block-edit batching pipe implementing
 * {@link PaperCompatLocalitySpi.CrossRegionBlockPipe} ({@code goldleaf-ADR-044} §3, §8.3,
 * {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}, {@code F-001}).
 *
 * <p>Coalesces cross-region block writes from any Bukkit or NMS caller into per-section buffers
 * (promoting at 64 writes to a dense 4,096-entry array with O(1) uniform-section detection),
 * serves gap-free read-your-own-writes (RYOW) across both active and in-flight draining batches,
 * serves resident loaded and cold {@code .lca} snapshots lock-free without tick-thread disk I/O
 * ({@code S-005}), and enforces exclusive single-writer drains strictly on each chunk's owning
 * Folia region tick thread ({@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-005, goldleaf-ADR-009
 * @trace S-001, S-002, S-004, S-005, F-001
 */
public final class CrossRegionBlockEditPipe implements PaperCompatLocalitySpi.CrossRegionBlockPipe {

    private static final Logger LOGGER = LoggerFactory.getLogger(CrossRegionBlockEditPipe.class);
    static final int DENSE_PROMOTION_THRESHOLD = 64;
    static final int SECTION_VOXELS = 4096;

    private static final CrossRegionBlockEditPipe GLOBAL = new CrossRegionBlockEditPipe();

    private final ConcurrentHashMap<WorldChunkKey, ChunkPipeSlot> slots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ServerLevel, Holder<Biome>> fallbackBiomeCache = new ConcurrentHashMap<>();
    private final AtomicLong totalEnqueuedWrites = new AtomicLong();
    private final AtomicLong totalDrainedBatches = new AtomicLong();
    private final AtomicInteger pendingSlotsCount = new AtomicInteger();

    CrossRegionBlockEditPipe() {
    }

    public static CrossRegionBlockEditPipe global() {
        return GLOBAL;
    }

    public long totalEnqueuedWrites() {
        return this.totalEnqueuedWrites.get();
    }

    public long totalDrainedBatches() {
        return this.totalDrainedBatches.get();
    }

    public int pendingSlotCount() {
        return this.slots.size();
    }

    public void resetForTest() {
        this.slots.clear();
        this.fallbackBiomeCache.clear();
        this.pendingSlotsCount.set(0);
    }

    @Override
    public @Nullable Object enqueueBlockEdit(
        final Object serverLevelObj,
        final int x,
        final int y,
        final int z,
        final Object blockStateObj,
        final int flags
    ) {
        if (!(serverLevelObj instanceof ServerLevel level) || !(blockStateObj instanceof BlockState state)) {
            return null;
        }
        return this.enqueueBlockEditInternal(level, x, y, z, state, flags);
    }

    @Override
    public @Nullable Object readBlockState(
        final Object serverLevelObj,
        final int x,
        final int y,
        final int z
    ) {
        if (!(serverLevelObj instanceof ServerLevel level)) {
            return null;
        }
        return this.readBlockStateInternal(level, x, y, z);
    }

    @Override
    public @Nullable Object getOrCreateDeferredChunk(
        final Object serverLevelObj,
        final int chunkX,
        final int chunkZ
    ) {
        if (!(serverLevelObj instanceof ServerLevel level)) {
            return null;
        }
        final WorldChunkKey key = new WorldChunkKey(level, CoordinateUtils.getChunkKey(chunkX, chunkZ));
        final ChunkPipeSlot slot = this.slots.computeIfAbsent(key, ignored -> {
            this.pendingSlotsCount.incrementAndGet();
            return new ChunkPipeSlot(level.getSectionsCount());
        });
        CrossRegionDeferredLevelChunk deferred = slot.deferredChunk;
        if (deferred != null) {
            return deferred;
        }
        final Holder<Biome> fallbackBiome = this.resolveFallbackBiome(level);
        if (fallbackBiome == null) {
            return null;
        }
        synchronized (slot.lock) {
            deferred = slot.deferredChunk;
            if (deferred == null) {
                deferred = new CrossRegionDeferredLevelChunk(level, new ChunkPos(chunkX, chunkZ), fallbackBiome, this);
                slot.deferredChunk = deferred;
            }
            return deferred;
        }
    }

    @Override
    public boolean hasActiveBatch(
        final Object serverLevelObj,
        final int chunkX,
        final int chunkZ
    ) {
        if (!(serverLevelObj instanceof ServerLevel level)) {
            return false;
        }
        final ChunkPipeSlot slot = this.slots.get(new WorldChunkKey(level, CoordinateUtils.getChunkKey(chunkX, chunkZ)));
        if (slot == null) {
            return false;
        }
        return slot.hasPendingOrDraining();
    }

    @Override
    @SuppressWarnings("java:S2583") // RegionizedServer.getInstance() is @NullMarked but null outside server runtime
    public void onChunkBlockChangedOffRegion(
        final Object serverLevelObj,
        final int x,
        final int y,
        final int z
    ) {
        if (!(serverLevelObj instanceof ServerLevel level)) {
            return;
        }
        final int cx = x >> 4;
        final int cz = z >> 4;
        if (this.hasActiveBatch(level, cx, cz)) {
            // The active pipe batch will broadcast a single chunk update upon owning-region drain.
            return;
        }
        final RegionizedServer regionized = RegionizedServer.getInstance();
        if (regionized == null) {
            return;
        }
        final BlockPos immutablePos = new BlockPos(x, y, z);
        regionized.taskQueue.queueChunkTask(level, cx, cz, () -> level.getChunkSource().blockChanged(immutablePos));
    }

    @Override
    public void flushAllForShutdown() {
        // Pending tasks already queued on RegionizedServer#taskQueue drain during shutdown; clear
        // idle deferred-chunk handles so zero references linger across world teardown (S-002).
        this.slots.entrySet().removeIf(entry -> {
            final ChunkPipeSlot slot = entry.getValue();
            synchronized (slot.lock) {
                if (slot.activeBatch == null && slot.drainingBatch == null && !slot.drainScheduled) {
                    slot.deferredChunk = null;
                    this.pendingSlotsCount.decrementAndGet();
                    return true;
                }
                return false;
            }
        });
        this.fallbackBiomeCache.clear();
    }

    @Nullable BlockState enqueueBlockEditInternal(
        final ServerLevel level,
        final int x,
        final int y,
        final int z,
        final BlockState state,
        final int flags
    ) {
        if (y < level.getMinY() || y > level.getMaxY()) {
            return null;
        }
        final int sectionIdx = level.getSectionIndex(y);
        final int sectionCount = level.getSectionsCount();
        if (sectionIdx < 0 || sectionIdx >= sectionCount) {
            return null;
        }
        final int cx = x >> 4;
        final int cz = z >> 4;
        final long chunkKey = CoordinateUtils.getChunkKey(cx, cz);
        final int pos12 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        final WorldChunkKey key = new WorldChunkKey(level, chunkKey);

        final ChunkPipeSlot slot = this.slots.computeIfAbsent(key, ignored -> {
            this.pendingSlotsCount.incrementAndGet();
            return new ChunkPipeSlot(sectionCount);
        });

        final BlockState previous;
        boolean shouldSchedule = false;
        synchronized (slot.lock) {
            final BlockState pendingPrev = slot.readPendingLocked(sectionIdx, pos12);
            if (pendingPrev != null) {
                previous = pendingPrev;
            } else {
                final BlockState resident = readResidentBlockState(level, cx, cz, chunkKey, sectionIdx, x, y, z);
                @SuppressWarnings("java:S2583") // defensive fallback if unloaded/corrupt section yields null
                final BlockState resolvedPrev = resident != null ? resident : Blocks.AIR.defaultBlockState();
                previous = resolvedPrev;
            }
            if (previous == state) {
                if (slot.activeBatch == null && slot.drainingBatch == null && !slot.drainScheduled && slot.deferredChunk == null) {
                    this.removeSlotIfIdle(key, slot);
                }
                return null;
            }
            if (slot.activeBatch == null) {
                slot.activeBatch = new ChunkBatch(sectionCount);
            }
            slot.activeBatch.put(sectionIdx, pos12, state, flags);
            if (!slot.drainScheduled) {
                slot.drainScheduled = true;
                shouldSchedule = true;
            }
        }
        this.totalEnqueuedWrites.incrementAndGet();
        if (shouldSchedule) {
            this.scheduleDrain(level, cx, cz, key, slot);
        }
        return previous;
    }

    @Nullable BlockState readBlockStateInternal(
        final ServerLevel level,
        final int x,
        final int y,
        final int z
    ) {
        if (y < level.getMinY() || y > level.getMaxY()) {
            return Blocks.VOID_AIR.defaultBlockState();
        }
        final int sectionIdx = level.getSectionIndex(y);
        if (sectionIdx < 0 || sectionIdx >= level.getSectionsCount()) {
            return Blocks.VOID_AIR.defaultBlockState();
        }
        final int cx = x >> 4;
        final int cz = z >> 4;
        final long chunkKey = CoordinateUtils.getChunkKey(cx, cz);
        final int pos12 = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        final ChunkPipeSlot slot = this.slots.get(new WorldChunkKey(level, chunkKey));
        if (slot != null) {
            final BlockState pending = slot.readPending(sectionIdx, pos12);
            if (pending != null) {
                return pending;
            }
        }
        return readResidentBlockState(level, cx, cz, chunkKey, sectionIdx, x, y, z);
    }

    private static @Nullable BlockState readResidentBlockState(
        final ServerLevel level,
        final int cx,
        final int cz,
        final long chunkKey,
        final int sectionIdx,
        final int x,
        final int y,
        final int z
    ) {
        // Tier 1: live resident LevelChunk in neighboring Folia region (volatile-safe section reads).
        final LevelChunk loaded = level.getChunkSource().moonrise$getFullChunkIfLoaded(cx, cz);
        if (loaded != null) {
            return loaded.getBlockState(x, y, z);
        }
        // Tier 2: lock-free frozen cold .lca residency snapshot (zero disk I/O, zero hydration, S-005).
        final LcaChunkResidencyCache cache = LcaResidencyManager.global()
            .getCacheIfPresent(level.dimension().identifier().toString());
        if (cache != null) {
            final LcaChunkResidencyCache.FrozenReadSnapshot snapshot = cache.getReadSnapshot(chunkKey);
            if (snapshot != null) {
                final int stateId = snapshot.readRuntimeStateId(sectionIdx, x & 15, y & 15, z & 15);
                if (stateId >= 0) {
                    return Block.stateById(stateId);
                }
            }
        }
        return null;
    }

    private void scheduleDrain(
        final ServerLevel level,
        final int cx,
        final int cz,
        final WorldChunkKey key,
        final ChunkPipeSlot slot
    ) {
        final LevelChunk alreadyLoaded = level.getChunkSource().moonrise$getFullChunkIfLoaded(cx, cz);
        if (alreadyLoaded != null) {
            this.queueOwningRegionDrain(level, cx, cz, key, slot);
            return;
        }
        // Cold .lca fast path: when no live NewChunkHolder exists and the world uses .lca storage,
        // splice the batch directly onto disk off-tick without hydrating the chunk or waking a region (S-005).
        if (ColdLcaDirectBlockEditExecutor.resolveProvider(level) != null
            && !ColdLcaDirectBlockEditExecutor.hasLiveChunkHolder(level, cx, cz)) {
            final ChunkBatch batch;
            synchronized (slot.lock) {
                batch = slot.activeBatch;
                if (batch == null || batch.totalWrites() <= 0) {
                    if (slot.drainingBatch == null) {
                        slot.drainScheduled = false;
                        slot.deferredChunk = null;
                        this.removeSlotIfIdle(key, slot);
                    }
                    return;
                }
                slot.activeBatch = null;
                slot.drainingBatch = batch;
            }
            ColdLcaDirectBlockEditExecutor.tryApplyBatchAsync(level, cx, cz, batch)
                .whenComplete((res, err) -> {
                    if (err == null
                        && res != null
                        && res.outcome() == ColdLcaDirectBlockEditExecutor.Outcome.APPLIED) {
                        this.totalDrainedBatches.incrementAndGet();
                        final boolean hasMore;
                        synchronized (slot.lock) {
                            slot.drainingBatch = null;
                            if (slot.activeBatch == null) {
                                slot.drainScheduled = false;
                                slot.deferredChunk = null;
                                this.removeSlotIfIdle(key, slot);
                                hasMore = false;
                            } else {
                                hasMore = true;
                            }
                        }
                        if (hasMore) {
                            this.scheduleDrain(level, cx, cz, key, slot);
                        }
                        return;
                    }
                    if (err != null) {
                        LOGGER.warn(
                            "CrossRegionBlockEditPipe cold .lca drain failed for {} ({}, {}); falling back live",
                            level.getWorld().getName(), cx, cz, err
                        );
                    }
                    // DSN-2: atomically merge drainingBatch back under synchronized (slot.lock) before
                    // clearing drainingBatch so RYOW readPendingLocked never observes a gap and
                    // newer writes in activeBatch always win.
                    synchronized (slot.lock) {
                        if (slot.activeBatch == null) {
                            slot.activeBatch = batch;
                        } else {
                            slot.activeBatch.mergeFromOlder(batch);
                        }
                        slot.drainingBatch = null;
                    }
                    this.scheduleLiveAsyncChunkDrain(level, cx, cz, key, slot);
                });
            return;
        }
        this.scheduleLiveAsyncChunkDrain(level, cx, cz, key, slot);
    }

    private void scheduleLiveAsyncChunkDrain(
        final ServerLevel level,
        final int cx,
        final int cz,
        final WorldChunkKey key,
        final ChunkPipeSlot slot
    ) {
        // Unloaded chunk: async load without blocking the calling tick thread (S-005), then drain on owning region.
        try {
            level.getWorld().getChunkAtAsync(cx, cz, true).whenComplete((ignoredChunk, err) -> {
                if (err != null) {
                    LOGGER.warn(
                        "CrossRegionBlockEditPipe failed async chunk load for {} ({}, {})",
                        level.getWorld().getName(), cx, cz, err
                    );
                    this.abortDrainOnError(key, slot);
                    return;
                }
                if (TickThread.isTickThreadFor(level, cx, cz)) {
                    // Run inline while getChunkAtAsync still holds the chunk loaded on its owning region (F-001).
                    this.runDrainOnOwningRegion(level, cx, cz, key, slot);
                } else {
                    this.queueOwningRegionDrain(level, cx, cz, key, slot);
                }
            });
        } catch (final Throwable t) {
            LOGGER.warn(
                "CrossRegionBlockEditPipe failed to schedule async chunk load for {} ({}, {})",
                level.getWorld().getName(), cx, cz, t
            );
            this.abortDrainOnError(key, slot);
        }
    }

    @SuppressWarnings("java:S2583") // RegionizedServer.getInstance() is @NullMarked but null outside server runtime
    private void queueOwningRegionDrain(
        final ServerLevel level,
        final int cx,
        final int cz,
        final WorldChunkKey key,
        final ChunkPipeSlot slot
    ) {
        final RegionizedServer regionized = RegionizedServer.getInstance();
        if (regionized == null) {
            this.abortDrainOnError(key, slot);
            return;
        }
        regionized.taskQueue.queueChunkTask(level, cx, cz, () -> this.runDrainOnOwningRegion(level, cx, cz, key, slot));
    }

    private void runDrainOnOwningRegion(
        final ServerLevel level,
        final int cx,
        final int cz,
        final WorldChunkKey key,
        final ChunkPipeSlot slot
    ) {
        // Guard against concurrent Folia region split migrating this chunk (F-001).
        if (!TickThread.isTickThreadFor(level, cx, cz)) {
            this.queueOwningRegionDrain(level, cx, cz, key, slot);
            return;
        }
        final LevelChunk chunk = level.getChunkIfLoaded(cx, cz);
        if (chunk == null) {
            this.scheduleDrain(level, cx, cz, key, slot);
            return;
        }

        boolean reschedule = false;
        for (int round = 0; round < 8; round++) {
            final ChunkBatch batch;
            synchronized (slot.lock) {
                batch = slot.activeBatch;
                slot.activeBatch = null;
                slot.drainingBatch = batch;
            }

            try {
                if (batch != null && batch.totalWrites() > 0) {
                    ServerLevelBulkBlockEditExecutor.applyDirectSectionBatch(level, chunk, batch);
                    this.totalDrainedBatches.incrementAndGet();
                }
            } catch (final Throwable t) {
                LOGGER.warn(
                    "CrossRegionBlockEditPipe failed to apply batch on owning region for {} ({}, {})",
                    level.getWorld().getName(), cx, cz, t
                );
            }

            synchronized (slot.lock) {
                slot.drainingBatch = null;
                if (slot.activeBatch == null) {
                    slot.drainScheduled = false;
                    slot.deferredChunk = null;
                    this.removeSlotIfIdle(key, slot);
                    return;
                }
                if (round == 7) {
                    reschedule = true;
                }
            }
        }
        if (reschedule) {
            this.scheduleDrain(level, cx, cz, key, slot);
        }
    }

    private void abortDrainOnError(final WorldChunkKey key, final ChunkPipeSlot slot) {
        synchronized (slot.lock) {
            slot.drainingBatch = null;
            if (slot.activeBatch != null) {
                // Keep pending work visible only if another caller enqueues; drop broken schedule flag
                // so future writes can retry without wedging the slot (S-004).
                slot.drainScheduled = false;
            } else {
                slot.drainScheduled = false;
                slot.deferredChunk = null;
                this.removeSlotIfIdle(key, slot);
            }
        }
    }

    private void removeSlotIfIdle(final WorldChunkKey key, final ChunkPipeSlot slot) {
        if (this.slots.remove(key, slot)) {
            this.pendingSlotsCount.decrementAndGet();
        }
    }

    private @Nullable Holder<Biome> resolveFallbackBiome(final ServerLevel level) {
        final Holder<Biome> cached = this.fallbackBiomeCache.get(level);
        if (cached != null) {
            return cached;
        }
        try {
            final var registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
            final Holder<Biome> resolved = registry.get(Biomes.PLAINS)
                .map(h -> (Holder<Biome>) h)
                .orElseGet(() -> registry.listElements().findFirst().map(h -> (Holder<Biome>) h).orElse(null));
            if (resolved != null) {
                this.fallbackBiomeCache.putIfAbsent(level, resolved);
            }
            return resolved;
        } catch (final Throwable t) {
            LOGGER.warn("CrossRegionBlockEditPipe could not resolve fallback biome for {}", level.getWorld().getName(), t);
            return null;
        }
    }

    record WorldChunkKey(ServerLevel level, long chunkKey) {
        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof WorldChunkKey other)) {
                return false;
            }
            return this.level == other.level && this.chunkKey == other.chunkKey;
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(this.level) + Long.hashCode(this.chunkKey);
        }
    }

    static final class ChunkPipeSlot {
        final Object lock = new Object();
        @Nullable ChunkBatch activeBatch;
        volatile @Nullable ChunkBatch drainingBatch;
        boolean drainScheduled;
        volatile @Nullable CrossRegionDeferredLevelChunk deferredChunk;

        ChunkPipeSlot(final int sectionCount) {
            // sectionCount retained in activeBatch upon first write
        }

        boolean hasPendingOrDraining() {
            return this.activeBatch != null || this.drainingBatch != null;
        }

        @Nullable BlockState readPending(final int sectionIdx, final int pos12) {
            synchronized (this.lock) {
                return this.readPendingLocked(sectionIdx, pos12);
            }
        }

        @Nullable BlockState readPendingLocked(final int sectionIdx, final int pos12) {
            if (this.activeBatch != null) {
                final BlockState state = this.activeBatch.get(sectionIdx, pos12);
                if (state != null) {
                    return state;
                }
            }
            final ChunkBatch draining = this.drainingBatch;
            if (draining != null) {
                return draining.get(sectionIdx, pos12);
            }
            return null;
        }
    }

    static final class ChunkBatch {
        private final @Nullable SectionEditBuffer[] sections;
        private int totalWrites;
        private boolean notifyClients;

        ChunkBatch(final int sectionCount) {
            this.sections = new SectionEditBuffer[sectionCount];
        }

        void put(final int sectionIdx, final int pos12, final BlockState state, final int flags) {
            SectionEditBuffer buf = this.sections[sectionIdx];
            if (buf == null) {
                buf = new SectionEditBuffer();
                this.sections[sectionIdx] = buf;
            }
            if (buf.put(pos12, state)) {
                this.totalWrites++;
            }
            if ((flags & Block.UPDATE_CLIENTS) != 0 || flags == 0) {
                this.notifyClients = true;
            }
        }

        @Nullable BlockState get(final int sectionIdx, final int pos12) {
            if (sectionIdx < 0 || sectionIdx >= this.sections.length) {
                return null;
            }
            final SectionEditBuffer buf = this.sections[sectionIdx];
            return buf == null ? null : buf.get(pos12);
        }

        int totalWrites() {
            return this.totalWrites;
        }

        boolean notifyClients() {
            return this.notifyClients;
        }

        @Nullable SectionEditBuffer[] sections() {
            return this.sections;
        }

        /**
         * Folds entries from an older fallback batch into {@code this} newer batch without
         * overwriting any coordinate already written in {@code this} (strict newer-wins RYOW).
         */
        void mergeFromOlder(final ChunkBatch older) {
            if (older.notifyClients) {
                this.notifyClients = true;
            }
            final int limit = Math.min(this.sections.length, older.sections.length);
            for (int s = 0; s < limit; s++) {
                final SectionEditBuffer oldBuf = older.sections[s];
                if (oldBuf == null) {
                    continue;
                }
                final SectionEditBuffer curBuf = this.sections[s];
                if (curBuf == null) {
                    this.sections[s] = oldBuf;
                    this.totalWrites += oldBuf.entryCount();
                    continue;
                }
                if (oldBuf.isDense()) {
                    final @Nullable BlockState[] oldDense = oldBuf.denseStates();
                    if (oldDense != null) {
                        for (int pos12 = 0; pos12 < SECTION_VOXELS; pos12++) {
                            final BlockState st = oldDense[pos12];
                            if (st != null && curBuf.get(pos12) == null && curBuf.put(pos12, st)) {
                                this.totalWrites++;
                            }
                        }
                    }
                } else {
                    final int count = oldBuf.sparseCount();
                    final int[] oldPos = oldBuf.sparsePos();
                    final @Nullable BlockState[] oldStates = oldBuf.sparseStates();
                    if (oldPos != null && oldStates != null) {
                        for (int i = 0; i < count; i++) {
                            final int pos12 = oldPos[i];
                            final BlockState st = oldStates[i];
                            if (st != null && curBuf.get(pos12) == null && curBuf.put(pos12, st)) {
                                this.totalWrites++;
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Compact per-section edit buffer: starts as a tiny linear sparse table (16 entries) and
     * promotes at {@value #DENSE_PROMOTION_THRESHOLD} distinct writes to a flat
     * {@code BlockState[4096]} array with O(1) RYOW reads and O(1) uniform-section detection.
     */
    static final class SectionEditBuffer {
        private int @Nullable [] sparsePos;
        private @Nullable BlockState @Nullable [] sparseStates;
        private int sparseCount;
        private @Nullable BlockState @Nullable [] denseStates;
        private int denseCount;
        private @Nullable BlockState uniformCandidate;
        private boolean uniformBroken;

        boolean put(final int pos12, final BlockState state) {
            Objects.requireNonNull(state, "state");
            if (!this.uniformBroken) {
                if (this.uniformCandidate == null) {
                    this.uniformCandidate = state;
                } else if (this.uniformCandidate != state) {
                    this.uniformCandidate = null;
                    this.uniformBroken = true;
                }
            }
            if (this.denseStates != null) {
                final boolean isNew = this.denseStates[pos12] == null;
                this.denseStates[pos12] = state;
                if (isNew) {
                    this.denseCount++;
                }
                return isNew;
            }
            if (this.sparsePos == null) {
                this.sparsePos = new int[16];
                this.sparseStates = new BlockState[16];
                this.sparsePos[0] = pos12;
                this.sparseStates[0] = state;
                this.sparseCount = 1;
                return true;
            }
            for (int i = 0; i < this.sparseCount; i++) {
                if (this.sparsePos[i] == pos12) {
                    this.sparseStates[i] = state;
                    return false;
                }
            }
            if (this.sparseCount >= DENSE_PROMOTION_THRESHOLD) {
                final BlockState[] dense = new BlockState[SECTION_VOXELS];
                for (int i = 0; i < this.sparseCount; i++) {
                    dense[this.sparsePos[i]] = this.sparseStates[i];
                }
                dense[pos12] = state;
                this.denseStates = dense;
                this.denseCount = this.sparseCount + 1;
                this.sparsePos = null;
                this.sparseStates = null;
                this.sparseCount = 0;
                return true;
            }
            if (this.sparseCount == this.sparsePos.length) {
                final int nextLen = Math.min(DENSE_PROMOTION_THRESHOLD, this.sparsePos.length << 1);
                this.sparsePos = Arrays.copyOf(this.sparsePos, nextLen);
                this.sparseStates = Arrays.copyOf(this.sparseStates, nextLen);
            }
            this.sparsePos[this.sparseCount] = pos12;
            this.sparseStates[this.sparseCount] = state;
            this.sparseCount++;
            return true;
        }

        @Nullable BlockState get(final int pos12) {
            if (this.denseStates != null) {
                return this.denseStates[pos12];
            }
            if (this.sparsePos == null) {
                return null;
            }
            for (int i = 0; i < this.sparseCount; i++) {
                if (this.sparsePos[i] == pos12) {
                    return this.sparseStates[i];
                }
            }
            return null;
        }

        boolean isFullUniform() {
            return this.denseStates != null
                && this.denseCount == SECTION_VOXELS
                && !this.uniformBroken
                && this.uniformCandidate != null;
        }

        @Nullable BlockState uniformState() {
            return this.isFullUniform() ? this.uniformCandidate : null;
        }

        boolean isDense() {
            return this.denseStates != null;
        }

        @Nullable BlockState @Nullable [] denseStates() {
            return this.denseStates;
        }

        int sparseCount() {
            return this.sparseCount;
        }

        int entryCount() {
            return this.denseStates != null ? this.denseCount : this.sparseCount;
        }

        int @Nullable [] sparsePos() {
            return this.sparsePos;
        }

        @Nullable BlockState @Nullable [] sparseStates() {
            return this.sparseStates;
        }
    }
}
