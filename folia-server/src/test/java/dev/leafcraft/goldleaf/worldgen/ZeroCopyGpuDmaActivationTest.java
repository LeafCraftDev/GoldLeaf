package dev.leafcraft.goldleaf.worldgen;

import ca.spottedleaf.moonrise.common.list.ShortList;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.spi.ChunkResidencySpi;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.network.ChunkStreamInterceptor;
import dev.leafcraft.goldleaf.network.LcaNetWireEngine;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafDirectBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.GoldLeafPrioritizedLcaDictionary;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import dev.leafcraft.goldleaf.storage.LcaChunkResidencyCache;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.bytecode.transpile.ConceptBackendEmitter;
import io.github.dailystruggle.bytecode.transpile.OpenClBackendEmitter;
import io.netty.buffer.Unpooled;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mechanical regression suite verifying true zero-copy GPU DMA into active OpenCL-pinned slab
 * memory, direct off-heap Mode A activation, ticking-block cold-backing retention, O(1) uniform
 * section construction, and 0-client residency read-back gating.
 */
class ZeroCopyGpuDmaActivationTest {

    private static Strategy<BlockState> blockStrategy;
    private static Holder<Biome> testBiomeHolder;

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final Biome biome = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8f)
            .downfall(0.4f)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        testBiomeHolder = Holder.direct(biome);
    }

    private static PalettedContainer<Holder<Biome>> uniformBiomes() {
        return new PalettedContainer<>(
            testBiomeHolder,
            Strategy.createForBiomes(new net.minecraft.core.IdMap<Holder<Biome>>() {
                @Override
                public int getId(final Holder<Biome> value) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(final int id) {
                    return testBiomeHolder;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return List.of(testBiomeHolder).iterator();
                }
            })
        );
    }

    private static int[] buildRichMixedVoxels() {
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int grassId = Block.getId(Blocks.GRASS_BLOCK.defaultBlockState());
        final int lavaId = Block.getId(Blocks.LAVA.defaultBlockState());
        final int iceId = Block.getId(Blocks.ICE.defaultBlockState());
        final int fenceId = Block.getId(Blocks.OAK_FENCE.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    if (y < 5) {
                        voxels[yzx] = stoneId;
                    } else if (y == 5 && x < 6 && z < 6) {
                        voxels[yzx] = grassId;
                    } else if (y == 5 && x >= 10 && z >= 10) {
                        voxels[yzx] = lavaId;
                    } else if (y == 5 && x < 4 && z >= 12) {
                        voxels[yzx] = iceId;
                    } else if (y == 6 && x == 3 && z == 7) {
                        voxels[yzx] = fenceId;
                    } else if (y == 6 && x >= 12 && z < 4) {
                        voxels[yzx] = waterId;
                    } else {
                        voxels[yzx] = airId;
                    }
                }
            }
        }
        return voxels;
    }

    private static byte[] extractRawDeltaRoaringPayload(final LcaBlockSection section) {
        final byte[] wire = section.toWireSectionFrameBytes();
        final int payloadLen = section.payloadByteLength();
        return Arrays.copyOfRange(wire, wire.length - payloadLen, wire.length);
    }

    @Test
    void offHeapLcaBackingBitExactParityDirtyOverlayAndCleanerSlabReclamation() throws Exception {
        final int[] voxels = buildRichMixedVoxels();
        final LcaBlockSection reference = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(reference);
        final int[] refRuntimeIds = reference.paletteRuntimeIds();
        final BlockState[] refPalette = new BlockState[refRuntimeIds.length];
        for (int i = 0; i < refRuntimeIds.length; i++) {
            refPalette[i] = Block.stateById(refRuntimeIds[i]);
        }
        final byte[] drPayload = extractRawDeltaRoaringPayload(reference);
        final GoldLeafDirectBlockSectionBacking heapRef = new GoldLeafDirectBlockSectionBacking(reference, refPalette, "test:overworld");

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(64 * 1024, 256 * 1024, 2);
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, drPayload.length + 128);
        final int payloadOffset = 64;
        slab.buffer().put(payloadOffset, drPayload, 0, drPayload.length);
        slab.commitBytes(payloadOffset + drPayload.length);
        arena.returnWriterSlab(slab);

        GoldLeafOffHeapBlockSectionBacking offHeap = GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
            slab,
            slab.buffer(),
            payloadOffset,
            drPayload.length,
            reference.curveId(),
            reference.blockMode(),
            reference.octreeMask64(),
            refPalette,
            refRuntimeIds,
            "test:overworld"
        );
        assertNotNull(offHeap, "Off-heap Mode A activation must succeed");
        assertSame(slab, offHeap.activeSlab());
        assertEquals(1, slab.liveRefCount(), "Active off-heap backing must hold exactly 1 slab lease");

        // 1. Bit-exact 4,096-voxel read parity
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    final BlockState expected = heapRef.getByIndex(yzx);
                    assertEquals(expected, offHeap.get(x, y, z), "Mismatch at (" + x + "," + y + "," + z + ")");
                    assertEquals(expected, offHeap.getByIndex(yzx), "Mismatch at yzx=" + yzx);
                }
            }
        }

        // 2. count(...) parity
        final Map<BlockState, Integer> refCounts = new HashMap<>();
        final Map<BlockState, Integer> offCounts = new HashMap<>();
        heapRef.count((st, cnt) -> refCounts.merge(st, cnt, Integer::sum));
        offHeap.count((st, cnt) -> offCounts.merge(st, cnt, Integer::sum));
        assertEquals(refCounts, offCounts, "BlockState counts must match heap Mode A backing");

        // 3. forEachMatchingCoordinate parity for randomly ticking blocks
        final Set<Integer> refTickCoords = new HashSet<>();
        final Set<Integer> offTickCoords = new HashSet<>();
        heapRef.forEachMatchingCoordinate(BlockState::isRandomlyTicking, refTickCoords::add);
        offHeap.forEachMatchingCoordinate(BlockState::isRandomlyTicking, offTickCoords::add);
        assertFalse(refTickCoords.isEmpty());
        assertEquals(refTickCoords, offTickCoords, "Ticking block coordinates must match");

        // 4. Vanilla network serialization parity
        assertEquals(
            heapRef.getSerializedSize(Block.BLOCK_STATE_REGISTRY),
            offHeap.getSerializedSize(Block.BLOCK_STATE_REGISTRY),
            "Vanilla serialized size must match"
        );
        final FriendlyByteBuf refBuf = new FriendlyByteBuf(Unpooled.buffer());
        final FriendlyByteBuf offBuf = new FriendlyByteBuf(Unpooled.buffer());
        heapRef.writeVanilla(refBuf, Block.BLOCK_STATE_REGISTRY);
        offHeap.writeVanilla(offBuf, Block.BLOCK_STATE_REGISTRY);
        final byte[] refBytes = new byte[refBuf.readableBytes()];
        final byte[] offBytes = new byte[offBuf.readableBytes()];
        refBuf.readBytes(refBytes);
        offBuf.readBytes(offBytes);
        assertArrayEquals(refBytes, offBytes, "Vanilla wire bytes must match byte-for-byte");

        // 5. LCA wire frame bytes & materialized Mode A section parity
        assertArrayEquals(
            reference.toWireSectionFrameBytes(),
            offHeap.toWireSectionFrameBytes(),
            "LCA Mode A wire section frame must match byte-for-byte"
        );
        final LcaBlockSection materialized = offHeap.toMaterializedLcaSection();
        assertNotNull(materialized);
        assertArrayEquals(reference.toWireSectionFrameBytes(), materialized.toWireSectionFrameBytes());

        // 6. Sparse dirty overlay + O(1) snapshotCopy isolation + off-thread compaction
        final BlockState diamond = Blocks.DIAMOND_BLOCK.defaultBlockState();
        final BlockState prev = offHeap.getAndSet(1, 5, 1, diamond);
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), prev);
        offHeap.set(2, 5, 2, Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(2, offHeap.dirtyCount());
        assertEquals(2, offHeap.exportDirtyOverlayEntries().length);

        ColdSectionBackingSpi<BlockState> snap = offHeap.snapshotCopy();
        assertInstanceOf(GoldLeafOffHeapBlockSectionBacking.class, snap);
        assertEquals(2, slab.liveRefCount(), "Snapshot must hold its own slab lease");
        offHeap.set(3, 5, 3, Blocks.EMERALD_BLOCK.defaultBlockState());
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), snap.get(3, 5, 3), "Snapshot must be isolated from later writes");
        assertEquals(diamond, snap.get(1, 5, 1), "Snapshot must preserve pre-snapshot mutations");

        final GoldLeafDirectBlockSectionBacking.CompactionResult compacted = offHeap.compactDirtyOffThread();
        assertNotNull(compacted);
        assertNotNull(compacted.compactedBacking());
        assertEquals(diamond, compacted.compactedBacking().get(1, 5, 1));
        assertEquals(Blocks.EMERALD_BLOCK.defaultBlockState(), compacted.compactedBacking().get(3, 5, 3));

        // 7. S-002 Cleaner SMR reclamation once slab is retired and references are dropped
        slab.retire();
        offHeap = null;
        snap = null;
        for (int attempt = 0; attempt < 30 && slab.liveRefCount() > 0; attempt++) {
            System.gc();
            Thread.sleep(25L);
        }
        assertEquals(0, slab.liveRefCount(), "Cleaner SMR must release all slab leases after GC");
        assertTrue(arena.totalSlabsRecycled() >= 1L, "Retired slab must recycle cleanly to free pool");
    }

    @Test
    void bulkColdBackingAcceptsTickingAndSpecialCollidingBlocksAndUniformFactoryMatchesVanilla() {
        final int[] voxels = buildRichMixedVoxels();
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final int[] runtimeIds = encoded.paletteRuntimeIds();
        final BlockState[] palette = new BlockState[runtimeIds.length];
        for (int i = 0; i < runtimeIds.length; i++) {
            palette[i] = Block.stateById(runtimeIds[i]);
        }
        final byte[] drPayload = extractRawDeltaRoaringPayload(encoded);
        final ByteBuffer direct = ByteBuffer.allocateDirect(drPayload.length);
        direct.put(0, drPayload);
        final GoldLeafOffHeapBlockSectionBacking offHeap = GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
            null,
            direct,
            0,
            drPayload.length,
            encoded.curveId(),
            encoded.blockMode(),
            encoded.octreeMask64(),
            palette,
            runtimeIds,
            null
        );
        assertNotNull(offHeap);

        // Compute ground-truth vanilla section
        final PalettedContainer<BlockState> vanillaStates = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
        short nonEmpty = 0;
        short fluids = 0;
        short tickingFluids = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final BlockState st = Block.stateById(voxels[(y << 8) | (z << 4) | x]);
                    vanillaStates.set(x, y, z, st);
                    if (!st.isAir()) {
                        nonEmpty++;
                        if (!st.getFluidState().isEmpty()) {
                            fluids++;
                            if (st.getFluidState().isRandomlyTicking()) {
                                tickingFluids++;
                            }
                        }
                    }
                }
            }
        }
        final LevelChunkSection vanillaSection = new LevelChunkSection(vanillaStates, uniformBiomes());

        // Install off-heap cold backing directly into an empty LevelChunkSection
        final PalettedContainer<BlockState> coldStates = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
        final LevelChunkSection coldSection = new LevelChunkSection(coldStates, uniformBiomes());
        final boolean installed = coldSection.paper$installBulkColdBacking(
            offHeap,
            palette,
            nonEmpty,
            fluids,
            tickingFluids
        );
        assertTrue(installed, "paper$installBulkColdBacking must accept GRASS_BLOCK, LAVA, ICE, and OAK_FENCE");
        assertSame(offHeap, coldSection.getStates().paper$getColdBacking(), "Section must remain cold-backed");
        assertEquals(vanillaSection.hasOnlyAir(), coldSection.hasOnlyAir());
        assertEquals(vanillaSection.hasFluid(), coldSection.hasFluid());
        assertEquals(vanillaSection.isRandomlyTicking(), coldSection.isRandomlyTicking());
        assertEquals(vanillaSection.isRandomlyTickingBlocks(), coldSection.isRandomlyTickingBlocks());
        assertEquals(vanillaSection.isRandomlyTickingFluids(), coldSection.isRandomlyTickingFluids());
        assertEquals(vanillaSection.moonrise$hasSpecialCollidingBlocks(), coldSection.moonrise$hasSpecialCollidingBlocks());

        final Set<Short> vanillaTickSet = shortListToSet(vanillaSection.moonrise$getTickingBlockList());
        final Set<Short> coldTickSet = shortListToSet(coldSection.moonrise$getTickingBlockList());
        assertFalse(vanillaTickSet.isEmpty());
        assertEquals(vanillaTickSet, coldTickSet, "Ticking block coordinate list must match vanilla recalcBlockCounts()");

        // Verify O(1) paper$createUniform parity across air, solid, fluid, ticking, and special-colliding states
        final BlockState[] uniformCases = {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.LAVA.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.OAK_FENCE.defaultBlockState()
        };
        for (final BlockState uniformState : uniformCases) {
            final PalettedContainer<BlockState> s1 = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            s1.paper$installUniform(uniformState);
            final LevelChunkSection refUniform = new LevelChunkSection(s1, uniformBiomes());

            final PalettedContainer<BlockState> s2 = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            s2.paper$installUniform(uniformState);
            final LevelChunkSection fastUniform = LevelChunkSection.paper$createUniform(s2, uniformBiomes(), uniformState);

            assertEquals(refUniform.hasOnlyAir(), fastUniform.hasOnlyAir(), "hasOnlyAir for " + uniformState);
            assertEquals(refUniform.hasFluid(), fastUniform.hasFluid(), "hasFluid for " + uniformState);
            assertEquals(refUniform.isRandomlyTicking(), fastUniform.isRandomlyTicking(), "isRandomlyTicking for " + uniformState);
            assertEquals(refUniform.isRandomlyTickingBlocks(), fastUniform.isRandomlyTickingBlocks(), "tickingBlocks for " + uniformState);
            assertEquals(refUniform.isRandomlyTickingFluids(), fastUniform.isRandomlyTickingFluids(), "tickingFluids for " + uniformState);
            assertEquals(
                refUniform.moonrise$hasSpecialCollidingBlocks(),
                fastUniform.moonrise$hasSpecialCollidingBlocks(),
                "specialColliding for " + uniformState
            );
            assertEquals(
                shortListToSet(refUniform.moonrise$getTickingBlockList()),
                shortListToSet(fastUniform.moonrise$getTickingBlockList()),
                "ticking list for " + uniformState
            );
        }
    }

    @Test
    void storageProviderSkipsPostWriteReadBackWhenZeroLcaNetSessions(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("world").resolve("region");
        Files.createDirectories(regionDir);
        final String worldId = "test:zero_client_gate";

        final GoldLeafConfig activeCfg = GoldLeafConfig.get();
        final boolean prevNativeBacking = activeCfg.storage.lcaNativeSectionBacking;
        final boolean prevLcaNet = activeCfg.network.lcaNetV1Enabled;
        final ChunkResidencySpi prevResidency = ChunkResidencySpi.get();
        final ChunkStreamInterceptor prevInterceptor = ChunkStreamInterceptor.get();

        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        storageCfg.format = "lca";
        storageCfg.lcaNativeSectionBacking = true;

        final long regHash = 0x123456789ABCDEF0L;
        final LcaChunkResidencyCache engineCache = new LcaChunkResidencyCache();
        try (
            LcaNetWireEngine engine = new LcaNetWireEngine(
                engineCache,
                LcaNetWireEngine.ALL_CAPABILITIES,
                regHash,
                64,
                null,
                null
            );
            LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(regionDir, storageCfg, worldId)
        ) {
            activeCfg.storage.lcaNativeSectionBacking = true;
            activeCfg.network.lcaNetV1Enabled = true;
            ChunkResidencySpi.register(LcaResidencyManager.global());
            ChunkStreamInterceptor.register(engine);

            assertFalse(LcaRegionStorageProvider.hasActiveLcaNetSessions());

            // 1. With 0 LCA_NET_V1 clients: async startWrite + finishWrite must do ZERO post-write read-backs
            final CompoundTag tag1 = sampleFullChunkTag(4, 5);
            final MoonriseRegionFileIO.RegionDataController.WriteData wd1 = provider.startWrite(4, 5, tag1);
            provider.finishWrite(4, 5, wd1);
            provider.flush();
            assertEquals(0L, provider.postWriteResidencyReadBacks(), "Zero post-write read-backs allowed with 0 LCA_NET_V1 clients");

            // 2. Read-time must also not populate residency cache when 0 LCA_NET_V1 clients exist
            final MoonriseRegionFileIO.RegionDataController.ReadData rd1 = provider.readData(4, 5);
            final CompoundTag loaded = provider.finishRead(4, 5, rd1);
            assertNotNull(loaded);
            final var cache = LcaResidencyManager.global().getCacheIfPresent(worldId);
            if (cache != null) {
                assertNull(
                    cache.getReadSnapshot(ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(4, 5)),
                    "Read-time residency install must be skipped with 0 LCA_NET_V1 clients"
                );
            }

            // 3. Once an LCA_NET_V1 client negotiates a session, post-write residency install activates
            final UUID playerId = UUID.randomUUID();
            final LcaNetWireEngine.HandshakePayload hs = new LcaNetWireEngine.HandshakePayload(
                LcaNetWireEngine.PROTOCOL_VERSION,
                LcaNetWireEngine.CAP_LCA_SECTION_STREAM,
                4096,
                regHash
            );
            assertTrue(engine.handleClientHandshake(playerId, hs.toBytes()).lcaStreamActive());
            assertTrue(LcaRegionStorageProvider.hasActiveLcaNetSessions());

            final CompoundTag tag2 = sampleFullChunkTag(6, 7);
            final MoonriseRegionFileIO.RegionDataController.WriteData wd2 = provider.startWrite(6, 7, tag2);
            provider.finishWrite(6, 7, wd2);
            provider.flush();
            assertEquals(1L, provider.postWriteResidencyReadBacks(), "Post-write residency install must activate with active LCA_NET_V1 client");
        } finally {
            LcaResidencyManager.global().evictWorld(worldId);
            ChunkResidencySpi.register(prevResidency);
            if (prevInterceptor != null) {
                ChunkStreamInterceptor.register(prevInterceptor);
            } else {
                ChunkStreamInterceptor.resetDefault();
            }
            activeCfg.storage.lcaNativeSectionBacking = prevNativeBacking;
            activeCfg.network.lcaNetV1Enabled = prevLcaNet;
        }
    }

    @Test
    void liveGpuExecuteCompactToActiveSlabZeroCopyAndBitExactParity() {
        Assumptions.assumeTrue(
            GoldLeafOpenClBridge.isAvailable() && GoldLeafOpenClBridge.deviceCount() > 0,
            "OpenCL GPU required for live DMA zero-copy verification"
        );

        final int minY = -64;
        final int genDepth = 384;
        final int sectionCount = 24;
        final int batchCount = 4;

        // Sloped surface + grass top layer so we get uniform air, uniform stone, AND mixed GRASS_BLOCK sections
        final DensityFunction slopedTerrain = DensityFunctions.yClampedGradient(minY, minY + genDepth, 2.0f, -2.0f);
        final DensityFunction surfFn = DensityFunctions.constant(128.0f);
        final NoiseRouter router = new NoiseRouter(
            DensityFunctions.zero(),
            DensityFunctions.zero(),
            DensityFunctions.zero(),
            DensityFunctions.zero(),
            DensityFunctions.zero(),
            DensityFunctions.zero(),
            surfFn,
            slopedTerrain
        );
        final ConditionRule grassRule = new ConditionRule(
            new StoneDepthCondition(0, false, 0, CaveSurface.FLOOR),
            new BlockRule(Blocks.GRASS_BLOCK.defaultBlockState())
        );
        final NoiseGeneratorSettings settings = new NoiseGeneratorSettings(
            new NoiseSettings(1, 2),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            router,
            Holder.direct(new SequenceRule(List.of(grassRule))),
            List.of(),
            63,
            false,
            Optional.empty(),
            false,
            NoiseGeneratorSettings.DebugFunctions.EMPTY
        );
        final Map<ResourceKey<NormalNoise>, Holder.Reference<NormalNoise>> noiseMap = new HashMap<>();
        final net.minecraft.core.HolderOwner<NormalNoise> dummyOwner = new net.minecraft.core.HolderOwner<>() {};
        final HolderGetter<NormalNoise> emptyNoises = new HolderGetter<>() {
            @Override
            public Optional<Holder.Reference<NormalNoise>> get(final ResourceKey<NormalNoise> id) {
                final Holder.Reference<NormalNoise> ref = noiseMap.computeIfAbsent(id, k -> {
                    final Holder.Reference<NormalNoise> r = Holder.Reference.createStandAlone(dummyOwner, k);
                    try {
                        final java.lang.reflect.Method bind = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
                        bind.setAccessible(true);
                        bind.invoke(r, NormalNoise.createParity(-6, 1.0, 1.0));
                    } catch (final Exception ex) {
                        throw new RuntimeException(ex);
                    }
                    return r;
                });
                return Optional.of(ref);
            }

            @Override
            public Optional<HolderSet.Named<NormalNoise>> get(final TagKey<NormalNoise> id) {
                return Optional.empty();
            }
        };
        final RandomState randomState = RandomState.create(
            emptyNoises,
            1337L,
            false,
            Blocks.STONE.defaultBlockState(),
            63,
            router
        );
        final WorldGenerationContext wgCtx = new WorldGenerationContext(
            new FlatLevelSource(new FlatLevelGeneratorSettings(Optional.empty(), testBiomeHolder, List.of())),
            LevelHeightAccessor.create(minY, genDepth)
        ) {
            @Override
            public int getMinGenY() {
                return minY;
            }

            @Override
            public int getGenDepth() {
                return genDepth;
            }
        };

        final OpenClBackendEmitter emitter = new OpenClBackendEmitter();
        final GpuVanillaSurfaceCompiler.CompiledVanillaSurfaceProgram surfProg = GpuVanillaSurfaceCompiler.compile(
            settings,
            randomState,
            wgCtx,
            false,
            false,
            false,
            emitter,
            ConceptBackendEmitter.GpuExactArithmeticMode.INT64_Q32_FP32,
            "test_zerocopy_dma"
        );
        assertNotNull(surfProg, "CompiledVanillaSurfaceProgram must compile");

        final int[] origins = {
            0, minY, 0, 0,
            16, minY, 0, 0,
            0, minY, 16, 0,
            16, minY, 16, 0
        };
        final byte[] biomesHalo = new byte[batchCount * 36 * sectionCount * 4];
        Arrays.fill(biomesHalo, (byte) 255);
        final float[] prelimCorners = new float[batchCount * 4];
        Arrays.fill(prelimCorners, 80.0f);
        final int[] beardMeta = new int[batchCount * 2];
        final int[] beardItems = new int[8];
        final int[] carverMeta = new int[batchCount];
        Arrays.fill(carverMeta, -1);

        final byte[] flagsLegacy = new byte[batchCount];
        final int[] eventsLegacy = new int[batchCount * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS];
        final int[] countsLegacy = new int[batchCount];
        final byte[] flagsCompact = new byte[batchCount];
        final int[] eventsCompact = new int[batchCount * GpuCarverAquiferCompiler.MAX_CARVER_EVENTS];
        final int[] countsCompact = new int[batchCount];

        final CompactVanillaSurfaceWritebackBuffer legacyBuf = new CompactVanillaSurfaceWritebackBuffer(batchCount * sectionCount);
        legacyBuf.ensureCapacity(batchCount, sectionCount);
        final CompactVanillaSurfaceWritebackBuffer compactBuf = new CompactVanillaSurfaceWritebackBuffer(batchCount * sectionCount);
        compactBuf.ensureCapacity(batchCount, sectionCount);

        final int worstCaseBytes = batchCount * sectionCount * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
        final GoldLeafActivePinnedArena arena = GoldLeafActivePinnedArena.global();
        final long activatedBefore = arena.totalZeroCopySectionsActivated();

        final GoldLeafConfig activeCfg = GoldLeafConfig.get();
        final boolean prevNativeBacking = activeCfg.storage.lcaNativeSectionBacking;

        try (
            GoldLeafOpenClBridge.CompiledKernel kTerrain = GoldLeafOpenClBridge.compileFromSource(
                0, surfProg.terrainProgram().sourceCode(), surfProg.terrainProgram().kernelName(), "-cl-std=CL1.2", surfProg.terrainProgram().spilledLutWords());
            GoldLeafOpenClBridge.CompiledKernel kSurface = GoldLeafOpenClBridge.compileFromSource(
                0, surfProg.surfaceProgram().sourceCode(), surfProg.surfaceProgram().kernelName(), "-cl-std=CL1.2", surfProg.surfaceProgram().spilledLutWords());
            GoldLeafOpenClBridge.CompiledKernel kPack = GoldLeafOpenClBridge.compileFromSource(
                0, surfProg.packProgram().sourceCode(), surfProg.packProgram().kernelName(), "-cl-std=CL1.2", surfProg.packProgram().spilledLutWords());
            GoldLeafOpenClBridge.VramStageProgram vramProg = GoldLeafOpenClBridge.createVramStageProgram(
                0,
                new int[] {
                    GoldLeafOpenClBridge.STAGE_TERRAIN_FILL,
                    GoldLeafOpenClBridge.STAGE_SURFACE_RULES,
                    GoldLeafOpenClBridge.STAGE_PACK_SECTIONS_U8
                },
                new GoldLeafOpenClBridge.CompiledKernel[] { kTerrain, kSurface, kPack }
            )
        ) {
            activeCfg.storage.lcaNativeSectionBacking = true;
            assertNotNull(vramProg, "VramStageProgram must build");

            // 1. Reference legacy non-compact dispatch
            final int legacyErr = kTerrain.dispatchVanillaSurfaceU8Batch(
                kSurface, kPack, null, null, null,
                origins, biomesHalo, prelimCorners, beardMeta, beardItems, 0,
                carverMeta, null, 0, 12, minY + 1, minY + genDepth - 8,
                batchCount, sectionCount, 63, -54, minY, 0L,
                legacyBuf.voxelsDirectBuffer(), legacyBuf.metaDirectBuffer(), legacyBuf.heightmapsDirectBuffer(),
                flagsLegacy, eventsLegacy, countsLegacy, null
            );
            assertEquals(0, legacyErr, "Legacy dispatch must succeed");
            legacyBuf.setGpuHeightmapsValid(true);

            // 2. True zero-copy variable-length compact DMA directly into active OpenCL-pinned slab
            final GoldLeafActivePinnedArena.ActiveSlab activeSlab = arena.checkoutWriterSlab(0, worstCaseBytes);
            final int[] outStreamBytes1 = new int[1];
            final long[] timings = new long[2];
            try {
                assertTrue(activeSlab.isPinned(), "OpenCL device 0 active slab must be pinned host memory");
                final int waveOffset = activeSlab.bumpCursor();
                final int compactErr = vramProg.executeCompactToActiveSlab(
                    origins, biomesHalo, prelimCorners, beardMeta, beardItems, 0,
                    carverMeta, null, 0, 12, minY + 1, minY + genDepth - 8,
                    batchCount, sectionCount, 63, -54, minY, 0L,
                    activeSlab.buffer(), waveOffset, activeSlab.remaining(),
                    compactBuf.streamIndexDirectBuffer(), outStreamBytes1,
                    compactBuf.metaDirectBuffer(), compactBuf.heightmapsDirectBuffer(),
                    flagsCompact, eventsCompact, countsCompact,
                    null, null, null, null, timings
                );
                assertEquals(0, compactErr, "Compact active-slab DMA dispatch must succeed");
                final int actualStreamBytes = outStreamBytes1[0];
                assertTrue(actualStreamBytes > 0, "Compact stream must contain non-uniform surface sections");
                assertTrue(
                    actualStreamBytes < worstCaseBytes / 3,
                    "Compact PCIe stream (" + actualStreamBytes + " B) must be < 1/3 of uncompacted " + worstCaseBytes + " B"
                );
                activeSlab.commitBytes(actualStreamBytes);
                arena.recordWaveDmaTelemetry(actualStreamBytes, worstCaseBytes);
                compactBuf.bindActiveSlab(activeSlab, waveOffset, actualStreamBytes);
                compactBuf.setGpuHeightmapsValid(true);
            } finally {
                arena.returnWriterSlab(activeSlab);
            }

            // 3. Apply both buffers to ProtoChunks and verify bit-exact 393,216-voxel parity + zero-copy activation
            final LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(minY, genDepth);
            int offHeapAttachedSections = 0;
            int tickingOffHeapSections = 0;
            try {
                for (int b = 0; b < batchCount; b++) {
                    final ChunkPos pos = new ChunkPos(origins[b * 4] >> 4, origins[b * 4 + 2] >> 4);
                    final LevelChunkSection[] legacySecs = new LevelChunkSection[sectionCount];
                    final LevelChunkSection[] compactSecs = new LevelChunkSection[sectionCount];
                    for (int s = 0; s < sectionCount; s++) {
                        legacySecs[s] = new LevelChunkSection(
                            new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy),
                            uniformBiomes()
                        );
                        compactSecs[s] = new LevelChunkSection(
                            new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy),
                            uniformBiomes()
                        );
                    }
                    final ProtoChunk legacyChunk = new ProtoChunk(
                        pos, UpgradeData.EMPTY, legacySecs,
                        new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                        new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                        heightAccessor, null, null
                    );
                    final ProtoChunk compactChunk = new ProtoChunk(
                        pos, UpgradeData.EMPTY, compactSecs,
                        new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                        new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                        heightAccessor, null, null
                    );

                    CompactVanillaSurfaceWritebackApplier.applyToChunk(
                        legacyChunk, legacyBuf, b, 0, sectionCount, surfProg.blockPalette(), true
                    );
                    CompactVanillaSurfaceWritebackApplier.applyToChunk(
                        compactChunk, compactBuf, b, 0, sectionCount, surfProg.blockPalette(), true
                    );

                    for (int s = 0; s < sectionCount; s++) {
                        final LevelChunkSection ls = legacyChunk.getSection(s);
                        final LevelChunkSection cs = compactChunk.getSection(s);
                        if (cs.getStates().paper$getColdBacking() instanceof GoldLeafOffHeapBlockSectionBacking oh) {
                            offHeapAttachedSections++;
                            assertSame(activeSlab, oh.activeSlab(), "Zero-copy section must reference the exact DMA active slab");
                            if (cs.isRandomlyTickingBlocks()) {
                                tickingOffHeapSections++;
                            }
                        }
                        assertEquals(ls.hasOnlyAir(), cs.hasOnlyAir(), "hasOnlyAir mismatch chunk=" + b + " sec=" + s);
                        assertEquals(ls.isRandomlyTickingBlocks(), cs.isRandomlyTickingBlocks(), "ticking mismatch chunk=" + b + " sec=" + s);
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                for (int x = 0; x < 16; x++) {
                                    assertEquals(
                                        ls.getBlockState(x, y, z),
                                        cs.getBlockState(x, y, z),
                                        "Voxel mismatch chunk=" + b + " sec=" + s + " (" + x + "," + y + "," + z + ")"
                                    );
                                }
                            }
                        }
                    }
                }
            } finally {
                compactBuf.clearActiveSlab();
            }
            assertTrue(offHeapAttachedSections > 0, "Must activate at least one zero-copy off-heap Mode A section");
            assertTrue(tickingOffHeapSections > 0, "GRASS_BLOCK surface section must remain off-heap cold-backed with ticking list populated");
            assertTrue(
                arena.totalZeroCopySectionsActivated() > activatedBefore,
                "Arena zero-copy activation telemetry must increment"
            );
        } finally {
            activeCfg.storage.lcaNativeSectionBacking = prevNativeBacking;
        }
    }

    @Test
    void symmetricZeroCopyGatherWriteAndOffHeapReloadParityAndZeroPinLeaks(
        final @TempDir Path tempDir
    ) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        final BlockState gold = Blocks.GOLD_BLOCK.defaultBlockState();
        final BlockState diamond = Blocks.DIAMOND_BLOCK.defaultBlockState();

        // Build two realistic 4,096-voxel sections:
        //   sec 4 (y=0): clean Delta-Roaring off-heap GPU slab section
        //   sec 5 (y=1): dirty off-heap GPU slab section (mutated after activation -> compacted off-lock)
        final int[] cleanVoxels = new int[4096];
        final int[] dirtyBaseVoxels = new int[4096];
        final int airId = Block.getId(air);
        final int stoneId = Block.getId(stone);
        final int dirtId = Block.getId(dirt);
        final int grassId = Block.getId(grass);
        final int goldId = Block.getId(gold);
        final int diamondId = Block.getId(diamond);

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    if (y < 8) {
                        cleanVoxels[yzx] = stoneId;
                        dirtyBaseVoxels[yzx] = stoneId;
                    } else if (y < 10) {
                        cleanVoxels[yzx] = dirtId;
                        dirtyBaseVoxels[yzx] = dirtId;
                    } else if (y == 10) {
                        cleanVoxels[yzx] = grassId;
                        dirtyBaseVoxels[yzx] = grassId;
                    } else {
                        cleanVoxels[yzx] = airId;
                        dirtyBaseVoxels[yzx] = airId;
                    }
                }
            }
        }

        final LcaBlockSection encodedClean = LcaBlockSection.encodeFromRuntimeVoxels(cleanVoxels);
        final LcaBlockSection encodedDirtyBase = LcaBlockSection.encodeFromRuntimeVoxels(dirtyBaseVoxels);
        assertNotNull(encodedClean);
        assertNotNull(encodedDirtyBase);

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(4 * 1024 * 1024, 16L * 1024L * 1024L, 2);
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, 65536);
        final int cleanOff;
        final int cleanLen;
        final int dirtyOff;
        final int dirtyLen;
        try {
            final byte[] cleanWire = encodedClean.toWireSectionFrameBytes();
            cleanLen = encodedClean.payloadByteLength();
            cleanOff = slab.commitBytes(cleanLen);
            slab.buffer().put(cleanOff, cleanWire, cleanWire.length - cleanLen, cleanLen);

            final byte[] dirtyWire = encodedDirtyBase.toWireSectionFrameBytes();
            dirtyLen = encodedDirtyBase.payloadByteLength();
            dirtyOff = slab.commitBytes(dirtyLen);
            slab.buffer().put(dirtyOff, dirtyWire, dirtyWire.length - dirtyLen, dirtyLen);
        } finally {
            arena.returnWriterSlab(slab);
        }

        final BlockState[] cleanPal = new BlockState[encodedClean.paletteRuntimeIds().length];
        for (int i = 0; i < cleanPal.length; i++) {
            cleanPal[i] = Block.stateById(encodedClean.paletteRuntimeIds()[i]);
        }
        final BlockState[] dirtyPal = new BlockState[encodedDirtyBase.paletteRuntimeIds().length];
        for (int i = 0; i < dirtyPal.length; i++) {
            dirtyPal[i] = Block.stateById(encodedDirtyBase.paletteRuntimeIds()[i]);
        }

        final GoldLeafOffHeapBlockSectionBacking cleanBacking =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                slab,
                slab.buffer(),
                cleanOff,
                cleanLen,
                encodedClean.curveId(),
                encodedClean.blockMode(),
                encodedClean.octreeMask64(),
                cleanPal,
                encodedClean.paletteRuntimeIds(),
                "test:overworld"
            );
        final GoldLeafOffHeapBlockSectionBacking dirtyBacking =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                slab,
                slab.buffer(),
                dirtyOff,
                dirtyLen,
                encodedDirtyBase.curveId(),
                encodedDirtyBase.blockMode(),
                encodedDirtyBase.octreeMask64(),
                dirtyPal,
                encodedDirtyBase.paletteRuntimeIds(),
                "test:overworld"
            );
        assertNotNull(cleanBacking);
        assertNotNull(dirtyBacking);
        assertFalse(cleanBacking.isDiskReadBacked());

        // Mutate dirtyBacking in-place to verify off-lock dirty compaction
        final int[] expectedDirtyVoxels = dirtyBaseVoxels.clone();
        dirtyBacking.set(3, 12, 5, gold);
        expectedDirtyVoxels[(12 << 8) | (5 << 4) | 3] = goldId;
        dirtyBacking.set(14, 15, 1, diamond);
        expectedDirtyVoxels[(15 << 8) | (1 << 4) | 14] = diamondId;
        assertEquals(2, dirtyBacking.dirtyCount());

        final int baselineRefs = slab.liveRefCount();
        assertTrue(baselineRefs >= 2, "Two live section backings must hold slab leases");

        // Dynamic declarative prioritized dictionary: register observed states + a custom datapack biome
        final GoldLeafPrioritizedLcaDictionary prioDict = GoldLeafPrioritizedLcaDictionary.get();
        final int customBiomeDictId = prioDict.getOrRegisterBiomeDictId("custom_datapack:amber_valley");
        assertTrue(customBiomeDictId > 0, "Custom datapack biome must register dynamically without hardcoded lists");

        GoldLeafOffHeapBlockSectionBacking.resetMaterializedCopiesForTest();
        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        storageCfg.lcaNativeSectionBacking = true;

        try (LcaRegionStorageProvider writerProvider = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            final int sectionCount = 24;
            final String[][] blockPalettes = new String[sectionCount][];
            final LcaBlockSection.DirectSectionRef[] offHeapLca =
                new LcaBlockSection.DirectSectionRef[sectionCount];
            final LcaBlockSection[] preEncodedLca = new LcaBlockSection[sectionCount];
            final int[][] preResolvedDictIds = new int[sectionCount][];
            final int[][] preResolvedBiomeDictIds = new int[sectionCount][];

            // Clean off-heap section -> zero-copy DirectSectionRef + I/O pin
            assertTrue(cleanBacking.tryPinForGatherWrite(), "Clean off-heap GPU slab must pin for gather write");
            assertEquals(baselineRefs + 1, slab.liveRefCount(), "Gather-write pin must increment slab liveRefs");
            offHeapLca[4] = cleanBacking.toDirectSectionRef();
            preResolvedDictIds[4] = prioDict.tryResolveBlockPaletteDictIds(cleanBacking.paletteRuntimeIds());
            assertNotNull(preResolvedDictIds[4], "Dynamic prioritized dict must resolve clean section IDs");
            preResolvedBiomeDictIds[4] = new int[] {customBiomeDictId};

            // Dirty off-heap section -> compact off-lock once
            final GoldLeafDirectBlockSectionBacking.CompactionResult compacted = dirtyBacking.compactDirtyOffThread();
            assertNotNull(compacted);
            assertNotNull(compacted.compactedBacking());
            preEncodedLca[5] = compacted.compactedBacking().baseSection();
            preResolvedDictIds[5] = prioDict.tryResolveBlockPaletteDictIds(compacted.compactedBacking().palette());
            assertNotNull(preResolvedDictIds[5]);
            preResolvedBiomeDictIds[5] = new int[] {customBiomeDictId};

            // Sync dynamic dictionary snapshot after resolving section palettes (mirrors LcaRegionStorageProvider)
            prioDict.syncTo(writerProvider.delegate(), -1);

            final java.util.concurrent.atomic.AtomicBoolean pinReleased = new java.util.concurrent.atomic.AtomicBoolean();
            writerProvider.delegate().writeFreshChunkDirectOffHeap(
                2,
                3,
                4189,
                100L,
                200L,
                "minecraft:full",
                blockPalettes,
                offHeapLca,
                preEncodedLca,
                null,
                null,
                preResolvedDictIds,
                null,
                null,
                null,
                null,
                preResolvedBiomeDictIds,
                null,
                null,
                null,
                null,
                () -> {
                    if (pinReleased.compareAndSet(false, true)) {
                        cleanBacking.releaseGatherWritePin();
                    }
                }
            );
            writerProvider.flush();
            assertTrue(pinReleased.get(), "onFlushComplete must fire and release gather-write slab pin");
            assertEquals(baselineRefs, slab.liveRefCount(), "Gather-write I/O pin must not leak (S-002)");
            assertEquals(
                0L,
                GoldLeafOffHeapBlockSectionBacking.totalMaterializedCopiesForTest(),
                "Clean off-heap section gather write must perform ZERO toMaterializedLcaSection() copies"
            );
        }

        // Reopen fresh provider and verify straight-to-memory off-heap reload (0 chunk/section byte[] copy, 0 recalcBlockCounts)
        final long heapCopiesBefore = LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies();
        try (LcaRegionStorageProvider readerProvider = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            final LcaRegionReader.DirectOffHeapChunkView view = readerProvider.delegate().readDirectOffHeapChunkView(
                2, 3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(view, "Freshly written uncompressed Mode A chunk must open via readDirectOffHeapChunkView");
            view.bind();
            assertTrue(view.isBoundDirectlyOffHeap(), "DirectOffHeapChunkView must bind directly off-heap");
            assertEquals(
                heapCopiesBefore,
                LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies(),
                "Direct off-heap reload must perform ZERO full-chunk heap staging copies"
            );
            assertNotNull(view.directMeta());
            assertTrue(
                view.directMeta().biomeKeys().contains("custom_datapack:amber_valley"),
                "Custom datapack biome must survive dynamic dictSegments round-trip"
            );

            // Clean section reload parity + zero recalcBlockCounts() verification
            final LcaBlockSection.OffHeapSectionSlice cleanSlice = view.trySliceOffHeapSection(4);
            assertNotNull(cleanSlice);
            final GoldLeafOffHeapBlockSectionBacking reloadedClean =
                GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(cleanSlice, "test:overworld");
            assertNotNull(reloadedClean);
            assertTrue(reloadedClean.isDiskReadBacked(), "Disk-reloaded backing must be disk-read backed");

            final GoldLeafOffHeapBlockSectionBacking.SectionBlockCounts cleanPreCounts =
                reloadedClean.computePrecomputedSectionBlockCounts();
            assertNotNull(cleanPreCounts, "Disk-reloaded slice must supply O(paletteSize) precomputed counts");
            final PalettedContainer<BlockState> fastCleanBlocks =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            fastCleanBlocks.paper$attachColdBacking(reloadedClean, Blocks.AIR.defaultBlockState());
            final long recalcBefore = LevelChunkSection.paper$recalcBlockCountsCalls();
            final long fastConstructsBefore = LevelChunkSection.paper$coldBackedFastConstructs();
            final LevelChunkSection fastCleanSection = LevelChunkSection.paper$createColdBacked(
                fastCleanBlocks,
                uniformBiomes(),
                cleanPreCounts.nonEmptyBlockCount(),
                cleanPreCounts.fluidCount(),
                cleanPreCounts.tickingBlockCount(),
                cleanPreCounts.tickingFluidCount(),
                cleanPreCounts.specialCollidingBlocks(),
                reloadedClean
            );
            assertEquals(
                recalcBefore,
                LevelChunkSection.paper$recalcBlockCountsCalls(),
                "paper$createColdBacked must NOT invoke recalcBlockCounts()"
            );
            assertEquals(fastConstructsBefore + 1L, LevelChunkSection.paper$coldBackedFastConstructs());

            final PalettedContainer<BlockState> refCleanBlocks =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            refCleanBlocks.paper$attachColdBacking(reloadedClean, Blocks.AIR.defaultBlockState());
            final LevelChunkSection refCleanSection = new LevelChunkSection(refCleanBlocks, uniformBiomes());
            assertEquals(refCleanSection.hasOnlyAir(), fastCleanSection.hasOnlyAir());
            assertEquals(refCleanSection.isRandomlyTickingBlocks(), fastCleanSection.isRandomlyTickingBlocks());
            assertEquals(refCleanSection.isRandomlyTickingFluids(), fastCleanSection.isRandomlyTickingFluids());
            assertEquals(refCleanSection.moonrise$hasSpecialCollidingBlocks(), fastCleanSection.moonrise$hasSpecialCollidingBlocks());
            assertEquals(
                shortListToSet(refCleanSection.moonrise$getTickingBlockList()),
                shortListToSet(fastCleanSection.moonrise$getTickingBlockList()),
                "paper$createColdBacked tickingBlocks must match recalcBlockCounts() bit-for-bit"
            );

            // Dirty-compacted section reload parity
            final LcaBlockSection.OffHeapSectionSlice dirtySlice = view.trySliceOffHeapSection(5);
            assertNotNull(dirtySlice);
            final GoldLeafOffHeapBlockSectionBacking reloadedDirty =
                GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(dirtySlice, "test:overworld");
            assertNotNull(reloadedDirty);
            assertTrue(reloadedDirty.isDiskReadBacked());

            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        final int yzx = (y << 8) | (z << 4) | x;
                        assertEquals(
                            Block.stateById(cleanVoxels[yzx]),
                            reloadedClean.get(x, y, z),
                            "Clean section off-heap reload mismatch at (" + x + "," + y + "," + z + ")"
                        );
                        assertEquals(
                            Block.stateById(expectedDirtyVoxels[yzx]),
                            reloadedDirty.get(x, y, z),
                            "Dirty-compacted section off-heap reload mismatch at (" + x + "," + y + "," + z + ")"
                        );
                    }
                }
            }
        }
    }

    @Test
    void paletteOpacityFlagsAndVerifiedNeighborEdgeSkipGateBehaveFailClosed() {
        // 1. All-opaque non-emitting section (stone + deepslate)
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int deepId = Block.getId(Blocks.DEEPSLATE.defaultBlockState());
        final int[] opaqueVoxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            opaqueVoxels[i] = (i < 3072) ? stoneId : deepId;
        }
        final LcaBlockSection opaqueEnc = LcaBlockSection.encodeFromRuntimeVoxels(opaqueVoxels);
        assertNotNull(opaqueEnc);
        final byte[] opaqueRaw = extractRawDeltaRoaringPayload(opaqueEnc);
        final ByteBuffer opaqueBuf = ByteBuffer.allocateDirect(opaqueRaw.length);
        opaqueBuf.put(0, opaqueRaw);
        final BlockState[] opaquePal = new BlockState[opaqueEnc.paletteRuntimeIds().length];
        for (int i = 0; i < opaquePal.length; i++) {
            opaquePal[i] = Block.stateById(opaqueEnc.paletteRuntimeIds()[i]);
        }
        final GoldLeafOffHeapBlockSectionBacking opaqueBacking =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                null, opaqueBuf, 0, opaqueRaw.length,
                opaqueEnc.curveId(), opaqueEnc.blockMode(), opaqueEnc.octreeMask64(),
                opaquePal, opaqueEnc.paletteRuntimeIds(), "test:opacity"
            );
        assertNotNull(opaqueBacking);
        assertTrue(opaqueBacking.isAllOpaqueNonEmitting(), "Stone+Deepslate must report allOpaqueNonEmitting");
        assertFalse(opaqueBacking.isAllTransparentNonEmitting());
        assertFalse(opaqueBacking.hasAnyLightEmitter());

        // Dirty mutation immediately invalidates O(1) opacity fast-path
        opaqueBacking.set(0, 0, 0, Blocks.GLOWSTONE.defaultBlockState());
        assertFalse(opaqueBacking.isAllOpaqueNonEmitting(), "Dirty mutation must invalidate allOpaqueNonEmitting");
        assertTrue(opaqueBacking.hasAnyLightEmitter(), "Dirty mutation must conservatively report hasAnyLightEmitter");

        // 2. Verified neighbor edge-skip gate in StarLightInterface (interior vs border vs dirty neighbor)
        final net.minecraft.world.level.LevelHeightAccessor heightAccessor =
            net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        final Strategy<Holder<Biome>> testBiomeStrategy = Strategy.createForBiomes(new net.minecraft.core.IdMap<Holder<Biome>>() {
            @Override
            public int getId(final Holder<Biome> value) {
                return 0;
            }

            @Override
            public Holder<Biome> byId(final int id) {
                return testBiomeHolder;
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public java.util.Iterator<Holder<Biome>> iterator() {
                return List.of(testBiomeHolder).iterator();
            }
        });
        final net.minecraft.world.level.chunk.PalettedContainerFactory testFactory =
            new net.minecraft.world.level.chunk.PalettedContainerFactory(
                blockStrategy,
                Blocks.AIR.defaultBlockState(),
                null,
                testBiomeStrategy,
                testBiomeHolder,
                null,
                null
            );
        final Map<Long, net.minecraft.world.level.chunk.ChunkAccess> grid = new HashMap<>();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                final net.minecraft.world.level.chunk.ProtoChunk pc = new net.minecraft.world.level.chunk.ProtoChunk(
                    new net.minecraft.world.level.ChunkPos(dx, dz),
                    net.minecraft.world.level.chunk.UpgradeData.EMPTY,
                    heightAccessor,
                    testFactory,
                    null
                );
                pc.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.FULL);
                pc.setLightCorrect(true);
                pc.tryMarkSaved();
                grid.put((((long) dx) << 32) | (dz & 0xFFFFFFFFL), pc);
            }
        }
        final net.minecraft.world.level.chunk.LightChunkGetter getter = new net.minecraft.world.level.chunk.LightChunkGetter() {
            @Override
            public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(final int cx, final int cz) {
                return grid.get((((long) cx) << 32) | (cz & 0xFFFFFFFFL));
            }

            @Override
            public net.minecraft.world.level.BlockGetter getLevel() {
                return heightAccessor instanceof net.minecraft.world.level.BlockGetter bg ? bg : null;
            }
        };
        final ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface starLight =
            new ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface(getter, false, false, null);
        final net.minecraft.world.level.chunk.ChunkAccess center = grid.get(0L);
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Clean FULL chunk surrounded by 8 clean FULL light-correct neighbors may skip redundant checkChunkEdges"
        );

        // Mutated neighbor (unsaved) must force full checkChunkEdges
        final net.minecraft.world.level.chunk.ChunkAccess east = grid.get(1L << 32);
        east.markUnsaved();
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Unsaved/mutated neighbor must disable edge-skip fast path"
        );
        east.tryMarkSaved();
        assertTrue(starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0));

        // Unlit neighbor must force full checkChunkEdges
        east.setLightCorrect(false);
        assertFalse(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Unlit neighbor must disable edge-skip fast path"
        );
        east.setLightCorrect(true);
        east.tryMarkSaved();

        // Moving-frontier border chunk (missing/unloaded neighbor) may skip when loaded neighbors are clean FULL (ADR-032 Stage 2)
        grid.remove((((long) -1) << 32) | 1L);
        assertTrue(
            starLight.goldleaf$canSkipReloadEdgeCheck(center, 0, 0),
            "Moving-frontier chunk with unloaded neighbor and clean loaded neighbors may skip checkChunkEdges"
        );
    }

    @Test
    void testColumnarTicksAndEmptyStructuresBypassFastNbt(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        java.nio.file.Files.createDirectories(regionDir);
        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        storageCfg.lcaNativeSectionBacking = true;

        final byte[] tail = io.github.dailystruggle.anvil.LcaRegionWriter.encodeCompactResidualTailV3(
            7, 8,
            true, true, true,
            ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_LIGHT_VERSION,
            -1, -1, -1,
            null, null,
            new String[] {"minecraft:sand"},
            new int[] {7 * 16 + 3}, new int[] {64}, new int[] {8 * 16 + 5},
            new int[] {4}, new int[] {0},
            new String[] {"minecraft:water"},
            new int[] {7 * 16 + 4}, new int[] {63}, new int[] {8 * 16 + 6},
            new int[] {5}, new int[] {-1},
            new short[][] {null, new short[] {12, 345}},
            null,
            null
        );

        final int[] voxels = new int[4096];
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 13 == 0) ? dirtId : stoneId;
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final GoldLeafPrioritizedLcaDictionary prioDict = GoldLeafPrioritizedLcaDictionary.get();
        final int[] preDictIds = prioDict.tryResolveBlockPaletteDictIds(encoded.paletteRuntimeIds());
        assertNotNull(preDictIds);

        try (LcaRegionStorageProvider writer = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            prioDict.syncTo(writer.delegate(), -1);
            final LcaBlockSection[] preLca = new LcaBlockSection[24];
            final int[][] preIds = new int[24][];
            preLca[4] = encoded;
            preIds[4] = preDictIds;
            writer.delegate().writeFreshChunkDirectOffHeap(
                7, 8, net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version(),
                50L, 10L, "minecraft:full",
                new String[24][], null, preLca, null, null, preIds,
                null, null, null, null, null, null, null, null,
                tail, null
            );
            writer.delegate().flush();
        }

        try (LcaRegionStorageProvider reader = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            final var view = reader.delegate().readDirectOffHeapChunkView(
                7, 8, dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(view);
            view.bind();
            final var meta = view.directMeta();
            assertNotNull(meta);
            assertFalse(meta.hasResidualNbt(), "Columnar ticks + sparse PostProcessing + empty structures must not emit residual NBT");
            assertTrue(meta.hasIsLightOn(), "Lit FULL chunk must carry isLightOn in bpFlags without residual NBT");
            assertTrue(meta.hasStarlightVersion());
            assertEquals(
                ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_LIGHT_VERSION,
                meta.starlightLightVersion()
            );
            assertNotNull(meta.blockTicks());
            assertEquals(1, meta.blockTicks().size());
            assertEquals("minecraft:sand", meta.blockTicks().uniqueIds()[meta.blockTicks().idOrds()[0]]);
            assertNotNull(meta.fluidTicks());
            assertEquals(1, meta.fluidTicks().size());
            assertEquals("minecraft:water", meta.fluidTicks().uniqueIds()[meta.fluidTicks().idOrds()[0]]);
            assertNotNull(meta.sparsePostProcessing());
            assertEquals(2, meta.sparsePostProcessing().length);
            assertArrayEquals(new short[] {12, 345}, meta.sparsePostProcessing()[1]);
        }
    }

    @Test
    void testNonEmptyStructuresBindDirectlyWithoutFastNbt(@TempDir final Path tempDir) throws Exception {
        final Path regionDir = tempDir.resolve("region");
        java.nio.file.Files.createDirectories(regionDir);
        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        storageCfg.lcaNativeSectionBacking = true;

        final CompoundTag structures = new CompoundTag();
        final CompoundTag starts = new CompoundTag();
        final CompoundTag mineshaft = new CompoundTag();
        mineshaft.putString("id", "minecraft:mineshaft");
        mineshaft.putInt("ChunkX", 9);
        mineshaft.putInt("ChunkZ", 10);
        mineshaft.putIntArray("BB", new int[] {144, 16, 160, 159, 31, 175});
        starts.put("minecraft:mineshaft", mineshaft);
        final CompoundTag refs = new CompoundTag();
        refs.putLongArray("minecraft:mineshaft", new long[] {(10L << 32) | 9L});
        structures.put("starts", starts);
        structures.put("References", refs);

        final java.io.ByteArrayOutputStream structOut = new java.io.ByteArrayOutputStream(256);
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(structOut)) {
            net.minecraft.nbt.NbtIo.write(structures, dos);
        }

        final byte[] tail = io.github.dailystruggle.anvil.LcaRegionWriter.encodeCompactResidualTailV3(
            9, 10,
            true, false, true,
            ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_LIGHT_VERSION,
            -1, -1, -1,
            null, null,
            null, null, null, null, null, null,
            null, null, null, null, null, null,
            null,
            structOut.toByteArray(),
            null
        );

        final int[] voxels = new int[4096];
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 17 == 0) ? dirtId : stoneId;
        }
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final GoldLeafPrioritizedLcaDictionary prioDict = GoldLeafPrioritizedLcaDictionary.get();
        final int[] preDictIds = prioDict.tryResolveBlockPaletteDictIds(encoded.paletteRuntimeIds());
        assertNotNull(preDictIds);

        try (LcaRegionStorageProvider writer = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            prioDict.syncTo(writer.delegate(), -1);
            final LcaBlockSection[] preLca = new LcaBlockSection[24];
            final int[][] preIds = new int[24][];
            preLca[4] = encoded;
            preIds[4] = preDictIds;
            writer.delegate().writeFreshChunkDirectOffHeap(
                9, 10, net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version(),
                75L, 20L, "minecraft:full",
                new String[24][], null, preLca, null, null, preIds,
                null, null, null, null, null, null, null, null,
                tail, null
            );
            writer.delegate().flush();
        }

        try (LcaRegionStorageProvider reader = LcaRegionStorageProvider.open(regionDir, storageCfg, "test:overworld")) {
            final var view = reader.delegate().readDirectOffHeapChunkView(
                9, 10, dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(view);
            view.bind();
            final var meta = view.directMeta();
            assertNotNull(meta);
            assertFalse(meta.hasResidualNbt(), "Non-empty v3 dict structures must not synthesize residual NBT");
            assertTrue(meta.hasDictStructures());
            final CompoundTag decoded = meta.decodeDictStructures(
                dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer.mojangNbtBuilder()
            );
            assertEquals(structures, decoded, "Direct-decoded structures CompoundTag must match original bit-for-bit");
        }
    }

    @Test
    void testAlternatingBorderReadsPromoteReadCache() {
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int[] voxelsA = new int[4096];
        final int[] voxelsB = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxelsA[i] = (i % 5 == 0) ? dirtId : stoneId;
            voxelsB[i] = (i % 7 == 0) ? airId : stoneId;
        }
        final LcaBlockSection secA = LcaBlockSection.encodeFromRuntimeVoxels(voxelsA);
        final LcaBlockSection secB = LcaBlockSection.encodeFromRuntimeVoxels(voxelsB);
        assertNotNull(secA);
        assertNotNull(secB);
        final int maxId = Math.max(stoneId, Math.max(dirtId, airId));
        final int[] identityPal = new int[maxId + 1];
        for (int i = 0; i <= maxId; i++) {
            identityPal[i] = i;
        }
        final byte[] rawA = secA.toWireSectionFrameBytes();
        final byte[] rawB = secB.toWireSectionFrameBytes();
        final java.nio.ByteBuffer bufA = java.nio.ByteBuffer.allocateDirect(rawA.length);
        bufA.put(rawA).flip();
        final java.nio.ByteBuffer bufB = java.nio.ByteBuffer.allocateDirect(rawB.length);
        bufB.put(rawB).flip();
        final LcaBlockSection.OffHeapSectionSlice sliceA =
            LcaBlockSection.trySliceOffHeapFromBuffer(bufA, 0, rawA.length, identityPal);
        final LcaBlockSection.OffHeapSectionSlice sliceB =
            LcaBlockSection.trySliceOffHeapFromBuffer(bufB, 0, rawB.length, identityPal);
        assertNotNull(sliceA);
        assertNotNull(sliceB);
        final GoldLeafOffHeapBlockSectionBacking backingA =
            GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(sliceA, "test:overworld");
        final GoldLeafOffHeapBlockSectionBacking backingB =
            GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(sliceB, "test:overworld");
        assertNotNull(backingA);
        assertNotNull(backingB);

        // Simulate Starlight checkChunkEdge strictly alternating reads across curr/neighbour border planes.
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                final int idxA = (y << 8) | (z << 4) | 15;
                final int idxB = (y << 8) | (z << 4);
                assertEquals(Block.stateById(voxelsA[idxA]), backingA.get(15, y, z));
                assertEquals(Block.stateById(voxelsB[idxB]), backingB.get(0, y, z));
            }
        }
    }

    @Test
    void testLevelChunkSectionLightOpacityHintAndMutationInvalidation() {
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState deepslate = Blocks.DEEPSLATE.defaultBlockState();
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState glass = Blocks.GLASS.defaultBlockState();
        final BlockState torch = Blocks.TORCH.defaultBlockState();
        final int stoneId = Block.getId(stone);
        final int deepslateId = Block.getId(deepslate);
        final int airId = Block.getId(air);
        final int glassId = Block.getId(glass);
        final int torchId = Block.getId(torch);
        final int maxId = Math.max(Math.max(stoneId, deepslateId), Math.max(glassId, torchId));
        final int[] identityPal = new int[maxId + 1];
        for (int i = 0; i <= maxId; i++) {
            identityPal[i] = i;
        }

        final PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
            Holder.direct(null),
            Strategy.createForBiomes(new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(final Holder<Biome> value) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(final int id) {
                    return Holder.direct(null);
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return java.util.Collections.emptyIterator();
                }
            }),
            null
        );

        // 1. Uniform sections: STONE -> all-opaque (1), AIR -> all-transparent (2), TORCH -> mixed (0)
        final PalettedContainer<BlockState> uStoneBlocks = new PalettedContainer<>(stone, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
        final LevelChunkSection uStone = LevelChunkSection.paper$createUniform(uStoneBlocks, biomes, stone);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, uStone.goldleaf$lightOpacityHint());
        uStone.setBlockState(0, 0, 0, air, false);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, uStone.goldleaf$lightOpacityHint(),
            "Mutating a uniform section via setBlockState must invalidate lightOpacityHint to MIXED");

        final PalettedContainer<BlockState> uAirBlocks = new PalettedContainer<>(air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
        final LevelChunkSection uAir = LevelChunkSection.paper$createUniform(uAirBlocks, biomes, air);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, uAir.goldleaf$lightOpacityHint());

        final PalettedContainer<BlockState> uTorchBlocks = new PalettedContainer<>(torch, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
        final LevelChunkSection uTorch = LevelChunkSection.paper$createUniform(uTorchBlocks, biomes, torch);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, uTorch.goldleaf$lightOpacityHint());

        // 2. Cold-backed all-opaque non-emitting section (STONE + DEEPSLATE) -> hint = 1, invalidated on setBlockState
        final int[] opaqueVoxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            opaqueVoxels[i] = (i % 3 == 0) ? deepslateId : stoneId;
        }
        final LcaBlockSection opaqueEnc = LcaBlockSection.encodeFromRuntimeVoxels(opaqueVoxels);
        assertNotNull(opaqueEnc);
        final byte[] opaqueRaw = opaqueEnc.toWireSectionFrameBytes();
        final java.nio.ByteBuffer opaqueBuf = java.nio.ByteBuffer.allocateDirect(opaqueRaw.length);
        opaqueBuf.put(opaqueRaw).flip();
        final var opaqueSlice = LcaBlockSection.trySliceOffHeapFromBuffer(opaqueBuf, 0, opaqueRaw.length, identityPal);
        assertNotNull(opaqueSlice);
        final var opaqueBacking = GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(opaqueSlice, "test:overworld");
        assertNotNull(opaqueBacking);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, opaqueBacking.lightOpacityHint());
        final PalettedContainer<BlockState> coldOpaqueBlocks = new PalettedContainer<>(air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
        coldOpaqueBlocks.paper$attachColdBacking(opaqueBacking, air);
        final var opaqueCounts = opaqueBacking.computePrecomputedSectionBlockCounts();
        assertNotNull(opaqueCounts);
        final LevelChunkSection coldOpaqueSec = LevelChunkSection.paper$createColdBacked(
            coldOpaqueBlocks, biomes,
            opaqueCounts.nonEmptyBlockCount(), opaqueCounts.fluidCount(),
            opaqueCounts.tickingBlockCount(), opaqueCounts.tickingFluidCount(),
            opaqueCounts.specialCollidingBlocks(), opaqueBacking
        );
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, coldOpaqueSec.goldleaf$lightOpacityHint());
        coldOpaqueSec.setBlockState(1, 2, 3, torch, false);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, coldOpaqueSec.goldleaf$lightOpacityHint());
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, opaqueBacking.lightOpacityHint());

        // 3. Cold-backed all-transparent non-emitting section (AIR + GLASS) -> hint = 2
        final int[] transVoxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            transVoxels[i] = (i % 11 == 0) ? glassId : airId;
        }
        final LcaBlockSection transEnc = LcaBlockSection.encodeFromRuntimeVoxels(transVoxels);
        assertNotNull(transEnc);
        final byte[] transRaw = transEnc.toWireSectionFrameBytes();
        final java.nio.ByteBuffer transBuf = java.nio.ByteBuffer.allocateDirect(transRaw.length);
        transBuf.put(transRaw).flip();
        final var transSlice = LcaBlockSection.trySliceOffHeapFromBuffer(transBuf, 0, transRaw.length, identityPal);
        assertNotNull(transSlice);
        final var transBacking = GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(transSlice, "test:overworld");
        assertNotNull(transBacking);
        assertEquals(LevelChunkSection.LIGHT_OPACITY_HINT_ALL_TRANSPARENT_NON_EMITTING, transBacking.lightOpacityHint());

        // 4. Zero-clone shared-full SWMRNibbleArray factory
        final ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray sharedFull =
            ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray.createSharedFull(2);
        assertTrue(ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray.isSharedFullBacking(sharedFull));
        assertEquals(15, sharedFull.getVisible(0));
        assertEquals(15, sharedFull.getVisible(4095));
    }

    @Test
    void deltaRoaringRandomReadsStayO1WithoutReadCacheThrashing() {
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        final int grassId = Block.getId(Blocks.GRASS_BLOCK.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int maxId = Math.max(Math.max(airId, stoneId), Math.max(dirtId, Math.max(grassId, waterId)));
        final int[] identityPal = new int[maxId + 1];
        for (int i = 0; i < identityPal.length; i++) {
            identityPal[i] = i;
        }

        final int sectionCount = 128;
        final GoldLeafOffHeapBlockSectionBacking[] backings = new GoldLeafOffHeapBlockSectionBacking[sectionCount];
        final int[][] expectedVoxels = new int[sectionCount][4096];
        for (int s = 0; s < sectionCount; s++) {
            final int[] vox = expectedVoxels[s];
            for (int i = 0; i < 4096; i++) {
                final int y = (i >>> 8) & 15;
                if (y < 6) {
                    vox[i] = ((i + s) % 19 == 0) ? dirtId : stoneId;
                } else if (y == 6) {
                    vox[i] = ((i + s) % 7 == 0) ? waterId : grassId;
                } else {
                    vox[i] = ((i + s) % 31 == 0) ? dirtId : airId;
                }
            }
            final LcaBlockSection enc = LcaBlockSection.encodeFromRuntimeVoxels(vox);
            assertNotNull(enc);
            final byte[] raw = enc.toWireSectionFrameBytes();
            final java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(raw.length);
            direct.put(raw).flip();
            final var slice = LcaBlockSection.trySliceOffHeapFromBuffer(direct, 0, raw.length, identityPal);
            assertNotNull(slice);
            final var backing = GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice, "test:overworld");
            assertNotNull(backing);
            backings[s] = backing;
        }

        GoldLeafOffHeapBlockSectionBacking.clearThreadReadCacheForTest();

        // Passes 1..16: direct off-heap reads preserve bit-exact parity with zero ReadCache promotions
        for (int pass = 0; pass < 16; pass++) {
            for (int s = 0; s < sectionCount; s++) {
                final int idx = ((pass & 15) << 8) | (((s + pass) & 15) << 4) | ((s * 3 + pass) & 15);
                final BlockState got = backings[s].getByIndex(idx);
                assertEquals(expectedVoxels[s][idx], Block.getId(got), "Direct off-heap parity mismatch on section " + s);
            }
        }
        assertEquals(
            0L,
            GoldLeafOffHeapBlockSectionBacking.threadReadCachePromoteCountForTest(),
            "ReadCache must remain eliminated (zero promotions)"
        );

        // Full 4,096-voxel parity check on section 0
        final int[] matOrd = new int[4096];
        backings[0].materializeOrdinals(matOrd);
        final BlockState[] pal0 = backings[0].palette();
        for (int i = 0; i < 4096; i++) {
            assertEquals(expectedVoxels[0][i], Block.getId(pal0[matOrd[i]]), "materializeOrdinals mismatch at " + i);
            assertEquals(expectedVoxels[0][i], Block.getId(backings[0].getByIndex(i)), "getByIndex mismatch at " + i);
        }
    }

    @Test
    void worldgenDictionaryRegistrationDoesNotClobberPrioritizedDictOnBpNullSave(@TempDir final Path tempDir) throws Exception {
        final String worldId = "test:bpnull_reload_" + System.nanoTime();
        final Path regionDir = tempDir.resolve("region");
        java.nio.file.Files.createDirectories(regionDir);
        final GoldLeafConfig.Storage storageCfg = new GoldLeafConfig.Storage();
        final GoldLeafPrioritizedLcaDictionary prioDict = GoldLeafPrioritizedLcaDictionary.get();

        // Populate prioritized dictionary with several states so target state has dictId >= 3
        final BlockState[] seedStates = new BlockState[] {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState()
        };
        for (final BlockState st : seedStates) {
            assertTrue(prioDict.getOrRegisterBlockDictId(Block.getId(st), st) >= 0);
        }

        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int andesiteId = Block.getId(Blocks.ANDESITE.defaultBlockState());
        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = (i % 5 == 0) ? andesiteId : airId;
        }
        final LcaBlockSection modeA = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(modeA);
        final int[] preIds = prioDict.tryResolveBlockPaletteDictIds(modeA.paletteRuntimeIds());
        assertNotNull(preIds);

        try (LcaRegionStorageProvider provider = LcaRegionStorageProvider.open(regionDir, storageCfg, worldId)) {
            prioDict.syncTo(provider.delegate(), -1);
            // Simulate GPU worldgen compiler finishing after prioritized dict is already active
            LcaResidencyManager.global().registerWorldgenBlockDictionary(
                worldId,
                new String[] {"minecraft:air", "minecraft:bedrock", "minecraft:deepslate"}
            );

            final LcaBlockSection[] preLca = new LcaBlockSection[24];
            final int[][] preDictIds = new int[24][];
            preLca[0] = modeA;
            preDictIds[0] = preIds;

            // Write with bp=null (matching LcaDirectSectionSerializer fast path): must neither throw nor mis-map states
            provider.delegate().writeFreshChunkDirectOffHeap(
                1, 2, 4189, 100L, 10L, "minecraft:full",
                null, null, preLca, null, null, preDictIds,
                null, null, null,
                null, null, null,
                null, null, new byte[0], null
            );

            final LcaRegionReader.DirectOffHeapChunkView view = provider.delegate().readDirectOffHeapChunkView(
                1, 2, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(view);
            view.bind();
            final LcaBlockSection.OffHeapSectionSlice slice0 = view.trySliceOffHeapSection(0);
            assertNotNull(slice0);
            final GoldLeafOffHeapBlockSectionBacking reloaded =
                GoldLeafOffHeapBlockSectionBacking.fromDiskOffHeapSlice(slice0, worldId);
            assertNotNull(reloaded);
            assertEquals(Blocks.ANDESITE.defaultBlockState(), reloaded.get(0, 0, 0), "Saved voxel 0 must remain minecraft:andesite");
            assertEquals(Blocks.AIR.defaultBlockState(), reloaded.get(1, 0, 0), "Saved voxel 1 must remain minecraft:air");
        } finally {
            LcaResidencyManager.global().evictWorld(worldId);
        }
    }

    @Test
    void lazyR5bReadIndexAndAtomicW2DirtyOverlayConcurrencyAndLeaseTest() throws Exception {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        final BlockState gold = Blocks.GOLD_BLOCK.defaultBlockState();
        final BlockState diamond = Blocks.DIAMOND_BLOCK.defaultBlockState();

        final int airId = Block.getId(air);
        final int stoneId = Block.getId(stone);
        final int dirtId = Block.getId(dirt);
        final int grassId = Block.getId(grass);

        final int[] voxels = new int[4096];
        Arrays.fill(voxels, airId);
        // Occupy octant 0 and octant 63, leaving middle octant (8,8,8) dominant-only
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    voxels[yzx] = ((x + y + z) % 3 == 0) ? stoneId : ((x & 1) == 0 ? dirtId : airId);
                }
            }
        }
        voxels[(15 << 8) | (15 << 4) | 15] = grassId;

        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encoded);
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final int payloadLen = encoded.payloadByteLength();
        final byte[] payload = Arrays.copyOfRange(wireFrame, wireFrame.length - payloadLen, wireFrame.length);
        final int[] palIds = encoded.paletteRuntimeIds();
        final BlockState[] palStates = new BlockState[palIds.length];
        for (int i = 0; i < palIds.length; i++) {
            palStates[i] = Block.stateById(palIds[i]);
        }

        final ByteBuffer direct = ByteBuffer.allocateDirect(payload.length + 16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        direct.position(8);
        direct.put(payload);

        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                null,
                direct,
                8,
                payload.length,
                encoded.curveId(),
                encoded.blockMode(),
                encoded.octreeMask64(),
                palStates,
                palIds,
                256,
                Block::stateById,
                Block::getId,
                "test:r5b_w2"
            );
        assertNotNull(backing);

        // 1. Lazy R5b invariant: dominant-only octant query does not allocate readIndex
        assertFalse(backing.hasReadIndex(), "Unread section must keep readIndex null");
        assertEquals(air, backing.get(8, 8, 8));
        assertFalse(backing.hasReadIndex(), "Dominant-only octant read must not allocate readIndex");

        // Occupied octant read triggers lazy R5b build and matches all 4,096 voxels
        assertEquals(stone, backing.get(0, 0, 0));
        assertTrue(backing.hasReadIndex(), "Occupied octant read must lazily build R5b readIndex");
        for (int i = 0; i < 4096; i++) {
            assertEquals(voxels[i], Block.getId(backing.getByIndex(i)), "R5b parity mismatch at " + i);
        }

        // Evict readIndex and verify transparent rebuild
        backing.clearReadIndex();
        assertFalse(backing.hasReadIndex());
        assertEquals(grass, backing.get(15, 15, 15));
        assertTrue(backing.hasReadIndex());

        // 2. W2 DirtyOverlay progression: 0 -> 8 (linear) -> 32 (hash) -> 64 (hash)
        assertEquals(0, backing.dirtyOverlayCapacity());
        for (int i = 0; i < 8; i++) {
            backing.setByIndex(100 + i, gold);
            assertEquals(8, backing.dirtyOverlayCapacity(), "1..8 unique edits must stay in int[8] linear tier");
            assertEquals(i + 1, backing.dirtyCount());
        }
        // In-place overwrites in int[8] must not grow count or trigger spill
        for (int i = 0; i < 8; i++) {
            backing.setByIndex(100 + i, diamond);
            assertEquals(8, backing.dirtyOverlayCapacity());
            assertEquals(8, backing.dirtyCount());
            assertEquals(diamond, backing.getByIndex(100 + i));
        }
        // 9th unique edit spills cleanly to 32-slot hash
        backing.setByIndex(108, gold);
        assertEquals(32, backing.dirtyOverlayCapacity(), "9th unique edit must spill int[8] -> int[32]");
        assertEquals(9, backing.dirtyCount());
        assertEquals(9, backing.exportDirtyOverlayEntries().length);
        for (int i = 0; i < 8; i++) {
            assertEquals(diamond, backing.getByIndex(100 + i));
        }
        assertEquals(gold, backing.getByIndex(108));

        // 3. Concurrent lock-free reader stress across int[8] -> int[32] -> int[64] -> int[128] spill/rehash
        final GoldLeafOffHeapBlockSectionBacking stressBacking =
            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                null,
                direct,
                8,
                payload.length,
                encoded.curveId(),
                encoded.blockMode(),
                encoded.octreeMask64(),
                palStates,
                palIds,
                256,
                Block::stateById,
                Block::getId,
                "test:r5b_w2_stress"
            );
        assertNotNull(stressBacking);

        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<Throwable> readerError = new java.util.concurrent.atomic.AtomicReference<>();
        final int readerCount = 4;
        final Thread[] readers = new Thread[readerCount];
        for (int t = 0; t < readerCount; t++) {
            final int tid = t;
            readers[t] = new Thread(() -> {
                try {
                    int iter = 0;
                    while (!done.get()) {
                        final int pos = (iter * 17 + tid * 31) & 4095;
                        final BlockState st = stressBacking.getByIndex(pos);
                        final int id = Block.getId(st);
                        final int baseId = voxels[pos];
                        if (id != baseId && id != Block.getId(gold) && id != Block.getId(diamond)) {
                            throw new AssertionError("Torn/invalid state " + st + " at pos=" + pos);
                        }
                        if ((iter & 63) == 0) {
                            stressBacking.exportDirtyOverlayEntries();
                        }
                        iter++;
                    }
                } catch (final Throwable ex) {
                    readerError.compareAndSet(null, ex);
                }
            }, "w2-stress-reader-" + tid);
            readers[t].start();
        }

        try {
            for (int round = 0; round < 3; round++) {
                final BlockState target = (round & 1) == 0 ? gold : diamond;
                for (int i = 0; i < 80; i++) {
                    final int pos = (i * 37) & 4095;
                    stressBacking.setByIndex(pos, target);
                }
            }
        } finally {
            done.set(true);
            for (final Thread reader : readers) {
                reader.join(5000L);
            }
        }
        assertNull(readerError.get(), "Concurrent lock-free reader failed: " + readerError.get());
        assertEquals(80, stressBacking.dirtyCount());
        assertTrue(stressBacking.dirtyOverlayCapacity() >= 128);
        for (int i = 0; i < 80; i++) {
            final int pos = (i * 37) & 4095;
            assertEquals(gold, stressBacking.getByIndex(pos), "Final written state mismatch at pos=" + pos);
        }

        // 4. Snapshot copy independence + S-002 idempotent lease release
        final ColdSectionBackingSpi<BlockState> snap = stressBacking.snapshotCopy();
        assertInstanceOf(GoldLeafOffHeapBlockSectionBacking.class, snap);
        final GoldLeafOffHeapBlockSectionBacking snapBacking = (GoldLeafOffHeapBlockSectionBacking) snap;
        assertEquals(80, snapBacking.dirtyCount());
        stressBacking.setByIndex(0, diamond);
        assertEquals(gold, snapBacking.getByIndex(0), "Snapshot copy must be isolated from subsequent mutations");
        snapBacking.releaseSnapshotLease();
        snapBacking.releaseSnapshotLease();
    }

    @Test
    void packChunkVoxelsReadsColdBackedOceanSectionAccurately() {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState water = Blocks.WATER.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();

        // Reproduce GPU cold-backed ocean section where palette[0] is STONE (or WATER) while y=15 is AIR:
        // states.data holds SingleValuePalette(palette[0]) as a placeholder, so packChunkVoxels must read
        // from ColdSectionBackingSpi instead of states.data.
        final BlockState[] flatPalette = new BlockState[] {stone, water, air};
        final byte[] flatBytes = new byte[1024]; // 2 bits/voxel * 4096 / 8
        for (int i = 0; i < 4096; i++) {
            final int ly = (i >>> 8) & 15;
            final int ord = (ly == 15) ? 2 : (ly >= 8 ? 1 : 0); // y=15 air, y=8..14 water, y=0..7 stone
            final int bitPos = i << 1;
            flatBytes[bitPos >>> 3] |= (byte) (ord << (bitPos & 7));
        }
        final dev.leafcraft.goldleaf.storage.GoldLeafFlatBlockSectionBacking backing =
            dev.leafcraft.goldleaf.storage.GoldLeafFlatBlockSectionBacking.fromGpuPackedFlatBytes(
                flatBytes, 2, flatPalette, ~0L, null, null, -1
            );
        assertNotNull(backing);

        final PalettedContainer<BlockState> states =
            new PalettedContainer<>(stone, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
        final PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
            Holder.direct(null),
            Strategy.createForBiomes(new net.minecraft.core.IdMap<>() {
                @Override
                public int getId(final Holder<Biome> value) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(final int id) {
                    return Holder.direct(null);
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return java.util.Collections.emptyIterator();
                }
            }),
            null
        );
        final LevelChunkSection oceanSection = LevelChunkSection.paper$createColdBacked(
            states, biomes, (short) (15 * 256), (short) (7 * 256), (short) 0, (short) 0, (short) 0, backing
        );
        states.paper$attachColdBacking(backing, stone);

        final LevelChunkSection solidBelow = LevelChunkSection.paper$createUniform(
            new PalettedContainer<>(stone, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null),
            biomes,
            stone
        );
        final LevelChunkSection emptyAbove = LevelChunkSection.paper$createUniform(
            new PalettedContainer<>(air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null),
            biomes,
            air
        );
        final LevelChunkSection[] sections = new LevelChunkSection[] {solidBelow, oceanSection, emptyAbove};
        final net.minecraft.world.level.chunk.ProtoChunk chunk = new net.minecraft.world.level.chunk.ProtoChunk(
            new ChunkPos(10, 21),
            net.minecraft.world.level.chunk.UpgradeData.EMPTY,
            sections,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.level.LevelHeightAccessor() {
                @Override
                public int getHeight() {
                    return 48;
                }

                @Override
                public int getMinY() {
                    return 32;
                }
            },
            net.minecraft.world.level.chunk.PalettedContainerFactory.create(org.bukkit.support.RegistryHelper.registryAccess()),
            null
        );

        final Boolean[] emptyFlags = new Boolean[] {Boolean.FALSE, Boolean.FALSE, Boolean.TRUE};
        final GpuLightEngine.PackedLightChunk packed = GpuLightEngine.packChunkVoxels(chunk, emptyFlags);
        assertNotNull(packed);
        assertEquals(2, packed.activeSections());
        final byte[] vox = packed.voxelInfo();
        // Section 1 (oceanSection): ly=15 must be AIR (opacity 0), ly=14 WATER (opacity 1), ly=0 STONE (opacity 15)
        assertEquals(0, vox[4096 + ((15 << 8) | (8 << 4) | 8)] & 0x0F, "Cold-backed ocean top air layer must have opacity 0");
        assertEquals(1, vox[4096 + ((14 << 8) | (8 << 4) | 8)] & 0x0F, "Cold-backed ocean water layer must have opacity 1");
        assertEquals(15, vox[4096 + ((0 << 8) | (8 << 4) | 8)] & 0x0F, "Cold-backed ocean stone floor must have opacity 15");

        final io.papermc.paper.spi.PaperWorldgenSpi.PrecomputedChunkLight light =
            NativeCpuLightEngine.computeChunkLight(chunk, emptyFlags, true);
        if (light != null) {
            final byte[] sky = light.skyNibbles();
            final int sec1Base = 2048;
            final int airIdx = (15 << 8) | (8 << 4) | 8;
            final int waterIdx = (14 << 8) | (8 << 4) | 8;
            final int skyAir = (sky[sec1Base + (airIdx >>> 1)] >>> ((airIdx & 1) << 2)) & 0x0F;
            final int skyWater = (sky[sec1Base + (waterIdx >>> 1)] >>> ((waterIdx & 1) << 2)) & 0x0F;
            assertEquals(15, skyAir, "Open air above cold-backed ocean must receive skylight 15, not 14 or 0");
            assertEquals(14, skyWater, "Top water block below open air must receive skylight 14");
        }
    }

    @Test
    void concurrentOffHeapActivationAndSparseSlabEvacuationNeverObservesNullSliceView() throws Exception {
        final int[] voxels = buildRichMixedVoxels();
        final LcaBlockSection reference = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(reference);
        final int[] refRuntimeIds = reference.paletteRuntimeIds();
        final BlockState[] refPalette = new BlockState[refRuntimeIds.length];
        for (int i = 0; i < refRuntimeIds.length; i++) {
            refPalette[i] = Block.stateById(refRuntimeIds[i]);
        }
        final byte[] drPayload = extractRawDeltaRoaringPayload(reference);

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(1024 * 1024, 16 * 1024 * 1024, 4);
        final GoldLeafActivePinnedArena.ActiveSlab sourceSlab = arena.checkoutWriterSlab(-1, drPayload.length + 128);
        final int payloadOffset = 64;
        sourceSlab.buffer().put(payloadOffset, drPayload, 0, drPayload.length);
        // Pin wave read and anchor one backing before retiring sourceSlab into retiredLiveSlabs.
        sourceSlab.beginWaveRead();
        final GoldLeafOffHeapBlockSectionBacking anchor = GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
            sourceSlab,
            sourceSlab.buffer(),
            payloadOffset,
            drPayload.length,
            reference.curveId(),
            reference.blockMode(),
            reference.octreeMask64(),
            refPalette,
            refRuntimeIds,
            "test:overworld"
        );
        assertNotNull(anchor);
        sourceSlab.commitBytes(sourceSlab.remaining());
        arena.returnWriterSlab(sourceSlab);
        assertTrue(arena.retiredLiveSlabCount() >= 1, "sourceSlab must be retired and eligible for evacuation");

        final int producerThreads = 4;
        final int perThreadActivations = 250;
        final java.util.concurrent.ConcurrentLinkedQueue<GoldLeafOffHeapBlockSectionBacking> created =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.concurrent.atomic.AtomicReference<Throwable> firstError = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);

        final Thread evacThread = new Thread(() -> {
            try {
                startLatch.await();
                while (!done.get()) {
                    arena.evacuateSparseSlabs(0.99, 0L, 64, System.nanoTime() + 1_000_000_000L);
                    Thread.yield();
                }
            } catch (final Throwable t) {
                firstError.compareAndSet(null, t);
            }
        }, "test-sparse-slab-evac");

        final Thread[] producers = new Thread[producerThreads];
        for (int p = 0; p < producerThreads; p++) {
            producers[p] = new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < perThreadActivations; i++) {
                        final GoldLeafOffHeapBlockSectionBacking backing =
                            GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                                sourceSlab,
                                sourceSlab.buffer(),
                                payloadOffset,
                                drPayload.length,
                                reference.curveId(),
                                reference.blockMode(),
                                reference.octreeMask64(),
                                refPalette,
                                refRuntimeIds,
                                "test:overworld"
                            );
                        assertNotNull(backing);
                        created.add(backing);
                    }
                } catch (final Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            }, "test-offheap-producer-" + p);
        }

        evacThread.start();
        for (final Thread producer : producers) {
            producer.start();
        }
        startLatch.countDown();
        for (final Thread producer : producers) {
            producer.join(30_000L);
            assertFalse(producer.isAlive(), "Producer thread timed out");
        }
        done.set(true);
        evacThread.join(30_000L);
        assertFalse(evacThread.isAlive(), "Evacuation thread timed out");
        sourceSlab.endWaveRead();

        if (firstError.get() != null) {
            org.junit.jupiter.api.Assertions.fail("Concurrent activation + evacuation threw unexpectedly", firstError.get());
        }
        assertEquals(producerThreads * perThreadActivations, created.size());

        // Drain any remaining slices from sourceSlab and verify a second evacuation pass works on dest slabs.
        arena.evacuateSparseSlabs(0.99, 0L, producerThreads * perThreadActivations + 64, System.nanoTime() + 1_000_000_000L);
        assertTrue(arena.totalSlicesEvacuated() > 0L, "Expected sparse-slab evacuation to relocate live backings");

        final GoldLeafActivePinnedArena.ActiveSlab firstDest = anchor.activeSlab();
        assertNotNull(firstDest);
        org.junit.jupiter.api.Assertions.assertNotSame(sourceSlab, firstDest, "Anchor backing must have evacuated off sourceSlab");
        assertEquals(Block.stateById(voxels[0]), anchor.getByIndex(0));
        assertEquals(Block.stateById(voxels[4095]), anchor.getByIndex(4095));

        // Force-retire firstDest and verify anchor is still registered for a second evacuation hop.
        final GoldLeafActivePinnedArena.ActiveSlab writer = arena.checkoutWriterSlab(-1, 64);
        if (writer == firstDest) {
            writer.commitBytes(writer.remaining());
            arena.returnWriterSlab(writer);
            final GoldLeafActivePinnedArena.ActiveSlab fresh = arena.checkoutWriterSlab(-1, 64);
            arena.returnWriterSlab(fresh);
        } else {
            arena.returnWriterSlab(writer);
        }
        final int secondHop = arena.evacuateSparseSlabs(
            0.99, 0L, producerThreads * perThreadActivations + 64, System.nanoTime() + 1_000_000_000L
        );
        assertTrue(secondHop > 0 || anchor.activeSlab() != firstDest, "Evacuated backings must remain registered on destination slabs");
        assertEquals(Block.stateById(voxels[0]), anchor.getByIndex(0));
        assertEquals(Block.stateById(voxels[4095]), anchor.getByIndex(4095));
    }

    @Test
    void unifiedCpuRawU8WritebackActivatesTightFlatActiveSlabAcrossAllBitWidthsAndFailsClosed() {
        final BlockState[] palette = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.GRANITE.defaultBlockState(),
            Blocks.DIORITE.defaultBlockState(),
            Blocks.ANDESITE.defaultBlockState(),
            Blocks.TUFF.defaultBlockState(),
            Blocks.BEDROCK.defaultBlockState()
        };
        // 4 sections exercising minimal flatBits = 1 (2 states), 2 (4 states), 3 (8 states), 4 (12 states)
        // with every 4x4x4 octant (including bit 63) occupied so octreeOccupancyMask64 is negative (-1L).
        final int[] distinctCounts = new int[] { 2, 4, 8, 12 };
        final int[] expectedBits = new int[] { 1, 2, 3, 4 };
        final int[] expectedBytes = new int[] { 512, 1024, 1536, 2048 };
        final int sectionCount = distinctCounts.length;

        final CompactVanillaSurfaceWritebackBuffer rawBuf = new CompactVanillaSurfaceWritebackBuffer(sectionCount);
        rawBuf.setGpuHeightmapsValid(false);
        final ByteBuffer vox = rawBuf.voxelsDirectBuffer();
        final ByteBuffer meta = rawBuf.metaDirectBuffer();
        for (int s = 0; s < sectionCount; s++) {
            final int states = distinctCounts[s];
            final int baseOff = s * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
            int nonEmpty = 0;
            int fluids = 0;
            for (int pos12 = 0; pos12 < 4096; pos12++) {
                // Ensure pos12=0 maps to palette[1] (localId=0) and non-zero localId appears in every octant
                final int code = (pos12 == 0) ? 1 : (1 + (pos12 % states));
                vox.put(baseOff + pos12, (byte) code);
                if (code != 0) {
                    nonEmpty++;
                }
                if (code == 5) {
                    fluids++;
                }
            }
            final int mOff = s * CompactVanillaSurfaceWritebackBuffer.META_BYTES_PER_SECTION;
            meta.putShort(mOff, (short) nonEmpty);
            meta.put(mOff + 2, (byte) CompactVanillaSurfaceWritebackBuffer.MODE_RAW_U8);
            meta.put(mOff + 3, (byte) 0);
            meta.putShort(mOff + 4, (short) fluids);
            meta.putShort(mOff + 6, (short) 0);
        }

        final LevelHeightAccessor heightAccessor = new LevelHeightAccessor() {
            @Override
            public int getHeight() {
                return sectionCount * 16;
            }

            @Override
            public int getMinY() {
                return 0;
            }
        };
        final var blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final LevelChunkSection[] coldSecs = new LevelChunkSection[sectionCount];
        final LevelChunkSection[] heapSecs = new LevelChunkSection[sectionCount];
        for (int s = 0; s < sectionCount; s++) {
            coldSecs[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy), uniformBiomes());
            heapSecs[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy), uniformBiomes());
        }
        final ProtoChunk coldChunk = new ProtoChunk(
            new ChunkPos(7, -3), UpgradeData.EMPTY, coldSecs,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            heightAccessor, null, null
        );
        final ProtoChunk heapChunk = new ProtoChunk(
            new ChunkPos(7, -3), UpgradeData.EMPTY, heapSecs,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            heightAccessor, null, null
        );

        final GoldLeafConfig activeCfg = GoldLeafConfig.get();
        final boolean prevNative = activeCfg.storage.lcaNativeSectionBacking;
        try {
            activeCfg.storage.lcaNativeSectionBacking = true;
            CompactVanillaSurfaceWritebackApplier.applyToChunk(coldChunk, rawBuf, 0, 0, sectionCount, palette, false);

            activeCfg.storage.lcaNativeSectionBacking = false;
            CompactVanillaSurfaceWritebackApplier.applyToChunk(heapChunk, rawBuf, 0, 0, sectionCount, palette, false);

            for (int s = 0; s < sectionCount; s++) {
                final LevelChunkSection cs = coldChunk.getSection(s);
                final LevelChunkSection hs = heapChunk.getSection(s);
                final var backing = cs.getStates().paper$getColdBacking();
                assertTrue(
                    backing instanceof GoldLeafOffHeapBlockSectionBacking,
                    "Unified CPU MODE_RAW_U8 must activate GoldLeafOffHeapBlockSectionBacking on section " + s
                );
                final GoldLeafOffHeapBlockSectionBacking oh = (GoldLeafOffHeapBlockSectionBacking) backing;
                assertNotNull(oh.activeSlab(), "Unified CPU section must reside in GoldLeafActivePinnedArena.ActiveSlab");
                assertEquals(-1, oh.activeSlab().deviceIndex(), "CPU unified ActiveSlab must be unpinned (deviceIndex=-1)");
                assertEquals(expectedBits[s], oh.flatBits(), "Minimal flatBits mismatch on section " + s);
                assertEquals(expectedBytes[s], oh.payloadLength(), "Tight flat payload bytes mismatch on section " + s);
                assertEquals(-1L, oh.octreeMask64(), "Full 64-bit octree mask with bit 63 set must preserve exact -1L");
                assertTrue(
                    hs.getStates().paper$getColdBacking() == null,
                    "lcaNativeSectionBacking=false must fail closed to heap PalettedContainer"
                );
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            assertEquals(
                                hs.getBlockState(x, y, z),
                                cs.getBlockState(x, y, z),
                                "Voxel parity mismatch sec=" + s + " (" + x + "," + y + "," + z + ")"
                            );
                        }
                    }
                }
            }
        } finally {
            activeCfg.storage.lcaNativeSectionBacking = prevNative;
        }
    }

    @Test
    void packed4BitWithPendingHeightmapsStillActivatesIntoActiveSlabAndComputesExactHeightmaps() {
        final int sectionCount = 2;
        final BlockState[] palette = new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState()
        };
        final CompactVanillaSurfaceWritebackBuffer rawBuf = new CompactVanillaSurfaceWritebackBuffer(sectionCount);
        rawBuf.ensureCapacity(1, sectionCount);
        rawBuf.setGpuHeightmapsValid(false); // Force surfRemaining > 0 && oceanRemaining > 0

        final ByteBuffer vox = rawBuf.voxelsDirectBuffer();
        final ByteBuffer meta = rawBuf.metaDirectBuffer();
        final int[] flatBitsPerSec = { 2, 4 };
        for (int s = 0; s < sectionCount; s++) {
            final int base = s * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION;
            final int fb = flatBitsPerSec[s];
            final int flatByteLen = (4096 * fb) >>> 3;
            final byte[] flat = new byte[flatByteLen];
            int nonEmpty = 0;
            int fluids = 0;
            long usedMask = 0L;
            long octreeMask = 0L;
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int pos12 = (ly << 8) | (lz << 4) | lx;
                        final int lid;
                        if (s == 0) {
                            lid = (ly <= 6) ? 1 : ((ly <= 9 && lx < 8) ? 2 : 0);
                        } else {
                            lid = (ly == 3 && lx >= 8) ? 3 : ((ly < 3 && lx >= 8) ? 1 : 0);
                        }
                        usedMask |= (1L << lid);
                        if (lid != 0) {
                            nonEmpty++;
                            octreeMask |= 1L << GoldLeafOffHeapBlockSectionBacking.octant6ForYzx(pos12);
                        }
                        if (lid == 2) {
                            fluids++;
                        }
                        final int bitPos = pos12 * fb;
                        final int bIdx = bitPos >>> 3;
                        final int shift = bitPos & 7;
                        flat[bIdx] |= (byte) ((lid << shift) & 0xFF);
                        if (shift + fb > 8) {
                            flat[bIdx + 1] |= (byte) ((lid >>> (8 - shift)) & 0xFF);
                        }
                    }
                }
            }
            for (int i = 0; i < flatByteLen; i++) {
                vox.put(base + i, flat[i]);
            }
            final int metaOff = base + 2048;
            vox.putLong(metaOff, usedMask);
            vox.putShort(metaOff + 8, (short) 0);
            vox.put(metaOff + 10, (byte) fb);
            vox.putLong(metaOff + 16, octreeMask);

            final int mOff = s * CompactVanillaSurfaceWritebackBuffer.META_BYTES_PER_SECTION;
            meta.putShort(mOff, (short) nonEmpty);
            meta.put(mOff + 2, (byte) CompactVanillaSurfaceWritebackBuffer.MODE_PACKED_4BIT);
            meta.put(mOff + 3, (byte) 0);
            meta.putShort(mOff + 4, (short) fluids);
            meta.putShort(mOff + 6, (short) 0);
        }

        final LevelHeightAccessor heightAccessor = new LevelHeightAccessor() {
            @Override
            public int getHeight() {
                return sectionCount * 16;
            }

            @Override
            public int getMinY() {
                return 0;
            }
        };
        final var blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final LevelChunkSection[] coldSecs = new LevelChunkSection[sectionCount];
        final LevelChunkSection[] heapSecs = new LevelChunkSection[sectionCount];
        for (int s = 0; s < sectionCount; s++) {
            coldSecs[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy), uniformBiomes());
            heapSecs[s] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy), uniformBiomes());
        }
        final ProtoChunk coldChunk = new ProtoChunk(
            new ChunkPos(11, -5), UpgradeData.EMPTY, coldSecs,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            heightAccessor, null, null
        );
        final ProtoChunk heapChunk = new ProtoChunk(
            new ChunkPos(11, -5), UpgradeData.EMPTY, heapSecs,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            heightAccessor, null, null
        );

        final GoldLeafConfig activeCfg = GoldLeafConfig.get();
        final boolean prevNative = activeCfg.storage.lcaNativeSectionBacking;
        try {
            activeCfg.storage.lcaNativeSectionBacking = true;
            CompactVanillaSurfaceWritebackApplier.applyToChunk(coldChunk, rawBuf, 0, 0, sectionCount, palette, false);

            activeCfg.storage.lcaNativeSectionBacking = false;
            CompactVanillaSurfaceWritebackApplier.applyToChunk(heapChunk, rawBuf, 0, 0, sectionCount, palette, false);

            for (int s = 0; s < sectionCount; s++) {
                final var backing = coldChunk.getSection(s).getStates().paper$getColdBacking();
                assertTrue(
                    backing instanceof GoldLeafOffHeapBlockSectionBacking,
                    "GPU MODE_PACKED_4BIT with pending heightmaps must still activate into ActiveSlab on section " + s
                );
                assertNotNull(((GoldLeafOffHeapBlockSectionBacking) backing).activeSlab());
                assertEquals(flatBitsPerSec[s], ((GoldLeafOffHeapBlockSectionBacking) backing).flatBits());
            }

            final var coldSurf = coldChunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG);
            final var heapSurf = heapChunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG);
            final var coldOcean = coldChunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG);
            final var heapOcean = heapChunk.getOrCreateHeightmapUnprimed(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG);
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    assertEquals(heapSurf.getFirstAvailable(lx, lz), coldSurf.getFirstAvailable(lx, lz),
                        "WORLD_SURFACE_WG mismatch at (" + lx + "," + lz + ")");
                    assertEquals(heapOcean.getFirstAvailable(lx, lz), coldOcean.getFirstAvailable(lx, lz),
                        "OCEAN_FLOOR_WG mismatch at (" + lx + "," + lz + ")");
                }
            }
        } finally {
            activeCfg.storage.lcaNativeSectionBacking = prevNative;
        }
    }

    @Test
    void compactStreamWritebackBufferDefersRawVoxelAllocationUntilRequested() {
        final CompactVanillaSurfaceWritebackBuffer compact =
            CompactVanillaSurfaceWritebackBuffer.createCompactStreamBuffer(24);
        compact.ensureCompactCapacity(4, 24);
        assertEquals(96, compact.capacitySections());
        assertNotNull(compact.metaDirectBuffer());
        assertNotNull(compact.streamIndexDirectBuffer());
        assertNotNull(compact.heightmapsDirectBuffer());
        // Lazily allocates voxelsDirectBuffer only when explicitly requested
        final ByteBuffer lazyVoxels = compact.voxelsDirectBuffer();
        assertNotNull(lazyVoxels);
        assertTrue(lazyVoxels.isDirect());
        assertEquals(96 * CompactVanillaSurfaceWritebackBuffer.VOXEL_BYTES_PER_SECTION, lazyVoxels.capacity());
    }

    private static Set<Short> shortListToSet(final ShortList list) {
        final Set<Short> out = new HashSet<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            out.add(list.getRaw(i));
        }
        return out;
    }

    private static CompoundTag sampleFullChunkTag(final int xPos, final int zPos) {
        final CompoundTag root = new CompoundTag();
        root.putInt("DataVersion", 4189);
        root.putInt("xPos", xPos);
        root.putInt("zPos", zPos);
        root.putInt("yPos", -4);
        root.putString("Status", "minecraft:full");
        root.putLong("LastUpdate", 123456L);
        root.putLong("InhabitedTime", 789L);

        final ListTag sections = new ListTag();
        final CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        final CompoundTag blockStates = new CompoundTag();
        final ListTag palette = new ListTag();
        final CompoundTag stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        palette.add(stone);
        blockStates.put("palette", palette);
        section.put("block_states", blockStates);
        sections.add(section);
        root.put("sections", sections);
        return root;
    }
}
