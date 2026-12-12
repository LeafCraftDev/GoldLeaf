package dev.leafcraft.goldleaf.network;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.spi.DirectVisualStreamSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.GhostViewRingTracker;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapModeABlockSectionBacking;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 zero-hydration outer visual-horizon {@code .lca -> wire} chunk streamer implementing
 * {@link DirectVisualStreamSpi} ({@code goldleaf-ADR-040}, {@code DSN-1}, {@code S-002},
 * {@code S-004}, {@code S-005}).
 *
 * <p>Reads clean outer-ring chunks ({@code > simulation-distance}) directly from {@code .lca}
 * storage on bounded daemon workers ({@code GoldLeaf-DirectLcaStream-N}) with per-worker
 * {@link ThreadLocal} encode scratch and emits vanilla-identical
 * {@link ClientboundLevelChunkWithLightPacket} frames straight to Netty without creating
 * {@code PLAYER_TICKET}, {@code NewChunkHolder}, {@code LevelChunk}, {@code LevelChunkSection},
 * {@code PalettedContainer}, {@code SWMRNibbleArray}, or {@code ThreadedRegionizer} entries.</p>
 *
 * @governedBy goldleaf-ADR-040, goldleaf-ADR-001, goldleaf-ADR-038
 * @trace S-002, S-004, S-005, F-001, F-002, F-003
 */
public final class DirectLcaVisualStreamer implements DirectVisualStreamSpi {

    private static final Logger LOGGER = LoggerFactory.getLogger("GoldLeaf-DirectLcaStream");
    private static final DirectLcaVisualStreamer GLOBAL = new DirectLcaVisualStreamer();

    private static final int STARLIGHT_STATE_NULL = 0;
    private static final int STARLIGHT_STATE_UNINIT = 1;
    private static final int STARLIGHT_STATE_INIT = 2;
    private static final byte[] SHARED_FULL_LIGHT_2048 = new byte[SWMRNibbleArray.ARRAY_SIZE];
    static {
        Arrays.fill(SHARED_FULL_LIGHT_2048, (byte) 0xFF);
    }

    private static final ThreadLocal<DirectEncodeScratch> WORKER_SCRATCH =
        ThreadLocal.withInitial(DirectEncodeScratch::new);

    private final Object poolLock = new Object();
    private volatile @Nullable ExecutorService workers;
    private volatile int configuredWorkerCount;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final AtomicInteger globalInFlight = new AtomicInteger();
    private final ConcurrentHashMap<UUID, AtomicInteger> perPlayerInFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicLong> playerSessionGens = new ConcurrentHashMap<>();

    private final AtomicLong totalStreamedChunks = new AtomicLong();
    private final AtomicLong totalFallbackMisses = new AtomicLong();
    private final AtomicLong totalFallbackFaults = new AtomicLong();
    private final AtomicLong totalStaleDiscards = new AtomicLong();

    private static final class DirectEncodeScratch {
        final ByteBuf sectionBuf = Unpooled.buffer(32 * 1024);
        final FriendlyByteBuf friendlyBuf = new FriendlyByteBuf(this.sectionBuf);
        final byte[] biomeIndices64 = new byte[64];

        void reset() {
            this.sectionBuf.clear();
        }
    }

    public record EncodedDirectPacket(
        ClientboundLevelChunkWithLightPacket packet,
        long digest
    ) {
    }

    private DirectLcaVisualStreamer() {
    }

    public static DirectLcaVisualStreamer global() {
        return GLOBAL;
    }

