package dev.leafcraft.goldleaf.lod;

import ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import dev.leafcraft.goldleaf.storage.GoldLeafDirectBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-hydration {@code .lca} / VRAM / live-chunk encoder for GoldLeaf's {@code goldleaf:lod_v1}
 * supply pipeline ({@code goldleaf-ADR-052}).
 *
 * <p>Persisted and VRAM chunks are encoded off-tick directly from
 * {@link LcaRegionReader.DirectOffHeapChunkView} or {@link RawChunkFrameSnapshot} with zero
 * {@link LevelChunk} hydration and zero {@code PLAYER_TICKET} allocation ({@code S-002},
 * {@code S-005}). Under {@link GoldLeafLodWireCodec#FORMAT_LCA_V3_RAW}, non-uniform sections are
 * sliced straight into standalone {@code .lca} v3 {@code SectionFrame} bytes without unpacking
 * 4,096 voxels on the server.</p>
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
public final class LcaLodChunkEncoder {

    private static final Logger LOGGER = LoggerFactory.getLogger(LcaLodChunkEncoder.class);
    private static final int STARLIGHT_STATE_NULL = 0;
    private static final int STARLIGHT_STATE_UNINIT = 1;
    private static final int STARLIGHT_STATE_INIT = 2;
    private static final int LCA_BLOCK_MODE_DELTA_ROARING_FULL_MASK = 3;

    private static volatile long cachedRegistryHash64 = 0L;
    private static volatile boolean registryHashComputed = false;

    private LcaLodChunkEncoder() {
    }

    /**
     * Returns a deterministic 64-bit hash over {@link Block#BLOCK_STATE_REGISTRY} for fast
     * client/server runtime block-state ID parity negotiation.
     */
    public static long serverBlockStateRegistryHash64() {
        if (registryHashComputed) {
            return cachedRegistryHash64;
        }
        final IdMap<BlockState> registry = Block.BLOCK_STATE_REGISTRY;
        final int size = registry.size();
        if (size <= 0) {
            return 0L;
        }
        final List<String> names = new ArrayList<>(size);
        for (int id = 0; id < size; id++) {
            final BlockState state = registry.byId(id);
            names.add(state != null ? state.toString() : "");
        }
        final long hash = GoldLeafLodWireCodec.computeRegistryHash64(names);
        cachedRegistryHash64 = hash;
        registryHashComputed = true;
        return hash;
    }

    /**
     * Encodes an off-tick {@link LcaRegionStorageProvider.VisualStreamReadPayload} (VRAM or
     * off-heap {@code .lca} disk view) into a {@link GoldLeafLodWireCodec.ChunkDataFrame} without
     * hydrating a {@link LevelChunk}.
     *
     * @return encoded frame, or {@code null} if chunk is non-{@code FULL}, unlit, or unreadable
     */
    public static GoldLeafLodWireCodec.@Nullable ChunkDataFrame encodeFromVisualPayload(
        final long sessionGen,
        final int chunkX,
        final int chunkZ,
        final long epoch,
        final String worldId,
        final LcaRegionStorageProvider.VisualStreamReadPayload payload,
        final byte format,
        final byte detailHint,
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final int minSectionY,
        final int maxSectionY,
        final int minLightSection,
        final int lightSectionCount,
        final boolean hasSkyLight
    ) {
        if (payload == null || payload.meta() == null) {
            return null;
        }
        if (payload.vramChunk() != null) {
            return encodeFromRawFrame(
                sessionGen,
                chunkX,
                chunkZ,
                epoch,
                worldId,
                payload.vramChunk().frame(),
                payload.meta(),
                format,
                detailHint,
                surfaceOnly,
                distantGenerated,
                minSectionY,
                maxSectionY,
                minLightSection,
                lightSectionCount,
                hasSkyLight
            );
        }
        return encodeFromOffHeapView(
            sessionGen,
            chunkX,
            chunkZ,
            epoch,
            worldId,
            payload.view(),
            payload.meta(),
            format,
            detailHint,
            surfaceOnly,
            distantGenerated,
            minSectionY,
            maxSectionY,
            minLightSection,
            lightSectionCount,
            hasSkyLight
        );
    }

    /**
     * Zero-hydration encoder over a bound {@link LcaRegionReader.DirectOffHeapChunkView}.
     */
    public static GoldLeafLodWireCodec.@Nullable ChunkDataFrame encodeFromOffHeapView(
        final long sessionGen,
        final int chunkX,
        final int chunkZ,
        final long epoch,
        final String worldId,
        final LcaRegionReader.@Nullable DirectOffHeapChunkView view,
        final @Nullable LcaDecodedChunkMeta meta,
        final byte format,
        final byte detailHint,
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final int minSectionY,
        final int maxSectionY,
        final int minLightSection,
        final int lightSectionCount,
        final boolean hasSkyLight
    ) {
        if (view == null || meta == null || !isFullAndLit(meta, chunkX, chunkZ)) {
            return null;
        }
        final int sectionCount = maxSectionY - minSectionY + 1;
        if (sectionCount <= 0 || sectionCount > GoldLeafLodWireCodec.MAX_SECTION_COUNT) {
            return null;
        }

        final LcaDecodedChunkMeta.DecodedSectionMeta[] bySectionIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[sectionCount];
        final LcaDecodedChunkMeta.DecodedSectionMeta[] byLightIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[Math.max(1, lightSectionCount)];
        indexDecodedSections(meta, minSectionY, maxSectionY, minLightSection, lightSectionCount, bySectionIdx, byLightIdx);

        final List<String> biomeKeys = meta.biomeKeys() != null ? List.copyOf(meta.biomeKeys()) : List.of("minecraft:plains");
        final IdMap<BlockState> blockMap = Block.BLOCK_STATE_REGISTRY;
        final int stoneId = blockMap.getId(Blocks.STONE.defaultBlockState());
        final int deepslateId = blockMap.getId(Blocks.DEEPSLATE.defaultBlockState());

        final List<GoldLeafLodWireCodec.SectionLodPayload> sections = new ArrayList<>(sectionCount);
        for (int secIdx = 0; secIdx < sectionCount; secIdx++) {
            final int sectionY = minSectionY + secIdx;
            final int frameSectionIdx = sectionY - view.minSectionY();
            final LcaDecodedChunkMeta.DecodedSectionMeta dsec = bySectionIdx[secIdx];
            final LcaDecodedChunkMeta.DecodedSectionMeta lsec = lookupLightMeta(byLightIdx, sectionY - minLightSection);

            final LightEncoded sky = hasSkyLight
                ? encodeMetaLight(lsec, true)
                : LightEncoded.ABSENT;
            final LightEncoded blk = encodeMetaLight(lsec, false);
            final GoldLeafLodWireCodec.SectionBiomePayload biomes = extractMetaBiomes(dsec, biomeKeys.size());

            if (frameSectionIdx < 0 || frameSectionIdx >= view.sectionCount()) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY,
                    GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR,
                    0,
                    null,
                    biomes,
                    sky.kind,
                    sky.raw,
                    blk.kind,
                    blk.raw
                ));
                continue;
            }

            final int uniformId = view.resolveUniformRuntimeStateId(frameSectionIdx);
            if (uniformId >= 0) {
                final BlockState state = Block.stateById(uniformId);
                if (state == null) {
                    return null;
                }
                if (state.isAir()) {
                    sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                        sectionY,
                        GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR,
                        0,
                        null,
                        biomes,
                        sky.kind,
                        sky.raw,
                        blk.kind,
                        blk.raw
                    ));
                } else {
                    sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                        sectionY,
                        GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE,
                        blockMap.getId(state),
                        null,
                        biomes,
                        sky.kind,
                        sky.raw,
                        blk.kind,
                        blk.raw
                    ));
                }
                continue;
            }

            // Anti-Xray surface guard: never leak underground ore sections when dark beneath terrain.
            if (surfaceOnly && isSubterraneanDarkSection(hasSkyLight, sky.kind, blk.kind)) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY,
                    GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE,
                    sectionY < 0 ? deepslateId : stoneId,
                    null,
                    biomes,
                    sky.kind,
                    sky.raw,
                    blk.kind,
                    blk.raw
                ));
                continue;
            }

            final LcaBlockSection.OffHeapSectionSlice slice = view.trySliceOffHeapSection(frameSectionIdx);
            if (slice == null) {
                return null;
            }
            if (format == GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW) {
                final byte[] wireFrame = serializeOffHeapSliceToWireSectionFrame(slice);
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY,
                    GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME,
                    0,
                    wireFrame,
                    biomes,
                    sky.kind,
                    sky.raw,
                    blk.kind,
                    blk.raw
                ));
            } else {
                final GoldLeafOffHeapBlockSectionBacking backing =
                    GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, worldId);
                if (backing == null) {
                    return null;
                }
                final byte[] vanillaBytes;
                try {
                    vanillaBytes = encodeVanillaBlockContainer(backing, blockMap);
                } finally {
                    backing.releaseSnapshotLease();
                }
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY,
                    GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED,
                    0,
                    vanillaBytes,
                    biomes,
                    sky.kind,
                    sky.raw,
                    blk.kind,
                    blk.raw
                ));
            }
        }

        final byte flags = computeDataFlags(surfaceOnly, distantGenerated, hasSkyLight);
        return new GoldLeafLodWireCodec.ChunkDataFrame(
            sessionGen, chunkX, chunkZ, epoch, format, flags, minSectionY, biomeKeys, sections
        );
    }

    /**
     * Zero-hydration encoder over an immutable VRAM {@link RawChunkFrameSnapshot}.
     */
    public static GoldLeafLodWireCodec.@Nullable ChunkDataFrame encodeFromRawFrame(
        final long sessionGen,
        final int chunkX,
        final int chunkZ,
        final long epoch,
        final String worldId,
        final @Nullable RawChunkFrameSnapshot frame,
        final @Nullable LcaDecodedChunkMeta meta,
        final byte format,
        final byte detailHint,
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final int minSectionY,
        final int maxSectionY,
        final int minLightSection,
        final int lightSectionCount,
        final boolean hasSkyLight
    ) {
        if (frame == null || meta == null || !isFullAndLit(meta, chunkX, chunkZ)) {
            return null;
        }
        final int sectionCount = maxSectionY - minSectionY + 1;
        if (sectionCount <= 0 || sectionCount > GoldLeafLodWireCodec.MAX_SECTION_COUNT) {
            return null;
        }

        final LcaDecodedChunkMeta.DecodedSectionMeta[] bySectionIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[sectionCount];
        final LcaDecodedChunkMeta.DecodedSectionMeta[] byLightIdx = new LcaDecodedChunkMeta.DecodedSectionMeta[Math.max(1, lightSectionCount)];
        indexDecodedSections(meta, minSectionY, maxSectionY, minLightSection, lightSectionCount, bySectionIdx, byLightIdx);

        final List<String> biomeKeys = meta.biomeKeys() != null ? List.copyOf(meta.biomeKeys()) : List.of("minecraft:plains");
        final IdMap<BlockState> blockMap = Block.BLOCK_STATE_REGISTRY;
        final int stoneId = blockMap.getId(Blocks.STONE.defaultBlockState());
        final int deepslateId = blockMap.getId(Blocks.DEEPSLATE.defaultBlockState());
        final Function<String, Integer> runtimeLookup = LcaDirectSectionSerializer.canonicalToRuntimeStateLookup();
        final int[] relStarts = frame.computeSectionRelStarts();
        final int[] palMap = frame.resolveEffectivePaletteToRuntimeIdMap(runtimeLookup);

        final List<GoldLeafLodWireCodec.SectionLodPayload> sections = new ArrayList<>(sectionCount);
        for (int secIdx = 0; secIdx < sectionCount; secIdx++) {
            final int sectionY = minSectionY + secIdx;
            final int frameSectionIdx = sectionY - frame.minSectionY();
            final LcaDecodedChunkMeta.DecodedSectionMeta dsec = bySectionIdx[secIdx];
            final LcaDecodedChunkMeta.DecodedSectionMeta lsec = lookupLightMeta(byLightIdx, sectionY - minLightSection);

            final LightEncoded sky = hasSkyLight ? encodeMetaLight(lsec, true) : LightEncoded.ABSENT;
            final LightEncoded blk = encodeMetaLight(lsec, false);
            final GoldLeafLodWireCodec.SectionBiomePayload biomes = extractMetaBiomes(dsec, biomeKeys.size());

            if (frameSectionIdx < 0 || frameSectionIdx >= frame.sectionCount()) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR, 0, null, biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
                continue;
            }

            final int entry16 = frame.sectionDirectoryEntry16(frameSectionIdx);
            if (entry16 == 0 || (entry16 & 0x8000) != 0) {
                final int uniformId = frame.resolveInlineUniformRuntimeStateId(frameSectionIdx, runtimeLookup);
                if (uniformId < 0) {
                    return null;
                }
                final BlockState state = Block.stateById(uniformId);
                if (state == null) {
                    return null;
                }
                if (state.isAir()) {
                    sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                        sectionY, GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR, 0, null, biomes,
                        sky.kind, sky.raw, blk.kind, blk.raw
                    ));
                } else {
                    sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                        sectionY, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, blockMap.getId(state), null, biomes,
                        sky.kind, sky.raw, blk.kind, blk.raw
                    ));
                }
                continue;
            }

            if (surfaceOnly && isSubterraneanDarkSection(hasSkyLight, sky.kind, blk.kind)) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE,
                    sectionY < 0 ? deepslateId : stoneId, null, biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
                continue;
            }

            final LcaBlockSection lcaSec = frame.tryExtractBlockSection(frameSectionIdx, relStarts, palMap);
            if (lcaSec == null) {
                return null;
            }
            if (format == GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, 0,
                    lcaSec.toWireSectionFrameBytes(), biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
            } else {
                final GoldLeafDirectBlockSectionBacking directBacking =
                    GoldLeafDirectBlockSectionBacking.fromExtracted(lcaSec, worldId);
                if (directBacking == null) {
                    return null;
                }
                final ByteBuf tmp = Unpooled.buffer(2048);
                try {
                    final FriendlyByteBuf fbuf = new FriendlyByteBuf(tmp);
                    directBacking.writeVanilla(fbuf, blockMap);
                    final byte[] vanillaBytes = new byte[fbuf.readableBytes()];
                    fbuf.getBytes(0, vanillaBytes);
                    sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                        sectionY, GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED, 0, vanillaBytes, biomes,
                        sky.kind, sky.raw, blk.kind, blk.raw
                    ));
                } finally {
                    tmp.release();
                }
            }
        }

        final byte flags = computeDataFlags(surfaceOnly, distantGenerated, hasSkyLight);
        return new GoldLeafLodWireCodec.ChunkDataFrame(
            sessionGen, chunkX, chunkZ, epoch, format, flags, minSectionY, biomeKeys, sections
        );
    }

    /**
     * Encodes a live {@link LevelChunk} by delegating to {@link #encodeFromChunkAccess}.
     * Must be called on the chunk's owning Folia region thread ({@code F-001}..{@code F-003}).
     */
    public static GoldLeafLodWireCodec.@Nullable ChunkDataFrame encodeFromLiveChunk(
        final long sessionGen,
        final LevelChunk chunk,
        final long epoch,
        final byte format,
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final boolean hasSkyLight
    ) {
        return encodeFromChunkAccess(sessionGen, chunk, epoch, format, surfaceOnly, distantGenerated, hasSkyLight);
    }

    /**
     * Encodes any lit {@link ChunkAccess} ({@code ChunkStatus.LIGHT} {@code ProtoChunk} or
     * {@link LevelChunk}) into a {@link GoldLeafLodWireCodec.ChunkDataFrame} without requiring
     * {@code ChunkStatus.FULL} hydration or mob spawning ({@code goldleaf-ADR-052}, {@code S-005}).
     */
    public static GoldLeafLodWireCodec.@Nullable ChunkDataFrame encodeFromChunkAccess(
        final long sessionGen,
        final @Nullable ChunkAccess chunk,
        final long epoch,
        final byte format,
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final boolean hasSkyLight
    ) {
        if (chunk == null) {
            return null;
        }
        final int minSectionY = chunk.getMinSectionY();
        final LevelChunkSection[] levelSections = chunk.getSections();
        final int sectionCount = levelSections.length;
        if (sectionCount <= 0 || sectionCount > GoldLeafLodWireCodec.MAX_SECTION_COUNT) {
            return null;
        }

        final SWMRNibbleArray[] skyNibbles = hasSkyLight ? chunk.starlight$getSkyNibbles() : null;
        final SWMRNibbleArray[] blockNibbles = chunk.starlight$getBlockNibbles();
        final int minLightSection = minSectionY - 1;

        final IdMap<BlockState> blockMap = Block.BLOCK_STATE_REGISTRY;
        final int stoneId = blockMap.getId(Blocks.STONE.defaultBlockState());
        final int deepslateId = blockMap.getId(Blocks.DEEPSLATE.defaultBlockState());

        final Map<String, Integer> biomeKeyTable = new LinkedHashMap<>();
        final List<String> biomeKeys = new ArrayList<>();
        final List<GoldLeafLodWireCodec.SectionLodPayload> sections = new ArrayList<>(sectionCount);

        for (int secIdx = 0; secIdx < sectionCount; secIdx++) {
            final int sectionY = minSectionY + secIdx;
            final int lightIdx = sectionY - minLightSection;
            final LightEncoded sky = (hasSkyLight && skyNibbles != null && lightIdx >= 0 && lightIdx < skyNibbles.length)
                ? encodeSwmrLight(skyNibbles[lightIdx])
                : LightEncoded.ABSENT;
            final LightEncoded blk = (blockNibbles != null && lightIdx >= 0 && lightIdx < blockNibbles.length)
                ? encodeSwmrLight(blockNibbles[lightIdx])
                : LightEncoded.ABSENT;

            final LevelChunkSection sec = levelSections[secIdx];
            final GoldLeafLodWireCodec.SectionBiomePayload biomes = extractLiveBiomes(sec, biomeKeyTable, biomeKeys);
            if (sec == null || sec.hasOnlyAir()) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR, 0, null, biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
                continue;
            }
            if (surfaceOnly && isSubterraneanDarkSection(hasSkyLight, sky.kind, blk.kind)) {
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE,
                    sectionY < 0 ? deepslateId : stoneId, null, biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
                continue;
            }

            final ByteBuf tmp = Unpooled.buffer(2048);
            try {
                final FriendlyByteBuf fbuf = new FriendlyByteBuf(tmp);
                if (sec.paper$hasMaterializedStates()) {
                    sec.getStates().write(fbuf, null, secIdx);
                } else {
                    final ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi<BlockState> cold = sec.paper$getDirectBacking();
                    if (cold != null) {
                        cold.writeVanilla(fbuf, net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
                    } else {
                        final BlockState u = sec.paper$getUniformState();
                        final BlockState eff = u != null ? u : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                        fbuf.writeByte(0);
                        fbuf.writeVarInt(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(eff));
                    }
                }
                final byte[] vanillaBytes = new byte[fbuf.readableBytes()];
                fbuf.getBytes(0, vanillaBytes);
                sections.add(new GoldLeafLodWireCodec.SectionLodPayload(
                    sectionY, GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED, 0, vanillaBytes, biomes,
                    sky.kind, sky.raw, blk.kind, blk.raw
                ));
            } finally {
                tmp.release();
            }
        }

        if (biomeKeys.isEmpty()) {
            biomeKeys.add("minecraft:plains");
        }
        final byte flags = computeDataFlags(surfaceOnly, distantGenerated, hasSkyLight);
        return new GoldLeafLodWireCodec.ChunkDataFrame(
            sessionGen,
            chunk.getPos().x(),
            chunk.getPos().z(),
            epoch,
            format,
            flags,
            minSectionY,
            biomeKeys,
            sections
        );
    }

    /**
     * Zero-unpack serialization of an off-heap {@link LcaBlockSection.OffHeapSectionSlice} into a
     * standalone {@code .lca} v3 block-only {@code SectionFrame} byte array (matching
     * {@link LcaBlockSection#toWireSectionFrameBytes()}).
     */
    public static byte[] serializeOffHeapSliceToWireSectionFrame(final LcaBlockSection.OffHeapSectionSlice slice) {
        final int[] pal = slice.paletteRuntimeIds();
        final int palLen = pal.length;
        final int cId = slice.curveId() & 3;
        final int bMode = slice.blockMode() & 3;
        int palVarIntBytes = varIntLen(palLen);
        for (int i = 0; i < palLen; i++) {
            palVarIntBytes += varIntLen(pal[i]);
        }
        final boolean hasMask = bMode != LCA_BLOCK_MODE_DELTA_ROARING_FULL_MASK;
        final int totalLen = 1 + (hasMask ? 8 : 0) + palVarIntBytes + slice.payloadLength();
        final byte[] out = new byte[totalLen];
        int pos = 0;
        out[pos++] = (byte) ((cId << 6) | (bMode << 4));
        if (hasMask) {
            final long mask = slice.octreeMask64();
            out[pos++] = (byte) (mask >>> 56);
            out[pos++] = (byte) (mask >>> 48);
            out[pos++] = (byte) (mask >>> 40);
            out[pos++] = (byte) (mask >>> 32);
            out[pos++] = (byte) (mask >>> 24);
            out[pos++] = (byte) (mask >>> 16);
            out[pos++] = (byte) (mask >>> 8);
            out[pos++] = (byte) mask;
        }
        pos = writeVarInt(out, pos, palLen);
        for (int i = 0; i < palLen; i++) {
            pos = writeVarInt(out, pos, pal[i]);
        }
        final ByteBuffer src = slice.slabBuf().slice(slice.payloadOffset(), slice.payloadLength());
        src.get(out, pos, slice.payloadLength());
        return out;
    }

    private static int varIntLen(final int value) {
        int v = value;
        int len = 1;
        while ((v & ~0x7F) != 0) {
            len++;
            v >>>= 7;
        }
        return len;
    }

    private static int writeVarInt(final byte[] out, int pos, final int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out[pos++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out[pos++] = (byte) v;
        return pos;
    }

    private static byte[] encodeVanillaBlockContainer(
        final GoldLeafOffHeapBlockSectionBacking backing,
        final IdMap<BlockState> blockMap
    ) {
        final ByteBuf tmp = Unpooled.buffer(2048);
        try {
            final FriendlyByteBuf fbuf = new FriendlyByteBuf(tmp);
            backing.writeVanilla(fbuf, blockMap);
            final byte[] bytes = new byte[fbuf.readableBytes()];
            fbuf.getBytes(0, bytes);
            return bytes;
        } finally {
            tmp.release();
        }
    }

    private static boolean isFullAndLit(final LcaDecodedChunkMeta meta, final int chunkX, final int chunkZ) {
        final String statusName = meta.statusName();
        if (statusName == null || statusName.isEmpty()) {
            return false;
        }
        final ChunkStatus status = ChunkStatus.byName(statusName);
        if (status == null || !status.isOrAfter(ChunkStatus.LIGHT)) {
            return false;
        }
        if (meta.hasIsLightOn()) {
            return true;
        }
        final byte[] residualBytes = meta.hasResidualNbt() ? meta.residualNbtBytes() : null;
        if (residualBytes != null && residualBytes.length > 4) {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(residualBytes))) {
                final CompoundTag residual = FastNBTParser.nbtIoRead(in);
                return residual != null && residual.getBooleanOr("isLightOn", false);
            } catch (final Exception ex) {
                LOGGER.warn("[GoldLeaf-Lod S-004] Failed to parse residual NBT for ({}, {})", chunkX, chunkZ, ex);
                return false;
            }
        }
        return false;
    }

    private static void indexDecodedSections(
        final LcaDecodedChunkMeta meta,
        final int minSectionY,
        final int maxSectionY,
        final int minLightSection,
        final int lightSectionCount,
        final LcaDecodedChunkMeta.DecodedSectionMeta[] bySectionIdx,
        final LcaDecodedChunkMeta.DecodedSectionMeta[] byLightIdx
    ) {
        for (final LcaDecodedChunkMeta.DecodedSectionMeta dsec : meta.sections()) {
            final int y = dsec.sectionY();
            if (y >= minSectionY && y <= maxSectionY) {
                bySectionIdx[y - minSectionY] = dsec;
            }
            final int lIdx = y - minLightSection;
            if (lIdx >= 0 && lIdx < lightSectionCount && lIdx < byLightIdx.length) {
                byLightIdx[lIdx] = dsec;
            }
        }
    }

    private static LcaDecodedChunkMeta.@Nullable DecodedSectionMeta lookupLightMeta(
        final LcaDecodedChunkMeta.DecodedSectionMeta[] byLightIdx,
        final int lIdx
    ) {
        return (lIdx >= 0 && lIdx < byLightIdx.length) ? byLightIdx[lIdx] : null;
    }

    private static GoldLeafLodWireCodec.SectionBiomePayload extractMetaBiomes(
        final LcaDecodedChunkMeta.@Nullable DecodedSectionMeta dsec,
        final int biomeKeyCount
    ) {
        if (dsec == null || dsec.biomeGlobalDictIds() == null || dsec.biomeGlobalDictIds().length == 0 || biomeKeyCount <= 0) {
            return GoldLeafLodWireCodec.SectionBiomePayload.uniform(0);
        }
        final int[] ids = dsec.biomeGlobalDictIds();
        if (ids.length == 1 || dsec.biomePackedLongs() == null) {
            final int clamped = (ids[0] >= 0 && ids[0] < biomeKeyCount) ? ids[0] : 0;
            return GoldLeafLodWireCodec.SectionBiomePayload.uniform(clamped);
        }
        final int palLen = Math.min(ids.length, 64);
        final int[] pal = new int[palLen];
        for (int i = 0; i < palLen; i++) {
            pal[i] = (ids[i] >= 0 && ids[i] < biomeKeyCount) ? ids[i] : 0;
        }
        final long[] packed = dsec.biomePackedLongs();
        final int srcBits = Math.max(1, Mth.ceillog2(ids.length));
        final int valsPerLong = 64 / srcBits;
        final long mask = (1L << srcBits) - 1L;
        final byte[] cells = new byte[64];
        for (int i = 0; i < 64; i++) {
            final int li = i / valsPerLong;
            final int bo = (i - li * valsPerLong) * srcBits;
            final int ord = li < packed.length ? (int) ((packed[li] >>> bo) & mask) : 0;
            cells[i] = (byte) (ord < palLen ? ord : 0);
        }
        return new GoldLeafLodWireCodec.SectionBiomePayload(pal, cells);
    }

    private static GoldLeafLodWireCodec.SectionBiomePayload extractLiveBiomes(
        final @Nullable LevelChunkSection section,
        final Map<String, Integer> biomeKeyTable,
        final List<String> biomeKeys
    ) {
        if (section == null) {
            final int idx = internBiomeKey("minecraft:plains", biomeKeyTable, biomeKeys);
            return GoldLeafLodWireCodec.SectionBiomePayload.uniform(idx);
        }
        final int[] cellGlobal = new int[64];
        final Map<Integer, Integer> localMap = new LinkedHashMap<>();
        int cursor = 0;
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    final Holder<Biome> holder = section.getNoiseBiome(x, y, z);
                    final String key = holder != null
                        ? holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains")
                        : "minecraft:plains";
                    final int globalIdx = internBiomeKey(key, biomeKeyTable, biomeKeys);
                    cellGlobal[cursor++] = globalIdx;
                    localMap.putIfAbsent(globalIdx, localMap.size());
                }
            }
        }
        if (localMap.size() == 1) {
            return GoldLeafLodWireCodec.SectionBiomePayload.uniform(cellGlobal[0]);
        }
        final int[] pal = new int[localMap.size()];
        for (final Map.Entry<Integer, Integer> e : localMap.entrySet()) {
            pal[e.getValue()] = e.getKey();
        }
        final byte[] cells = new byte[64];
        for (int i = 0; i < 64; i++) {
            cells[i] = (byte) localMap.get(cellGlobal[i]).intValue();
        }
        return new GoldLeafLodWireCodec.SectionBiomePayload(pal, cells);
    }

    private static int internBiomeKey(
        final String key,
        final Map<String, Integer> table,
        final List<String> list
    ) {
        final Integer existing = table.get(key);
        if (existing != null) {
            return existing;
        }
        if (list.size() >= GoldLeafLodWireCodec.MAX_BIOME_KEYS) {
            return 0;
        }
        final int idx = list.size();
        list.add(key);
        table.put(key, idx);
        return idx;
    }

    private record LightEncoded(byte kind, byte @Nullable [] raw) {
        static final LightEncoded ABSENT = new LightEncoded(GoldLeafLodWireCodec.LIGHT_KIND_ABSENT, null);
        static final LightEncoded EMPTY_ZERO = new LightEncoded(GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO, null);
        static final LightEncoded FULL_15 = new LightEncoded(GoldLeafLodWireCodec.LIGHT_KIND_FULL_15, null);

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof LightEncoded other)) {
                return false;
            }
            return this.kind == other.kind && Arrays.equals(this.raw, other.raw);
        }

        @Override
        public int hashCode() {
            return 31 * Byte.hashCode(this.kind) + Arrays.hashCode(this.raw);
        }

        @Override
        public String toString() {
            return "LightEncoded[kind=" + this.kind + ", raw=" + Arrays.toString(this.raw) + "]";
        }
    }

    private static LightEncoded encodeMetaLight(
        final LcaDecodedChunkMeta.@Nullable DecodedSectionMeta dsec,
        final boolean sky
    ) {
        if (dsec == null) {
            return LightEncoded.ABSENT;
        }
        final int starlightState = sky ? dsec.skyLightStarlightState() : dsec.blockLightStarlightState();
        final byte kind = sky ? dsec.skyLightKind() : dsec.blockLightKind();
        final byte[] raw = sky ? dsec.skyLightBytes() : dsec.blockLightBytes();
        if (starlightState == STARLIGHT_STATE_NULL) {
            return LightEncoded.ABSENT;
        }
        if (starlightState == STARLIGHT_STATE_UNINIT) {
            return LightEncoded.EMPTY_ZERO;
        }
        if (starlightState >= 0 && starlightState != STARLIGHT_STATE_INIT) {
            return LightEncoded.ABSENT;
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_FULL_15) {
            return LightEncoded.FULL_15;
        }
        if (kind == LcaDecodedChunkMeta.LIGHT_ARRAY && raw != null && raw.length == SWMRNibbleArray.ARRAY_SIZE) {
            boolean allZero = true;
            boolean allFull = true;
            for (int i = 0; i < raw.length; i++) {
                final byte b = raw[i];
                if (b != 0) {
                    allZero = false;
                }
                if (b != (byte) 0xFF) {
                    allFull = false;
                }
                if (!allZero && !allFull) {
                    break;
                }
            }
            if (allZero) {
                return LightEncoded.EMPTY_ZERO;
            }
            if (allFull) {
                return LightEncoded.FULL_15;
            }
            return new LightEncoded(GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, GoldLeafLodWireCodec.copyOfLight(raw));
        }
        return LightEncoded.ABSENT;
    }

    private static LightEncoded encodeSwmrLight(final @Nullable SWMRNibbleArray nibble) {
        if (nibble == null) {
            return LightEncoded.ABSENT;
        }
        final DataLayer vanilla = nibble.toVanillaNibble();
        if (vanilla == null) {
            return nibble.isNullNibbleUpdating() ? LightEncoded.ABSENT : LightEncoded.EMPTY_ZERO;
        }
        final byte[] data = vanilla.getData();
        if (data == null || data.length != GoldLeafLodWireCodec.LIGHT_NIBBLE_BYTES) {
            return LightEncoded.EMPTY_ZERO;
        }
        boolean allZero = true;
        boolean allFull = true;
        for (int i = 0; i < data.length; i++) {
            final byte b = data[i];
            if (b != 0) {
                allZero = false;
            }
            if (b != (byte) 0xFF) {
                allFull = false;
            }
            if (!allZero && !allFull) {
                break;
            }
        }
        if (allZero) {
            return LightEncoded.EMPTY_ZERO;
        }
        if (allFull) {
            return LightEncoded.FULL_15;
        }
        return new LightEncoded(GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048, GoldLeafLodWireCodec.copyOfLight(data));
    }

    private static boolean isSubterraneanDarkSection(
        final boolean hasSkyLight,
        final byte skyKind,
        final byte blkKind
    ) {
        if (!hasSkyLight) {
            return false;
        }
        final boolean noSky = skyKind == GoldLeafLodWireCodec.LIGHT_KIND_ABSENT
            || skyKind == GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO;
        final boolean noBlock = blkKind == GoldLeafLodWireCodec.LIGHT_KIND_ABSENT
            || blkKind == GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO;
        return noSky && noBlock;
    }

    private static byte computeDataFlags(
        final boolean surfaceOnly,
        final boolean distantGenerated,
        final boolean hasSkyLight
    ) {
        byte flags = 0;
        if (surfaceOnly) {
            flags |= GoldLeafLodWireCodec.DATA_FLAG_SURFACE_ONLY;
        }
        if (distantGenerated) {
            flags |= GoldLeafLodWireCodec.DATA_FLAG_DISTANT_GENERATED;
        }
        if (hasSkyLight) {
            flags |= GoldLeafLodWireCodec.DATA_FLAG_HAS_SKYLIGHT;
        }
        return flags;
    }
}
