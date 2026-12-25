package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.moonrise.spi.ColdSectionBackingSpi;
import ca.spottedleaf.moonrise.spi.SectionLifecycleSpi;
import com.mojang.serialization.Lifecycle;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.scheduler.RegionChunkPacer;
import dev.leafcraft.goldleaf.security.AdaptiveChunkGenBackpressure;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 verification for the fail-closed Java-heap block-section tripwire
 * ({@code storage.disallow-java-block-section-heap}, {@code goldleaf-ADR-040},
 * {@code goldleaf-ADR-045}, {@code S-004}).
 */
class JavaBlockSectionHeapTripwireTest {

    private static PalettedContainerFactory containerFactory;
    private static Holder<Biome> plainsHolder;
    private static Holder<Biome> desertHolder;

    @BeforeAll
    static void initRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final MappedRegistry<Biome> biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        final Biome dummyPlains = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8f)
            .downfall(0.4f)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        final Biome dummyDesert = new Biome.BiomeBuilder()
            .hasPrecipitation(false)
            .temperature(2.0f)
            .downfall(0.0f)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        final ResourceKey<Biome> plainsKey = ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("plains"));
        final ResourceKey<Biome> desertKey = ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("desert"));
        plainsHolder = biomeRegistry.register(plainsKey, dummyPlains, RegistrationInfo.BUILT_IN);
        desertHolder = biomeRegistry.register(desertKey, dummyDesert, RegistrationInfo.BUILT_IN);
        biomeRegistry.freeze();
        containerFactory = new PalettedContainerFactory(
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
            Blocks.AIR.defaultBlockState(),
            null,
            Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
            plainsHolder,
            null,
            null
        );
    }

    @AfterEach
    void restoreDefaultSpi() {
        System.clearProperty(SectionLifecycleSpi.DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP);
        SectionLifecycleSpi.resetDefault();
    }

    @Test
    void tripwireThrowsOnAllBlockSectionJavaHeapPathsWhileAllowingBiomesAndOffHeapReads() {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();

        // 1. Disabled by default -> standard Java PalettedContainer paths work without throwing
        assertFalse(SectionLifecycleSpi.disallowJavaBlockSectionHeapEnabled());
        final PalettedContainer<BlockState> preAllocated = new PalettedContainer<>(
            air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null
        );
        preAllocated.set(0, 0, 0, stone);
        assertEquals(stone, preAllocated.get(0, 0, 0));

        // 2. Enable fail-closed tripwire via SPI
        SectionLifecycleSpi.register(new SectionLifecycleSpi() {
            @Override
            public void onChunkDowngraded(final ServerLevel world, final LevelChunk chunk) {
            }

            @Override
            public void onGeneratedChunkFull(final ServerLevel world, final LevelChunk chunk) {
            }

            @Override
            public boolean isStrictActiveLcaEnabled() {
                return true;
            }

            @Override
            public boolean isJavaBlockSectionHeapDisallowed() {
                return true;
            }
        });
        assertTrue(SectionLifecycleSpi.disallowJavaBlockSectionHeapEnabled());

        // 2a. Eager LevelChunkSection(PalettedContainerFactory, ...) constructor throws
        final IllegalStateException eagerEx = assertThrows(
            IllegalStateException.class,
            () -> new LevelChunkSection(containerFactory, null, new ChunkPos(0, 0), 0)
        );
        assertTrue(eagerEx.getMessage().contains("GoldLeaf Strict Off-Heap Violation"));

        // 2b. Lazy direct-backed LevelChunkSection succeeds, reads off-heap without throwing,
        //     and throws on getStates() materialization
        final LevelChunkSection lazySec = LevelChunkSection.paper$createDirectBackedLazy(
            containerFactory,
            null,
            new ChunkPos(0, 0),
            0,
            containerFactory.createForBiomes(),
            null,
            stone,
            (short) 4096,
            (short) 0,
            (short) 0,
            (short) 0,
            (short) 0,
            LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING,
            null,
            0
        );
        assertEquals(stone, lazySec.getBlockState(0, 0, 0));
        final IllegalStateException matEx = assertThrows(IllegalStateException.class, lazySec::getStates);
        assertTrue(matEx.getMessage().contains("paper$materializeStates"));

        // 2c. PalettedContainer resize from ZeroBitStorage to SimpleBitStorage throws on 4096 block entries
        final PalettedContainer<BlockState> uniformContainer = new PalettedContainer<>(
            air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null
        );
        final IllegalStateException resizeEx = assertThrows(
            IllegalStateException.class,
            () -> uniformContainer.set(1, 2, 3, stone)
        );
        assertTrue(resizeEx.getMessage().contains("createOrReuseData"));

        // 2d. PalettedContainer#paper$installLinear4Bit throws
        final IllegalStateException linEx = assertThrows(
            IllegalStateException.class,
            () -> uniformContainer.paper$installLinear4Bit(List.of(air, stone), new long[256])
        );
        assertTrue(linEx.getMessage().contains("paper$installLinear4Bit"));

        // 2e. PalettedContainer#copy of an existing SimpleBitStorage throws
        final IllegalStateException copyEx = assertThrows(IllegalStateException.class, preAllocated::copy);
        assertTrue(copyEx.getMessage().contains("copy(SimpleBitStorage)"));

        // 2f. PalettedContainer#paper$promoteColdBackingToMutable throws
        uniformContainer.paper$attachColdBacking(new StubColdBacking(stone), stone);
        final IllegalStateException promoEx = assertThrows(
            IllegalStateException.class,
            uniformContainer::paper$promoteColdBackingToMutable
        );
        assertTrue(promoEx.getMessage().contains("paper$promoteColdBackingToMutable"));

        // 3. 64-entry Biome PalettedContainer remains allowed (exempt from 4096 block-section tripwire)
        final PalettedContainer<Holder<Biome>> biomes = containerFactory.createForBiomes();
        assertDoesNotThrow(() -> {
            biomes.set(0, 0, 0, plainsHolder);
            biomes.set(1, 1, 1, desertHolder);
            biomes.copy();
        });
        assertEquals(desertHolder, biomes.get(1, 1, 1));
    }

    @Test
    void systemPropertyOverrideActivatesTripwireWithoutSpi() {
        SectionLifecycleSpi.resetDefault();
        assertFalse(SectionLifecycleSpi.disallowJavaBlockSectionHeapEnabled());
        System.setProperty(SectionLifecycleSpi.DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP, "true");
        SectionLifecycleSpi.refreshJavaBlockSectionHeapDisallowedCache(false);
        assertTrue(SectionLifecycleSpi.disallowJavaBlockSectionHeapEnabled());
        assertThrows(
            IllegalStateException.class,
            () -> SectionLifecycleSpi.assertJavaBlockSectionHeapAllowed("unit-test")
        );
    }

    @Test
    void encodeFlatBitPackReusesExistingWriterSlabEvenWhenAtBudgetCeiling() {
        // Gate 1 regression guard (M2-GC3c): when liveOffHeapBytes == budget, tryCheckoutWriterSlab
        // must still reuse existing writer slabs (0 new bytes) instead of prematurely returning null.
        final int slabBytes = 128 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(slabBytes, 0L, 4, slabBytes);
        try {
            final int airId = Block.getId(Blocks.AIR.defaultBlockState());
            final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
            final int[] voxels = new int[4096];
            for (int i = 0; i < 4096; i++) {
                voxels[i] = (i & 1) == 0 ? airId : stoneId;
            }
            final var first = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test"
            );
            assertTrue(first != null && first.compactedBacking() != null);
            assertTrue(arena.isOverOffHeapBudget(), "Single 64 KiB slab should saturate 64 KiB budget");
            final var second = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                voxels, arena, Block::stateById, Block::getId, "test"
            );
            assertTrue(
                second != null && second.compactedBacking() != null,
                "Second encode must reuse free bump space in existing writer slab instead of spilling to heap"
            );
            assertEquals(1L, arena.totalSlabsAllocated());
            first.compactedBacking().releaseSnapshotLease();
            second.compactedBacking().releaseSnapshotLease();
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void evacuateSparseSlabsAtBudgetCeilingRecyclesFragmentedSlabsWithoutDeadlock() {
        // Gate 1 verification: 3 retired sparse slabs saturating a 3-slab budget (100% full) must
        // compact via the bounded 1-slab evacuation checkout and recycle sparse slabs back under budget.
        final int slabBytes = 128 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(slabBytes, 0L, 4, 3L * slabBytes);
        final List<GoldLeafOffHeapBlockSectionBacking> survivors = new ArrayList<>();
        final List<GoldLeafOffHeapBlockSectionBacking> released = new ArrayList<>();
        try {
            final int airId = Block.getId(Blocks.AIR.defaultBlockState());
            final int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
            final int[] voxels = new int[4096];
            for (int i = 0; i < 4096; i++) {
                voxels[i] = (i & 1) == 0 ? airId : stoneId;
            }
            // Fill 3 slabs to retirement, keeping only 2 surviving sections per slab (< 10% occupancy).
            for (int s = 0; s < 3; s++) {
                GoldLeafActivePinnedArena.ActiveSlab currentSlab = null;
                int kept = 0;
                for (int i = 0; i < 120; i++) {
                    final var enc = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
                        voxels, arena, Block::stateById, Block::getId, "test"
                    );
                    if (enc == null || enc.compactedBacking() == null) {
                        break;
                    }
                    final GoldLeafOffHeapBlockSectionBacking b = enc.compactedBacking();
                    if (currentSlab == null) {
                        currentSlab = b.activeSlab();
                    }
                    if (b.activeSlab() != currentSlab) {
                        b.releaseSnapshotLease();
                        break;
                    }
                    if (kept < 2) {
                        survivors.add(b);
                        kept++;
                    } else {
                        released.add(b);
                    }
                }
                if (currentSlab != null && !currentSlab.isRetired()) {
                    currentSlab.retire();
                }
            }
            for (final GoldLeafOffHeapBlockSectionBacking b : released) {
                b.releaseSnapshotLease();
            }
            QsbrReclaimer.tryAdvanceAndDrain(8192);
            assertTrue(arena.isOverOffHeapBudget(), "3 retired sparse slabs must saturate 3-slab budget");
            assertEquals(0L, arena.totalSlabsRecycled());

            final int moved = arena.evacuateSparseSlabs(0.50D, 0L, 256, System.nanoTime());
            QsbrReclaimer.tryAdvanceAndDrain(8192);
            arena.trimPooledSlabs(Long.MAX_VALUE);

            assertTrue(moved >= survivors.size(), "Expected all survivors to evacuate, moved=" + moved);
            assertTrue(arena.totalSlicesEvacuated() >= survivors.size());
            assertTrue(arena.totalSlabsRecycled() >= 2L, "Expected sparse slabs to recycle, got " + arena.totalSlabsRecycled());
            assertTrue(
                arena.liveOffHeapBytes() <= slabBytes,
                "Expected post-defrag live bytes <= 1 slab, got " + arena.liveOffHeapBytes()
            );
            for (final GoldLeafOffHeapBlockSectionBacking b : survivors) {
                assertEquals(Blocks.AIR.defaultBlockState(), b.getByIndex(0));
                assertEquals(Blocks.STONE.defaultBlockState(), b.getByIndex(1));
            }
        } finally {
            for (final GoldLeafOffHeapBlockSectionBacking b : survivors) {
                b.releaseSnapshotLease();
            }
            QsbrReclaimer.tryAdvanceAndDrain(8192);
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void regionChunkPacerOffHeapSlabGenScaleTapersToZero() {
        // Fresh generation runway: [0.75, 0.85]
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabGenScale(0.0D), 1e-9);
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabGenScale(0.749D), 1e-9);
        final double genMid = RegionChunkPacer.computeOffHeapSlabGenScale(0.80D);
        assertTrue(genMid > 0.45D && genMid < 0.55D, "Expected ~0.50 gen midpoint taper, got " + genMid);
        assertEquals(0.0D, RegionChunkPacer.computeOffHeapSlabGenScale(0.85D), 1e-9);
        assertEquals(0.0D, RegionChunkPacer.computeOffHeapSlabGenScale(1.0D), 1e-9);
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabGenScale(Double.NaN), 1e-9);

        // Disk loadQueue runway: [0.82, 0.90] (prioritizes disk reloads over fresh generation)
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabLoadScale(0.0D), 1e-9);
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabLoadScale(0.819D), 1e-9);
        final double loadMid = RegionChunkPacer.computeOffHeapSlabLoadScale(0.86D);
        assertTrue(loadMid > 0.45D && loadMid < 0.55D, "Expected ~0.50 load midpoint taper, got " + loadMid);
        assertEquals(0.0D, RegionChunkPacer.computeOffHeapSlabLoadScale(0.90D), 1e-9);
        assertEquals(0.0D, RegionChunkPacer.computeOffHeapSlabLoadScale(1.0D), 1e-9);
        assertEquals(1.0D, RegionChunkPacer.computeOffHeapSlabLoadScale(Double.NaN), 1e-9);
    }

    @Test
    void adaptiveBackpressureGatesLoadAndGenOnOffHeapSlabOccupancy() {
        final UUID playerId = UUID.randomUUID();
        final double[] slabOcc = {0.50D};
        final AdaptiveChunkGenBackpressure bp = AdaptiveChunkGenBackpressure.withOccupancySuppliers(
            () -> 0.30D,
            () -> 0.30D,
            () -> slabOcc[0]
        );
        // Below 75%: unthrottled gen and load
        assertEquals(10L, bp.evaluate(playerId, 0, 10L, 12, 10.0D, 1_000_000L).maxGenerationsThisTick());
        assertEquals(20L, bp.evaluateLoadCap(playerId, 20L, 1_000_000L));

        // 80%: gen tapered (~50%), load still full
        slabOcc[0] = 0.80D;
        assertEquals(5L, bp.evaluate(playerId, 0, 10L, 12, 10.0D, 2_000_000L).maxGenerationsThisTick());
        assertEquals(20L, bp.evaluateLoadCap(playerId, 20L, 2_000_000L));

        // 86%: gen paused (0), load tapered (~50%)
        slabOcc[0] = 0.86D;
        assertEquals(0L, bp.evaluate(playerId, 0, 10L, 12, 10.0D, 3_000_000L).maxGenerationsThisTick());
        assertEquals(10L, bp.evaluateLoadCap(playerId, 20L, 3_000_000L));

        // 90%: both gen and load paused (0) before slab saturation
        slabOcc[0] = 0.90D;
        assertEquals(0L, bp.evaluate(playerId, 0, 10L, 12, 10.0D, 4_000_000L).maxGenerationsThisTick());
        assertEquals(0L, bp.evaluateLoadCap(playerId, 20L, 4_000_000L));

        // In-flight pending-gen burst cap (Option A): unbounded below 65%, capped at 256 in [65%, 75%),
        // tapering 256 -> 64 across [75%, 85%), and 0 at >= 85%.
        assertEquals(Integer.MAX_VALUE, RegionChunkPacer.computeOffHeapMaxPendingGen(0.64D));
        assertEquals(256, RegionChunkPacer.computeOffHeapMaxPendingGen(0.70D));
        assertEquals(160, RegionChunkPacer.computeOffHeapMaxPendingGen(0.80D));
        assertEquals(0, RegionChunkPacer.computeOffHeapMaxPendingGen(0.85D));

        slabOcc[0] = 0.70D;
        assertEquals(10L, bp.evaluate(playerId, 255, 10L, 12, 10.0D, 5_000_000L).maxGenerationsThisTick());
        assertEquals(0L, bp.evaluate(playerId, 256, 10L, 12, 10.0D, 5_000_000L).maxGenerationsThisTick());
        slabOcc[0] = 0.80D;
        assertEquals(5L, bp.evaluate(playerId, 100, 10L, 12, 10.0D, 6_000_000L).maxGenerationsThisTick());
        assertEquals(0L, bp.evaluate(playerId, 160, 10L, 12, 10.0D, 6_000_000L).maxGenerationsThisTick());
    }

    @Test
    void encodeBlockStatesNbtDirectPreservesExactVanillaParityUnderStrictOffHeap() {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final net.minecraft.core.Registry<Biome> biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        final Holder<Biome> plainsHolder = net.minecraft.core.Registry.registerForHolder(
            biomeRegistry,
            Identifier.withDefaultNamespace("plains"),
            new Biome.BiomeBuilder()
                .hasPrecipitation(false)
                .temperature(0.8f)
                .downfall(0.4f)
                .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY)
                .build()
        );
        final PalettedContainerFactory factory = new PalettedContainerFactory(
            Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
            air,
            PalettedContainer.codecRW(
                BlockState.CODEC,
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                air
            ),
            Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
            plainsHolder,
            PalettedContainer.codecRO(
                biomeRegistry.holderByNameCodec(),
                Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
                plainsHolder
            ),
            PalettedContainer.codecRW(
                biomeRegistry.holderByNameCodec(),
                Strategy.createForBiomes(biomeRegistry.asHolderIdMap()),
                plainsHolder
            )
        );

        final int slabBytes = 128 * 1024;
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(slabBytes, 0L, 4, 2L * slabBytes);
        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int idx = (y << 8) | (z << 4) | x;
                    voxels[idx] = ((x + y + z) % 3 == 0)
                        ? Block.getId(stone)
                        : (((x + y + z) % 3 == 1) ? Block.getId(dirt) : Block.getId(air));
                }
            }
        }
        final var encoded = GoldLeafOffHeapBlockSectionBacking.encodeFlatBitPackToActiveSlab(
            voxels, arena, Block::stateById, Block::getId, "test"
        );
        assertTrue(encoded != null && encoded.compactedBacking() != null);
        final GoldLeafOffHeapBlockSectionBacking backing = encoded.compactedBacking();

        try {
            System.setProperty(SectionLifecycleSpi.DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP, "true");
            SectionLifecycleSpi.refreshJavaBlockSectionHeapDisallowedCache(false);
            assertTrue(SectionLifecycleSpi.disallowJavaBlockSectionHeapEnabled());

            final LevelChunkSection uniformSec = LevelChunkSection.paper$createDirectBackedLazy(
                factory, null, new ChunkPos(0, 0), 0, factory.createForBiomes(),
                null, stone, (short) 4096, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_ALL_OPAQUE_NON_EMITTING, null, 0
            );
            final net.minecraft.nbt.CompoundTag uniformTag =
                LcaDirectSectionSerializer.encodeBlockStatesNbtDirect(uniformSec);
            assertFalse(uniformTag.contains("data"));

            final LevelChunkSection multiSec = LevelChunkSection.paper$createDirectBackedLazy(
                factory, null, new ChunkPos(0, 0), 0, factory.createForBiomes(),
                backing, air, (short) 2731, (short) 0, (short) 0, (short) 0, (short) 0,
                LevelChunkSection.LIGHT_OPACITY_HINT_MIXED, null, 0
            );
            final net.minecraft.nbt.CompoundTag multiTag =
                LcaDirectSectionSerializer.encodeBlockStatesNbtDirect(multiSec);
            assertTrue(multiTag.contains("data"));
            assertFalse(multiSec.paper$hasMaterializedStates(), "Direct NBT serialization must not materialize states");

            // Decode with vanilla blockStatesContainerCodec after disabling tripwire and assert 100% voxel parity
            System.clearProperty(SectionLifecycleSpi.DISALLOW_JAVA_BLOCK_SECTION_HEAP_PROP);
            SectionLifecycleSpi.refreshJavaBlockSectionHeapDisallowedCache(false);

            final PalettedContainer<BlockState> decodedUniform = factory.blockStatesContainerCodec()
                .parse(net.minecraft.nbt.NbtOps.INSTANCE, uniformTag)
                .getOrThrow();
            assertEquals(stone, decodedUniform.get(7, 8, 9));

            final PalettedContainer<BlockState> decodedMulti = factory.blockStatesContainerCodec()
                .parse(net.minecraft.nbt.NbtOps.INSTANCE, multiTag)
                .getOrThrow();
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        assertEquals(multiSec.getBlockState(x, y, z), decodedMulti.get(x, y, z));
                    }
                }
            }
        } finally {
            backing.releaseSnapshotLease();
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    private static final class StubColdBacking implements ColdSectionBackingSpi<BlockState> {
        private final BlockState state;

        private StubColdBacking(final BlockState state) {
            this.state = state;
        }

        @Override
        public BlockState get(final int x, final int y, final int z) {
            return this.state;
        }

        @Override
        public BlockState getByIndex(final int index) {
            return this.state;
        }

        @Override
        public BlockState getAndSet(final int x, final int y, final int z, final BlockState value) {
            return this.state;
        }

        @Override
        public void set(final int x, final int y, final int z, final BlockState value) {
        }

        @Override
        public void setByIndex(final int index, final BlockState value) {
        }

        @Override
        public boolean maybeHas(final Predicate<BlockState> predicate) {
            return predicate.test(this.state);
        }

        @Override
        public void count(final PalettedContainer.CountConsumer<BlockState> output) {
            output.accept(this.state, 4096);
        }

        @Override
        public void forEachDistinct(final Consumer<BlockState> consumer) {
            consumer.accept(this.state);
        }

        @Override
        public int getSerializedSize(final IdMap<BlockState> globalMap) {
            return 2;
        }

        @Override
        public void writeVanilla(final FriendlyByteBuf buffer, final IdMap<BlockState> globalMap) {
        }

        @Override
        public boolean isCleanUniform() {
            return true;
        }

        @Override
        public BlockState uniformFallback() {
            return this.state;
        }

        @Override
        public void copyInto(final PalettedContainer<BlockState> destination) {
        }

        @Override
        public boolean shouldPromoteToHotMutable() {
            return true;
        }

        @Override
        public int dirtyCount() {
            return 0;
        }

        @Override
        public void forEachMatchingCoordinate(final Predicate<BlockState> predicate, final IntConsumer pos12Consumer) {
        }
    }
}
