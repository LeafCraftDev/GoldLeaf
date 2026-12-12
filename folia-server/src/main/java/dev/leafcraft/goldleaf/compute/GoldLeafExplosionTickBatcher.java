package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.getblock.GetBlockChunk;
import io.papermc.paper.compute.ComputeService;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.Mth;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Region-thread-local same-tick explosion batcher wiring {@link ServerLevel} /
 * {@link ServerExplosion} into {@link DisjointMassExplosionCoordinator} and
 * {@link GoldLeafWorkloadArbiter} ({@code goldleaf-ADR-027} §3.4).
 *
 * <p>Disabled by default ({@code compute.arbiter.mass-explosion-enabled: false}) with a single
 * volatile policy check and zero allocations. When enabled, eligible same-tick {@link PrimedTnt}
 * detonations within a Folia region tick are captured, partitioned into mutually disjoint waves,
 * verified for region chunk ownership ({@code F-001}), and dispatched as a
 * {@link GoldLeafWorkloadArbiter.PriorityLane#P0_CRITICAL_BURST} wave when
 * {@code wave.size() >= compute.arbiter.mass-explosion-min-batch}. Sub-threshold, overlapping
 * (TNT dupers/cannons), custom-calculator, oversized, or unowned-chunk explosions fall back
 * synchronously to stock {@link ServerExplosion#explode()} ({@code S-001}, {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace F-001, S-001, S-002, S-004, S-005
 */
@NullMarked
public final class GoldLeafExplosionTickBatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(GoldLeafExplosionTickBatcher.class);

    /**
     * Hard cap on resistance snapshot volume ({@code 262,144} voxels = {@code 1 MiB} float grid)
     * so widely separated detonations never allocate oversized resistance snapshots ({@code S-002}).
     */
    public static final int MAX_GRID_VOXELS = 262_144;
    private static final float MAX_BATCHABLE_RADIUS = 32.0f;

    private static final AtomicReference<ComputeService.@Nullable ComputeKernelHandle> CACHED_KERNEL_HANDLE =
        new AtomicReference<>();
    private static final ThreadLocal<PendingBatch> CURRENT_BATCH = ThreadLocal.withInitial(PendingBatch::new);

    private static final class PendingBatch {
        boolean active;
        @Nullable ServerLevel level;
        final List<PendingExplosion> pending = new ArrayList<>();
        float @Nullable [] resistanceScratch;

        float[] ensureResistanceScratch(final int volume) {
            float[] buf = this.resistanceScratch;
            if (buf == null || buf.length < volume) {
                int nextLen = Math.max(4096, buf == null ? 4096 : buf.length);
                while (nextLen < volume && nextLen < MAX_GRID_VOXELS) {
                    nextLen = Math.min(MAX_GRID_VOXELS, nextLen << 1);
                }
                buf = new float[Math.max(volume, nextLen)];
                this.resistanceScratch = buf;
            }
            return buf;
        }
    }

    public static void clearThreadLocalScratch() {
        CURRENT_BATCH.remove();
    }

    private record PendingExplosion(
        ServerExplosion explosion,
        @Nullable Entity source,
        Vec3 center,
        float radius,
        boolean fire,
        ParticleOptions smallExplosionParticles,
        ParticleOptions largeExplosionParticles,
        WeightedList<ExplosionParticleInfo> blockParticles,
        Holder<SoundEvent> explosionSound
    ) {
    }

    private GoldLeafExplosionTickBatcher() {
    }

    /**
     * Begins capturing eligible {@link PrimedTnt} explosions for the current Folia region entity
     * tick. Must be paired with {@link #flushEntityTick(ServerLevel)} in a {@code finally} block.
     */
    public static void beginEntityTick(final ServerLevel level) {
        if (!GoldLeafWorkloadArbiter.global().currentPolicy().massExplosionEnabled()) {
            return;
        }
        final PendingBatch batch = CURRENT_BATCH.get();
        batch.active = true;
        batch.level = level;
        batch.pending.clear();
    }

    /**
     * Attempts to enqueue an eligible same-tick {@link PrimedTnt} explosion into the active region
     * batch. Returns {@code true} if captured (caller must not execute or broadcast it immediately);
     * returns {@code false} for immediate stock execution.
     */
    public static boolean tryEnqueue(
        final ServerLevel level,
        final ServerExplosion explosion,
        final @Nullable Entity source,
        final @Nullable ExplosionDamageCalculator damageCalculator,
        final Explosion.BlockInteraction blockInteraction,
        final Vec3 center,
        final float radius,
        final boolean fire,
        final ParticleOptions smallExplosionParticles,
        final ParticleOptions largeExplosionParticles,
        final WeightedList<ExplosionParticleInfo> blockParticles,
        final Holder<SoundEvent> explosionSound
    ) {
        if (!GoldLeafWorkloadArbiter.global().currentPolicy().massExplosionEnabled()) {
            return false;
        }
        final PendingBatch batch = CURRENT_BATCH.get();
        if (!batch.active || batch.level != level) {
            return false;
        }
        if (!(source instanceof PrimedTnt)) {
            return false;
        }
        if (damageCalculator != null || blockInteraction == Explosion.BlockInteraction.KEEP) {
            return false;
        }
        if (!Float.isFinite(radius) || radius <= 0.0f || radius > MAX_BATCHABLE_RADIUS) {
            return false;
        }
        batch.pending.add(new PendingExplosion(
            explosion,
            source,
            center,
            radius,
            fire,
            smallExplosionParticles,
            largeExplosionParticles,
            blockParticles,
            explosionSound
        ));
        return true;
    }

    /**
     * Flushes all captured explosions for the region tick, always resetting thread-local state
     * even on exception ({@code S-002}).
     */
    public static void flushEntityTick(final ServerLevel level) {
        final PendingBatch batch = CURRENT_BATCH.get();
        if (!batch.active) {
            return;
        }
        final List<PendingExplosion> queued;
        try {
            if (batch.level != level || batch.pending.isEmpty()) {
                return;
            }
            queued = new ArrayList<>(batch.pending);
        } finally {
            batch.active = false;
            batch.level = null;
            batch.pending.clear();
        }

        final int minBatch = GoldLeafWorkloadArbiter.global().currentPolicy().massExplosionMinBatch();
        if (queued.size() < minBatch) {
            for (final PendingExplosion entry : queued) {
                executeSingleSync(level, entry);
            }
            return;
        }

        final List<List<PendingExplosion>> waves = partitionDisjointEntryWaves(queued);
        for (final List<PendingExplosion> wave : waves) {
            if (wave.size() < minBatch || !tryExecuteDisjointWave(level, wave)) {
                for (final PendingExplosion entry : wave) {
                    executeSingleSync(level, entry);
                }
            }
        }
    }

    /**
     * Releases the lazily cached {@code paper:mass_explosion_raycast} kernel handle on shutdown
     * ({@code S-002}).
     */
    public static void shutdown() {
        final ComputeService.ComputeKernelHandle handle = CACHED_KERNEL_HANDLE.getAndSet(null);
        CURRENT_BATCH.remove();
        if (handle != null && !handle.isClosed()) {
            try {
                handle.close();
            } catch (final RuntimeException ex) {
                LOGGER.warn("Failed to close cached mass explosion kernel handle cleanly", ex);
            }
        }
    }

    private static List<List<PendingExplosion>> partitionDisjointEntryWaves(final List<PendingExplosion> queued) {
        final List<List<PendingExplosion>> waves = new ArrayList<>();
        List<PendingExplosion> currentEntries = new ArrayList<>();
        List<MassExplosionRaycastKernel.ExplosionSpec> currentSpecs = new ArrayList<>();
        for (final PendingExplosion entry : queued) {
            final MassExplosionRaycastKernel.ExplosionSpec spec = new MassExplosionRaycastKernel.ExplosionSpec(
                (float) entry.center().x,
                (float) entry.center().y,
                (float) entry.center().z,
                entry.radius(),
                0
            );
            boolean overlaps = false;
            for (final MassExplosionRaycastKernel.ExplosionSpec existing : currentSpecs) {
                if (DisjointMassExplosionCoordinator.conservativeBlastOverlaps(existing, spec)) {
                    overlaps = true;
                    break;
                }
            }
            if (overlaps) {
                waves.add(currentEntries);
                currentEntries = new ArrayList<>();
                currentSpecs = new ArrayList<>();
            }
            currentEntries.add(entry);
            currentSpecs.add(spec);
        }
        if (!currentEntries.isEmpty()) {
            waves.add(currentEntries);
        }
        return waves;
    }

    private static boolean tryExecuteDisjointWave(final ServerLevel level, final List<PendingExplosion> wave) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        final int worldMinY = level.getMinY();
        final int worldMaxY = level.getMaxY();

        for (final PendingExplosion entry : wave) {
            final float reach = DisjointMassExplosionCoordinator.conservativeRadius(entry.radius());
            minX = Math.min(minX, Mth.floor(entry.center().x - reach));
            minY = Math.min(minY, Math.max(worldMinY, Mth.floor(entry.center().y - reach)));
            minZ = Math.min(minZ, Mth.floor(entry.center().z - reach));
            maxX = Math.max(maxX, Mth.ceil(entry.center().x + reach));
            maxY = Math.max(maxY, Math.min(worldMaxY, Mth.ceil(entry.center().y + reach)));
            maxZ = Math.max(maxZ, Mth.ceil(entry.center().z + reach));
        }

        final int sizeX = maxX - minX + 1;
        final int sizeY = maxY - minY + 1;
        final int sizeZ = maxZ - minZ + 1;
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
            return false;
        }
        final long volume = (long) sizeX * (long) sizeY * (long) sizeZ;
        if (volume <= 0L || volume > MAX_GRID_VOXELS) {
            return false;
        }

        final int minChunkX = minX >> 4;
        final int maxChunkX = maxX >> 4;
        final int minChunkZ = minZ >> 4;
        final int maxChunkZ = maxZ >> 4;
        final int chunkSpanX = maxChunkX - minChunkX + 1;
        final int chunkSpanZ = maxChunkZ - minChunkZ + 1;
        final LevelChunk[] chunks = new LevelChunk[chunkSpanX * chunkSpanZ];

        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                if (!TickThread.isTickThreadFor(level, cx, cz)) {
                    return false;
                }
                final LevelChunk chunk = level.getChunkIfLoaded(cx, cz);
                if (chunk == null) {
                    return false;
                }
                chunks[(cz - minChunkZ) * chunkSpanX + (cx - minChunkX)] = chunk;
            }
        }

        final float[] resistances = CURRENT_BATCH.get().ensureResistanceScratch((int) volume);
        for (int ly = 0; ly < sizeY; ly++) {
            final int wy = minY + ly;
            final int yBase = ly * sizeZ * sizeX;
            for (int lz = 0; lz < sizeZ; lz++) {
                final int wz = minZ + lz;
                final int czIdx = (wz >> 4) - minChunkZ;
                final int rowBase = yBase + lz * sizeX;
                for (int lx = 0; lx < sizeX; lx++) {
                    final int wx = minX + lx;
                    final LevelChunk chunk = chunks[czIdx * chunkSpanX + ((wx >> 4) - minChunkX)];
                    final BlockState blockState = ((GetBlockChunk) chunk).moonrise$getBlock(wx, wy, wz);
                    final FluidState fluidState = blockState.getFluidState();
                    if (blockState.isAir() && fluidState.isEmpty()) {
                        resistances[rowBase + lx] = MassExplosionRaycastKernel.AIR_RESISTANCE;
                    } else {
                        resistances[rowBase + lx] = Math.max(
                            blockState.getBlock().getExplosionResistance(),
                            fluidState.getExplosionResistance()
                        );
                    }
                }
            }
        }

        final List<MassExplosionRaycastKernel.ExplosionSpec> localSpecs = new ArrayList<>(wave.size());
        for (final PendingExplosion entry : wave) {
            localSpecs.add(new MassExplosionRaycastKernel.ExplosionSpec(
                (float) (entry.center().x - minX),
                (float) (entry.center().y - minY),
                (float) (entry.center().z - minZ),
                entry.radius(),
                level.getRandom().nextInt()
            ));
        }

        final ComputeService.ComputeKernelHandle handle = getOrAcquireKernelHandle();
        final DisjointMassExplosionCoordinator.WaveResult waveResult = DisjointMassExplosionCoordinator.executeDisjointWave(
            sizeX,
            sizeY,
            sizeZ,
            resistances,
            localSpecs,
            GoldLeafWorkloadArbiter.global(),
            GoldLeafComputeServiceImpl.global(),
            handle,
            System.nanoTime()
        );

        final List<List<BlockPos>> rawPerExplosion = assignDestroyedBitsToExplosions(
            minX,
            minY,
            minZ,
            sizeX,
            sizeY,
            sizeZ,
            waveResult.destroyedBitsetWords(),
            localSpecs
        );

        final boolean allowHeadlessPistons = io.papermc.paper.configuration.GlobalConfiguration.get()
            .unsupportedSettings.allowHeadlessPistons;

        for (int i = 0; i < wave.size(); i++) {
            final PendingExplosion entry = wave.get(i);
            final List<BlockPos> raw = rawPerExplosion.get(i);
            final ObjectArrayList<BlockPos> filtered = new ObjectArrayList<>(raw.size());
            for (final BlockPos pos : raw) {
                final LevelChunk chunk = chunks[((pos.getZ() >> 4) - minChunkZ) * chunkSpanX + ((pos.getX() >> 4) - minChunkX)];
                final BlockState state = ((GetBlockChunk) chunk).moonrise$getBlock(pos.getX(), pos.getY(), pos.getZ());
                if (!state.isDestroyable()) {
                    continue;
                }
                if (entry.fire() || !state.isAir()) {
                    filtered.add(pos);
                    if (!allowHeadlessPistons && state.getBlock() == Blocks.MOVING_PISTON) {
                        final BlockEntity extension = level.getBlockEntity(pos);
                        if (extension instanceof PistonMovingBlockEntity blockEntity && blockEntity.isSourcePiston()) {
                            final Direction direction = state.getValue(PistonHeadBlock.FACING);
                            filtered.add(pos.relative(direction.getOpposite()));
                        }
                    }
                }
            }
            final int blockCount = entry.explosion().explodeWithPrecomputedPositions(filtered);
            broadcastExplosion(level, entry, blockCount);
        }
        return true;
    }

    /**
     * Splits a combined destroyed-voxel bitset from a mutually disjoint wave back into
     * per-explosion world-space {@link BlockPos} lists. Because all explosions in the wave are
     * mutually disjoint under {@link DisjointMassExplosionCoordinator#conservativeRadius(float)},
     * each destroyed voxel belongs to at most one explosion.
     */
    static List<List<BlockPos>> assignDestroyedBitsToExplosions(
        final int minX,
        final int minY,
        final int minZ,
        final int sizeX,
        final int sizeY,
        final int sizeZ,
        final int[] bitsetWords,
        final List<MassExplosionRaycastKernel.ExplosionSpec> localSpecs
    ) {
        Objects.requireNonNull(bitsetWords, "bitsetWords");
        Objects.requireNonNull(localSpecs, "localSpecs");
        final int count = localSpecs.size();
        final List<List<BlockPos>> perExplosion = new ArrayList<>(count);
        final float[] cx = new float[count];
        final float[] cy = new float[count];
        final float[] cz = new float[count];
        final float[] reach = new float[count];
        for (int i = 0; i < count; i++) {
            perExplosion.add(new ArrayList<>());
            final MassExplosionRaycastKernel.ExplosionSpec spec = localSpecs.get(i);
            cx[i] = spec.relX();
            cy[i] = spec.relY();
            cz[i] = spec.relZ();
            reach[i] = DisjointMassExplosionCoordinator.conservativeRadius(spec.power());
        }

        final int totalVoxels = sizeX * sizeY * sizeZ;
        final int plane = sizeX * sizeZ;
        for (int w = 0; w < bitsetWords.length; w++) {
            int word = bitsetWords[w];
            while (word != 0) {
                final int bit = Integer.numberOfTrailingZeros(word);
                word &= (word - 1);
                final int voxelIdx = (w << 5) | bit;
                if (voxelIdx >= totalVoxels) {
                    break;
                }
                final int ly = voxelIdx / plane;
                final int rem = voxelIdx - ly * plane;
                final int lz = rem / sizeX;
                final int lx = rem - lz * sizeX;
                final float vx = lx + 0.5f;
                final float vy = ly + 0.5f;
                final float vz = lz + 0.5f;
                for (int i = 0; i < count; i++) {
                    final float r = reach[i];
                    if (Math.abs(vx - cx[i]) <= r && Math.abs(vy - cy[i]) <= r && Math.abs(vz - cz[i]) <= r) {
                        perExplosion.get(i).add(new BlockPos(minX + lx, minY + ly, minZ + lz));
                        break;
                    }
                }
            }
        }
        return perExplosion;
    }

    private static ComputeService.@Nullable ComputeKernelHandle getOrAcquireKernelHandle() {
        final ComputeService.ComputeKernelHandle existing = CACHED_KERNEL_HANDLE.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        try {
            final ComputeService.ComputeKernelHandle created = GoldLeafComputeServiceImpl.global()
                .openBuiltInKernel("goldleaf:mass_explosion", MassExplosionRaycastKernel.KERNEL_ID);
            if (CACHED_KERNEL_HANDLE.compareAndSet(existing, created)) {
                return created;
            }
            created.close();
            return CACHED_KERNEL_HANDLE.get();
        } catch (final RuntimeException ex) {
            LOGGER.warn("Failed to acquire mass explosion compute kernel handle; using CPU fallback", ex);
            return null;
        }
    }

    private static void executeSingleSync(final ServerLevel level, final PendingExplosion entry) {
        final int blockCount = entry.explosion().explode();
        broadcastExplosion(level, entry, blockCount);
    }

    private static void broadcastExplosion(
        final ServerLevel level,
        final PendingExplosion entry,
        final int blockCount
    ) {
        final ServerExplosion explosion = entry.explosion();
        if (explosion.wasCanceled) {
            return;
        }
        final ParticleOptions explosionParticle = explosion.isSmall()
            ? entry.smallExplosionParticles()
            : entry.largeExplosionParticles();
        for (final ServerPlayer player : level.getLocalPlayers()) {
            if (player.distanceToSqr(entry.center()) < 4096.0) {
                final Optional<Vec3> playerKnockback = Optional.ofNullable(explosion.getHitPlayers().get(player));
                player.connection.send(
                    new ClientboundExplodePacket(
                        entry.center(),
                        entry.radius(),
                        blockCount,
                        playerKnockback,
                        explosionParticle,
                        entry.explosionSound(),
                        entry.blockParticles(),
                        entry.source() == null || !entry.source().isSilent()
                    )
                );
            }
        }
    }
}
