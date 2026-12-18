package dev.leafcraft.goldleaf.spawning;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import dev.leafcraft.goldleaf.spawner.GoldLeafParallelSpawner;
import dev.leafcraft.goldleaf.threading.RegionReadOnlyFanOut;
import io.papermc.paper.spi.NaturalSpawnerSpi;
import io.papermc.paper.threadedregions.spi.RegionReadFanOutSpi;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSpawnOverride;
import net.minecraft.world.level.material.Fluids;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit and thread-safety tests for Track 2's full read-only parallel {@link NaturalSpawner}
 * proposal engine ({@code goldleaf-ADR-041}).
 */
@VanillaFeature
class ParallelNaturalSpawnerProposalTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void registerSpawnerSpi() {
        NaturalSpawnerSpi.register(GoldLeafParallelSpawner.global());
    }

    @AfterEach
    void tearDownSpi() {
        RegionReadFanOutSpi.resetDefault();
        NaturalSpawnerSpi.resetDefault();
    }

    private static Biome makeZombieBiome() {
        final MobSpawnSettings spawns = new MobSpawnSettings.Builder()
            .addSpawn(EntityTypes.ZOMBIE, 100, 2, 4)
            .build();
        final EnvironmentAttributeMap attrs = EnvironmentAttributeMap.builder()
            .set(EnvironmentAttributes.NATURAL_MOB_SPAWNS, spawns)
            .build();
        return new Biome.BiomeBuilder()
            .hasPrecipitation(false)
            .temperature(0.5F)
            .downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .putAttributes(attrs)
            .build();
    }

    @SuppressWarnings("unchecked")
    private static EnvironmentAttributeSystem makeEnvAttrs(final Biome biome) {
        final Holder.Reference<Biome> holder = mock(Holder.Reference.class);
        when(holder.value()).thenReturn(biome);
        final BiomeResolver resolver = (qx, qy, qz) -> holder;
        final BiomeManager bm = new BiomeManager(resolver, 0xCAFEBABE12345678L);

        final net.minecraft.core.Registry<Biome> biomeRegistry = mock(net.minecraft.core.Registry.class);
        when(biomeRegistry.listElements()).thenAnswer(inv -> java.util.stream.Stream.of(holder));
        final RegistryAccess regAccess = mock(RegistryAccess.class);
        when(regAccess.lookupOrThrow(Registries.BIOME)).thenReturn(biomeRegistry);

        final net.minecraft.world.level.dimension.DimensionType dimType =
            mock(net.minecraft.world.level.dimension.DimensionType.class);
        when(dimType.attributes()).thenReturn(EnvironmentAttributeMap.EMPTY);

        final net.minecraft.world.level.LevelAccessor levelAccessor = mock(net.minecraft.world.level.LevelAccessor.class);
        when(levelAccessor.registryAccess()).thenReturn(regAccess);
        when(levelAccessor.getBiomeManager()).thenReturn(bm);
        when(levelAccessor.dimensionType()).thenReturn(dimType);

        final EnvironmentAttributeSystem system = EnvironmentAttributeSystem.builder()
            .addStaticLayers(levelAccessor)
            .build();
        assertTrue(system.paper$isNaturalMobSpawnsReadOnlySafe());
        return system;
    }

    private static ChunkGenerator makeStandardGenerator() {
        final BiomeSource biomeSource = mock(BiomeSource.class);
        when(biomeSource.possibleBiomes()).thenReturn(Set.of());
        return Mockito.mock(
            ChunkGenerator.class,
            Mockito.withSettings()
                .useConstructor(biomeSource)
                .defaultAnswer(Mockito.CALLS_REAL_METHODS)
        );
    }

    private static LevelChunk mockFlatChunk(
        final int cx,
        final int cz,
        final BlockState floorState,
        final Map<Structure, LongSet> structures
    ) {
        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getPos()).thenReturn(new ChunkPos(cx, cz));
        when(chunk.getFullStatus()).thenReturn(FullChunkStatus.ENTITY_TICKING);
        when(chunk.getAllReferences()).thenReturn(structures);
        when(chunk.getHeight(any(Heightmap.Types.class), anyInt(), anyInt())).thenReturn(64);
        when(chunk.getBlockState(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            final int y = inv.getArgument(1);
            if (y == 63) {
                return floorState;
            }
            return Blocks.AIR.defaultBlockState();
        });
        when(chunk.getBlockState(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return p.getY() == 63 ? floorState : Blocks.AIR.defaultBlockState();
        });
        when(chunk.getFluidState(anyInt(), anyInt(), anyInt())).thenReturn(Fluids.EMPTY.defaultFluidState());
        return chunk;
    }

    @Test
    void mixSlotSeedProducesDistinctDeterministicSeedsAcrossSlots() {
        final long base = 0x517CC1B727220A95L;
        final Set<Long> seen = new HashSet<>();
        for (int slot = 0; slot < 256; slot++) {
            final long s1 = NaturalSpawner.paper$mixSlotSeed(base, slot);
            final long s2 = NaturalSpawner.paper$mixSlotSeed(base, slot);
            assertEquals(s1, s2, "Seed derivation must be deterministic for same (baseSeed, slot)");
            assertTrue(seen.add(s1), "Distinct slots should derive distinct seeds");
        }
    }

    @Test
    void inChunkPlacementPreFilterMatchesOnGroundInWaterAndInLava() {
        final LevelChunk chunk = mock(LevelChunk.class);
        when(chunk.getBlockState(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            final int x = inv.getArgument(0);
            final int y = inv.getArgument(1);
            if (x == 2 && y == 63) {
                return Blocks.STONE.defaultBlockState();
            }
            if (x == 4 && y == 64) {
                return Blocks.WATER.defaultBlockState();
            }
            if (x == 6 && y == 64) {
                return Blocks.LAVA.defaultBlockState();
            }
            return Blocks.AIR.defaultBlockState();
        });
        when(chunk.getFluidState(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            final int x = inv.getArgument(0);
            final int y = inv.getArgument(1);
            if (x == 4 && y == 64) {
                return Fluids.WATER.defaultFluidState();
            }
            if (x == 6 && y == 64) {
                return Fluids.LAVA.defaultFluidState();
            }
            return Fluids.EMPTY.defaultFluidState();
        });

        final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
        // ON_GROUND (Zombie): stone at y=63, air at 64 & 65 -> OK; air at y=63 -> false
        assertTrue(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.ZOMBIE, new BlockPos(2, 64, 2), scratch, 0, 128
        ));
        assertFalse(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.ZOMBIE, new BlockPos(0, 64, 2), scratch, 0, 128
        ));
        assertFalse(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.ZOMBIE, new BlockPos(6, 64, 2), scratch, 0, 128
        ));

        // IN_WATER (Cod): water at y=64, air at 65 -> OK; air at y=64 -> false
        assertTrue(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.COD, new BlockPos(4, 64, 2), scratch, 0, 128
        ));
        assertFalse(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.COD, new BlockPos(2, 64, 2), scratch, 0, 128
        ));

        // IN_LAVA (Strider): lava at y=64 -> OK; water at y=64 -> false
        assertTrue(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.STRIDER, new BlockPos(6, 64, 2), scratch, 0, 128
        ));
        assertFalse(NaturalSpawner.paper$isInChunkPlacementPreFilterOk(
            chunk, EntityTypes.STRIDER, new BlockPos(4, 64, 2), scratch, 0, 128
        ));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parallelProposalCollectionIsDeterministicAndNeverTouchesTickThreadOrWorldData() {
        final Biome zombieBiome = makeZombieBiome();
        final EnvironmentAttributeSystem envAttrs = makeEnvAttrs(zombieBiome);
        final ChunkGenerator generator = makeStandardGenerator();
        final StructureManager structureManager = mock(StructureManager.class);
        final WorldBorder worldBorder = new WorldBorder();

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(62);
        when(level.getHeight()).thenReturn(6);
        when(level.environmentAttributes()).thenReturn(envAttrs);
        when(level.getBiomeManager()).thenReturn(new BiomeManager((qx, qy, qz) -> {
            final Holder.Reference<Biome> h = mock(Holder.Reference.class);
            when(h.value()).thenReturn(zombieBiome);
            return h;
        }, 1234L));
        when(level.getCurrentWorldData()).thenThrow(new AssertionError("Workers must never call getCurrentWorldData()"));
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(null);

        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.isSpectator()).thenReturn(false);
        // 40 blocks away (> 24 blocks, < 128 blocks)
        when(player.distanceToSqr(Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble())).thenReturn(40.0 * 40.0);
        final List<ServerPlayer> localPlayers = List.of(player);

        final int slots = 64;
        final LevelChunk[] slotChunks = new LevelChunk[slots];
        final MobCategory[] slotCategories = new MobCategory[slots];
        final ReferenceList<ServerPlayer>[] slotSpawnRangePlayers = new ReferenceList[slots];
        for (int i = 0; i < slots; i++) {
            slotChunks[i] = mockFlatChunk(i, 0, Blocks.STONE.defaultBlockState(), Map.of());
            slotCategories[i] = MobCategory.MONSTER;
        }

        final RegionReadOnlyFanOut fanOut = new RegionReadOnlyFanOut(true, 1.0, 0.5, 4, max -> max, () -> 50.0, () -> 1L);
        RegionReadFanOutSpi.register(fanOut);

        final long baseSeed = 0x13579BDF2468ACE0L;
        final ArrayList<NaturalSpawner.SpawnProposal>[] run1 = new ArrayList[slots];
        final byte[] def1 = new byte[slots];
        final AtomicReference<Throwable> workerErr = new AtomicReference<>();
        final boolean ok1 = fanOut.dispatchRange(slots, 16, (s, e) -> {
            try {
                NaturalSpawner.paper$collectSpawnProposalsReadOnly(
                    level, null, worldBorder, false, 0.0, 0, 0.0, false,
                    localPlayers, structureManager, generator, baseSeed,
                    slotChunks, slotCategories, slotSpawnRangePlayers,
                    s, e, run1, def1
                );
            } catch (final Throwable t) {
                workerErr.compareAndSet(null, t);
                throw t;
            }
        });
        assertTrue(ok1);
        assertNull(workerErr.get(), "No worker thread error expected");

        final ArrayList<NaturalSpawner.SpawnProposal>[] run2 = new ArrayList[slots];
        final byte[] def2 = new byte[slots];
        final boolean ok2 = fanOut.dispatchRange(slots, 16, (s, e) ->
            NaturalSpawner.paper$collectSpawnProposalsReadOnly(
                level, null, worldBorder, false, 0.0, 0, 0.0, false,
                localPlayers, structureManager, generator, baseSeed,
                slotChunks, slotCategories, slotSpawnRangePlayers,
                s, e, run2, def2
            )
        );
        assertTrue(ok2);

        int totalProposals = 0;
        for (int i = 0; i < slots; i++) {
            assertEquals(0, def1[i]);
            assertEquals(def1[i], def2[i]);
            assertEquals(run1[i], run2[i], "Parallel proposals must be deterministic for slot " + i);
            if (run1[i] != null) {
                for (final NaturalSpawner.SpawnProposal p : run1[i]) {
                    assertEquals(i, p.slotIndex());
                    assertEquals(64, p.y(), "ON_GROUND pre-filter should only accept y=64 above stone floor at y=63");
                    assertEquals(EntityTypes.ZOMBIE, p.spawnerData().type());
                    totalProposals++;
                }
            }
        }
        assertTrue(totalProposals > 0, "Expected non-empty surviving proposals on valid stone surface");
    }

    @Test
    @SuppressWarnings("unchecked")
    void preCreatureSpawnListenersPreserveCandidatesWithoutPreFiltering() {
        final Biome zombieBiome = makeZombieBiome();
        final EnvironmentAttributeSystem envAttrs = makeEnvAttrs(zombieBiome);
        final ChunkGenerator generator = makeStandardGenerator();
        final StructureManager structureManager = mock(StructureManager.class);
        final WorldBorder worldBorder = new WorldBorder();

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(62);
        when(level.getHeight()).thenReturn(6);
        when(level.environmentAttributes()).thenReturn(envAttrs);
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(null);

        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.isSpectator()).thenReturn(false);
        when(player.distanceToSqr(Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble())).thenReturn(40.0 * 40.0);

        final int slots = 32;
        final LevelChunk[] slotChunks = new LevelChunk[slots];
        final MobCategory[] slotCategories = new MobCategory[slots];
        final ReferenceList<ServerPlayer>[] slotSpawnRangePlayers = new ReferenceList[slots];
        for (int i = 0; i < slots; i++) {
            // Air floor -> invalid ON_GROUND surface, so pre-filter drops all when !hasPreSpawnListeners
            slotChunks[i] = mockFlatChunk(i, 0, Blocks.AIR.defaultBlockState(), Map.of());
            slotCategories[i] = MobCategory.MONSTER;
        }

        final ArrayList<NaturalSpawner.SpawnProposal>[] noListeners = new ArrayList[slots];
        final byte[] defNoListeners = new byte[slots];
        NaturalSpawner.paper$collectSpawnProposalsReadOnly(
            level, null, worldBorder, false, 0.0, 0, 0.0, false,
            List.of(player), structureManager, generator, 999L,
            slotChunks, slotCategories, slotSpawnRangePlayers,
            0, slots, noListeners, defNoListeners
        );
        int countNoListeners = 0;
        for (final ArrayList<NaturalSpawner.SpawnProposal> list : noListeners) {
            if (list != null) {
                countNoListeners += list.size();
            }
        }
        assertEquals(0, countNoListeners, "Without PreCreatureSpawnEvent listeners, invalid air surfaces should be pre-filtered");

        final ArrayList<NaturalSpawner.SpawnProposal>[] withListeners = new ArrayList[slots];
        final byte[] defWithListeners = new byte[slots];
        NaturalSpawner.paper$collectSpawnProposalsReadOnly(
            level, null, worldBorder, false, 0.0, 0, 0.0, true,
            List.of(player), structureManager, generator, 999L,
            slotChunks, slotCategories, slotSpawnRangePlayers,
            0, slots, withListeners, defWithListeners
        );
        int countWithListeners = 0;
        for (final ArrayList<NaturalSpawner.SpawnProposal> list : withListeners) {
            if (list != null) {
                countWithListeners += list.size();
            }
        }
        assertTrue(countWithListeners > 0, "With PreCreatureSpawnEvent listeners, workers must not pre-drop candidates");
    }

    @Test
    @SuppressWarnings("unchecked")
    void netherBricksAndUnloadedStructureRefsDeferSlotToSerial() {
        final Biome zombieBiome = makeZombieBiome();
        final EnvironmentAttributeSystem envAttrs = makeEnvAttrs(zombieBiome);
        final ChunkGenerator generator = makeStandardGenerator();
        final StructureManager structureManager = mock(StructureManager.class);
        final WorldBorder worldBorder = new WorldBorder();

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getMinY()).thenReturn(62);
        when(level.getHeight()).thenReturn(6);
        when(level.environmentAttributes()).thenReturn(envAttrs);
        when(level.getChunkIfLoadedImmediately(anyInt(), anyInt())).thenReturn(null);

        final ServerPlayer player = mock(ServerPlayer.class);
        when(player.isSpectator()).thenReturn(false);
        when(player.distanceToSqr(Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble())).thenReturn(40.0 * 40.0);

        // Slot 0..15: Nether Bricks floor -> MONSTER must defer to serial for NetherFortress check
        // Slot 16..31: Structure override referencing an unloaded chunk (99, 99) -> must defer to serial (S-005)
        final Structure mockStructure = mock(Structure.class);
        final StructureSpawnOverride override = mock(StructureSpawnOverride.class);
        when(override.boundingBox()).thenReturn(StructureSpawnOverride.BoundingBoxType.STRUCTURE);
        when(mockStructure.spawnOverrides()).thenReturn(Map.of(MobCategory.MONSTER, override));
        final LongSet unloadedRef = new LongOpenHashSet(new long[] { ChunkPos.pack(99, 99) });
        final Map<Structure, LongSet> structureMap = Map.of(mockStructure, unloadedRef);

        final int slots = 32;
        final LevelChunk[] slotChunks = new LevelChunk[slots];
        final MobCategory[] slotCategories = new MobCategory[slots];
        final ReferenceList<ServerPlayer>[] slotSpawnRangePlayers = new ReferenceList[slots];
        for (int i = 0; i < 16; i++) {
            slotChunks[i] = mockFlatChunk(i, 0, Blocks.NETHER_BRICKS.defaultBlockState(), Map.of());
            slotCategories[i] = MobCategory.MONSTER;
        }
        for (int i = 16; i < 32; i++) {
            slotChunks[i] = mockFlatChunk(i, 0, Blocks.STONE.defaultBlockState(), structureMap);
            slotCategories[i] = MobCategory.MONSTER;
        }

        final ArrayList<NaturalSpawner.SpawnProposal>[] proposals = new ArrayList[slots];
        final byte[] deferred = new byte[slots];
        NaturalSpawner.paper$collectSpawnProposalsReadOnly(
            level, null, worldBorder, false, 0.0, 0, 0.0, false,
            List.of(player), structureManager, generator, 12345L,
            slotChunks, slotCategories, slotSpawnRangePlayers,
            0, slots, proposals, deferred
        );

        int deferredNether = 0;
        for (int i = 0; i < 16; i++) {
            if (deferred[i] != 0) {
                deferredNether++;
                assertNull(proposals[i]);
            }
        }
        int deferredStruct = 0;
        for (int i = 16; i < 32; i++) {
            if (deferred[i] != 0) {
                deferredStruct++;
                assertNull(proposals[i]);
            }
        }
        assertTrue(deferredNether > 0, "Nether brick floor slots must defer to serial");
        assertTrue(deferredStruct > 0, "Unloaded structure reference slots must defer to serial without loading chunks");
    }
}
