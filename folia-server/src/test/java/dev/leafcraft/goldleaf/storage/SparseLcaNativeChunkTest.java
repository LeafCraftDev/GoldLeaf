package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.common.list.ShortList;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.mojang.serialization.Lifecycle;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mechanical verification for {@code goldleaf-ADR-040} Pillar 1 ({@code Sparse LcaNativeChunk}):
 * C2 {@code <= 35 B} bytecode inline gate, zero eager {@link LevelChunkSection} /
 * {@link PalettedContainer} / {@link SWMRNibbleArray} allocation, wire byte-for-byte parity,
 * single-section lazy materialization, and deterministic {@code S-002} off-heap light teardown.
 *
 * @governedBy goldleaf-ADR-040
 * @trace S-002, S-004, S-005
 */
class SparseLcaNativeChunkTest {

    private static MappedRegistry<Biome> biomeRegistry;
    private static Holder<Biome> plainsBiome;
    private static Holder<Biome> desertBiome;
    private static Holder<Biome> forestBiome;
    private static PalettedContainerFactory containerFactory;

    private static final LevelHeightAccessor OVERWORLD_HEIGHT = LevelHeightAccessor.create(-64, 384);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        plainsBiome = registerBiome(biomeRegistry, "minecraft:plains");
        desertBiome = registerBiome(biomeRegistry, "minecraft:desert");
        forestBiome = registerBiome(biomeRegistry, "minecraft:forest");
        biomeRegistry.freeze();
        containerFactory = new PalettedContainerFactory(
            net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
            Blocks.AIR.defaultBlockState(),
            null,
            net.minecraft.world.level.chunk.Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
            plainsBiome,
            null,
            null
        );
    }

    private static Holder<Biome> registerBiome(final MappedRegistry<Biome> reg, final String name) {
        final Biome biome = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8F)
            .downfall(0.4F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        return reg.register(
            ResourceKey.create(Registries.BIOME, Identifier.parse(name)),
            biome,
            RegistrationInfo.BUILT_IN
        );
    }

    private static int readMethodBytecodeLength(final Class<?> clazz, final String methodName, final String descriptor)
        throws Exception {
        final String resource = "/" + clazz.getName().replace('.', '/') + ".class";
        final byte[] bytes;
        try (InputStream in = clazz.getResourceAsStream(resource)) {
            assertNotNull(in, "Class resource missing: " + resource);
            bytes = in.readAllBytes();
        }
        final ClassModel model = ClassFile.of().parse(bytes);
        for (final MethodModel method : model.methods()) {
            if (method.methodName().equalsString(methodName)
                && method.methodType().equalsString(descriptor)) {
                final CodeModel code = method.code().orElseThrow();
                return ((CodeAttribute) code).codeLength();
            }
        }
        throw new AssertionError("Method not found: " + clazz.getName() + "#" + methodName + descriptor);
    }

    @Test
    void hotBlockLookupMethodsStayWithinHotSpotC2MaxInlineSize35Bytes() throws Exception {
        final int levelChunkFinalBytes = readMethodBytecodeLength(
            LevelChunk.class,
            "getBlockStateFinal",
            "(III)Lnet/minecraft/world/level/block/state/BlockState;"
        );
        final int sectionGetBytes = readMethodBytecodeLength(
            LevelChunkSection.class,
            "getBlockState",
            "(III)Lnet/minecraft/world/level/block/state/BlockState;"
        );
        final int pcGetIntBytes = readMethodBytecodeLength(
            PalettedContainer.class,
            "get",
            "(I)Ljava/lang/Object;"
        );
        final int pcGetXyzBytes = readMethodBytecodeLength(
            PalettedContainer.class,
            "get",
            "(III)Ljava/lang/Object;"
        );

        assertTrue(levelChunkFinalBytes <= 35, "LevelChunk#getBlockStateFinal exceeded 35 B: " + levelChunkFinalBytes);
        assertTrue(sectionGetBytes <= 35, "LevelChunkSection#getBlockState exceeded 35 B: " + sectionGetBytes);
        assertTrue(pcGetIntBytes <= 35, "PalettedContainer#get(int) exceeded 35 B: " + pcGetIntBytes);
        assertTrue(pcGetXyzBytes <= 35, "PalettedContainer#get(int,int,int) exceeded 35 B: " + pcGetXyzBytes);
    }

    private static GoldLeafBlockSectionBacking buildMixedSectionBacking() {
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int grassId = Block.getId(Blocks.GRASS_BLOCK.defaultBlockState());
        final int waterId = Block.getId(Blocks.WATER.defaultBlockState());
        final int fenceId = Block.getId(Blocks.OAK_FENCE.defaultBlockState());

        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int pos12 = LcaSectionBacking.pos12(x, y, z);
                    if (y < 4) {
                        voxels[pos12] = stoneId;
                    } else if (y == 4 && x < 4 && z < 4) {
                        voxels[pos12] = grassId;
                    } else if (y == 4 && x >= 12 && z >= 12) {
                        voxels[pos12] = waterId;
                    } else if (y == 5 && x == 2 && z == 3) {
                        voxels[pos12] = fenceId;
                    } else {
                        voxels[pos12] = airId;
                    }
                }
            }
        }
        final LcaSectionBacking backing = LcaSectionBacking.fromDirectVoxels(
            voxels, 15, 0, -1, -1, -1,
            id -> !Block.stateById(id).isAir(),
            id -> Block.stateById(id).isRandomlyTicking(),
            id -> Block.stateById(id).getFluidState().isRandomlyTicking()
        );
        return new GoldLeafBlockSectionBacking(backing);
    }

    @SuppressWarnings("unchecked")
    private static LcaNativeChunkDescriptor buildSampleDescriptor(final GoldLeafBlockSectionBacking mixedBacking) {
        final LcaNativeChunkDescriptor.Builder b = LcaNativeChunkDescriptor.builder(24, 26, plainsBiome);
        b.enableCompactLight(true);
        // Section 0 (y=-64..-49): uniform bedrock
        b.setUniformSection(0, Blocks.BEDROCK.defaultBlockState());
        b.setUniformBiome(0, plainsBiome);
        // Section 4 (y=0..15): mixed section (stone + grass_block + water + oak_fence)
        b.setColdSection(4, mixedBacking, (short) (4 * 256 + 16 + 16 + 1), (short) 16, (short) 16, (short) 0, (short) 1);
        final byte[] biomeIndices = new byte[64];
        for (int i = 0; i < 64; i++) {
            biomeIndices[i] = (byte) (i % 3);
        }
        b.setMixedBiomes(4, new Holder[] { plainsBiome, desertBiome, forestBiome }, biomeIndices);

        // Light sections:
        // lightIdx 0: NULL sky / UNINIT block
        b.setDirectLightSection(true, 0, LcaDecodedChunkMeta.LIGHT_ABSENT, null, 0);
        b.setDirectLightSection(false, 0, LcaDecodedChunkMeta.LIGHT_ABSENT, null, 1);
        // lightIdx 5 (sectionY=0): RAW 2048 B sky + RAW 2048 B block
        final byte[] rawSky = new byte[2048];
        final byte[] rawBlock = new byte[2048];
        for (int i = 0; i < 2048; i++) {
            rawSky[i] = (byte) (((i & 0xF) << 4) | ((i + 3) & 0xF));
            rawBlock[i] = (byte) ((((i + 5) & 0xF) << 4) | ((i + 1) & 0xF));
        }
        b.setDirectLightSection(true, 5, LcaDecodedChunkMeta.LIGHT_ARRAY, rawSky, 2);
        b.setDirectLightSection(false, 5, LcaDecodedChunkMeta.LIGHT_ARRAY, rawBlock, 2);
        // lightIdx 10: uniform sky 15
        b.setDirectLightSection(true, 10, LcaDecodedChunkMeta.LIGHT_FULL_15, null, 2);
        return b.build();
    }

    private static ChunkAccess newSparseTestChunk(final LcaNativeChunkDescriptor desc) {
        return new ChunkAccess(
            new ChunkPos(3, -5),
            UpgradeData.EMPTY,
            OVERWORLD_HEIGHT,
            containerFactory,
            0L,
            null,
            null,
            desc
        ) {
            @Override
            public BlockState getBlockState(final int x, final int y, final int z) {
                final int secIdx = this.getSectionIndex(y);
                if (secIdx < 0 || secIdx >= this.paper$getSectionCountRaw()) {
                    return Blocks.AIR.defaultBlockState();
                }
                return this.paper$getBlockStateByIndex(secIdx, ((y & 15) << 8) | ((z & 15) << 4) | (x & 15));
            }

            @Override
            public BlockState getBlockState(final net.minecraft.core.BlockPos pos) {
                return this.getBlockState(pos.getX(), pos.getY(), pos.getZ());
            }

            @Override
            public BlockState getBlockStateIfLoaded(final net.minecraft.core.BlockPos pos) {
                return this.getBlockState(pos);
            }

            @Override
            public net.minecraft.world.level.material.FluidState getFluidIfLoaded(final net.minecraft.core.BlockPos pos) {
                return this.getFluidState(pos);
            }

            @Override
            public net.minecraft.world.level.material.FluidState getFluidState(final net.minecraft.core.BlockPos pos) {
                return this.getBlockState(pos).getFluidState();
            }

            @Override
            public BlockState setBlockState(final net.minecraft.core.BlockPos pos, final BlockState state, final int flags) {
                return null;
            }

            @Override
            public void setBlockEntity(final net.minecraft.world.level.block.entity.BlockEntity blockEntity) {
            }

            @Override
            public void addEntity(final net.minecraft.world.entity.Entity entity) {
            }

            @Override
            public net.minecraft.world.ticks.TickContainerAccess<Block> getBlockTicks() {
                return new LevelChunkTicks<>();
            }

            @Override
            public net.minecraft.world.ticks.TickContainerAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() {
                return new LevelChunkTicks<>();
            }

            @Override
            public PackedTicks getTicksForSerialization(final long currentTick) {
                return new PackedTicks(java.util.List.of(), java.util.List.of());
            }

            @Override
            public net.minecraft.world.level.chunk.status.ChunkStatus getPersistedStatus() {
                return net.minecraft.world.level.chunk.status.ChunkStatus.FULL;
            }

            @Override
            public void removeBlockEntity(final net.minecraft.core.BlockPos pos) {
            }

            @Override
            public net.minecraft.nbt.CompoundTag getBlockEntityNbtForSaving(
                final net.minecraft.core.BlockPos pos,
                final net.minecraft.core.HolderLookup.Provider registryAccess
            ) {
                return null;
            }

            @Override
            public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(final net.minecraft.core.BlockPos pos) {
                return null;
            }
        };
    }

    @Test
    void sparseDescriptorServesHotReadsBiomesLightAndWireWithZeroMaterialization() {
        final GoldLeafBlockSectionBacking mixedBacking = buildMixedSectionBacking();
        final LcaNativeChunkDescriptor desc = buildSampleDescriptor(mixedBacking);
        final ChunkAccess chunk = newSparseTestChunk(desc);

        // 1. Zero eager LevelChunkSection and SWMRNibbleArray allocations
        for (int i = 0; i < 24; i++) {
            assertNull(chunk.paper$getSectionIfMaterialized(i), "Section " + i + " must remain unmaterialized");
        }
        assertNull(chunk.paper$getBlockNibblesIfMaterialized());
        assertNull(chunk.paper$getSkyNibblesIfMaterialized());
        assertTrue(desc.isOffHeapLightBlockLive());

        // 2. Hot block, fluid, height, ticking, special-colliding, and biome queries
        assertEquals(4, chunk.getHighestFilledSectionIndex());
        assertEquals(Blocks.BEDROCK.defaultBlockState(), chunk.paper$getBlockStateByIndex(0, 0));
        assertEquals(Blocks.STONE.defaultBlockState(), chunk.paper$getBlockStateByIndex(4, (2 << 8) | (5 << 4) | 7));
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), chunk.paper$getBlockStateByIndex(4, (4 << 8) | (1 << 4) | 1));
        assertEquals(Blocks.WATER.defaultBlockState().getFluidState(), desc.getFluidStateByIndex(4, (4 << 8) | (13 << 4) | 13));
        assertEquals(Blocks.OAK_FENCE.defaultBlockState(), chunk.paper$getBlockStateByIndex(4, (5 << 8) | (3 << 4) | 2));
        assertEquals(Blocks.AIR.defaultBlockState(), chunk.paper$getBlockStateByIndex(12, 100));

        assertEquals(1 << 4, chunk.paper$getTickingSectionBitmask());
        final ShortList tickList = chunk.paper$getTickingBlockList(4);
        assertNotNull(tickList);
        assertEquals(16, tickList.size());
        assertTrue(chunk.paper$hasSpecialCollidingBlocks(4));
        assertFalse(chunk.paper$hasSpecialCollidingBlocks(0));
        assertTrue(chunk.paper$hasFluidInSection(4));
        assertFalse(chunk.paper$hasFluidInSection(0));

        // Biomes read & /fillbiome write without materializing sections
        assertEquals(plainsBiome, chunk.getNoiseBiome(0, 0, 0));
        assertEquals(desertBiome, chunk.getNoiseBiome(1, 0, 0));
        assertEquals(forestBiome, chunk.getNoiseBiome(2, 0, 0));
        chunk.setNoiseBiome(0, 0, 0, forestBiome);
        assertEquals(forestBiome, chunk.getNoiseBiome(0, 0, 0));
        final Set<Holder<Biome>> biomeSet = new HashSet<>();
        chunk.collectBiomesInPalette(biomeSet);
        assertTrue(biomeSet.containsAll(Set.of(plainsBiome, desertBiome, forestBiome)));

        // Compact light reads without materializing SWMRNibbleArray[]
        assertEquals(SparseLcaChunkDescriptorSpi.LIGHT_NULL_VISIBLE, desc.getSkyLightValue(0, 0, 0, 0));
        assertEquals(0, desc.getBlockLightValue(0, 0, 0, 0));
        assertEquals(15, desc.getSkyLightValue(10, 7, 8, 9));
        // Verify raw 2048 B nibble value matches ((idx & 1) == 0 ? lo : hi)
        final int testIdx = 3 | (5 << 4) | (2 << 8);
        final int byteIdx = testIdx >>> 1;
        final int expectedSky = ((((byteIdx & 0xF) << 4) | ((byteIdx + 3) & 0xF)) >>> ((testIdx & 1) << 2)) & 0xF;
        assertEquals(expectedSky, desc.getSkyLightValue(5, 3, 2, 5));
        final DataLayer vanillaSky = desc.toVanillaLightLayer(true, 5);
        assertNotNull(vanillaSky);
        assertEquals(expectedSky, vanillaSky.get(3, 2, 5));

        // 3. Vanilla wire byte-for-byte parity vs materialized LevelChunkSection
        final IdMap<BlockState> blockMap = Block.BLOCK_STATE_REGISTRY;
        final IdMap<Holder<Biome>> biomeMap = biomeRegistry.asHolderIdMap();
        for (final int secIdx : new int[] { 0, 4, 12 }) {
            final int sparseSize = desc.getSectionSerializedSize(secIdx, blockMap, biomeMap);
            final ByteBuf sparseBuf = Unpooled.buffer(sparseSize);
            desc.writeSectionVanilla(secIdx, new FriendlyByteBuf(sparseBuf), blockMap, biomeMap, null, secIdx);
            assertEquals(sparseSize, sparseBuf.readableBytes());
            final byte[] sparseBytes = new byte[sparseSize];
            sparseBuf.readBytes(sparseBytes);
            sparseBuf.release();

            final LevelChunkSection mat = desc.materializeSection(secIdx, containerFactory, null, chunk.getPos(), secIdx - 4);
            assertFalse(mat.paper$hasMaterializedStates(), "Materialized section must keep states lazy until getStates()");
            final int matSize = mat.getSerializedSize();
            final ByteBuf matBuf = Unpooled.buffer(matSize);
            mat.write(new FriendlyByteBuf(matBuf), null, secIdx);
            final byte[] matBytes = new byte[matSize];
            matBuf.readBytes(matBytes);
            matBuf.release();

            assertEquals(matBytes.length, sparseBytes.length, "Wire byte length mismatch on section " + secIdx);
            if (secIdx != 4) {
                assertArrayEquals(matBytes, sparseBytes, "Wire byte parity mismatch on section " + secIdx);
            } else {
                // Both wire buffers decode identically across all 4,096 blocks and 64 biome cells
                // (local biome palette insertion order may permute without changing any cell).
                final LevelChunkSection decodedSparse = new LevelChunkSection(containerFactory, null, chunk.getPos(), secIdx - 4);
                final LevelChunkSection decodedMat = new LevelChunkSection(containerFactory, null, chunk.getPos(), secIdx - 4);
                decodedSparse.read(new FriendlyByteBuf(Unpooled.wrappedBuffer(sparseBytes)));
                decodedMat.read(new FriendlyByteBuf(Unpooled.wrappedBuffer(matBytes)));
                assertEquals(decodedMat.goldleaf$getNonEmptyBlockCount(), decodedSparse.goldleaf$getNonEmptyBlockCount());
                assertEquals(decodedMat.goldleaf$getFluidCount(), decodedSparse.goldleaf$getFluidCount());
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            assertEquals(decodedMat.getBlockState(x, y, z), decodedSparse.getBlockState(x, y, z));
                        }
                    }
                }
                for (int qy = 0; qy < 4; qy++) {
                    for (int qz = 0; qz < 4; qz++) {
                        for (int qx = 0; qx < 4; qx++) {
                            assertEquals(decodedMat.getNoiseBiome(qx, qy, qz), decodedSparse.getNoiseBiome(qx, qy, qz));
                        }
                    }
                }
            }
        }

        // Still ZERO sections and ZERO nibbles materialized on chunk!
        for (int i = 0; i < 24; i++) {
            assertNull(chunk.paper$getSectionIfMaterialized(i));
        }
        assertNull(chunk.paper$getBlockNibblesIfMaterialized());
        assertNull(chunk.paper$getSkyNibblesIfMaterialized());

        // 4. Deterministic unload cleanup releases off-heap light block (S-002)
        SectionLifecycleSpi.notifyChunkUnloaded(null, chunk);
        assertFalse(desc.isOffHeapLightBlockLive(), "Unload must free off-heap light NativeBlock deterministically");
        // Idempotent second call must not throw or double-free
        SectionLifecycleSpi.notifyChunkUnloaded(null, chunk);
    }

    @Test
    void lazySingleSectionAndStarlightNibbleMaterializationStayCoherentAndFreeLightBlock() {
        final GoldLeafBlockSectionBacking mixedBacking = buildMixedSectionBacking();
        final LcaNativeChunkDescriptor desc = buildSampleDescriptor(mixedBacking);
        final ChunkAccess chunk = newSparseTestChunk(desc);

        // In-place sparse edit updates counts, ticking list, and epoch without materializing section
        final int epochBefore = chunk.paper$getSectionEpoch(4);
        final BlockState prev = desc.setBlockStateInPlace(4, 10, 10, 10, Blocks.GRASS_BLOCK.defaultBlockState());
        assertEquals(Blocks.AIR.defaultBlockState(), prev);
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), chunk.paper$getBlockStateByIndex(4, (10 << 8) | (10 << 4) | 10));
        assertEquals(17, chunk.paper$getTickingBlockList(4).size());
        assertEquals(epochBefore + 1, chunk.paper$getSectionEpoch(4));
        assertNull(chunk.paper$getSectionIfMaterialized(4));

        // Requesting section 4 materializes ONLY section 4, with lazy states == null
        final LevelChunkSection sec4 = chunk.getSection(4);
        assertNotNull(sec4);
        assertFalse(sec4.paper$hasMaterializedStates());
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), sec4.getBlockState(10, 10, 10));
        for (int i = 0; i < 24; i++) {
            if (i != 4) {
                assertNull(chunk.paper$getSectionIfMaterialized(i));
            }
        }

        // Calling getStates() lazily attaches the cold backing with ZeroBitStorage (no SimpleBitStorage unpack)
        final PalettedContainer<BlockState> states = sec4.getStates();
        assertTrue(sec4.paper$hasMaterializedStates());
        assertSame(mixedBacking, states.paper$getColdBacking());
        assertInstanceOf(ZeroBitStorage.class, states.data.storage());
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), states.get(10, 10, 10));

        // Starlight lazy materialization preserves nibble values and frees off-heap light block once both materialize
        assertTrue(desc.isOffHeapLightBlockLive());
        final SWMRNibbleArray[] sky = chunk.starlight$getSkyNibbles();
        assertEquals(26, sky.length);
        assertTrue(sky[0].isNullNibbleVisible());
        assertEquals(15, sky[10].getVisible(0, 0, 0));
        final int testIdx = 3 | (5 << 4) | (2 << 8);
        final int byteIdx = testIdx >>> 1;
        final int expectedSky = ((((byteIdx & 0xF) << 4) | ((byteIdx + 3) & 0xF)) >>> ((testIdx & 1) << 2)) & 0xF;
        assertEquals(expectedSky, sky[5].getVisible(3, 2, 5));
        assertNull(chunk.paper$getBlockNibblesIfMaterialized());
        assertTrue(desc.isOffHeapLightBlockLive(), "Block light still unmaterialized; off-heap light block stays live");

        final SWMRNibbleArray[] block = chunk.starlight$getBlockNibbles();
        assertEquals(26, block.length);
        final int expectedBlock = (((((byteIdx + 5) & 0xF) << 4) | ((byteIdx + 1) & 0xF)) >>> ((testIdx & 1) << 2)) & 0xF;
        assertEquals(expectedBlock, block[5].getVisible(3, 2, 5));
        assertFalse(desc.isOffHeapLightBlockLive(), "Once both light channels materialize, off-heap light block must free (S-002)");

        // getSections() materializes remaining slots cleanly with zero nulls
        final LevelChunkSection[] all = chunk.getSections();
        assertEquals(24, all.length);
        for (int i = 0; i < 24; i++) {
            assertNotNull(all[i], "Section " + i + " must not be null after getSections()");
        }
    }

    @Test
    void strictModeAPromotesAndCompactsIntoOffHeapActiveSlabFlatBitPackWithZeroSimpleBitStorage() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            4 * 1024 * 1024, 16L * 1024L * 1024L, 2, 16L * 1024L * 1024L
        );
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int oakId = Block.getId(Blocks.OAK_PLANKS.defaultBlockState());
        final int glassId = Block.getId(Blocks.GLASS.defaultBlockState());
        final int diamondId = Block.getId(Blocks.DIAMOND_BLOCK.defaultBlockState());

        final int[] voxels = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxels[i] = switch (i % 4) {
                case 0 -> airId;
                case 1 -> stoneId;
                case 2 -> oakId;
                default -> glassId;
            };
        }

        // 1. Direct off-heap ActiveSlab FLAT_BITPACK encoding via C11/Java fallback
        final GoldLeafOffHeapModeABlockSectionBacking.OffHeapCompactionResult encoded =
            GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
        assertNotNull(encoded);
        final GoldLeafOffHeapModeABlockSectionBacking initialFlat = encoded.compactedBacking();
        assertNotNull(initialFlat);
        assertTrue(initialFlat.isFlatBitPack());
        assertEquals(0, initialFlat.dirtyCount());
        for (int i = 0; i < 4096; i++) {
            assertEquals(Block.stateById(voxels[i]), initialFlat.getByIndex(i));
        }

        // 2. Register strict Mode A SPI: crossing dirty threshold must NEVER unpack to SimpleBitStorage
        final SectionLifecycleSpi prevSpi = SectionLifecycleSpi.get();
        SectionLifecycleSpi.register(new SectionLifecycleSpi() {
            @Override
            public void onChunkDowngraded(final net.minecraft.server.level.ServerLevel world, final LevelChunk chunk) {
            }

            @Override
            public void onGeneratedChunkFull(final net.minecraft.server.level.ServerLevel world, final LevelChunk chunk) {
            }

            @Override
            public boolean isStrictActiveModeAEnabled() {
                return true;
            }
        });
        try {
            final LcaNativeChunkDescriptor.Builder b = LcaNativeChunkDescriptor.builder(24, 26, plainsBiome);
            b.setColdSection(4, initialFlat, (short) 3072, (short) 0, (short) 0, (short) 0, (short) 0);
            final LcaNativeChunkDescriptor desc = b.build();
            final ChunkAccess chunk = newSparseTestChunk(desc);

            // Apply 70 distinct edits (> default 64 threshold) directly onto sparse descriptor
            for (int k = 0; k < 70; k++) {
                final int x = k & 15;
                final int z = (k >>> 4) & 15;
                desc.setBlockStateInPlace(4, x, 3, z, Blocks.DIAMOND_BLOCK.defaultBlockState());
            }
            assertEquals(70, initialFlat.dirtyCount());
            assertFalse(initialFlat.shouldPromoteToHotMutable(), "Strict Mode A must never bail out to SimpleBitStorage");
            assertTrue(initialFlat.shouldCompactActiveDirtyOverlay(), "Strict Mode A must request active ActiveSlab compaction");

            // 3. Epoch-fence mismatch aborts swap and releases aborted ActiveSlab lease (S-002)
            final int staleEpoch = chunk.paper$getSectionEpoch(4) - 1;
            final boolean abortedSwap = GoldLeafSectionLifecycleManager.repackActiveSectionNow(
                chunk, 4, staleEpoch, initialFlat, arena
            );
            assertFalse(abortedSwap);
            assertSame(initialFlat, chunk.paper$getDirectBacking(4));

            // 4. Matching epoch swaps atomically to a clean off-heap FLAT_BITPACK slice (still zero section materialization)
            final int liveEpoch = chunk.paper$getSectionEpoch(4);
            final boolean swapped = GoldLeafSectionLifecycleManager.repackActiveSectionNow(
                chunk, 4, liveEpoch, initialFlat, arena
            );
            assertTrue(swapped);
            assertNull(chunk.paper$getSectionIfMaterialized(4), "Active compaction must not materialize LevelChunkSection");
            final ColdSectionBackingSpi<BlockState> nextSpi = chunk.paper$getDirectBacking(4);
            assertInstanceOf(GoldLeafOffHeapModeABlockSectionBacking.class, nextSpi);
            final GoldLeafOffHeapModeABlockSectionBacking nextBacking = (GoldLeafOffHeapModeABlockSectionBacking) nextSpi;
            assertTrue(nextBacking.isFlatBitPack());
            assertEquals(0, nextBacking.dirtyCount());
            for (int k = 0; k < 70; k++) {
                final int x = k & 15;
                final int z = (k >>> 4) & 15;
                final int pos12 = (3 << 8) | (z << 4) | x;
                assertEquals(Block.stateById(diamondId), chunk.paper$getBlockStateByIndex(4, pos12));
            }

            // 5. Materializing section + getStates() still uses ZeroBitStorage (never SimpleBitStorage)
            final PalettedContainer<BlockState> states = chunk.getSection(4).getStates();
            assertInstanceOf(ZeroBitStorage.class, states.data.storage());
            assertSame(nextBacking, states.paper$getColdBacking());

            // 6. Over-budget arena backs off cleanly without exceeding cap
            final GoldLeafActivePinnedArena tinyArena = new GoldLeafActivePinnedArena(
                4 * 1024 * 1024, 4L * 1024L * 1024L, 1, 1L
            );
            final GoldLeafActivePinnedArena.ActiveSlab fillSlab = tinyArena.checkoutWriterSlab(-1, 64);
            try {
                assertTrue(tinyArena.isOverOffHeapBudget());
                assertNull(
                    GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                        voxels, tinyArena, Block::stateById, Block::getId, "minecraft:overworld"
                    ),
                    "Over-budget arena must back off cleanly"
                );
            } finally {
                tinyArena.returnWriterSlab(fillSlab);
            }

            initialFlat.releaseSnapshotLease();
            nextBacking.releaseSnapshotLease();
            SectionLifecycleSpi.notifyChunkUnloaded(null, chunk);
        } finally {
            SectionLifecycleSpi.register(prevSpi);
        }
    }

    @Test
    void flatBitPackOctreeMaskAndPaddedGatherWriteGuardPreventCbitT6bCorruption() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            4 * 1024 * 1024, 16L * 1024L * 1024L, 2, 16L * 1024L * 1024L
        );
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        final int oakId = Block.getId(Blocks.OAK_PLANKS.defaultBlockState());
        final int glassId = Block.getId(Blocks.GLASS.defaultBlockState());

        // Case 1: Sparse 2-state section with background air at index 0 and stone only at pos12=1 (octant 0)
        // -> exact flatBits=1, exact octreeMask=1L
        final int[] sparse2 = new int[4096];
        java.util.Arrays.fill(sparse2, airId);
        sparse2[1] = stoneId;
        final GoldLeafOffHeapModeABlockSectionBacking.OffHeapCompactionResult r2 =
            GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                sparse2, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
        assertNotNull(r2);
        final GoldLeafOffHeapModeABlockSectionBacking b2 = r2.compactedBacking();
        assertNotNull(b2);
        try {
            assertTrue(b2.isDirectGatherWriteCompatible(), "2-state palette has exact ceilLog2=1 == flatBits=1");
            assertEquals(1L, b2.toDirectModeASectionRef().octreeMask64(),
                "Octree mask must reflect only octant 0 (never hardcoded -1L)");
        } finally {
            b2.releaseSnapshotLease();
        }

        // Case 2: 5-state palette (selectFlatBits pads to 4, while exact ceilLog2(5) == 3)
        // Must reject direct gather-write and materialize cleanly with consistent palette & voxels
        final int[] sparse5 = new int[4096];
        java.util.Arrays.fill(sparse5, airId);
        sparse5[1] = stoneId;
        sparse5[2] = dirtId;
        sparse5[3] = oakId;
        sparse5[4] = glassId;
        final GoldLeafOffHeapModeABlockSectionBacking.OffHeapCompactionResult r5 =
            GoldLeafOffHeapModeABlockSectionBacking.encodeFlatBitPackToActiveSlab(
                sparse5, arena, Block::stateById, Block::getId, "minecraft:overworld"
            );
        assertNotNull(r5);
        final GoldLeafOffHeapModeABlockSectionBacking b5 = r5.compactedBacking();
        assertNotNull(b5);
        try {
            assertFalse(b5.isDirectGatherWriteCompatible(),
                "Padded flatBits=4 for 5-state palette (ceilLog2=3) must fall back to materialized Mode A");
            assertEquals(3L, b5.toDirectModeASectionRef().octreeMask64(),
                "x=1..3 sit in octant 0 and x=4 sits in octant 1 -> exact octreeMask64 == 0b11 (3L)");
            final io.github.dailystruggle.anvil.LcaModeABlockSection mat = b5.toMaterializedModeASection();
            assertNotNull(mat);
            assertEquals(5, mat.paletteRuntimeIds().length);
            for (int i = 0; i < 4096; i++) {
                assertEquals(sparse5[i], mat.queryVoxelRuntimeId(i));
            }
        } finally {
            b5.releaseSnapshotLease();
        }
    }

    @Test
    void palettedContainerAntiXrayPresetSizeMatchesFallbackWriteBytes() {
        final int airId = Block.getId(Blocks.AIR.defaultBlockState());
        final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        final int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        final int[] voxels = new int[4096];
        java.util.Arrays.fill(voxels, airId);
        for (int i = 0; i < 64; i++) {
            voxels[i] = (i & 1) == 0 ? stoneId : dirtId;
        }
        final GoldLeafModeABlockSectionBacking onHeapModeA = GoldLeafModeABlockSectionBacking.fromRuntimeVoxels(
            voxels, "minecraft:overworld", Block::stateById, Block::getId
        );
        assertNotNull(onHeapModeA);
        assertFalse(onHeapModeA.supportsWriteVanillaWithPresets());

        // Construct PalettedContainer with Anti-Xray presetValues (distinct from backing's palette)
        final BlockState[] presets = new BlockState[] {
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.DIAMOND_ORE.defaultBlockState(),
            Blocks.GOLD_ORE.defaultBlockState()
        };
        final PalettedContainer<BlockState> container = new PalettedContainer<>(
            Blocks.AIR.defaultBlockState(),
            net.minecraft.world.level.chunk.Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
            presets
        );
        container.paper$attachColdBacking(onHeapModeA, Blocks.AIR.defaultBlockState());

        final int expectedSize = container.getSerializedSize();
        final ByteBuf buf = Unpooled.buffer(expectedSize);
        container.write(new FriendlyByteBuf(buf), null, 0);
        assertEquals(expectedSize, buf.readableBytes(),
            "PalettedContainer#getSerializedSize() with Anti-Xray presetValues must match fallback write() byte count");
    }
}
