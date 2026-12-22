package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.mojang.serialization.Codec;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.LcaRegionWriter;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.IntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.BelowZeroRetrogen;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Layer 2 default {@link DirectSectionSerializer} implementation for {@code .lca} storage
 * ({@code goldleaf-ADR-001} Stage 2 Tier 2, {@code goldleaf-ADR-005}).
 *
 * <p>Fast-paths current-version {@link SerializableChunkData} serialization by pre-sizing section
 * containers, bypassing empty air-only block-state codec trees when untouched, preserving Folia
 * {@code redstoneGameTime} ticks, Starlight light-state metadata, and {@code ChunkBukkitValues}
 * PDC identically to vanilla, and tracking serialized chunks in {@link LcaResidencyManager}.</p>
 *
 * @governedBy goldleaf-ADR-001, goldleaf-ADR-005, goldleaf-ADR-030, goldleaf-ADR-040, anvil-api-ADR-007
 * @trace S-002, S-004, S-005, F-001
 */
public final class LcaDirectSectionSerializer implements DirectSectionSerializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(LcaDirectSectionSerializer.class);
    private static volatile @Nullable Codec<List<SavedTick<Block>>> blockTicksCodec;
    private static volatile @Nullable Codec<List<SavedTick<Fluid>>> fluidTicksCodec;

    /** Marker byte tag recording direct-section fast-path provenance without affecting vanilla readers. */
    public static final String DIRECT_SECTION_TAG = "goldleaf_direct_sections";
    static final String DIRECT_COW_WORLD_TAG = "leafanvil_direct_cow_world";

    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> LAZY_CANONICAL_TO_RUNTIME_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>(256);
    private static final java.util.concurrent.ConcurrentHashMap<BlockState, String> CANONICAL_BLOCK_STATE_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>(512);
    private static final java.util.concurrent.ConcurrentHashMap<Block, String> BLOCK_REGISTRY_ID_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>(128);
    private static final java.util.concurrent.ConcurrentHashMap<Fluid, String> FLUID_REGISTRY_ID_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>(16);
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final String[] SINGLE_AIR_PALETTE = new String[] {"minecraft:air"};
    private static final int[] SINGLE_AIR_DICT_ID = new int[] {0};
    private static final Heightmap.Types[] STANDARD_LCA_HEIGHTMAP_TYPES = {
        Heightmap.Types.MOTION_BLOCKING,
        Heightmap.Types.OCEAN_FLOOR,
        Heightmap.Types.WORLD_SURFACE,
        Heightmap.Types.OCEAN_FLOOR_WG,
        Heightmap.Types.WORLD_SURFACE_WG,
        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    };
    private static volatile @Nullable BiomeHolderCache biomeHolderCache;

    private static final class BiomeHolderCache {
        final WeakReference<Registry<Biome>> registryRef;
        final java.util.concurrent.ConcurrentHashMap<String, net.minecraft.core.Holder<Biome>> map =
            new java.util.concurrent.ConcurrentHashMap<>(64);

        BiomeHolderCache(final Registry<Biome> registry) {
            this.registryRef = new WeakReference<>(registry);
        }
    }

    private final LcaResidencyManager residencyManager;
    private final AtomicLong directChunksSerialized = new AtomicLong();
    private final AtomicLong directChunksDeserialized = new AtomicLong();
    private static final AtomicLong DIRECT_PROTO_CHUNKS_ACTIVATED = new AtomicLong();
    private final AtomicLong coldSectionsAttached = new AtomicLong();

    public static long directProtoChunksActivated() {
        return DIRECT_PROTO_CHUNKS_ACTIVATED.get();
    }
    private final AtomicLong uniformAirSectionsSkipped = new AtomicLong();
    private final AtomicLong zeroNbtCoWSplices = new AtomicLong();
    private final AtomicLong zeroNbtFreshDirectWrites = new AtomicLong();

    public LcaDirectSectionSerializer(final LcaResidencyManager residencyManager) {
        this.residencyManager = Objects.requireNonNull(residencyManager, "residencyManager");
    }

    public static LcaDirectSectionSerializer createDefault() {
        return new LcaDirectSectionSerializer(LcaResidencyManager.global());
    }

    @Override
    public @Nullable CompoundTag trySerializeDirect(final SerializableChunkData data) {
        return trySerializeDirect(data, null);
    }

    @Override
    public @Nullable CompoundTag trySerializeDirect(
        final SerializableChunkData data,
        final @Nullable String explicitWorldId
    ) {
        if (data == null) {
            return null;
        }
        final CompoundTag zeroNbtSentinel = tryCommitZeroNbtCoW(data, explicitWorldId);
        if (zeroNbtSentinel != null) {
            this.directChunksSerialized.incrementAndGet();
            onChunkSerialized(data, zeroNbtSentinel);
            return zeroNbtSentinel;
        }
        final CompoundTag tag = NbtUtils.addCurrentDataVersion(new CompoundTag());
        tag.putInt("xPos", data.chunkPos().x());
        tag.putInt("yPos", data.minSectionY());
        tag.putInt("zPos", data.chunkPos().z());
        tag.putLong("LastUpdate", data.lastUpdateTime());
        tag.putLong("InhabitedTime", data.inhabitedTime());
        tag.putString("Status", BuiltInRegistries.CHUNK_STATUS.getKey(data.chunkStatus()).toString());
        tag.storeNullable("blending_data", BlendingData.Packed.CODEC, data.blendingData());
        tag.storeNullable("below_zero_retrogen", BelowZeroRetrogen.CODEC, data.belowZeroRetrogen());
        if (!data.upgradeData().isEmpty()) {
            tag.put("UpgradeData", data.upgradeData().write());
        }

        final ListTag sectionTags = new ListTag();
        final Codec<PalettedContainer<BlockState>> blockStatesCodec = data.containerFactory().blockStatesContainerCodec();
        final Codec<PalettedContainerRO<net.minecraft.core.Holder<Biome>>> biomeCodec = data.containerFactory().biomeContainerCodec();

        for (final SerializableChunkData.SectionData section : data.sectionData()) {
            final CompoundTag sectionTag = new CompoundTag();
            final LevelChunkSection chunkSection = section.chunkSection();
            if (chunkSection != null) {
                if (chunkSection.hasOnlyAir()) {
                    // Preserve lossless single-entry air palette directly in MC 26.3 BlockState.CODEC format (StringTag for default states)
                    final CompoundTag airBlockStates = new CompoundTag();
                    final ListTag airPalette = new ListTag();
                    airPalette.add(StringTag.valueOf("minecraft:air"));
                    airBlockStates.put("palette", airPalette);
                    sectionTag.put("block_states", airBlockStates);
                    this.uniformAirSectionsSkipped.incrementAndGet();
                } else if (!chunkSection.paper$hasMaterializedStates()) {
                    sectionTag.put("block_states", encodeBlockStatesNbtDirect(chunkSection));
                } else {
                    sectionTag.store("block_states", blockStatesCodec, chunkSection.getStates());
                }
                sectionTag.store("biomes", biomeCodec, chunkSection.getBiomes());
            }

            if (section.blockLight() != null) {
                sectionTag.putByteArray("BlockLight", section.blockLight().getData());
            }
            if (section.skyLight() != null) {
                sectionTag.putByteArray("SkyLight", section.skyLight().getData());
            }

            final int blockLightState = ((StarlightSectionData) (Object) section).starlight$getBlockLightState();
            final int skyLightState = ((StarlightSectionData) (Object) section).starlight$getSkyLightState();
            if (blockLightState > 0) {
                sectionTag.putInt(SaveUtil.BLOCKLIGHT_STATE_TAG, blockLightState);
            }
            if (skyLightState > 0) {
                sectionTag.putInt(SaveUtil.SKYLIGHT_STATE_TAG, skyLightState);
            }

            if (!sectionTag.isEmpty()) {
                sectionTag.putByte("Y", (byte) section.y());
                sectionTags.add(sectionTag);
            }
        }

        tag.put("sections", sectionTags);
        if (data.lightCorrect()) {
            tag.putBoolean("isLightOn", true);
        }

        final ListTag blockEntityTags = new ListTag();
        blockEntityTags.addAll(data.blockEntities());
        tag.put("block_entities", blockEntityTags);
        if (data.chunkStatus().getChunkType() == ChunkType.PROTOCHUNK) {
            final ListTag entityTags = new ListTag();
            entityTags.addAll(data.entities());
            tag.put("entities", entityTags);
        }

        SerializableChunkData.saveTicks(tag, data.packedTicks());
        tag.put("PostProcessing", SerializableChunkData.packOffsets(data.postProcessingSections()));

        final CompoundTag heightmapsTag = new CompoundTag();
        data.heightmaps().forEach((type, longs) -> heightmapsTag.put(type.getSerializationKey(), new LongArrayTag(longs)));
        tag.put("Heightmaps", heightmapsTag);
        tag.put("structures", data.structureData());

        if (data.persistentDataContainer() != null) {
            tag.put("ChunkBukkitValues", data.persistentDataContainer());
        }

        if (data.lightCorrect() && !data.chunkStatus().isBefore(ChunkStatus.LIGHT)) {
            tag.putBoolean("isLightOn", false);
            tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, SaveUtil.STARLIGHT_LIGHT_VERSION);
        }

        this.directChunksSerialized.incrementAndGet();
        onChunkSerialized(data, tag);
        return tag;
    }

    /**
     * Attempts a true Stage 2 Tier 2 zero-NBT Copy-on-Write section splice directly into the
     * resident chunk's {@code .lca} archive ({@code goldleaf-ADR-001} Stage 2 Tier 2,
     * {@code goldleaf-ADR-005}). Untouched sections are copied verbatim as binary {@code .lca}
     * slices, dirty sections are encoded directly from {@link PalettedContainer} into region
     * dictionary voxel arrays with zero section {@code CompoundTag} allocations, and a sentinel
     * {@link LcaRegionFileStorage#DIRECT_COW_COMMITTED_TAG} tag is returned so
     * {@link LcaRegionStorageProvider#startWrite} skips {@code NbtIo.write()}.
     */
    private static boolean isRetainRawChunkFrameRequired() {
        final GoldLeafConfig cfg = GoldLeafConfig.get();
        return cfg != null && cfg.network != null && cfg.network.lcaNetV1Enabled;
    }

    private @Nullable CompoundTag tryCommitZeroNbtCoW(
        final SerializableChunkData data,
        final @Nullable String explicitWorldId
    ) {
        final int cx = data.chunkPos().x();
        final int cz = data.chunkPos().z();
        String worldId = (explicitWorldId != null && !explicitWorldId.isBlank()) ? explicitWorldId : null;
        if (worldId == null) {
            for (final SerializableChunkData.SectionData section : data.sectionData()) {
                if (section.chunkSection() != null) {
                    final var cold = section.chunkSection().paper$getColdBackingDirect();
                    if (cold instanceof GoldLeafBlockSectionBacking gl && gl.worldId() != null) {
                        worldId = gl.worldId();
                        break;
                    }
                    if (cold instanceof GoldLeafFlatBlockSectionBacking flat && flat.worldId() != null) {
                        worldId = flat.worldId();
                        break;
                    }
                    if (cold instanceof GoldLeafDirectBlockSectionBacking directSec && directSec.worldId() != null) {
                        worldId = directSec.worldId();
                        break;
                    }
                    if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap && offHeap.worldId() != null) {
                        worldId = offHeap.worldId();
                        break;
                    }
                }
            }
        }
        if (worldId == null) {
            worldId = this.residencyManager.findUniqueResidentWorldWithStorage(cx, cz);
        }
        if (worldId == null) {
            return null;
        }
        final LcaRegionStorageProvider provider = this.residencyManager.getStorageProvider(worldId);
        if (provider == null) {
            return null;
        }
        final LcaChunkResidencyCache cache = this.residencyManager.getCacheIfPresent(worldId);
        final long chunkKey = CoordinateUtils.getChunkKey(cx, cz);
        final long commitEpoch = cache != null ? cache.beginCommitEpoch(chunkKey) : -1L;
        final LcaChunkResidencyCache.FrozenReadSnapshot snapshot = cache != null ? cache.getReadSnapshot(chunkKey) : null;
        final Function<String, Integer> runtimeLookup = canonicalToRuntimeStateLookup();
        final RawChunkFrameSnapshot baseSnapshot;
        final byte[] baseFrameBytes;
        int dirtySectionMask;
        if (commitEpoch >= 0L && snapshot != null) {
            if (cache != null && cache.hasLiveDirtySectionAbove31(chunkKey)) {
                return null;
            }
            baseSnapshot = snapshot.baseFrame();
            baseFrameBytes = baseSnapshot.chunkFrame();
            dirtySectionMask = snapshot.dirtySectionMask() | (cache != null ? cache.liveDirtySectionMask(chunkKey) : 0);
        } else {
            // Never perform blocking .lca disk I/O on Moonrise's saveExecutor worker threads (S-005):
            // build a lock-free DirectFreshLcaWritePayload envelope and let LcaRegionStorageProvider
            // commit it directly on Moonrise's dedicated I/O threads with zero NBT section allocation.
            return tryBuildDirectFreshLcaEnvelope(data, worldId, provider);
        }

        final int minSectionY = data.minSectionY();
        final SerializableChunkData.SectionData[] sectionsByIndex = new SerializableChunkData.SectionData[32];
        int[] baseRelStarts = null;
        int[] basePalMap = null;
        for (final SerializableChunkData.SectionData section : data.sectionData()) {
            final int idx = section.y() - minSectionY;
            if (section.chunkSection() != null && (idx < 0 || idx >= sectionsByIndex.length)) {
                // Tall custom dimension exceeds 32-bit CoW dirty mask: fail closed to full NBT path (S-004).
                return null;
            }
            if (idx >= 0 && idx < sectionsByIndex.length) {
                sectionsByIndex[idx] = section;
                if (section.chunkSection() != null) {
                    final var cold = section.chunkSection().paper$getColdBackingDirect();
                    if (cold != null) {
                        if (cold.dirtyCount() > 0) {
                            dirtySectionMask |= (1 << idx);
                        }
                    } else {
                        final int entry16 = idx < baseSnapshot.sectionCount()
                            ? baseSnapshot.sectionDirectoryEntry16(idx)
                            : -1;
                        final BlockState fastUniform = section.chunkSection().paper$getUniformStateFast();
                        if (fastUniform != null && entry16 >= 0) {
                            if (entry16 == 0 && section.chunkSection().hasOnlyAir()) {
                                // Unchanged empty air section.
                            } else if ((entry16 & 0x8000) != 0) {
                                final int uniformId = baseSnapshot.resolveInlineUniformRuntimeStateId(idx, runtimeLookup);
                                final BlockState baseUniform = uniformId >= 0 ? Block.stateById(uniformId) : null;
                                if (baseUniform == null || baseUniform != fastUniform) {
                                    dirtySectionMask |= (1 << idx);
                                }
                            } else {
                                if (baseRelStarts == null) {
                                    baseRelStarts = baseSnapshot.computeSectionRelStarts();
                                    basePalMap = baseSnapshot.resolveEffectivePaletteToRuntimeIdMap(runtimeLookup);
                                }
                                final BlockState baseUniform = resolveNonInlineUniformState(
                                    baseSnapshot, baseRelStarts, basePalMap, idx
                                );
                                if (baseUniform == null || baseUniform != fastUniform) {
                                    dirtySectionMask |= (1 << idx);
                                }
                            }
                        } else {
                            dirtySectionMask |= (1 << idx);
                        }
                    }
                }
            }
        }

        try {
            final byte[] residualNbt = encodeResidualMetadataNbt(data);
            final int rx = cx >> 5;
            final int rz = cz >> 5;
            final IntFunction<int[]> dirtyVoxelsFn = sectionIndex -> {
                if (sectionIndex < 0 || sectionIndex >= sectionsByIndex.length) {
                    return null;
                }
                final SerializableChunkData.SectionData secData = sectionsByIndex[sectionIndex];
                if (secData == null || secData.chunkSection() == null) {
                    return null;
                }
                try {
                    return extractSectionRegionVoxels(secData.chunkSection(), provider, rx, rz);
                } catch (final IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            };
            final IntFunction<byte[]> skyLightFn = sectionIndex -> {
                if (sectionIndex < 0 || sectionIndex >= sectionsByIndex.length) {
                    return null;
                }
                final SerializableChunkData.SectionData secData = sectionsByIndex[sectionIndex];
                return secData != null && secData.skyLight() != null ? secData.skyLight().getData() : null;
            };
            final IntFunction<byte[]> blockLightFn = sectionIndex -> {
                if (sectionIndex < 0 || sectionIndex >= sectionsByIndex.length) {
                    return null;
                }
                final SerializableChunkData.SectionData secData = sectionsByIndex[sectionIndex];
                return secData != null && secData.blockLight() != null ? secData.blockLight().getData() : null;
            };

            final byte[] committedFrame = provider.commitAndGetSplicedChunkFrameCoW(
                cx,
                cz,
                baseFrameBytes,
                dirtySectionMask,
                dirtyVoxelsFn,
                skyLightFn,
                blockLightFn,
                residualNbt
            );
            if (committedFrame == null) {
                return null;
            }
            final boolean retainFrame = isRetainRawChunkFrameRequired();
            if (dirtySectionMask != 0 || (retainFrame && commitEpoch >= 0L && cache != null)) {
                final RawChunkFrameSnapshot refreshed = provider.readRawChunkFrame(cx, cz, runtimeLookup);
                if (refreshed != null) {
                    if (retainFrame && commitEpoch >= 0L && cache != null) {
                        cache.completeCommitSwap(chunkKey, commitEpoch, refreshed);
                    }
                    flushColdSectionBackingsFromFrame(sectionsByIndex, dirtySectionMask, refreshed, runtimeLookup);
                }
            }
            this.zeroNbtCoWSplices.incrementAndGet();
            final String statusName = BuiltInRegistries.CHUNK_STATUS.getKey(data.chunkStatus()).toString();
            return createDirectCoWCommittedSentinel(worldId, cx, cz, statusName);
        } catch (final IOException | java.io.UncheckedIOException ex) {
            LOGGER.warn(
                "Zero-NBT CoW splice failed for {} ({}, {}); falling back to full direct serialization",
                worldId, cx, cz, ex
            );
            return null;
        }
    }

    public static final class DirectFreshReleaseLatch {
        private boolean released;
        private @Nullable Runnable deferredPostFlushRelease;

        public synchronized boolean deferOrRunIfReleased(final Runnable releaseAction) {
            if (this.released) {
                releaseAction.run();
                return false;
            }
            final Runnable prev = this.deferredPostFlushRelease;
            this.deferredPostFlushRelease = (prev == null) ? releaseAction : () -> {
                prev.run();
                releaseAction.run();
            };
            return true;
        }

        public synchronized @Nullable SerializableChunkData tryCloneSourceData(final SerializableChunkData sourceData) {
            if (this.released) {
                return null;
            }
            return cloneSerializableChunkDataSections(sourceData);
        }

        public void release(final @Nullable Runnable onFlushComplete, final int waveSlotId) {
            final Runnable deferred;
            synchronized (this) {
                if (this.released) {
                    return;
                }
                this.released = true;
                deferred = this.deferredPostFlushRelease;
                this.deferredPostFlushRelease = null;
            }
            if (onFlushComplete != null) {
                onFlushComplete.run();
            } else if (waveSlotId >= 0) {
                WaveChunkArena.global().completeSave(waveSlotId);
            }
            if (deferred != null) {
                deferred.run();
            }
        }
    }

    static SerializableChunkData cloneSerializableChunkDataSections(final SerializableChunkData src) {
        final List<SerializableChunkData.SectionData> srcSections = src.sectionData();
        final List<SerializableChunkData.SectionData> copiedSections = new ArrayList<>(srcSections.size());
        for (int i = 0, n = srcSections.size(); i < n; i++) {
            final SerializableChunkData.SectionData sd = srcSections.get(i);
            final LevelChunkSection sec = sd.chunkSection();
            final SerializableChunkData.SectionData copy = new SerializableChunkData.SectionData(
                sd.y(),
                sec != null ? sec.copy() : null,
                sd.blockLight() != null ? sd.blockLight().copy() : null,
                sd.skyLight() != null ? sd.skyLight().copy() : null
            );
            copy.starlight$setBlockLightState(sd.starlight$getBlockLightState());
            copy.starlight$setSkyLightState(sd.starlight$getSkyLightState());
            copiedSections.add(copy);
        }
        return new SerializableChunkData(
            src.containerFactory(),
            src.chunkPos(),
            src.minSectionY(),
            src.lastUpdateTime(),
            src.inhabitedTime(),
            src.chunkStatus(),
            src.blendingData(),
            src.belowZeroRetrogen(),
            src.upgradeData(),
            src.heightmaps(),
            src.packedTicks(),
            src.postProcessingSections(),
            src.lightCorrect(),
            copiedSections,
            src.entities(),
            src.blockEntities(),
            src.structureData(),
            src.persistentDataContainer()
        );
    }

    /**
     * If {@code savedTag} carries an in-flight {@link DirectFreshLcaWritePayload}, defers executing
     * {@code releaseAction} until after the async I/O flush completes (synchronized against
     * concurrent in-flight chunk reloads) so live {@code PalettedContainer} cold backings are never
     * stripped while {@code sourceData} can still be reloaded ({@code S-001}, {@code S-002}).
     *
     * @return {@code true} if {@code releaseAction} was deferred to post-flush (or already ran via
     *         the latch because the flush completed); {@code false} if {@code savedTag} does not carry
     *         a fresh direct payload and the caller should run {@code releaseAction} immediately.
     */
    public static boolean deferReleaseUntilFreshWriteFlush(
        final @Nullable CompoundTag savedTag,
        final Runnable releaseAction
    ) {
        if (savedTag != null
            && savedTag.paper$getDirectLoadAttachment() instanceof DirectFreshLcaWritePayload freshPayload) {
            freshPayload.releaseLatch().deferOrRunIfReleased(releaseAction);
            return true;
        }
        return false;
    }

    record DirectFreshLcaWritePayload(
        SerializableChunkData sourceData,
        int dataVersion,
        long lastUpdate,
        long inhabitedTime,
        String statusName,
        String[][] blockPalettes,
        LcaBlockSection.DirectSectionRef[] offHeapLca,
        LcaBlockSection[] preEncodedLca,
        byte[][] preEncodedFlatBytes,
        int[] preEncodedFlatBits,
        int[][] preResolvedDictIds,
        long[] precomputedOctreeMasks,
        boolean[] hasPrecomputedOctreeMask,
        long[][] blockData,
        String[][] biomePalettes,
        int[][] preResolvedBiomeDictIds,
        long[][] biomeData,
        byte[][] skyLights,
        byte[][] blockLights,
        byte[] residualTail,
        int waveSlotId,
        @Nullable Runnable onFlushComplete,
        DirectFreshReleaseLatch releaseLatch
    ) {
        void releaseResources() {
            this.releaseLatch.release(this.onFlushComplete, this.waveSlotId);
        }

        @Nullable SerializableChunkData tryCloneSourceDataForReload() {
            return this.releaseLatch.tryCloneSourceData(this.sourceData);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof DirectFreshLcaWritePayload other)) {
                return false;
            }
            return this.dataVersion == other.dataVersion
                && this.lastUpdate == other.lastUpdate
                && this.inhabitedTime == other.inhabitedTime
                && this.waveSlotId == other.waveSlotId
                && Objects.equals(this.sourceData, other.sourceData)
                && Objects.equals(this.statusName, other.statusName)
                && java.util.Arrays.deepEquals(this.blockPalettes, other.blockPalettes)
                && java.util.Arrays.equals(this.offHeapLca, other.offHeapLca)
                && java.util.Arrays.equals(this.preEncodedLca, other.preEncodedLca)
                && java.util.Arrays.deepEquals(this.preEncodedFlatBytes, other.preEncodedFlatBytes)
                && java.util.Arrays.equals(this.preEncodedFlatBits, other.preEncodedFlatBits)
                && java.util.Arrays.deepEquals(this.preResolvedDictIds, other.preResolvedDictIds)
                && java.util.Arrays.equals(this.precomputedOctreeMasks, other.precomputedOctreeMasks)
                && java.util.Arrays.equals(this.hasPrecomputedOctreeMask, other.hasPrecomputedOctreeMask)
                && java.util.Arrays.deepEquals(this.blockData, other.blockData)
                && java.util.Arrays.deepEquals(this.biomePalettes, other.biomePalettes)
                && java.util.Arrays.deepEquals(this.preResolvedBiomeDictIds, other.preResolvedBiomeDictIds)
                && java.util.Arrays.deepEquals(this.biomeData, other.biomeData)
                && java.util.Arrays.deepEquals(this.skyLights, other.skyLights)
                && java.util.Arrays.deepEquals(this.blockLights, other.blockLights)
                && java.util.Arrays.equals(this.residualTail, other.residualTail);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                this.sourceData,
                this.dataVersion,
                this.lastUpdate,
                this.inhabitedTime,
                this.statusName,
                this.waveSlotId
            );
            result = 31 * result + java.util.Arrays.deepHashCode(this.blockPalettes);
            result = 31 * result + java.util.Arrays.hashCode(this.offHeapLca);
            result = 31 * result + java.util.Arrays.hashCode(this.preEncodedLca);
            result = 31 * result + java.util.Arrays.deepHashCode(this.preEncodedFlatBytes);
            result = 31 * result + java.util.Arrays.hashCode(this.preEncodedFlatBits);
            result = 31 * result + java.util.Arrays.deepHashCode(this.preResolvedDictIds);
            result = 31 * result + java.util.Arrays.hashCode(this.precomputedOctreeMasks);
            result = 31 * result + java.util.Arrays.hashCode(this.hasPrecomputedOctreeMask);
            result = 31 * result + java.util.Arrays.deepHashCode(this.blockData);
            result = 31 * result + java.util.Arrays.deepHashCode(this.biomePalettes);
            result = 31 * result + java.util.Arrays.deepHashCode(this.preResolvedBiomeDictIds);
            result = 31 * result + java.util.Arrays.deepHashCode(this.biomeData);
            result = 31 * result + java.util.Arrays.deepHashCode(this.skyLights);
            result = 31 * result + java.util.Arrays.deepHashCode(this.blockLights);
            return 31 * result + java.util.Arrays.hashCode(this.residualTail);
        }

        @Override
        public String toString() {
            return "DirectFreshLcaWritePayload[sourceData=" + this.sourceData
                + ", dataVersion=" + this.dataVersion
                + ", lastUpdate=" + this.lastUpdate
                + ", inhabitedTime=" + this.inhabitedTime
                + ", statusName=" + this.statusName
                + ", blockPalettes=" + java.util.Arrays.deepToString(this.blockPalettes)
                + ", offHeapLca=" + java.util.Arrays.toString(this.offHeapLca)
                + ", preEncodedLca=" + java.util.Arrays.toString(this.preEncodedLca)
                + ", preEncodedFlatBytes=" + java.util.Arrays.deepToString(this.preEncodedFlatBytes)
                + ", preEncodedFlatBits=" + java.util.Arrays.toString(this.preEncodedFlatBits)
                + ", preResolvedDictIds=" + java.util.Arrays.deepToString(this.preResolvedDictIds)
                + ", precomputedOctreeMasks=" + java.util.Arrays.toString(this.precomputedOctreeMasks)
                + ", hasPrecomputedOctreeMask=" + java.util.Arrays.toString(this.hasPrecomputedOctreeMask)
                + ", blockData=" + java.util.Arrays.deepToString(this.blockData)
                + ", biomePalettes=" + java.util.Arrays.deepToString(this.biomePalettes)
                + ", preResolvedBiomeDictIds=" + java.util.Arrays.deepToString(this.preResolvedBiomeDictIds)
                + ", biomeData=" + java.util.Arrays.deepToString(this.biomeData)
                + ", skyLights=" + java.util.Arrays.deepToString(this.skyLights)
                + ", blockLights=" + java.util.Arrays.deepToString(this.blockLights)
                + ", residualTail=" + java.util.Arrays.toString(this.residualTail)
                + ", waveSlotId=" + this.waveSlotId + "]";
        }
    }

    private static final int MAX_POOLED_SERIALIZER_SCRATCH = 64;
    private static final ConcurrentLinkedQueue<SerializerScratch> SERIALIZER_SCRATCH_POOL =
        new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SERIALIZER_SCRATCH_POOL_SIZE = new AtomicInteger();

    private static final class SerializerScratch {
        final int[] mergedVoxels = new int[GoldLeafOffHeapBlockSectionBacking.SECTION_VOXELS];
        final LcaBlockSection.EncodeScratch encodeScratch = new LcaBlockSection.EncodeScratch();
    }

    private static SerializerScratch acquireSerializerScratch() {
        final SerializerScratch pooled = SERIALIZER_SCRATCH_POOL.poll();
        if (pooled != null) {
            SERIALIZER_SCRATCH_POOL_SIZE.decrementAndGet();
            return pooled;
        }
        return new SerializerScratch();
    }

    private static void releaseSerializerScratch(final SerializerScratch scratch) {
        if (SERIALIZER_SCRATCH_POOL_SIZE.incrementAndGet() <= MAX_POOLED_SERIALIZER_SCRATCH) {
            SERIALIZER_SCRATCH_POOL.offer(scratch);
        } else {
            SERIALIZER_SCRATCH_POOL_SIZE.decrementAndGet();
        }
    }

    private @Nullable CompoundTag tryBuildDirectFreshLcaEnvelope(
        final SerializableChunkData data,
        final String worldId,
        final LcaRegionStorageProvider provider
    ) {
        if (provider.delegate().storageKind() != 0) {
            return null;
        }
        final int cx = data.chunkPos().x();
        final int cz = data.chunkPos().z();
        final int archiveMinSectionY = -4;
        final int archiveSectionCount = 24;
        final String[][] blockPalettes = new String[archiveSectionCount][];
        final LcaBlockSection.DirectSectionRef[] offHeapLca =
            new LcaBlockSection.DirectSectionRef[archiveSectionCount];
        final LcaBlockSection[] preEncodedLca = new LcaBlockSection[archiveSectionCount];
        final byte[][] preEncodedFlatBytes = new byte[archiveSectionCount][];
        final int[] preEncodedFlatBits = new int[archiveSectionCount];
        final int[][] preResolvedDictIds = new int[archiveSectionCount][];
        final long[] precomputedOctreeMasks = new long[archiveSectionCount];
        final boolean[] hasPrecomputedOctreeMask = new boolean[archiveSectionCount];
        final long[][] blockData = new long[archiveSectionCount][];
        final String[][] biomePalettes = new String[archiveSectionCount][];
        final int[][] preResolvedBiomeDictIds = new int[archiveSectionCount][];
        final long[][] biomeData = new long[archiveSectionCount][];
        final byte[][] skyLights = new byte[archiveSectionCount][];
        final byte[][] blockLights = new byte[archiveSectionCount][];
        final GoldLeafPrioritizedLcaDictionary prioDict = GoldLeafPrioritizedLcaDictionary.get();
        final GoldLeafWorkloadArbiter.ArbiterPolicy arbiterPolicy = GoldLeafWorkloadArbiter.global().currentPolicy();
        final boolean autosaveGpuPackEnabled = AutosaveLcaPackCoordinator.isGpuPackingActive();
        final int autosaveGpuPackMinSections = arbiterPolicy.autosaveLcaPackMinSections();
        int[] gpuPackSlotIndices = null;
        List<LcaSectionPackKernel.SectionInput> gpuPackInputs = null;
        int gpuPackCount = 0;
        List<GoldLeafOffHeapBlockSectionBacking> pinnedOffHeapSlabs = null;
        List<AutosaveLcaPackCoordinator.SlabSliceHandle> pinnedDirectSlabHandles = null;
        boolean handoffComplete = false;
        int waveSlotId = -1;
        ListTag lowBoundary = null;
        ListTag highBoundary = null;
        int lowBoundaryCompactFlags = -1;
        int highBoundaryCompactFlags = -1;
        SerializerScratch dirtyScratch = null;

        try {
        for (final SerializableChunkData.SectionData section : data.sectionData()) {
            final int sy = section.y();
            final int idx = sy - archiveMinSectionY;
            final LevelChunkSection chunkSection = section.chunkSection();
            final int blockLightState = ((StarlightSectionData) (Object) section).starlight$getBlockLightState();
            final int skyLightState = ((StarlightSectionData) (Object) section).starlight$getSkyLightState();

            if (chunkSection != null && (idx < 0 || idx >= archiveSectionCount)) {
                // Custom-height dimension section outside [-4, 19]: fail closed to full serializer so no blocks/biomes are lost (S-004).
                return null;
            }
            if (chunkSection != null) {
                if (chunkSection.hasOnlyAir()) {
                    blockPalettes[idx] = SINGLE_AIR_PALETTE;
                    preResolvedDictIds[idx] = SINGLE_AIR_DICT_ID;
                    blockData[idx] = null;
                    this.uniformAirSectionsSkipped.incrementAndGet();
                } else {
                    final var coldBacking = chunkSection.paper$getColdBackingDirect();
                    if (coldBacking instanceof GoldLeafOffHeapBlockSectionBacking offHeap) {
                        if (offHeap.dirtyCount() == 0) {
                            if (!offHeap.isFlatBitpack() && offHeap.isDirectGatherWriteCompatible() && offHeap.tryPinForGatherWrite()) {
                                if (!offHeap.isDiskReadBacked()) {
                                    if (pinnedOffHeapSlabs == null) {
                                        pinnedOffHeapSlabs = new ArrayList<>(8);
                                    }
                                    pinnedOffHeapSlabs.add(offHeap);
                                }
                                offHeapLca[idx] = offHeap.toDirectSectionRef();
                                final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(offHeap.paletteRuntimeIds());
                                if (fastDictIds != null) {
                                    preResolvedDictIds[idx] = fastDictIds;
                                } else {
                                    blockPalettes[idx] = canonicalPaletteStrings(offHeap.palette());
                                }
                            } else {
                                if (dirtyScratch == null) {
                                    dirtyScratch = acquireSerializerScratch();
                                }
                                final LcaBlockSection mat = offHeap.toMaterializedLcaSection(dirtyScratch.encodeScratch);
                                if (mat == null) {
                                    return null;
                                }
                                final int[] matPalIds = mat.paletteRuntimeIds();
                                final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(matPalIds);
                                if (fastDictIds != null) {
                                    preResolvedDictIds[idx] = fastDictIds;
                                } else {
                                    final String[] palStrings = canonicalPaletteStringsFromRuntimeIds(matPalIds);
                                    if (palStrings == null) {
                                        return null;
                                    }
                                    blockPalettes[idx] = palStrings;
                                }
                                preEncodedLca[idx] = mat;
                            }
                        } else {
                            // Direct Delta-Roaring Encode for dirty off-heap sections: bypass throwaway
                            // flat-bitpack ActiveSlab round-trip and encode once from pooled scratch (goldleaf-ADR-053).
                            if (dirtyScratch == null) {
                                dirtyScratch = acquireSerializerScratch();
                            }
                            final int[] mergedVoxels = dirtyScratch.mergedVoxels;
                            if (!offHeap.materializeDirtyMergedVoxelsInto(mergedVoxels)) {
                                // Overlay cleared concurrently before snapshot: fall back cleanly to clean gather-write (S-004).
                                if (!offHeap.isFlatBitpack() && offHeap.isDirectGatherWriteCompatible() && offHeap.tryPinForGatherWrite()) {
                                    if (!offHeap.isDiskReadBacked()) {
                                        if (pinnedOffHeapSlabs == null) {
                                            pinnedOffHeapSlabs = new ArrayList<>(8);
                                        }
                                        pinnedOffHeapSlabs.add(offHeap);
                                    }
                                    offHeapLca[idx] = offHeap.toDirectSectionRef();
                                    final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(offHeap.paletteRuntimeIds());
                                    if (fastDictIds != null) {
                                        preResolvedDictIds[idx] = fastDictIds;
                                    } else {
                                        blockPalettes[idx] = canonicalPaletteStrings(offHeap.palette());
                                    }
                                } else {
                                    final LcaBlockSection mat = offHeap.toMaterializedLcaSection(dirtyScratch.encodeScratch);
                                    if (mat == null) {
                                        return null;
                                    }
                                    final int[] matPalIds = mat.paletteRuntimeIds();
                                    final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(matPalIds);
                                    if (fastDictIds != null) {
                                        preResolvedDictIds[idx] = fastDictIds;
                                    } else {
                                        final String[] palStrings = canonicalPaletteStringsFromRuntimeIds(matPalIds);
                                        if (palStrings == null) {
                                            return null;
                                        }
                                        blockPalettes[idx] = palStrings;
                                    }
                                    preEncodedLca[idx] = mat;
                                }
                            } else {
                                final int firstId = mergedVoxels[0];
                                boolean allUniform = true;
                                for (int v = 1; v < mergedVoxels.length; v++) {
                                    if (mergedVoxels[v] != firstId) {
                                        allUniform = false;
                                        break;
                                    }
                                }
                                if (allUniform) {
                                    final BlockState uniformState = Block.stateById(firstId);
                                    final BlockState resolved = uniformState != null ? uniformState : offHeap.palette()[0];
                                    final int did = prioDict.getOrRegisterBlockDictId(Block.getId(resolved), resolved);
                                    if (did >= 0) {
                                        preResolvedDictIds[idx] = new int[] {did};
                                    } else {
                                        blockPalettes[idx] = new String[] {canonicalBlockStateString(resolved)};
                                    }
                                } else {
                                    final LcaBlockSection mat =
                                        LcaBlockSection.encodeFromRuntimeVoxels(mergedVoxels, dirtyScratch.encodeScratch);
                                    if (mat == null) {
                                        return null;
                                    }
                                    final int[] matPalIds = mat.paletteRuntimeIds();
                                    final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(matPalIds);
                                    if (fastDictIds != null) {
                                        preResolvedDictIds[idx] = fastDictIds;
                                    } else {
                                        final String[] palStrings = canonicalPaletteStringsFromRuntimeIds(matPalIds);
                                        if (palStrings == null) {
                                            return null;
                                        }
                                        blockPalettes[idx] = palStrings;
                                    }
                                    preEncodedLca[idx] = mat;
                                }
                            }
                        }
                    } else if (coldBacking instanceof GoldLeafDirectBlockSectionBacking directSec) {
                        if (directSec.dirtyCount() == 0) {
                            blockPalettes[idx] = canonicalPaletteStrings(directSec.palette());
                            preEncodedLca[idx] = directSec.baseSection();
                        } else {
                            final GoldLeafDirectBlockSectionBacking.CompactionResult compacted = directSec.compactDirtyOffThread();
                            if (compacted == null) {
                                blockPalettes[idx] = canonicalPaletteStrings(directSec.palette());
                                preEncodedLca[idx] = directSec.baseSection();
                            } else if (compacted.compactedBacking() == null) {
                                blockPalettes[idx] = new String[] {canonicalBlockStateString(compacted.uniformFallback())};
                            } else {
                                blockPalettes[idx] = canonicalPaletteStrings(compacted.compactedBacking().palette());
                                preEncodedLca[idx] = compacted.compactedBacking().baseSection();
                            }
                        }
                    } else if (coldBacking instanceof GoldLeafFlatBlockSectionBacking flat) {
                        if (waveSlotId < 0 && flat.waveSlotId() >= 0) {
                            waveSlotId = flat.waveSlotId();
                        }
                        if (flat.dirtyCount() == 0) {
                            blockPalettes[idx] = canonicalPaletteStrings(flat.palette());
                            preEncodedFlatBytes[idx] = flat.flatBytes();
                            preEncodedFlatBits[idx] = flat.bitsPerVoxel();
                            preResolvedDictIds[idx] = flat.preResolvedDictIds();
                            if (flat.hasPrecomputedOctreeMask()) {
                                precomputedOctreeMasks[idx] = flat.precomputedOctreeMask64();
                                hasPrecomputedOctreeMask[idx] = true;
                            }
                        } else {
                            final GoldLeafFlatBlockSectionBacking.CompactionResult compacted = flat.compactDirtyOffThread();
                            if (compacted == null) {
                                blockPalettes[idx] = canonicalPaletteStrings(flat.palette());
                                preEncodedFlatBytes[idx] = flat.flatBytes();
                                preEncodedFlatBits[idx] = flat.bitsPerVoxel();
                                preResolvedDictIds[idx] = flat.preResolvedDictIds();
                                if (flat.hasPrecomputedOctreeMask()) {
                                    precomputedOctreeMasks[idx] = flat.precomputedOctreeMask64();
                                    hasPrecomputedOctreeMask[idx] = true;
                                }
                            } else if (compacted.compactedBacking() == null) {
                                blockPalettes[idx] = new String[] {canonicalBlockStateString(compacted.uniformFallback())};
                            } else {
                                blockPalettes[idx] = canonicalPaletteStrings(compacted.compactedBacking().palette());
                                preEncodedFlatBytes[idx] = compacted.compactedBacking().flatBytes();
                                preEncodedFlatBits[idx] = compacted.compactedBacking().bitsPerVoxel();
                            }
                        }
                    } else if (coldBacking != null) {
                        return null;
                    } else {
                        final BlockState fastUniform = chunkSection.paper$getUniformStateFast();
                        if (fastUniform != null) {
                            final int did = prioDict.getOrRegisterBlockDictId(Block.getId(fastUniform), fastUniform);
                            if (did >= 0) {
                                preResolvedDictIds[idx] = new int[] {did};
                            } else {
                                blockPalettes[idx] = new String[] {canonicalBlockStateString(fastUniform)};
                            }
                            blockData[idx] = null;
                        } else {
                        final PalettedContainer<BlockState> states = chunkSection.getStates();
                        final PalettedContainer.Data<BlockState> bd = states.data;
                        if (bd.configuration() instanceof net.minecraft.world.level.chunk.Configuration.Global) {
                            return null;
                        }
                        final int bits = bd.storage().getBits();
                        final int palSize = bd.palette().getSize();
                        if (palSize <= 0) {
                            return null;
                        }
                        if (bits == 0 || palSize == 1) {
                            blockPalettes[idx] = new String[] {canonicalBlockStateString(bd.palette().valueFor(0))};
                            blockData[idx] = null;
                        } else {
                            final int expectedBits = Math.max(4, net.minecraft.util.Mth.ceillog2(palSize));
                            if (bits != expectedBits) {
                                return null;
                            }
                            final String[] pal = new String[palSize];
                            final int[] runtimePalIds = autosaveGpuPackEnabled && bits == 4 && palSize >= 2 && palSize <= LcaSectionPackKernel.MAX_PALETTE_SIZE
                                ? new int[palSize]
                                : null;
                            for (int p = 0; p < palSize; p++) {
                                final BlockState st = bd.palette().valueFor(p);
                                pal[p] = canonicalBlockStateString(st);
                                if (runtimePalIds != null) {
                                    runtimePalIds[p] = Block.getId(st);
                                }
                            }
                            final long[] rawWords = bd.storage().getRaw();
                            blockPalettes[idx] = pal;
                            blockData[idx] = rawWords;
                            if (runtimePalIds != null && rawWords.length == 256) {
                                final LcaSectionPackKernel.SectionInput hotInput =
                                    AutosaveLcaPackCoordinator.fromHot4BitLongs(rawWords, runtimePalIds);
                                if (hotInput != null) {
                                    if (gpuPackInputs == null) {
                                        gpuPackSlotIndices = new int[archiveSectionCount];
                                        gpuPackInputs = new ArrayList<>(archiveSectionCount);
                                    }
                                    gpuPackSlotIndices[gpuPackCount++] = idx;
                                    gpuPackInputs.add(hotInput);
                                }
                            }
                        }
                        }
                    }
                }

                final PalettedContainerRO<net.minecraft.core.Holder<Biome>> biomesRo = chunkSection.getBiomes();
                if (!(biomesRo instanceof PalettedContainer<net.minecraft.core.Holder<Biome>> biomeContainer)) {
                    return null;
                }
                final PalettedContainer.Data<net.minecraft.core.Holder<Biome>> biomeD = biomeContainer.data;
                if (biomeD.configuration() instanceof net.minecraft.world.level.chunk.Configuration.Global) {
                    return null;
                }
                final int bBits = biomeD.storage().getBits();
                final int bPalSize = biomeD.palette().getSize();
                if (bPalSize <= 0) {
                    return null;
                }
                if (bBits == 0 || bPalSize == 1) {
                    final int[] fastBiomeIds = prioDict.tryResolveBiomePaletteDictIds(biomeD);
                    if (fastBiomeIds != null) {
                        preResolvedBiomeDictIds[idx] = fastBiomeIds;
                    } else {
                        biomePalettes[idx] = new String[] {canonicalBiomeString(biomeD.palette().valueFor(0))};
                    }
                    biomeData[idx] = null;
                } else {
                    final int expectedBBits = net.minecraft.util.Mth.ceillog2(bPalSize);
                    if (bBits != expectedBBits) {
                        return null;
                    }
                    final int[] fastBiomeIds = prioDict.tryResolveBiomePaletteDictIds(biomeD);
                    if (fastBiomeIds != null) {
                        preResolvedBiomeDictIds[idx] = fastBiomeIds;
                    } else {
                        final String[] bPal = new String[bPalSize];
                        for (int p = 0; p < bPalSize; p++) {
                            bPal[p] = canonicalBiomeString(biomeD.palette().valueFor(p));
                        }
                        biomePalettes[idx] = bPal;
                    }
                    biomeData[idx] = biomeD.storage().getRaw();
                }

                skyLights[idx] = section.skyLight() != null
                    ? section.skyLight().getData()
                    : (skyLightState == 1 ? LcaRegionFileStorage.allZeroLight2048() : null);
                blockLights[idx] = section.blockLight() != null
                    ? section.blockLight().getData()
                    : (blockLightState == 1 ? LcaRegionFileStorage.allZeroLight2048() : null);
            } else {
                final byte[] skyData = section.skyLight() != null ? section.skyLight().getData() : null;
                final byte[] blkData = section.blockLight() != null ? section.blockLight().getData() : null;
                boolean encodedCompact = false;
                if (sy == archiveMinSectionY - 1 && lowBoundary == null && lowBoundaryCompactFlags < 0) {
                    final int cf = LcaRegionWriter.encodeCompactBoundaryLightFlags(
                        skyData, skyLightState, blkData, blockLightState
                    );
                    if (cf > 0) {
                        lowBoundaryCompactFlags = cf;
                        encodedCompact = true;
                    } else if (cf == 0) {
                        encodedCompact = true;
                    }
                } else if (sy == archiveMinSectionY + archiveSectionCount && highBoundary == null && highBoundaryCompactFlags < 0) {
                    final int cf = LcaRegionWriter.encodeCompactBoundaryLightFlags(
                        skyData, skyLightState, blkData, blockLightState
                    );
                    if (cf > 0) {
                        highBoundaryCompactFlags = cf;
                        encodedCompact = true;
                    } else if (cf == 0) {
                        encodedCompact = true;
                    }
                }
                if (!encodedCompact) {
                    final CompoundTag bSec = new CompoundTag();
                    if (blkData != null) {
                        bSec.putByteArray("BlockLight", blkData);
                    }
                    if (skyData != null) {
                        bSec.putByteArray("SkyLight", skyData);
                    }
                    if (blockLightState > 0) {
                        bSec.putInt(SaveUtil.BLOCKLIGHT_STATE_TAG, blockLightState);
                    }
                    if (skyLightState > 0) {
                        bSec.putInt(SaveUtil.SKYLIGHT_STATE_TAG, skyLightState);
                    }
                    if (!bSec.isEmpty()) {
                        bSec.putByte("Y", (byte) sy);
                        if (sy < archiveMinSectionY) {
                            if (lowBoundary == null) {
                                lowBoundary = new ListTag();
                            }
                            lowBoundary.add(bSec);
                        } else {
                            if (highBoundary == null) {
                                highBoundary = new ListTag();
                            }
                            highBoundary.add(bSec);
                        }
                    }
                }
            }
        }

        if (autosaveGpuPackEnabled && gpuPackInputs != null && gpuPackCount > 0) {
            final GoldLeafConfig.Compute.Arbiter arbCfg = GoldLeafConfig.get().compute.arbiter;
            if (arbCfg.autosaveLcaPackDirectSlab
                && (arbCfg.autosaveLcaPackCoalesceDiskSaves || gpuPackCount >= autosaveGpuPackMinSections)) {
                final List<AutosaveLcaPackCoordinator.SlabSliceHandle> slabSlices = arbCfg.autosaveLcaPackCoalesceDiskSaves
                    ? AutosaveLcaPackCoordinator.submitCoalescedDiskSave(gpuPackInputs, SectionPackSink.FLUSH_DISK).join()
                    : AutosaveLcaPackCoordinator.packBatchToSlab(gpuPackInputs, SectionPackSink.FLUSH_DISK).slices();
                for (int i = 0; i < gpuPackCount && i < slabSlices.size(); i++) {
                    final int secIdx = gpuPackSlotIndices[i];
                    final AutosaveLcaPackCoordinator.SlabSliceHandle slice = slabSlices.get(i);
                    if (slice.isUniform() && slice.uniformStateId() >= 0) {
                        slice.releaseAllPins();
                        final BlockState uniformState = Block.stateById(slice.uniformStateId());
                        if (uniformState != null) {
                            final int did = prioDict.getOrRegisterBlockDictId(slice.uniformStateId(), uniformState);
                            if (did >= 0) {
                                preResolvedDictIds[secIdx] = new int[] { did };
                                blockPalettes[secIdx] = null;
                            } else {
                                blockPalettes[secIdx] = new String[] { canonicalBlockStateString(uniformState) };
                                preResolvedDictIds[secIdx] = null;
                            }
                            offHeapLca[secIdx] = null;
                            preEncodedLca[secIdx] = null;
                            blockData[secIdx] = null;
                        }
                    } else if (slice.hasOffHeapSlice()) {
                        final int[] sortedIds = slice.paletteRuntimeIds();
                        final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(sortedIds);
                        if (fastDictIds != null) {
                            preResolvedDictIds[secIdx] = fastDictIds;
                            blockPalettes[secIdx] = null;
                        } else {
                            final String[] sortedPal = new String[sortedIds.length];
                            boolean allResolved = true;
                            for (int k = 0; k < sortedIds.length; k++) {
                                final BlockState st = Block.stateById(sortedIds[k]);
                                if (st == null) {
                                    allResolved = false;
                                    break;
                                }
                                sortedPal[k] = canonicalBlockStateString(st);
                            }
                            if (!allResolved) {
                                slice.releaseAllPins();
                                continue;
                            }
                            blockPalettes[secIdx] = sortedPal;
                            preResolvedDictIds[secIdx] = null;
                        }
                        if (pinnedDirectSlabHandles == null) {
                            pinnedDirectSlabHandles = new ArrayList<>(gpuPackCount);
                        }
                        pinnedDirectSlabHandles.add(slice);
                        offHeapLca[secIdx] = slice.toDirectSectionRef();
                        preEncodedLca[secIdx] = null;
                        blockData[secIdx] = null;
                    } else {
                        slice.releaseAllPins();
                    }
                }
            } else if (gpuPackCount >= autosaveGpuPackMinSections) {
                final AutosaveLcaPackCoordinator.BatchResult packedBatch =
                    AutosaveLcaPackCoordinator.packBatch(gpuPackInputs);
                final List<LcaSectionPackKernel.DecodedSection> decodedSections = packedBatch.sections();
                for (int i = 0; i < gpuPackCount && i < decodedSections.size(); i++) {
                    final int secIdx = gpuPackSlotIndices[i];
                    final LcaSectionPackKernel.DecodedSection decoded = decodedSections.get(i);
                    if (decoded.outMode() == LcaSectionPackKernel.OUT_MODE_UNIFORM && decoded.uniformStateId() >= 0) {
                        final BlockState uniformState = Block.stateById(decoded.uniformStateId());
                        if (uniformState != null) {
                            final int did = prioDict.getOrRegisterBlockDictId(decoded.uniformStateId(), uniformState);
                            if (did >= 0) {
                                preResolvedDictIds[secIdx] = new int[] { did };
                                blockPalettes[secIdx] = null;
                            } else {
                                blockPalettes[secIdx] = new String[] { canonicalBlockStateString(uniformState) };
                                preResolvedDictIds[secIdx] = null;
                            }
                            preEncodedLca[secIdx] = null;
                            blockData[secIdx] = null;
                        }
                    } else if (decoded.lcaSection() != null) {
                        final LcaBlockSection lcaSec = decoded.lcaSection();
                        final int[] sortedIds = lcaSec.paletteRuntimeIds();
                        final int[] fastDictIds = prioDict.tryResolveBlockPaletteDictIds(sortedIds);
                        if (fastDictIds != null) {
                            preResolvedDictIds[secIdx] = fastDictIds;
                            blockPalettes[secIdx] = null;
                        } else {
                            final String[] sortedPal = new String[sortedIds.length];
                            boolean allResolved = true;
                            for (int k = 0; k < sortedIds.length; k++) {
                                final BlockState st = Block.stateById(sortedIds[k]);
                                if (st == null) {
                                    allResolved = false;
                                    break;
                                }
                                sortedPal[k] = canonicalBlockStateString(st);
                            }
                            if (!allResolved) {
                                continue;
                            }
                            blockPalettes[secIdx] = sortedPal;
                            preResolvedDictIds[secIdx] = null;
                        }
                        preEncodedLca[secIdx] = lcaSec;
                        blockData[secIdx] = null;
                    }
                }
            }
        }

        boolean pinnedWaveSave = false;
        try {
            final byte[] residualTail = encodeResidualMetadataNbt(
                data, lowBoundary, highBoundary, lowBoundaryCompactFlags, highBoundaryCompactFlags
            );
            final String statusName = BuiltInRegistries.CHUNK_STATUS.getKey(data.chunkStatus()).toString();
            final int dataVersion = net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version();
            if (waveSlotId >= 0) {
                pinnedWaveSave = WaveChunkArena.global().tryBeginSave(waveSlotId);
            }
            final int finalWaveSlotId = pinnedWaveSave ? waveSlotId : -1;
            final List<GoldLeafOffHeapBlockSectionBacking> finalPinnedSlabs = pinnedOffHeapSlabs;
            final List<AutosaveLcaPackCoordinator.SlabSliceHandle> finalPinnedDirectSlabs = pinnedDirectSlabHandles;
            final Runnable onFlushComplete;
            if (finalWaveSlotId >= 0
                || (finalPinnedSlabs != null && !finalPinnedSlabs.isEmpty())
                || (finalPinnedDirectSlabs != null && !finalPinnedDirectSlabs.isEmpty())) {
                final java.util.concurrent.atomic.AtomicBoolean released =
                    new java.util.concurrent.atomic.AtomicBoolean();
                onFlushComplete = () -> {
                    if (!released.compareAndSet(false, true)) {
                        return;
                    }
                    if (finalPinnedSlabs != null) {
                        for (int i = 0; i < finalPinnedSlabs.size(); i++) {
                            finalPinnedSlabs.get(i).releaseGatherWritePin();
                        }
                    }
                    if (finalPinnedDirectSlabs != null) {
                        for (int i = 0; i < finalPinnedDirectSlabs.size(); i++) {
                            finalPinnedDirectSlabs.get(i).releaseGatherWritePin();
                        }
                    }
                    if (finalWaveSlotId >= 0) {
                        WaveChunkArena.global().completeSave(finalWaveSlotId);
                    }
                };
            } else {
                onFlushComplete = null;
            }
            final DirectFreshLcaWritePayload payload = new DirectFreshLcaWritePayload(
                data,
                dataVersion,
                data.lastUpdateTime(),
                data.inhabitedTime(),
                statusName,
                blockPalettes,
                offHeapLca,
                preEncodedLca,
                preEncodedFlatBytes,
                preEncodedFlatBits,
                preResolvedDictIds,
                precomputedOctreeMasks,
                hasPrecomputedOctreeMask,
                blockData,
                biomePalettes,
                preResolvedBiomeDictIds,
                biomeData,
                skyLights,
                blockLights,
                residualTail,
                finalWaveSlotId,
                onFlushComplete,
                new DirectFreshReleaseLatch()
            );
            final CompoundTag envelope = NbtUtils.addCurrentDataVersion(new CompoundTag());
            envelope.putInt("xPos", cx);
            envelope.putInt("zPos", cz);
            envelope.putString("Status", statusName);
            envelope.paper$setDirectLoadAttachment(payload);
            handoffComplete = true;
            this.zeroNbtFreshDirectWrites.incrementAndGet();
            return envelope;
        } catch (final IOException | RuntimeException ex) {
            if (pinnedWaveSave) {
                WaveChunkArena.global().completeSave(waveSlotId);
            }
            LOGGER.warn(
                "Zero-NBT fresh direct .lca envelope build failed for {} ({}, {}); falling back to full direct serialization",
                worldId, cx, cz, ex
            );
            return null;
        }
        } finally {
            if (dirtyScratch != null) {
                releaseSerializerScratch(dirtyScratch);
            }
            if (gpuPackInputs != null) {
                for (int i = 0; i < gpuPackInputs.size(); i++) {
                    gpuPackInputs.get(i).releaseOffHeap();
                }
            }
            if (!handoffComplete) {
                if (pinnedOffHeapSlabs != null) {
                    for (int i = 0; i < pinnedOffHeapSlabs.size(); i++) {
                        pinnedOffHeapSlabs.get(i).releaseGatherWritePin();
                    }
                }
                if (pinnedDirectSlabHandles != null) {
                    for (int i = 0; i < pinnedDirectSlabHandles.size(); i++) {
                        pinnedDirectSlabHandles.get(i).releaseAllPins();
                    }
                }
            }
        }
    }

    private static byte[] unpack4BitSimpleStorage(final long[] rawWords256) {
        final byte[] out = new byte[LcaSectionPackKernel.SECTION_VOXELS];
        for (int w = 0; w < 256; w++) {
            long word = rawWords256[w];
            final int base = w << 4;
            for (int e = 0; e < 16; e++) {
                out[base + e] = (byte) (word & 0xFL);
                word >>>= 4;
            }
        }
        return out;
    }

    private static String[] canonicalPaletteStrings(final BlockState[] states) {
        final String[] out = new String[states.length];
        for (int i = 0; i < states.length; i++) {
            out[i] = canonicalBlockStateString(states[i]);
        }
        return out;
    }

    private static String canonicalBiomeString(final net.minecraft.core.Holder<Biome> holder) {
        return holder.unwrapKey()
            .map(key -> key.identifier().toString())
            .orElse("minecraft:plains");
    }

    public long zeroNbtFreshDirectWrites() {
        return this.zeroNbtFreshDirectWrites.get();
    }

    private static @Nullable BlockState resolveNonInlineUniformState(
        final RawChunkFrameSnapshot baseSnapshot,
        final int[] relStarts,
        final int[] palMap,
        final int sectionIdx
    ) {
        if (relStarts == null || palMap == null || sectionIdx < 0 || sectionIdx >= relStarts.length) {
            return null;
        }
        final int relStart = relStarts[sectionIdx];
        if (relStart < 0) {
            return null;
        }
        final byte[] buf = baseSnapshot.chunkFrame();
        int pos = baseSnapshot.sectionDirectoryEnd() + relStart;
        if (pos + 2 >= buf.length) {
            return null;
        }
        final int sectionHeader = buf[pos++] & 0xFF;
        final int blockMode = (sectionHeader >>> 4) & 3;
        if (blockMode != 0) { // 0 == BLOCK_MODE_UNIFORM
            return null;
        }
        int paletteLen = 0;
        int shift = 0;
        while (pos < buf.length && shift <= 28) {
            final int b = buf[pos++] & 0xFF;
            paletteLen |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        if (paletteLen != 1) {
            return null;
        }
        int diskId = 0;
        shift = 0;
        while (pos < buf.length && shift <= 28) {
            final int b = buf[pos++] & 0xFF;
            diskId |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        if (diskId < 0 || diskId >= palMap.length) {
            return null;
        }
        final int runtimeId = palMap[diskId];
        return runtimeId >= 0 ? Block.stateById(runtimeId) : null;
    }

    private static void flushColdSectionBackingsFromFrame(
        final SerializableChunkData.SectionData[] sectionsByIndex,
        final int dirtySectionMask,
        final RawChunkFrameSnapshot refreshed,
        final Function<String, Integer> runtimeLookup
    ) {
        if (dirtySectionMask == 0) {
            return;
        }
        final int[] dictToRuntime = refreshed.dictIdToRuntimeId();
        if (dictToRuntime == null || dictToRuntime.length == 0) {
            return;
        }
        for (int idx = 0; idx < sectionsByIndex.length && idx < refreshed.sectionCount(); idx++) {
            if ((dirtySectionMask & (1 << idx)) == 0) {
                continue;
            }
            final SerializableChunkData.SectionData sd = sectionsByIndex[idx];
            if (sd == null || sd.chunkSection() == null) {
                continue;
            }
            final var existingCold = sd.chunkSection().paper$getColdBackingDirect();
            if (existingCold instanceof GoldLeafDirectBlockSectionBacking
                || existingCold instanceof GoldLeafOffHeapBlockSectionBacking
                || existingCold instanceof GoldLeafFlatBlockSectionBacking) {
                final String existingWorldId;
                if (existingCold instanceof GoldLeafDirectBlockSectionBacking m) {
                    existingWorldId = m.worldId();
                } else if (existingCold instanceof GoldLeafOffHeapBlockSectionBacking oh) {
                    existingWorldId = oh.worldId();
                } else {
                    existingWorldId = ((GoldLeafFlatBlockSectionBacking) existingCold).worldId();
                }
                final int entry16 = refreshed.sectionDirectoryEntry16(idx);
                if (entry16 == 0 || (entry16 & 0x8000) != 0) {
                    final int uniformId = refreshed.resolveInlineUniformRuntimeStateId(idx, runtimeLookup);
                    final BlockState uniformState = uniformId >= 0 ? Block.stateById(uniformId) : null;
                    if (uniformState != null) {
                        final LevelChunkSection sec = sd.chunkSection();
                        if (sec.paper$hasMaterializedStates()) {
                            sec.getStates().paper$installUniform(uniformState);
                        } else {
                            final ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi<BlockState> prev = sec.paper$getDirectBacking();
                            sec.paper$restoreUniformWithoutDetachingPrev(uniformState);
                            if (prev != null) {
                                prev.onDetachedFromContainer();
                            }
                        }
                    }
                    continue;
                }
                final LcaBlockSection lcaSec = refreshed.tryExtractBlockSection(idx, runtimeLookup);
                final GoldLeafDirectBlockSectionBacking cleanLca =
                    lcaSec != null ? GoldLeafDirectBlockSectionBacking.fromExtracted(lcaSec, existingWorldId) : null;
                if (cleanLca != null) {
                    sd.chunkSection().paper$swapDirectBacking(cleanLca);
                }
                continue;
            }
            if (!(existingCold instanceof GoldLeafBlockSectionBacking coldBacking)) {
                continue;
            }
            final byte[] sectionFrame = refreshed.sliceSectionFrameWithRuntimePalette(idx, runtimeLookup);
            final int uniformId = refreshed.resolveInlineUniformRuntimeStateId(idx, runtimeLookup);
            if (uniformId < 0) {
                continue;
            }
            final LcaSectionBacking compacted = LcaSectionBacking.fromColdSectionFrameHydrated(
                sectionFrame,
                uniformId,
                id -> {
                    final BlockState s = Block.stateById(id);
                    return s != null && !s.isAir();
                },
                id -> {
                    final BlockState s = Block.stateById(id);
                    return s != null && s.isRandomlyTicking();
                },
                id -> {
                    final BlockState s = Block.stateById(id);
                    return s != null && s.getFluidState().isRandomlyTicking();
                }
            );
            coldBacking.replaceCompactedBacking(compacted);
        }
    }

    /**
     * Direct zero-NBT CoW splice entry point for callers/tests with explicit world ID and dirty
     * section voxel arrays, bypassing section {@code CompoundTag} construction and {@code NbtIo.write()}.
     */
    public @Nullable CompoundTag commitDirectCoW(
        final String worldId,
        final int chunkX,
        final int chunkZ,
        final int dirtySectionMask,
        final IntFunction<int[]> dirtySectionVoxels,
        final @Nullable IntFunction<byte[]> updatedSkyLight,
        final @Nullable IntFunction<byte[]> updatedBlockLight,
        final byte @Nullable [] residualMetadataNbt
    ) throws IOException {
        Objects.requireNonNull(worldId, "worldId");
        final LcaChunkResidencyCache cache = this.residencyManager.getCacheIfPresent(worldId);
        final LcaRegionStorageProvider provider = this.residencyManager.getStorageProvider(worldId);
        if (cache == null || provider == null) {
            return null;
        }
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final long commitEpoch = cache.beginCommitEpoch(chunkKey);
        final LcaChunkResidencyCache.FrozenReadSnapshot snapshot = cache.getReadSnapshot(chunkKey);
        if (commitEpoch < 0L || snapshot == null) {
            return null;
        }
        final byte[] committedFrame = provider.commitAndGetSplicedChunkFrameCoW(
            chunkX,
            chunkZ,
            snapshot.baseFrame().chunkFrame(),
            dirtySectionMask,
            dirtySectionVoxels,
            updatedSkyLight,
            updatedBlockLight,
            residualMetadataNbt
        );
        if (committedFrame == null) {
            return null;
        }
        final RawChunkFrameSnapshot refreshed = provider.readRawChunkFrame(
            chunkX,
            chunkZ,
            canonicalToRuntimeStateLookup()
        );
        if (refreshed != null) {
            cache.completeCommitSwap(chunkKey, commitEpoch, refreshed);
        } else {
            cache.markUnloadedAndEvict(chunkKey);
        }
        this.zeroNbtCoWSplices.incrementAndGet();
        return createDirectCoWCommittedSentinel(worldId, chunkX, chunkZ);
    }

    static CompoundTag createDirectCoWCommittedSentinel(
        final @Nullable String worldId,
        final int chunkX,
        final int chunkZ
    ) {
        return createDirectCoWCommittedSentinel(worldId, chunkX, chunkZ, "minecraft:full");
    }

    static CompoundTag createDirectCoWCommittedSentinel(
        final @Nullable String worldId,
        final int chunkX,
        final int chunkZ,
        final String statusName
    ) {
        final CompoundTag sentinel = NbtUtils.addCurrentDataVersion(new CompoundTag());
        sentinel.putBoolean(LcaRegionFileStorage.DIRECT_COW_COMMITTED_TAG, true);
        sentinel.putInt("xPos", chunkX);
        sentinel.putInt("zPos", chunkZ);
        sentinel.putString("Status", statusName != null && !statusName.isBlank() ? statusName : "minecraft:full");
        if (worldId != null && !worldId.isBlank()) {
            sentinel.putString(DIRECT_COW_WORLD_TAG, worldId);
        }
        return sentinel;
    }

    static byte[] encodeResidualMetadataNbt(final SerializableChunkData data) throws IOException {
        return encodeResidualMetadataNbt(data, null, null, -1, -1);
    }

    static byte[] encodeResidualMetadataNbt(
        final SerializableChunkData data,
        final @Nullable ListTag lowBoundarySections,
        final @Nullable ListTag highBoundarySections
    ) throws IOException {
        return encodeResidualMetadataNbt(data, lowBoundarySections, highBoundarySections, -1, -1);
    }

    private static String blockRegistryId(final Block block) {
        String id = BLOCK_REGISTRY_ID_CACHE.get(block);
        if (id == null) {
            id = BuiltInRegistries.BLOCK.getKey(block).toString();
            BLOCK_REGISTRY_ID_CACHE.putIfAbsent(block, id);
        }
        return id;
    }

    private static String fluidRegistryId(final Fluid fluid) {
        String id = FLUID_REGISTRY_ID_CACHE.get(fluid);
        if (id == null) {
            id = BuiltInRegistries.FLUID.getKey(fluid).toString();
            FLUID_REGISTRY_ID_CACHE.putIfAbsent(fluid, id);
        }
        return id;
    }

    static byte[] encodeResidualMetadataNbt(
        final SerializableChunkData data,
        final @Nullable ListTag lowBoundarySections,
        final @Nullable ListTag highBoundarySections,
        final int lowBoundaryCompactFlags,
        final int highBoundaryCompactFlags
    ) throws IOException {
        CompoundTag tag = null;
        if (lowBoundarySections != null && !lowBoundarySections.isEmpty()) {
            tag = new CompoundTag();
            tag.put("_lca_boundary_low", lowBoundarySections);
        }
        if (highBoundarySections != null && !highBoundarySections.isEmpty()) {
            if (tag == null) tag = new CompoundTag();
            tag.put("_lca_boundary_high", highBoundarySections);
        }
        if (data.blendingData() != null) {
            if (tag == null) tag = new CompoundTag();
            tag.storeNullable("blending_data", BlendingData.Packed.CODEC, data.blendingData());
        }
        if (data.belowZeroRetrogen() != null) {
            if (tag == null) tag = new CompoundTag();
            tag.storeNullable("below_zero_retrogen", BelowZeroRetrogen.CODEC, data.belowZeroRetrogen());
        }
        if (!data.upgradeData().isEmpty()) {
            if (tag == null) tag = new CompoundTag();
            tag.put("UpgradeData", data.upgradeData().write());
        }
        final boolean hasStarlightVersion = data.lightCorrect() && !data.chunkStatus().isBefore(ChunkStatus.LIGHT);
        final boolean isLightOnTrue = data.lightCorrect();

        final boolean emptyBlockEntities = data.blockEntities().isEmpty();
        if (!emptyBlockEntities) {
            if (tag == null) tag = new CompoundTag();
            final ListTag blockEntityTags = new ListTag();
            blockEntityTags.addAll(data.blockEntities());
            tag.put("block_entities", blockEntityTags);
        }
        if (data.chunkStatus().getChunkType() == ChunkType.PROTOCHUNK && !data.entities().isEmpty()) {
            if (tag == null) tag = new CompoundTag();
            final ListTag entityTags = new ListTag();
            entityTags.addAll(data.entities());
            tag.put("entities", entityTags);
        }

        final ChunkAccess.PackedTicks packedTicks = data.packedTicks();
        final List<SavedTick<Block>> blockTicks = packedTicks.blocks();
        final List<SavedTick<Fluid>> fluidTicks = packedTicks.fluids();
        String[] btIds = null;
        int[] btX = null, btY = null, btZ = null, btT = null, btP = null;
        String[] ftIds = null;
        int[] ftX = null, ftY = null, ftZ = null, ftT = null, ftP = null;
        if (blockTicks.size() <= 65_536 && fluidTicks.size() <= 65_536) {
            final int btCount = blockTicks.size();
            if (btCount == 0) {
                btIds = EMPTY_STRINGS;
            } else {
                btIds = new String[btCount];
                btX = new int[btCount];
                btY = new int[btCount];
                btZ = new int[btCount];
                btT = new int[btCount];
                btP = new int[btCount];
                for (int i = 0; i < btCount; i++) {
                    final SavedTick<Block> t = blockTicks.get(i);
                    btIds[i] = blockRegistryId(t.type());
                    btX[i] = t.pos().getX();
                    btY[i] = t.pos().getY();
                    btZ[i] = t.pos().getZ();
                    btT[i] = t.delay();
                    btP[i] = t.priority().getValue();
                }
            }
            final int ftCount = fluidTicks.size();
            if (ftCount == 0) {
                ftIds = EMPTY_STRINGS;
            } else {
                ftIds = new String[ftCount];
                ftX = new int[ftCount];
                ftY = new int[ftCount];
                ftZ = new int[ftCount];
                ftT = new int[ftCount];
                ftP = new int[ftCount];
                for (int i = 0; i < ftCount; i++) {
                    final SavedTick<Fluid> t = fluidTicks.get(i);
                    ftIds[i] = fluidRegistryId(t.type());
                    ftX[i] = t.pos().getX();
                    ftY[i] = t.pos().getY();
                    ftZ[i] = t.pos().getZ();
                    ftT[i] = t.delay();
                    ftP[i] = t.priority().getValue();
                }
            }
        } else {
            if (tag == null) tag = new CompoundTag();
            SerializableChunkData.saveTicks(tag, packedTicks);
        }

        final ShortList[] ppSections = data.postProcessingSections();
        boolean ppAllEmpty = ppSections != null && ppSections.length <= 255;
        if (ppAllEmpty) {
            for (final ShortList list : ppSections) {
                if (list != null && !list.isEmpty()) {
                    ppAllEmpty = false;
                    break;
                }
            }
        }
        final int emptyPostProcessingCount;
        short[][] sparsePostProcessing = null;
        if (ppAllEmpty) {
            emptyPostProcessingCount = ppSections.length;
        } else if (ppSections != null && ppSections.length > 0 && ppSections.length <= 255) {
            boolean canSparse = true;
            final short[][] sparse = new short[ppSections.length][];
            for (int i = 0; i < ppSections.length; i++) {
                final ShortList list = ppSections[i];
                if (list != null && !list.isEmpty()) {
                    if (list.size() > 4096) {
                        canSparse = false;
                        break;
                    }
                    sparse[i] = list.toShortArray();
                }
            }
            emptyPostProcessingCount = -1;
            if (canSparse) {
                sparsePostProcessing = sparse;
            } else {
                if (tag == null) tag = new CompoundTag();
                tag.put("PostProcessing", SerializableChunkData.packOffsets(ppSections));
            }
        } else {
            emptyPostProcessingCount = -1;
            if (tag == null) tag = new CompoundTag();
            tag.put("PostProcessing", SerializableChunkData.packOffsets(ppSections));
        }

        final Map<Heightmap.Types, long[]> hms = data.heightmaps();
        final String[] hmKeys;
        final long[][] hmLongs;
        if (!hms.isEmpty()) {
            hmKeys = new String[hms.size()];
            hmLongs = new long[hms.size()][];
            int hi = 0;
            for (final Map.Entry<Heightmap.Types, long[]> e : hms.entrySet()) {
                hmKeys[hi] = e.getKey().getSerializationKey();
                hmLongs[hi] = e.getValue();
                hi++;
            }
        } else {
            hmKeys = null;
            hmLongs = null;
        }

        final CompoundTag structureData = data.structureData();
        final boolean emptyStructures = isEmptyVanillaStructureTag(structureData);
        byte[] structuresNbtBytes = null;
        if (!emptyStructures && structureData != null) {
            final ByteArrayOutputStream structOut = new ByteArrayOutputStream(256);
            try (DataOutputStream sDataOut = new DataOutputStream(structOut)) {
                NbtIo.write(structureData, sDataOut);
            }
            structuresNbtBytes = structOut.toByteArray();
        }
        if (data.persistentDataContainer() != null) {
            if (tag == null) tag = new CompoundTag();
            tag.put("ChunkBukkitValues", data.persistentDataContainer());
        }

        final byte[] remainingNbt;
        if (tag == null || tag.isEmpty()) {
            remainingNbt = null;
        } else {
            final ByteArrayOutputStream rawOut = new ByteArrayOutputStream(256);
            try (DataOutputStream dataOut = new DataOutputStream(rawOut)) {
                NbtIo.write(tag, dataOut);
            }
            remainingNbt = rawOut.toByteArray();
        }
        return LcaRegionWriter.encodeCompactResidualTailV3(
            data.chunkPos().x(),
            data.chunkPos().z(),
            emptyBlockEntities,
            emptyStructures,
            isLightOnTrue,
            hasStarlightVersion ? SaveUtil.STARLIGHT_LIGHT_VERSION : -1,
            emptyPostProcessingCount,
            lowBoundaryCompactFlags,
            highBoundaryCompactFlags,
            hmKeys,
            hmLongs,
            btIds, btX, btY, btZ, btT, btP,
            ftIds, ftX, ftY, ftZ, ftT, ftP,
            sparsePostProcessing,
            structuresNbtBytes,
            remainingNbt
        );
    }

    private static boolean isEmptyVanillaStructureTag(final @Nullable CompoundTag structureData) {
        if (structureData == null || structureData.isEmpty()) {
            return true;
        }
        if (structureData.size() != 2) {
            return false;
        }
        final CompoundTag refs = structureData.getCompound("References").orElse(null);
        final CompoundTag starts = structureData.getCompound("starts")
            .or(() -> structureData.getCompound("Starts"))
            .orElse(null);
        return refs != null && refs.isEmpty() && starts != null && starts.isEmpty();
    }

    /**
     * Serializes a direct-backed or uniform {@link LevelChunkSection} straight to vanilla
     * {@code block_states} NBT ({@code palette} + optional {@code data} {@link LongArrayTag})
     * without materializing a Java-heap {@link PalettedContainer} ({@code goldleaf-ADR-045},
     * {@code S-001}, {@code S-004}).
     */
    static CompoundTag encodeBlockStatesNbtDirect(final LevelChunkSection chunkSection) {
        final BlockState fastUniform = chunkSection.paper$getUniformStateFast();
        if (fastUniform != null) {
            final CompoundTag blockStatesTag = new CompoundTag();
            final ListTag paletteTag = new ListTag();
            paletteTag.add(BlockState.CODEC.encodeStart(NbtOps.INSTANCE, fastUniform).getOrThrow());
            blockStatesTag.put("palette", paletteTag);
            return blockStatesTag;
        }
        final it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<BlockState> stateToIndex =
            new it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<>(32);
        stateToIndex.defaultReturnValue(-1);
        final ArrayList<BlockState> palette = new ArrayList<>(32);
        final int[] indices = new int[4096];
        for (int y = 0; y < 16; y++) {
            final int yBase = y << 8;
            for (int z = 0; z < 16; z++) {
                final int yzBase = yBase | (z << 4);
                for (int x = 0; x < 16; x++) {
                    final BlockState state = chunkSection.getBlockState(x, y, z);
                    int palIdx = stateToIndex.getInt(state);
                    if (palIdx < 0) {
                        palIdx = palette.size();
                        palette.add(state);
                        stateToIndex.put(state, palIdx);
                    }
                    indices[yzBase | x] = palIdx;
                }
            }
        }
        final CompoundTag blockStatesTag = new CompoundTag();
        final ListTag paletteTag = new ListTag();
        for (int i = 0, len = palette.size(); i < len; i++) {
            paletteTag.add(BlockState.CODEC.encodeStart(NbtOps.INSTANCE, palette.get(i)).getOrThrow());
        }
        blockStatesTag.put("palette", paletteTag);
        if (palette.size() > 1) {
            final int bits = Math.max(4, net.minecraft.util.Mth.ceillog2(palette.size()));
            final net.minecraft.util.SimpleBitStorage storage = new net.minecraft.util.SimpleBitStorage(bits, 4096);
            for (int i = 0; i < 4096; i++) {
                storage.set(i, indices[i]);
            }
            blockStatesTag.putLongArray("data", storage.getRaw());
        }
        return blockStatesTag;
    }

    private static int[] extractSectionRegionVoxels(
        final LevelChunkSection section,
        final LcaRegionStorageProvider provider,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final int[] voxels = new int[4096];
        if (section.hasOnlyAir()) {
            final int airId = provider.delegate().registerBlockStateInRegion(regionX, regionZ, "minecraft:air");
            if (airId != 0) {
                java.util.Arrays.fill(voxels, airId);
            }
            return voxels;
        }
        final BlockState fastUniform = section.paper$getUniformStateFast();
        if (fastUniform != null) {
            final int uniformId = provider.delegate().registerBlockStateInRegion(
                regionX, regionZ, canonicalBlockStateString(fastUniform)
            );
            if (uniformId != 0) {
                java.util.Arrays.fill(voxels, uniformId);
            }
            return voxels;
        }
        final var cold = section.paper$getColdBackingDirect();
        if (cold instanceof GoldLeafOffHeapBlockSectionBacking offHeap && offHeap.dirtyCount() == 0) {
            final BlockState[] pal = offHeap.palette();
            final int[] palDictIds = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                palDictIds[p] = provider.delegate().registerBlockStateInRegion(
                    regionX, regionZ, canonicalBlockStateString(pal[p])
                );
            }
            final int[] fast = offHeap.extractCleanDictVoxels(palDictIds);
            if (fast != null) {
                return fast;
            }
        }
        if (cold instanceof GoldLeafDirectBlockSectionBacking directSec && directSec.dirtyCount() == 0) {
            final BlockState[] pal = directSec.palette();
            final int[] palDictIds = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                palDictIds[p] = provider.delegate().registerBlockStateInRegion(
                    regionX, regionZ, canonicalBlockStateString(pal[p])
                );
            }
            final int[] fast = directSec.extractCleanDictVoxels(palDictIds);
            if (fast != null) {
                return fast;
            }
        }
        if (cold instanceof GoldLeafFlatBlockSectionBacking flat && flat.dirtyCount() == 0) {
            final BlockState[] pal = flat.palette();
            final int[] palDictIds = new int[pal.length];
            for (int p = 0; p < pal.length; p++) {
                palDictIds[p] = provider.delegate().registerBlockStateInRegion(
                    regionX, regionZ, canonicalBlockStateString(pal[p])
                );
            }
            final int[] fast = flat.extractCleanDictVoxels(palDictIds);
            if (fast != null) {
                return fast;
            }
        }
        final IdentityHashMap<BlockState, Integer> localStateCache = new IdentityHashMap<>(32);
        for (int y = 0; y < 16; y++) {
            final int yBase = y << 8;
            for (int z = 0; z < 16; z++) {
                final int yzBase = yBase | (z << 4);
                for (int x = 0; x < 16; x++) {
                    final BlockState state = section.getBlockState(x, y, z);
                    Integer dictId = localStateCache.get(state);
                    if (dictId == null) {
                        dictId = provider.delegate().registerBlockStateInRegion(
                            regionX, regionZ, canonicalBlockStateString(state)
                        );
                        localStateCache.put(state, dictId);
                    }
                    voxels[yzBase | x] = dictId;
                }
            }
        }
        return voxels;
    }

    /**
     * Formats a {@link BlockState} into {@code anvil-api}'s canonical sorted-property dictionary key
     * (e.g., {@code minecraft:stone} or {@code minecraft:oak_stairs[facing=north,half=bottom]}).
     */
    public static String canonicalBlockStateString(final BlockState state) {
        final String cached = CANONICAL_BLOCK_STATE_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        final String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        final var properties = state.getProperties();
        if (properties.isEmpty()) {
            CANONICAL_BLOCK_STATE_CACHE.putIfAbsent(state, name);
            return name;
        }
        final TreeMap<String, String> sorted = new TreeMap<>();
        for (final Property<?> prop : properties) {
            sorted.put(prop.getName(), propertyValueName(prop, state.getValue(prop)));
        }
        final StringBuilder sb = new StringBuilder(name.length() + sorted.size() * 16);
        sb.append(name).append('[');
        boolean first = true;
        for (final Map.Entry<String, String> entry : sorted.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        sb.append(']');
        final String formatted = sb.toString();
        CANONICAL_BLOCK_STATE_CACHE.putIfAbsent(state, formatted);
        return formatted;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> String propertyValueName(final Property<T> prop, final Comparable<?> value) {
        return prop.getName((T) value);
    }

    private interface DirectSectionSource {
        int minSectionY();

        int sectionCount();

        int resolveUniformRuntimeStateId(int frameSectionIdx);

        @Nullable GoldLeafOffHeapBlockSectionBacking activateNonUniformSection(int frameSectionIdx, String worldId);
    }

    @Override
    public @Nullable ProtoChunk tryActivateDirectProtoChunk(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final ChunkPos chunkPos,
        final CompoundTag chunkData
    ) {
        if (level == null || containerFactory == null || chunkPos == null || chunkData == null) {
            return null;
        }
        final Object directAttachment = chunkData.paper$getDirectLoadAttachment();
        final ProtoChunk activated;
        if (directAttachment instanceof LcaRegionStorageProvider.DirectOffHeapLcaLoadPayload offHeapPayload) {
            final LcaRegionReader.DirectOffHeapChunkView view = offHeapPayload.view();
            final LcaDecodedChunkMeta meta = offHeapPayload.directMeta();
            if (view == null || meta == null || !this.supportsDataVersion(meta.dataVersion())) {
                return null;
            }
            if (offHeapPayload.chunkX() != chunkPos.x() || offHeapPayload.chunkZ() != chunkPos.z()) {
                return null;
            }
            activated = activateDirectOffHeapChunk(
                level, containerFactory, chunkPos, chunkData, offHeapPayload
            );
        } else if (directAttachment instanceof LcaRegionStorageProvider.DirectLcaLoadPayload framePayload) {
            final RawChunkFrameSnapshot frame = framePayload.frame();
            final LcaDecodedChunkMeta meta = framePayload.directMeta();
            if (frame == null || meta == null || !this.supportsDataVersion(meta.dataVersion())) {
                return null;
            }
            if (framePayload.chunkX() != chunkPos.x() || framePayload.chunkZ() != chunkPos.z()) {
                return null;
            }
            activated = activateDirectFrameSnapshotChunk(
                level, containerFactory, chunkPos, chunkData, framePayload
            );
        } else {
            return null;
        }
        if (activated != null) {
            chunkData.paper$setDirectLoadAttachment(null);
            DIRECT_PROTO_CHUNKS_ACTIVATED.incrementAndGet();
        }
        return activated;
    }

    /**
     * Straight-to-memory {@code .lca} chunk activation directly over a zero-copy
     * {@link LcaRegionReader.DirectOffHeapChunkView} ({@code goldleaf-ADR-030}): builds
     * {@link net.minecraft.world.level.chunk.LevelChunk} (or {@link ProtoChunk})
     * and Starlight {@link SWMRNibbleArray} layers directly with zero {@link SerializableChunkData},
     * zero {@link DataLayer} wrappers, zero dead {@code queueSectionData} calls, and zero duplicate
     * light-array clones.
     */
    private @Nullable ProtoChunk activateDirectOffHeapChunk(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final ChunkPos chunkPos,
        final CompoundTag residualTag,
        final LcaRegionStorageProvider.DirectOffHeapLcaLoadPayload payload
    ) {
        final LcaRegionReader.DirectOffHeapChunkView view = payload.view();
        final DirectSectionSource source = new DirectSectionSource() {
            @Override
            public int minSectionY() {
                return view.minSectionY();
            }

            @Override
            public int sectionCount() {
                return view.sectionCount();
            }

            @Override
            public int resolveUniformRuntimeStateId(final int frameSectionIdx) {
                return view.resolveUniformRuntimeStateId(frameSectionIdx);
            }

            @Override
            public @Nullable GoldLeafOffHeapBlockSectionBacking activateNonUniformSection(
                final int frameSectionIdx,
                final String worldId
            ) {
                final LcaBlockSection.OffHeapSectionSlice slice = view.trySliceOffHeapSection(frameSectionIdx);
                return slice != null
                    ? GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, worldId)
                    : null;
            }
        };
        return activateDirectChunkFromSource(
            level, containerFactory, chunkPos, residualTag, payload.directMeta(),
            payload.chunkX(), payload.chunkZ(), source
        );
    }

    /**
     * Straight-to-memory {@code .lca} chunk activation for {@link VramChunkTierCache} clean-frame
     * hits ({@code DirectLcaLoadPayload}): slices each non-uniform section directly from the clean
     * frame into an unpinned {@link GoldLeafActivePinnedArena.ActiveSlab} so VRAM recalls share the
     * exact same off-heap {@link GoldLeafOffHeapBlockSectionBacking} / {@link LcaNativeChunkDescriptor}
     * memory model as SSD reads with zero {@code heapStagingCopies} and zero {@code recalcBlockCounts()}
     * ({@code goldleaf-ADR-038}, {@code goldleaf-ADR-045}, {@code S-002}, {@code S-004}).
     */
    private @Nullable ProtoChunk activateDirectFrameSnapshotChunk(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final ChunkPos chunkPos,
        final CompoundTag residualTag,
        final LcaRegionStorageProvider.DirectLcaLoadPayload payload
    ) {
        final RawChunkFrameSnapshot frame = payload.frame();
        final byte[] frameBytes = frame.chunkFrame();
        if (frameBytes == null || frameBytes.length == 0) {
            return null;
        }
        final Function<String, Integer> runtimeLookup = canonicalToRuntimeStateLookup();
        final int[] palMap = frame.resolveEffectivePaletteToRuntimeIdMap(runtimeLookup);
        if (palMap == null || palMap.length == 0) {
            return null;
        }
        for (final int runtimeId : palMap) {
            if (runtimeId < 0) {
                return null;
            }
        }
        final int[] relStarts;
        try {
            relStarts = frame.computeSectionRelStarts();
        } catch (final RuntimeException ex) {
            return null;
        }
        final ByteBuffer frameBuf = ByteBuffer.wrap(frameBytes);
        final int residualRelStart = frame.residualRelStart();
        final int frameSectionCount = frame.sectionCount();
        final GoldLeafActivePinnedArena arena = GoldLeafActivePinnedArena.global();
        final DirectSectionSource source = new DirectSectionSource() {
            @Override
            public int minSectionY() {
                return frame.minSectionY();
            }

            @Override
            public int sectionCount() {
                return frameSectionCount;
            }

            @Override
            public int resolveUniformRuntimeStateId(final int frameSectionIdx) {
                final int entry16 = frame.sectionDirectoryEntry16(frameSectionIdx);
                if (entry16 == 0 || (entry16 & 0x8000) != 0) {
                    return frame.resolveInlineUniformRuntimeStateId(frameSectionIdx, runtimeLookup);
                }
                return -1;
            }

            @Override
            public @Nullable GoldLeafOffHeapBlockSectionBacking activateNonUniformSection(
                final int frameSectionIdx,
                final String worldId
            ) {
                final int relStart = relStarts[frameSectionIdx];
                if (relStart < 0 || relStart >= frameBytes.length) {
                    return null;
                }
                final int relEnd = findSectionRelEnd(
                    relStarts, frameSectionIdx, frameSectionCount, residualRelStart, frameBytes.length
                );
                if (relEnd <= relStart || relEnd > frameBytes.length) {
                    return null;
                }
                final LcaBlockSection.OffHeapSectionSlice slice =
                    LcaBlockSection.trySliceOffHeapFromBuffer(frameBuf, relStart, relEnd, palMap);
                if (slice == null) {
                    return null;
                }
                final GoldLeafOffHeapBlockSectionBacking offHeap =
                    GoldLeafOffHeapBlockSectionBacking.fromOffHeapSectionSliceToActiveSlab(slice, worldId, arena);
                return offHeap != null
                    ? offHeap
                    : GoldLeafOffHeapBlockSectionBacking.fromCompactHeapSectionSlice(slice, worldId);
            }
        };
        return activateDirectChunkFromSource(
            level, containerFactory, chunkPos, residualTag, payload.directMeta(),
            payload.chunkX(), payload.chunkZ(), source
        );
    }

    private static int findSectionRelEnd(
        final int[] relStarts,
        final int sectionIndex,
        final int sectionCount,
        final int residualRelStart,
        final int chunkLength
    ) {
        final int limit = Math.min(residualRelStart, chunkLength);
        for (int j = sectionIndex + 1; j < sectionCount; j++) {
            final int next = relStarts[j];
            if (next >= 0) {
                return Math.min(next, limit);
            }
        }
        return limit;
    }

    private @Nullable ProtoChunk activateDirectChunkFromSource(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final ChunkPos chunkPos,
        final CompoundTag residualTag,
        final LcaDecodedChunkMeta meta,
        final int chunkX,
        final int chunkZ,
        final DirectSectionSource source
    ) {
        final String worldId = level.dimension().identifier().toString();
        final List<GoldLeafOffHeapBlockSectionBacking> acquiredBackings = new ArrayList<>();
        final int[] acquiredSectionIndices = new int[level.getSectionsCount()];
        boolean committed = false;
        try {
            final long inhabitedTime = meta.inhabitedTimeTicks();
            final String statusName = meta.statusName();
            final ChunkStatus status = "minecraft:full".equals(statusName)
                ? ChunkStatus.FULL
                : (statusName != null && !statusName.isEmpty() ? ChunkStatus.byName(statusName) : ChunkStatus.EMPTY);
            final boolean hasResidual = meta.hasResidualNbt();
            final UpgradeData upgradeData = hasResidual && residualTag.contains("UpgradeData")
                ? residualTag.getCompound("UpgradeData").map(tag -> new UpgradeData(tag, level)).orElse(UpgradeData.EMPTY)
                : UpgradeData.EMPTY;
            final boolean lightCorrect = isDirectPayloadLightCorrect(status, meta, residualTag);
            final BlendingData.Packed blendingData = hasResidual && residualTag.contains("blending_data")
                ? residualTag.read("blending_data", BlendingData.Packed.CODEC).orElse(null)
                : null;
            final BelowZeroRetrogen belowZeroRetrogen = hasResidual && residualTag.contains("below_zero_retrogen")
                ? residualTag.read("below_zero_retrogen", BelowZeroRetrogen.CODEC).orElse(null)
                : null;

            final int sectionCount = level.getSectionsCount();
            final Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
            final net.minecraft.core.Holder<Biome> defaultBiome = containerFactory.defaultBiome();
            final List<String> biomeKeys = meta.biomeKeys();
            final LcaDecodedChunkMeta.DecodedSectionMeta[] decodedSections = meta.sections();
            final BlockState airFallback = Block.stateById(0);
            if (airFallback == null) {
                return null;
            }
            final int minSecY = level.getMinSectionY();
            final int maxSecY = level.getMaxSectionY();
            final boolean hasSkyLight = level.dimensionType().hasSkyLight();
            final int minLightSection = ca.spottedleaf.moonrise.common.util.WorldUtil.getMinLightSection(level);
            final int lightSectionCount = ca.spottedleaf.moonrise.common.util.WorldUtil.getTotalLightSections(level);
            final ChunkType chunkType = status.getChunkType();
            final GoldLeafConfig cfg = GoldLeafConfig.get();
            final boolean useSparseNativeChunk = chunkType == ChunkType.LEVELCHUNK
                && cfg != null
                && cfg.storage != null
                && cfg.storage.lcaActiveStrict
                && !(level.chunkPacketBlockController instanceof io.papermc.paper.antixray.ChunkPacketBlockControllerAntiXray);

            final LevelChunkSection[] sections = useSparseNativeChunk ? null : new LevelChunkSection[sectionCount];
            final SWMRNibbleArray[] blockNibbles = (useSparseNativeChunk && lightCorrect)
                ? null
                : ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine.getFilledEmptyLight(level);
            final SWMRNibbleArray[] skyNibbles = (useSparseNativeChunk && lightCorrect)
                ? null
                : ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine.getFilledEmptyLight(level);
            final LcaNativeChunkDescriptor.Builder sparseBuilder = useSparseNativeChunk
                ? LcaNativeChunkDescriptor.builder(sectionCount, lightSectionCount, defaultBiome)
                : null;
            if (sparseBuilder != null && lightCorrect) {
                sparseBuilder.enableCompactLight(hasSkyLight);
            }
            long attachedInChunk = 0L;

            for (final LcaDecodedChunkMeta.DecodedSectionMeta dsec : decodedSections) {
                final int y = dsec.sectionY();
                if (y >= minSecY && y <= maxSecY) {
                    final int frameSectionIdx = y - source.minSectionY();
                    if (frameSectionIdx < 0 || frameSectionIdx >= source.sectionCount()) {
                        return null;
                    }
                    final int secIdx = y - minSecY;
                    if (sparseBuilder != null) {
                        populateSparseBiomes(
                            sparseBuilder, secIdx, biomeRegistry, biomeKeys,
                            dsec.biomeGlobalDictIds(), dsec.biomePackedLongs(), defaultBiome
                        );
                        final int uniformId = source.resolveUniformRuntimeStateId(frameSectionIdx);
                        if (uniformId >= 0) {
                            final BlockState uniformState = Block.stateById(uniformId);
                            if (uniformState == null) {
                                return null;
                            }
                            sparseBuilder.setUniformSection(secIdx, uniformState);
                        } else {
                            final GoldLeafOffHeapBlockSectionBacking offHeapBacking =
                                source.activateNonUniformSection(frameSectionIdx, worldId);
                            if (offHeapBacking == null) {
                                return null;
                            }
                            final int acqIdx = acquiredBackings.size();
                            acquiredBackings.add(offHeapBacking);
                            if (acqIdx < acquiredSectionIndices.length) {
                                acquiredSectionIndices[acqIdx] = secIdx;
                            }
                            attachedInChunk++;
                            final GoldLeafOffHeapBlockSectionBacking.SectionBlockCounts preCounts =
                                offHeapBacking.computePrecomputedSectionBlockCounts();
                            if (preCounts != null) {
                                sparseBuilder.setColdSection(
                                    secIdx,
                                    offHeapBacking,
                                    preCounts.nonEmptyBlockCount(),
                                    preCounts.fluidCount(),
                                    preCounts.tickingBlockCount(),
                                    preCounts.tickingFluidCount(),
                                    preCounts.specialCollidingBlocks()
                                );
                            } else {
                                final short[] counted = new short[5];
                                offHeapBacking.count((final BlockState st, final int cnt) -> {
                                    if (st.isAir() || cnt <= 0) {
                                        return;
                                    }
                                    counted[0] += (short) cnt;
                                    if (st.isRandomlyTicking()) {
                                        counted[2] += (short) cnt;
                                    }
                                    if (ca.spottedleaf.moonrise.patches.collisions.CollisionUtil.isSpecialCollidingBlock(st)) {
                                        counted[4] += (short) cnt;
                                    }
                                    final net.minecraft.world.level.material.FluidState fl = st.getFluidState();
                                    if (!fl.isEmpty()) {
                                        counted[1] += (short) cnt;
                                        if (fl.isRandomlyTicking()) {
                                            counted[3] += (short) cnt;
                                        }
                                    }
                                });
                                sparseBuilder.setColdSection(
                                    secIdx, offHeapBacking, counted[0], counted[1], counted[2], counted[3], counted[4]
                                );
                            }
                        }
                    } else {
                        final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes = buildDirectBiomeContainer(
                            containerFactory, biomeRegistry, biomeKeys, dsec.biomeGlobalDictIds(), dsec.biomePackedLongs(), defaultBiome
                        );
                        final boolean isProtoChunk = chunkType != ChunkType.LEVELCHUNK;
                        final LevelChunkSection section;
                        final int uniformId = source.resolveUniformRuntimeStateId(frameSectionIdx);
                        if (uniformId >= 0) {
                            final BlockState uniformState = Block.stateById(uniformId);
                            if (uniformState == null) {
                                return null;
                            }
                            section = createDirectUniformSection(
                                containerFactory, level, chunkPos, y, biomes, uniformState, isProtoChunk
                            );
                        } else {
                            final GoldLeafOffHeapBlockSectionBacking offHeapBacking =
                                source.activateNonUniformSection(frameSectionIdx, worldId);
                            if (offHeapBacking == null) {
                                return null;
                            }
                            final int acqIdx = acquiredBackings.size();
                            acquiredBackings.add(offHeapBacking);
                            if (acqIdx < acquiredSectionIndices.length) {
                                acquiredSectionIndices[acqIdx] = secIdx;
                            }
                            attachedInChunk++;
                            final GoldLeafOffHeapBlockSectionBacking.SectionBlockCounts preCounts =
                                offHeapBacking.computePrecomputedSectionBlockCounts();
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, offHeapBacking, preCounts, isProtoChunk
                            );
                        }
                        sections[secIdx] = section;
                    }
                }

                if (lightCorrect) {
                    final int lightIdx = y - minLightSection;
                    if (sparseBuilder != null) {
                        if (lightIdx >= 0 && lightIdx < lightSectionCount) {
                            final int blockState = dsec.blockLightStarlightState();
                            if (blockState >= 0) {
                                sparseBuilder.setDirectLightSection(
                                    false, lightIdx, dsec.blockLightKind(), dsec.blockLightBytes(), blockState
                                );
                            }
                            final int skyState = dsec.skyLightStarlightState();
                            if (skyState >= 0 && hasSkyLight) {
                                sparseBuilder.setDirectLightSection(
                                    true, lightIdx, dsec.skyLightKind(), dsec.skyLightBytes(), skyState
                                );
                            }
                        }
                    } else if (lightIdx >= 0 && lightIdx < blockNibbles.length) {
                        final int blockState = dsec.blockLightStarlightState();
                        if (blockState >= 0) {
                            blockNibbles[lightIdx] = buildDirectNibbleArray(
                                dsec.blockLightKind(), dsec.blockLightBytes(), blockState
                            );
                        }
                        final int skyState = dsec.skyLightStarlightState();
                        if (skyState >= 0 && hasSkyLight) {
                            skyNibbles[lightIdx] = buildDirectNibbleArray(
                                dsec.skyLightKind(), dsec.skyLightBytes(), skyState
                            );
                        }
                    }
                }
            }

            final List<SavedTick<Block>> blockTicks;
            if (meta.blockTicks() != null) {
                blockTicks = decodeColumnarBlockTicks(meta.blockTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("block_ticks")) {
                blockTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("block_ticks", blockTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                blockTicks = List.of();
            }
            final List<SavedTick<Fluid>> fluidTicks;
            if (meta.fluidTicks() != null) {
                fluidTicks = decodeColumnarFluidTicks(meta.fluidTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("fluid_ticks")) {
                fluidTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("fluid_ticks", fluidTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                fluidTicks = List.of();
            }

            final List<CompoundTag> entities = hasResidual && residualTag.contains("entities")
                ? residualTag.getList("entities").stream().flatMap(ListTag::compoundStream).toList()
                : List.of();
            final List<CompoundTag> blockEntities = decodeDirectBlockEntities(meta, hasResidual, residualTag, chunkX, chunkZ);

            final LcaNativeChunkDescriptor sparseDescriptor = sparseBuilder != null ? sparseBuilder.build() : null;
            final ChunkAccess chunk;
            try {
                if (chunkType == ChunkType.LEVELCHUNK) {
                    final net.minecraft.world.ticks.LevelChunkTicks<Block> lcBlockTicks = blockTicks.isEmpty()
                        ? new net.minecraft.world.ticks.LevelChunkTicks<>()
                        : new net.minecraft.world.ticks.LevelChunkTicks<>(blockTicks);
                    final net.minecraft.world.ticks.LevelChunkTicks<Fluid> lcFluidTicks = fluidTicks.isEmpty()
                        ? new net.minecraft.world.ticks.LevelChunkTicks<>()
                        : new net.minecraft.world.ticks.LevelChunkTicks<>(fluidTicks);
                    if (sparseDescriptor != null) {
                        chunk = new net.minecraft.world.level.chunk.LevelChunk(
                            level.getLevel(),
                            chunkPos,
                            upgradeData,
                            lcBlockTicks,
                            lcFluidTicks,
                            inhabitedTime,
                            containerFactory,
                            sparseDescriptor,
                            SerializableChunkData.postLoadChunk(level, entities, blockEntities),
                            BlendingData.unpack(blendingData)
                        );
                    } else {
                        chunk = new net.minecraft.world.level.chunk.LevelChunk(
                            level.getLevel(),
                            chunkPos,
                            upgradeData,
                            lcBlockTicks,
                            lcFluidTicks,
                            inhabitedTime,
                            sections,
                            SerializableChunkData.postLoadChunk(level, entities, blockEntities),
                            BlendingData.unpack(blendingData)
                        );
                    }
                } else {
                    final net.minecraft.world.ticks.ProtoChunkTicks<Block> pcBlockTicks =
                        net.minecraft.world.ticks.ProtoChunkTicks.load(blockTicks);
                    final net.minecraft.world.ticks.ProtoChunkTicks<Fluid> pcFluidTicks =
                        net.minecraft.world.ticks.ProtoChunkTicks.load(fluidTicks);
                    final net.minecraft.world.level.chunk.ProtoChunk protoChunk = new net.minecraft.world.level.chunk.ProtoChunk(
                        chunkPos, upgradeData, sections, pcBlockTicks, pcFluidTicks, level, containerFactory, BlendingData.unpack(blendingData)
                    );
                    chunk = protoChunk;
                    chunk.setInhabitedTime(inhabitedTime);
                    if (belowZeroRetrogen != null) {
                        protoChunk.setBelowZeroRetrogen(belowZeroRetrogen);
                    }
                    protoChunk.setPersistedStatus(status);
                    if (status.isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
                        protoChunk.setLightEngine(level.getChunkSource().getLightEngine());
                    }
                }
            } catch (final RuntimeException ex) {
                if (sparseDescriptor != null) {
                    sparseDescriptor.releaseOffHeapResources();
                }
                throw ex;
            }

            if (!acquiredBackings.isEmpty()) {
                final GoldLeafChunkOffHeapLeaseGroup leaseGroup =
                    GoldLeafChunkOffHeapLeaseGroup.getOrCreateForChunk(chunk);
                if (leaseGroup != null) {
                    final int limit = Math.min(acquiredBackings.size(), acquiredSectionIndices.length);
                    for (int i = 0; i < limit; i++) {
                        acquiredBackings.get(i).adoptIntoChunkLeaseGroup(leaseGroup, acquiredSectionIndices[i]);
                    }
                }
            }

            if (hasResidual) {
                final net.minecraft.nbt.Tag pdcTag = residualTag.get("ChunkBukkitValues");
                if (pdcTag instanceof CompoundTag compoundTag) {
                    chunk.persistentDataContainer.putAll(compoundTag);
                }
            }

            chunk.setLightCorrect(lightCorrect);

            final java.util.EnumSet<Heightmap.Types> toPrime = java.util.EnumSet.copyOf(chunk.getPersistedStatus().heightmapsAfter());
            final int[] hmCodes = meta.heightmapCodes();
            final String[] customHmNames = meta.customHeightmapNames();
            final long[][] hmLongs = meta.heightmapLongs();
            boolean anyHeightmap = false;
            for (int i = 0; i < hmCodes.length; i++) {
                final int code = hmCodes[i];
                if (code >= 0 && code < STANDARD_LCA_HEIGHTMAP_TYPES.length) {
                    final Heightmap.Types type = STANDARD_LCA_HEIGHTMAP_TYPES[code];
                    chunk.setHeightmap(type, hmLongs[i]);
                    toPrime.remove(type);
                    anyHeightmap = true;
                } else if (customHmNames[i] != null) {
                    for (final Heightmap.Types type : Heightmap.Types.values()) {
                        if (type.getSerializationKey().equals(customHmNames[i])) {
                            chunk.setHeightmap(type, hmLongs[i]);
                            toPrime.remove(type);
                            anyHeightmap = true;
                            break;
                        }
                    }
                }
            }
            if (!anyHeightmap && hasResidual && residualTag.contains("Heightmaps")) {
                final CompoundTag residualHms = residualTag.getCompoundOrEmpty("Heightmaps");
                for (final Heightmap.Types type : Heightmap.Types.values()) {
                    residualHms.getLongArray(type.getSerializationKey()).ifPresent(arr -> {
                        chunk.setHeightmap(type, arr);
                        toPrime.remove(type);
                    });
                }
            }
            if (!toPrime.isEmpty()) {
                Heightmap.primeHeightmaps(chunk, toPrime);
            }

            final CompoundTag structureData = decodeDirectStructures(meta, hasResidual, residualTag, chunkX, chunkZ);
            if (!structureData.isEmpty()) {
                chunk.setAllStarts(SerializableChunkData.unpackStructureStart(
                    net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext.fromLevel(level),
                    structureData,
                    level.getSeed()
                ));
                chunk.setAllReferences(SerializableChunkData.unpackStructureReferences(
                    level.registryAccess(), chunkPos, structureData
                ));
            }

            boolean hasPostProcessing = false;
            if (meta.sparsePostProcessing() != null) {
                final short[][] sparsePp = meta.sparsePostProcessing();
                for (int sectionIndex = 0; sectionIndex < sparsePp.length; sectionIndex++) {
                    final short[] arr = sparsePp[sectionIndex];
                    if (arr != null && arr.length > 0) {
                        chunk.addPackedPostProcess(new ShortArrayList(arr), sectionIndex);
                        hasPostProcessing = true;
                    }
                }
            } else if (hasResidual && residualTag.contains("PostProcessing")) {
                final ListTag postProcessTags = residualTag.getListOrEmpty("PostProcessing");
                for (int sectionIndex = 0; sectionIndex < postProcessTags.size(); sectionIndex++) {
                    final ListTag offsetsTag = postProcessTags.getList(sectionIndex).orElse(null);
                    if (offsetsTag != null && !offsetsTag.isEmpty()) {
                        final ShortList packedOffsets = new ShortArrayList(offsetsTag.size());
                        for (int i = 0; i < offsetsTag.size(); i++) {
                            packedOffsets.add(offsetsTag.getShortOr(i, (short) 0));
                        }
                        chunk.addPackedPostProcess(packedOffsets, sectionIndex);
                        hasPostProcessing = true;
                    }
                }
            }

            final net.minecraft.world.level.chunk.ProtoChunk ret;
            if (chunkType == ChunkType.LEVELCHUNK) {
                ret = new net.minecraft.world.level.chunk.ImposterProtoChunk(
                    (net.minecraft.world.level.chunk.LevelChunk) chunk, false
                );
            } else {
                ret = (net.minecraft.world.level.chunk.ProtoChunk) chunk;
                for (final CompoundTag entity : entities) {
                    ret.addEntity(entity);
                }
                for (final CompoundTag blockEntity : blockEntities) {
                    ret.setBlockEntityNbt(blockEntity);
                }
            }
            if (blockNibbles != null) {
                ((ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk) ret).starlight$setBlockNibbles(blockNibbles);
            }
            if (skyNibbles != null) {
                ((ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk) ret).starlight$setSkyNibbles(skyNibbles);
            }
            if (chunkType == ChunkType.LEVELCHUNK
                && lightCorrect
                && toPrime.isEmpty()
                && upgradeData.isEmpty()
                && !hasPostProcessing
                && meta.dataVersion() == net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version()) {
                chunk.goldleaf$clearDeserializationUnsaved();
            }

            this.directChunksDeserialized.incrementAndGet();
            this.coldSectionsAttached.addAndGet(attachedInChunk);
            committed = true;
            return ret;
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "Direct off-heap .lca chunk activation failed for {} ({}, {}); falling back to SerializableChunkData",
                worldId, chunkX, chunkZ, ex
            );
            return null;
        } finally {
            if (!committed) {
                for (final GoldLeafOffHeapBlockSectionBacking backing : acquiredBackings) {
                    try {
                        backing.releaseSnapshotLease();
                    } catch (final RuntimeException cleanupEx) {
                        LOGGER.warn(
                            "Failed releasing partial direct .lca section lease for {} ({}, {})",
                            worldId, chunkX, chunkZ, cleanupEx
                        );
                    }
                }
            }
        }
    }

    private static SWMRNibbleArray buildDirectNibbleArray(
        final byte kind,
        final byte @Nullable [] bytes,
        final int state
    ) {
        if (kind == LcaDecodedChunkMeta.LIGHT_FULL_15) {
            return SWMRNibbleArray.createSharedFull(state);
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_ARRAY) {
            if (bytes == null || bytes.length != 2048) {
                throw new IllegalArgumentException(
                    "Invalid direct .lca light array length: " + (bytes == null ? -1 : bytes.length)
                );
            }
            return new SWMRNibbleArray(bytes, state);
        }
        return new SWMRNibbleArray(null, state);
    }

    /**
     * Direct zero-decode deserialization for loaded {@code .lca} chunks ({@code goldleaf-ADR-005}
     * Stage 4): bypasses {@code PalettedContainer.codecRW.parse(NbtOps.INSTANCE, ...)} and attaches
     * immutable {@link GoldLeafBlockSectionBacking} ({@link LcaSectionBacking}) shells directly onto
     * {@code ZeroBitStorage}-evicted {@link PalettedContainer}s while preserving biomes, Starlight
     * light states, Folia ticks, entities, block entities, structures, heightmaps, and PDC.
     */
    @Override
    public @Nullable SerializableChunkData tryDeserializeDirect(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final CompoundTag chunkData
    ) {
        if (level == null || containerFactory == null || chunkData == null) {
            return null;
        }
        final Object directAttachment = chunkData.paper$getDirectLoadAttachment();
        if (directAttachment instanceof DirectFreshLcaWritePayload freshPayload) {
            // In-flight chunk reload before Moonrise's I/O thread flushes the direct fresh-write
            // envelope: clone section data under the release latch so deferred post-flush cold-backing
            // cleanup can never strip paper$coldBacking out from under the reloaded chunk (S-001/S-002).
            final SerializableChunkData cloned = freshPayload.tryCloneSourceDataForReload();
            if (cloned != null) {
                return cloned;
            }
            // The async I/O flush already committed to .lca and released sourceData; load the committed frame.
            final int cx = chunkData.getIntOr("xPos", 0);
            final int cz = chunkData.getIntOr("zPos", 0);
            final String worldId = level.dimension().identifier().toString();
            return deserializeFromDirectCoWSentinel(
                level,
                containerFactory,
                createDirectCoWCommittedSentinel(worldId, cx, cz, freshPayload.statusName())
            );
        }
        if (directAttachment instanceof LcaRegionStorageProvider.DirectOffHeapLcaLoadPayload offHeapPayload) {
            chunkData.paper$setDirectLoadAttachment(null);
            final SerializableChunkData directResult = deserializeFromDirectOffHeapPayload(
                level, containerFactory, chunkData, offHeapPayload
            );
            if (directResult != null) {
                return directResult;
            }
            return fallbackFullNbtDeserialize(
                level, containerFactory, offHeapPayload.storage(), offHeapPayload.chunkX(), offHeapPayload.chunkZ()
            );
        }
        if (directAttachment instanceof LcaRegionStorageProvider.DirectLcaLoadPayload payload) {
            chunkData.paper$setDirectLoadAttachment(null);
            final SerializableChunkData directResult = deserializeFromDirectPayload(
                level, containerFactory, chunkData, payload
            );
            if (directResult != null) {
                return directResult;
            }
            return fallbackFullNbtDeserialize(level, containerFactory, payload);
        }
        if (chunkData.getBooleanOr(LcaRegionFileStorage.DIRECT_COW_COMMITTED_TAG, false)) {
            return deserializeFromDirectCoWSentinel(level, containerFactory, chunkData);
        }
        if (!GoldLeafConfig.get().storage.lcaNativeSectionBacking) {
            return null;
        }
        final int chunkX = chunkData.getIntOr("xPos", 0);
        final int chunkZ = chunkData.getIntOr("zPos", 0);
        final String worldId = level.dimension().identifier().toString();
        final LcaChunkResidencyCache cache = this.residencyManager.getCacheIfPresent(worldId);
        if (cache == null) {
            return null;
        }
        final long chunkKey = CoordinateUtils.getChunkKey(chunkX, chunkZ);
        final LcaChunkResidencyCache.FrozenReadSnapshot snapshot = cache.getReadSnapshot(chunkKey);
        if (snapshot == null) {
            return null;
        }
        final RawChunkFrameSnapshot frame = snapshot.baseFrame();
        final int[] dictToRuntime = frame.dictIdToRuntimeId();
        if (dictToRuntime == null || dictToRuntime.length == 0) {
            return null;
        }
        for (final int runtimeId : dictToRuntime) {
            if (runtimeId < 0) {
                return null;
            }
        }
        try {
            final ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
            final long lastUpdateTime = chunkData.getLongOr("LastUpdate", 0L);
            final long inhabitedTime = chunkData.getLongOr("InhabitedTime", 0L);
            final ChunkStatus status = chunkData.read("Status", ChunkStatus.CODEC).orElse(ChunkStatus.EMPTY);
            final UpgradeData upgradeData = chunkData.getCompound("UpgradeData")
                .map(tag -> new UpgradeData(tag, level))
                .orElse(UpgradeData.EMPTY);
            final boolean lightCorrect = status.isOrAfter(ChunkStatus.LIGHT)
                && chunkData.get("isLightOn") != null
                && chunkData.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1) == SaveUtil.STARLIGHT_LIGHT_VERSION;
            final BlendingData.Packed blendingData = chunkData.read("blending_data", BlendingData.Packed.CODEC).orElse(null);
            final BelowZeroRetrogen belowZeroRetrogen = chunkData.read("below_zero_retrogen", BelowZeroRetrogen.CODEC).orElse(null);
            final Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
            chunkData.getCompound("Heightmaps").ifPresent(heightmapsTag -> {
                for (final Heightmap.Types type : Heightmap.Types.values()) {
                    heightmapsTag.getLongArray(type.getSerializationKey()).ifPresent(longs -> heightmaps.put(type, longs));
                }
            });
            final List<SavedTick<Block>> blockTicks = SavedTick.filterTickListForChunk(
                chunkData.read("block_ticks", blockTicksCodec()).orElse(List.of()),
                chunkPos
            );
            final List<SavedTick<Fluid>> fluidTicks = SavedTick.filterTickListForChunk(
                chunkData.read("fluid_ticks", fluidTicksCodec()).orElse(List.of()),
                chunkPos
            );
            final ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(blockTicks, fluidTicks);
            final ListTag postProcessTags = chunkData.getListOrEmpty("PostProcessing");
            final ShortList[] postProcessingSections = new ShortList[postProcessTags.size()];
            for (int sectionIndex = 0; sectionIndex < postProcessTags.size(); sectionIndex++) {
                final ListTag offsetsTag = postProcessTags.getList(sectionIndex).orElse(null);
                if (offsetsTag != null && !offsetsTag.isEmpty()) {
                    final ShortList packedOffsets = new ShortArrayList(offsetsTag.size());
                    for (int i = 0; i < offsetsTag.size(); i++) {
                        packedOffsets.add(offsetsTag.getShortOr(i, (short) 0));
                    }
                    postProcessingSections[sectionIndex] = packedOffsets;
                }
            }
            final List<CompoundTag> entities = chunkData.getList("entities").stream().flatMap(ListTag::compoundStream).toList();
            final List<CompoundTag> blockEntities = chunkData.getList("block_entities").stream().flatMap(ListTag::compoundStream).toList();
            final CompoundTag structureData = chunkData.getCompoundOrEmpty("structures");
            final ListTag sectionTags = chunkData.getListOrEmpty("sections");
            final List<SerializableChunkData.SectionData> sectionData = new ArrayList<>(sectionTags.size());
            final Codec<PalettedContainer<net.minecraft.core.Holder<Biome>>> biomesCodec = containerFactory.biomeContainerRWCodec();
            final Function<String, Integer> runtimeLookup = canonicalToRuntimeStateLookup();
            long attachedInChunk = 0L;
            int[] frameRelStarts = null;
            int[] framePalMap = null;

            for (int i = 0; i < sectionTags.size(); i++) {
                final Optional<CompoundTag> maybeSectionTag = sectionTags.getCompound(i);
                if (maybeSectionTag.isEmpty()) {
                    continue;
                }
                final CompoundTag sectionTag = maybeSectionTag.get();
                final int y = sectionTag.getByteOr("Y", (byte) 0);
                final LevelChunkSection section;
                if (y >= level.getMinSectionY() && y <= level.getMaxSectionY()) {
                    final int frameSectionIdx = y - frame.minSectionY();
                    if (frameSectionIdx < 0 || frameSectionIdx >= frame.sectionCount()) {
                        return null;
                    }
                    final int entry16 = frame.sectionDirectoryEntry16(frameSectionIdx);
                    final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes = sectionTag.getCompound("biomes")
                        .map(container -> biomesCodec.parse(NbtOps.INSTANCE, container)
                            .getOrThrow(SerializableChunkData.ChunkReadException::new))
                        .orElseGet(containerFactory::createForBiomes);
                    final boolean isProtoChunk = status.getChunkType() != ChunkType.LEVELCHUNK;
                    if (entry16 == 0 || (entry16 & 0x8000) != 0) {
                        final int uniformId = frame.resolveInlineUniformRuntimeStateId(frameSectionIdx, runtimeLookup);
                        if (uniformId < 0) {
                            return null;
                        }
                        final BlockState uniformState = Block.stateById(uniformId);
                        if (uniformState == null) {
                            return null;
                        }
                        section = createDirectUniformSection(
                            containerFactory, level, chunkPos, y, biomes, uniformState, isProtoChunk
                        );
                    } else {
                        final BlockState airFallback = Block.stateById(0);
                        if (airFallback == null) {
                            return null;
                        }
                        if (frameRelStarts == null) {
                            frameRelStarts = frame.computeSectionRelStarts();
                            framePalMap = frame.resolveEffectivePaletteToRuntimeIdMap(runtimeLookup);
                        }
                        final LcaBlockSection lcaSec =
                            frame.tryExtractBlockSection(frameSectionIdx, frameRelStarts, framePalMap);
                        final GoldLeafDirectBlockSectionBacking directLcaBacking =
                            lcaSec != null ? GoldLeafDirectBlockSectionBacking.fromExtracted(lcaSec, worldId) : null;
                        if (directLcaBacking != null) {
                            attachedInChunk++;
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, directLcaBacking, null, isProtoChunk
                            );
                        } else {
                            final byte[] sectionFrame = frame.sliceBlockOnlySectionFrameWithRuntimePalette(frameSectionIdx, runtimeLookup);
                            if (sectionFrame == null || sectionFrame.length == 0) {
                                return null;
                            }
                            final LcaSectionBacking lcaBacking = LcaSectionBacking.fromColdSectionFrameWithBaseAndIndex(
                                sectionFrame,
                                0,
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && !s.isAir();
                                },
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && s.isRandomlyTicking();
                                },
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && s.getFluidState().isRandomlyTicking();
                                }
                            );
                            final GoldLeafBlockSectionBacking coldBacking = new GoldLeafBlockSectionBacking(lcaBacking, worldId);
                            attachedInChunk++;
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, coldBacking, null, isProtoChunk
                            );
                        }
                    }
                } else {
                    section = null;
                }

                final DataLayer blockLight = sectionTag.getByteArray("BlockLight").map(DataLayer::new).orElse(null);
                final DataLayer skyLight = sectionTag.getByteArray("SkyLight").map(DataLayer::new).orElse(null);
                final SerializableChunkData.SectionData sd = new SerializableChunkData.SectionData(y, section, blockLight, skyLight);
                if (sectionTag.contains(SaveUtil.BLOCKLIGHT_STATE_TAG)) {
                    ((StarlightSectionData) (Object) sd).starlight$setBlockLightState(
                        sectionTag.getIntOr(SaveUtil.BLOCKLIGHT_STATE_TAG, 0)
                    );
                }
                if (sectionTag.contains(SaveUtil.SKYLIGHT_STATE_TAG)) {
                    ((StarlightSectionData) (Object) sd).starlight$setSkyLightState(
                        sectionTag.getIntOr(SaveUtil.SKYLIGHT_STATE_TAG, 0)
                    );
                }
                sectionData.add(sd);
            }

            if (!isRetainRawChunkFrameRequired()) {
                this.residencyManager.releaseBaseFrameIfClean(worldId, chunkX, chunkZ);
            }
            this.directChunksDeserialized.incrementAndGet();
            this.coldSectionsAttached.addAndGet(attachedInChunk);
            return new SerializableChunkData(
                containerFactory,
                chunkPos,
                level.getMinSectionY(),
                lastUpdateTime,
                inhabitedTime,
                status,
                blendingData,
                belowZeroRetrogen,
                upgradeData,
                heightmaps,
                packedTicks,
                postProcessingSections,
                lightCorrect,
                sectionData,
                entities,
                blockEntities,
                structureData,
                chunkData.get("ChunkBukkitValues")
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "Direct .lca cold-section deserialization failed for {} ({}, {}); falling back to standard NBT parse",
                worldId, chunkX, chunkZ, ex
            );
            return null;
        }
    }

    static boolean isDirectPayloadLightCorrect(
        final ChunkStatus status,
        final LcaDecodedChunkMeta meta,
        final @Nullable CompoundTag residualTag
    ) {
        // Starlight writes isLightOn=0 alongside starlight.light_version=10; LCA stores isLightOn=0
        // in residual NBT while bpFlags bit 3 only marks isLightOn=1. Match SerializableChunkData#parse
        // by checking tag presence in either meta.hasIsLightOn() or residualTag.
        final boolean hasIsLightOn = meta.hasIsLightOn()
            || (meta.hasResidualNbt() && residualTag != null && residualTag.get("isLightOn") != null);
        return status.isOrAfter(ChunkStatus.LIGHT)
            && hasIsLightOn
            && meta.hasStarlightVersion()
            && meta.starlightLightVersion() == SaveUtil.STARLIGHT_LIGHT_VERSION;
    }

    private @Nullable SerializableChunkData deserializeFromDirectCoWSentinel(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final CompoundTag sentinel
    ) {
        final int chunkX = sentinel.getIntOr("xPos", 0);
        final int chunkZ = sentinel.getIntOr("zPos", 0);
        final String levelWorldId = level.dimension().identifier().toString();
        final String worldId = sentinel.getStringOr(DIRECT_COW_WORLD_TAG, levelWorldId);
        LcaRegionStorageProvider provider = this.residencyManager.getStorageProvider(worldId);
        if (provider == null && !worldId.equals(levelWorldId)) {
            provider = this.residencyManager.getStorageProvider(levelWorldId);
        }
        if (provider == null) {
            LOGGER.warn(
                "Direct CoW sentinel read for {} ({}, {}) could not resolve LcaRegionStorageProvider",
                worldId, chunkX, chunkZ
            );
            return null;
        }
        try {
            final LcaRegionReader.RawChunkFrameWithDirectMeta paired =
                provider.delegate().readRawChunkFrameWithDirectMeta(chunkX, chunkZ, canonicalToRuntimeStateLookup());
            if (paired != null && paired.frame() != null && paired.directMeta() != null) {
                final LcaDecodedChunkMeta meta = paired.directMeta();
                final CompoundTag residualTag;
                if (meta.hasResidualNbt()) {
                    try (DataInputStream residualIn = new DataInputStream(new ByteArrayInputStream(meta.residualNbtBytes()))) {
                        final CompoundTag parsed = FastNBTParser.nbtIoRead(residualIn);
                        residualTag = parsed != null ? parsed : new CompoundTag();
                    }
                } else {
                    residualTag = new CompoundTag();
                }
                residualTag.putInt("DataVersion", meta.dataVersion());
                residualTag.putInt("xPos", chunkX);
                residualTag.putInt("zPos", chunkZ);
                if (meta.statusName() != null && !meta.statusName().isEmpty()) {
                    residualTag.putString("Status", meta.statusName());
                }
                final LcaRegionStorageProvider.DirectLcaLoadPayload payload =
                    new LcaRegionStorageProvider.DirectLcaLoadPayload(
                        paired.frame(), meta, provider.delegate(), chunkX, chunkZ
                    );
                final SerializableChunkData directResult = deserializeFromDirectPayload(
                    level, containerFactory, residualTag, payload
                );
                if (directResult != null) {
                    return directResult;
                }
                return fallbackFullNbtDeserialize(level, containerFactory, payload);
            }
            final CompoundTag fullTag = provider.read(chunkX, chunkZ);
            if (fullTag == null) {
                return null;
            }
            return SerializableChunkData.parse(level, containerFactory, fullTag);
        } catch (final IOException ex) {
            LOGGER.warn(
                "Direct CoW sentinel read failed for {} ({}, {})",
                worldId, chunkX, chunkZ, ex
            );
            return null;
        }
    }

    private @Nullable SerializableChunkData deserializeFromDirectPayload(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final CompoundTag residualTag,
        final LcaRegionStorageProvider.DirectLcaLoadPayload payload
    ) {
        final RawChunkFrameSnapshot frame = payload.frame();
        final LcaDecodedChunkMeta meta = payload.directMeta();
        final int[] dictToRuntime = frame.dictIdToRuntimeId();
        if (dictToRuntime == null || dictToRuntime.length == 0) {
            return null;
        }
        for (final int runtimeId : dictToRuntime) {
            if (runtimeId < 0) {
                return null;
            }
        }
        final int chunkX = payload.chunkX();
        final int chunkZ = payload.chunkZ();
        final String worldId = level.dimension().identifier().toString();
        try {
            final ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
            final long lastUpdateTime = meta.lastUpdateTick();
            final long inhabitedTime = meta.inhabitedTimeTicks();
            final String statusName = meta.statusName();
            final ChunkStatus status = "minecraft:full".equals(statusName)
                ? ChunkStatus.FULL
                : (statusName != null && !statusName.isEmpty() ? ChunkStatus.byName(statusName) : ChunkStatus.EMPTY);
            final boolean hasResidual = meta.hasResidualNbt();
            final UpgradeData upgradeData = hasResidual
                ? residualTag.getCompound("UpgradeData").map(tag -> new UpgradeData(tag, level)).orElse(UpgradeData.EMPTY)
                : UpgradeData.EMPTY;
            final boolean lightCorrect = isDirectPayloadLightCorrect(status, meta, residualTag);
            final BlendingData.Packed blendingData = hasResidual && residualTag.contains("blending_data")
                ? residualTag.read("blending_data", BlendingData.Packed.CODEC).orElse(null)
                : null;
            final BelowZeroRetrogen belowZeroRetrogen = hasResidual && residualTag.contains("below_zero_retrogen")
                ? residualTag.read("below_zero_retrogen", BelowZeroRetrogen.CODEC).orElse(null)
                : null;

            final Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
            final int[] hmCodes = meta.heightmapCodes();
            final String[] customHmNames = meta.customHeightmapNames();
            final long[][] hmLongs = meta.heightmapLongs();
            for (int i = 0; i < hmCodes.length; i++) {
                final int code = hmCodes[i];
                if (code >= 0 && code < STANDARD_LCA_HEIGHTMAP_TYPES.length) {
                    heightmaps.put(STANDARD_LCA_HEIGHTMAP_TYPES[code], hmLongs[i]);
                } else if (customHmNames[i] != null) {
                    for (final Heightmap.Types type : Heightmap.Types.values()) {
                        if (type.getSerializationKey().equals(customHmNames[i])) {
                            heightmaps.put(type, hmLongs[i]);
                            break;
                        }
                    }
                }
            }
            if (heightmaps.isEmpty() && hasResidual && residualTag.contains("Heightmaps")) {
                final CompoundTag residualHms = residualTag.getCompoundOrEmpty("Heightmaps");
                for (final Heightmap.Types type : Heightmap.Types.values()) {
                    residualHms.getLongArray(type.getSerializationKey()).ifPresent(arr -> heightmaps.put(type, arr));
                }
            }

            final List<SavedTick<Block>> blockTicks;
            if (meta.blockTicks() != null) {
                blockTicks = decodeColumnarBlockTicks(meta.blockTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("block_ticks")) {
                blockTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("block_ticks", blockTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                blockTicks = List.of();
            }
            final List<SavedTick<Fluid>> fluidTicks;
            if (meta.fluidTicks() != null) {
                fluidTicks = decodeColumnarFluidTicks(meta.fluidTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("fluid_ticks")) {
                fluidTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("fluid_ticks", fluidTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                fluidTicks = List.of();
            }
            final ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(blockTicks, fluidTicks);

            final ShortList[] postProcessingSections;
            if (meta.sparsePostProcessing() != null) {
                final short[][] sparsePp = meta.sparsePostProcessing();
                postProcessingSections = new ShortList[sparsePp.length];
                for (int sectionIndex = 0; sectionIndex < sparsePp.length; sectionIndex++) {
                    final short[] arr = sparsePp[sectionIndex];
                    if (arr != null && arr.length > 0) {
                        postProcessingSections[sectionIndex] = new ShortArrayList(arr);
                    }
                }
            } else if (hasResidual && residualTag.contains("PostProcessing")) {
                final ListTag postProcessTags = residualTag.getListOrEmpty("PostProcessing");
                postProcessingSections = new ShortList[postProcessTags.size()];
                for (int sectionIndex = 0; sectionIndex < postProcessTags.size(); sectionIndex++) {
                    final ListTag offsetsTag = postProcessTags.getList(sectionIndex).orElse(null);
                    if (offsetsTag != null && !offsetsTag.isEmpty()) {
                        final ShortList packedOffsets = new ShortArrayList(offsetsTag.size());
                        for (int i = 0; i < offsetsTag.size(); i++) {
                            packedOffsets.add(offsetsTag.getShortOr(i, (short) 0));
                        }
                        postProcessingSections[sectionIndex] = packedOffsets;
                    }
                }
            } else if ((meta.bpFlags() & 32) != 0) {
                postProcessingSections = new ShortList[meta.postProcessingCount()];
            } else {
                postProcessingSections = new ShortList[0];
            }

            final List<CompoundTag> entities = hasResidual && residualTag.contains("entities")
                ? residualTag.getList("entities").stream().flatMap(ListTag::compoundStream).toList()
                : List.of();
            final List<CompoundTag> blockEntities = decodeDirectBlockEntities(meta, hasResidual, residualTag, chunkX, chunkZ);
            final CompoundTag structureData = decodeDirectStructures(meta, hasResidual, residualTag, chunkX, chunkZ);

            final Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
            final net.minecraft.core.Holder<Biome> defaultBiome = containerFactory.defaultBiome();
            final List<String> biomeKeys = meta.biomeKeys();
            final LcaDecodedChunkMeta.DecodedSectionMeta[] decodedSections = meta.sections();
            final List<SerializableChunkData.SectionData> sectionData = new ArrayList<>(decodedSections.length);
            final Function<String, Integer> runtimeLookup = canonicalToRuntimeStateLookup();
            final BlockState airFallback = Block.stateById(0);
            if (airFallback == null) {
                return null;
            }
            final int minSecY = level.getMinSectionY();
            final int maxSecY = level.getMaxSectionY();
            long attachedInChunk = 0L;
            int[] frameRelStarts = null;
            int[] framePalMap = null;

            for (final LcaDecodedChunkMeta.DecodedSectionMeta dsec : decodedSections) {
                final int y = dsec.sectionY();
                final LevelChunkSection section;
                if (y >= minSecY && y <= maxSecY) {
                    final int frameSectionIdx = y - frame.minSectionY();
                    if (frameSectionIdx < 0 || frameSectionIdx >= frame.sectionCount()) {
                        return null;
                    }
                    final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes = buildDirectBiomeContainer(
                        containerFactory, biomeRegistry, biomeKeys, dsec.biomeGlobalDictIds(), dsec.biomePackedLongs(), defaultBiome
                    );
                    final boolean isProtoChunk = status.getChunkType() != ChunkType.LEVELCHUNK;
                    final int entry16 = frame.sectionDirectoryEntry16(frameSectionIdx);
                    if (entry16 == 0 || (entry16 & 0x8000) != 0) {
                        final int uniformId = frame.resolveInlineUniformRuntimeStateId(frameSectionIdx, runtimeLookup);
                        if (uniformId < 0) {
                            return null;
                        }
                        final BlockState uniformState = Block.stateById(uniformId);
                        if (uniformState == null) {
                            return null;
                        }
                        section = createDirectUniformSection(
                            containerFactory, level, chunkPos, y, biomes, uniformState, isProtoChunk
                        );
                    } else {
                        if (frameRelStarts == null) {
                            frameRelStarts = frame.computeSectionRelStarts();
                            framePalMap = frame.resolveEffectivePaletteToRuntimeIdMap(runtimeLookup);
                        }
                        final LcaBlockSection lcaSec =
                            frame.tryExtractBlockSection(frameSectionIdx, frameRelStarts, framePalMap);
                        final GoldLeafDirectBlockSectionBacking directLcaBacking =
                            lcaSec != null ? GoldLeafDirectBlockSectionBacking.fromExtracted(lcaSec, worldId) : null;
                        if (directLcaBacking != null) {
                            attachedInChunk++;
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, directLcaBacking, null, isProtoChunk
                            );
                        } else {
                            final byte[] sectionFrame = frame.sliceBlockOnlySectionFrameWithRuntimePalette(frameSectionIdx, runtimeLookup);
                            if (sectionFrame == null || sectionFrame.length == 0) {
                                return null;
                            }
                            final LcaSectionBacking lcaBacking = LcaSectionBacking.fromColdSectionFrameWithBaseAndIndex(
                                sectionFrame,
                                0,
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && !s.isAir();
                                },
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && s.isRandomlyTicking();
                                },
                                id -> {
                                    final BlockState s = Block.stateById(id);
                                    return s != null && s.getFluidState().isRandomlyTicking();
                                }
                            );
                            final GoldLeafBlockSectionBacking coldBacking = new GoldLeafBlockSectionBacking(lcaBacking, worldId);
                            attachedInChunk++;
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, coldBacking, null, isProtoChunk
                            );
                        }
                    }
                } else {
                    section = null;
                }

                final DataLayer blockLight = decodeDirectDataLayer(dsec.blockLightKind(), dsec.blockLightBytes());
                final DataLayer skyLight = decodeDirectDataLayer(dsec.skyLightKind(), dsec.skyLightBytes());
                final SerializableChunkData.SectionData sd = new SerializableChunkData.SectionData(y, section, blockLight, skyLight);
                if (dsec.blockLightStarlightState() >= 0) {
                    ((StarlightSectionData) (Object) sd).starlight$setBlockLightState(dsec.blockLightStarlightState());
                }
                if (dsec.skyLightStarlightState() >= 0) {
                    ((StarlightSectionData) (Object) sd).starlight$setSkyLightState(dsec.skyLightStarlightState());
                }
                sectionData.add(sd);
            }

            this.directChunksDeserialized.incrementAndGet();
            this.coldSectionsAttached.addAndGet(attachedInChunk);
            return new SerializableChunkData(
                containerFactory,
                chunkPos,
                minSecY,
                lastUpdateTime,
                inhabitedTime,
                status,
                blendingData,
                belowZeroRetrogen,
                upgradeData,
                heightmaps,
                packedTicks,
                postProcessingSections,
                lightCorrect,
                sectionData,
                entities,
                blockEntities,
                structureData,
                hasResidual ? residualTag.get("ChunkBukkitValues") : null
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "Zero-NBT direct .lca deserialization failed for {} ({}, {}); falling back to full NBT read",
                worldId, chunkX, chunkZ, ex
            );
            return null;
        }
    }

    /**
     * Straight-to-memory {@code .lca} deserialization over a zero-copy
     * {@link LcaRegionReader.DirectOffHeapChunkView} ({@code goldleaf-ADR-030},
     * {@code anvil-api-ADR-007}): activates non-uniform `.lca` (Delta-Roaring and FlatBitPack)
     * sections directly into {@link GoldLeafOffHeapBlockSectionBacking} over the off-heap
     * region buffer with zero chunk copy, zero section copy, and zero duplicate directory scan.
     */
    private @Nullable SerializableChunkData deserializeFromDirectOffHeapPayload(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final CompoundTag residualTag,
        final LcaRegionStorageProvider.DirectOffHeapLcaLoadPayload payload
    ) {
        final LcaRegionReader.DirectOffHeapChunkView view = payload.view();
        final LcaDecodedChunkMeta meta = payload.directMeta();
        if (view == null || meta == null) {
            return null;
        }
        final int chunkX = payload.chunkX();
        final int chunkZ = payload.chunkZ();
        final String worldId = level.dimension().identifier().toString();
        try {
            final ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
            final long lastUpdateTime = meta.lastUpdateTick();
            final long inhabitedTime = meta.inhabitedTimeTicks();
            final String statusName = meta.statusName();
            final ChunkStatus status = "minecraft:full".equals(statusName)
                ? ChunkStatus.FULL
                : (statusName != null && !statusName.isEmpty() ? ChunkStatus.byName(statusName) : ChunkStatus.EMPTY);
            final boolean hasResidual = meta.hasResidualNbt();
            final UpgradeData upgradeData = hasResidual
                ? residualTag.getCompound("UpgradeData").map(tag -> new UpgradeData(tag, level)).orElse(UpgradeData.EMPTY)
                : UpgradeData.EMPTY;
            final boolean lightCorrect = isDirectPayloadLightCorrect(status, meta, residualTag);
            final BlendingData.Packed blendingData = hasResidual && residualTag.contains("blending_data")
                ? residualTag.read("blending_data", BlendingData.Packed.CODEC).orElse(null)
                : null;
            final BelowZeroRetrogen belowZeroRetrogen = hasResidual && residualTag.contains("below_zero_retrogen")
                ? residualTag.read("below_zero_retrogen", BelowZeroRetrogen.CODEC).orElse(null)
                : null;

            final Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
            final int[] hmCodes = meta.heightmapCodes();
            final String[] customHmNames = meta.customHeightmapNames();
            final long[][] hmLongs = meta.heightmapLongs();
            for (int i = 0; i < hmCodes.length; i++) {
                final int code = hmCodes[i];
                if (code >= 0 && code < STANDARD_LCA_HEIGHTMAP_TYPES.length) {
                    heightmaps.put(STANDARD_LCA_HEIGHTMAP_TYPES[code], hmLongs[i]);
                } else if (customHmNames[i] != null) {
                    for (final Heightmap.Types type : Heightmap.Types.values()) {
                        if (type.getSerializationKey().equals(customHmNames[i])) {
                            heightmaps.put(type, hmLongs[i]);
                            break;
                        }
                    }
                }
            }
            if (heightmaps.isEmpty() && hasResidual && residualTag.contains("Heightmaps")) {
                final CompoundTag residualHms = residualTag.getCompoundOrEmpty("Heightmaps");
                for (final Heightmap.Types type : Heightmap.Types.values()) {
                    residualHms.getLongArray(type.getSerializationKey()).ifPresent(arr -> heightmaps.put(type, arr));
                }
            }

            final List<SavedTick<Block>> blockTicks;
            if (meta.blockTicks() != null) {
                blockTicks = decodeColumnarBlockTicks(meta.blockTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("block_ticks")) {
                blockTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("block_ticks", blockTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                blockTicks = List.of();
            }
            final List<SavedTick<Fluid>> fluidTicks;
            if (meta.fluidTicks() != null) {
                fluidTicks = decodeColumnarFluidTicks(meta.fluidTicks(), chunkPos);
            } else if (hasResidual && residualTag.contains("fluid_ticks")) {
                fluidTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("fluid_ticks", fluidTicksCodec()).orElse(List.of()), chunkPos
                );
            } else {
                fluidTicks = List.of();
            }
            final ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(blockTicks, fluidTicks);

            final ShortList[] postProcessingSections;
            if (meta.sparsePostProcessing() != null) {
                final short[][] sparsePp = meta.sparsePostProcessing();
                postProcessingSections = new ShortList[sparsePp.length];
                for (int sectionIndex = 0; sectionIndex < sparsePp.length; sectionIndex++) {
                    final short[] arr = sparsePp[sectionIndex];
                    if (arr != null && arr.length > 0) {
                        postProcessingSections[sectionIndex] = new ShortArrayList(arr);
                    }
                }
            } else if (hasResidual && residualTag.contains("PostProcessing")) {
                final ListTag postProcessTags = residualTag.getListOrEmpty("PostProcessing");
                postProcessingSections = new ShortList[postProcessTags.size()];
                for (int sectionIndex = 0; sectionIndex < postProcessTags.size(); sectionIndex++) {
                    final ListTag offsetsTag = postProcessTags.getList(sectionIndex).orElse(null);
                    if (offsetsTag != null && !offsetsTag.isEmpty()) {
                        final ShortList packedOffsets = new ShortArrayList(offsetsTag.size());
                        for (int i = 0; i < offsetsTag.size(); i++) {
                            packedOffsets.add(offsetsTag.getShortOr(i, (short) 0));
                        }
                        postProcessingSections[sectionIndex] = packedOffsets;
                    }
                }
            } else if ((meta.bpFlags() & 32) != 0) {
                postProcessingSections = new ShortList[meta.postProcessingCount()];
            } else {
                postProcessingSections = new ShortList[0];
            }

            final List<CompoundTag> entities = hasResidual && residualTag.contains("entities")
                ? residualTag.getList("entities").stream().flatMap(ListTag::compoundStream).toList()
                : List.of();
            final List<CompoundTag> blockEntities = decodeDirectBlockEntities(meta, hasResidual, residualTag, chunkX, chunkZ);
            final CompoundTag structureData = decodeDirectStructures(meta, hasResidual, residualTag, chunkX, chunkZ);

            final Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
            final net.minecraft.core.Holder<Biome> defaultBiome = containerFactory.defaultBiome();
            final List<String> biomeKeys = meta.biomeKeys();
            final LcaDecodedChunkMeta.DecodedSectionMeta[] decodedSections = meta.sections();
            final List<SerializableChunkData.SectionData> sectionData = new ArrayList<>(decodedSections.length);
            final BlockState airFallback = Block.stateById(0);
            if (airFallback == null) {
                return null;
            }
            final int minSecY = level.getMinSectionY();
            final int maxSecY = level.getMaxSectionY();
            long attachedInChunk = 0L;

            for (final LcaDecodedChunkMeta.DecodedSectionMeta dsec : decodedSections) {
                final int y = dsec.sectionY();
                final LevelChunkSection section;
                if (y >= minSecY && y <= maxSecY) {
                    final int frameSectionIdx = y - view.minSectionY();
                    if (frameSectionIdx < 0 || frameSectionIdx >= view.sectionCount()) {
                        return null;
                    }
                    final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes = buildDirectBiomeContainer(
                        containerFactory, biomeRegistry, biomeKeys, dsec.biomeGlobalDictIds(), dsec.biomePackedLongs(), defaultBiome
                    );
                    final boolean isProtoChunk = status.getChunkType() != ChunkType.LEVELCHUNK;
                    final int uniformId = view.resolveUniformRuntimeStateId(frameSectionIdx);
                    if (uniformId >= 0) {
                        final BlockState uniformState = Block.stateById(uniformId);
                        if (uniformState == null) {
                            return null;
                        }
                        section = createDirectUniformSection(
                            containerFactory, level, chunkPos, y, biomes, uniformState, isProtoChunk
                        );
                    } else {
                        final LcaBlockSection.OffHeapSectionSlice slice =
                            view.trySliceOffHeapSection(frameSectionIdx);
                        final GoldLeafOffHeapBlockSectionBacking offHeapBacking =
                            slice != null ? GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, worldId) : null;
                        if (offHeapBacking != null) {
                            attachedInChunk++;
                            final GoldLeafOffHeapBlockSectionBacking.SectionBlockCounts preCounts =
                                offHeapBacking.computePrecomputedSectionBlockCounts();
                            section = createDirectColdBackedSection(
                                containerFactory, level, chunkPos, y, biomes, offHeapBacking, preCounts, isProtoChunk
                            );
                        } else {
                            return deserializeFromDirectPayload(
                                level,
                                containerFactory,
                                residualTag,
                                new LcaRegionStorageProvider.DirectLcaLoadPayload(
                                    view.materializeSnapshot(), meta, payload.storage(), chunkX, chunkZ
                                )
                            );
                        }
                    }
                } else {
                    section = null;
                }

                final DataLayer blockLight = decodeDirectDataLayer(dsec.blockLightKind(), dsec.blockLightBytes());
                final DataLayer skyLight = decodeDirectDataLayer(dsec.skyLightKind(), dsec.skyLightBytes());
                final SerializableChunkData.SectionData sd = new SerializableChunkData.SectionData(y, section, blockLight, skyLight);
                if (dsec.blockLightStarlightState() >= 0) {
                    ((StarlightSectionData) (Object) sd).starlight$setBlockLightState(dsec.blockLightStarlightState());
                }
                if (dsec.skyLightStarlightState() >= 0) {
                    ((StarlightSectionData) (Object) sd).starlight$setSkyLightState(dsec.skyLightStarlightState());
                }
                sectionData.add(sd);
            }

            this.directChunksDeserialized.incrementAndGet();
            this.coldSectionsAttached.addAndGet(attachedInChunk);
            return new SerializableChunkData(
                containerFactory,
                chunkPos,
                minSecY,
                lastUpdateTime,
                inhabitedTime,
                status,
                blendingData,
                belowZeroRetrogen,
                upgradeData,
                heightmaps,
                packedTicks,
                postProcessingSections,
                lightCorrect,
                sectionData,
                entities,
                blockEntities,
                structureData,
                hasResidual ? residualTag.get("ChunkBukkitValues") : null
            );
        } catch (final RuntimeException ex) {
            LOGGER.warn(
                "Direct off-heap .lca deserialization failed for {} ({}, {}); falling back to full NBT read",
                worldId, chunkX, chunkZ, ex
            );
            return null;
        }
    }

    private static List<SavedTick<Block>> decodeColumnarBlockTicks(
        final LcaDecodedChunkMeta.ColumnarTicks columnar,
        final ChunkPos chunkPos
    ) {
        final int count = columnar.size();
        if (count == 0) {
            return List.of();
        }
        final String[] uniqueIds = columnar.uniqueIds();
        final Block[] resolved = new Block[uniqueIds.length];
        for (int i = 0; i < uniqueIds.length; i++) {
            final Identifier id = Identifier.tryParse(uniqueIds[i]);
            if (id != null) {
                resolved[i] = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
            }
        }
        final int[] idOrds = columnar.idOrds();
        final int[] xs = columnar.xs();
        final int[] ys = columnar.ys();
        final int[] zs = columnar.zs();
        final int[] ts = columnar.ts();
        final int[] ps = columnar.ps();
        final int targetX = chunkPos.x();
        final int targetZ = chunkPos.z();
        final List<SavedTick<Block>> out = new ArrayList<>(count);
        for (int k = 0; k < count; k++) {
            final Block block = resolved[idOrds[k]];
            if (block != null && (xs[k] >> 4) == targetX && (zs[k] >> 4) == targetZ) {
                out.add(new SavedTick<>(block, new BlockPos(xs[k], ys[k], zs[k]), ts[k], TickPriority.byValue(ps[k])));
            }
        }
        return out;
    }

    private static List<SavedTick<Fluid>> decodeColumnarFluidTicks(
        final LcaDecodedChunkMeta.ColumnarTicks columnar,
        final ChunkPos chunkPos
    ) {
        final int count = columnar.size();
        if (count == 0) {
            return List.of();
        }
        final String[] uniqueIds = columnar.uniqueIds();
        final Fluid[] resolved = new Fluid[uniqueIds.length];
        for (int i = 0; i < uniqueIds.length; i++) {
            final Identifier id = Identifier.tryParse(uniqueIds[i]);
            if (id != null) {
                resolved[i] = BuiltInRegistries.FLUID.getOptional(id).orElse(null);
            }
        }
        final int[] idOrds = columnar.idOrds();
        final int[] xs = columnar.xs();
        final int[] ys = columnar.ys();
        final int[] zs = columnar.zs();
        final int[] ts = columnar.ts();
        final int[] ps = columnar.ps();
        final int targetX = chunkPos.x();
        final int targetZ = chunkPos.z();
        final List<SavedTick<Fluid>> out = new ArrayList<>(count);
        for (int k = 0; k < count; k++) {
            final Fluid fluid = resolved[idOrds[k]];
            if (fluid != null && (xs[k] >> 4) == targetX && (zs[k] >> 4) == targetZ) {
                out.add(new SavedTick<>(fluid, new BlockPos(xs[k], ys[k], zs[k]), ts[k], TickPriority.byValue(ps[k])));
            }
        }
        return out;
    }

    private SerializableChunkData fallbackFullNbtDeserialize(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final LcaRegionStorageProvider.DirectLcaLoadPayload payload
    ) {
        return fallbackFullNbtDeserialize(level, containerFactory, payload.storage(), payload.chunkX(), payload.chunkZ());
    }

    // Defensive fail-closed guard if SerializableChunkData.parse returns null on corrupt NBT.
    @SuppressWarnings("java:S2583")
    private SerializableChunkData fallbackFullNbtDeserialize(
        final ServerLevel level,
        final PalettedContainerFactory containerFactory,
        final @Nullable LcaRegionFileStorage storage,
        final int chunkX,
        final int chunkZ
    ) {
        if (storage == null) {
            throw new IllegalStateException(
                "Direct .lca load aborted with null storage fallback for (" + chunkX + ", " + chunkZ + ")"
            );
        }
        try (DataInputStream in = storage.getChunkDataInputStream(chunkX, chunkZ)) {
            if (in == null) {
                throw new IllegalStateException(
                    "Full NBT fallback stream missing for (" + chunkX + ", " + chunkZ + ")"
                );
            }
            final CompoundTag fullTag = FastNBTParser.nbtIoRead(in);
            if (fullTag == null) {
                throw new IllegalStateException(
                    "Full NBT fallback decoded null tag for (" + chunkX + ", " + chunkZ + ")"
                );
            }
            final SerializableChunkData parsed = SerializableChunkData.parse(level, containerFactory, fullTag);
            if (parsed == null) {
                throw new IllegalStateException(
                    "Full NBT fallback returned null SerializableChunkData for (" + chunkX + ", " + chunkZ + ")"
                );
            }
            return parsed;
        } catch (final Exception ex) {
            LOGGER.warn(
                "Full NBT fallback failed for ({}, {}) after direct .lca load abort",
                chunkX, chunkZ, ex
            );
            throw new IllegalStateException(
                "Full NBT fallback failed for (" + chunkX + ", " + chunkZ + ")", ex
            );
        }
    }

    private static @Nullable DataLayer decodeDirectDataLayer(final byte kind, final byte @Nullable [] bytes) {
        if (kind == LcaDecodedChunkMeta.LIGHT_FULL_15) {
            return SWMRNibbleArray.createSharedFullDataLayer();
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_ARRAY) {
            if (bytes == null || bytes.length != 2048) {
                throw new IllegalArgumentException("Invalid direct .lca light array length: " + (bytes == null ? -1 : bytes.length));
            }
            return new DataLayer(bytes);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static void populateSparseBiomes(
        final LcaNativeChunkDescriptor.Builder builder,
        final int sectionIdx,
        final Registry<Biome> biomeRegistry,
        final List<String> biomeKeys,
        final int @Nullable [] biomeGlobalDictIds,
        final long @Nullable [] biomePackedLongs,
        final net.minecraft.core.Holder<Biome> defaultBiome
    ) {
        if (biomeGlobalDictIds == null || biomeGlobalDictIds.length == 0) {
            builder.setUniformBiome(sectionIdx, defaultBiome);
            return;
        }
        if (biomeGlobalDictIds.length == 1 || biomePackedLongs == null) {
            builder.setUniformBiome(sectionIdx, resolveBiomeHolder(biomeRegistry, biomeKeys, biomeGlobalDictIds[0], defaultBiome));
            return;
        }
        final int palLen = biomeGlobalDictIds.length;
        final net.minecraft.core.Holder<Biome>[] palette = new net.minecraft.core.Holder[palLen];
        for (int i = 0; i < palLen; i++) {
            palette[i] = resolveBiomeHolder(biomeRegistry, biomeKeys, biomeGlobalDictIds[i], defaultBiome);
        }
        final int bits = Math.max(1, net.minecraft.util.Mth.ceillog2(palLen));
        final int valuesPerLong = 64 / bits;
        final long mask = (1L << bits) - 1L;
        final byte[] indices64 = new byte[64];
        for (int i = 0; i < 64; i++) {
            final int longIdx = i / valuesPerLong;
            final int bitOff = (i - longIdx * valuesPerLong) * bits;
            final int ord = longIdx < biomePackedLongs.length
                ? (int) ((biomePackedLongs[longIdx] >>> bitOff) & mask)
                : 0;
            indices64[i] = (byte) (ord < palLen ? ord : 0);
        }
        builder.setMixedBiomes(sectionIdx, palette, indices64);
    }

    static PalettedContainer<net.minecraft.core.Holder<Biome>> buildDirectBiomeContainer(
        final PalettedContainerFactory containerFactory,
        final Registry<Biome> biomeRegistry,
        final List<String> biomeKeys,
        final int @Nullable [] biomeGlobalDictIds,
        final long @Nullable [] biomePackedLongs,
        final net.minecraft.core.Holder<Biome> defaultBiome
    ) {
        final PalettedContainer<net.minecraft.core.Holder<Biome>> container = containerFactory.createForBiomes();
        if (biomeGlobalDictIds == null || biomeGlobalDictIds.length == 0) {
            return container;
        }
        if (biomeGlobalDictIds.length == 1 || biomePackedLongs == null) {
            final net.minecraft.core.Holder<Biome> single = resolveBiomeHolder(biomeRegistry, biomeKeys, biomeGlobalDictIds[0], defaultBiome);
            container.paper$installUniform(single);
            return container;
        }
        final List<net.minecraft.core.Holder<Biome>> palette = new ArrayList<>(biomeGlobalDictIds.length);
        for (final int dictId : biomeGlobalDictIds) {
            palette.add(resolveBiomeHolder(biomeRegistry, biomeKeys, dictId, defaultBiome));
        }
        container.paper$installPackedBiomes(palette, biomePackedLongs);
        return container;
    }

    private static net.minecraft.core.Holder<Biome> resolveBiomeHolder(
        final Registry<Biome> biomeRegistry,
        final List<String> biomeKeys,
        final int globalBiomeId,
        final net.minecraft.core.Holder<Biome> defaultBiome
    ) {
        if (globalBiomeId < 0 || globalBiomeId >= biomeKeys.size()) {
            return defaultBiome;
        }
        final String key = biomeKeys.get(globalBiomeId);
        if (key == null || key.isEmpty()) {
            return defaultBiome;
        }
        BiomeHolderCache cache = biomeHolderCache;
        if (cache == null || cache.registryRef.get() != biomeRegistry) {
            cache = new BiomeHolderCache(biomeRegistry);
            biomeHolderCache = cache;
        }
        final net.minecraft.core.Holder<Biome> cached = cache.map.get(key);
        if (cached != null) {
            return cached;
        }
        final Identifier id = Identifier.tryParse(key);
        if (id == null) {
            return defaultBiome;
        }
        final Optional<net.minecraft.core.Holder.Reference<Biome>> found = biomeRegistry.get(ResourceKey.create(Registries.BIOME, id));
        final net.minecraft.core.Holder<Biome> resolved = found.isPresent() ? found.get() : defaultBiome;
        cache.map.putIfAbsent(key, resolved);
        return resolved;
    }

    /**
     * Returns a lookup function mapping canonical {@code anvil-api} block-state keys to live
     * {@link Block#getId(BlockState)} runtime IDs (or {@code -1} if unknown or registry unbooted).
     */
    public static Function<String, Integer> canonicalToRuntimeStateLookup() {
        return LcaDirectSectionSerializer::lookupRuntimeStateId;
    }

    public static int lookupRuntimeStateId(final String canonicalState) {
        if (canonicalState == null || canonicalState.isEmpty()) {
            return -1;
        }
        final Integer cached = LAZY_CANONICAL_TO_RUNTIME_CACHE.get(canonicalState);
        if (cached != null) {
            return cached;
        }
        if (Block.BLOCK_STATE_REGISTRY.size() <= 0) {
            return -1;
        }
        final int resolved = resolveBlockStateKeyOnDemand(canonicalState);
        if (resolved >= 0) {
            LAZY_CANONICAL_TO_RUNTIME_CACHE.putIfAbsent(canonicalState, resolved);
        }
        return resolved;
    }

    /**
     * Resolves a canonical, unsorted-property, partial-property, or bare block-state key on demand
     * against {@link BuiltInRegistries#BLOCK} without materializing a static 36,000-entry string map.
     */
    private static int resolveBlockStateKeyOnDemand(final String stateKey) {
        final int open = stateKey.indexOf('[');
        final String blockName;
        if (open < 0) {
            blockName = stateKey;
        } else {
            if (open == 0 || stateKey.charAt(stateKey.length() - 1) != ']') {
                return -1;
            }
            blockName = stateKey.substring(0, open);
        }
        final net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(blockName);
        if (id == null) {
            return -1;
        }
        final Optional<Block> maybeBlock = BuiltInRegistries.BLOCK.getOptional(id);
        if (maybeBlock.isEmpty()) {
            return -1;
        }
        final Block block = maybeBlock.get();
        BlockState state = block.defaultBlockState();
        if (open > 0) {
            final String propsStr = stateKey.substring(open + 1, stateKey.length() - 1);
            if (!propsStr.isEmpty()) {
                final var definition = block.getStateDefinition();
                for (final String part : propsStr.split(",")) {
                    final int eq = part.indexOf('=');
                    if (eq <= 0 || eq >= part.length() - 1) {
                        return -1;
                    }
                    final Property<?> prop = definition.getProperty(part.substring(0, eq));
                    if (prop == null) {
                        return -1;
                    }
                    final BlockState updated = applyPropertyValue(state, prop, part.substring(eq + 1));
                    if (updated == null) {
                        return -1;
                    }
                    state = updated;
                }
            }
        }
        return Block.getId(state);
    }

    private static <T extends Comparable<T>> @Nullable BlockState applyPropertyValue(
        final BlockState state,
        final Property<T> prop,
        final String rawValue
    ) {
        final Optional<T> parsed = prop.getValue(rawValue);
        return parsed.map(val -> state.setValue(prop, val)).orElse(null);
    }

    /**
     * Normalizes a block-state key whose NBT {@code Properties} may appear in unsorted order
     * (e.g., from {@code LcaStreamingNbtEncoder}) into sorted canonical property order matching
     * {@link #canonicalBlockStateString(BlockState)}.
     */
    static String normalizeCanonicalBlockStateKey(final String stateKey) {
        final int open = stateKey.indexOf('[');
        if (open < 0 || stateKey.charAt(stateKey.length() - 1) != ']') {
            return stateKey;
        }
        final int comma = stateKey.indexOf(',', open + 1);
        if (comma < 0) {
            return stateKey;
        }
        final String propsStr = stateKey.substring(open + 1, stateKey.length() - 1);
        final String[] parts = propsStr.split(",");
        boolean alreadySorted = true;
        for (int i = 1; i < parts.length; i++) {
            if (parts[i - 1].compareTo(parts[i]) > 0) {
                alreadySorted = false;
                break;
            }
        }
        if (alreadySorted) {
            return stateKey;
        }
        java.util.Arrays.sort(parts);
        final StringBuilder sb = new StringBuilder(stateKey.length());
        sb.append(stateKey, 0, open + 1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(parts[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static Codec<List<SavedTick<Block>>> blockTicksCodec() {
        Codec<List<SavedTick<Block>>> codec = blockTicksCodec;
        if (codec == null) {
            codec = SavedTick.codec(BuiltInRegistries.BLOCK.byNameCodec()).listOf();
            blockTicksCodec = codec;
        }
        return codec;
    }

    private static Codec<List<SavedTick<Fluid>>> fluidTicksCodec() {
        Codec<List<SavedTick<Fluid>>> codec = fluidTicksCodec;
        if (codec == null) {
            codec = SavedTick.codec(BuiltInRegistries.FLUID.byNameCodec()).listOf();
            fluidTicksCodec = codec;
        }
        return codec;
    }

    public LcaResidencyManager residencyManager() {
        return this.residencyManager;
    }

    public long directChunksSerialized() {
        return this.directChunksSerialized.get();
    }

    public long directChunksDeserialized() {
        return this.directChunksDeserialized.get();
    }

    public long coldSectionsAttached() {
        return this.coldSectionsAttached.get();
    }

    public long uniformAirSectionsSkipped() {
        return this.uniformAirSectionsSkipped.get();
    }

    private static final LcaDecodedChunkMeta.DirectNbtBuilder<CompoundTag, ListTag> MOJANG_NBT_BUILDER =
        new LcaDecodedChunkMeta.DirectNbtBuilder<>() {
            @Override
            public CompoundTag newCompound() {
                return new CompoundTag();
            }

            @Override
            public ListTag newList(final byte elementType, final int expectedSize) {
                return new ListTag();
            }

            @Override
            public void putByte(final CompoundTag compound, final String key, final byte value) {
                compound.putByte(key, value);
            }

            @Override
            public void putShort(final CompoundTag compound, final String key, final short value) {
                compound.putShort(key, value);
            }

            @Override
            public void putInt(final CompoundTag compound, final String key, final int value) {
                compound.putInt(key, value);
            }

            @Override
            public void putLong(final CompoundTag compound, final String key, final long value) {
                compound.putLong(key, value);
            }

            @Override
            public void putFloat(final CompoundTag compound, final String key, final float value) {
                compound.putFloat(key, value);
            }

            @Override
            public void putDouble(final CompoundTag compound, final String key, final double value) {
                compound.putDouble(key, value);
            }

            @Override
            public void putByteArray(final CompoundTag compound, final String key, final byte[] value) {
                compound.putByteArray(key, value);
            }

            @Override
            public void putString(final CompoundTag compound, final String key, final String value) {
                compound.putString(key, value);
            }

            @Override
            public void putIntArray(final CompoundTag compound, final String key, final int[] value) {
                compound.putIntArray(key, value);
            }

            @Override
            public void putLongArray(final CompoundTag compound, final String key, final long[] value) {
                compound.putLongArray(key, value);
            }

            @Override
            public void putCompound(final CompoundTag compound, final String key, final CompoundTag value) {
                compound.put(key, value);
            }

            @Override
            public void putList(final CompoundTag compound, final String key, final ListTag value) {
                compound.put(key, value);
            }

            @Override
            public void addByte(final ListTag list, final byte value) {
                list.add(ByteTag.valueOf(value));
            }

            @Override
            public void addShort(final ListTag list, final short value) {
                list.add(ShortTag.valueOf(value));
            }

            @Override
            public void addInt(final ListTag list, final int value) {
                list.add(IntTag.valueOf(value));
            }

            @Override
            public void addLong(final ListTag list, final long value) {
                list.add(LongTag.valueOf(value));
            }

            @Override
            public void addFloat(final ListTag list, final float value) {
                list.add(FloatTag.valueOf(value));
            }

            @Override
            public void addDouble(final ListTag list, final double value) {
                list.add(DoubleTag.valueOf(value));
            }

            @Override
            public void addByteArray(final ListTag list, final byte[] value) {
                list.add(new ByteArrayTag(value));
            }

            @Override
            public void addString(final ListTag list, final String value) {
                list.add(StringTag.valueOf(value));
            }

            @Override
            public void addIntArray(final ListTag list, final int[] value) {
                list.add(new IntArrayTag(value));
            }

            @Override
            public void addLongArray(final ListTag list, final long[] value) {
                list.add(new LongArrayTag(value));
            }

            @Override
            public void addCompound(final ListTag list, final CompoundTag value) {
                list.add(value);
            }

            @Override
            public void addList(final ListTag list, final ListTag value) {
                list.add(value);
            }
        };

    private static CompoundTag decodeDirectStructures(
        final LcaDecodedChunkMeta meta,
        final boolean hasResidual,
        final CompoundTag residualTag,
        final int chunkX,
        final int chunkZ
    ) {
        if (meta.hasDictStructures()) {
            try {
                return meta.decodeDictStructures(MOJANG_NBT_BUILDER);
            } catch (final IOException ex) {
                throw new java.io.UncheckedIOException(
                    "Direct v3 dict structures decode failed at (" + chunkX + "," + chunkZ + ")", ex
                );
            }
        }
        if (hasResidual && residualTag.contains("structures")) {
            return residualTag.getCompoundOrEmpty("structures");
        }
        return new CompoundTag();
    }

    private static List<CompoundTag> decodeDirectBlockEntities(
        final LcaDecodedChunkMeta meta,
        final boolean hasResidual,
        final CompoundTag residualTag,
        final int chunkX,
        final int chunkZ
    ) {
        if (meta.hasColumnarBlockEntities()) {
            final ListTag list;
            try {
                list = meta.decodeColumnarBlockEntities(MOJANG_NBT_BUILDER);
            } catch (final IOException ex) {
                throw new java.io.UncheckedIOException(
                    "Direct v3 columnar block_entities decode failed at (" + chunkX + "," + chunkZ + ")", ex
                );
            }
            final List<CompoundTag> out = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                list.getCompound(i).ifPresent(out::add);
            }
            return out;
        }
        if (hasResidual && residualTag.contains("block_entities")) {
            return residualTag.getList("block_entities").stream().flatMap(ListTag::compoundStream).toList();
        }
        return List.of();
    }

    private static String @Nullable [] canonicalPaletteStringsFromRuntimeIds(final int[] runtimeIds) {
        final String[] out = new String[runtimeIds.length];
        for (int i = 0; i < runtimeIds.length; i++) {
            final BlockState st = Block.BLOCK_STATE_REGISTRY.byId(runtimeIds[i]);
            if (st == null) {
                return null;
            }
            out[i] = canonicalBlockStateString(st);
        }
        return out;
    }

    private static LevelChunkSection createDirectUniformSection(
        final PalettedContainerFactory containerFactory,
        final ServerLevel level,
        final ChunkPos chunkPos,
        final int sectionY,
        final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes,
        final BlockState uniformState,
        final boolean isProtoChunk
    ) {
        final short nonEmpty;
        final short fluidCount;
        final short tickingCount;
        final short tickingFluidCount;
        final short specialCount;
        final byte lightHint;
        ca.spottedleaf.moonrise.common.list.ShortList tickingBlocks = null;
        if (uniformState.isAir()) {
            nonEmpty = 0;
            fluidCount = 0;
            tickingCount = 0;
            tickingFluidCount = 0;
            specialCount = 0;
            lightHint = LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
        } else {
            nonEmpty = (short) 4096;
            final net.minecraft.world.level.material.FluidState fl = uniformState.getFluidState();
            fluidCount = fl.isEmpty() ? 0 : (short) 4096;
            tickingFluidCount = (!fl.isEmpty() && fl.isRandomlyTicking()) ? (short) 4096 : 0;
            specialCount = ca.spottedleaf.moonrise.patches.collisions.CollisionUtil.isSpecialCollidingBlock(uniformState)
                ? (short) 4096 : 0;
            if (uniformState.isRandomlyTicking()) {
                tickingCount = (short) 4096;
                tickingBlocks = new ca.spottedleaf.moonrise.common.list.ShortList();
                tickingBlocks.setMinCapacity(4096);
                for (int i = 0; i < 4096; i++) {
                    tickingBlocks.add((short) i);
                }
            } else {
                tickingCount = 0;
            }
            if (uniformState.getLightEmission() != 0
                || uniformState.useShapeForLightOcclusion()
                || ((ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState) uniformState)
                    .starlight$isConditionallyFullOpaque()) {
                lightHint = LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
            } else {
                final int damp = uniformState.getLightDampening();
                if (damp == 15) {
                    lightHint = LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING;
                } else if (damp == 0) {
                    lightHint = LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING;
                } else {
                    lightHint = LevelChunkSection.LIGHT_OPACITY_HINT_MIXED;
                }
            }
        }
        final LevelChunkSection sec = LevelChunkSection.paper$createDirectBackedLazy(
            containerFactory,
            level,
            chunkPos,
            sectionY,
            biomes,
            null,
            uniformState,
            nonEmpty,
            fluidCount,
            tickingCount,
            tickingFluidCount,
            specialCount,
            lightHint,
            tickingBlocks,
            0
        );
        sec.paper$setUnpublishedProto(isProtoChunk);
        return sec;
    }

    private static LevelChunkSection createDirectColdBackedSection(
        final PalettedContainerFactory containerFactory,
        final ServerLevel level,
        final ChunkPos chunkPos,
        final int sectionY,
        final PalettedContainer<net.minecraft.core.Holder<Biome>> biomes,
        final ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi<BlockState> backing,
        final GoldLeafOffHeapBlockSectionBacking.@Nullable SectionBlockCounts preCounts,
        final boolean isProtoChunk
    ) {
        final short nonEmpty;
        final short fluidCount;
        final short tickingCount;
        final short tickingFluidCount;
        final short specialCount;
        if (preCounts != null) {
            nonEmpty = preCounts.nonEmptyBlockCount();
            fluidCount = preCounts.fluidCount();
            tickingCount = preCounts.tickingBlockCount();
            tickingFluidCount = preCounts.tickingFluidCount();
            specialCount = preCounts.specialCollidingBlocks();
        } else {
            final short[] counted = new short[5];
            backing.count((final BlockState st, final int cnt) -> {
                if (st.isAir() || cnt <= 0) {
                    return;
                }
                counted[0] += (short) cnt;
                if (st.isRandomlyTicking()) {
                    counted[2] += (short) cnt;
                }
                if (ca.spottedleaf.moonrise.patches.collisions.CollisionUtil.isSpecialCollidingBlock(st)) {
                    counted[4] += (short) cnt;
                }
                final net.minecraft.world.level.material.FluidState fl = st.getFluidState();
                if (!fl.isEmpty()) {
                    counted[1] += (short) cnt;
                    if (fl.isRandomlyTicking()) {
                        counted[3] += (short) cnt;
                    }
                }
            });
            nonEmpty = counted[0];
            fluidCount = counted[1];
            tickingCount = counted[2];
            tickingFluidCount = counted[3];
            specialCount = counted[4];
        }
        ca.spottedleaf.moonrise.common.list.ShortList tickingBlocks = null;
        if (tickingCount > 0) {
            final ca.spottedleaf.moonrise.common.list.ShortList list = new ca.spottedleaf.moonrise.common.list.ShortList();
            list.setMinCapacity(Math.min(tickingCount * 3 / 2 + 1, 4096));
            backing.forEachMatchingCoordinate(
                BlockState::isRandomlyTicking,
                (final int pos12) -> list.add((short) pos12)
            );
            tickingBlocks = list;
        }
        final LevelChunkSection sec = LevelChunkSection.paper$createDirectBackedLazy(
            containerFactory,
            level,
            chunkPos,
            sectionY,
            biomes,
            backing,
            null,
            nonEmpty,
            fluidCount,
            tickingCount,
            tickingFluidCount,
            specialCount,
            backing.lightOpacityHint(),
            tickingBlocks,
            0
        );
        sec.paper$setUnpublishedProto(isProtoChunk);
        return sec;
    }

    public static LcaDecodedChunkMeta.DirectNbtBuilder<CompoundTag, ListTag> mojangNbtBuilder() {
        return MOJANG_NBT_BUILDER;
    }

    public long zeroNbtCoWSplices() {
        return this.zeroNbtCoWSplices.get();
    }
}
