package dev.leafcraft.goldleaf.spawning;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit and parity tests for Layer 1 {@link NaturalSpawner}, {@link EnvironmentAttributeSystem},
 * {@link BiomeManager}, and {@link ChunkGenerator} lookup optimizations ({@code goldleaf-ADR-013}).
 */
@VanillaFeature
class NaturalSpawnerLookupParityTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Biome makeBiome(final MobSpawnSettings spawnSettings) {
        final EnvironmentAttributeMap attrs = EnvironmentAttributeMap.builder()
            .set(EnvironmentAttributes.NATURAL_MOB_SPAWNS, spawnSettings)
            .build();
        return new Biome.BiomeBuilder()
            .hasPrecipitation(false)
            .temperature(0.5F)
            .downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
            .putAttributes(attrs)
            .build();
    }

    @Test
    void environmentAttributeSystemPrecomputesMobSpawnCostEntitiesAndFallsBackForCustomLayers() {
        final MobSpawnSettings plainsSpawns = new MobSpawnSettings.Builder()
            .addSpawn(EntityTypes.ZOMBIE, 95, 4, 4)
            .build();
        final MobSpawnSettings soulValleySpawns = new MobSpawnSettings.Builder()
            .addSpawn(EntityTypes.SKELETON, 20, 5, 5)
            .addMobSpawnCost(EntityTypes.SKELETON, 0.7, 0.15)
            .addMobSpawnCost(EntityTypes.ENDERMAN, 0.7, 0.15)
            .build();

        final Biome plains = makeBiome(plainsSpawns);
        final Biome soulValley = makeBiome(soulValleySpawns);
        @SuppressWarnings("unchecked")
        final Holder.Reference<Biome> plainsHolder = mock(Holder.Reference.class);
        when(plainsHolder.value()).thenReturn(plains);
        @SuppressWarnings("unchecked")
        final Holder.Reference<Biome> soulHolder = mock(Holder.Reference.class);
        when(soulHolder.value()).thenReturn(soulValley);

        // Constant-only system (no biome layer)
        final EnvironmentAttributeSystem emptySystem = EnvironmentAttributeSystem.builder().build();
        assertFalse(emptySystem.paper$hasAnyMobSpawnCost(EntityTypes.ZOMBIE));
        assertFalse(emptySystem.paper$hasAnyMobSpawnCost(EntityTypes.SKELETON));
        assertSame(MobSpawnSettings.EMPTY, emptySystem.paper$getNaturalMobSpawns(10, 64, 10, null));

        // Biome-layered system built via addStaticLayers
        final BiomeResolver resolver = (qx, qy, qz) -> ((qx ^ qz) & 1) == 0 ? plainsHolder : soulHolder;
        final BiomeManager biomeManager = new BiomeManager(resolver, 0x123456789ABCDEFL);

        @SuppressWarnings("unchecked")
        final net.minecraft.core.Registry<Biome> biomeRegistry = mock(net.minecraft.core.Registry.class);
        when(biomeRegistry.listElements()).thenAnswer(inv -> Stream.of(plainsHolder, soulHolder));

        final RegistryAccess registryAccess = mock(RegistryAccess.class);
        when(registryAccess.lookupOrThrow(Registries.BIOME)).thenReturn(biomeRegistry);

        final net.minecraft.world.level.dimension.DimensionType dimType = mock(net.minecraft.world.level.dimension.DimensionType.class);
        when(dimType.attributes()).thenReturn(EnvironmentAttributeMap.EMPTY);

        final net.minecraft.world.level.LevelAccessor levelAccessor = mock(net.minecraft.world.level.LevelAccessor.class);
        when(levelAccessor.registryAccess()).thenReturn(registryAccess);
        when(levelAccessor.getBiomeManager()).thenReturn(biomeManager);
        when(levelAccessor.dimensionType()).thenReturn(dimType);

        final EnvironmentAttributeSystem biomeSystem = EnvironmentAttributeSystem.builder()
            .addStaticLayers(levelAccessor)
            .build();

        assertFalse(biomeSystem.paper$hasAnyMobSpawnCost(EntityTypes.ZOMBIE));
        assertFalse(biomeSystem.paper$hasAnyMobSpawnCost(EntityTypes.CREEPER));
        assertTrue(biomeSystem.paper$hasAnyMobSpawnCost(EntityTypes.SKELETON));
        assertTrue(biomeSystem.paper$hasAnyMobSpawnCost(EntityTypes.ENDERMAN));

        final Random rng = new Random(42L);
        for (int i = 0; i < 200; i++) {
            final int x = rng.nextInt(512) - 256;
            final int y = rng.nextInt(128) - 32;
            final int z = rng.nextInt(512) - 256;
            final MobSpawnSettings expected = biomeSystem.getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, new BlockPos(x, y, z));
            final MobSpawnSettings actual = biomeSystem.paper$getNaturalMobSpawns(x, y, z, null);
            assertSame(expected, actual, "Fast-path must match EnvironmentAttributeSystem#getValue at (" + x + "," + y + "," + z + ")");
        }

        // Custom positional layer disables fast-path and fails safely (returns true for all entity types)
        final EnvironmentAttributeSystem customSystem = EnvironmentAttributeSystem.builder()
            .addStaticLayers(levelAccessor)
            .addPositionalLayer(EnvironmentAttributes.NATURAL_MOB_SPAWNS, (base, pos, interp) -> soulValleySpawns)
            .build();
        assertTrue(customSystem.paper$hasAnyMobSpawnCost(EntityTypes.ZOMBIE));
        assertSame(soulValleySpawns, customSystem.paper$getNaturalMobSpawns(5, 64, 5, null));
    }

    @Test
    void biomeManagerChunkHintMatchesUnoptimizedLookupAndSkipsLevelLookupInsideChunk() {
        final Holder<Biome> biomeA = Holder.direct(makeBiome(MobSpawnSettings.EMPTY));
        final Holder<Biome> biomeB = Holder.direct(makeBiome(MobSpawnSettings.EMPTY));

        final AtomicInteger levelNoiseLookups = new AtomicInteger();
        final AtomicInteger hintNoiseLookups = new AtomicInteger();

        final Level level = mock(Level.class);
        when(level.getNoiseBiome(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            levelNoiseLookups.incrementAndGet();
            final int qx = inv.getArgument(0);
            final int qy = inv.getArgument(1);
            final int qz = inv.getArgument(2);
            return ((qx * 31 + qy * 17 + qz) & 1) == 0 ? biomeA : biomeB;
        });

        final ChunkPos targetChunkPos = new ChunkPos(-3, 5);
        final ChunkAccess hintChunk = mock(ChunkAccess.class);
        when(hintChunk.getPos()).thenReturn(targetChunkPos);
        when(hintChunk.getNoiseBiome(anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            hintNoiseLookups.incrementAndGet();
            final int qx = inv.getArgument(0);
            final int qy = inv.getArgument(1);
            final int qz = inv.getArgument(2);
            return ((qx * 31 + qy * 17 + qz) & 1) == 0 ? biomeA : biomeB;
        });

        final BiomeManager bm = new BiomeManager(level, 0xCAFEBABE12345678L);

        // Scan every (x, z) across the chunk (including edges) and multiple Y levels
        final int minX = targetChunkPos.getMinBlockX();
        final int minZ = targetChunkPos.getMinBlockZ();
        int interiorCount = 0;
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                final int x = minX + dx;
                final int z = minZ + dz;
                final int y = 64 + ((dx + dz) & 7);
                final Holder<Biome> baseline = bm.getBiome(x, y, z);
                final int beforeLevel = levelNoiseLookups.get();
                final int beforeHint = hintNoiseLookups.get();
                final Holder<Biome> hinted = bm.getBiome(x, y, z, hintChunk);
                assertSame(baseline, hinted, "Hinted Voronoi lookup diverged at (" + x + "," + y + "," + z + ")");
                if (dx >= 4 && dx <= 12 && dz >= 4 && dz <= 12) {
                    interiorCount++;
                    assertEquals(beforeLevel, levelNoiseLookups.get(), "Interior block must not query Level#getNoiseBiome");
                    assertEquals(beforeHint + 1, hintNoiseLookups.get(), "Interior block must read hintChunk directly");
                }
            }
        }
        assertTrue(interiorCount > 0);
        assertTrue(hintNoiseLookups.get() >= interiorCount);

        // Non-Level custom BiomeResolver must NOT bypass resolver via hintChunk
        final AtomicInteger customCalls = new AtomicInteger();
        final BiomeManager customBm = new BiomeManager((qx, qy, qz) -> {
            customCalls.incrementAndGet();
            return biomeA;
        }, 123L);
        assertSame(biomeA, customBm.getBiome(minX + 8, 64, minZ + 8, hintChunk));
        assertEquals(1, customCalls.get());
    }

    @Test
    void spawnRangeNearestPlayerFastPathMatchesFullScanBitForBit() {
        final Random rng = new Random(99887766L);
        final int chunkX = 10;
        final int chunkZ = -7;

        for (int trial = 0; trial < 150; trial++) {
            final int playerCount = trial == 0 ? 0 : (1 + rng.nextInt(25));
            final List<ServerPlayer> localPlayers = new ArrayList<>(playerCount);
            final ReferenceList<ServerPlayer> spawnRange = new ReferenceList<>(new ServerPlayer[0]);

            for (int p = 0; p < playerCount; p++) {
                final ServerPlayer player = mock(ServerPlayer.class);
                // Place players both inside and outside the 8-chunk SPAWN_RANGE box
                final double px = (chunkX + rng.nextInt(28) - 14) * 16.0 + rng.nextDouble() * 16.0;
                final double py = 64.0 + rng.nextInt(60) - 30;
                final double pz = (chunkZ + rng.nextInt(28) - 14) * 16.0 + rng.nextDouble() * 16.0;
                final boolean spectator = rng.nextInt(6) == 0;
                when(player.isSpectator()).thenReturn(spectator);
                when(player.distanceToSqr(Mockito.anyDouble(), Mockito.anyDouble(), Mockito.anyDouble())).thenAnswer(inv -> {
                    final double x = inv.getArgument(0);
                    final double y = inv.getArgument(1);
                    final double z = inv.getArgument(2);
                    final double dx = px - x;
                    final double dy = py - y;
                    final double dz = pz - z;
                    return dx * dx + dy * dy + dz * dz;
                });
                localPlayers.add(player);

                final int pcx = (int) Math.floor(px) >> 4;
                final int pcz = (int) Math.floor(pz) >> 4;
                if (Math.max(Math.abs(pcx - chunkX), Math.abs(pcz - chunkZ)) <= 8) {
                    spawnRange.add(player);
                }
            }

            // Test random-walk positions from dChunk=0 up to dChunk=3
            for (int step = 0; step < 12; step++) {
                final int posX = chunkX * 16 + rng.nextInt(80) - 32;
                final int posY = 64;
                final int posZ = chunkZ * 16 + rng.nextInt(80) - 32;
                final double xx = posX + 0.5;
                final double zz = posZ + 0.5;

                double expected = -1.0;
                for (final Player player : localPlayers) {
                    if (!player.isSpectator()) {
                        final double d2 = player.distanceToSqr(xx, posY, zz);
                        if (expected == -1.0 || d2 < expected) {
                            expected = d2;
                        }
                    }
                }

                final double actual = NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
                    localPlayers, spawnRange.size() == 0 ? null : spawnRange, chunkX, chunkZ, posX, posY, posZ, xx, zz
                );
                assertEquals(expected, actual, 0.0D, "Nearest player distance^2 diverged on trial " + trial + " step " + step);
            }
        }
    }

    @Test
    void chunkGeneratorRespectsCustomGetMobsAtOverridesAndUsesHintChunkWhenDefault() {
        final BiomeSource emptySource = mock(BiomeSource.class);
        when(emptySource.possibleBiomes()).thenReturn(java.util.Set.of());
        final net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings flatSettings =
            mock(net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings.class);

        final WeightedList<MobSpawnSettings.SpawnerData> customResult = WeightedList.of(
            new MobSpawnSettings.SpawnerData(EntityTypes.CREEPER, net.minecraft.util.valueproviders.ConstantInt.of(1))
        );
        final AtomicBoolean customInvoked = new AtomicBoolean(false);

        final ChunkGenerator customGen = new net.minecraft.world.level.levelgen.FlatLevelSource(flatSettings, emptySource) {
            @Override
            public WeightedList<MobSpawnSettings.SpawnerData> getMobsAt(
                final Level level, final StructureManager structureManager, final MobCategory mobCategory, final BlockPos pos
            ) {
                customInvoked.set(true);
                return customResult;
            }
        };

        final Level level = mock(Level.class);
        final StructureManager sm = mock(StructureManager.class);
        final ChunkAccess chunk = mock(ChunkAccess.class);
        when(chunk.getPos()).thenReturn(new ChunkPos(0, 0));
        when(chunk.getAllReferences()).thenReturn(Map.<Structure, LongSet>of());

        assertSame(customResult, customGen.getMobsAt(level, sm, MobCategory.MONSTER, new BlockPos(4, 64, 4), chunk));
        assertTrue(customInvoked.get(), "Custom ChunkGenerator#getMobsAt override must be invoked");

        // Default ChunkGenerator subclass uses hintChunk#getAllReferences directly without calling StructureManager#getAllStructuresAt
        final ChunkGenerator defaultGen = new net.minecraft.world.level.levelgen.FlatLevelSource(flatSettings, emptySource);

        final EnvironmentAttributeSystem emptyAttrs = EnvironmentAttributeSystem.builder().build();
        when(level.environmentAttributes()).thenReturn(emptyAttrs);
        final WeightedList<MobSpawnSettings.SpawnerData> mobs =
            defaultGen.getMobsAt(level, sm, MobCategory.MONSTER, new BlockPos(4, 64, 4), chunk);
        assertSame(MobSpawnSettings.EMPTY_MOB_LIST, mobs);
        Mockito.verify(chunk).getAllReferences();
        Mockito.verifyNoInteractions(sm);
    }
}
