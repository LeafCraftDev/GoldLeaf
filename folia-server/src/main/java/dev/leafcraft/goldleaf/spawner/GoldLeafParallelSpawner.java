package dev.leafcraft.goldleaf.spawner;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import io.papermc.paper.spi.NaturalSpawnerSpi;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.entity.SpawnPlacementType;
import net.minecraft.world.entity.SpawnPlacementTypes;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.entity.animal.feline.Ocelot;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.bukkit.craftbukkit.util.CraftSpawnCategory;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.SpawnCategory;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.jspecify.annotations.Nullable;

/**
 * Layer 2 3-phase BSP parallel natural-spawner driver implementing {@link NaturalSpawnerSpi}
 * ({@code goldleaf-ADR-041}, {@code goldleaf-ADR-048} {@code FOLIO-04}).
 *
 * <p>Relocates the read-only proposal collector, palette-first Nether Bricks/fortress guard,
 * deterministic serial commit, and pre-filtered starts runner out of Mojang's
 * {@link NaturalSpawner} into Layer 2 behind a coarse SPI seam while preserving 100% vanilla
 * spawn-position, mob-cap, and Bukkit event parity ({@code S-001}, {@code S-004}, {@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-041, goldleaf-ADR-019
 * @trace S-001, S-004, S-005, F-001
 */
public final class GoldLeafParallelSpawner implements NaturalSpawnerSpi {

    private static final GoldLeafParallelSpawner GLOBAL = new GoldLeafParallelSpawner();
    private static final Predicate<BlockState> IS_NETHER_BRICKS = state -> state.is(Blocks.NETHER_BRICKS);

    public static GoldLeafParallelSpawner global() {
        return GLOBAL;
    }

    private GoldLeafParallelSpawner() {
    }

    @Override
    public boolean isStartPosEligibleReadOnly(
        final ServerLevel level,
        final LevelChunk chunk,
        final BlockPos start,
        final WorldBorder worldBorder,
        final boolean captureTreeGeneration
    ) {
        final int yStart = start.getY();
        if (yStart < level.getMinY() + 1) {
            return false;
        }
        if (!worldBorder.isWithinBounds(start)) {
            return false;
        }
        if (captureTreeGeneration || level.isOutsideBuildHeight(yStart)) {
            return true;
        }
        final BlockState state = chunk.getBlockState(start);
        return state != null && !state.isRedstoneConductor(chunk, start);
    }

    @Override
    public boolean isInChunkPlacementPreFilterOk(
        final LevelChunk posChunk,
        final EntityType<?> type,
        final BlockPos pos,
        final BlockPos.MutableBlockPos scratchPos,
        final int minY,
        final int maxYExclusive
    ) {
        final SpawnPlacementType placement = SpawnPlacements.getPlacementType(type);
        final int x = pos.getX();
        final int y = pos.getY();
        final int z = pos.getZ();
        if (placement == SpawnPlacementTypes.ON_GROUND) {
            final int belowY = y - 1;
            if (belowY < minY || belowY >= maxYExclusive) {
                return false;
            }
            scratchPos.set(x, belowY, z);
            final BlockState belowState = posChunk.getBlockState(x, belowY, z);
            if (!belowState.isValidSpawn(posChunk, scratchPos, type)) {
                return false;
            }
            final BlockState state = (y >= minY && y < maxYExclusive)
                ? posChunk.getBlockState(x, y, z)
                : Blocks.VOID_AIR.defaultBlockState();
            if (!NaturalSpawner.isValidEmptySpawnBlock(posChunk, pos, state, state.getFluidState(), type)) {
                return false;
            }
            final int aboveY = y + 1;
            scratchPos.set(x, aboveY, z);
            final BlockState aboveState = (aboveY >= minY && aboveY < maxYExclusive)
                ? posChunk.getBlockState(x, aboveY, z)
                : Blocks.VOID_AIR.defaultBlockState();
            return NaturalSpawner.isValidEmptySpawnBlock(posChunk, scratchPos, aboveState, aboveState.getFluidState(), type);
        }
        if (placement == SpawnPlacementTypes.IN_WATER) {
            if (y < minY || y >= maxYExclusive) {
                return false;
            }
            if (!posChunk.getFluidState(x, y, z).is(FluidTags.WATER)) {
                return false;
            }
            final int aboveY = y + 1;
            if (aboveY >= maxYExclusive) {
                return true;
            }
            scratchPos.set(x, aboveY, z);
            return !posChunk.getBlockState(x, aboveY, z).isRedstoneConductor(posChunk, scratchPos);
        }
        if (placement == SpawnPlacementTypes.IN_LAVA) {
            return y >= minY && y < maxYExclusive && posChunk.getFluidState(x, y, z).is(FluidTags.LAVA);
        }
        return true;
    }

