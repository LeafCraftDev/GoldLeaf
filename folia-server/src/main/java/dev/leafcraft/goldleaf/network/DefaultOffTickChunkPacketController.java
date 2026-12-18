package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.GpuChunkWirePipeline;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.GoldLeafFlatBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import dev.leafcraft.goldleaf.worldgen.CompactSectionWritebackApplier;
import dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.configuration.type.EngineMode;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default Layer 2 implementation of {@link OffTickChunkPacketController}
 * ({@code goldleaf-ADR-009} §1.3).
 *
 * <p>Captures an immutable {@link ChunkPacketPlan} guarded by per-section {@code sectionEpoch}
 * values on the owning region thread, constructs {@link ClientboundLevelChunkWithLightPacket}
 * (whose {@code isReady()} gate lets Paper's Async-Anti-Xray and Netty I/O threads run off-tick
 * without reordering packets), and enqueues the packet in strict FIFO order. If any section epoch
 * mutated or preparation/dispatch fails, returns {@code false} so {@code PlayerChunkSender}
 * falls back synchronously instead of ever dropping a chunk ({@code S-004}, {@code S-005}).</p>
 */
public final class DefaultOffTickChunkPacketController implements OffTickChunkPacketController {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultOffTickChunkPacketController.class);
    private static final VarHandle LONG_LE_VIEW =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE_VIEW =
        MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private final AtomicLong offTickSentCount = new AtomicLong();
    private final AtomicLong staleFallbackCount = new AtomicLong();
    private final AtomicLong deferredEncodeCompletedCount = new AtomicLong();
    private final AtomicLong deferredEncodeFallbackCount = new AtomicLong();
    private final AtomicLong wireSliceCacheHitCount = new AtomicLong();
    private final AtomicLong gpuWireCompletedCount = new AtomicLong();
    private final AtomicLong gpuWireRejectColdCount = new AtomicLong();
    private final AtomicLong gpuWireRejectPaletteCount = new AtomicLong();
    private final ConcurrentHashMap<String, WorldAntiXrayProfile> antiXrayProfiles = new ConcurrentHashMap<>();
    private final Object gpuBatcherInitLock = new Object();
    private volatile GpuChunkWirePipeline.@Nullable AsyncBatcher gpuWireBatcher;
    private volatile boolean gpuBatcherChecked;

    private record WorldAntiXrayProfile(
        int engineMode,
        int maxBlockHeight,
        boolean[] opaqueMask,
        boolean[] hiddenOreMask,
        int[] replacementIdsMode2,
        int[] stoneRepl,
        int[] deepslateRepl,
        int[] netherrackRepl,
        int[] endStoneRepl
    ) {
        @Override
        public boolean equals(final @Nullable Object o) {
            return this == o || (o instanceof WorldAntiXrayProfile other
                && this.engineMode == other.engineMode
                && this.maxBlockHeight == other.maxBlockHeight
                && java.util.Arrays.equals(this.opaqueMask, other.opaqueMask)
                && java.util.Arrays.equals(this.hiddenOreMask, other.hiddenOreMask)
                && java.util.Arrays.equals(this.replacementIdsMode2, other.replacementIdsMode2)
                && java.util.Arrays.equals(this.stoneRepl, other.stoneRepl)
                && java.util.Arrays.equals(this.deepslateRepl, other.deepslateRepl)
                && java.util.Arrays.equals(this.netherrackRepl, other.netherrackRepl)
                && java.util.Arrays.equals(this.endStoneRepl, other.endStoneRepl));
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(this.engineMode);
            result = 31 * result + Integer.hashCode(this.maxBlockHeight);
            result = 31 * result + java.util.Arrays.hashCode(this.opaqueMask);
            result = 31 * result + java.util.Arrays.hashCode(this.hiddenOreMask);
            result = 31 * result + java.util.Arrays.hashCode(this.replacementIdsMode2);
            result = 31 * result + java.util.Arrays.hashCode(this.stoneRepl);
            result = 31 * result + java.util.Arrays.hashCode(this.deepslateRepl);
            result = 31 * result + java.util.Arrays.hashCode(this.netherrackRepl);
            result = 31 * result + java.util.Arrays.hashCode(this.endStoneRepl);
            return result;
        }

        @Override
        public String toString() {
            return "WorldAntiXrayProfile[engineMode=" + this.engineMode
                + ", maxBlockHeight=" + this.maxBlockHeight + "]";
        }
    }

    @Override
    public boolean trySendOffTick(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModifyAntiXray
    ) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(chunk, "chunk");
        if (!connection.isAcceptingMessages()) {
            return false;
        }
        final GoldLeafConfig.Network netCfg = GoldLeafConfig.get().network;
        if (!shouldModifyAntiXray) {
            if (!netCfg.offTickChunkPacketEncoding) {
                return false;
            }
            return this.trySendDeferredClean(connection, level, chunk);
        }
        if (!netCfg.antiXrayOffTickEncoding) {
            return false;
        }
        if (netCfg.gpuChunkWirePipelineEnabled && this.trySendDeferredAntiXrayGpu(connection, level, chunk, netCfg)) {
            return true;
        }

        final ChunkPacketPlan plan = ChunkPacketPlan.capture(chunk, true);
        final ClientboundLevelChunkWithLightPacket packet;
        try {
            packet = new ClientboundLevelChunkWithLightPacket(
                chunk,
                level.getLightEngine(),
                null,
                null,
                true
            );
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Off-tick chunk packet preparation failed for ({}, {}); falling back to synchronous send",
                plan.chunkX(),
                plan.chunkZ(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }

        return this.dispatchPreparedPacket(connection, chunk, plan, packet);
    }

    static boolean shouldReuseWireSlice(final boolean wireSliceCacheEnabled, final int activeViewerCount) {
        return wireSliceCacheEnabled && activeViewerCount >= 2;
    }

    private static int countActiveChunkViewers(final ServerLevel level, final LevelChunk chunk) {
        final var nearbyPlayers = level.moonrise$getNearbyPlayers();
        final var trackedChunk = nearbyPlayers.getChunk(chunk.getPos());
        if (trackedChunk == null) {
            return 0;
        }
        final var players = trackedChunk.getPlayers(
            ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.VIEW_DISTANCE
        );
        return players != null ? players.size() : 0;
    }

    /**
     * Clean (non-Anti-Xray) deferred off-tick packet path ({@code goldleaf-ADR-031} §3.1):
     * captures immutable section snapshots on the owning Folia region tick thread, enqueues the
     * {@code ready = false} packet synchronously into {@code connection.send(...)} to preserve
     * strict FIFO ordering, and dispatches wire encoding to {@code GoldLeaf-ChunkEncode-*} workers.
     */
    private boolean trySendDeferredClean(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk
    ) {
        final GoldLeafConfig.Network netCfg = GoldLeafConfig.get().network;
        CompressedWireSliceCache.SliceKey cacheKey = null;
        if (shouldReuseWireSlice(netCfg.wireSliceCacheEnabled, countActiveChunkViewers(level, chunk))) {
            final String worldId = level.dimension().identifier().toString();
            final long contentHash = QuicksilverChunkRefSender.computeChunkContentHash(worldId, chunk);
            cacheKey = new CompressedWireSliceCache.SliceKey(
                worldId,
                chunk.getPos().x(),
                chunk.getPos().z(),
                contentHash
            );
            if (netCfg.directChunkWireBuffers) {
                final ByteBuf cachedDirect = CompressedWireSliceCache.global().acquireUncompressedSlice(cacheKey);
                if (cachedDirect != null) {
                    ClientboundLevelChunkWithLightPacket cachedPacket = null;
                    try {
                        cachedPacket = ClientboundLevelChunkWithLightPacket.createFromEncodedSections(
                            chunk,
                            level.getLightEngine(),
                            cachedDirect
                        );
                        connection.send(cachedPacket);
                        this.offTickSentCount.incrementAndGet();
                        this.wireSliceCacheHitCount.incrementAndGet();
                        return true;
                    } catch (final RuntimeException error) {
                        if (cachedPacket != null) {
                            cachedPacket.goldleaf$releaseDirectResources();
                        } else {
                            ReferenceCountUtil.safeRelease(cachedDirect);
                        }
                        LOGGER.warn(
                            "Cached direct wire-slice packet assembly failed for ({}, {}); falling back to deferred encode",
                            chunk.getPos().x(),
                            chunk.getPos().z(),
                            error
                        );
                    }
                }
            }
            final byte[] cachedSections = CompressedWireSliceCache.global().getEncodedSections(cacheKey);
            if (cachedSections != null) {
                try {
                    final ClientboundLevelChunkWithLightPacket cachedPacket =
                        ClientboundLevelChunkWithLightPacket.createFromEncodedSections(
                            chunk,
                            level.getLightEngine(),
                            cachedSections
                        );
                    connection.send(cachedPacket);
                    this.offTickSentCount.incrementAndGet();
                    this.wireSliceCacheHitCount.incrementAndGet();
                    return true;
                } catch (final RuntimeException error) {
                    LOGGER.warn(
                        "Cached wire-slice packet assembly failed for ({}, {}); falling back to deferred encode",
                        chunk.getPos().x(),
                        chunk.getPos().z(),
                        error
                    );
                }
            }
        }
        // Section-only reuse reads cached wire bytes; avoid unused native deflate + pooled ByteBuf retention.
        final boolean compressSlice = false;
        final Connection netConn = connection.connection;
        final CompressedWireSliceCache.SliceKey finalCacheKey = cacheKey;

        // Primary zero-snapshotCopy() ChunkWireLease + single-pass C11 SIMD wire path (goldleaf-ADR-045 ZCR-04/ZCR-05/ZCR-07).
        // Clean wire encoding (MODE_CLEAN_WIRE) routes directly to single-pass C11 SIMD, reserving GpuChunkWirePipeline
        // for heavy Anti-Xray Mode 1/2 batches.
        final ChunkWireLease lease;
        final ClientboundLevelChunkWithLightPacket packet;
        try {
            final ChunkPos chunkPos = chunk.getPos();
            final ClientboundLevelChunkPacketData data = ClientboundLevelChunkPacketData.createDeferred(chunk);
            final ClientboundLightUpdatePacketData light =
                new ClientboundLightUpdatePacketData(chunkPos, level.getLightEngine(), null, null);
            packet = new ClientboundLevelChunkWithLightPacket(chunkPos.x(), chunkPos.z(), data, light);
            try {
                lease = DeferredChunkSectionCodec.captureChunkWireLease(chunk);
            } catch (final Throwable captureErr) {
                packet.goldleaf$releaseDirectResources();
                throw captureErr;
            }
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Deferred off-tick ChunkWireLease capture failed for ({}, {}); falling back to synchronous send",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        try {
            connection.send(packet);
        } catch (final RuntimeException error) {
            lease.release();
            packet.goldleaf$releaseDirectResources();
            LOGGER.warn(
                "Deferred off-tick chunk packet enqueue failed for ({}, {}); falling back to synchronous send",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        this.offTickSentCount.incrementAndGet();
        final boolean useDirectWire = netCfg.directChunkWireBuffers;
        OffTickChunkPacketController.submitDeferredEncode(() -> {
            if (useDirectWire) {
                this.completeDeferredLeaseDirectOnWorker(
                    packet,
                    lease,
                    netConn,
                    l -> DeferredChunkSectionCodec.encodeChunkWireLeaseToDirect(l, PooledByteBufAllocator.DEFAULT),
                    DeferredChunkSectionCodec::encodeChunkWireLeaseJavaFallback,
                    finalCacheKey,
                    compressSlice
                );
            } else {
                this.completeDeferredLeaseOnWorker(
                    packet,
                    lease,
                    netConn,
                    DeferredChunkSectionCodec::encodeChunkWireLeaseToBytes,
                    DeferredChunkSectionCodec::encodeChunkWireLeaseJavaFallback,
                    finalCacheKey,
                    compressSlice
                );
            }
        });
        return true;
    }

    private boolean trySendDeferredAntiXrayGpu(
        final ServerGamePacketListenerImpl connection,
        final ServerLevel level,
        final LevelChunk chunk,
        final GoldLeafConfig.Network netCfg
    ) {
        final GpuChunkWirePipeline.AsyncBatcher batcher = this.getOrCreateGpuBatcher(netCfg);
        if (batcher == null) {
            return false;
        }
        CompressedWireSliceCache.SliceKey cacheKey = null;
        if (shouldReuseWireSlice(netCfg.wireSliceCacheEnabled, countActiveChunkViewers(level, chunk))) {
            final String worldId = level.dimension().identifier().toString() + "#ax";
            final long contentHash = QuicksilverChunkRefSender.computeChunkContentHash(worldId, chunk);
            cacheKey = new CompressedWireSliceCache.SliceKey(
                worldId,
                chunk.getPos().x(),
                chunk.getPos().z(),
                contentHash
            );
            if (netCfg.directChunkWireBuffers) {
                final ByteBuf cachedDirect = CompressedWireSliceCache.global().acquireUncompressedSlice(cacheKey);
                if (cachedDirect != null) {
                    ClientboundLevelChunkWithLightPacket cachedPacket = null;
                    try {
                        cachedPacket = ClientboundLevelChunkWithLightPacket.createFromEncodedSections(
                            chunk,
                            level.getLightEngine(),
                            cachedDirect
                        );
                        connection.send(cachedPacket);
                        this.offTickSentCount.incrementAndGet();
                        this.wireSliceCacheHitCount.incrementAndGet();
                        return true;
                    } catch (final RuntimeException error) {
                        if (cachedPacket != null) {
                            cachedPacket.goldleaf$releaseDirectResources();
                        } else {
                            ReferenceCountUtil.safeRelease(cachedDirect);
                        }
                        LOGGER.warn(
                            "Cached direct Anti-Xray wire-slice assembly failed for ({}, {}); falling back",
                            chunk.getPos().x(),
                            chunk.getPos().z(),
                            error
                        );
                    }
                }
            }
            final byte[] cachedSections = CompressedWireSliceCache.global().getEncodedSections(cacheKey);
            if (cachedSections != null) {
                try {
                    final ClientboundLevelChunkWithLightPacket cachedPacket =
                        ClientboundLevelChunkWithLightPacket.createFromEncodedSections(
                            chunk,
                            level.getLightEngine(),
                            cachedSections
                        );
                    connection.send(cachedPacket);
                    this.offTickSentCount.incrementAndGet();
                    this.wireSliceCacheHitCount.incrementAndGet();
                    return true;
                } catch (final RuntimeException error) {
                    LOGGER.warn(
                        "Cached Anti-Xray wire-slice assembly failed for ({}, {}); falling back",
                        chunk.getPos().x(),
                        chunk.getPos().z(),
                        error
                    );
                }
            }
        }
        if (!this.isChunkGpuWireEligible(chunk)) {
            this.gpuWireRejectColdCount.incrementAndGet();
            return false;
        }
        final ChunkWireLease lease;
        final ClientboundLevelChunkWithLightPacket packet;
        try {
            final ChunkPos chunkPos = chunk.getPos();
            final ClientboundLevelChunkPacketData data = ClientboundLevelChunkPacketData.createDeferred(chunk);
            final ClientboundLightUpdatePacketData light =
                new ClientboundLightUpdatePacketData(chunkPos, level.getLightEngine(), null, null);
            packet = new ClientboundLevelChunkWithLightPacket(chunkPos.x(), chunkPos.z(), data, light);
            try {
                lease = DeferredChunkSectionCodec.captureChunkWireLease(chunk);
            } catch (final Throwable captureErr) {
                packet.goldleaf$releaseDirectResources();
                throw captureErr;
            }
        } catch (final RuntimeException error) {
            LOGGER.warn(
                "Deferred Anti-Xray ChunkWireLease capture failed for ({}, {}); falling back to CPU Anti-Xray",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            return false;
        }
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> gpuSections =
            this.tryBuildGpuWireSectionsFromLease(lease, level, chunk, true);
        if (gpuSections == null) {
            lease.release();
            packet.goldleaf$releaseDirectResources();
            return false;
        }
        try {
            connection.send(packet);
        } catch (final RuntimeException error) {
            lease.release();
            packet.goldleaf$releaseDirectResources();
            LOGGER.warn(
                "Deferred Anti-Xray GPU packet enqueue failed for ({}, {}); falling back to CPU Anti-Xray",
                chunk.getPos().x(),
                chunk.getPos().z(),
                error
            );
            return false;
        }
        this.offTickSentCount.incrementAndGet();
        final Connection netConn = connection.connection;
        final CompressedWireSliceCache.SliceKey finalCacheKey = cacheKey;
        final boolean compressSlice = false;
        final boolean directBuffers = netCfg.directChunkWireBuffers;
        if (!this.submitDeferredLeaseViaGpuPipeline(
            packet,
            lease,
            netConn,
            gpuSections,
            batcher,
            finalCacheKey,
            compressSlice,
            directBuffers
        )) {
            OffTickChunkPacketController.submitDeferredEncode(() ->
                this.completeAntiXrayLeaseFallbackOnWorker(
                    packet,
                    lease,
                    netConn,
                    gpuSections,
                    finalCacheKey,
                    compressSlice,
                    directBuffers
                )
            );
        }
        return true;
    }

    private GpuChunkWirePipeline.@Nullable AsyncBatcher getOrCreateGpuBatcher(final GoldLeafConfig.Network netCfg) {
        if (this.gpuBatcherChecked) {
            return this.gpuWireBatcher;
        }
        synchronized (this.gpuBatcherInitLock) {
            if (this.gpuBatcherChecked) {
                return this.gpuWireBatcher;
            }
            if (GoldLeafOpenClBridge.isAvailable()) {
                final GoldLeafComputeServiceImpl computeService = GoldLeafComputeServiceImpl.global();
                final boolean unifiedIgpu = GoldLeafOpenClBridge.deviceIsUnifiedMemory(0);
                final GoldLeafConfig cfg = GoldLeafConfig.get();
                final int minSections = resolveGpuWireMinSections(netCfg, cfg != null ? cfg.compute : null, unifiedIgpu); // NOSONAR java:S2583 defensive startup guard
                final long windowNanos = Math.max(1, Math.min(10, netCfg.gpuChunkWireBatchWindowMs)) * 1_000_000L;
                this.gpuWireBatcher = new GpuChunkWirePipeline.AsyncBatcher(
                    computeService,
                    GoldLeafWorkloadArbiter.global(),
                    computeService.gpuCircuitBreaker(),
                    minSections,
                    windowNanos
                );
                LOGGER.info(
                    "[GoldLeaf-GpuWirePipe] Active fire-and-forget GPU chunk wire batcher (minSections={}, unifiedIgpu={}, windowMs={})",
                    minSections,
                    unifiedIgpu,
                    netCfg.gpuChunkWireBatchWindowMs
                );
            } else {
                LOGGER.warn(
                    "[GoldLeaf-GpuWirePipe] network.gpu-chunk-wire-pipeline-enabled is true but OpenCL GPU is unavailable; falling back to CPU"
                );
            }
            this.gpuBatcherChecked = true;
            return this.gpuWireBatcher;
        }
    }

    /**
     * Resolves the minimum coalesced section threshold for GPU chunk wire packing, honoring
     * {@code compute.arbiter.wire-unpack-igpu-min-sections} on unified-memory iGPUs/APUs
     * ({@code goldleaf-ADR-031}, {@code goldleaf-ADR-029} §3).
     */
    public static int resolveGpuWireMinSections(
        final GoldLeafConfig.Network netCfg,
        final GoldLeafConfig.@Nullable Compute computeCfg,
        final boolean unifiedMemoryIgpu
    ) {
        final int configured = Math.max(1, Math.min(256, netCfg.gpuChunkWireMinSections));
        if (unifiedMemoryIgpu && computeCfg != null && computeCfg.arbiter != null) {
            final int igpuMin = Math.max(1, Math.min(256, computeCfg.arbiter.wireUnpackIgpuMinSections));
            return Math.min(configured, igpuMin);
        }
        return configured;
    }

    private WorldAntiXrayProfile getOrBuildAntiXrayProfile(final ServerLevel level) {
        final String worldKey = level.dimension().identifier().toString();
        return this.antiXrayProfiles.computeIfAbsent(worldKey, ignored -> {
            final WorldConfiguration.Anticheat.AntiXray cfg = level.paperConfig().anticheat.antiXray;
            final int mode = cfg.engineMode == EngineMode.HIDE
                ? GpuChunkWirePipeline.MODE_ANTIXRAY_1
                : GpuChunkWirePipeline.MODE_ANTIXRAY_2;
            final int maxBlockHeight = (cfg.maxBlockHeight >> 4) << 4;
            final int registrySize = Block.BLOCK_STATE_REGISTRY.size();
            final boolean[] opaqueMask = new boolean[registrySize];
            final boolean[] hiddenOreMask = new boolean[registrySize];
            final EmptyLevelChunk emptyChunk = new EmptyLevelChunk(
                level,
                new ChunkPos(0, 0),
                level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)
            );
            final BlockPos zeroPos = BlockPos.ZERO;
            for (int id = 0; id < registrySize; id++) {
                final BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
                if (state != null) {
                    opaqueMask[id] = (state.isRedstoneConductor(emptyChunk, zeroPos)
                        && !state.is(Blocks.SPAWNER)
                        && !state.is(Blocks.BARRIER)
                        && !state.is(Blocks.SHULKER_BOX)
                        && !state.is(Blocks.SLIME_BLOCK)
                        && !state.is(Blocks.MANGROVE_ROOTS))
                        || (cfg.lavaObscures && state == Blocks.LAVA.defaultBlockState());
                }
            }
            final List<Block> toObfuscate = new ArrayList<>();
            final Set<Integer> replSet = new LinkedHashSet<>();
            if (mode == GpuChunkWirePipeline.MODE_ANTIXRAY_1) {
                toObfuscate.addAll(cfg.hiddenBlocks);
            } else {
                toObfuscate.addAll(cfg.replacementBlocks);
                for (final Block b : cfg.hiddenBlocks) {
                    if (b != null && !(b instanceof EntityBlock)) {
                        toObfuscate.add(b);
                        if (replSet.size() < GpuChunkWirePipeline.MAX_REPLACEMENTS) {
                            replSet.add(Block.getId(b.defaultBlockState()));
                        }
                    }
                }
            }
            for (final Block block : toObfuscate) {
                if (block != null && !block.defaultBlockState().isAir()) {
                    for (final BlockState state : block.getStateDefinition().getPossibleStates()) {
                        final int id = Block.getId(state);
                        if (id >= 0 && id < registrySize) {
                            hiddenOreMask[id] = true;
                        }
                    }
                }
            }
            if (replSet.isEmpty()) {
                replSet.add(Block.getId(Blocks.DIAMOND_ORE.defaultBlockState()));
            }
            final int[] replMode2 = replSet.stream().mapToInt(Integer::intValue).toArray();
            return new WorldAntiXrayProfile(
                mode,
                maxBlockHeight,
                opaqueMask,
                hiddenOreMask,
                replMode2,
                new int[] { Block.getId(Blocks.STONE.defaultBlockState()) },
                new int[] { Block.getId(Blocks.DEEPSLATE.defaultBlockState()) },
                new int[] { Block.getId(Blocks.NETHERRACK.defaultBlockState()) },
                new int[] { Block.getId(Blocks.END_STONE.defaultBlockState()) }
            );
        });
    }

    private boolean isChunkGpuWireEligible(final LevelChunk chunk) {
        final ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi desc = chunk.paper$getSparseDescriptor();
        final int count = chunk.paper$getSectionCountRaw();
        for (int i = 0; i < count; i++) {
            final LevelChunkSection section = chunk.paper$getSectionIfMaterialized(i);
            final ColdSectionBackingSpi<BlockState> cold;
            if (section != null) {
                final ColdSectionBackingSpi<BlockState> direct = section.paper$getDirectBacking();
                if (direct != null) {
                    cold = direct;
                } else if (!section.paper$hasMaterializedStates()) {
                    continue;
                } else {
                    cold = section.getStates().paper$getColdBacking();
                }
            } else if (desc != null) {
                cold = desc.getDirectBacking(i);
            } else {
                cold = chunk.getSection(i).getStates().paper$getColdBacking();
            }
            if (cold != null) {
                if (!isColdBackingGpuWireEligible(cold)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Builds GPU wire section inputs directly from a zero-{@code snapshotCopy()}
     * {@link ChunkWireLease}, binding clean {@code BLOCK_MODE_FLAT_BITPACK} {@code ActiveSlab}
     * slices as off-heap {@link MemorySegment}s with zero heap {@code long[256]} extraction
     * ({@code goldleaf-ADR-045} ZCR-07, {@code S-001}, {@code S-002}).
     */
    @Nullable List<GpuChunkWirePipeline.PalettedWireSectionInput> tryBuildGpuWireSectionsFromLease(
        final ChunkWireLease lease,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModifyAntiXray
    ) {
        final WorldAntiXrayProfile profile = shouldModifyAntiXray ? this.getOrBuildAntiXrayProfile(level) : null;
        final int count = lease.sectionCount();
        final byte[] packedBiomes = lease.packedBiomeBytes();
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final int bioOff = lease.biomeOffset(i);
            final int bioLen = lease.biomeLength(i);
            final byte[] biomeBytes = Arrays.copyOfRange(packedBiomes, bioOff, bioOff + bioLen);

            final int sectionBottomY = chunk.getSectionYFromSectionIndex(i) << 4;
            final boolean applyAntiXray = profile != null && sectionBottomY < profile.maxBlockHeight();
            final int secMode = applyAntiXray ? profile.engineMode() : GpuChunkWirePipeline.MODE_CLEAN_WIRE;
            final int[] replIds;
            if (!applyAntiXray) {
                replIds = null;
            } else if (secMode == GpuChunkWirePipeline.MODE_ANTIXRAY_1) {
                replIds = switch (level.getWorld().getEnvironment()) {
                    case NETHER -> profile.netherrackRepl();
                    case THE_END -> profile.endStoneRepl();
                    default -> sectionBottomY < 0 ? profile.deepslateRepl() : profile.stoneRepl();
                };
            } else {
                replIds = profile.replacementIdsMode2();
            }

            final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot offSlot = lease.offHeapSlot(i);
            final GpuChunkWirePipeline.PalettedWireSectionInput gpuSec;
            if (offSlot != null) {
                if (offSlot.blockMode == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
                    && offSlot.dirtySlotCap == 0
                    && offSlot.paletteRuntimeIds.length >= 2
                    && offSlot.paletteRuntimeIds.length <= GpuChunkWirePipeline.MAX_LOCAL_PALETTE
                    && isSupportedOffHeapGpuFlatBits(offSlot.flatBits)
                    && offSlot.payloadAddr != 0L
                    && offSlot.payloadLen > 0) {
                    final MemorySegment offSeg = MemorySegment.ofAddress(offSlot.payloadAddr)
                        .reinterpret(offSlot.payloadLen);
                    gpuSec = GpuChunkWirePipeline.fromOffHeapFlatSection(
                        lease.nonEmptyCount(i),
                        lease.fluidCount(i),
                        offSlot.paletteRuntimeIds,
                        offSlot.flatBits,
                        offSeg,
                        biomeBytes,
                        secMode,
                        applyAntiXray ? profile.hiddenOreMask() : null,
                        applyAntiXray ? profile.opaqueMask() : null,
                        null,
                        replIds,
                        null,
                        false,
                        false
                    );
                } else {
                    this.gpuWireRejectColdCount.incrementAndGet();
                    return null;
                }
            } else if (lease.legacyColdSnapshot(i) != null) {
                if (lease.legacyColdSnapshot(i) instanceof GoldLeafFlatBlockSectionBacking flat
                    && flat.dirtyCount() == 0
                    && flat.paletteRuntimeIds().length >= 2
                    && flat.paletteRuntimeIds().length <= 16
                    && flat.bitsPerVoxel() >= 1
                    && flat.bitsPerVoxel() <= 4) {
                    gpuSec = GpuChunkWirePipeline.fromPalettedSection(
                        lease.nonEmptyCount(i),
                        lease.fluidCount(i),
                        flat.paletteRuntimeIds(),
                        4,
                        extractFlatBackingTo4BitLongs(flat),
                        biomeBytes,
                        secMode,
                        applyAntiXray ? profile.hiddenOreMask() : null,
                        applyAntiXray ? profile.opaqueMask() : null,
                        null,
                        replIds,
                        null,
                        false,
                        false
                    );
                } else {
                    this.gpuWireRejectColdCount.incrementAndGet();
                    return null;
                }
            } else if (lease.hotStateSnapshot(i) != null) {
                final PalettedContainer.Data<BlockState> data = lease.hotStateSnapshot(i).data;
                final int bits = data.storage().getBits();
                if (bits == 0) {
                    gpuSec = GpuChunkWirePipeline.fromPalettedSection(
                        lease.nonEmptyCount(i),
                        lease.fluidCount(i),
                        new int[] { Block.getId(data.palette().valueFor(0)) },
                        0,
                        new long[0],
                        biomeBytes,
                        secMode,
                        applyAntiXray ? profile.hiddenOreMask() : null,
                        applyAntiXray ? profile.opaqueMask() : null,
                        null,
                        replIds,
                        null,
                        false,
                        false
                    );
                } else if (bits >= 4
                    && bits <= 8
                    && !(data.configuration() instanceof Configuration.Global)) {
                    final Palette<BlockState> pal = data.palette();
                    final int palSize = pal.getSize();
                    if (palSize <= 0 || palSize > GpuChunkWirePipeline.MAX_LOCAL_PALETTE) {
                        this.gpuWireRejectPaletteCount.incrementAndGet();
                        return null;
                    }
                    final int[] paletteGlobalIds = new int[palSize];
                    for (int p = 0; p < palSize; p++) {
                        paletteGlobalIds[p] = Block.getId(pal.valueFor(p));
                    }
                    gpuSec = GpuChunkWirePipeline.fromPalettedSection(
                        lease.nonEmptyCount(i),
                        lease.fluidCount(i),
                        paletteGlobalIds,
                        bits,
                        data.storage().getRaw(),
                        biomeBytes,
                        secMode,
                        applyAntiXray ? profile.hiddenOreMask() : null,
                        applyAntiXray ? profile.opaqueMask() : null,
                        null,
                        replIds,
                        null,
                        false,
                        false
                    );
                } else {
                    this.gpuWireRejectPaletteCount.incrementAndGet();
                    return null;
                }
            } else if (lease.uniformStateId(i) >= 0) {
                gpuSec = GpuChunkWirePipeline.fromPalettedSection(
                    lease.nonEmptyCount(i),
                    lease.fluidCount(i),
                    new int[] { lease.uniformStateId(i) },
                    0,
                    new long[0],
                    biomeBytes,
                    secMode,
                    applyAntiXray ? profile.hiddenOreMask() : null,
                    applyAntiXray ? profile.opaqueMask() : null,
                    null,
                    replIds,
                    null,
                    false,
                    false
                );
            } else {
                return null;
            }
            if (gpuSec == null) {
                this.gpuWireRejectPaletteCount.incrementAndGet();
                return null;
            }
            out.add(gpuSec);
        }
        return out;
    }

    static boolean isSupportedOffHeapGpuFlatBits(final int flatBits) {
        return flatBits == 1 || flatBits == 2 || flatBits == 3 || flatBits == 4 || flatBits == 8;
    }

    private @Nullable List<GpuChunkWirePipeline.PalettedWireSectionInput> tryBuildGpuWireSections(
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snapshots,
        final ServerLevel level,
        final LevelChunk chunk,
        final boolean shouldModifyAntiXray
    ) {
        final WorldAntiXrayProfile profile = shouldModifyAntiXray ? this.getOrBuildAntiXrayProfile(level) : null;
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> out = new ArrayList<>(snapshots.length);
        for (int i = 0; i < snapshots.length; i++) {
            final ClientboundLevelChunkPacketData.SectionEncodeSnapshot snap = snapshots[i];
            if (snap == null) {
                return null;
            }
            final int biomeSize = snap.biomesSnapshot().getSerializedSize();
            final byte[] biomeBytes = new byte[biomeSize];
            final ByteBuf rawBio = Unpooled.wrappedBuffer(biomeBytes);
            rawBio.writerIndex(0);
            snap.biomesSnapshot().write(new FriendlyByteBuf(rawBio), null, i);
            if (rawBio.writerIndex() != biomeSize) {
                return null;
            }

            final int sectionBottomY = chunk.getSectionYFromSectionIndex(i) << 4;
            final boolean applyAntiXray = profile != null && sectionBottomY < profile.maxBlockHeight();
            final int secMode = applyAntiXray ? profile.engineMode() : GpuChunkWirePipeline.MODE_CLEAN_WIRE;
            final int[] replIds;
            if (!applyAntiXray) {
                replIds = null;
            } else if (secMode == GpuChunkWirePipeline.MODE_ANTIXRAY_1) {
                replIds = switch (level.getWorld().getEnvironment()) {
                    case NETHER -> profile.netherrackRepl();
                    case THE_END -> profile.endStoneRepl();
                    default -> sectionBottomY < 0 ? profile.deepslateRepl() : profile.stoneRepl();
                };
            } else {
                replIds = profile.replacementIdsMode2();
            }

            final int[] paletteGlobalIds;
            final int inputBits;
            final long[] packedLongs;
            if (snap.coldBackingSnapshot() != null) {
                if (snap.coldBackingSnapshot() instanceof GoldLeafOffHeapBlockSectionBacking offHeap
                    && offHeap.blockMode() == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
                    && offHeap.dirtyCount() == 0
                    && offHeap.paletteRuntimeIds().length >= 2
                    && offHeap.paletteRuntimeIds().length <= 16
                    && offHeap.flatBits() >= 1
                    && offHeap.flatBits() <= 4) {
                    final long[] extracted = offHeap.extractFlatBitpackTo4BitLongs();
                    if (extracted == null) {
                        this.gpuWireRejectColdCount.incrementAndGet();
                        return null;
                    }
                    paletteGlobalIds = offHeap.paletteRuntimeIds();
                    inputBits = 4;
                    packedLongs = extracted;
                } else if (snap.coldBackingSnapshot() instanceof GoldLeafFlatBlockSectionBacking flat
                    && flat.dirtyCount() == 0
                    && flat.paletteRuntimeIds().length >= 2
                    && flat.paletteRuntimeIds().length <= 16
                    && flat.bitsPerVoxel() >= 1
                    && flat.bitsPerVoxel() <= 4) {
                    paletteGlobalIds = flat.paletteRuntimeIds();
                    inputBits = 4;
                    packedLongs = extractFlatBackingTo4BitLongs(flat);
                } else {
                    this.gpuWireRejectColdCount.incrementAndGet();
                    return null;
                }
            } else if (snap.uniformState() != null) {
                paletteGlobalIds = new int[] { Block.getId(snap.uniformState()) };
                inputBits = 0;
                packedLongs = new long[0];
            } else if (snap.hotStatesSnapshot() != null) {
                final PalettedContainer.Data<BlockState> data = snap.hotStatesSnapshot().data;
                final int bits = data.storage().getBits();
                if (bits == 0) {
                    paletteGlobalIds = new int[] { Block.getId(data.palette().valueFor(0)) };
                    inputBits = 0;
                    packedLongs = new long[0];
                } else if (bits >= 4
                    && bits <= 8
                    && !(data.configuration() instanceof Configuration.Global)) {
                    final Palette<BlockState> pal = data.palette();
                    final int palSize = pal.getSize();
                    if (palSize <= 0 || palSize > GpuChunkWirePipeline.MAX_LOCAL_PALETTE) {
                        this.gpuWireRejectPaletteCount.incrementAndGet();
                        return null;
                    }
                    paletteGlobalIds = new int[palSize];
                    for (int p = 0; p < palSize; p++) {
                        paletteGlobalIds[p] = Block.getId(pal.valueFor(p));
                    }
                    inputBits = bits;
                    packedLongs = data.storage().getRaw();
                } else {
                    this.gpuWireRejectPaletteCount.incrementAndGet();
                    return null;
                }
            } else {
                return null;
            }

            final GpuChunkWirePipeline.PalettedWireSectionInput gpuSec = GpuChunkWirePipeline.fromPalettedSection(
                snap.nonEmptyBlockCount(),
                snap.fluidCount(),
                paletteGlobalIds,
                inputBits,
                packedLongs,
                biomeBytes,
                secMode,
                applyAntiXray ? profile.hiddenOreMask() : null,
                applyAntiXray ? profile.opaqueMask() : null,
                null,
                replIds,
                null,
                false,
                false
            );
            if (gpuSec == null) {
                this.gpuWireRejectPaletteCount.incrementAndGet();
                return null;
            }
            out.add(gpuSec);
        }
        return out;
    }

    public static boolean isColdBackingGpuWireEligible(final ColdSectionBackingSpi<BlockState> cold) {
        if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
            return offHeap.blockMode() == GoldLeafOffHeapBlockSectionBacking.BLOCK_MODE_FLAT_BITPACK
                && offHeap.dirtyCount() == 0
                && offHeap.paletteRuntimeIds().length >= 2
                && offHeap.paletteRuntimeIds().length <= GpuChunkWirePipeline.MAX_LOCAL_PALETTE
                && isSupportedOffHeapGpuFlatBits(offHeap.flatBits());
        }
        return cold instanceof GoldLeafFlatBlockSectionBacking flat
            && flat.dirtyCount() == 0
            && flat.paletteRuntimeIds().length >= 2
            && flat.paletteRuntimeIds().length <= 16
            && flat.bitsPerVoxel() >= 1
            && flat.bitsPerVoxel() <= 4;
    }

    private static long[] extractFlatBackingTo4BitLongs(final GoldLeafFlatBlockSectionBacking flat) {
        final byte[] bytes = flat.flatBytes();
        final int bpv = flat.bitsPerVoxel();
        final long[] longs = new long[256];
        if (bpv == 4) {
            for (int w = 0; w < 256; w++) {
                longs[w] = (long) LONG_LE_VIEW.get(bytes, w << 3);
            }
            return longs;
        }
        if (bpv == 2) {
            for (int w = 0; w < 256; w++) {
                longs[w] = CompactSectionWritebackApplier.spread2To4((int) INT_LE_VIEW.get(bytes, w << 2));
            }
            return longs;
        }
        if (bpv == 1) {
            for (int w = 0; w < 256; w++) {
                final int bits16 = (bytes[w << 1] & 0xFF) | ((bytes[(w << 1) | 1] & 0xFF) << 8);
                long x = bits16 & 0xFFFFL;
                x = (x | (x << 24)) & 0x0000_00FF_0000_00FFL;
                x = (x | (x << 12)) & 0x000F_000F_000F_000FL;
                x = (x | (x << 6)) & 0x0303_0303_0303_0303L;
                x = (x | (x << 3)) & 0x1111_1111_1111_1111L;
                longs[w] = x;
            }
            return longs;
        }
        // bpv == 3
        for (int w = 0; w < 256; w++) {
            final int base = w << 4;
            long out = 0L;
            for (int k = 0; k < 16; k++) {
                final int bitPos = (base + k) * 3;
                final int byteIdx = bitPos >>> 3;
                final int b0 = bytes[byteIdx] & 0xFF;
                final int b1 = (byteIdx + 1 < bytes.length) ? (bytes[byteIdx + 1] & 0xFF) : 0;
                final int ord = ((b0 | (b1 << 8)) >>> (bitPos & 7)) & 7;
                out |= ((long) ord) << (k << 2);
            }
            longs[w] = out;
        }
        return longs;
    }

    /**
     * Worker-side completion and fail-closed recovery for deferred chunk packets
     * ({@code goldleaf-ADR-031} §3.1, {@code S-001}, {@code S-002}, {@code S-004}).
     * Package-private with injectable encoders for Gate 1 fault-injection tests.
     */
    void completeDeferredOnWorker(
        final ClientboundLevelChunkWithLightPacket.DeferredChunkPacket deferred,
        final @Nullable Connection netConn,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> primaryEncoder,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> fallbackEncoder
    ) {
        this.completeDeferredOnWorker(deferred, netConn, primaryEncoder, fallbackEncoder, null, false);
    }

    void completeDeferredOnWorker(
        final ClientboundLevelChunkWithLightPacket.DeferredChunkPacket deferred,
        final @Nullable Connection netConn,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> primaryEncoder,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> fallbackEncoder,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice
    ) {
        final ClientboundLevelChunkWithLightPacket packet = deferred.packet();
        try {
            final byte[] encoded = Objects.requireNonNull(primaryEncoder.apply(deferred.sections()), "encoded");
            packet.chunkData().completeDeferredBuffer(encoded);
            if (cacheKey != null) {
                try {
                    CompressedWireSliceCache.global().putEncodedSections(cacheKey, encoded, compressSlice);
                } catch (final Throwable cacheErr) {
                    LOGGER.warn(
                        "Failed to populate CompressedWireSliceCache for ({}, {}); continuing uncached",
                        packet.x(),
                        packet.z(),
                        cacheErr
                    );
                }
            }
            this.deferredEncodeCompletedCount.incrementAndGet();
        } catch (final Throwable primaryErr) {
            this.deferredEncodeFallbackCount.incrementAndGet();
            LOGGER.warn(
                "Deferred off-tick chunk wire encode failed for ({}, {}); attempting Tier 0 Java fallback",
                packet.x(),
                packet.z(),
                primaryErr
            );
            try {
                final byte[] fallback = Objects.requireNonNull(fallbackEncoder.apply(deferred.sections()), "fallback");
                packet.chunkData().completeDeferredBuffer(fallback);
                this.deferredEncodeCompletedCount.incrementAndGet();
            } catch (final Throwable fallbackErr) {
                LOGGER.warn(
                    "Deferred off-tick chunk Tier 0 fallback failed for ({}, {}); disconnecting client cleanly (S-001, S-004)",
                    packet.x(),
                    packet.z(),
                    fallbackErr
                );
                if (netConn != null) {
                    try {
                        netConn.disconnect(Component.translatable("multiplayer.disconnect.generic"));
                    } catch (final Throwable disconnectErr) {
                        LOGGER.warn(
                            "Failed to disconnect connection after double chunk-encode failure for ({}, {})",
                            packet.x(),
                            packet.z(),
                            disconnectErr
                        );
                    }
                }
            }
        } finally {
            deferred.releaseSnapshots();
            if (netConn != null) {
                try {
                    netConn.flushChannel();
                } catch (final Throwable flushErr) {
                    LOGGER.warn(
                        "Failed to flush Netty channel after deferred chunk encode for ({}, {})",
                        packet.x(),
                        packet.z(),
                        flushErr
                    );
                }
            }
        }
    }

    /**
     * Worker-side completion for zero-copy {@link ChunkWireLease} deferred chunk packets
     * ({@code goldleaf-ADR-045} ZCR-04/ZCR-05, {@code S-001}, {@code S-002}, {@code S-004}).
     */
    void completeDeferredLeaseOnWorker(
        final ClientboundLevelChunkWithLightPacket packet,
        final ChunkWireLease lease,
        final @Nullable Connection netConn,
        final Function<ChunkWireLease, byte[]> primaryEncoder,
        final Function<ChunkWireLease, byte[]> fallbackEncoder,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice
    ) {
        try {
            final byte[] encoded = Objects.requireNonNull(primaryEncoder.apply(lease), "encoded");
            packet.chunkData().completeDeferredBuffer(encoded);
            if (cacheKey != null) {
                try {
                    CompressedWireSliceCache.global().putEncodedSections(cacheKey, encoded, compressSlice);
                } catch (final Throwable cacheErr) {
                    LOGGER.warn(
                        "Failed to populate CompressedWireSliceCache for ({}, {}); continuing uncached",
                        packet.x(),
                        packet.z(),
                        cacheErr
                    );
                }
            }
            this.deferredEncodeCompletedCount.incrementAndGet();
        } catch (final Throwable primaryErr) {
            this.deferredEncodeFallbackCount.incrementAndGet();
            LOGGER.warn(
                "Deferred ChunkWireLease native encode failed for ({}, {}); attempting Tier 0 Java fallback",
                packet.x(),
                packet.z(),
                primaryErr
            );
            try {
                final byte[] fallback = Objects.requireNonNull(fallbackEncoder.apply(lease), "fallback");
                packet.chunkData().completeDeferredBuffer(fallback);
                this.deferredEncodeCompletedCount.incrementAndGet();
            } catch (final Throwable fallbackErr) {
                LOGGER.warn(
                    "Deferred ChunkWireLease Tier 0 fallback failed for ({}, {}); disconnecting client cleanly (S-001, S-004)",
                    packet.x(),
                    packet.z(),
                    fallbackErr
                );
                if (netConn != null) {
                    try {
                        netConn.disconnect(Component.translatable("multiplayer.disconnect.generic"));
                    } catch (final Throwable disconnectErr) {
                        LOGGER.warn(
                            "Failed to disconnect connection after double chunk-encode failure for ({}, {})",
                            packet.x(),
                            packet.z(),
                            disconnectErr
                        );
                    }
                }
            }
        } finally {
            lease.release();
            if (netConn != null) {
                try {
                    netConn.flushChannel();
                } catch (final Throwable flushErr) {
                    LOGGER.warn(
                        "Failed to flush Netty channel after deferred ChunkWireLease encode for ({}, {})",
                        packet.x(),
                        packet.z(),
                        flushErr
                    );
                }
            }
        }
    }

    /**
     * Worker-side completion for zero-heap-copy pooled direct {@link ByteBuf} {@link ChunkWireLease}
     * deferred chunk packets ({@code goldleaf-ADR-045} ZCR-06, {@code S-001}, {@code S-002},
     * {@code S-004}).
     */
    void completeDeferredLeaseDirectOnWorker(
        final ClientboundLevelChunkWithLightPacket packet,
        final ChunkWireLease lease,
        final @Nullable Connection netConn,
        final Function<ChunkWireLease, ByteBuf> primaryDirectEncoder,
        final Function<ChunkWireLease, byte[]> fallbackEncoder,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice
    ) {
        try {
            final ByteBuf encodedDirect = Objects.requireNonNull(primaryDirectEncoder.apply(lease), "encodedDirect");
            if (cacheKey != null) {
                try {
                    CompressedWireSliceCache.global().putEncodedSectionsDirect(cacheKey, encodedDirect, compressSlice);
                } catch (final Throwable cacheErr) {
                    LOGGER.warn(
                        "Failed to populate direct CompressedWireSliceCache for ({}, {}); continuing uncached",
                        packet.x(),
                        packet.z(),
                        cacheErr
                    );
                }
            }
            packet.chunkData().completeDeferredDirectBuffer(encodedDirect);
            this.deferredEncodeCompletedCount.incrementAndGet();
        } catch (final Throwable primaryErr) {
            this.deferredEncodeFallbackCount.incrementAndGet();
            LOGGER.warn(
                "Deferred direct ChunkWireLease native encode failed for ({}, {}); attempting Tier 0 Java fallback",
                packet.x(),
                packet.z(),
                primaryErr
            );
            try {
                final byte[] fallback = Objects.requireNonNull(fallbackEncoder.apply(lease), "fallback");
                packet.chunkData().completeDeferredBuffer(fallback);
                this.deferredEncodeCompletedCount.incrementAndGet();
            } catch (final Throwable fallbackErr) {
                packet.goldleaf$releaseDirectResources();
                LOGGER.warn(
                    "Deferred direct ChunkWireLease Tier 0 fallback failed for ({}, {}); disconnecting client cleanly (S-001, S-004)",
                    packet.x(),
                    packet.z(),
                    fallbackErr
                );
                if (netConn != null) {
                    try {
                        netConn.disconnect(Component.translatable("multiplayer.disconnect.generic"));
                    } catch (final Throwable disconnectErr) {
                        LOGGER.warn(
                            "Failed to disconnect connection after double direct chunk-encode failure for ({}, {})",
                            packet.x(),
                            packet.z(),
                            disconnectErr
                        );
                    }
                }
            }
        } finally {
            lease.release();
            if (netConn != null) {
                try {
                    netConn.flushChannel();
                } catch (final Throwable flushErr) {
                    LOGGER.warn(
                        "Failed to flush Netty channel after deferred direct ChunkWireLease encode for ({}, {})",
                        packet.x(),
                        packet.z(),
                        flushErr
                    );
                }
            }
        }
    }

    /**
     * Runs off-tick packet preparation on {@link OffTickChunkPacketController#submitOffTick}
     * daemon workers ({@code S-005}) and dispatches the resulting packet only if the captured
     * {@code sectionEpoch} snapshot is still fresh ({@code S-004}).
     */
    CompletableFuture<Boolean> prepareAndDispatchAsync(
        final ServerGamePacketListenerImpl connection,
        final LevelChunk chunk,
        final ChunkPacketPlan plan,
        final Function<ChunkPacketPlan, ClientboundLevelChunkWithLightPacket> packetEncoder
    ) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(packetEncoder, "packetEncoder");
        return OffTickChunkPacketController.submitOffTick(plan, packetEncoder)
            .handle((packet, err) -> {
                if (err != null || packet == null) {
                    this.staleFallbackCount.incrementAndGet();
                    return false;
                }
                return this.dispatchPreparedPacket(connection, chunk, plan, packet);
            });
    }

    boolean dispatchPreparedPacket(
        final ServerGamePacketListenerImpl connection,
        final LevelChunk chunk,
        final ChunkPacketPlan plan,
        final ClientboundLevelChunkWithLightPacket packet
    ) {
        if (!connection.isAcceptingMessages()) {
            packet.goldleaf$releaseDirectResources();
            return false;
        }
        if (plan.isStale(chunk)) {
            packet.goldleaf$releaseDirectResources();
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        try {
            connection.send(packet);
        } catch (final RuntimeException error) {
            packet.goldleaf$releaseDirectResources();
            LOGGER.warn(
                "Off-tick chunk packet send failed for ({}, {}); falling back to synchronous send",
                plan.chunkX(),
                plan.chunkZ(),
                error
            );
            this.staleFallbackCount.incrementAndGet();
            return false;
        }
        this.offTickSentCount.incrementAndGet();
        return true;
    }

    public long offTickSentCount() {
        return this.offTickSentCount.get();
    }

    public long staleFallbackCount() {
        return this.staleFallbackCount.get();
    }

    public long deferredEncodeCompletedCount() {
        return this.deferredEncodeCompletedCount.get();
    }

    public long deferredEncodeFallbackCount() {
        return this.deferredEncodeFallbackCount.get();
    }

    /**
     * Fire-and-forget GPU wire-packet dispatch ({@code goldleaf-ADR-027}, {@code goldleaf-ADR-031}
     * Stage C): submits immutable paletted snapshots to {@link GpuChunkWirePipeline.AsyncBatcher}
     * without blocking the calling region thread, publishes finished MC 26.3 wire bytes straight
     * into {@code deferred.packet().chunkData().completeDeferredBuffer(...)}, updates
     * {@link CompressedWireSliceCache}, flushes Netty, and fails open to {@code fallbackEncoder}
     * on any error ({@code F-001}, {@code S-001}, {@code S-002}, {@code S-004}, {@code S-005}).
     */
    public boolean submitDeferredViaGpuPipeline(
        final ClientboundLevelChunkWithLightPacket.DeferredChunkPacket deferred,
        final @Nullable Connection netConn,
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> gpuSections,
        final GpuChunkWirePipeline.AsyncBatcher gpuBatcher,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice,
        final Function<ClientboundLevelChunkPacketData.SectionEncodeSnapshot[], byte[]> fallbackEncoder
    ) {
        Objects.requireNonNull(deferred, "deferred");
        Objects.requireNonNull(gpuSections, "gpuSections");
        Objects.requireNonNull(gpuBatcher, "gpuBatcher");
        Objects.requireNonNull(fallbackEncoder, "fallbackEncoder");
        final AtomicBoolean handled = new AtomicBoolean(false);
        final GpuChunkWirePipeline.ChunkWireJob job = new GpuChunkWirePipeline.ChunkWireJob(
            gpuSections,
            result -> {
                if (!handled.compareAndSet(false, true)) {
                    return;
                }
                final ClientboundLevelChunkWithLightPacket packet = deferred.packet();
                try {
                    final byte[] wire = Objects.requireNonNull(result.chunkWireBytes(), "chunkWireBytes");
                    packet.chunkData().completeDeferredBuffer(wire);
                    if (cacheKey != null) {
                        try {
                            CompressedWireSliceCache.global().putEncodedSections(cacheKey, wire, compressSlice);
                        } catch (final Throwable cacheErr) {
                            LOGGER.warn(
                                "Failed to populate CompressedWireSliceCache from GPU wire pipeline for ({}, {}); continuing uncached",
                                packet.x(),
                                packet.z(),
                                cacheErr
                            );
                        }
                    }
                    this.deferredEncodeCompletedCount.incrementAndGet();
                    if (result.executedOnGpu()) {
                        final long gpuDone = this.gpuWireCompletedCount.incrementAndGet();
                        if (gpuDone == 1L || (gpuDone % 250L) == 0L) {
                            LOGGER.info(
                                "[GoldLeaf-GpuWirePipe] gpuChunks={}, gpuSections={}, cpuFallbackSections={}, offTickSent={}, cacheHits={}, rejectCold={}, rejectPal={}",
                                gpuDone,
                                GpuChunkWirePipeline.totalGpuSections(),
                                GpuChunkWirePipeline.totalCpuFallbackSections(),
                                this.offTickSentCount.get(),
                                this.wireSliceCacheHitCount.get(),
                                this.gpuWireRejectColdCount.get(),
                                this.gpuWireRejectPaletteCount.get()
                            );
                        }
                    }
                } finally {
                    deferred.releaseSnapshots();
                    if (netConn != null) {
                        try {
                            netConn.flushChannel();
                        } catch (final Throwable flushErr) {
                            LOGGER.warn(
                                "Failed to flush Netty channel after GPU wire encode for ({}, {})",
                                packet.x(),
                                packet.z(),
                                flushErr
                            );
                        }
                    }
                }
            },
            err -> {
                if (!handled.compareAndSet(false, true)) {
                    return;
                }
                this.deferredEncodeFallbackCount.incrementAndGet();
                LOGGER.warn(
                    "GPU fire-and-forget chunk wire encode failed for ({}, {}); falling back to CPU worker",
                    deferred.packet().x(),
                    deferred.packet().z(),
                    err
                );
                OffTickChunkPacketController.submitDeferredEncode(() ->
                    this.completeDeferredOnWorker(
                        deferred,
                        netConn,
                        fallbackEncoder,
                        fallbackEncoder,
                        cacheKey,
                        compressSlice
                    )
                );
            },
            System.nanoTime()
        );
        return gpuBatcher.submit(job);
    }

    public boolean submitDeferredLeaseViaGpuPipeline(
        final ClientboundLevelChunkWithLightPacket packet,
        final ChunkWireLease lease,
        final @Nullable Connection netConn,
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> gpuSections,
        final GpuChunkWirePipeline.AsyncBatcher gpuBatcher,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice,
        final boolean preferDirectBuffers
    ) {
        Objects.requireNonNull(packet, "packet");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(gpuSections, "gpuSections");
        Objects.requireNonNull(gpuBatcher, "gpuBatcher");
        final AtomicBoolean handled = new AtomicBoolean(false);
        final GpuChunkWirePipeline.ChunkWireJob job = new GpuChunkWirePipeline.ChunkWireJob(
            gpuSections,
            result -> {
                if (!handled.compareAndSet(false, true)) {
                    result.releaseDirectWireBuffer();
                    return;
                }
                try {
                    publishGpuWireResult(packet, result, cacheKey, compressSlice, preferDirectBuffers);
                    this.deferredEncodeCompletedCount.incrementAndGet();
                    if (result.executedOnGpu()) {
                        final long gpuDone = this.gpuWireCompletedCount.incrementAndGet();
                        if (gpuDone == 1L || (gpuDone % 250L) == 0L) {
                            LOGGER.info(
                                "[GoldLeaf-GpuWirePipe] gpuChunks={}, gpuSections={}, cpuFallbackSections={}, offTickSent={}, cacheHits={}, rejectCold={}, rejectPal={}",
                                gpuDone,
                                GpuChunkWirePipeline.totalGpuSections(),
                                GpuChunkWirePipeline.totalCpuFallbackSections(),
                                this.offTickSentCount.get(),
                                this.wireSliceCacheHitCount.get(),
                                this.gpuWireRejectColdCount.get(),
                                this.gpuWireRejectPaletteCount.get()
                            );
                        }
                    }
                } finally {
                    result.releaseDirectWireBuffer();
                    lease.release();
                    if (netConn != null) {
                        try {
                            netConn.flushChannel();
                        } catch (final Throwable flushErr) {
                            LOGGER.warn(
                                "Failed to flush Netty channel after GPU wire lease encode for ({}, {})",
                                packet.x(),
                                packet.z(),
                                flushErr
                            );
                        }
                    }
                }
            },
            err -> {
                if (!handled.compareAndSet(false, true)) {
                    return;
                }
                this.deferredEncodeFallbackCount.incrementAndGet();
                LOGGER.warn(
                    "GPU fire-and-forget chunk wire lease encode failed for ({}, {}); falling back to CPU worker",
                    packet.x(),
                    packet.z(),
                    err
                );
                OffTickChunkPacketController.submitDeferredEncode(() ->
                    this.completeAntiXrayLeaseFallbackOnWorker(
                        packet,
                        lease,
                        netConn,
                        gpuSections,
                        cacheKey,
                        compressSlice,
                        preferDirectBuffers
                    )
                );
            },
            System.nanoTime(),
            preferDirectBuffers
        );
        return gpuBatcher.submit(job);
    }

    private void completeAntiXrayLeaseFallbackOnWorker(
        final ClientboundLevelChunkWithLightPacket packet,
        final ChunkWireLease lease,
        final @Nullable Connection netConn,
        final List<GpuChunkWirePipeline.PalettedWireSectionInput> gpuSections,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice,
        final boolean preferDirectBuffers
    ) {
        try {
            final GpuChunkWirePipeline.ChunkWireResult cpuResult = GpuChunkWirePipeline.executeChunksBatch(
                List.of(gpuSections),
                preferDirectBuffers ? new boolean[] { true } : null,
                null,
                GoldLeafWorkloadArbiter.global(),
                null,
                1,
                System.nanoTime()
            ).get(0);
            try {
                publishGpuWireResult(packet, cpuResult, cacheKey, compressSlice, preferDirectBuffers);
            } finally {
                cpuResult.releaseDirectWireBuffer();
            }
            this.deferredEncodeCompletedCount.incrementAndGet();
        } catch (final Throwable primaryErr) {
            this.deferredEncodeFallbackCount.incrementAndGet();
            LOGGER.warn(
                "Anti-Xray GPU CPU-fallback failed for ({}, {}); falling back to ChunkWireLease Java encoder",
                packet.x(),
                packet.z(),
                primaryErr
            );
            try {
                final byte[] wire = DeferredChunkSectionCodec.encodeChunkWireLeaseJavaFallback(lease);
                packet.chunkData().completeDeferredBuffer(wire);
                this.deferredEncodeCompletedCount.incrementAndGet();
            } catch (final Throwable fatalErr) {
                LOGGER.error(
                    "Double-fallback failure encoding deferred Anti-Xray chunk ({}, {}); disconnecting viewer cleanly",
                    packet.x(),
                    packet.z(),
                    fatalErr
                );
                packet.goldleaf$releaseDirectResources();
                if (netConn != null) {
                    netConn.disconnect(Component.literal("Chunk serialization error"));
                }
            }
        } finally {
            lease.release();
            if (netConn != null) {
                try {
                    netConn.flushChannel();
                } catch (final Throwable flushErr) {
                    LOGGER.warn(
                        "Failed to flush Netty channel after Anti-Xray fallback encode for ({}, {})",
                        packet.x(),
                        packet.z(),
                        flushErr
                    );
                }
            }
        }
    }

    private static void publishGpuWireResult(
        final ClientboundLevelChunkWithLightPacket packet,
        final GpuChunkWirePipeline.ChunkWireResult result,
        final CompressedWireSliceCache.@Nullable SliceKey cacheKey,
        final boolean compressSlice,
        final boolean preferDirectBuffers
    ) {
        final ByteBuf directWire = preferDirectBuffers ? result.claimDirectWireBuffer() : null;
        if (directWire != null) {
            try {
                if (cacheKey != null) {
                    try {
                        CompressedWireSliceCache.global().putEncodedSectionsDirect(cacheKey, directWire, compressSlice);
                    } catch (final Throwable cacheErr) {
                        LOGGER.warn(
                            "Failed to populate direct CompressedWireSliceCache from GPU wire pipeline for ({}, {}); continuing uncached",
                            packet.x(),
                            packet.z(),
                            cacheErr
                        );
                    }
                }
                packet.chunkData().completeDeferredDirectBuffer(directWire);
            } catch (final Throwable t) {
                ReferenceCountUtil.safeRelease(directWire);
                throw t;
            }
            return;
        }
        final byte[] wire = Objects.requireNonNull(result.chunkWireBytes(), "chunkWireBytes");
        packet.chunkData().completeDeferredBuffer(wire);
        if (cacheKey != null) {
            try {
                CompressedWireSliceCache.global().putEncodedSections(cacheKey, wire, compressSlice);
            } catch (final Throwable cacheErr) {
                LOGGER.warn(
                    "Failed to populate CompressedWireSliceCache from GPU wire pipeline for ({}, {}); continuing uncached",
                    packet.x(),
                    packet.z(),
                    cacheErr
                );
            }
        }
    }

    public long wireSliceCacheHitCount() {
        return this.wireSliceCacheHitCount.get();
    }

    public long gpuWireCompletedCount() {
        return this.gpuWireCompletedCount.get();
    }

    public long gpuWireRejectColdCount() {
        return this.gpuWireRejectColdCount.get();
    }

    public long gpuWireRejectPaletteCount() {
        return this.gpuWireRejectPaletteCount.get();
    }
}
