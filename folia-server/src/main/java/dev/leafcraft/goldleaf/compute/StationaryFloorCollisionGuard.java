package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.patches.collisions.CollisionUtil;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Bit-exact stationary full-cube floor proof and per-entity section-epoch cache for
 * {@link net.minecraft.world.entity.Entity#collide(Vec3)}.
 *
 * <p><strong>Mathematical Soundness Proof:</strong>
 * Suppose an entity attempts a strictly downward-only movement {@code (0.0, moveY, 0.0)} with
 * finite {@code moveY < 0.0} and {@code (double) floorY + moveY < (double) floorY} (no ULP
 * underflow in {@link CollisionUtil#cutDownwards(AABB, double)}). Suppose its non-degenerate
 * bounding box ({@code maxY - minY > COLLISION_EPSILON}) sits on the exact integer plane
 * {@code minY == (double) floorY}, and directly beneath it at
 * {@code (supportBlockX, floorY - 1, supportBlockZ)} lies a non-dynamic full-cube solid block
 * ({@link Shapes#block()} / {@link Block#isShapeFullBlock(VoxelShape)}) whose X and Z extents
 * strictly overlap the entity AABB by more than {@link CollisionUtil#COLLISION_EPSILON}
 * ({@code 1.0E-7}). Then {@link CollisionUtil#collideY(AABB, AABB, double)} against that support
 * block clamps {@code moveY} to {@code 0.0} ({@code floorY - floorY == 0.0}), X/Z movement is
 * already {@code 0.0}, step-up logic does not execute, and {@code Entity#collide(movement)} is
 * mathematically guaranteed to return {@link Vec3#ZERO}.</p>
 *
 * <p>All non-full-cube blocks (slabs, stairs, soul sand, honey, mud, farmland, chests, carpets,
 * fences, trapdoors, snow layers, cobwebs) and all dynamic-shape blocks (shulker boxes, moving
 * pistons, powder snow, scaffolding, bamboo) fail closed ({@code return false}). Every cached
 * proof is fenced by {@link LevelChunkSection#paper$getSectionEpoch()} so any block mutation
 * invalidates on tick {@code 0} ({@code S-001}, {@code S-004}, {@code S-005}, {@code F-001}).</p>
 *
 * @governedBy goldleaf-ADR-038, ADR-131
 * @trace S-001, S-004, S-005, F-001
 */
@NullMarked
public final class StationaryFloorCollisionGuard {

    /** Vanilla/Moonrise collision epsilon ({@code 1.0E-7}). */
    public static final double COLLISION_EPSILON = CollisionUtil.COLLISION_EPSILON;

    /**
     * Immutable standalone configuration for stationary full-cube floor collision short-circuiting.
     *
     * @param enabled whether the lossless stationary floor collision guard is active (defaults to {@code true})
     */
    public record Config(boolean enabled) {
        public static Config defaults() {
            return new Config(true);
        }
    }

    private final Config config;
    private long cachedChunkKey;
    private int cachedSectionIdx;
    private int cachedSectionEpoch;
    private int cachedFloorY;
    private int cachedSupportBlockX;
    private int cachedSupportBlockZ;
    private boolean valid;

    public StationaryFloorCollisionGuard() {
        this(Config.defaults());
    }

    public StationaryFloorCollisionGuard(final Config config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public Config config() {
        return this.config;
    }

    public boolean isCacheValid() {
        return this.valid;
    }

    public long cachedChunkKey() {
        return this.cachedChunkKey;
    }

    public int cachedSectionIdx() {
        return this.cachedSectionIdx;
    }

    public int cachedSectionEpoch() {
        return this.cachedSectionEpoch;
    }

    public int cachedFloorY() {
        return this.cachedFloorY;
    }

    public int cachedSupportBlockX() {
        return this.cachedSupportBlockX;
    }

    public int cachedSupportBlockZ() {
        return this.cachedSupportBlockZ;
    }

    /**
     * Returns {@code true} iff {@code (moveX, moveY, moveZ)} is a finite, strictly downward-only
     * displacement that changes {@code floorY} in IEEE-754 double precision so
     * {@link CollisionUtil#cutDownwards(AABB, double)} strictly intersects the block beneath
     * {@code floorY}.
     */
    public static boolean isDownwardOnlyMovement(
        final double moveX,
        final double moveY,
        final double moveZ,
        final int floorY
    ) {
        if (!Double.isFinite(moveX) || !Double.isFinite(moveY) || !Double.isFinite(moveZ)) {
            return false;
        }
        if (moveX != 0.0D || moveZ != 0.0D || !(moveY < 0.0D)) {
            return false;
        }
        final double floor = (double) floorY;
        return (floor + moveY) < floor;
    }

    /**
     * Verifies the exact full-cube floor geometric overlap precondition against a unit block at
     * {@code [supportBlockX, floorY - 1, supportBlockZ] -> [supportBlockX + 1, floorY, supportBlockZ + 1]}.
     */
    public static boolean isExactFullCubeFloorOverlap(
        final @Nullable AABB box,
        final int supportBlockX,
        final int floorY,
        final int supportBlockZ
    ) {
        if (box == null) {
            return false;
        }
        return isExactFullCubeFloorOverlap(
            box.minX,
            box.minY,
            box.minZ,
            box.maxX,
            box.maxY,
            box.maxZ,
            supportBlockX,
            floorY,
            supportBlockZ
        );
    }

    /**
     * Verifies the exact full-cube floor geometric overlap precondition matching
     * {@link CollisionUtil#collideY(AABB, AABB, double)} bit-for-bit.
     */
    public static boolean isExactFullCubeFloorOverlap(
        final double boxMinX,
        final double boxMinY,
        final double boxMinZ,
        final double boxMaxX,
        final double boxMaxY,
        final double boxMaxZ,
        final int supportBlockX,
        final int floorY,
        final int supportBlockZ
    ) {
        if (!Double.isFinite(boxMinX)
            || !Double.isFinite(boxMinY)
            || !Double.isFinite(boxMinZ)
            || !Double.isFinite(boxMaxX)
            || !Double.isFinite(boxMaxY)
            || !Double.isFinite(boxMaxZ)) {
            return false;
        }
        if (floorY == Integer.MIN_VALUE) {
            return false;
        }
        if (boxMinY != (double) floorY) {
            return false;
        }
        if ((boxMaxY - boxMinY) <= COLLISION_EPSILON || boxMaxX <= boxMinX || boxMaxZ <= boxMinZ) {
            return false;
        }
        final double blockMinX = (double) supportBlockX;
        final double blockMaxX = blockMinX + 1.0D;
        final double blockMinZ = (double) supportBlockZ;
        final double blockMaxZ = blockMinZ + 1.0D;
        return (boxMinX - blockMaxX) < -COLLISION_EPSILON
            && (boxMaxX - blockMinX) > COLLISION_EPSILON
            && (boxMinZ - blockMaxZ) < -COLLISION_EPSILON
            && (boxMaxZ - blockMinZ) > COLLISION_EPSILON;
    }

    /**
     * Strictly verifies that {@code state} at {@code pos} has a static, non-dynamic full-cube
     * ({@code [0,0,0] -> [1,1,1]}) collision shape.
     *
     * <p>Returns {@code false} for air, fluids, slabs, stairs, soul sand, honey blocks, mud,
     * farmland, chests, carpets, snow layers, fences, trapdoors, cobwebs, and all
     * {@link Block#hasDynamicShape()} blocks (shulker boxes, moving pistons, powder snow,
     * scaffolding, bamboo) whose collision shape can vary by entity context or block-entity state
     * without incrementing {@link LevelChunkSection#paper$getSectionEpoch()}.</p>
     */
    public static boolean isFullCubeCollisionBlock(
        final @Nullable BlockState state,
        final @Nullable BlockGetter level,
        final @Nullable BlockPos pos
    ) {
        if (state == null
            || level == null
            || pos == null
            || state.isAir()
            || state.getBlock().hasDynamicShape()) {
            return false;
        }
        final VoxelShape collisionShape = state.getCollisionShape(level, pos);
        return collisionShape == Shapes.block() || Block.isShapeFullBlock(collisionShape);
    }

    /**
     * Primitive zero-allocation floor short-circuit check fenced by {@code currentSectionEpoch}.
     *
     * <p>If a cached proof is active and {@code currentSectionEpoch} differs from the cached
     * epoch, this method immediately invalidates the cache and returns {@code false} on the very
     * same tick (fail-closed) so the caller falls back to full collision evaluation.</p>
     */
    public boolean canShortCircuitZero(
        final double boxMinX,
        final double boxMinY,
        final double boxMinZ,
        final double boxMaxX,
        final double boxMaxY,
        final double boxMaxZ,
        final double moveX,
        final double moveY,
        final double moveZ,
        final int supportBlockX,
        final int floorY,
        final int supportBlockZ,
        final int currentSectionEpoch,
        final boolean supportBlockIsFullCube
    ) {
        if (!this.config.enabled()) {
            this.invalidate();
            return false;
        }
        if (!supportBlockIsFullCube) {
            this.invalidate();
            return false;
        }
        if (this.valid && this.cachedSectionEpoch != currentSectionEpoch) {
            this.invalidate();
            return false;
        }
        if (!isDownwardOnlyMovement(moveX, moveY, moveZ, floorY)) {
            return false;
        }
        if (!isExactFullCubeFloorOverlap(
            boxMinX,
            boxMinY,
            boxMinZ,
            boxMaxX,
            boxMaxY,
            boxMaxZ,
            supportBlockX,
            floorY,
            supportBlockZ
        )) {
            return false;
        }
        this.cachedSectionEpoch = currentSectionEpoch;
        this.cachedFloorY = floorY;
        this.cachedSupportBlockX = supportBlockX;
        this.cachedSupportBlockZ = supportBlockZ;
        this.valid = true;
        return true;
    }

    /**
     * {@link AABB}/{@link Vec3} overload of {@link #canShortCircuitZero}.
     */
    public boolean canShortCircuitZero(
        final @Nullable AABB box,
        final @Nullable Vec3 movement,
        final int supportBlockX,
        final int floorY,
        final int supportBlockZ,
        final int currentSectionEpoch,
        final boolean supportBlockIsFullCube
    ) {
        if (box == null || movement == null) {
            this.invalidate();
            return false;
        }
        return this.canShortCircuitZero(
            box.minX,
            box.minY,
            box.minZ,
            box.maxX,
            box.maxY,
            box.maxZ,
            movement.x,
            movement.y,
            movement.z,
            supportBlockX,
            floorY,
            supportBlockZ,
            currentSectionEpoch,
            supportBlockIsFullCube
        );
    }

    /**
     * Full integration helper for {@link net.minecraft.world.entity.Entity#collide(Vec3)}:
     * checks the cached {@code (chunkKey, sectionIdx, sectionEpoch, floorY, supportBlockX, supportBlockZ)}
     * proof without invoking {@code fullCubeVerifier} on repeat ticks, and on cache miss or section
     * epoch change validates via {@code fullCubeVerifier} and updates or invalidates the cache.
     *
     * @return {@code true} iff {@code Entity#collide(movement)} is proven to return {@link Vec3#ZERO}
     */
    public boolean tryShortCircuit(
        final @Nullable AABB box,
        final @Nullable Vec3 movement,
        final @Nullable LevelChunkSection supportSection,
        final long chunkKey,
        final int sectionIdx,
        final int supportBlockX,
        final int floorY,
        final int supportBlockZ,
        final @Nullable BooleanSupplier fullCubeVerifier
    ) {
        if (!this.config.enabled()) {
            this.invalidate();
            return false;
        }
        if (box == null || movement == null || supportSection == null || fullCubeVerifier == null) {
            this.invalidate();
            return false;
        }
        if (supportSection.hasOnlyAir()) {
            this.invalidate();
            return false;
        }
        if (!isDownwardOnlyMovement(movement.x, movement.y, movement.z, floorY)) {
            return false;
        }
        if (!isExactFullCubeFloorOverlap(box, supportBlockX, floorY, supportBlockZ)) {
            return false;
        }

        final int currentEpoch = supportSection.paper$getSectionEpoch();
        if (this.valid
            && this.cachedChunkKey == chunkKey
            && this.cachedSectionIdx == sectionIdx
            && this.cachedSectionEpoch == currentEpoch
            && this.cachedFloorY == floorY
            && this.cachedSupportBlockX == supportBlockX
            && this.cachedSupportBlockZ == supportBlockZ) {
            return true;
        }

        if (!fullCubeVerifier.getAsBoolean()) {
            this.invalidate();
            return false;
        }

        this.cachedChunkKey = chunkKey;
        this.cachedSectionIdx = sectionIdx;
        this.cachedSectionEpoch = currentEpoch;
        this.cachedFloorY = floorY;
        this.cachedSupportBlockX = supportBlockX;
        this.cachedSupportBlockZ = supportBlockZ;
        this.valid = true;
        return true;
    }

    /** Clears the cached floor proof. */
    public void invalidate() {
        this.valid = false;
        this.cachedChunkKey = 0L;
        this.cachedSectionIdx = 0;
        this.cachedSectionEpoch = 0;
        this.cachedFloorY = 0;
        this.cachedSupportBlockX = 0;
        this.cachedSupportBlockZ = 0;
    }
}
