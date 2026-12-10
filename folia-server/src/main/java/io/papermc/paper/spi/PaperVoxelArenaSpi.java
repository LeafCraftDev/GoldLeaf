package io.papermc.paper.spi;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for the opt-in persistent off-heap C11 voxel arena
 * ({@code WalkNodeEvaluator} whole-A* + batched {@code K5} pre-pass, {@code goldleaf-ADR-039}).
 *
 * <p>Zero product coupling: defaults to disabled/no-op so upstream Paper/Folia behavior is
 * preserved verbatim until Layer 2 registers a {@link Provider}.</p>
 */
public final class PaperVoxelArenaSpi {

    public interface Provider {
        boolean isEnabled();

        @Nullable Path tryFindWalkPath(
            PathNavigationRegion region,
            Mob mob,
            BlockPos target,
            float maxRange,
            int reachRange,
            int maxVisitedNodes
        );

        boolean isEntityFluidFree(Entity entity);

        boolean isEntityCollisionFree(Entity entity);

        void onChunkUnloaded(ServerLevel world, LevelChunk chunk);

        void shutdown();
    }

    private static volatile @Nullable Provider provider;

    private PaperVoxelArenaSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        final Provider prev = provider;
        provider = null;
        if (prev != null) {
            prev.shutdown();
        }
    }

    public static boolean isEnabled() {
        final Provider p = provider;
        return p != null && p.isEnabled();
    }

    public static @Nullable Path tryFindWalkPath(
        final PathNavigationRegion region,
        final Mob mob,
        final BlockPos target,
        final float maxRange,
        final int reachRange,
        final int maxVisitedNodes
    ) {
        final Provider p = provider;
        return p != null && p.isEnabled()
            ? p.tryFindWalkPath(region, mob, target, maxRange, reachRange, maxVisitedNodes)
            : null;
    }

    public static boolean isEntityFluidFree(final Entity entity) {
        final Provider p = provider;
        return p != null && p.isEnabled() && p.isEntityFluidFree(entity);
    }

    public static boolean isEntityCollisionFree(final Entity entity) {
        final Provider p = provider;
        return p != null && p.isEnabled() && p.isEntityCollisionFree(entity);
    }

    public static void onChunkUnloaded(final ServerLevel world, final LevelChunk chunk) {
        final Provider p = provider;
        if (p != null) {
            p.onChunkUnloaded(world, chunk);
        }
    }

    public static void shutdown() {
        final Provider p = provider;
        if (p != null) {
            p.shutdown();
        }
    }
}