    @Override
    public boolean isEnabled() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return !this.closed.get()
            && cfg != null
            && cfg.storage != null
            && cfg.storage.directLcaVisualStreaming
            && "lca".equalsIgnoreCase(cfg.storage.format);
    }

    @Override
    public Presence checkPresenceNonBlocking(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (!isEnabled() || level == null) {
            return Presence.ABSENT;
        }
        final LcaRegionStorageProvider provider = resolveProvider(level);
        if (provider == null) {
            return Presence.ABSENT;
        }
        return switch (provider.tryCheckPresenceNonBlocking(chunkX, chunkZ)) {
            case PRESENT -> Presence.PRESENT;
            case ABSENT -> Presence.ABSENT;
            case UNKNOWN_COLD_REGION -> Presence.UNKNOWN_COLD_REGION;
        };
    }

    @Override
    public boolean trySubmitVisualStream(
        final ServerLevel level,
        final ServerPlayer player,
        final int chunkX,
        final int chunkZ,
        final long sessionGen,
        final BiConsumer<Long, Long> onSentDigest,
        final LongConsumer onFallbackMoonrise
    ) {
        if (!isEnabled() || level == null || player == null || onSentDigest == null || onFallbackMoonrise == null) {
            return false;
        }
        final LcaRegionStorageProvider provider = resolveProvider(level);
        if (provider == null) {
            return false;
        }
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        final int maxGlobal = cfg.storage.directLcaStreamMaxInflightGlobal;
        final int maxPerPlayer = cfg.storage.directLcaStreamMaxInflightPerPlayer;

        final UUID playerId = player.getUUID();
        this.playerSessionGens.computeIfAbsent(playerId, ignored -> new AtomicLong(sessionGen)).set(sessionGen);

        if (this.globalInFlight.incrementAndGet() > maxGlobal) {
            this.globalInFlight.decrementAndGet();
            return false;
        }
        final AtomicInteger playerCounter = this.perPlayerInFlight.computeIfAbsent(playerId, ignored -> new AtomicInteger());
        if (playerCounter.incrementAndGet() > maxPerPlayer) {
            playerCounter.decrementAndGet();
            this.globalInFlight.decrementAndGet();
            return false;
        }

        final ExecutorService pool = ensureWorkers(cfg.storage.directLcaStreamWorkers);
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final String worldId = level.dimension().identifier().toString();
        final Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        final net.minecraft.core.Holder<Biome> defaultBiome = level.palettedContainerFactory().defaultBiome();
        final int minSectionY = level.getMinSectionY();
        final int maxSectionY = level.getMaxSectionY();
        final int minLightSection = WorldUtil.getMinLightSection(level);
        final int lightSectionCount = WorldUtil.getTotalLightSections(level);
        final boolean hasSkyLight = level.dimensionType().hasSkyLight();

        try {
            pool.execute(() -> {
                try {
                    if (isSessionStale(playerId, sessionGen) || player.hasDisconnected()) {
                        this.totalStaleDiscards.incrementAndGet();
                        return;
                    }
                    final LcaRegionStorageProvider.VisualStreamReadPayload payload =
                        provider.readDirectOffHeapForVisualStream(chunkX, chunkZ);
                    if (payload == null) {
                        this.totalFallbackMisses.incrementAndGet();
                        dispatchToPlayerRegion(player, () -> onFallbackMoonrise.accept(chunkKey));
                        return;
                    }
                    final EncodedDirectPacket encoded = encodeDirectVanillaPacket(
                        chunkX,
                        chunkZ,
                        worldId,
                        payload.view(),
                        payload.meta(),
                        biomeRegistry,
                        defaultBiome,
                        minSectionY,
                        maxSectionY,
                        minLightSection,
                        lightSectionCount,
                        hasSkyLight
                    );
                    if (encoded == null) {
                        this.totalFallbackMisses.incrementAndGet();
                        dispatchToPlayerRegion(player, () -> onFallbackMoonrise.accept(chunkKey));
                        return;
                    }
                    if (isSessionStale(playerId, sessionGen) || player.hasDisconnected()) {
                        this.totalStaleDiscards.incrementAndGet();
                        return;
                    }
                    final ClientboundLevelChunkWithLightPacket packet = encoded.packet();
                    final long digest = encoded.digest();
                    dispatchToPlayerRegion(player, () -> {
                        if (isSessionStale(playerId, sessionGen) || player.hasDisconnected()) {
                            this.totalStaleDiscards.incrementAndGet();
                            return;
                        }
                        player.connection.send(packet);
                        this.totalStreamedChunks.incrementAndGet();
                        onSentDigest.accept(chunkKey, digest);
                    });
                } catch (final Throwable t) {
                    this.totalFallbackFaults.incrementAndGet();
                    LOGGER.warn(
                        "[GoldLeaf-DirectLcaStream S-004] Direct visual stream failed for {} ({}, {}); falling back to Moonrise",
                        worldId, chunkX, chunkZ, t
                    );
                    dispatchToPlayerRegion(player, () -> onFallbackMoonrise.accept(chunkKey));
                } finally {
                    playerCounter.decrementAndGet();
                    this.globalInFlight.decrementAndGet();
                }
            });
            return true;
        } catch (final RuntimeException rejected) {
            playerCounter.decrementAndGet();
            this.globalInFlight.decrementAndGet();
            LOGGER.warn("[GoldLeaf-DirectLcaStream S-004] Worker submission rejected for ({}, {})", chunkX, chunkZ, rejected);
            return false;
        }
    }

    @Override
    public void cancelPlayerStreams(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        this.playerSessionGens.computeIfAbsent(playerId, ignored -> new AtomicLong()).incrementAndGet();
        this.perPlayerInFlight.remove(playerId);
    }

    @Override
    public void onChunkMutated(final long chunkKey) {
        dev.leafcraft.goldleaf.storage.GhostChunkInvalidationRegistry.global().onChunkMutated(chunkKey);
    }

    private boolean isSessionStale(final UUID playerId, final long sessionGen) {
        final AtomicLong current = this.playerSessionGens.get(playerId);
        return current == null || current.get() != sessionGen;
    }

    private static void dispatchToPlayerRegion(final ServerPlayer player, final Runnable action) {
        if (player.hasDisconnected()) {
            return;
        }
        player.getBukkitEntity().taskScheduler.schedule(
            entity -> action.run(),
            null,
            1L
        );
    }

    private static @Nullable LcaRegionStorageProvider resolveProvider(final ServerLevel level) {
        final String worldId = level.dimension().identifier().toString();
        return LcaResidencyManager.global().getStorageProvider(worldId);
    }

    /**
     * Encodes a bound {@link LcaRegionReader.DirectOffHeapChunkView} and
     * {@link LcaDecodedChunkMeta} straight into a Vanilla-identical
     * {@link ClientboundLevelChunkWithLightPacket} using per-worker {@link ThreadLocal} scratch
     * with zero {@code LevelChunk}, {@code LevelChunkSection}, {@code PalettedContainer}, or
     * {@code SWMRNibbleArray} allocation ({@code goldleaf-ADR-040}, {@code DSN-1}).
     *
     * <p>Returns {@code null} (signalling clean Moonrise fallback) if the chunk is not
     * {@code FULL}, is not lit ({@code isLightOn == false}), or contains an unresolvable
     * block-entity or state entry ({@code S-004}).</p>
     */
    public static @Nullable EncodedDirectPacket encodeDirectVanillaPacket(
        final int chunkX,
        final int chunkZ,
        final String worldId,
        final LcaRegionReader.DirectOffHeapChunkView view,
        final LcaDecodedChunkMeta meta,
        final Registry<Biome> biomeRegistry,
        final net.minecraft.core.Holder<Biome> defaultBiome,
        final int minSectionY,
        final int maxSectionY,
        final int minLightSection,
        final int lightSectionCount,
        final boolean hasSkyLight
    ) {
        if (view == null || meta == null) {
            return null;
        }
        final String statusName = meta.statusName();
        if (statusName == null || statusName.isEmpty()) {
            return null;
        }
        final ChunkStatus status = ChunkStatus.byName(statusName);
        if (status != ChunkStatus.FULL) {
            return null;
        }

        // Parse optional residual NBT for isLightOn, Heightmaps, and block_entities
        CompoundTag residualTag = null;
        final byte[] residualBytes = meta.hasResidualNbt() ? meta.residualNbtBytes() : null;
        if (residualBytes != null && residualBytes.length > 4) {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(residualBytes))) {
                residualTag = FastNBTParser.nbtIoRead(in);
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-DirectLcaStream S-004] Failed to parse residual NBT at ({}, {})", chunkX, chunkZ, ex);
                return null;
            }
        }
        final boolean isLightOn = meta.hasIsLightOn()
            || (residualTag != null && residualTag.getBooleanOr("isLightOn", false));
        if (!isLightOn) {
            return null;
        }

        // Extract client-bound heightmaps
        final Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        if (residualTag != null && residualTag.contains("Heightmaps")) {
            final CompoundTag hmTag = residualTag.getCompoundOrEmpty("Heightmaps");
            for (final Heightmap.Types type : Heightmap.Types.values()) {
                if (type.sendToClient()) {
                    hmTag.getLongArray(type.getSerializationKey()).ifPresent(arr -> heightmaps.put(type, arr));
                }
            }
        }

        // Extract block entities from both columnar v3 .lca storage and residual NBT,
        // sanitizing tags to match Vanilla BlockEntity#getUpdateTag() (never leaking private
        // server inventory/loot NBT on container types).
        final List<ClientboundLevelChunkPacketData.BlockEntityInfo> blockEntities;
        ListTag beList = null;
        if (meta.hasColumnarBlockEntities()) {
            try {
                beList = meta.decodeColumnarBlockEntities(
                    dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.mojangNbtBuilder()
                );
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-DirectLcaStream S-004] Failed to decode columnar block_entities at ({}, {})", chunkX, chunkZ, ex);
                return null;
            }
        } else if (residualTag != null) {
            beList = residualTag.getListOrEmpty("block_entities");
        }
        if (beList == null || beList.isEmpty()) {
            blockEntities = List.of();
        } else {
            blockEntities = new ArrayList<>(beList.size());
            for (int i = 0; i < beList.size(); i++) {
                final CompoundTag beTag = beList.getCompoundOrEmpty(i);
                final String idStr = beTag.getStringOr("id", "");
                final Identifier id = Identifier.tryParse(idStr);
                if (id == null) {
                    return null;
                }
                final BlockEntityType<?> beType = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(id);
                if (beType == null) {
                    return null;
                }
                final int bx = beTag.getIntOr("x", 0);
                final int by = beTag.getIntOr("y", 0);
                final int bz = beTag.getIntOr("z", 0);
                final byte packedXZ = (byte) (((bx & 15) << 4) | (bz & 15));
                final SanitizedBlockEntityResult sanitized = sanitizeBlockEntityUpdateTag(idStr, beTag);
                if (sanitized.requiresMoonriseFallback()) {
                    return null;
                }
                blockEntities.add(ClientboundLevelChunkPacketData.createBlockEntityInfo(
                    packedXZ, (short) by, beType, sanitized.updateTag()
                ));
            }
        }

        // Index decoded sections by sectionY
        final int sectionCount = maxSectionY - minSectionY + 1;
        final LcaDecodedChunkMeta.DecodedSectionMeta[] bySectionIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[sectionCount];
        final LcaDecodedChunkMeta.DecodedSectionMeta[] byLightIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[lightSectionCount];
        for (final LcaDecodedChunkMeta.DecodedSectionMeta dsec : meta.sections()) {
            final int y = dsec.sectionY();
            if (y >= minSectionY && y <= maxSectionY) {
                bySectionIdx[y - minSectionY] = dsec;
            }
            final int lIdx = y - minLightSection;
            if (lIdx >= 0 && lIdx < lightSectionCount) {
                byLightIdx[lIdx] = dsec;
            }
        }

        final IdMap<BlockState> blockGlobalMap = Block.BLOCK_STATE_REGISTRY;
        final IdMap<net.minecraft.core.Holder<Biome>> biomeGlobalMap = biomeRegistry.asHolderIdMap();
        final List<String> biomeKeys = meta.biomeKeys();
        final DirectEncodeScratch scratch = WORKER_SCRATCH.get();
        scratch.reset();
        final FriendlyByteBuf out = scratch.friendlyBuf;
        long digest = mix64(0x4C4341535452454DL ^ (((long) chunkX) << 32) ^ (chunkZ & 0xFFFF_FFFFL));

        for (int secIdx = 0; secIdx < sectionCount; secIdx++) {
            final int sectionY = minSectionY + secIdx;
            final int frameSectionIdx = sectionY - view.minSectionY();
            final LcaDecodedChunkMeta.DecodedSectionMeta dsec = bySectionIdx[secIdx];

            if (frameSectionIdx < 0 || frameSectionIdx >= view.sectionCount()) {
                // Air section fallback
                out.writeShort(0);
                out.writeShort(0);
                out.writeByte(0);
                out.writeVarInt(blockGlobalMap.getId(Blocks.AIR.defaultBlockState()));
                writeBiomeDirect(out, biomeRegistry, biomeGlobalMap, biomeKeys, null, null, defaultBiome, scratch.biomeIndices64);
                digest = mix64(digest ^ (secIdx * 31L));
                continue;
            }

            final int uniformId = view.resolveUniformRuntimeStateId(frameSectionIdx);
            if (uniformId >= 0) {
                final BlockState uniformState = Block.stateById(uniformId);
                if (uniformState == null) {
                    return null;
                }
                final short nonEmpty = uniformState.isAir() ? (short) 0 : (short) 4096;
                final short fluid = uniformState.getFluidState().isEmpty() ? (short) 0 : (short) 4096;
                out.writeShort(nonEmpty);
                out.writeShort(fluid);
                out.writeByte(0);
                out.writeVarInt(blockGlobalMap.getId(uniformState));
                digest = mix64(digest ^ (((long) secIdx << 32) | (uniformId & 0xFFFF_FFFFL)));
            } else {
                final LcaModeABlockSection.OffHeapModeASlice slice = view.trySliceOffHeapModeASection(frameSectionIdx);
                if (slice == null) {
                    return null;
                }
                final GoldLeafOffHeapModeABlockSectionBacking backing =
                    GoldLeafOffHeapModeABlockSectionBacking.fromDiskOffHeapSlice(slice, worldId);
                if (backing == null) {
                    return null;
                }
                try {
                    final GoldLeafOffHeapModeABlockSectionBacking.SectionBlockCounts counts =
                        backing.computePrecomputedSectionBlockCounts();
                    final short nonEmpty;
                    final short fluid;
                    if (counts != null) {
                        nonEmpty = counts.nonEmptyBlockCount();
                        fluid = counts.fluidCount();
                    } else {
                        final short[] c = new short[2];
                        backing.count((final BlockState st, final int cnt) -> {
                            if (!st.isAir() && cnt > 0) {
                                c[0] += (short) cnt;
                                if (!st.getFluidState().isEmpty()) {
                                    c[1] += (short) cnt;
                                }
                            }
                        });
                        nonEmpty = c[0];
                        fluid = c[1];
                    }
                    out.writeShort(nonEmpty);
                    out.writeShort(fluid);
                    final int beforeIdx = out.writerIndex();
                    backing.writeVanilla(out, blockGlobalMap);
                    digest = mix64(digest ^ (((long) secIdx << 40) ^ ((long) (out.writerIndex() - beforeIdx) << 16) ^ nonEmpty));
                } finally {
                    backing.releaseSnapshotLease();
                }
            }

            writeBiomeDirect(
                out,
                biomeRegistry,
                biomeGlobalMap,
                biomeKeys,
                dsec != null ? dsec.biomeGlobalDictIds() : null,
                dsec != null ? dsec.biomePackedLongs() : null,
                defaultBiome,
                scratch.biomeIndices64
            );
        }

        final byte[] sectionWireBytes = new byte[out.readableBytes()];
        out.getBytes(0, sectionWireBytes);

        // Build vanilla ClientboundLightUpdatePacketData directly from LcaDecodedChunkMeta
        final BitSet skyYMask = new BitSet();
        final BitSet blockYMask = new BitSet();
        final BitSet emptySkyYMask = new BitSet();
        final BitSet emptyBlockYMask = new BitSet();
        final List<byte[]> skyUpdates = new ArrayList<>();
        final List<byte[]> blockUpdates = new ArrayList<>();

        for (int lightIdx = 0; lightIdx < lightSectionCount; lightIdx++) {
            final LcaDecodedChunkMeta.DecodedSectionMeta dsec = byLightIdx[lightIdx];
            if (dsec == null) {
                continue;
            }
            if (hasSkyLight) {
                appendLightSection(
                    lightIdx, dsec.skyLightStarlightState(), dsec.skyLightKind(), dsec.skyLightBytes(),
                    skyYMask, emptySkyYMask, skyUpdates
                );
            }
            appendLightSection(
                lightIdx, dsec.blockLightStarlightState(), dsec.blockLightKind(), dsec.blockLightBytes(),
                blockYMask, emptyBlockYMask, blockUpdates
            );
        }

        final ClientboundLevelChunkPacketData chunkData =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(heightmaps, sectionWireBytes, blockEntities);
        final ClientboundLightUpdatePacketData lightData = new ClientboundLightUpdatePacketData(
            skyYMask, blockYMask, emptySkyYMask, emptyBlockYMask, skyUpdates, blockUpdates
        );
        // Clean .lca-loaded chunks start with all sectionEpochs == 0 (LcaNativeChunkDescriptor /
        // LevelChunkSection). Aligning the direct-streamed recall digest with
        // GhostViewRingTracker#computeSectionEpochDigest(int[]) allows unmutated recalls to skip
        // redundant wire resends while any mutation invalidates via GhostChunkInvalidationRegistry
        // and/or increments sectionEpoch (goldleaf-ADR-038, goldleaf-ADR-040).
        final long normalizedDigest = GhostViewRingTracker.computeSectionEpochDigest(new int[sectionCount]);
        return new EncodedDirectPacket(
            new ClientboundLevelChunkWithLightPacket(chunkX, chunkZ, chunkData, lightData),
            normalizedDigest
        );
    }

    private static void appendLightSection(
        final int lightIdx,
        final int starlightState,
        final byte kind,
        final byte @Nullable [] rawBytes,
        final BitSet yMask,
        final BitSet emptyYMask,
        final List<byte[]> updates
    ) {
        if (starlightState == STARLIGHT_STATE_NULL) {
            return;
        }
        if (starlightState == STARLIGHT_STATE_UNINIT) {
            emptyYMask.set(lightIdx);
            return;
        }
        if (starlightState >= 0 && starlightState != STARLIGHT_STATE_INIT) {
            // HIDDEN (3) -> toVanillaNibble() returns null -> omitted from packet
            return;
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_FULL_15) {
            yMask.set(lightIdx);
            updates.add(SHARED_FULL_LIGHT_2048.clone());
            return;
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_ARRAY && rawBytes != null && rawBytes.length == SWMRNibbleArray.ARRAY_SIZE) {
            boolean allZero = true;
            for (int i = 0; i < rawBytes.length; i++) {
                if (rawBytes[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                emptyYMask.set(lightIdx);
            } else {
                yMask.set(lightIdx);
                updates.add(rawBytes.clone());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void writeBiomeDirect(
        final FriendlyByteBuf out,
        final Registry<Biome> biomeRegistry,
        final IdMap<net.minecraft.core.Holder<Biome>> biomeGlobalMap,
        final List<String> biomeKeys,
        final int @Nullable [] biomeGlobalDictIds,
        final long @Nullable [] biomePackedLongs,
        final net.minecraft.core.Holder<Biome> defaultBiome,
        final byte[] scratchIndices64
    ) {
        if (biomeGlobalDictIds == null || biomeGlobalDictIds.length == 0) {
            out.writeByte(0);
            out.writeVarInt(biomeGlobalMap.getId(defaultBiome));
            return;
        }
        if (biomeGlobalDictIds.length == 1 || biomePackedLongs == null) {
            final net.minecraft.core.Holder<Biome> h = resolveBiomeHolder(biomeRegistry, biomeKeys, biomeGlobalDictIds[0], defaultBiome);
            out.writeByte(0);
            out.writeVarInt(biomeGlobalMap.getId(h));
            return;
        }
        final int palLen = biomeGlobalDictIds.length;
        final net.minecraft.core.Holder<Biome>[] pal = new net.minecraft.core.Holder[palLen];
        for (int i = 0; i < palLen; i++) {
            pal[i] = resolveBiomeHolder(biomeRegistry, biomeKeys, biomeGlobalDictIds[i], defaultBiome);
        }
        final int srcBits = Math.max(1, Mth.ceillog2(palLen));
        final int srcValsPerLong = 64 / srcBits;
        final long srcMask = (1L << srcBits) - 1L;
        for (int i = 0; i < 64; i++) {
            final int li = i / srcValsPerLong;
            final int bo = (i - li * srcValsPerLong) * srcBits;
            final int ord = li < biomePackedLongs.length ? (int) ((biomePackedLongs[li] >>> bo) & srcMask) : 0;
            scratchIndices64[i] = (byte) (ord < palLen ? ord : 0);
        }

        if (srcBits <= 3) {
            out.writeByte(srcBits);
            out.writeVarInt(palLen);
            for (final net.minecraft.core.Holder<Biome> h : pal) {
                out.writeVarInt(biomeGlobalMap.getId(h));
            }
            writePacked64(out, srcBits, scratchIndices64, null, biomeGlobalMap);
        } else {
            final int globalBits = Math.max(1, Mth.ceillog2(biomeGlobalMap.size()));
            out.writeByte(globalBits);
            writePacked64(out, globalBits, scratchIndices64, pal, biomeGlobalMap);
        }
    }

    private static void writePacked64(
        final FriendlyByteBuf out,
        final int bits,
        final byte[] idx64,
        final net.minecraft.core.Holder<Biome> @Nullable [] globalPalette,
        final IdMap<net.minecraft.core.Holder<Biome>> biomeGlobalMap
    ) {
        final int valuesPerLong = 64 / bits;
        final long mask = (1L << bits) - 1L;
        int cell = 0;
        while (cell < 64) {
            long word = 0L;
            final int end = Math.min(64, cell + valuesPerLong);
            int shift = 0;
            for (int i = cell; i < end; i++) {
                final int ord = Byte.toUnsignedInt(idx64[i]);
                final long val = globalPalette != null ? biomeGlobalMap.getId(globalPalette[ord]) : ord;
                word |= (val & mask) << shift;
                shift += bits;
            }
            out.writeLong(word);
            cell = end;
        }
    }

    private static net.minecraft.core.Holder<Biome> resolveBiomeHolder(
        final Registry<Biome> biomeRegistry,
        final List<String> biomeKeys,
        final int dictId,
        final net.minecraft.core.Holder<Biome> defaultBiome
    ) {
        if (biomeKeys != null && dictId >= 0 && dictId < biomeKeys.size()) {
            final String key = biomeKeys.get(dictId);
            if (key != null && !key.isEmpty()) {
                final Identifier id = Identifier.tryParse(key);
                if (id != null) {
                    final var holder = biomeRegistry.get(id);
                    if (holder.isPresent()) {
                        return holder.get();
                    }
                }
            }
        }
        return defaultBiome;
    }

    private record SanitizedBlockEntityResult(boolean requiresMoonriseFallback, @Nullable CompoundTag updateTag) {
        private static final SanitizedBlockEntityResult EMPTY_TAG = new SanitizedBlockEntityResult(false, null);
        private static final SanitizedBlockEntityResult FALLBACK_MOONRISE = new SanitizedBlockEntityResult(true, null);

        private static SanitizedBlockEntityResult withTag(final @Nullable CompoundTag tag) {
            return tag == null || tag.isEmpty() ? EMPTY_TAG : new SanitizedBlockEntityResult(false, tag);
        }
    }

    /**
     * Classifies and sanitizes on-disk block-entity NBT to match Vanilla/Paper
     * {@code BlockEntity#getUpdateTag()} using a strict fail-closed allowlist ({@code S-004}).
     *
     * <p>Container and server-only block entities emit empty ({@code null}) update tags so private
     * inventories, commands, books, bees, and loot tables never leak onto the wire. Complex
     * stateful block entities ({@code vault}, {@code trial_spawner}, {@code brushable_block},
     * {@code shelf}, {@code structure_block}, {@code jigsaw}, {@code creaking_heart}, test blocks)
     * and any unrecognized/custom IDs fail closed to Moonrise hydration so Vanilla
     * {@code getUpdateTag()} runs authoritatively.</p>
     */
    private static SanitizedBlockEntityResult sanitizeBlockEntityUpdateTag(
        final String idStr,
        final CompoundTag diskTag
    ) {
        switch (idStr) {
            // Vanilla MC 26.3 block entities that do NOT override BlockEntity#getUpdateTag()
            // (Vanilla sends an empty CompoundTag; disk NBT must never be forwarded to clients).
            case "minecraft:furnace":
            case "minecraft:chest":
            case "minecraft:trapped_chest":
            case "minecraft:ender_chest":
            case "minecraft:jukebox":
            case "minecraft:dispenser":
            case "minecraft:dropper":
            case "minecraft:piston":
            case "minecraft:brewing_stand":
            case "minecraft:enchanting_table":
            case "minecraft:end_portal":
            case "minecraft:daylight_detector":
            case "minecraft:hopper":
            case "minecraft:comparator":
            case "minecraft:command_block":
            case "minecraft:shulker_box":
            case "minecraft:barrel":
            case "minecraft:smoker":
            case "minecraft:blast_furnace":
            case "minecraft:lectern":
            case "minecraft:bell":
            case "minecraft:beehive":
            case "minecraft:bee_nest":
            case "minecraft:sculk_sensor":
            case "minecraft:calibrated_sculk_sensor":
            case "minecraft:sculk_catalyst":
            case "minecraft:sculk_shrieker":
            case "minecraft:chiseled_bookshelf":
            case "minecraft:crafter":
            case "minecraft:copper_golem_statue":
            case "minecraft:potent_sulfur":
                return SanitizedBlockEntityResult.EMPTY_TAG;

            // Paper DecoratedPotBlockEntity#getUpdateTag: send ONLY "sherds" (never "item" or "LootTable").
            case "minecraft:decorated_pot": {
                final CompoundTag potTag = new CompoundTag();
                final net.minecraft.nbt.Tag sherds = diskTag.get("sherds");
                if (sherds != null) {
                    potTag.put("sherds", sherds.copy());
                }
                return SanitizedBlockEntityResult.withTag(potTag);
            }

            // CampfireBlockEntity#getUpdateTag: send ONLY "Items" (strip CookingTimes/CookingTotalTimes).
            case "minecraft:campfire": {
                final CompoundTag campfireTag = new CompoundTag();
                final net.minecraft.nbt.Tag items = diskTag.get("Items");
                if (items != null) {
                    campfireTag.put("Items", items.copy());
                }
                return SanitizedBlockEntityResult.withTag(campfireTag);
            }

            // SpawnerBlockEntity#getUpdateTag: saveCustomOnly minus SpawnPotentials (and Bukkit PDC).
            case "minecraft:mob_spawner": {
                final CompoundTag copy = stripMetadataAndPdc(diskTag);
                copy.remove("SpawnPotentials");
                return SanitizedBlockEntityResult.withTag(copy);
            }

            // Purely visual saveCustomOnly / saveWithoutMetadata block entities (no private inventory/loot).
            case "minecraft:sign":
            case "minecraft:hanging_sign":
            case "minecraft:banner":
            case "minecraft:skull":
            case "minecraft:beacon":
            case "minecraft:conduit":
            case "minecraft:end_gateway":
                return SanitizedBlockEntityResult.withTag(stripMetadataAndPdc(diskTag));

            // Complex/stateful/item-obfuscated or unknown block entities (vault, trial_spawner,
            // brushable_block, shelf, creaking_heart, structure_block, jigsaw, test_*, modded):
            // fail closed to Moonrise hydration so Vanilla getUpdateTag() runs authoritatively (S-004).
            default:
                return SanitizedBlockEntityResult.FALLBACK_MOONRISE;
        }
    }

    private static CompoundTag stripMetadataAndPdc(final CompoundTag diskTag) {
        final CompoundTag copy = diskTag.copy();
        copy.remove("x");
        copy.remove("y");
        copy.remove("z");
        copy.remove("id");
        copy.remove("keepPacked");
        copy.remove("PublicBukkitValues");
        return copy;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private ExecutorService ensureWorkers(final int workerCount) {
        final int clamped = Math.max(1, Math.min(16, workerCount));
        ExecutorService current = this.workers;
        if (current != null && !current.isShutdown() && this.configuredWorkerCount == clamped) {
            return current;
        }
        synchronized (this.poolLock) {
            current = this.workers;
            if (current != null && !current.isShutdown() && this.configuredWorkerCount == clamped) {
                return current;
            }
            if (current != null) {
                current.shutdown();
            }
            final AtomicInteger threadIdx = new AtomicInteger();
            final ThreadFactory tf = r -> {
                final Thread t = new Thread(() -> {
                    try {
                        r.run();
                    } finally {
                        WORKER_SCRATCH.remove();
                    }
                }, "GoldLeaf-DirectLcaStream-" + threadIdx.getAndIncrement());
                t.setDaemon(true);
                return t;
            };
            this.workers = Executors.newFixedThreadPool(clamped, tf);
            this.configuredWorkerCount = clamped;
            this.closed.set(false);
            return this.workers;
        }
    }

    public int globalInFlight() {
        return this.globalInFlight.get();
    }

    public long totalStreamedChunks() {
        return this.totalStreamedChunks.get();
    }

    public long totalFallbackMisses() {
        return this.totalFallbackMisses.get();
    }

    public long totalFallbackFaults() {
        return this.totalFallbackFaults.get();
    }

    public long totalStaleDiscards() {
        return this.totalStaleDiscards.get();
    }

    public void shutdown() {
        this.closed.set(true);
        synchronized (this.poolLock) {
            final ExecutorService exec = this.workers;
            this.workers = null;
            this.configuredWorkerCount = 0;
            if (exec != null) {
                exec.shutdownNow();
            }
        }
        this.perPlayerInFlight.clear();
        this.playerSessionGens.clear();
    }
}
