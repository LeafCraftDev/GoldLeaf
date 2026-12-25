package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.spi.PlayerWorkingSetPagerSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.network.QuicksilverChunkRefSender;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 implementation of {@link PlayerWorkingSetPagerSpi} unifying
 * {@link PlayerWorkingSetStateMachine}, {@link GhostViewRingTracker} (with refault-distance
 * adaptive eviction), and strictly per-dimension {@link GhostChunkInvalidationRegistry}
 * ({@code goldleaf-ADR-047} {@code PAGER-01..07}).
 *
 * @governedBy goldleaf-ADR-047, goldleaf-ADR-038, goldleaf-ADR-040, goldleaf-ADR-045
 * @trace S-001, S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class GoldLeafWorkingSetPager implements PlayerWorkingSetPagerSpi {

    private static final GoldLeafWorkingSetPager GLOBAL = new GoldLeafWorkingSetPager();
    private static volatile GhostViewRingTracker.@Nullable Config cachedGhostConfig;

    public static GoldLeafWorkingSetPager global() {
        return GLOBAL;
    }

    public static GhostViewRingTracker.Config ghostConfigFromGoldLeaf() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        if (cfg == null || cfg.storage == null) {
            return GhostViewRingTracker.Config.defaults();
        }
        final GoldLeafConfig.Storage s = cfg.storage;
        final boolean enabled = s.ghostViewRingEnabled;
        final int evictMargin = Math.max(1, s.ghostViewRingEvictMarginBeyondSim);
        final int recallHysteresis = Math.max(1, s.ghostViewRingRecallHysteresis);
        final int maxEvictions = Math.max(1, s.ghostViewRingMaxEvictionsPerTick);
        final double triggerRatio = Math.max(0.0D, Math.min(1.0D, s.ghostViewRingTriggerHeapRatio));
        final GhostViewRingTracker.Config cached = cachedGhostConfig;
        if (cached != null
            && cached.enabled() == enabled
            && cached.evictMarginBeyondSim() == evictMargin
            && cached.recallHysteresis() == recallHysteresis
            && cached.maxEvictionsPerTick() == maxEvictions
            && Double.doubleToRawLongBits(cached.triggerHeapRatio()) == Double.doubleToRawLongBits(triggerRatio)) {
            return cached;
        }
        final GhostViewRingTracker.Config fresh = new GhostViewRingTracker.Config(
            enabled,
            evictMargin,
            recallHysteresis,
            maxEvictions,
            triggerRatio
        );
        cachedGhostConfig = fresh;
        return fresh;
    }

    private static String dimensionKeyOf(final @Nullable ServerLevel level) {
        if (level == null || level.dimension() == null || level.dimension().identifier() == null) {
            return "minecraft:overworld";
        }
        return level.dimension().identifier().toString();
    }

    @Override
    public PlayerSession createSession(
        final ServerLevel level,
        final ServerPlayer player,
        final long loaderId
    ) {
        final String dimKey = dimensionKeyOf(level);
        final UUID playerUuid = player != null ? player.getUUID() : null;
        return new SessionImpl(
            dimKey,
            playerUuid,
            loaderId,
            GoldLeafWorkingSetPager::ghostConfigFromGoldLeaf,
            GhostChunkInvalidationRegistry.forDimension(dimKey)
        );
    }

    /**
     * Creates a standalone session for deterministic unit & integration testing without requiring
     * a live {@link ServerLevel} or {@link ServerPlayer}.
     */
    public SessionImpl createTestSession(
        final String dimensionKey,
        final @Nullable UUID playerUuid,
        final long loaderId,
        final Supplier<GhostViewRingTracker.Config> configSupplier
    ) {
        return new SessionImpl(
            dimensionKey,
            playerUuid,
            loaderId,
            configSupplier,
            GhostChunkInvalidationRegistry.forDimension(dimensionKey)
        );
    }

    @Override
    public void onChunkMutated(final ServerLevel level, final long chunkKey) {
        final String dimKey = dimensionKeyOf(level);
        GhostChunkInvalidationRegistry.forDimension(dimKey).onChunkMutated(chunkKey);
        GhostChunkInvalidationRegistry.global().onChunkMutated(chunkKey);
        dev.leafcraft.goldleaf.lod.GoldLeafLodService.global().onChunkMutated(dimKey, chunkKey);
        if (level != null) {
            final io.papermc.paper.threadedregions.RegionizedWorldData worldData = level.getCurrentWorldData();
            if (worldData != null && worldData.paper$extensions != null) {
                dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.POI_NEG_CACHE.get(worldData).onChunkMutated(
                    CoordinateUtils.getChunkX(chunkKey),
                    CoordinateUtils.getChunkZ(chunkKey)
                );
            }
        }
    }

    @Override
    public void onDimensionUnload(final ServerLevel level) {
        final String dimKey = dimensionKeyOf(level);
        GhostChunkInvalidationRegistry.removeDimension(dimKey);
        dev.leafcraft.goldleaf.lod.GoldLeafLodService.global().onDimensionUnload(dimKey);
    }

    /**
     * Region-thread-owned working-set session combining 2-axis state machine, refault-distance
     * ghost tracker, and recalled digest cache ({@code PAGER-01..07}).
     */
    public static final class SessionImpl implements PlayerWorkingSetPagerSpi.PlayerSession {

        private final String dimensionKey;
        private final @Nullable UUID playerUuid;
        private final PlayerWorkingSetStateMachine stateMachine;
        private final GhostViewRingTracker ghostTracker;
        private final Long2LongOpenHashMap recalledGhostDigests;

        SessionImpl(
            final String dimensionKey,
            final @Nullable UUID playerUuid,
            final long loaderId,
            final Supplier<GhostViewRingTracker.Config> configSupplier,
            final GhostChunkInvalidationRegistry invalidationRegistry
        ) {
            this.dimensionKey = Objects.requireNonNull(dimensionKey, "dimensionKey");
            this.playerUuid = playerUuid;
            this.stateMachine = new PlayerWorkingSetStateMachine();
            this.ghostTracker = new GhostViewRingTracker(configSupplier, invalidationRegistry, loaderId);
            this.recalledGhostDigests = new Long2LongOpenHashMap(32);
            this.recalledGhostDigests.defaultReturnValue(GhostViewRingTracker.INVALIDATED_OR_ABSENT);
        }

        public PlayerWorkingSetStateMachine stateMachine() {
            return this.stateMachine;
        }

        public GhostViewRingTracker ghostTracker() {
            return this.ghostTracker;
        }

        @Override
        public long sessionGen() {
            return this.stateMachine.currentSessionGen();
        }

        @Override
        public long bumpSessionGen() {
            return this.stateMachine.bumpSessionGen();
        }

        @Override
        public boolean isGhostViewEnabled() {
            return this.ghostTracker.currentConfig().enabled();
        }

        @Override
        public int effectiveEvictMargin() {
            return this.ghostTracker.effectiveEvictMargin();
        }

        @Override
        public int effectiveMaxEvictionsPerTick(final double heapUsedRatio) {
            return GhostViewRingTracker.effectiveMaxEvictionsPerTick(
                this.ghostTracker.currentConfig(),
                heapUsedRatio
            );
        }

        @Override
        public double triggerHeapRatio() {
            return this.ghostTracker.currentConfig().triggerHeapRatio();
        }

        @Override
        public boolean shouldEvictOuter(
            final int dx,
            final int dz,
            final int effectiveSimDistance,
            final double heapUsedRatio,
            final boolean hasNonPlayerTickets,
            final boolean isUnsaved,
            final boolean isFreshUntouchedOuterChunk,
            final int evictionsThisTick
        ) {
            return this.ghostTracker.shouldEvictToGhost(
                dx,
                dz,
                effectiveSimDistance,
                heapUsedRatio,
                hasNonPlayerTickets,
                isUnsaved,
                isFreshUntouchedOuterChunk,
                evictionsThisTick
            );
        }

        @Override
        public boolean shouldRecallGhost(
            final int dx,
            final int dz,
            final int effectiveSimDistance,
            final double dirX,
            final double dirZ,
            final boolean movingFast
        ) {
            return this.ghostTracker.shouldRecallFromGhost(
                dx,
                dz,
                effectiveSimDistance,
                dirX,
                dirZ,
                movingFast
            );
        }

        @Override
        public void onDirectVisualStreamSubmitted(final long chunkKey) {
            this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.ENTER_VISUAL_DIRECT_LCA,
                this.stateMachine.currentSessionGen(),
                GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT
            );
        }

        @Override
        public boolean onDirectVisualStreamSent(
            final long chunkKey,
            final long lcaDigest,
            final long sessionGen
        ) {
            final PlayerWorkingSetStateMachine.TransitionResult res = this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.DIRECT_LCA_SENT,
                sessionGen,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                lcaDigest
            );
            if (res.discardedStaleSession() || res.afterServer() != PlayerWorkingSetStateMachine.ServerResidencyState.GHOST_DIGEST) {
                return false;
            }
            // Direct-streamed chunks were never evicted from server RAM -> NEVER_EVICTED (PAGER-04).
            this.ghostTracker.markDirectStreamedGhosted(chunkKey, lcaDigest);
            return true;
        }

        @Override
        public boolean onDirectVisualStreamFallback(final long chunkKey, final long sessionGen) {
            final PlayerWorkingSetStateMachine.TransitionResult res = this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.DIRECT_LCA_FAILED,
                sessionGen,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT
            );
            return !res.discardedStaleSession();
        }

        @Override
        public void onServerChunkSent(
            final long chunkKey,
            final @Nullable LevelChunk chunk,
            final boolean inSimRing
        ) {
            final long digest = GhostViewRingTracker.computeSectionEpochDigest(chunk);
            this.stateMachine.recordServerChunkSent(
                chunkKey,
                inSimRing
                    ? PlayerWorkingSetStateMachine.ServerResidencyState.SIM_TICKING
                    : PlayerWorkingSetStateMachine.ServerResidencyState.FULL_COLD,
                digest
            );
            this.recalledGhostDigests.remove(chunkKey);
        }

        @Override
        public void onEvictOuterToGhost(final long chunkKey, final @Nullable LevelChunk chunk) {
            final long digest = GhostViewRingTracker.computeSectionEpochDigest(chunk);
            this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.LEAVE_SIM_RING_TO_GHOST,
                this.stateMachine.currentSessionGen(),
                GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                digest
            );
            this.ghostTracker.markGhosted(chunkKey, digest, true);
        }

        @Override
        public boolean isGhostInvalidated(final long chunkKey) {
            return this.ghostTracker.isInvalidated(chunkKey);
        }

        @Override
        public boolean hasAnyInvalidatedGhost() {
            return this.ghostTracker.hasAnyInvalidated();
        }

        @Override
        public long onRecallGhost(
            final long chunkKey,
            final int activeWorkingSetChunks,
            final int maxEvictMargin,
            final double heapUsedRatio
        ) {
            final long recalledDigest = this.ghostTracker.pollRecallDigest(
                chunkKey,
                activeWorkingSetChunks,
                maxEvictMargin,
                heapUsedRatio
            );
            if (recalledDigest != GhostViewRingTracker.INVALIDATED_OR_ABSENT) {
                this.recalledGhostDigests.put(chunkKey, recalledDigest);
            } else {
                this.recalledGhostDigests.remove(chunkKey);
                this.stateMachine.apply(
                    chunkKey,
                    PlayerWorkingSetStateMachine.Event.CHUNK_MUTATED_INVALIDATE,
                    this.stateMachine.currentSessionGen(),
                    GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                    GhostViewRingTracker.INVALIDATED_OR_ABSENT
                );
            }
            this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.ENTER_SIM_RING,
                this.stateMachine.currentSessionGen(),
                recalledDigest,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT
            );
            return recalledDigest;
        }

        @Override
        public boolean canSkipChunkPacketResend(final long chunkKey, final @Nullable LevelChunk chunk) {
            final long recalledDigest = this.recalledGhostDigests.remove(chunkKey);
            if (recalledDigest == GhostViewRingTracker.INVALIDATED_OR_ABSENT) {
                return false;
            }
            final long currentDigest = GhostViewRingTracker.computeSectionEpochDigest(chunk);
            final boolean cleanDiskReload = chunk != null
                && !chunk.isUnsaved()
                && !chunk.goldleaf$isGeneratedFresh()
                && GhostViewRingTracker.areAllSectionEpochsZero(chunk);
            final boolean skip = this.ghostTracker.canSkipChunkPacketResend(
                recalledDigest,
                currentDigest,
                cleanDiskReload
            );
            final long effectiveCurrentDigest = skip ? recalledDigest : currentDigest;
            this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.RECALL_OR_GEN_COMPLETE,
                this.stateMachine.currentSessionGen(),
                recalledDigest,
                effectiveCurrentDigest
            );
            return skip;
        }

        @Override
        public void clearRecalledDigest(final long chunkKey) {
            this.recalledGhostDigests.remove(chunkKey);
        }

        @Override
        public boolean onLeaveVisualRing(final long chunkKey) {
            this.recalledGhostDigests.remove(chunkKey);
            final PlayerWorkingSetStateMachine.TransitionResult res = this.stateMachine.apply(
                chunkKey,
                PlayerWorkingSetStateMachine.Event.LEAVE_VISUAL_RING,
                this.stateMachine.currentSessionGen(),
                GhostViewRingTracker.INVALIDATED_OR_ABSENT,
                GhostViewRingTracker.INVALIDATED_OR_ABSENT
            );
            final boolean wasGhosted = this.ghostTracker.onLeaveBroadcastView(chunkKey);
            final boolean shouldEmitForget = wasGhosted || res.emitForgetPacket();
            if (shouldEmitForget && this.playerUuid != null) {
                QuicksilverChunkRefSender.global().onPlayerDropChunk(
                    this.playerUuid,
                    this.dimensionKey,
                    CoordinateUtils.getChunkX(chunkKey),
                    CoordinateUtils.getChunkZ(chunkKey)
                );
            }
            return wasGhosted;
        }

        @Override
        public void onChunkTravelStep(final int maxEvictMargin, final double heapUsedRatio) {
            this.ghostTracker.onChunkTravelStep(maxEvictMargin, heapUsedRatio);
        }

        @Override
        public void forEachGhostedChunk(final LongConsumer consumer) {
            this.ghostTracker.forEachGhostedChunk(consumer);
        }

        @Override
        public int ghostedCount() {
            return this.ghostTracker.ghostedCount();
        }

        @Override
        public int transferPreservedTo(
            final PlayerWorkingSetPagerSpi.PlayerSession target,
            final LongPredicate isPreservedInOverlap
        ) {
            if (target instanceof SessionImpl impl) {
                return this.stateMachine.transferPreservedTo(impl.stateMachine, isPreservedInOverlap);
            }
            return 0;
        }

        @Override
        public void onPlayerDisconnect() {
            this.recalledGhostDigests.clear();
            this.ghostTracker.clearAll();
            this.stateMachine.clearAll();
        }
    }
}
