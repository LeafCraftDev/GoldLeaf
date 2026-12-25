package dev.leafcraft.goldleaf.lodclient;

import io.github.dailystruggle.anvil.LcaBlockSection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jetbrains.annotations.Nullable;

/**
 * Off-thread client decoder transforming {@code goldleaf:lod_v1} {@link GoldLeafLodWireCodec.ChunkDataFrame}
 * payloads ({@code FORMAT_LCA_V3_RAW} and {@code FORMAT_VANILLA_SECTIONS}) into vanilla
 * {@link LevelChunkSection} and {@link DataLayer} arrays ready for Voxy and Distant Horizons
 * ingestion ({@code goldleaf-ADR-052}).
 */
public final class LcaV3ClientSectionDecoder {

    private static final byte[] FULL_LIGHT_BYTES = new byte[GoldLeafLodWireCodec.LIGHT_NIBBLE_BYTES];
    private static final byte[] ZERO_LIGHT_BYTES = new byte[GoldLeafLodWireCodec.LIGHT_NIBBLE_BYTES];
    static {
        Arrays.fill(FULL_LIGHT_BYTES, (byte) 0xFF);
    }

    private static final int LCA_BLOCK_MODE_DELTA_ROARING = 1;
    private static final int LCA_BLOCK_MODE_FLAT_BITPACK = 2;
    private static final int LCA_BLOCK_MODE_DELTA_ROARING_FULL_MASK = 3;

    private LcaV3ClientSectionDecoder() {
    }

    public record DecodedLodChunk(
        int chunkX,
        int chunkZ,
        int minSectionY,
        long epoch,
        LevelChunkSection[] sections,
        @Nullable DataLayer[] blockLight,
        @Nullable DataLayer[] skyLight
    ) {
    }

    public static @Nullable DecodedLodChunk decode(
        final Level level,
        final GoldLeafLodWireCodec.ChunkDataFrame frame
    ) {
        if (level == null || frame == null || frame.sections().isEmpty()) {
            return null;
        }
        final Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        final Holder<Biome> defaultBiome = biomeRegistry.get(Biomes.PLAINS)
            .map(h -> (Holder<Biome>) h)
            .orElseGet(() -> biomeRegistry.listElements().findFirst().orElseThrow());

        final Holder<Biome>[] resolvedBiomeKeys = resolveBiomeKeys(biomeRegistry, frame.biomeKeys(), defaultBiome);
        final int count = frame.sections().size();
        final LevelChunkSection[] sections = new LevelChunkSection[count];
        final DataLayer[] blockLight = new DataLayer[count];
        final DataLayer[] skyLight = new DataLayer[count];
        final int[] scratchOrds = new int[4096];

        for (int i = 0; i < count; i++) {
            final GoldLeafLodWireCodec.SectionLodPayload secPayload = frame.sections().get(i);
            final LevelChunkSection section = new LevelChunkSection(level.palettedContainerFactory());
            if (!decodeBlocksIntoSection(section, secPayload, scratchOrds)) {
                return null;
            }
            decodeBiomesIntoSection(section, secPayload.biomes(), resolvedBiomeKeys, defaultBiome);
            section.recalcBlockCounts();
            sections[i] = section;
            skyLight[i] = decodeLight(secPayload.skyLightKind(), secPayload.skyLightBytes());
            blockLight[i] = decodeLight(secPayload.blockLightKind(), secPayload.blockLightBytes());
        }
        return new DecodedLodChunk(
            frame.chunkX(),
            frame.chunkZ(),
            frame.minSectionY(),
            frame.epoch(),
            sections,
            blockLight,
            skyLight
        );
    }

