package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bit-exact parity and fuzz verification tests for {@link StationaryFloorCollisionGuard}
 * against vanilla {@link VoxelShape#collide(Direction.Axis, AABB, double)} and Moonrise
 * {@link CollisionUtil#performCollisions(Vec3, AABB, List, List)} ({@code goldleaf-ADR-038},
 * {@code ADR-131}).
 */
class StationaryFloorCollisionGuardTest {

    private static Strategy<BlockState> blockStrategy;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    }

    @Test
    void fullCubeCollisionBlockDistinguishesTrueFullCubesFromNonFullAndDynamicBlocks() {
        assertTrue(
            StationaryFloorCollisionGuard.Config.defaults().enabled(),
            "Lossless StationaryFloorCollisionGuard must default enabled"
        );
        assertEquals(CollisionUtil.COLLISION_EPSILON, StationaryFloorCollisionGuard.COLLISION_EPSILON);

        final BlockPos pos = new BlockPos(0, 63, 0);

        // Verified static full-cube blocks
        final BlockState[] fullCubeStates = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.OAK_PLANKS.defaultBlockState(),
            Blocks.COBBLESTONE.defaultBlockState(),
            Blocks.BEDROCK.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.OBSIDIAN.defaultBlockState(),
            Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE)
        };
        for (final BlockState state : fullCubeStates) {
            assertTrue(
                StationaryFloorCollisionGuard.isFullCubeCollisionBlock(state, EmptyBlockGetter.INSTANCE, pos),
                "Expected full-cube collision block for " + state
            );
        }

        // Non-full-cube, empty, fluid, and dynamic-shape blocks MUST return false
        final BlockState[] nonFullOrDynamicStates = {
            Blocks.AIR.defaultBlockState(),
            Blocks.CAVE_AIR.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.LAVA.defaultBlockState(),
            Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP),
            Blocks.STONE_SLAB.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState(),
            Blocks.COBBLESTONE_STAIRS.defaultBlockState(),
            Blocks.SOUL_SAND.defaultBlockState(),
            Blocks.HONEY_BLOCK.defaultBlockState(),
            Blocks.MUD.defaultBlockState(),
            Blocks.FARMLAND.defaultBlockState(),
            Blocks.DIRT_PATH.defaultBlockState(),
            Blocks.CHEST.defaultBlockState(),
            Blocks.ENDER_CHEST.defaultBlockState(),
            Blocks.SHULKER_BOX.defaultBlockState(),
            Blocks.PALE_MOSS_CARPET.defaultBlockState(),
            Blocks.MOSS_CARPET.defaultBlockState(),
            Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1),
            Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 8),
            Blocks.POWDER_SNOW.defaultBlockState(),
            Blocks.SCAFFOLDING.defaultBlockState(),
            Blocks.COBWEB.defaultBlockState(),
            Blocks.MOVING_PISTON.defaultBlockState(),
            Blocks.OAK_FENCE.defaultBlockState(),
            Blocks.COBBLESTONE_WALL.defaultBlockState(),
            Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, false),
            Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true),
            Blocks.OAK_DOOR.defaultBlockState(),
            Blocks.IRON_BARS.defaultBlockState(),
            Blocks.GLASS_PANE.defaultBlockState(),
            Blocks.CACTUS.defaultBlockState(),
            Blocks.COMPOSTER.defaultBlockState(),
            Blocks.LECTERN.defaultBlockState(),
            Blocks.BELL.defaultBlockState(),
            Blocks.GRINDSTONE.defaultBlockState(),
            Blocks.BAMBOO.defaultBlockState()
        };
        for (final BlockState state : nonFullOrDynamicStates) {
            assertFalse(
                StationaryFloorCollisionGuard.isFullCubeCollisionBlock(state, EmptyBlockGetter.INSTANCE, pos),
                "Expected fail-closed false for non-full-cube or dynamic block " + state
            );
        }

        // Null inputs must fail closed
        assertFalse(StationaryFloorCollisionGuard.isFullCubeCollisionBlock(null, EmptyBlockGetter.INSTANCE, pos));
        assertFalse(StationaryFloorCollisionGuard.isFullCubeCollisionBlock(Blocks.STONE.defaultBlockState(), null, pos));
        assertFalse(StationaryFloorCollisionGuard.isFullCubeCollisionBlock(Blocks.STONE.defaultBlockState(), EmptyBlockGetter.INSTANCE, null));
    }

    @Test
    void sectionEpochIncrementImmediatelyInvalidatesCachedFloorProofOnSameTick() {
        final PalettedContainer<BlockState> states =
            new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy, null);
        final LevelChunkSection section = new LevelChunkSection(states, null);
        final int supportX = 2;
        final int floorY = 64;
        final int supportYLocal = (floorY - 1) & 15; // 15
        final int supportZ = 4;
        final BlockPos supportPos = new BlockPos(supportX, floorY - 1, supportZ);

        // Place full-cube STONE beneath entity
        section.setBlockState(supportX, supportYLocal, supportZ, Blocks.STONE.defaultBlockState());
        final int initialEpoch = section.paper$getSectionEpoch();

        final AABB villagerBox = new AABB(2.2, 64.0, 4.2, 2.8, 65.95, 4.8);
        final Vec3 gravityTick = new Vec3(0.0, -0.0784000015258789, 0.0);
        final long chunkKey = 0L;
        final int sectionIdx = 7;

        final StationaryFloorCollisionGuard guard = new StationaryFloorCollisionGuard();
        final AtomicInteger verifierCalls = new AtomicInteger();

        // Tick 1: cache miss -> calls verifier once and caches proof
        assertTrue(guard.tryShortCircuit(
            villagerBox,
            gravityTick,
            section,
            chunkKey,
            sectionIdx,
            supportX,
            floorY,
            supportZ,
            () -> {
                verifierCalls.incrementAndGet();
                return StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                    section.getBlockState(supportX, supportYLocal, supportZ),
                    EmptyBlockGetter.INSTANCE,
                    supportPos
                );
            }
        ));
        assertEquals(1, verifierCalls.get());
        assertTrue(guard.isCacheValid());
        assertEquals(initialEpoch, guard.cachedSectionEpoch());

        // Ticks 2..10: cache hit -> ZERO calls to verifier
        for (int tick = 2; tick <= 10; tick++) {
            assertTrue(guard.tryShortCircuit(
                villagerBox,
                gravityTick,
                section,
                chunkKey,
                sectionIdx,
                supportX,
                floorY,
                supportZ,
                () -> {
                    verifierCalls.incrementAndGet();
                    return true;
                }
            ));
        }
        assertEquals(1, verifierCalls.get(), "Repeat ticks at unchanged sectionEpoch must hit cache without re-verifying");

        // Break floor block -> sectionEpoch++ -> IMMEDIATE miss and fail-closed false on the very same tick
        section.setBlockState(supportX, supportYLocal, supportZ, Blocks.AIR.defaultBlockState());
        assertNotEquals(initialEpoch, section.paper$getSectionEpoch());
        assertFalse(guard.tryShortCircuit(
            villagerBox,
            gravityTick,
            section,
            chunkKey,
            sectionIdx,
            supportX,
            floorY,
            supportZ,
            () -> {
                verifierCalls.incrementAndGet();
                return StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                    section.getBlockState(supportX, supportYLocal, supportZ),
                    EmptyBlockGetter.INSTANCE,
                    supportPos
                );
            }
        ));
        assertFalse(guard.isCacheValid(), "Broken floor must invalidate cache on the exact same tick");

        // Replace with SOUL_SAND (non-full-cube) -> must still return false
        section.setBlockState(supportX, supportYLocal, supportZ, Blocks.SOUL_SAND.defaultBlockState());
        assertFalse(guard.tryShortCircuit(
            villagerBox,
            gravityTick,
            section,
            chunkKey,
            sectionIdx,
            supportX,
            floorY,
            supportZ,
            () -> StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                section.getBlockState(supportX, supportYLocal, supportZ),
                EmptyBlockGetter.INSTANCE,
                supportPos
            )
        ));
        assertFalse(guard.isCacheValid());

        // Restore STONE -> re-populates cache; mutate unrelated block -> epoch bumps -> re-verifies live and refreshes
        section.setBlockState(supportX, supportYLocal, supportZ, Blocks.STONE.defaultBlockState());
        verifierCalls.set(0);
        assertTrue(guard.tryShortCircuit(
            villagerBox,
            gravityTick,
            section,
            chunkKey,
            sectionIdx,
            supportX,
            floorY,
            supportZ,
            () -> {
                verifierCalls.incrementAndGet();
                return StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                    section.getBlockState(supportX, supportYLocal, supportZ),
                    EmptyBlockGetter.INSTANCE,
                    supportPos
                );
            }
        ));
        assertEquals(1, verifierCalls.get());
        final int epochWithStone = section.paper$getSectionEpoch();

        section.setBlockState(10, 10, 10, Blocks.DIRT.defaultBlockState());
        assertNotEquals(epochWithStone, section.paper$getSectionEpoch());
        assertTrue(guard.tryShortCircuit(
            villagerBox,
            gravityTick,
            section,
            chunkKey,
            sectionIdx,
            supportX,
            floorY,
            supportZ,
            () -> {
                verifierCalls.incrementAndGet();
                return StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                    section.getBlockState(supportX, supportYLocal, supportZ),
                    EmptyBlockGetter.INSTANCE,
                    supportPos
                );
            }
        ));
        assertEquals(2, verifierCalls.get(), "Epoch bump must trigger live re-verification");
        assertEquals(section.paper$getSectionEpoch(), guard.cachedSectionEpoch());

        // Primitive canShortCircuitZero: sectionEpoch++ immediately invalidates and returns false on the same tick
        final StationaryFloorCollisionGuard primitiveGuard = new StationaryFloorCollisionGuard();
        assertTrue(primitiveGuard.canShortCircuitZero(villagerBox, gravityTick, supportX, floorY, supportZ, 100, true));
        assertTrue(primitiveGuard.canShortCircuitZero(villagerBox, gravityTick, supportX, floorY, supportZ, 100, true));
        assertFalse(
            primitiveGuard.canShortCircuitZero(villagerBox, gravityTick, supportX, floorY, supportZ, 101, true),
            "sectionEpoch++ must immediately invalidate cached proof and return false on the same tick"
        );
        assertFalse(primitiveGuard.isCacheValid());

        // Disabled config must never short-circuit
        final StationaryFloorCollisionGuard disabledGuard =
            new StationaryFloorCollisionGuard(new StationaryFloorCollisionGuard.Config(false));
        assertFalse(disabledGuard.tryShortCircuit(
            villagerBox, gravityTick, section, chunkKey, sectionIdx, supportX, floorY, supportZ, () -> true
        ));
        assertFalse(disabledGuard.canShortCircuitZero(villagerBox, gravityTick, supportX, floorY, supportZ, 100, true));
    }

    @Test
    void edgeCasesAroundEpsilonNonIntegerFloorsNonFiniteAndDegenerateBoxesFailClosed() {
        final double eps = StationaryFloorCollisionGuard.COLLISION_EPSILON;
        final StationaryFloorCollisionGuard guard = new StationaryFloorCollisionGuard();
        final Vec3 gravity = new Vec3(0.0, -0.0784, 0.0);

        // Exact integer floor with valid overlap (> eps) succeeds (including negative coords)
        assertTrue(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            -42.0 + 0.1, -32.0, -17.0 + 0.1, -42.0 + 0.7, -30.2, -17.0 + 0.7, -42, -32, -17
        ));
        assertTrue(guard.canShortCircuitZero(
            new AABB(-41.9, -32.0, -16.9, -41.3, -30.2, -16.3), gravity, -42, -32, -17, 1, true
        ));

        // Non-zero horizontal movement, non-negative vertical movement, non-finite values, sub-ULP moveY
        final AABB validBox = new AABB(0.2, 64.0, 0.2, 0.8, 65.8, 0.8);
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(1.0E-9, -0.08, 0.0), 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(0.0, -0.08, -1.0E-9), 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, Vec3.ZERO, 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(0.0, 0.08, 0.0), 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(0.0, Double.NaN, 0.0), 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(0.0, Double.NEGATIVE_INFINITY, 0.0), 0, 64, 0, 1, true));
        assertFalse(guard.canShortCircuitZero(validBox, new Vec3(0.0, -1.0E-20, 0.0), 0, 64, 0, 1, true));

        // Non-integer minY (slab, soul sand, honey, farmland, slightly airborne/sunk)
        final double[] invalidMinYs = {
            63.5, 63.875, 63.9375, 64.0 + eps, 64.0 - eps, 64.0 + Math.ulp(64.0), 64.0 - Math.ulp(64.0)
        };
        for (final double y : invalidMinYs) {
            assertFalse(
                StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(0.2, y, 0.2, 0.8, y + 1.8, 0.8, 0, 64, 0),
                "Non-integer minY=" + y + " must fail closed"
            );
        }

        // Overlap boundary right at COLLISION_EPSILON (<= 1.0E-7 must fail closed; > 1.0E-7 passes)
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            -0.5, 64.0, 0.2, eps, 65.8, 0.8, 0, 64, 0
        ));
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            1.0 - eps, 64.0, 0.2, 1.5, 65.8, 0.8, 0, 64, 0
        ));
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            0.2, 64.0, -0.5, 0.8, 65.8, eps, 0, 64, 0
        ));
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            0.2, 64.0, 1.0 - eps, 0.8, 65.8, 1.5, 0, 64, 0
        ));
        assertTrue(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            -0.5, 64.0, 0.2, eps * 2.0, 65.8, 0.8, 0, 64, 0
        ));
        assertTrue(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            1.0 - eps * 2.0, 64.0, 0.2, 1.5, 65.8, 0.8, 0, 64, 0
        ));

        // Degenerate AABB (zero height or height <= eps)
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            0.2, 64.0, 0.2, 0.8, 64.0, 0.8, 0, 64, 0
        ));
        assertFalse(StationaryFloorCollisionGuard.isExactFullCubeFloorOverlap(
            0.2, 64.0, 0.2, 0.8, 64.0 + eps, 0.8, 0, 64, 0
        ));
    }

    @Test
    void randomizedFuzz20000CasesZeroDiscrepanciesAgainstVanillaAndMoonriseCollision() {
        final Random rng = new Random(0x57A710FA1000L);
        final BlockState[] candidateFloorBlocks = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.OAK_PLANKS.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP),
            Blocks.SOUL_SAND.defaultBlockState(),
            Blocks.HONEY_BLOCK.defaultBlockState(),
            Blocks.MUD.defaultBlockState(),
            Blocks.FARMLAND.defaultBlockState(),
            Blocks.CHEST.defaultBlockState(),
            Blocks.MOSS_CARPET.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState(),
            Blocks.POWDER_SNOW.defaultBlockState(),
            Blocks.OAK_FENCE.defaultBlockState(),
            Blocks.OAK_TRAPDOOR.defaultBlockState(),
            Blocks.SHULKER_BOX.defaultBlockState()
        };

        final int totalCases = 20_000;
        int shortCircuitTrueCount = 0;
        int shortCircuitFalseCount = 0;
        int discrepancies = 0;

        final List<VoxelShape> voxels = new ArrayList<>(1);
        final List<AABB> aabbs = new ArrayList<>(1);
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        for (int i = 0; i < totalCases; i++) {
            final int sx = rng.nextInt(4001) - 2000;
            final int floorY = rng.nextInt(384) - 64;
            final int sz = rng.nextInt(4001) - 2000;
            mutablePos.set(sx, floorY - 1, sz);

            // Pick floor block (~60% full cubes, ~40% non-full/dynamic blocks)
            final BlockState floorState = rng.nextInt(5) < 3
                ? candidateFloorBlocks[rng.nextInt(4)]
                : candidateFloorBlocks[4 + rng.nextInt(candidateFloorBlocks.length - 4)];
            final boolean isFullCube = StationaryFloorCollisionGuard.isFullCubeCollisionBlock(
                floorState, EmptyBlockGetter.INSTANCE, mutablePos
            );

            // Generate AABB: mix interior, edge-straddling around 1.0E-7, and non-integer Ys
            final double width = 0.2 + rng.nextDouble() * 1.4;
            final double height = switch (rng.nextInt(12)) {
                case 0 -> 0.0; // degenerate
                case 1 -> StationaryFloorCollisionGuard.COLLISION_EPSILON * 0.5;
                default -> 0.5 + rng.nextDouble() * 2.0;
            };
            final double minX = switch (rng.nextInt(6)) {
                case 0 -> sx + 1.0 - StationaryFloorCollisionGuard.COLLISION_EPSILON * (0.2 + rng.nextDouble() * 2.5);
                case 1 -> sx - width + StationaryFloorCollisionGuard.COLLISION_EPSILON * (0.2 + rng.nextDouble() * 2.5);
                case 2, 3 -> sx + rng.nextDouble() * 0.8; // interior overlap
                default -> sx - 0.8 + rng.nextDouble() * 2.6;
            };
            final double minZ = switch (rng.nextInt(6)) {
                case 0 -> sz + 1.0 - StationaryFloorCollisionGuard.COLLISION_EPSILON * (0.2 + rng.nextDouble() * 2.5);
                case 1 -> sz - width + StationaryFloorCollisionGuard.COLLISION_EPSILON * (0.2 + rng.nextDouble() * 2.5);
                case 2, 3 -> sz + rng.nextDouble() * 0.8; // interior overlap
                default -> sz - 0.8 + rng.nextDouble() * 2.6;
            };
            final double minY = switch (rng.nextInt(8)) {
                case 0, 1, 2, 3, 4 -> (double) floorY; // exact integer Y
                case 5 -> floorY - 0.5;                // slab
                case 6 -> floorY - 0.125;              // soul sand / mud
                default -> rng.nextBoolean() ? floorY - 0.0625 : floorY + (rng.nextDouble() - 0.5) * 1.0E-5;
            };
            final AABB box = new AABB(minX, minY, minZ, minX + width, minY + height, minZ + width);

            // Generate movement vector: mix pure gravity, tiny/large downward, horizontal, zero, upward
            final double moveX = rng.nextInt(6) == 0 ? (rng.nextDouble() - 0.5) * 0.4 : 0.0;
            final double moveZ = rng.nextInt(6) == 0 ? (rng.nextDouble() - 0.5) * 0.4 : 0.0;
            final double moveY = switch (rng.nextInt(8)) {
                case 0, 1, 2, 3 -> -0.0784000015258789;
                case 4 -> -(1.0E-7 + rng.nextDouble() * 3.5);
                case 5 -> -1.0E-20; // sub-ULP underflow candidate
                case 6 -> 0.0;
                default -> rng.nextDouble() * 0.5;
            };
            final Vec3 movement = new Vec3(moveX, moveY, moveZ);

            final StationaryFloorCollisionGuard guard = new StationaryFloorCollisionGuard();
            final boolean shortCircuited = guard.canShortCircuitZero(
                box, movement, sx, floorY, sz, 1, isFullCube
            );

            if (shortCircuited) {
                shortCircuitTrueCount++;

                // Oracle 1: Vanilla VoxelShape#collide against the translated floor shape
                final VoxelShape floorShape = floorState.getCollisionShape(EmptyBlockGetter.INSTANCE, mutablePos);
                final VoxelShape worldFloorShape = floorShape.move(sx, floorY - 1, sz);
                final double vanillaY = worldFloorShape.collide(Direction.Axis.Y, box, moveY);

                // Oracle 2: Moonrise Entity#collide single-block cutDownwards + performCollisions path
                voxels.clear();
                aabbs.clear();
                final AABB initialCollisionBox = CollisionUtil.cutDownwards(box, moveY);
                final AABB floorAABB = new AABB(sx, floorY - 1, sz, sx + 1, floorY, sz + 1);
                if (floorShape == Shapes.block() && initialCollisionBox.intersects(floorAABB)) {
                    aabbs.add(floorAABB);
                } else if (!floorShape.isEmpty()) {
                    voxels.add(worldFloorShape);
                }
                final Vec3 moonriseCollided = CollisionUtil.performCollisions(movement, box, voxels, aabbs);

                if (vanillaY != 0.0D
                    || moonriseCollided.x != 0.0D
                    || moonriseCollided.y != 0.0D
                    || moonriseCollided.z != 0.0D) {
                    discrepancies++;
                }
            } else {
                shortCircuitFalseCount++;
            }
        }

        assertEquals(0, discrepancies, "Zero discrepancies permitted between StationaryFloorCollisionGuard and vanilla/Moonrise collision");
        assertTrue(
            shortCircuitTrueCount > 1_000,
            "Fuzz suite must exercise substantial true short-circuit coverage, got " + shortCircuitTrueCount
        );
        assertTrue(
            shortCircuitFalseCount > 1_000,
            "Fuzz suite must exercise substantial fail-closed false coverage, got " + shortCircuitFalseCount
        );
    }
}
