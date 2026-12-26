package dev.leafcraft.goldleaf.bot;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable, zero-world-reference region-thread observation snapshot for a synthetic player
 * ({@code goldleaf-ADR-015}, {@code S-005}).
 *
 * <p>Holds no live {@code World}, {@code ServerLevel}, {@code LevelChunk}, or {@code Entity}
 * references so snapshots may safely be handed off to off-tick inference workers without risking
 * cross-region mutation or chunk retention leaks ({@code F-001}..{@code F-003}, {@code S-002}).</p>
 */
public record SyntheticPlayerObservation(
    long gameTick,
    String worldName,
    double x,
    double y,
    double z,
    float yaw,
    float pitch,
    double vx,
    double vy,
    double vz,
    boolean onGround,
    boolean inWater,
    float health,
    int foodLevel,
    float saturation,
    int experienceLevel,
    int totalExperience,
    int selectedSlot,
    int armorValue,
    int dayTime,
    boolean raining,
    Map<String, Integer> inventoryCounts,
    List<NearbyEntity> nearbyEntities,
    @Nullable VisibleVoxelPatch visiblePatch
) {
    /** Occluded/unseen cell (never reveals buried blocks behind solid surfaces). */
    public static final byte VOXEL_OCCLUDED = 0;
    public static final byte VOXEL_AIR = 1;
    public static final byte VOXEL_DIRT_GRASS = 2;
    public static final byte VOXEL_STONE = 3;
    public static final byte VOXEL_WOOD_LOG = 4;
    public static final byte VOXEL_LEAVES = 5;
    public static final byte VOXEL_WATER = 6;
    public static final byte VOXEL_COAL_ORE = 7;
    public static final byte VOXEL_IRON_ORE = 8;
    public static final byte VOXEL_DIAMOND_ORE = 9;
    public static final byte VOXEL_FARMLAND_CROP = 10;
    public static final byte VOXEL_TORCH_LIGHT = 11;
    public static final byte VOXEL_CRAFT_WORKSTATION = 12;
    public static final byte VOXEL_CHEST_STORAGE = 13;
    public static final byte VOXEL_REDSTONE_MECH = 14;
    public static final byte VOXEL_FENCE_DOOR = 15;
    public static final byte VOXEL_HAZARD_LAVA = 16;
    public static final byte VOXEL_OTHER_SOLID = 17;

    public static final int DEFAULT_PATCH_Y = 5;
    public static final int DEFAULT_PATCH_X = 9;
    public static final int DEFAULT_PATCH_Z = 9;

    public SyntheticPlayerObservation {
        Objects.requireNonNull(worldName, "worldName");
        inventoryCounts = inventoryCounts == null ? Map.of() : Collections.unmodifiableMap(inventoryCounts);
        nearbyEntities = nearbyEntities == null ? List.of() : List.copyOf(nearbyEntities);
    }

    public static SyntheticPlayerObservation minimal(
        final long gameTick,
        final String worldName,
        final double x,
        final double y,
        final double z,
        final float yaw,
        final float pitch
    ) {
        return new SyntheticPlayerObservation(
            gameTick,
            worldName,
            x,
            y,
            z,
            yaw,
            pitch,
            0.0,
            0.0,
            0.0,
            true,
            false,
            20.0f,
            20,
            5.0f,
            0,
            0,
            0,
            0,
            1000,
            false,
            Map.of(),
            List.of(),
            null
        );
    }

    /**
     * Compact immutable snapshot of a nearby entity within the player's owning region.
     */
    public record NearbyEntity(
        int entityId,
        String typeKey,
        double dx,
        double dy,
        double dz,
        float health,
        boolean hostile,
        boolean baby,
        boolean itemDrop,
        String itemKey
    ) {
        public NearbyEntity {
            Objects.requireNonNull(typeKey, "typeKey");
            itemKey = itemKey == null ? "" : itemKey;
        }
    }

    /**
     * Strict player-only visible-surface 3D voxel window (zero X-ray).
     *
     * <p>Cells are indexed as {@code (dy * sizeX + dx) * sizeZ + dz}. Only transparent cells
     * reachable by 6-neighbor flood-fill from the player's eye/feet cells and solid blocks
     * directly adjacent to a reachable transparent cell retain their block ID; all buried or
     * occluded cells are masked to {@link #VOXEL_OCCLUDED}.</p>
     */
    public record VisibleVoxelPatch(
        int sizeY,
        int sizeX,
        int sizeZ,
        byte[] blockIds,
        byte[] lightLevels,
        byte[] skyExposed
    ) {
        public VisibleVoxelPatch {
            if (sizeY <= 0 || sizeX <= 0 || sizeZ <= 0) {
                throw new IllegalArgumentException("Patch dimensions must be positive");
            }
            final int expected = sizeY * sizeX * sizeZ;
            Objects.requireNonNull(blockIds, "blockIds");
            Objects.requireNonNull(lightLevels, "lightLevels");
            Objects.requireNonNull(skyExposed, "skyExposed");
            if (blockIds.length != expected || lightLevels.length != expected || skyExposed.length != expected) {
                throw new IllegalArgumentException("Patch arrays must match sizeY * sizeX * sizeZ (" + expected + ")");
            }
        }

        /**
         * Filters raw loaded-chunk block arrays using 6-neighbor visibility flood-fill from the
         * player center so occluded solid blocks behind walls are never exposed (zero X-ray).
         */
        public static VisibleVoxelPatch fromRawWindow(
            final int sizeY,
            final int sizeX,
            final int sizeZ,
            final byte[] rawBlocks,
            final byte[] rawLight,
            final byte[] rawSky,
            final boolean[] rawTransparent
        ) {
            final int total = sizeY * sizeX * sizeZ;
            final boolean[] reachableAir = new boolean[total];
            final boolean[] visible = new boolean[total];
            final int[] queue = new int[total];
            int head = 0;
            int tail = 0;

            final int cy = sizeY / 2;
            final int cx = sizeX / 2;
            final int cz = sizeZ / 2;
            final int feetIdx = (cy * sizeX + cx) * sizeZ + cz;
            reachableAir[feetIdx] = true;
            visible[feetIdx] = true;
            queue[tail++] = feetIdx;

            if (cy + 1 < sizeY) {
                final int eyeIdx = ((cy + 1) * sizeX + cx) * sizeZ + cz;
                if (!reachableAir[eyeIdx]) {
                    reachableAir[eyeIdx] = true;
                    visible[eyeIdx] = true;
                    queue[tail++] = eyeIdx;
                }
            }

            final int[] dyOff = {-1, 1, 0, 0, 0, 0};
            final int[] dxOff = {0, 0, -1, 1, 0, 0};
            final int[] dzOff = {0, 0, 0, 0, -1, 1};

            while (head < tail) {
                final int cur = queue[head++];
                final int z = cur % sizeZ;
                final int rem = cur / sizeZ;
                final int x = rem % sizeX;
                final int y = rem / sizeX;

                for (int d = 0; d < 6; d++) {
                    final int ny = y + dyOff[d];
                    final int nx = x + dxOff[d];
                    final int nz = z + dzOff[d];
                    if (ny < 0 || ny >= sizeY || nx < 0 || nx >= sizeX || nz < 0 || nz >= sizeZ) {
                        continue;
                    }
                    final int nIdx = (ny * sizeX + nx) * sizeZ + nz;
                    visible[nIdx] = true;
                    if (rawTransparent[nIdx] && !reachableAir[nIdx]) {
                        reachableAir[nIdx] = true;
                        queue[tail++] = nIdx;
                    }
                }
            }

            final byte[] outBlocks = new byte[total];
            final byte[] outLight = new byte[total];
            final byte[] outSky = new byte[total];
            for (int i = 0; i < total; i++) {
                if (visible[i]) {
                    outBlocks[i] = rawBlocks[i];
                    outLight[i] = rawLight[i];
                    outSky[i] = rawSky[i];
                } else {
                    outBlocks[i] = VOXEL_OCCLUDED;
                    outLight[i] = 0;
                    outSky[i] = 0;
                }
            }
            return new VisibleVoxelPatch(sizeY, sizeX, sizeZ, outBlocks, outLight, outSky);
        }
    }
}
