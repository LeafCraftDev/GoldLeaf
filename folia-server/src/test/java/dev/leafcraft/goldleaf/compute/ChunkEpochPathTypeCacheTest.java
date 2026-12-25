package dev.leafcraft.goldleaf.compute;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Rigorous vanilla parity tests for {@link ChunkEpochPathTypeCache} across all registered
 * Minecraft {@link Block}s, dynamic-block {@code SENTINEL_DYNAMIC_OVERRIDE} bypasses,
 * {@link LevelChunkSection#paper$getSectionEpoch()} invalidation, and zero-allocation
 * {@link WalkNodeEvaluator} neighbor/mob-BB helpers ({@code goldleaf-ADR-038}, {@code ADR-131}).
 */
class ChunkEpochPathTypeCacheTest {

    private static Strategy<BlockState> blockStrategy;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    }

    @Test
    void classifyBlockStateAndEpochCacheMatchVanillaWalkNodeEvaluatorAcrossAllRegisteredVanillaBlocks() {
        assertTrue(ChunkEpochPathTypeCache.Config.defaults().enabled(), "ChunkEpochPathTypeCache must default enabled");

        final AtomicReference<BlockState> activeState = new AtomicReference<>(Blocks.AIR.defaultBlockState());
        final CollisionGetter singleBlockLevel = mock(CollisionGetter.class);
        when(singleBlockLevel.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> activeState.get());
        when(singleBlockLevel.getMinY()).thenReturn(-64);

        final Mob nonServerMob = mock(Mob.class);
        when(nonServerMob.level()).thenReturn(null);
        when(nonServerMob.blockPosition()).thenReturn(BlockPos.ZERO);

        final PathfindingContext vanillaContext = new PathfindingContext(singleBlockLevel, nonServerMob);
        final ChunkEpochPathTypeCache cache = new ChunkEpochPathTypeCache();

        // Collect default state of every registered vanilla block PLUS stateful/dynamic variants
        final List<BlockState> statesToVerify = new ArrayList<>();
        for (final Block block : BuiltInRegistries.BLOCK) {
            statesToVerify.add(block.defaultBlockState());
        }
        statesToVerify.add(Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
        statesToVerify.add(Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
        statesToVerify.add(Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
        statesToVerify.add(Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
        statesToVerify.add(Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, false));
        statesToVerify.add(Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, true));
        statesToVerify.add(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, false));
        statesToVerify.add(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true));
        statesToVerify.add(Blocks.CAMPFIRE.defaultBlockState().setValue(CampfireBlock.LIT, true));
        statesToVerify.add(Blocks.CAMPFIRE.defaultBlockState().setValue(CampfireBlock.LIT, false));
        statesToVerify.add(Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.WATERLOGGED, true));
        statesToVerify.add(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.WATERLOGGED, true));

        assertTrue(statesToVerify.size() > 900, "Must cover full vanilla block registry");

        int epoch = 1;
        for (final BlockState state : statesToVerify) {
            activeState.set(state);
            final PathType vanillaType = vanillaContext.getPathTypeFromState(0, 64, 0);
            final PathType classified = ChunkEpochPathTypeCache.classifyBlockState(state);
            assertEquals(vanillaType, classified, "classifyBlockState mismatch for " + state);

            final PathType cachedFirst = cache.getOrComputePathType(epoch, 0, () -> ChunkEpochPathTypeCache.classifyBlockState(state));
            final PathType cachedSecond = cache.getOrComputePathType(epoch, 0, () -> ChunkEpochPathTypeCache.classifyBlockState(state));
            assertEquals(vanillaType, cachedFirst, "First cache probe mismatch for " + state);
            assertEquals(vanillaType, cachedSecond, "Second cache probe mismatch for " + state);
            epoch++;
        }

        // Unloaded block (null BlockState) must classify as BLOCKED matching Paper's unloaded guard
        activeState.set(null);
        assertEquals(PathType.BLOCKED, vanillaContext.getPathTypeFromState(0, 64, 0));
        assertEquals(PathType.BLOCKED, ChunkEpochPathTypeCache.classifyBlockState(null));
    }

    @Test
    void staticBlocksHitNibbleCacheWhileDynamicSentinelEvaluatesLiveAndSectionEpochInvalidatesImmediately() {
        final ChunkEpochPathTypeCache cache = new ChunkEpochPathTypeCache();
        assertFalse(cache.isAllocated(), "Nibble backing must remain lazily unallocated until first probe");

        // Fail-closed bounds guard (S-004)
        assertThrows(IndexOutOfBoundsException.class, () -> cache.getOrComputeNibble(0, -1, () -> ChunkEpochPathTypeCache.CODE_OPEN));
        assertThrows(IndexOutOfBoundsException.class, () -> cache.getOrComputeNibble(0, 4096, () -> ChunkEpochPathTypeCache.CODE_OPEN));

        // Direct getOrComputeNibble contract: static cache hit, dynamic sentinel live bypass, epoch invalidation
        final ChunkEpochPathTypeCache rawNibbleCache = new ChunkEpochPathTypeCache();
        final AtomicInteger rawCalls = new AtomicInteger();
        assertEquals(
            ChunkEpochPathTypeCache.CODE_BLOCKED,
            rawNibbleCache.getOrComputeNibble(7, 42, () -> {
                rawCalls.incrementAndGet();
                return ChunkEpochPathTypeCache.CODE_BLOCKED;
            })
        );
        assertEquals(
            ChunkEpochPathTypeCache.CODE_BLOCKED,
            rawNibbleCache.getOrComputeNibble(7, 42, () -> {
                rawCalls.incrementAndGet();
                return ChunkEpochPathTypeCache.CODE_OPEN;
            })
        );
        assertEquals(1, rawCalls.get(), "Static nibble must hit cache within same sectionEpoch");
        assertEquals(
            ChunkEpochPathTypeCache.CODE_OPEN,
            rawNibbleCache.getOrComputeNibble(8, 42, () -> {
                rawCalls.incrementAndGet();
                return ChunkEpochPathTypeCache.CODE_OPEN;
            })
        );
        assertEquals(2, rawCalls.get(), "Advancing sectionEpoch must immediately invalidate raw nibble table");
        assertEquals(
            ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE,
            rawNibbleCache.getOrComputeNibble(8, 43, () -> {
                rawCalls.incrementAndGet();
                return ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE;
            })
        );
        assertEquals(
            ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE,
            rawNibbleCache.getOrComputeNibble(8, 43, () -> {
                rawCalls.incrementAndGet();
                return ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE;
            })
        );
        assertEquals(4, rawCalls.get(), "SENTINEL_DYNAMIC_OVERRIDE must invoke classifier on every probe");

        // Verify all 4,096 even/odd packed nibbles isolate cleanly without clobbering adjacent indices
        final PathType[] staticCycle = {
            PathType.OPEN,
            PathType.BLOCKED,
            PathType.LEAVES,
            PathType.FIRE,
            PathType.DAMAGING,
            PathType.DAMAGE_CAUTIOUS,
            PathType.STICKY_HONEY,
            PathType.POWDER_SNOW,
            PathType.COCOA
        };
        final AtomicInteger invocations = new AtomicInteger();
        for (int idx = 0; idx < ChunkEpochPathTypeCache.SECTION_VOLUME; idx++) {
            final PathType expected = staticCycle[idx % staticCycle.length];
            final PathType first = cache.getOrComputePathType(0, idx, () -> {
                invocations.incrementAndGet();
                return expected;
            });
            assertEquals(expected, first);
        }
        assertEquals(ChunkEpochPathTypeCache.SECTION_VOLUME, invocations.get());
        assertTrue(cache.isAllocated());

        // Second pass across all 4,096 indices in same epoch must hit cache with 0 classifier calls
        for (int idx = 0; idx < ChunkEpochPathTypeCache.SECTION_VOLUME; idx++) {
            final PathType expected = staticCycle[idx % staticCycle.length];
            final PathType hit = cache.getOrComputePathType(0, idx, () -> {
                invocations.incrementAndGet();
                return PathType.BLOCKED;
            });
            assertEquals(expected, hit, "Nibble collision detected at localIndex " + idx);
        }
        assertEquals(ChunkEpochPathTypeCache.SECTION_VOLUME, invocations.get(), "Static hits must not re-invoke classifier");

        // Dynamic/stateful PathTypes MUST encode to SENTINEL_DYNAMIC_OVERRIDE and ALWAYS invoke live classifier
        final PathType[] dynamicTypes = {
            PathType.DOOR_OPEN,
            PathType.DOOR_WOOD_CLOSED,
            PathType.DOOR_IRON_CLOSED,
            PathType.TRAPDOOR,
            PathType.FENCE,
            PathType.RAIL,
            PathType.WATER,
            PathType.LAVA
        };
        for (final PathType dyn : dynamicTypes) {
            assertEquals(ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE, ChunkEpochPathTypeCache.encodePathType(dyn),
                "Dynamic type must encode to SENTINEL_DYNAMIC_OVERRIDE: " + dyn);
            assertNull(ChunkEpochPathTypeCache.decodePathType(ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE));
        }

        // Toggle a dynamic block (closed door -> open door) even at the same epoch: sentinel MUST re-evaluate live
        final AtomicReference<PathType> liveDoor = new AtomicReference<>(PathType.DOOR_WOOD_CLOSED);
        final AtomicInteger doorProbes = new AtomicInteger();
        final int doorIdx = ChunkEpochPathTypeCache.localIndex(3, 4, 5);
        assertEquals(PathType.DOOR_WOOD_CLOSED, cache.getOrComputePathType(1, doorIdx, () -> {
            doorProbes.incrementAndGet();
            return liveDoor.get();
        }));
        liveDoor.set(PathType.DOOR_OPEN);
        assertEquals(PathType.DOOR_OPEN, cache.getOrComputePathType(1, doorIdx, () -> {
            doorProbes.incrementAndGet();
            return liveDoor.get();
        }));
        assertEquals(2, doorProbes.get(), "SENTINEL_DYNAMIC_OVERRIDE must bypass cache on every probe");

        // Real LevelChunkSection epoch invalidation test
        final PalettedContainer<BlockState> states =
            new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
        final LevelChunkSection section = new LevelChunkSection(states, null);
        final ChunkEpochPathTypeCache sectionCache = new ChunkEpochPathTypeCache();

        // All-air section fast path must not allocate 2,048-byte nibble table
        assertTrue(section.hasOnlyAir());
        assertEquals(PathType.OPEN, sectionCache.getOrComputePathType(section, 2, 3, 4));
        assertFalse(sectionCache.isAllocated(), "All-air section must not allocate nibble backing");

        // Place STONE -> epoch increments -> nibble table allocates and caches BLOCKED
        final int epochBefore = section.paper$getSectionEpoch();
        section.setBlockState(2, 3, 4, Blocks.STONE.defaultBlockState());
        assertTrue(section.paper$getSectionEpoch() > epochBefore);
        assertEquals(PathType.BLOCKED, sectionCache.getOrComputePathType(section, 2, 3, 4));
        assertTrue(sectionCache.isAllocated());

        // Mutate STONE -> CACTUS -> epoch increments -> cache immediately returns DAMAGING
        section.setBlockState(2, 3, 4, Blocks.CACTUS.defaultBlockState());
        assertEquals(PathType.DAMAGING, sectionCache.getOrComputePathType(section, 2, 3, 4));

        // Mutate CACTUS -> OAK_DOOR (closed -> open) -> always accurate
        section.setBlockState(2, 3, 4, Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
        assertEquals(PathType.DOOR_WOOD_CLOSED, sectionCache.getOrComputePathType(section, 2, 3, 4));
        section.setBlockState(2, 3, 4, Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
        assertEquals(PathType.DOOR_OPEN, sectionCache.getOrComputePathType(section, 2, 3, 4));

        // Clear back to AIR -> section becomes hasOnlyAir() -> nibble array released
        section.setBlockState(2, 3, 4, Blocks.AIR.defaultBlockState());
        assertTrue(section.hasOnlyAir());
        assertEquals(PathType.OPEN, sectionCache.getOrComputePathType(section, 2, 3, 4));
        assertFalse(sectionCache.isAllocated(), "Returning to all-air must release nibble backing");

        // Verify explicit invalidate(), cachedEpoch(), and negative-coordinate localIndex masking
        assertEquals(section.paper$getSectionEpoch(), sectionCache.cachedEpoch());
        assertEquals(ChunkEpochPathTypeCache.localIndex(15, 15, 15), ChunkEpochPathTypeCache.localIndex(-1, -1, -1));
        assertEquals(4095, ChunkEpochPathTypeCache.localIndex(-1, -1, -1));
        assertEquals(0, ChunkEpochPathTypeCache.localIndex(-16, -16, -16));
        cache.invalidate();
        assertFalse(cache.isAllocated(), "invalidate() must release backing nibble array");
    }

    @Test
    void pathTypeNibbleEncodingIsBijectiveNeverCollidesWithSentinelsAndFallsBackForDynamicTypes() {
        final Set<Byte> seenStaticCodes = new HashSet<>();
        for (final PathType pt : PathType.values()) {
            final byte code = ChunkEpochPathTypeCache.encodePathType(pt);
            assertTrue(code != ChunkEpochPathTypeCache.SENTINEL_UNCOMPUTED,
                "PathType must never encode to SENTINEL_UNCOMPUTED (0): " + pt);
            if (code != ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE) {
                assertTrue(code >= 1 && code <= 14, "Static code out of range [1..14] for " + pt + ": " + code);
                assertTrue(seenStaticCodes.add(code), "Duplicate static nibble code " + code + " for " + pt);
                assertEquals(pt, ChunkEpochPathTypeCache.decodePathType(code), "Bijection failed for " + pt);
            }
        }
        assertEquals(ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE, ChunkEpochPathTypeCache.encodePathType(null));
        assertNull(ChunkEpochPathTypeCache.decodePathType(ChunkEpochPathTypeCache.SENTINEL_UNCOMPUTED));
        assertNull(ChunkEpochPathTypeCache.decodePathType(ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE));
        for (byte unassigned = 10; unassigned <= 14; unassigned++) {
            assertNull(ChunkEpochPathTypeCache.decodePathType(unassigned));
        }
        assertNull(ChunkEpochPathTypeCache.decodePathType((byte) -1));
    }

    @Test
    void contextDependentPathTypesAreNeverCachedAndZeroAllocHelpersMatchVanillaWalkNodeEvaluatorBitForBit() {
        // Every neighbor-dependent or mob-dependent PathType MUST encode to SENTINEL_DYNAMIC_OVERRIDE
        final PathType[] contextDependentTypes = {
            PathType.WALKABLE,
            PathType.WALKABLE_DOOR,
            PathType.UNPASSABLE_RAIL,
            PathType.WATER_BORDER,
            PathType.FIRE_IN_NEIGHBOR,
            PathType.DAMAGING_IN_NEIGHBOR,
            PathType.ON_TOP_OF_POWDER_SNOW,
            PathType.ON_TOP_OF_TRAPDOOR,
            PathType.BREACH,
            PathType.BIG_MOBS_CLOSE_TO_DANGER
        };
        for (final PathType pt : contextDependentTypes) {
            assertEquals(ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE, ChunkEpochPathTypeCache.encodePathType(pt),
                "Context-dependent PathType must never be stored as a static section nibble: " + pt);
        }

        // Build a miniature 3D test world with cross-section coordinates (x in [13..18], spanning sections 0 and 1)
        final Map<BlockPos, BlockState> worldBlocks = new HashMap<>();
        for (int x = 12; x <= 19; x++) {
            for (int z = 12; z <= 19; z++) {
                worldBlocks.put(new BlockPos(x, 63, z), Blocks.STONE.defaultBlockState());
            }
        }
        // Populate rich hazards and edge-case blocks across section boundary x=15 | x=16
        worldBlocks.put(new BlockPos(14, 64, 14), Blocks.WATER.defaultBlockState());
        worldBlocks.put(new BlockPos(15, 64, 15), Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
        worldBlocks.put(new BlockPos(16, 64, 15), Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
        worldBlocks.put(new BlockPos(17, 64, 15), Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
        worldBlocks.put(new BlockPos(15, 64, 16), Blocks.RAIL.defaultBlockState());
        worldBlocks.put(new BlockPos(16, 64, 16), Blocks.OAK_FENCE.defaultBlockState());
        worldBlocks.put(new BlockPos(17, 63, 16), Blocks.HONEY_BLOCK.defaultBlockState());
        worldBlocks.put(new BlockPos(17, 63, 17), Blocks.POWDER_SNOW.defaultBlockState());
        worldBlocks.put(new BlockPos(15, 63, 17), Blocks.OAK_TRAPDOOR.defaultBlockState());
        worldBlocks.put(new BlockPos(14, 64, 17), Blocks.CACTUS.defaultBlockState());
        worldBlocks.put(new BlockPos(16, 64, 17), Blocks.FIRE.defaultBlockState());
        worldBlocks.put(new BlockPos(13, 64, 15), Blocks.WITHER_ROSE.defaultBlockState());
        worldBlocks.put(new BlockPos(14, 63, 16), Blocks.AIR.defaultBlockState()); // drop pit

        final CollisionGetter level = mock(CollisionGetter.class);
        when(level.getMinY()).thenReturn(62);
        when(level.getBlockStateIfLoaded(any(BlockPos.class))).thenAnswer(inv -> {
            final BlockPos p = inv.getArgument(0);
            return worldBlocks.getOrDefault(p, Blocks.AIR.defaultBlockState());
        });

        // Verify exact parity across small (1x1x1), humanoid (1x2x1), and large (2x2x2) mobs,
        // both door flag combinations, on-rail vs off-rail mob positions, and custom malus tables.
        final int[][] mobDims = {{1, 1, 1}, {1, 2, 1}, {2, 2, 2}};
        final BlockPos[] mobPositions = {new BlockPos(12, 64, 12), new BlockPos(15, 64, 16)};

        for (final int[] dims : mobDims) {
            for (final BlockPos mobPos : mobPositions) {
                for (final boolean canPassDoors : new boolean[] {false, true}) {
                    for (final boolean canOpenDoors : new boolean[] {false, true}) {
                        final Mob mob = mock(Mob.class);
                        when(mob.level()).thenReturn(null);
                        when(mob.blockPosition()).thenReturn(mobPos);
                        when(mob.getPathfindingMalus(any(PathType.class))).thenAnswer(inv -> {
                            final PathType pt = inv.getArgument(0);
                            return pt.getMalus();
                        });

                        final PathfindingContext ctx = new PathfindingContext(level, mob);
                        final TestWalkNodeEvaluator vanillaEval = new TestWalkNodeEvaluator(
                            mob, dims[0], dims[1], dims[2], canPassDoors, canOpenDoors
                        );

                        for (int x = 13; x <= 17; x++) {
                            for (int y = 62; y <= 65; y++) {
                                for (int z = 13; z <= 17; z++) {
                                    // getPathTypeStatic parity (including y == minY boundary at y=62)
                                    final PathType vanillaStatic = WalkNodeEvaluator.getPathTypeStatic(ctx, new BlockPos.MutableBlockPos(x, y, z));
                                    final PathType fastStatic = ChunkEpochPathTypeCache.getPathTypeStatic(ctx, x, y, z);
                                    assertEquals(vanillaStatic, fastStatic,
                                        "getPathTypeStatic mismatch at (" + x + "," + y + "," + z + ")");

                                    // Zero-alloc primitive bitmask vs vanilla EnumSet<PathType> equivalence
                                    final Set<PathType> vanillaSet = vanillaEval.getPathTypeWithinMobBB(ctx, x, y, z);
                                    int expectedMask = 0;
                                    for (final PathType pt : vanillaSet) {
                                        expectedMask |= (1 << pt.ordinal());
                                    }
                                    final int fastMask = ChunkEpochPathTypeCache.scanPathTypeMaskWithinMobBB(
                                        ctx,
                                        x,
                                        y,
                                        z,
                                        dims[0],
                                        dims[1],
                                        dims[2],
                                        mobPos,
                                        canPassDoors,
                                        canOpenDoors,
                                        ChunkEpochPathTypeCache::getPathTypeStatic
                                    );
                                    assertEquals(expectedMask, fastMask,
                                        "scanPathTypeMaskWithinMobBB bitmask mismatch vs EnumSet at (" + x + "," + y + "," + z + ")");

                                    // getPathTypeOfMob parity (EnumSet vs 27-bit int mask)
                                    final PathType vanillaMob = vanillaEval.getPathTypeOfMob(ctx, x, y, z, mob);
                                    final PathType fastMob = ChunkEpochPathTypeCache.evaluatePathTypeOfMob(
                                        ctx,
                                        x,
                                        y,
                                        z,
                                        mob,
                                        dims[0],
                                        dims[1],
                                        dims[2],
                                        canPassDoors,
                                        canOpenDoors,
                                        ChunkEpochPathTypeCache::getPathTypeStatic
                                    );
                                    assertEquals(vanillaMob, fastMob,
                                        "evaluatePathTypeOfMob mismatch at (" + x + "," + y + "," + z + ")"
                                            + " dims=" + dims[0] + "x" + dims[1] + "x" + dims[2]
                                            + " passDoors=" + canPassDoors + " openDoors=" + canOpenDoors
                                            + " mobPos=" + mobPos);
                                }
                            }
                        }
                    }
                }
            }
        }

        // Cross-section neighbor mutation check: placing LAVA in adjacent section (x=16, z=12) must
        // IMMEDIATELY flip (x=15, y=64, z=12) from WALKABLE to FIRE_IN_NEIGHBOR even if section 0's
        // epoch did not change, proving neighbor-dependent PathTypes are never stale-cached!
        final Mob probeMob = mock(Mob.class);
        when(probeMob.level()).thenReturn(null);
        when(probeMob.blockPosition()).thenReturn(new BlockPos(12, 64, 12));
        final PathfindingContext neighborCtx = new PathfindingContext(level, probeMob);
        assertEquals(PathType.WALKABLE, ChunkEpochPathTypeCache.getPathTypeStatic(neighborCtx, 15, 64, 12));
        worldBlocks.put(new BlockPos(16, 64, 12), Blocks.LAVA.defaultBlockState());
        assertEquals(PathType.FIRE_IN_NEIGHBOR, ChunkEpochPathTypeCache.getPathTypeStatic(neighborCtx, 15, 64, 12));
        assertEquals(
            WalkNodeEvaluator.getPathTypeStatic(neighborCtx, new BlockPos.MutableBlockPos(15, 64, 12)),
            ChunkEpochPathTypeCache.getPathTypeStatic(neighborCtx, 15, 64, 12)
        );

        // Verify large-mob BIG_MOBS_CLOSE_TO_DANGER capping and custom malus profile parity
        final Mob largeCustomMob = mock(Mob.class);
        when(largeCustomMob.level()).thenReturn(null);
        when(largeCustomMob.blockPosition()).thenReturn(new BlockPos(12, 64, 12));
        when(largeCustomMob.getPathfindingMalus(any(PathType.class))).thenAnswer(inv -> {
            final PathType pt = inv.getArgument(0);
            if (pt == PathType.WATER) {
                return 12.0F;
            }
            if (pt == PathType.FIRE) {
                return 0.0F;
            }
            return pt.getMalus();
        });
        final PathfindingContext largeCtx = new PathfindingContext(level, largeCustomMob);
        final TestWalkNodeEvaluator largeVanillaEval = new TestWalkNodeEvaluator(largeCustomMob, 2, 2, 2, true, true);
        boolean sawBigMobDangerCap = false;
        for (int x = 13; x <= 17; x++) {
            for (int z = 13; z <= 17; z++) {
                final PathType expected = largeVanillaEval.getPathTypeOfMob(largeCtx, x, 64, z, largeCustomMob);
                final PathType actual = ChunkEpochPathTypeCache.evaluatePathTypeOfMob(
                    largeCtx, x, 64, z, largeCustomMob, 2, 2, 2, true, true, largeVanillaEval::getPathType
                );
                assertEquals(expected, actual, "Custom-malus large mob mismatch at (" + x + ",64," + z + ")");
                if (expected == PathType.BIG_MOBS_CLOSE_TO_DANGER) {
                    sawBigMobDangerCap = true;
                }
            }
        }
        assertTrue(sawBigMobDangerCap, "Test matrix must exercise BIG_MOBS_CLOSE_TO_DANGER capping branch");
    }

    /**
     * Subclass exposing protected {@link WalkNodeEvaluator} fields so tests can invoke the real
     * vanilla {@link WalkNodeEvaluator#getPathTypeOfMob} directly without a full server world.
     */
    private static final class TestWalkNodeEvaluator extends WalkNodeEvaluator {
        TestWalkNodeEvaluator(
            final Mob mob,
            final int width,
            final int height,
            final int depth,
            final boolean canPassDoors,
            final boolean canOpenDoors
        ) {
            this.mob = mob;
            this.entityWidth = width;
            this.entityHeight = height;
            this.entityDepth = depth;
            this.canPassDoors = canPassDoors;
            this.canOpenDoors = canOpenDoors;
        }
    }
}