    @Override
    public boolean chunkMayHaveFortress(
        final @Nullable ChunkAccess chunk,
        final @Nullable Structure fortress
    ) {
        return chunk != null
            && fortress != null
            && !chunk.getAllReferences().isEmpty()
            && !chunk.getReferencesForStructure(fortress).isEmpty();
    }

    @Override
    @SuppressWarnings("java:S2583") // StructureManager#registryAccess() is @NullMarked but guarded for unit test mocks
    public @Nullable Structure resolveFortressStructure(final StructureManager structureManager) {
        final RegistryAccess regAccess = structureManager.registryAccess();
        if (regAccess == null) {
            return null;
        }
        final Registry<Structure> reg = regAccess.lookup(Registries.STRUCTURE).orElse(null);
        return reg != null ? reg.getValue(BuiltinStructures.FORTRESS) : null;
    }

    @Override
    public boolean isNetherBricksAt(
        final LevelChunk chunk,
        final int x,
        final int y,
        final int z
    ) {
        final LevelChunkSection[] sections = chunk.getSections();
        if (sections != null) {
            final int sectionIndex = chunk.getSectionIndex(y);
            if (sectionIndex < 0 || sectionIndex >= sections.length) {
                return false;
            }
            final LevelChunkSection section = sections[sectionIndex];
            if (section == null || section.hasOnlyAir() || !section.maybeHas(IS_NETHER_BRICKS)) {
                return false;
            }
        }
        return chunk.getBlockState(x, y, z).is(Blocks.NETHER_BRICKS);
    }

