package dev.leafcraft.goldleaf.compat;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/**
 * Lightweight non-hydrating {@link EmptyLevelChunk} proxy returned from
 * {@code ServerChunkCache#syncLoad} on cross-region {@code ChunkStatus.FULL} lookups when
 * Engine-Managed Locality is active ({@code goldleaf-ADR-044} §3, {@code S-005}, {@code F-001}).
 *
 * <p>Routes block reads through {@link CrossRegionBlockEditPipe} (RYOW pending/draining ->
 * loaded chunk -> resident {@code .lca} snapshot -> {@code AIR}) and coalesces block writes into
 * the chunk's exclusive owning-region drain batch without blocking the calling tick thread.</p>
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-005
 * @trace S-002, S-004, S-005, F-001
 */
final class CrossRegionDeferredLevelChunk extends EmptyLevelChunk {

    private final ServerLevel serverLevel;
    private final CrossRegionBlockEditPipe pipe;

    CrossRegionDeferredLevelChunk(
        final ServerLevel level,
        final ChunkPos pos,
        final Holder<Biome> biome,
        final CrossRegionBlockEditPipe pipe
    ) {
        super(level, pos, biome);
        this.serverLevel = level;
        this.pipe = pipe;
    }

    @Override
    public boolean isLoaded() {
        return true;
    }

    @Override
    public BlockState getBlockState(final BlockPos pos) {
        return this.getBlockState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public BlockState getBlockState(final int x, final int y, final int z) {
        final BlockState resolved = this.pipe.readBlockStateInternal(this.serverLevel, x, y, z);
        return resolved != null ? resolved : Blocks.AIR.defaultBlockState();
    }

    @Override
    public FluidState getFluidState(final BlockPos pos) {
        return this.getBlockState(pos.getX(), pos.getY(), pos.getZ()).getFluidState();
    }

    @Override
    public FluidState getFluidState(final int x, final int y, final int z) {
        return this.getBlockState(x, y, z).getFluidState();
    }

    @Override
    public @Nullable BlockState setBlockState(
        final BlockPos pos,
        final BlockState state,
        final @Block.UpdateFlags int flags
    ) {
        return this.pipe.enqueueBlockEditInternal(
            this.serverLevel,
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            state,
            flags
        );
    }
}
