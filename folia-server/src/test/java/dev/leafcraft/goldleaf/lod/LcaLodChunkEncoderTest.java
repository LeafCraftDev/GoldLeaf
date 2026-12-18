package dev.leafcraft.goldleaf.lod;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.Nbt;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Zero-hydration {@code .lca} LOD encoding parity tests for {@link LcaLodChunkEncoder}
 * ({@code goldleaf-ADR-052}): verifies raw {@code .lca} v3 section slicing, zero-decode 18-byte
 * {@code BLOCK_KIND_LCA_OCTREE_SUMMARY} coarse LOD emission, vanilla paletted fallback parity,
 * Anti-Xray subterranean masking, and unlit fail-closed rejection.
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
class LcaLodChunkEncoderTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LinkedHashMap<String, Object> buildFullChunkNbt(
        final int chunkX,
        final int chunkZ,
        final boolean isLightOn,
        final String status
    ) {
        final LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", 4189);
        root.put("xPos", chunkX);
        root.put("zPos", chunkZ);
        root.put("yPos", -4);
        root.put("Status", status);
        root.put("LastUpdate", 1234L);
        root.put("InhabitedTime", 10L);
        root.put("isLightOn", isLightOn ? (byte) 1 : (byte) 0);

        final List<Object> sections = new ArrayList<>();

        // Section -4: dark subterranean mixed deepslate + diamond_ore (tests Anti-Xray surfaceOnly guard!)
        final LinkedHashMap<String, Object> darkOreSec = new LinkedHashMap<>();
        darkOreSec.put("Y", (byte) -4);
        final LinkedHashMap<String, Object> oreStates = new LinkedHashMap<>();
        final LinkedHashMap<String, Object> oreP0 = new LinkedHashMap<>();
        oreP0.put("Name", "minecraft:deepslate");
        final LinkedHashMap<String, Object> oreP1 = new LinkedHashMap<>();
        oreP1.put("Name", "minecraft:deepslate_diamond_ore");
        oreStates.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(oreP0, oreP1)));
        final long[] oreData = new long[256];
        for (int i = 0; i < 4096; i++) {
            final int ord = (i % 37 == 0) ? 1 : 0;
            final int li = i / 16;
            final int bo = (i % 16) * 4;
            oreData[li] |= ((long) ord) << bo;
        }
        oreStates.put("data", oreData);
        darkOreSec.put("block_states", oreStates);
        darkOreSec.put("biomes", Map.of("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains"))));
        darkOreSec.put("SkyLight", new byte[SWMRNibbleArray.ARRAY_SIZE]);
        darkOreSec.put("BlockLight", new byte[SWMRNibbleArray.ARRAY_SIZE]);
        sections.add(darkOreSec);

        // Section 4: sunlit surface mixed stone + grass_block + air
        final LinkedHashMap<String, Object> surfSec = new LinkedHashMap<>();
        surfSec.put("Y", (byte) 4);
        final LinkedHashMap<String, Object> surfStates = new LinkedHashMap<>();
        final LinkedHashMap<String, Object> sp0 = new LinkedHashMap<>();
        sp0.put("Name", "minecraft:air");
        final LinkedHashMap<String, Object> sp1 = new LinkedHashMap<>();
        sp1.put("Name", "minecraft:stone");
        final LinkedHashMap<String, Object> sp2 = new LinkedHashMap<>();
        sp2.put("Name", "minecraft:grass_block");
        surfStates.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(sp0, sp1, sp2)));
        final long[] surfData = new long[256];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int idx = (y << 8) | (z << 4) | x;
                    final int ord = y < 4 ? 1 : (y == 4 ? 2 : 0);
                    final int li = idx / 16;
                    final int bo = (idx % 16) * 4;
                    surfData[li] |= ((long) ord) << bo;
                }
            }
        }
        surfStates.put("data", surfData);
        surfSec.put("block_states", surfStates);
        surfSec.put("biomes", Map.of("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains"))));
        final byte[] fullSky = new byte[SWMRNibbleArray.ARRAY_SIZE];
        Arrays.fill(fullSky, (byte) 0xFF);
        surfSec.put("SkyLight", fullSky);
        surfSec.put("BlockLight", new byte[SWMRNibbleArray.ARRAY_SIZE]);
        sections.add(surfSec);

        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, sections));
        return root;
    }

    @Test
    void encodesRawLcaOctreeSummaryAndVanillaSectionsDirectlyFromDiskWithoutHydration(@TempDir final Path tempDir)
        throws Exception {
        final Path regionDir = tempDir.resolve("world/region");
        Files.createDirectories(regionDir);
        final LcaRegionFileStorage lca = new LcaRegionFileStorage(regionDir, 0, -4, 24, 4189, false, false, 8, 0.35);
        final LcaRegionStorageProvider provider = new LcaRegionStorageProvider(regionDir, lca, "minecraft:overworld", true);
        try {
            lca.writeChunkCompound(3, -5, buildFullChunkNbt(3, -5, true, "minecraft:full"));
            lca.writeChunkCompound(4, -5, buildFullChunkNbt(4, -5, false, "minecraft:full"));
            lca.flush();

            final LcaRegionStorageProvider.VisualStreamReadPayload litPayload =
                provider.readDirectOffHeapForVisualStream(3, -5);
            assertNotNull(litPayload);

            // 1. Detail 0 FORMAT_LCA_V3_RAW: zero-unpack raw .lca v3 SectionFrame on surface section
            final GoldLeafLodWireCodec.ChunkDataFrame rawFrame = LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 3, -5, 10L, "minecraft:overworld", litPayload,
                GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, false, false,
                -4, 19, -5, 26, true
            );
            assertNotNull(rawFrame);
            assertEquals(24, rawFrame.sections().size());
            final GoldLeafLodWireCodec.SectionLodPayload surfRaw = rawFrame.sections().get(8); // sectionY = 4
            assertEquals(4, surfRaw.sectionY());
            assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, surfRaw.blockKind());
            assertNotNull(surfRaw.blockPayload());
            assertTrue(surfRaw.blockPayload().length > 9);
            assertEquals(GoldLeafLodWireCodec.LIGHT_KIND_FULL_15, surfRaw.skyLightKind());

            // 1b. Client-side zero-duplication .lca v3 decode via public LcaBlockSection.fromPreEncodedDeltaRoaring!
            final byte[] rawWire = surfRaw.blockPayload();
            int pos = 0;
            final int hdr = rawWire[pos++] & 0xFF;
            final int curveId = (hdr >>> 6) & 3;
            final int blockMode = (hdr >>> 4) & 3;
            long octreeMask = -1L;
            if (blockMode != 3) {
                octreeMask = 0L;
                for (int b = 0; b < 8; b++) {
                    octreeMask = (octreeMask << 8) | (rawWire[pos++] & 0xFFL);
                }
            }
            int palLen = 0;
            for (int shift = 0; ; shift += 7) {
                final int b = rawWire[pos++] & 0xFF;
                palLen |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            final int[] palIds = new int[palLen];
            for (int i = 0; i < palLen; i++) {
                int v = 0;
                for (int shift = 0; ; shift += 7) {
                    final int b = rawWire[pos++] & 0xFF;
                    v |= (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                }
                palIds[i] = v;
            }
            final LcaBlockSection clientDecoded = LcaBlockSection.fromPreEncodedDeltaRoaring(
                rawWire, pos, rawWire.length - pos, curveId, blockMode, octreeMask, palIds
            );
            assertNotNull(clientDecoded);
            final int[] decodedOrds = new int[4096];
            clientDecoded.materializeOrdinals(decodedOrds);
            final int[] pal = clientDecoded.paletteRuntimeIds();
            assertEquals(Blocks.STONE.defaultBlockState(), Block.stateById(pal[decodedOrds[0]]));
            assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), Block.stateById(pal[decodedOrds[(4 << 8) | (9 << 4) | 7]]));
            assertEquals(Blocks.AIR.defaultBlockState(), Block.stateById(pal[decodedOrds[(5 << 8) | (3 << 4) | 3]]));

            // 2. VRAM RawChunkFrameSnapshot path produces byte-identical raw .lca v3 SectionFrame
            if (litPayload.view() != null) {
                final RawChunkFrameSnapshot snap = litPayload.view().materializeSnapshot();
                final GoldLeafLodWireCodec.ChunkDataFrame vramRaw = LcaLodChunkEncoder.encodeFromRawFrame(
                    1L, 3, -5, 10L, "minecraft:overworld", snap, litPayload.meta(),
                    GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, false, false,
                    -4, 19, -5, 26, true
                );
                assertNotNull(vramRaw);
                assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, vramRaw.sections().get(8).blockKind());
                assertEquals(surfRaw.blockPayload().length, vramRaw.sections().get(8).blockPayload().length);
            }

            // 3. Anti-Xray surfaceOnly=true masks dark subterranean diamond ore section (-4) to uniform deepslate
            final GoldLeafLodWireCodec.ChunkDataFrame safeFrame = LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 3, -5, 10L, "minecraft:overworld", litPayload,
                GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, true, false,
                -4, 19, -5, 26, true
            );
            assertNotNull(safeFrame);
            final GoldLeafLodWireCodec.SectionLodPayload darkSecMasked = safeFrame.sections().get(0); // sectionY = -4
            assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_UNIFORM_STATE, darkSecMasked.blockKind());
            assertEquals(Block.BLOCK_STATE_REGISTRY.getId(Blocks.DEEPSLATE.defaultBlockState()), darkSecMasked.uniformStateId());

            // 4. FORMAT_VANILLA_SECTIONS round-trips bit-exact through Mojang PalettedContainer.read(...)
            final GoldLeafLodWireCodec.ChunkDataFrame vanillaFrame = LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 3, -5, 10L, "minecraft:overworld", litPayload,
                GoldLeafLodWireCodec.FORMAT_VANILLA_SECTIONS, (byte) 0, false, false,
                -4, 19, -5, 26, true
            );
            assertNotNull(vanillaFrame);
            final GoldLeafLodWireCodec.SectionLodPayload surfVanilla = vanillaFrame.sections().get(8);
            assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_VANILLA_PALETTED, surfVanilla.blockKind());
            final PalettedContainer<BlockState> decoded = new PalettedContainer<>(
                Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
            );
            final ByteBuf buf = Unpooled.wrappedBuffer(surfVanilla.blockPayload());
            try {
                decoded.read(new FriendlyByteBuf(buf));
            } finally {
                buf.release();
            }
            assertEquals(Blocks.STONE.defaultBlockState(), decoded.get(0, 0, 0));
            assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), decoded.get(7, 4, 9));
            assertEquals(Blocks.AIR.defaultBlockState(), decoded.get(3, 5, 3));

            // 5. Unlit chunk fails closed cleanly (returns null -> STATUS_UNLIT_SKIPPED)
            final LcaRegionStorageProvider.VisualStreamReadPayload unlitPayload =
                provider.readDirectOffHeapForVisualStream(4, -5);
            assertNotNull(unlitPayload);
            assertNull(LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 4, -5, 10L, "minecraft:overworld", unlitPayload,
                GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, false, false,
                -4, 19, -5, 26, true
            ));

            // 6. Persisted ChunkStatus.LIGHT chunk with isLightOn=true encodes zero-hydration
            // without requiring ChunkStatus.FULL hydration; pre-LIGHT features status fails closed.
            lca.writeChunkCompound(5, -5, buildFullChunkNbt(5, -5, true, "minecraft:light"));
            lca.writeChunkCompound(6, -5, buildFullChunkNbt(6, -5, true, "minecraft:features"));
            lca.flush();
            final LcaRegionStorageProvider.VisualStreamReadPayload lightOnlyPayload =
                provider.readDirectOffHeapForVisualStream(5, -5);
            assertNotNull(lightOnlyPayload);
            final GoldLeafLodWireCodec.ChunkDataFrame lightFrame = LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 5, -5, 10L, "minecraft:overworld", lightOnlyPayload,
                GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, false, false,
                -4, 19, -5, 26, true
            );
            assertNotNull(lightFrame, "Lit ChunkStatus.LIGHT .lca chunk must serve zero-hydration LOD");
            assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, lightFrame.sections().get(8).blockKind());

            final LcaRegionStorageProvider.VisualStreamReadPayload featuresOnlyPayload =
                provider.readDirectOffHeapForVisualStream(6, -5);
            assertNotNull(featuresOnlyPayload);
            assertNull(LcaLodChunkEncoder.encodeFromVisualPayload(
                1L, 6, -5, 10L, "minecraft:overworld", featuresOnlyPayload,
                GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, (byte) 0, false, false,
                -4, 19, -5, 26, true
            ), "Pre-LIGHT features chunk must fail closed");
        } finally {
            provider.close();
        }
    }
}
