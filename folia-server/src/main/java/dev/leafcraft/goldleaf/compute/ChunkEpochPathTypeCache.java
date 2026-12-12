package dev.leafcraft.goldleaf.compute;

import java.util.Arrays;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Lazy per-{@link LevelChunkSection} 4-bit packed {@link PathType} nibble cache ({@code 2,048 B}
 * per active section) fenced by {@link LevelChunkSection#paper$getSectionEpoch()}, paired with
 * zero-allocation {@link net.minecraft.world.level.pathfinder.WalkNodeEvaluator} evaluation
 * helpers.
 *
 * <p><strong>Strict Context-Dependence Boundary:</strong>
 * <ul>
 *   <li>Only the single-block, context-independent classification of
 *       {@code WalkNodeEvaluator#getPathTypeFromState} is stored in section nibbles, and ONLY for
 *       static non-dynamic types ({@link PathType#OPEN}, {@link PathType#BLOCKED},
 *       {@link PathType#LEAVES}, {@link PathType#FIRE}, {@link PathType#DAMAGING},
 *       {@link PathType#DAMAGE_CAUTIOUS}, {@link PathType#STICKY_HONEY},
 *       {@link PathType#POWDER_SNOW}, {@link PathType#COCOA}).</li>
 *   <li>Dynamic/stateful block types (doors, trapdoors, fences/walls/gates, rails, water, lava)
 *       encode to {@link #SENTINEL_DYNAMIC_OVERRIDE} ({@code 15}) and ALWAYS bypass the nibble
 *       cache to evaluate live.</li>
 *   <li>Neighbor-dependent {@link #getPathTypeStatic(PathfindingContext, int, int, int)} and
 *       mob-dependent {@link #evaluatePathTypeOfMob} are NEVER stored in section nibbles; instead
 *       they query per-block state through {@link PathfindingContext#getPathTypeFromState} and
 *       eliminate vanilla {@link BlockPos.MutableBlockPos} and {@link java.util.EnumSet}
 *       allocations via a 27-bit primitive {@code int} mask.</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-038, ADR-131
 * @trace S-001, S-004, S-005, F-001
 */
@NullMarked
public final class ChunkEpochPathTypeCache {

    /**
     * Immutable standalone configuration for section-epoch PathType caching.
     *
     * @param enabled whether per-section 4-bit PathType nibble caching is active
     */
    public record Config(boolean enabled) {
        public static Config defaults() {
            return new Config(true);
        }
    }

    /** Functional supplier returning an encoded 4-bit PathType nibble ({@code 0..15}). */
    @FunctionalInterface
    public interface ByteSupplier {
        byte getAsByte();
    }

    /** Dispatches to {@code WalkNodeEvaluator#getPathType} (preserving subclass overrides). */
    @FunctionalInterface
    public interface PathTypeResolver {
        PathType getPathType(PathfindingContext context, int x, int y, int z);
    }

    /** Resolves a mob's pathfinding malus for a {@link PathType}. */
    @FunctionalInterface
    public interface MalusLookup {
        float getMalus(PathType pathType);
    }

    public static final int SECTION_VOLUME = 4096;
    public static final int NIBBLE_ARRAY_BYTES = SECTION_VOLUME >>> 1; // 2,048 bytes per section

    public static final byte SENTINEL_UNCOMPUTED = 0;
    public static final byte CODE_OPEN = 1;
    public static final byte CODE_BLOCKED = 2;
    public static final byte CODE_LEAVES = 3;
    public static final byte CODE_FIRE = 4;
    public static final byte CODE_DAMAGING = 5;
    public static final byte CODE_DAMAGE_CAUTIOUS = 6;
    public static final byte CODE_STICKY_HONEY = 7;
    public static final byte CODE_POWDER_SNOW = 8;
    public static final byte CODE_COCOA = 9;
    private static final byte MAX_STATIC_CODE = CODE_COCOA;
    /** Doors, trapdoors, fences/walls/gates, rails, fluids, and any context-dependent type. */
    public static final byte SENTINEL_DYNAMIC_OVERRIDE = 15;

    private static final PathType[] ALL_PATH_TYPES = PathType.values();
    private static final int BIT_FENCE = 1 << PathType.FENCE.ordinal();
    private static final int BIT_UNPASSABLE_RAIL = 1 << PathType.UNPASSABLE_RAIL.ordinal();

    private static final @Nullable PathType[] NIBBLE_TO_PATH_TYPE = new PathType[16];

    static {
        if (ALL_PATH_TYPES.length > Integer.SIZE) {
            throw new IllegalStateException(
                "PathType enum size (" + ALL_PATH_TYPES.length + ") exceeds 32-bit int bitmask capacity"
            );
        }
        NIBBLE_TO_PATH_TYPE[CODE_OPEN] = PathType.OPEN;
        NIBBLE_TO_PATH_TYPE[CODE_BLOCKED] = PathType.BLOCKED;
        NIBBLE_TO_PATH_TYPE[CODE_LEAVES] = PathType.LEAVES;
        NIBBLE_TO_PATH_TYPE[CODE_FIRE] = PathType.FIRE;
        NIBBLE_TO_PATH_TYPE[CODE_DAMAGING] = PathType.DAMAGING;
        NIBBLE_TO_PATH_TYPE[CODE_DAMAGE_CAUTIOUS] = PathType.DAMAGE_CAUTIOUS;
        NIBBLE_TO_PATH_TYPE[CODE_STICKY_HONEY] = PathType.STICKY_HONEY;
        NIBBLE_TO_PATH_TYPE[CODE_POWDER_SNOW] = PathType.POWDER_SNOW;
        NIBBLE_TO_PATH_TYPE[CODE_COCOA] = PathType.COCOA;
    }

    private byte @Nullable [] nibbles;
    private int cachedEpoch;

    /**
     * Computes the section-local YZX index {@code [0, 4095]} for world or section-relative
     * coordinates {@code (x, y, z)}.
     */
    public static int localIndex(final int x, final int y, final int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    /**
     * Encodes a single-block {@link PathType} into a 4-bit nibble. Static types encode to
     * {@code [1..9]}; doors, trapdoors, fences, rails, fluids, and all neighbor/mob-context types
     * encode to {@link #SENTINEL_DYNAMIC_OVERRIDE}.
     */
    public static byte encodePathType(final @Nullable PathType pathType) {
        if (pathType == null) {
            return SENTINEL_DYNAMIC_OVERRIDE;
        }
        return switch (pathType) {
            case OPEN -> CODE_OPEN;
            case BLOCKED -> CODE_BLOCKED;
            case LEAVES -> CODE_LEAVES;
            case FIRE -> CODE_FIRE;
            case DAMAGING -> CODE_DAMAGING;
            case DAMAGE_CAUTIOUS -> CODE_DAMAGE_CAUTIOUS;
            case STICKY_HONEY -> CODE_STICKY_HONEY;
            case POWDER_SNOW -> CODE_POWDER_SNOW;
            case COCOA -> CODE_COCOA;
            default -> SENTINEL_DYNAMIC_OVERRIDE;
        };
    }

    /**
     * Decodes a static 4-bit nibble ({@code 1..9}) back to its {@link PathType}, or returns
     * {@code null} for {@link #SENTINEL_UNCOMPUTED}, {@link #SENTINEL_DYNAMIC_OVERRIDE}, or
     * out-of-range codes.
     */
    public static @Nullable PathType decodePathType(final byte nibble) {
        final int idx = nibble & 0xFF;
        if (idx < 1 || idx > MAX_STATIC_CODE) {
            return null;
        }
        return NIBBLE_TO_PATH_TYPE[idx];
    }

    /**
     * Exact single-block classification mirroring {@code WalkNodeEvaluator#getPathTypeFromState}
     * for a loaded {@link BlockState} (returns {@link PathType#BLOCKED} when {@code null}).
     */
    public static PathType classifyBlockState(final @Nullable BlockState blockState) {
        if (blockState == null) {
            return PathType.BLOCKED;
        }
        if (blockState.isAir()) {
            return PathType.OPEN;
        }
        if (blockState.is(BlockTags.TRAPDOORS) || blockState.is(Blocks.LILY_PAD) || blockState.is(Blocks.BIG_DRIPLEAF)) {
            return PathType.TRAPDOOR;
        }
        if (blockState.is(Blocks.POWDER_SNOW)) {
            return PathType.POWDER_SNOW;
        }
        if (blockState.is(Blocks.CACTUS) || blockState.is(Blocks.SWEET_BERRY_BUSH)) {
            return PathType.DAMAGING;
        }
        if (blockState.is(Blocks.HONEY_BLOCK)) {
            return PathType.STICKY_HONEY;
        }
        if (blockState.is(Blocks.COCOA)) {
            return PathType.COCOA;
        }
        if (blockState.is(Blocks.WITHER_ROSE) || blockState.is(BlockTags.SPELEOTHEMS)) {
            return PathType.DAMAGE_CAUTIOUS;
        }
        final FluidState fluidState = blockState.getFluidState();
        if (fluidState.is(FluidTags.LAVA)) {
            return PathType.LAVA;
        }
        if (NodeEvaluator.isBurningBlock(blockState)) {
            return PathType.FIRE;
        }
        final Block block = blockState.getBlock();
        if (block instanceof DoorBlock door) {
            if (blockState.getValue(DoorBlock.OPEN)) {
                return PathType.DOOR_OPEN;
            }
            return door.type().canOpenByHand() ? PathType.DOOR_WOOD_CLOSED : PathType.DOOR_IRON_CLOSED;
        }
        if (block instanceof BaseRailBlock) {
            return PathType.RAIL;
        }
        if (block instanceof LeavesBlock) {
            return PathType.LEAVES;
        }
        if (blockState.is(BlockTags.FENCES)
            || blockState.is(BlockTags.WALLS)
            || (block instanceof FenceGateBlock && !blockState.getValue(FenceGateBlock.OPEN))) {
            return PathType.FENCE;
        }
        if (!blockState.isPathfindable(PathComputationType.LAND)) {
            return PathType.BLOCKED;
        }
        return fluidState.is(FluidTags.WATER) ? PathType.WATER : PathType.OPEN;
    }

    /**
     * Reads or computes the 4-bit nibble for {@code localIndex} fenced by {@code sectionEpoch}.
     *
     * <p>When {@code sectionEpoch} differs from the cached epoch, the 2,048-byte table is cleared
     * in O(1) before reading. Entries marked {@link #SENTINEL_DYNAMIC_OVERRIDE} always invoke
     * {@code classifier} live without trusting cached data.</p>
     */
    public byte getOrComputeNibble(
        final int sectionEpoch,
        final int localIndex,
        final ByteSupplier classifier
    ) {
        if ((localIndex & ~0xFFF) != 0) {
            throw new IndexOutOfBoundsException("localIndex out of range [0, 4095]: " + localIndex);
        }
        final byte[] table = this.ensureTableForEpoch(sectionEpoch);
        final byte existing = readNibble(table, localIndex);
        if (existing != SENTINEL_UNCOMPUTED && existing != SENTINEL_DYNAMIC_OVERRIDE) {
            return existing;
        }
        final byte computed = (byte) (classifier.getAsByte() & 0x0F);
        if (existing == SENTINEL_UNCOMPUTED) {
            writeNibble(table, localIndex, computed);
        }
        // Keep SENTINEL_DYNAMIC_OVERRIDE pinned until sectionEpoch advances so dynamic blocks never stale-cache.
        return computed;
    }

    /**
     * Installs an off-tick GPU/batch pre-baked 2,048-byte nibble table fenced by
     * {@code sectionEpoch} ({@code goldleaf-ADR-027} §3.5, {@code F-001}). Must be invoked on
     * the owning region thread when {@code sectionEpoch} matches the live section epoch.
     */
    public void installPrebakedNibbles(final int sectionEpoch, final byte[] prebaked2048) {
        if (prebaked2048 == null || prebaked2048.length != NIBBLE_ARRAY_BYTES) {
            throw new IllegalArgumentException(
                "prebaked2048 must have length " + NIBBLE_ARRAY_BYTES
            );
        }
        this.nibbles = prebaked2048.clone();
        this.cachedEpoch = sectionEpoch;
    }

    /**
     * Reads or computes the single-block {@link PathType} for {@code localIndex} fenced by
     * {@code sectionEpoch}. Static types are served from the 4-bit nibble table; dynamic/stateful
     * blocks ({@link #SENTINEL_DYNAMIC_OVERRIDE}) always invoke {@code liveClassifier}.
     */
    public PathType getOrComputePathType(
        final int sectionEpoch,
        final int localIndex,
        final Supplier<PathType> liveClassifier
    ) {
        if ((localIndex & ~0xFFF) != 0) {
            throw new IndexOutOfBoundsException("localIndex out of range [0, 4095]: " + localIndex);
        }
        final byte[] table = this.ensureTableForEpoch(sectionEpoch);
        final byte existing = readNibble(table, localIndex);
        if (existing >= 1 && existing <= MAX_STATIC_CODE) {
            final PathType decoded = NIBBLE_TO_PATH_TYPE[existing];
            if (decoded != null) {
                return decoded;
            }
        }
        if (existing == SENTINEL_DYNAMIC_OVERRIDE) {
            return liveClassifier.get();
        }
        final PathType resolved = liveClassifier.get();
        final byte encoded = encodePathType(resolved);
        writeNibble(table, localIndex, encoded);
        return resolved;
    }

    /**
     * Section-backed single-block {@link PathType} lookup using
     * {@link LevelChunkSection#paper$getSectionEpoch()} with an O(1) zero-allocation fast path for
     * all-air sections.
     */
    public PathType getOrComputePathType(
        final LevelChunkSection section,
        final int x,
        final int y,
        final int z
    ) {
        if (section.hasOnlyAir()) {
            this.nibbles = null;
            this.cachedEpoch = section.paper$getSectionEpoch();
            return PathType.OPEN;
        }
        final int lx = x & 15;
        final int ly = y & 15;
        final int lz = z & 15;
        final int localIdx = (ly << 8) | (lz << 4) | lx;
        final int epoch = section.paper$getSectionEpoch();
        final byte[] table = this.ensureTableForEpoch(epoch);
        final byte existing = readNibble(table, localIdx);
        if (existing >= 1 && existing <= MAX_STATIC_CODE) {
            final PathType decoded = NIBBLE_TO_PATH_TYPE[existing];
            if (decoded != null) {
                return decoded;
            }
        }
        final PathType resolved = classifyBlockState(section.getBlockState(lx, ly, lz));
        if (existing == SENTINEL_UNCOMPUTED) {
            writeNibble(table, localIdx, encodePathType(resolved));
        }
        return resolved;
    }

    /**
     * Releases the backing 2,048-byte nibble array, forcing lazy re-allocation on the next probe.
     */
    public void invalidate() {
        this.nibbles = null;
    }

    public boolean isAllocated() {
        return this.nibbles != null;
    }

    public int cachedEpoch() {
        return this.cachedEpoch;
    }

    private byte[] ensureTableForEpoch(final int sectionEpoch) {
        byte[] table = this.nibbles;
        if (table == null) {
            table = new byte[NIBBLE_ARRAY_BYTES];
            this.nibbles = table;
            this.cachedEpoch = sectionEpoch;
        } else if (this.cachedEpoch != sectionEpoch) {
            Arrays.fill(table, (byte) 0);
            this.cachedEpoch = sectionEpoch;
        }
        return table;
    }

    private static byte readNibble(final byte[] table, final int localIndex) {
        final int packed = table[localIndex >>> 1] & 0xFF;
        return (byte) (((localIndex & 1) == 0) ? (packed & 0x0F) : ((packed >>> 4) & 0x0F));
    }

    private static void writeNibble(final byte[] table, final int localIndex, final byte nibble) {
        final int byteIdx = localIndex >>> 1;
        final int existing = table[byteIdx] & 0xFF;
        final int value = nibble & 0x0F;
        if ((localIndex & 1) == 0) {
            table[byteIdx] = (byte) ((existing & 0xF0) | value);
        } else {
            table[byteIdx] = (byte) ((existing & 0x0F) | (value << 4));
        }
    }

    // -------------------------------------------------------------------------
    // Zero-allocation WalkNodeEvaluator evaluation helpers (context-dependent,
    // never stored in single-section nibble caches)
    // -------------------------------------------------------------------------

    /**
     * Allocation-free equivalent of {@code WalkNodeEvaluator#getPathTypeStatic(PathfindingContext,
     * BlockPos.MutableBlockPos)} eliminating the per-call {@link BlockPos.MutableBlockPos}
     * allocation in {@code WalkNodeEvaluator#getPathType(PathfindingContext, int, int, int)}.
     */
    public static PathType getPathTypeStatic(
        final PathfindingContext context,
        final int x,
        final int y,
        final int z
    ) {
        final PathType blockPathType = context.getPathTypeFromState(x, y, z);
        if (blockPathType == PathType.OPEN && y >= context.level().getMinY() + 1) {
            return switch (context.getPathTypeFromState(x, y - 1, z)) {
                case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
                case FIRE -> PathType.FIRE;
                case DAMAGING -> PathType.DAMAGING;
                case STICKY_HONEY -> PathType.STICKY_HONEY;
                case POWDER_SNOW -> PathType.ON_TOP_OF_POWDER_SNOW;
                case DAMAGE_CAUTIOUS -> PathType.DAMAGE_CAUTIOUS;
                case TRAPDOOR -> PathType.ON_TOP_OF_TRAPDOOR;
                default -> checkNeighbourBlocks(context, x, y, z, PathType.WALKABLE);
            };
        }
        return blockPathType;
    }

    /**
     * Exact equivalent of {@code WalkNodeEvaluator#checkNeighbourBlocks} querying all 24 horizontal
     * neighbor columns around {@code (x, y, z)} without allocating any {@link BlockPos}.
     */
    public static PathType checkNeighbourBlocks(
        final PathfindingContext context,
        final int x,
        final int y,
        final int z,
        final PathType blockPathType
    ) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dz != 0) {
                        final PathType pathType = context.getPathTypeFromState(x + dx, y + dy, z + dz);
                        if (pathType == PathType.DAMAGING) {
                            return PathType.DAMAGING_IN_NEIGHBOR;
                        }
                        if (pathType == PathType.FIRE || pathType == PathType.LAVA) {
                            return PathType.FIRE_IN_NEIGHBOR;
                        }
                        if (pathType == PathType.WATER) {
                            return PathType.WATER_BORDER;
                        }
                        if (pathType == PathType.DAMAGE_CAUTIOUS) {
                            return PathType.DAMAGE_CAUTIOUS;
                        }
                    }
                }
            }
        }
        return blockPathType;
    }

    /**
     * Scans the mob bounding box {@code [x..x+entityWidth) x [y..y+entityHeight) x [z..z+entityDepth)}
     * into a 27-bit {@code int} {@link PathType} mask without allocating an
     * {@link java.util.EnumSet}.
     */
    public static int scanPathTypeMaskWithinMobBB(
        final PathfindingContext context,
        final int x,
        final int y,
        final int z,
        final int entityWidth,
        final int entityHeight,
        final int entityDepth,
        final BlockPos mobPosition,
        final boolean canPassDoors,
        final boolean canOpenDoors,
        final PathTypeResolver resolver
    ) {
        int mask = 0;
        byte mobOffRailState = 0; // 0 = unchecked, 1 = on rail, 2 = not on rail
        for (int dx = 0; dx < entityWidth; dx++) {
            for (int dy = 0; dy < entityHeight; dy++) {
                for (int dz = 0; dz < entityDepth; dz++) {
                    PathType blockType = resolver.getPathType(context, x + dx, y + dy, z + dz);
                    if (blockType == PathType.DOOR_WOOD_CLOSED && canOpenDoors && canPassDoors) {
                        blockType = PathType.WALKABLE_DOOR;
                    }
                    if (blockType == PathType.DOOR_OPEN && !canPassDoors) {
                        blockType = PathType.BLOCKED;
                    }
                    if (blockType == PathType.RAIL) {
                        if (mobOffRailState == 0) {
                            final boolean onRail =
                                resolver.getPathType(context, mobPosition.getX(), mobPosition.getY(), mobPosition.getZ()) == PathType.RAIL
                                    || resolver.getPathType(context, mobPosition.getX(), mobPosition.getY() - 1, mobPosition.getZ()) == PathType.RAIL;
                            mobOffRailState = onRail ? (byte) 1 : (byte) 2;
                        }
                        if (mobOffRailState == 2) {
                            blockType = PathType.UNPASSABLE_RAIL;
                        }
                    }
                    mask |= (1 << blockType.ordinal());
                }
            }
        }
        return mask;
    }

    /**
     * Zero-allocation exact equivalent of {@code WalkNodeEvaluator#getPathTypeOfMob} eliminating
     * per-probe {@link java.util.EnumSet} and {@link BlockPos.MutableBlockPos} allocations while
     * preserving exact ordinal tie-breaking, large-mob danger capping, and subclass
     * {@code getPathType} dispatch.
     */
    public static PathType evaluatePathTypeOfMob(
        final PathfindingContext context,
        final int x,
        final int y,
        final int z,
        final Mob mob,
        final int entityWidth,
        final int entityHeight,
        final int entityDepth,
        final boolean canPassDoors,
        final boolean canOpenDoors,
        final PathTypeResolver resolver
    ) {
        return evaluatePathTypeOfMob(
            context,
            x,
            y,
            z,
            mob.blockPosition(),
            entityWidth,
            entityHeight,
            entityDepth,
            canPassDoors,
            canOpenDoors,
            mob::getPathfindingMalus,
            resolver
        );
    }

    /**
     * Decoupled malus-lookup overload of {@link #evaluatePathTypeOfMob} enabling direct parity
     * testing across arbitrary mob dimension and malus profiles.
     */
    public static PathType evaluatePathTypeOfMob(
        final PathfindingContext context,
        final int x,
        final int y,
        final int z,
        final BlockPos mobPosition,
        final int entityWidth,
        final int entityHeight,
        final int entityDepth,
        final boolean canPassDoors,
        final boolean canOpenDoors,
        final MalusLookup malusLookup,
        final PathTypeResolver resolver
    ) {
        int mask = 0;
        PathType rawOriginType = null;
        byte mobOffRailState = 0; // 0 = unchecked, 1 = on rail, 2 = not on rail

        for (int dx = 0; dx < entityWidth; dx++) {
            for (int dy = 0; dy < entityHeight; dy++) {
                for (int dz = 0; dz < entityDepth; dz++) {
                    PathType blockType = resolver.getPathType(context, x + dx, y + dy, z + dz);
                    if (dx == 0 && dy == 0 && dz == 0) {
                        rawOriginType = blockType;
                    }
                    if (blockType == PathType.DOOR_WOOD_CLOSED && canOpenDoors && canPassDoors) {
                        blockType = PathType.WALKABLE_DOOR;
                    }
                    if (blockType == PathType.DOOR_OPEN && !canPassDoors) {
                        blockType = PathType.BLOCKED;
                    }
                    if (blockType == PathType.RAIL) {
                        if (mobOffRailState == 0) {
                            final boolean onRail =
                                resolver.getPathType(context, mobPosition.getX(), mobPosition.getY(), mobPosition.getZ()) == PathType.RAIL
                                    || resolver.getPathType(context, mobPosition.getX(), mobPosition.getY() - 1, mobPosition.getZ()) == PathType.RAIL;
                            mobOffRailState = onRail ? (byte) 1 : (byte) 2;
                        }
                        if (mobOffRailState == 2) {
                            blockType = PathType.UNPASSABLE_RAIL;
                        }
                    }
                    mask |= (1 << blockType.ordinal());
                }
            }
        }

        if (Integer.bitCount(mask) == 1) {
            return ALL_PATH_TYPES[Integer.numberOfTrailingZeros(mask)];
        }
        if ((mask & BIT_FENCE) != 0) {
            return PathType.FENCE;
        }
        if ((mask & BIT_UNPASSABLE_RAIL) != 0) {
            return PathType.UNPASSABLE_RAIL;
        }

        PathType highestMalusPathTypeWithinBB = PathType.BLOCKED;
        float highestMalusWithinBB = malusLookup.getMalus(highestMalusPathTypeWithinBB);

        int iter = mask;
        while (iter != 0) {
            final int ordinal = Integer.numberOfTrailingZeros(iter);
            iter &= iter - 1;
            final PathType pathType = ALL_PATH_TYPES[ordinal];
            final float malusForPathType = malusLookup.getMalus(pathType);
            if (malusForPathType < 0.0F) {
                return pathType;
            }
            if (malusForPathType >= highestMalusWithinBB) {
                highestMalusWithinBB = malusForPathType;
                highestMalusPathTypeWithinBB = pathType;
            }
        }

        final PathType currentNodePathType = rawOriginType != null ? rawOriginType : resolver.getPathType(context, x, y, z);
        if (entityWidth > 1) {
            final boolean isCurrentNodeCheaper = malusLookup.getMalus(currentNodePathType) < highestMalusWithinBB;
            final boolean capMalusDueToCheapNode =
                isCurrentNodeCheaper && malusLookup.getMalus(PathType.BIG_MOBS_CLOSE_TO_DANGER) < highestMalusWithinBB;
            return capMalusDueToCheapNode ? PathType.BIG_MOBS_CLOSE_TO_DANGER : highestMalusPathTypeWithinBB;
        }
        return currentNodePathType == PathType.OPEN
            && highestMalusPathTypeWithinBB != PathType.OPEN
            && highestMalusWithinBB == 0.0F
            ? PathType.OPEN
            : highestMalusPathTypeWithinBB;
    }
}
