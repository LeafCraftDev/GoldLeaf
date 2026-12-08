package dev.leafcraft.goldleaf.compute;

import io.papermc.paper.compute.ComputeService;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Conservative blast-AABB disjointness coordinator for coalesced same-tick mass explosion
 * raycasting ({@code goldleaf-ADR-027} §3.4).
 *
 * <p>Vanilla Minecraft explosions modify block resistances sequentially, so overlapping same-tick
 * explosions (TNT dupers, world-eaters, TNT cannons) have causal dependencies and MUST NOT be
 * coalesced against a single resistance snapshot. This coordinator partitions same-tick explosions
 * into waves whose conservative blast bounding boxes ({@code center ± 2.0 * power + 1.0}) are
 * mutually disjoint; waves meeting {@code compute.arbiter.mass-explosion-min-batch} are eligible
 * for {@link GoldLeafWorkloadArbiter.PriorityLane#P0_CRITICAL_BURST} GPU raycasting via
 * {@link MassExplosionRaycastKernel}, while sub-threshold or overlapping explosions stay on the
 * bit-exact CPU path.</p>
 *
 * @governedBy goldleaf-ADR-027, goldleaf-ADR-004, goldleaf-ADR-017
 * @trace S-002, S-004, S-005
 */
@NullMarked
public final class DisjointMassExplosionCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(DisjointMassExplosionCoordinator.class);

    /**
     * Conservative blast reach multiplier: vanilla ray intensity starts at up to {@code 1.3 * power}
     * with step {@code 0.3} and air attenuation {@code 0.225} per step, so max reach in air is
     * strictly {@code <= (1.3 * power / 0.225) * 0.3 = 1.7333 * power}. Using {@code 2.0 * power + 1.0}
     * guarantees zero missed AABB intersections.
     */
    private static final float CONSERVATIVE_RADIUS_MULTIPLIER = 2.0f;
    private static final float CONSERVATIVE_RADIUS_MARGIN = 1.0f;

    public record WaveResult(
        List<MassExplosionRaycastKernel.ExplosionSpec> explosions,
        int[] destroyedBitsetWords,
        boolean dispatchedGpu,
        GoldLeafWorkloadArbiter.SpillReason spillReason
    ) {
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof WaveResult other
                && Objects.equals(this.explosions, other.explosions)
                && java.util.Arrays.equals(this.destroyedBitsetWords, other.destroyedBitsetWords)
                && this.dispatchedGpu == other.dispatchedGpu
                && this.spillReason == other.spillReason);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(this.explosions, this.dispatchedGpu, this.spillReason);
            return 31 * result + java.util.Arrays.hashCode(this.destroyedBitsetWords);
        }

        @Override
        public String toString() {
            return "WaveResult[explosions=" + this.explosions
                + ", destroyedBitsetWords=" + java.util.Arrays.toString(this.destroyedBitsetWords)
                + ", dispatchedGpu=" + this.dispatchedGpu
                + ", spillReason=" + this.spillReason + "]";
        }
    }

    private DisjointMassExplosionCoordinator() {
    }

    /**
     * Returns {@code true} if the conservative blast AABBs of {@code a} and {@code b} overlap.
     */
    public static boolean conservativeBlastOverlaps(
        final MassExplosionRaycastKernel.ExplosionSpec a,
        final MassExplosionRaycastKernel.ExplosionSpec b
    ) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        final float ra = conservativeRadius(a.power());
        final float rb = conservativeRadius(b.power());
        final float sum = ra + rb;
        return Math.abs(a.relX() - b.relX()) <= sum
            && Math.abs(a.relY() - b.relY()) <= sum
            && Math.abs(a.relZ() - b.relZ()) <= sum;
    }

    public static float conservativeRadius(final float power) {
        return Math.max(0.0f, power) * CONSERVATIVE_RADIUS_MULTIPLIER + CONSERVATIVE_RADIUS_MARGIN;
    }

    /**
     * Partitions same-tick explosions into ordered waves where every explosion within a single wave
     * has a mutually disjoint conservative blast AABB. Order across waves preserves causal vanilla
     * ordering when explosions overlap.
     */
    public static List<List<MassExplosionRaycastKernel.ExplosionSpec>> partitionDisjointWaves(
        final List<MassExplosionRaycastKernel.ExplosionSpec> explosions
    ) {
        Objects.requireNonNull(explosions, "explosions");
        final List<List<MassExplosionRaycastKernel.ExplosionSpec>> waves = new ArrayList<>();
        if (explosions.isEmpty()) {
            return waves;
        }
        List<MassExplosionRaycastKernel.ExplosionSpec> current = new ArrayList<>();
        for (final MassExplosionRaycastKernel.ExplosionSpec spec : explosions) {
            Objects.requireNonNull(spec, "spec");
            boolean overlapsCurrent = false;
            for (final MassExplosionRaycastKernel.ExplosionSpec existing : current) {
                if (conservativeBlastOverlaps(existing, spec)) {
                    overlapsCurrent = true;
                    break;
                }
            }
            if (overlapsCurrent) {
                waves.add(List.copyOf(current));
                current = new ArrayList<>();
            }
            current.add(spec);
        }
        if (!current.isEmpty()) {
            waves.add(List.copyOf(current));
        }
        return List.copyOf(waves);
    }

    /**
     * Evaluates a single mutually disjoint explosion wave against {@code resistances}, consulting
     * {@link GoldLeafWorkloadArbiter} for {@code P0_CRITICAL_BURST} GPU admission when
     * {@code wave.size() >= minBatchThreshold} and falling back bit-exactly to
     * {@link MassExplosionRaycastKernel#executeCpu} otherwise ({@code S-004}).
     */
    public static WaveResult executeDisjointWave(
        final int sizeX,
        final int sizeY,
        final int sizeZ,
        final float[] resistances,
        final List<MassExplosionRaycastKernel.ExplosionSpec> wave,
        final GoldLeafWorkloadArbiter arbiter,
        final @Nullable GoldLeafComputeServiceImpl computeService,
        final ComputeService.@Nullable ComputeKernelHandle kernelHandle,
        final long nowNanos
    ) {
        Objects.requireNonNull(resistances, "resistances");
        Objects.requireNonNull(wave, "wave");
        Objects.requireNonNull(arbiter, "arbiter");

        try (MassExplosionRaycastKernel.PooledPackedBatch pooled = MassExplosionRaycastKernel.packBatchPooled(
            sizeX, sizeY, sizeZ, resistances, wave
        )) {
            final MassExplosionRaycastKernel.PackedBatch packed = pooled.batch();
            final GoldLeafWorkloadArbiter.ArbiterPolicy policy = arbiter.currentPolicy();
            final long estVram = (long) packed.inputBytes() + (long) packed.outputBytes();

            if (!policy.massExplosionEnabled() || computeService == null || kernelHandle == null || kernelHandle.isClosed()) {
                return runCpu(wave, packed, GoldLeafWorkloadArbiter.SpillReason.ARBITER_DISABLED);
            }

            final GoldLeafWorkloadArbiter.DispatchAdmission admission = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST,
                estVram,
                wave.size(),
                policy.massExplosionMinBatch(),
                computeService.gpuCircuitBreaker(),
                nowNanos
            );
            if (!admission.admittedGpu() || admission.lease() == null) {
                return runCpu(wave, packed, admission.spillReason());
            }

            try (GoldLeafWorkloadArbiter.Lease ignored = admission.lease()) {
                final ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
                    packed.inputBuffer(),
                    packed.inputBytes(),
                    packed.outputBuffer(),
                    packed.outputBytes(),
                    packed.params(),
                    packed.globalWorkItems(),
                    0,
                    true
                );
                final ComputeService.DispatchResult res = kernelHandle.dispatchAsync(req).join();
                final int[] words = extractBitsetWords(packed.outputBuffer(), packed.outputBytes());
                return new WaveResult(
                    List.copyOf(wave),
                    words,
                    res.backend() == ComputeService.ExecutionBackend.OPENCL_GPU,
                    GoldLeafWorkloadArbiter.SpillReason.NONE
                );
            } catch (final RuntimeException ex) {
                LOGGER.warn(
                    "[GoldLeaf-Arbiter S-004] Disjoint mass explosion GPU dispatch failed ({} explosions); falling back to CPU",
                    wave.size(),
                    ex
                );
                return runCpu(wave, packed, GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN);
            }
        }
    }

    private static WaveResult runCpu(
        final List<MassExplosionRaycastKernel.ExplosionSpec> wave,
        final MassExplosionRaycastKernel.PackedBatch packed,
        final GoldLeafWorkloadArbiter.SpillReason reason
    ) {
        final ByteBuffer out = packed.outputBuffer();
        MassExplosionRaycastKernel.executeCpu(
            packed.inputBuffer(),
            null,
            out,
            packed.params(),
            packed.globalWorkItems()
        );
        return new WaveResult(
            List.copyOf(wave),
            extractBitsetWords(out, packed.outputBytes()),
            false,
            reason
        );
    }

    private static int[] extractBitsetWords(final ByteBuffer outputBuf, final int outputBytes) {
        final int wordCount = outputBytes / Integer.BYTES;
        final int[] words = new int[wordCount];
        final ByteBuffer le = outputBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < wordCount; i++) {
            words[i] = le.getInt(i * Integer.BYTES);
        }
        return words;
    }
}