    private static boolean decodeBlocksIntoSection(
        final LevelChunkSection section,
        final GoldLeafLodWireCodec.SectionLodPayload payload,
        final int[] scratchOrds
    ) {
        switch (payload.blockKind()) {
            case GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR -> {
                return true;
            }
            case GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE -> {
                final BlockState state = Block.stateById(payload.uniformStateId());
                if (state == null || state.isAir()) {
                    return true;
                }
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            section.setBlockState(x, y, z, state, false);
                        }
                    }
                }
                return true;
            }
            case GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED -> {
                final byte[] raw = payload.blockPayload();
                if (raw == null || raw.length == 0) {
                    return false;
                }
                final ByteBuf buf = Unpooled.wrappedBuffer(raw);
                try {
                    section.getStates().read(new FriendlyByteBuf(buf));
                    return true;
                } catch (final RuntimeException ex) {
                    return false;
                } finally {
                    buf.release();
                }
            }
            case GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME -> {
                final byte[] raw = payload.blockPayload();
                if (raw == null || raw.length < 3) {
                    return false;
                }
                final int[] paletteIds = decodeWireSectionFrameToOrdinals(raw, scratchOrds);
                if (paletteIds == null || paletteIds.length == 0) {
                    return false;
                }
                final BlockState[] states = new BlockState[paletteIds.length];
                for (int p = 0; p < paletteIds.length; p++) {
                    final BlockState st = Block.stateById(paletteIds[p]);
                    states[p] = st != null ? st : Blocks.AIR.defaultBlockState();
                }
                for (int y = 0; y < 16; y++) {
                    final int yBase = y << 8;
                    for (int z = 0; z < 16; z++) {
                        final int yzBase = yBase | (z << 4);
                        for (int x = 0; x < 16; x++) {
                            final int ord = scratchOrds[yzBase | x];
                            final BlockState st = (ord >= 0 && ord < states.length) ? states[ord] : Blocks.AIR.defaultBlockState();
                            if (!st.isAir()) {
                                section.setBlockState(x, y, z, st, false);
                            }
                        }
                    }
                }
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void decodeBiomesIntoSection(
        final LevelChunkSection section,
        final GoldLeafLodWireCodec.SectionBiomePayload biomes,
        final Holder<Biome>[] resolvedKeys,
        final Holder<Biome> defaultBiome
    ) {
        if (!(section.getBiomes() instanceof PalettedContainer<Holder<Biome>> mutableBiomes)) {
            return;
        }
        final int[] pal = biomes.biomeKeyIndices();
        if (pal.length == 0) {
            return;
        }
        if (biomes.isUniform()) {
            final Holder<Biome> h = resolveBiome(resolvedKeys, pal[0], defaultBiome);
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        mutableBiomes.set(x, y, z, h);
                    }
                }
            }
            return;
        }
        final byte[] cells = biomes.cellIndices64();
        if (cells == null || cells.length != 64) {
            return;
        }
        int idx = 0;
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    final int local = cells[idx++] & 0xFF;
                    final int keyIdx = local < pal.length ? pal[local] : 0;
                    mutableBiomes.set(x, y, z, resolveBiome(resolvedKeys, keyIdx, defaultBiome));
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] resolveBiomeKeys(
        final Registry<Biome> registry,
        final List<String> keys,
        final Holder<Biome> fallback
    ) {
        final Holder<Biome>[] out = new Holder[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            final Identifier id = Identifier.tryParse(keys.get(i));
            if (id == null) {
                out[i] = fallback;
                continue;
            }
            out[i] = registry.get(ResourceKey.create(Registries.BIOME, id))
                .map(h -> (Holder<Biome>) h)
                .orElse(fallback);
        }
        return out;
    }

    private static Holder<Biome> resolveBiome(
        final Holder<Biome>[] keys,
        final int index,
        final Holder<Biome> fallback
    ) {
        return (index >= 0 && index < keys.length && keys[index] != null) ? keys[index] : fallback;
    }

    private static @Nullable DataLayer decodeLight(final byte kind, final byte @Nullable [] raw) {
        return switch (kind) {
            case GoldLeafLodWireCodec.LIGHT_KIND_FULL_15 -> new DataLayer(FULL_LIGHT_BYTES.clone());
            case GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO -> new DataLayer(ZERO_LIGHT_BYTES.clone());
            case GoldLeafLodWireCodec.LIGHT_KIND_RAW_2048 -> raw != null && raw.length == GoldLeafLodWireCodec.LIGHT_NIBBLE_BYTES
                ? new DataLayer(raw.clone())
                : null;
            default -> null;
        };
    }

    /**
     * Decodes a standalone {@code .lca} v3 {@code SectionFrame} byte array (emitted by
     * {@code LcaBlockSection#toWireSectionFrameBytes()} /
     * {@code LcaLodChunkEncoder#serializeOffHeapSliceToWireSectionFrame}) into YZX palette
     * ordinals using public {@code anvil-api} primitives.
     */
    static int @Nullable [] decodeWireSectionFrameToOrdinals(final byte[] raw, final int[] outYzx4096) {
        if (raw == null || raw.length < 3 || outYzx4096 == null || outYzx4096.length < 4096) {
            return null;
        }
        int pos = 0;
        final int hdr = raw[pos++] & 0xFF;
        final int curveId = (hdr >>> 6) & 3;
        final int blockMode = (hdr >>> 4) & 3;
        final long octreeMask64;
        if (blockMode == LCA_BLOCK_MODE_DELTA_ROARING_FULL_MASK) {
            octreeMask64 = -1L;
        } else {
            if (pos + 8 > raw.length) {
                return null;
            }
            octreeMask64 = readLongBE(raw, pos);
            pos += 8;
        }
        final int[] varOut = new int[1];
        pos = readVarInt(raw, pos, varOut);
        if (pos < 0) {
            return null;
        }
        final int palLen = varOut[0];
        if (palLen <= 0 || palLen > 4096) {
            return null;
        }
        final int[] paletteIds = new int[palLen];
        for (int i = 0; i < palLen; i++) {
            pos = readVarInt(raw, pos, varOut);
            if (pos < 0) {
                return null;
            }
            paletteIds[i] = varOut[0];
        }
        if (palLen == 1) {
            Arrays.fill(outYzx4096, 0, 4096, 0);
            return paletteIds;
        }
        final int payloadLen = raw.length - pos;
        if (payloadLen <= 0) {
            return null;
        }
        if (blockMode == LCA_BLOCK_MODE_DELTA_ROARING || blockMode == LCA_BLOCK_MODE_DELTA_ROARING_FULL_MASK) {
            final LcaBlockSection lca = LcaBlockSection.fromPreEncodedDeltaRoaring(
                raw, pos, payloadLen, curveId, blockMode, octreeMask64, paletteIds
            );
            if (lca == null) {
                return null;
            }
            lca.materializeOrdinals(outYzx4096);
            return paletteIds;
        }
        if (blockMode == LCA_BLOCK_MODE_FLAT_BITPACK) {
            final int flatBits = Math.max(1, 32 - Integer.numberOfLeadingZeros(palLen - 1));
            final int expectedBytes = (4096 * flatBits + 7) >>> 3;
            if (payloadLen < expectedBytes) {
                return null;
            }
            final int mask = (1 << flatBits) - 1;
            int bitPos = 0;
            for (int i = 0; i < 4096; i++) {
                final int byteIdx = pos + (bitPos >>> 3);
                final int bitOff = bitPos & 7;
                int word = raw[byteIdx] & 0xFF;
                if (bitOff + flatBits > 8 && byteIdx + 1 < raw.length) {
                    word |= (raw[byteIdx + 1] & 0xFF) << 8;
                }
                if (bitOff + flatBits > 16 && byteIdx + 2 < raw.length) {
                    word |= (raw[byteIdx + 2] & 0xFF) << 16;
                }
                final int ord = (word >>> bitOff) & mask;
                outYzx4096[i] = ord < palLen ? ord : 0;
                bitPos += flatBits;
            }
            return paletteIds;
        }
        return null;
    }

    private static int readVarInt(final byte[] buf, int pos, final int[] outValue) {
        int result = 0;
        int shift = 0;
        while (pos < buf.length && shift < 35) {
            final int b = buf[pos++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                outValue[0] = result;
                return pos;
            }
            shift += 7;
        }
        return -1;
    }

    private static long readLongBE(final byte[] b, final int off) {
        return (((long) b[off] & 0xFFL) << 56)
            | (((long) b[off + 1] & 0xFFL) << 48)
            | (((long) b[off + 2] & 0xFFL) << 40)
            | (((long) b[off + 3] & 0xFFL) << 32)
            | (((long) b[off + 4] & 0xFFL) << 24)
            | (((long) b[off + 5] & 0xFFL) << 16)
            | (((long) b[off + 6] & 0xFFL) << 8)
            | ((long) b[off + 7] & 0xFFL);
    }
}