    @Override
    public void collectSpawnProposalsReadOnly(
        final ServerLevel level,
        final ThreadedRegionizer.@Nullable ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> owningRegion,
        final WorldBorder worldBorder,
        final boolean checkRespawn,
        final double respawnX,
        final int respawnY,
        final double respawnZ,
        final boolean hasPreSpawnListeners,
        final List<ServerPlayer> localPlayers,
        final StructureManager structureManager,
        final ChunkGenerator generator,
        final long baseSeed,
        final LevelChunk[] slotChunks,
        final MobCategory[] slotCategories,
        final @Nullable ReferenceList<ServerPlayer>[] slotSpawnRangePlayers,
        final int startSlot,
        final int endSlot,
        final @Nullable ArrayList<NaturalSpawner.SpawnProposal>[] slotProposals,
        final byte[] deferredSlots
    ) {
        final int minY = level.getMinY();
        final int maxYExclusive = minY + level.getHeight();
        final double[] playerBounds6 = localPlayers.size() >= 8 ? new double[6] : null;
        final boolean hasPlayerBounds = playerBounds6 != null
            && NaturalSpawner.paper$computeNonSpectatorPlayerBounds(localPlayers, playerBounds6);
        final @Nullable PlayerSpatialRejectGrid playerRejectGrid =
            localPlayers.size() >= 16 ? PlayerSpatialRejectGrid.build(localPlayers) : null;
        final BiomeManager biomeManager = level.getBiomeManager();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
        final boolean fortressLookupKnown = structureManager.registryAccess() != null;
        final @Nullable Structure fortressStructure =
            fortressLookupKnown ? resolveFortressStructure(structureManager) : null;

        for (int slot = startSlot; slot < endSlot; slot++) {
            final LevelChunk chunk = slotChunks[slot];
            final MobCategory mobCategory = slotCategories[slot];
            final boolean startChunkMayHaveFortress = mobCategory == MobCategory.MONSTER
                && (!fortressLookupKnown || chunkMayHaveFortress(chunk, fortressStructure));
            final ReferenceList<ServerPlayer> spawnRangePlayers = slotSpawnRangePlayers[slot];
            final LegacyRandomSource slotRandom =
                new LegacyRandomSource(NaturalSpawner.paper$mixSlotSeed(baseSeed, slot));

            final ChunkPos startChunkPos = chunk.getPos();
            final int chunkX = startChunkPos.x();
            final int chunkZ = startChunkPos.z();
            final int startX = startChunkPos.getMinBlockX() + slotRandom.nextInt(16);
            final int startZ = startChunkPos.getMinBlockZ() + slotRandom.nextInt(16);
            final int topEmptyY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, startX, startZ) + 1;
            final int yStart = Mth.randomBetweenInclusive(slotRandom, minY, topEmptyY);
            if (yStart < minY + 1) {
                continue;
            }
            pos.set(startX, yStart, startZ);
            if (!worldBorder.isWithinBounds(pos)) {
                continue;
            }
            if (yStart >= minY && yStart < maxYExclusive) {
                final BlockState startState = chunk.getBlockState(startX, yStart, startZ);
                if (startState == null || startState.isRedstoneConductor(chunk, pos)) {
                    continue;
                }
            }

            final double respawnDy = checkRespawn ? (respawnY + 0.5) - yStart : 0.0;
            final double respawnDySq = respawnDy * respawnDy;

            int cachedNeighborX = Integer.MIN_VALUE;
            int cachedNeighborZ = Integer.MIN_VALUE;
            LevelChunk cachedNeighborChunk = null;
            boolean cachedNeighborValid = false;
            boolean cachedNeighborMayHaveFortress = false;
            ArrayList<NaturalSpawner.SpawnProposal> collected = null;
            boolean deferred = false;

            final double categoryDespawnDist = mobCategory.getDespawnDistance();
            final double categoryDespawnDistSq = categoryDespawnDist * categoryDespawnDist;
            groupLoop:
            for (int groupCount = 0; groupCount < 3; groupCount++) {
                int x = startX;
                int z = startZ;
                MobSpawnSettings.SpawnerData currentSpawnData = null;
                int max = Mth.ceil(slotRandom.nextFloat() * 4.0F);

                for (int ll = 0; ll < max; ll++) {
                    x += slotRandom.nextInt(6) - slotRandom.nextInt(6);
                    z += slotRandom.nextInt(6) - slotRandom.nextInt(6);
                    pos.set(x, yStart, z);
                    final double xx = x + 0.5;
                    final double zz = z + 0.5;
                    final double nearestPlayerDistanceSqr = playerRejectGrid != null
                        ? playerRejectGrid.findDistanceSqrForSpawn(
                            xx, yStart, zz, 576.0, hasPlayerBounds ? playerBounds6 : null, categoryDespawnDistSq
                        )
                        : NaturalSpawner.paper$findNearestNonSpectatorPlayerDistSqr(
                            localPlayers, spawnRangePlayers, chunkX, chunkZ, x, yStart, z, xx, zz, 576.0,
                            hasPlayerBounds ? playerBounds6 : null, categoryDespawnDistSq
                        );
                    if (nearestPlayerDistanceSqr <= 576.0) {
                        continue;
                    }
                    if (checkRespawn) {
                        final double rdx = respawnX - xx;
                        final double rdz = respawnZ - zz;
                        if (rdx * rdx + respawnDySq + rdz * rdz < 576.0) {
                            continue;
                        }
                    }

                    final int cx = x >> 4;
                    final int cz = z >> 4;
                    final LevelChunk posChunk;
                    if (cx == chunkX && cz == chunkZ) {
                        if (!worldBorder.isWithinBounds(pos)) {
                            continue;
                        }
                        posChunk = chunk;
                    } else {
                        if (!worldBorder.isWithinBounds(pos)) {
                            continue;
                        }
                        if (cx != cachedNeighborX || cz != cachedNeighborZ) {
                            cachedNeighborX = cx;
                            cachedNeighborZ = cz;
                            final ChunkAccess rawNeighbor = level.getChunkIfLoadedImmediately(cx, cz);
                            cachedNeighborChunk = rawNeighbor instanceof LevelChunk lc ? lc : null;
                            cachedNeighborValid = cachedNeighborChunk != null
                                && (owningRegion == null || level.regioniser.getRegionAtUnsynchronised(cx, cz) == owningRegion)
                                && cachedNeighborChunk.getFullStatus().isOrAfter(FullChunkStatus.ENTITY_TICKING)
                                && worldBorder.isWithinBounds(cx, cz);
                            cachedNeighborMayHaveFortress = cachedNeighborValid
                                && mobCategory == MobCategory.MONSTER
                                && (!fortressLookupKnown || chunkMayHaveFortress(cachedNeighborChunk, fortressStructure));
                        }
                        if (!cachedNeighborValid) {
                            continue;
                        }
                        posChunk = cachedNeighborChunk;
                    }

                    final boolean posChunkMayHaveFortress =
                        (posChunk == chunk) ? startChunkMayHaveFortress : cachedNeighborMayHaveFortress;
                    boolean sampledThisStep = false;
                    if (currentSpawnData == null) {
                        if (mobCategory == MobCategory.WATER_AMBIENT) {
                            final net.minecraft.core.Holder<Biome> biome = biomeManager.getBiome(x, yStart, z, posChunk);
                            if (biome.is(BiomeTags.REDUCED_WATER_AMBIENT_SPAWNS) && slotRandom.nextFloat() < 0.98F) {
                                break;
                            }
                        }
                        if (posChunkMayHaveFortress) {
                            final int belowY = yStart - 1;
                            if (belowY >= minY && belowY < maxYExclusive && isNetherBricksAt(posChunk, x, belowY, z)) {
                                deferred = true;
                                break groupLoop;
                            }
                        }
                        final WeightedList<MobSpawnSettings.SpawnerData> mobs = generator.paper$getMobsAtReadOnly(
                            level, structureManager, mobCategory, pos, posChunk
                        );
                        if (mobs == null) {
                            deferred = true;
                            break groupLoop;
                        }
                        final Optional<MobSpawnSettings.SpawnerData> nextSpawnData = mobs.getRandom(slotRandom);
                        if (nextSpawnData.isEmpty()) {
                            break;
                        }
                        currentSpawnData = nextSpawnData.get();
                        max = currentSpawnData.count().sample(slotRandom);
                        sampledThisStep = true;
                    }

                    final EntityType<?> type = currentSpawnData.type();
                    if (!hasPreSpawnListeners) {
                        if (type.getCategory() == MobCategory.MISC || !type.canSummon()) {
                            continue;
                        }
                        final int despawnDist = type.getCategory().getDespawnDistance();
                        if (!type.canSpawnFarFromPlayer() && nearestPlayerDistanceSqr > (double) despawnDist * (double) despawnDist) {
                            continue;
                        }
                        if (!sampledThisStep) {
                            if (posChunkMayHaveFortress) {
                                final int belowY = yStart - 1;
                                if (belowY >= minY && belowY < maxYExclusive && isNetherBricksAt(posChunk, x, belowY, z)) {
                                    deferred = true;
                                    break groupLoop;
                                }
                            }
                            final WeightedList<MobSpawnSettings.SpawnerData> mobs = generator.paper$getMobsAtReadOnly(
                                level, structureManager, mobCategory, pos, posChunk
                            );
                            if (mobs == null) {
                                deferred = true;
                                break groupLoop;
                            }
                            if (!mobs.contains(currentSpawnData)) {
                                continue;
                            }
                        }
                        if (!isInChunkPlacementPreFilterOk(posChunk, type, pos, scratchPos, minY, maxYExclusive)) {
                            continue;
                        }
                    }

                    if (collected == null) {
                        collected = new ArrayList<>(4);
                    }
                    collected.add(new NaturalSpawner.SpawnProposal(
                        slot,
                        groupCount,
                        x,
                        yStart,
                        z,
                        nearestPlayerDistanceSqr,
                        currentSpawnData,
                        posChunk,
                        slotRandom.nextFloat() * 360.0F
                    ));
                }
            }

            if (deferred) {
                deferredSlots[slot] = 1;
                slotProposals[slot] = null;
            } else {
                deferredSlots[slot] = 0;
                slotProposals[slot] = collected;
            }
        }
    }

    @Override
    public int commitSpawnProposalsSerial(
        final MobCategory mobCategory,
        final ServerLevel level,
        final List<NaturalSpawner.SpawnProposal> proposals,
        final NaturalSpawner.SpawnPredicate extraTest,
        final NaturalSpawner.AfterSpawnCallback spawnCallback,
        final int maxSpawns,
        final @Nullable Consumer<Entity> trackEntity,
        final StructureManager structureManager,
        final ChunkGenerator generator,
        final boolean hasPreSpawnListeners
    ) {
        if (proposals.isEmpty() || maxSpawns <= 0) {
            return 0;
        }
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int clusterSize = 0;
        int currentGroup = -1;
        int groupSize = 0;
        SpawnGroupData groupData = null;
        boolean skipCurrentGroup = false;

        for (int i = 0, len = proposals.size(); i < len; i++) {
            final NaturalSpawner.SpawnProposal proposal = proposals.get(i);
            if (proposal.groupIndex() != currentGroup) {
                currentGroup = proposal.groupIndex();
                groupSize = 0;
                groupData = null;
                skipCurrentGroup = false;
            }
            if (skipCurrentGroup) {
                continue;
            }

            final int x = proposal.x();
            final int y = proposal.y();
            final int z = proposal.z();
            pos.set(x, y, z);
            final LevelChunk posChunk = proposal.posChunk();
            final MobSpawnSettings.SpawnerData spawnerData = proposal.spawnerData();
            final double nearestPlayerDistanceSqr = proposal.nearestPlayerDistSqr();

            final int status = NaturalSpawner.paper$checkPreSpawnStatus(
                level,
                mobCategory,
                structureManager,
                generator,
                spawnerData,
                pos,
                nearestPlayerDistanceSqr,
                posChunk,
                !hasPreSpawnListeners,
                hasPreSpawnListeners
            );
            if (status == NaturalSpawner.PAPER_PRE_SPAWN_ABORT || status == NaturalSpawner.PAPER_PRE_SPAWN_CANCELLED) {
                level.getChunkSource().chunkMap.updateFailurePlayerMobTypeMap(x >> 4, z >> 4, mobCategory);
            }
            if (status == NaturalSpawner.PAPER_PRE_SPAWN_ABORT) {
                return clusterSize;
            }
            if (status == NaturalSpawner.PAPER_PRE_SPAWN_SUCCESS
                && extraTest.test(spawnerData.type(), level, pos, posChunk)) {
                final Mob mob = NaturalSpawner.paper$getMobForSpawn(level, spawnerData.type());
                if (mob == null) {
                    return clusterSize;
                }
                mob.snapTo(x + 0.5, y, z + 0.5, proposal.yaw(), 0.0F);
                if (NaturalSpawner.paper$isValidPositionForMob(level, mob, nearestPlayerDistanceSqr)) {
                    groupData = mob.finalizeSpawn(
                        level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.NATURAL, groupData
                    );
                    level.addFreshEntityWithPassengers(
                        mob,
                        (mob instanceof Ocelot && !((Ageable) mob.getBukkitEntity()).isAdult())
                            ? CreatureSpawnEvent.SpawnReason.OCELOT_BABY
                            : CreatureSpawnEvent.SpawnReason.NATURAL
                    );
                    if (!mob.isRemoved()) {
                        clusterSize++;
                        groupSize++;
                        spawnCallback.run(mob, posChunk);
                        if (trackEntity != null) {
                            trackEntity.accept(mob);
                        }
                    }
                    if (clusterSize >= maxSpawns || clusterSize >= mob.getMaxSpawnClusterSize()) {
                        return clusterSize;
                    }
                    if (mob.isMaxGroupSizeReached(groupSize)) {
                        skipCurrentGroup = true;
                    }
                }
            }
        }
        return clusterSize;
    }

    @Override
    public void spawnForChunkWithPreFilteredStarts(
        final ServerLevel level,
        final LevelChunk chunk,
        final NaturalSpawner.SpawnState state,
        final List<MobCategory> spawningCategories,
        final int @Nullable [] categoryLimits,
        final List<ServerPlayer> localPlayers,
        final NearbyPlayers nearbyPlayers,
        final boolean allowSpawnRangeFastPath,
        final BlockPos[] preDrawnStarts,
        final byte[] keepFlags,
        final int baseSlot
    ) {
        final ProfilerFiller profiler = Profiler.get();
        profiler.push("spawner");

        final boolean perPlayerMobSpawns = level.paperConfig().entities.spawning.perPlayerMobSpawns;
        final ChunkPos chunkPos = chunk.getPos();
        final NearbyPlayers.TrackedChunk tracked = nearbyPlayers.getChunk(chunkPos);
        final ReferenceList<ServerPlayer> inRange =
            (perPlayerMobSpawns && tracked != null)
                ? tracked.getPlayers(NearbyPlayers.NearbyMapType.TICK_VIEW_DISTANCE)
                : null;
        if (perPlayerMobSpawns && (inRange == null || inRange.size() == 0)) {
            profiler.pop();
            return;
        }
        final ReferenceList<ServerPlayer> spawnRangePlayers =
            (allowSpawnRangeFastPath && tracked != null)
                ? tracked.getPlayers(NearbyPlayers.NearbyMapType.SPAWN_RANGE)
                : null;
        final ChunkMap chunkMap = perPlayerMobSpawns ? level.getChunkSource().chunkMap : null;
        final Consumer<Entity> trackEntity = perPlayerMobSpawns ? chunkMap::updatePlayerMobTypeMap : null;

        for (int idx = 0, catLen = spawningCategories.size(); idx < catLen; idx++) {
            final int slot = baseSlot + idx;
            if (keepFlags[slot] == 0) {
                continue;
            }
            final MobCategory mobCategory = spawningCategories.get(idx);
            final boolean canSpawn;
            int maxSpawns = Integer.MAX_VALUE;
            if (perPlayerMobSpawns) {
                final int limit;
                if (categoryLimits != null) {
                    limit = categoryLimits[mobCategory.ordinal()];
                } else {
                    int l = mobCategory.getMaxInstancesPerChunk();
                    final SpawnCategory spawnCategory = CraftSpawnCategory.toBukkit(mobCategory);
                    if (CraftSpawnCategory.isValidForLimits(spawnCategory)) {
                        l = level.getWorld().getSpawnLimit(spawnCategory);
                    }
                    limit = l;
                }
                int minDiff = Integer.MAX_VALUE;
                final ServerPlayer[] backingSet = inRange.getRawDataUnchecked();
                for (int k = 0, len = inRange.size(); k < len; k++) {
                    final int diff = limit - chunkMap.getMobCountNear(backingSet[k], mobCategory);
                    if (diff <= 0) {
                        minDiff = 0;
                        break;
                    }
                    if (diff < minDiff) {
                        minDiff = diff;
                    }
                }
                maxSpawns = (minDiff == Integer.MAX_VALUE) ? 0 : minDiff;
                canSpawn = maxSpawns > 0;
            } else {
                canSpawn = NaturalSpawner.paper$canSpawnForCategoryLocal(state, mobCategory, chunkPos);
            }
            if (canSpawn) {
                final BlockPos start = preDrawnStarts[slot];
                if (start != null && start.getY() >= level.getMinY() + 1) {
                    NaturalSpawner.paper$spawnCategoryForPositionWithState(
                        mobCategory, level, chunk, start, state,
                        maxSpawns, trackEntity, localPlayers, spawnRangePlayers
                    );
                }
            }
        }

        profiler.pop();
    }
    /**
     * Slice-local open-addressed chunk-cell spatial index of non-spectator players enabling exact
     * {@code O(1)} {@code <= 24b} ({@code 576.0}) natural-spawner early rejection without scanning
     * hundreds of crowd players per spawn attempt ({@code S-001}, {@code S-002}, {@code F-001}).
     */
    private static final class PlayerSpatialRejectGrid {
        private final long[] slotKeys;
        private final int[] slotHeads;
        private final int mask;
        private final int count;
        private final int[] next;
        private final double[] px;
        private final double[] py;
        private final double[] pz;

        private PlayerSpatialRejectGrid(
            final long[] slotKeys,
            final int[] slotHeads,
            final int count,
            final int[] next,
            final double[] px,
            final double[] py,
            final double[] pz
        ) {
            this.slotKeys = slotKeys;
            this.slotHeads = slotHeads;
            this.mask = slotKeys.length - 1;
            this.count = count;
            this.next = next;
            this.px = px;
            this.py = py;
            this.pz = pz;
        }

        static @Nullable PlayerSpatialRejectGrid build(final List<ServerPlayer> localPlayers) {
            final int n = localPlayers.size();
            final double[] px = new double[n];
            final double[] py = new double[n];
            final double[] pz = new double[n];
            final int[] next = new int[n];
            int cap = 64;
            while (cap < (n << 1)) {
                cap <<= 1;
            }
            final long[] slotKeys = new long[cap];
            final int[] slotHeads = new int[cap];
            java.util.Arrays.fill(slotHeads, -1);
            final int mask = cap - 1;
            int count = 0;
            for (int i = 0; i < n; i++) {
                final ServerPlayer p = localPlayers.get(i);
                if (p == null || p.isSpectator()) {
                    continue;
                }
                final double x = p.getX();
                final double y = p.getY();
                final double z = p.getZ();
                px[count] = x;
                py[count] = y;
                pz[count] = z;
                final long key = packChunk(Mth.floor(x) >> 4, Mth.floor(z) >> 4);
                int slot = mix(key) & mask;
                while (slotHeads[slot] != -1 && slotKeys[slot] != key) {
                    slot = (slot + 1) & mask;
                }
                slotKeys[slot] = key;
                next[count] = slotHeads[slot];
                slotHeads[slot] = count;
                count++;
            }
            return count == 0 ? null : new PlayerSpatialRejectGrid(slotKeys, slotHeads, count, next, px, py, pz);
        }

        /**
         * Resolves natural-spawner player-distance eligibility in {@code O(1)} average time:
         * 1. Exact {@code <= 24b} ({@code earlyRejectDistSq}) rejection via chunk-cell lookup.
         * 2. Exact {@code > despawnDistSq} rejection via region AABB bounds.
         * 3. First-hit witness inside {@code (earlyRejectDistSq, despawnDistSq]} since step 1
         *    provably guarantees no player is closer than {@code earlyRejectDistSq} ({@code S-001}).
         */
        double findDistanceSqrForSpawn(
            final double xx,
            final double yy,
            final double zz,
            final double earlyRejectDistSq,
            final double @Nullable [] playerBounds6,
            final double despawnDistSq
        ) {
            if (this.hasPlayerWithinDistSq(xx, yy, zz, earlyRejectDistSq)) {
                return 0.0D;
            }
            if (playerBounds6 != null && despawnDistSq > earlyRejectDistSq) {
                final double minDx = xx < playerBounds6[0] ? (playerBounds6[0] - xx) : (xx > playerBounds6[1] ? (xx - playerBounds6[1]) : 0.0D);
                final double minDy = yy < playerBounds6[2] ? (playerBounds6[2] - yy) : (yy > playerBounds6[3] ? (yy - playerBounds6[3]) : 0.0D);
                final double minDz = zz < playerBounds6[4] ? (playerBounds6[4] - zz) : (zz > playerBounds6[5] ? (zz - playerBounds6[5]) : 0.0D);
                final double minBoxDistSq = minDx * minDx + minDy * minDy + minDz * minDz;
                if (minBoxDistSq > despawnDistSq) {
                    return minBoxDistSq;
                }
            }
            double best = Double.POSITIVE_INFINITY;
            for (int i = 0; i < this.count; i++) {
                final double dx = this.px[i] - xx;
                final double dy = this.py[i] - yy;
                final double dz = this.pz[i] - zz;
                final double d2 = dx * dx + dy * dy + dz * dz;
                if (d2 <= despawnDistSq) {
                    return d2;
                }
                if (d2 < best) {
                    best = d2;
                }
            }
            return best == Double.POSITIVE_INFINITY ? -1.0D : best;
        }

        boolean hasPlayerWithinDistSq(final double xx, final double yy, final double zz, final double distSq) {
            final int cx = Mth.floor(xx) >> 4;
            final int cz = Mth.floor(zz) >> 4;
            // Probe candidate's own chunk first for instant O(1) rejection in dense crowds.
            if (checkCell(cx, cz, xx, yy, zz, distSq)) {
                return true;
            }
            final int minCx = Mth.floor(xx - 24.0D) >> 4;
            final int maxCx = Mth.floor(xx + 24.0D) >> 4;
            final int minCz = Mth.floor(zz - 24.0D) >> 4;
            final int maxCz = Mth.floor(zz + 24.0D) >> 4;
            for (int cellZ = minCz; cellZ <= maxCz; cellZ++) {
                for (int cellX = minCx; cellX <= maxCx; cellX++) {
                    if ((cellX != cx || cellZ != cz) && checkCell(cellX, cellZ, xx, yy, zz, distSq)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean checkCell(
            final int cellX,
            final int cellZ,
            final double xx,
            final double yy,
            final double zz,
            final double distSq
        ) {
            final long key = packChunk(cellX, cellZ);
            int slot = mix(key) & this.mask;
            while (true) {
                final int head = this.slotHeads[slot];
                if (head == -1) {
                    return false;
                }
                if (this.slotKeys[slot] == key) {
                    for (int idx = head; idx != -1; idx = this.next[idx]) {
                        final double dx = this.px[idx] - xx;
                        final double dy = this.py[idx] - yy;
                        final double dz = this.pz[idx] - zz;
                        if (dx * dx + dy * dy + dz * dz <= distSq) {
                            return true;
                        }
                    }
                    return false;
                }
                slot = (slot + 1) & this.mask;
            }
        }

        private static long packChunk(final int cx, final int cz) {
            return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        }

        private static int mix(long k) {
            k ^= (k >>> 33);
            k *= 0xff51afd7ed558ccdL;
            k ^= (k >>> 33);
            return (int) k;
        }
    }
}
