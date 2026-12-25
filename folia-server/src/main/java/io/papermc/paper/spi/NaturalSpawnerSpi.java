package io.papermc.paper.spi;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 coarse driver boundary for {@link NaturalSpawner} decoupling Mojang's vanilla spawner
 * from Layer 2's 3-phase BSP parallel proposal engine, palette-first fortress/biome fast paths,
 * and deterministic serial commit ({@code goldleaf-ADR-048} {@code FOLIO-04}, {@code GL-PATCH-001}).
 *
 * <p>When no Layer 2 provider is registered (or when disabled), callers fall through cleanly to
 * unmodified vanilla {@link NaturalSpawner} with zero behavioral divergence ({@code S-001},
 * {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-041, goldleaf-ADR-019, goldleaf-ADR-001
 * @trace S-001, S-004, S-005, F-001
 */
public interface NaturalSpawnerSpi {

    boolean isStartPosEligibleReadOnly(
        ServerLevel level,
        LevelChunk chunk,
        BlockPos start,
        WorldBorder worldBorder,
        boolean captureTreeGeneration
    );

    boolean isInChunkPlacementPreFilterOk(
        LevelChunk posChunk,
        EntityType<?> type,
        BlockPos pos,
        BlockPos.MutableBlockPos scratchPos,
        int minY,
        int maxYExclusive
    );

    boolean chunkMayHaveFortress(@Nullable ChunkAccess chunk, @Nullable Structure fortress);

    @Nullable Structure resolveFortressStructure(StructureManager structureManager);

    boolean isNetherBricksAt(LevelChunk chunk, int x, int y, int z);

    void collectSpawnProposalsReadOnly(
        ServerLevel level,
        ThreadedRegionizer.@Nullable ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> owningRegion,
        WorldBorder worldBorder,
        boolean checkRespawn,
        double respawnX,
        int respawnY,
        double respawnZ,
        boolean hasPreSpawnListeners,
        List<ServerPlayer> localPlayers,
        StructureManager structureManager,
        ChunkGenerator generator,
        long baseSeed,
        LevelChunk[] slotChunks,
        MobCategory[] slotCategories,
        @Nullable ReferenceList<ServerPlayer>[] slotSpawnRangePlayers,
        int startSlot,
        int endSlot,
        @Nullable ArrayList<NaturalSpawner.SpawnProposal>[] slotProposals,
        byte[] deferredSlots
    );

    int commitSpawnProposalsSerial(
        MobCategory mobCategory,
        ServerLevel level,
        List<NaturalSpawner.SpawnProposal> proposals,
        NaturalSpawner.SpawnPredicate extraTest,
        NaturalSpawner.AfterSpawnCallback spawnCallback,
        int maxSpawns,
        @Nullable Consumer<Entity> trackEntity,
        StructureManager structureManager,
        ChunkGenerator generator,
        boolean hasPreSpawnListeners
    );

    void spawnForChunkWithPreFilteredStarts(
        ServerLevel level,
        LevelChunk chunk,
        NaturalSpawner.SpawnState state,
        List<MobCategory> spawningCategories,
        int @Nullable [] categoryLimits,
        List<ServerPlayer> localPlayers,
        NearbyPlayers nearbyPlayers,
        boolean allowSpawnRangeFastPath,
        BlockPos[] preDrawnStarts,
        byte[] keepFlags,
        int baseSlot
    );

    final class Holder {
        private static volatile @Nullable NaturalSpawnerSpi provider;

        private Holder() {
        }
    }

    static @Nullable NaturalSpawnerSpi get() {
        return Holder.provider;
    }

    static void register(final NaturalSpawnerSpi provider) {
        Holder.provider = Objects.requireNonNull(provider, "provider");
    }

    static void resetDefault() {
        Holder.provider = null;
    }
}
