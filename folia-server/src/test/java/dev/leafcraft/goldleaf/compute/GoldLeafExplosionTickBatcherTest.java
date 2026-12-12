package dev.leafcraft.goldleaf.compute;

import java.util.List;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link GoldLeafExplosionTickBatcher} bitset-to-explosion ownership mapping,
 * disjoint wave parity, and shutdown cleanup ({@code goldleaf-ADR-027} §3.4).
 */
class GoldLeafExplosionTickBatcherTest {

    @Test
    void testAssignDestroyedBitsToDisjointExplosions() {
        final int sizeX = 64;
        final int sizeY = 16;
        final int sizeZ = 16;
        final float[] resistances = new float[sizeX * sizeY * sizeZ];
        java.util.Arrays.fill(resistances, 0.5f);

        final List<MassExplosionRaycastKernel.ExplosionSpec> specs = List.of(
            new MassExplosionRaycastKernel.ExplosionSpec(8.5f, 8.5f, 8.5f, 3.0f, 101),
            new MassExplosionRaycastKernel.ExplosionSpec(28.5f, 8.5f, 8.5f, 3.0f, 202),
            new MassExplosionRaycastKernel.ExplosionSpec(48.5f, 8.5f, 8.5f, 3.0f, 303)
        );

        final List<List<MassExplosionRaycastKernel.ExplosionSpec>> waves =
            DisjointMassExplosionCoordinator.partitionDisjointWaves(specs);
        assertEquals(1, waves.size(), "Separated explosions should form a single disjoint wave");

        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(
            GoldLeafWorkloadArbiter.ArbiterPolicy.fromConfig(dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults().compute)
        );
        final DisjointMassExplosionCoordinator.WaveResult res = DisjointMassExplosionCoordinator.executeDisjointWave(
            sizeX, sizeY, sizeZ, resistances, specs, arbiter, null, null, 1_000_000L
        );

        final int minX = 100;
        final int minY = 64;
        final int minZ = -32;
        final List<List<BlockPos>> assigned = GoldLeafExplosionTickBatcher.assignDestroyedBitsToExplosions(
            minX, minY, minZ, sizeX, sizeY, sizeZ, res.destroyedBitsetWords(), specs
        );
        assertEquals(3, assigned.size());

        int totalAssigned = 0;
        for (int i = 0; i < specs.size(); i++) {
            final List<BlockPos> blocks = assigned.get(i);
            assertFalse(blocks.isEmpty(), "Each explosion should destroy surrounding low-resistance blocks");
            totalAssigned += blocks.size();
            final MassExplosionRaycastKernel.ExplosionSpec spec = specs.get(i);
            final float reach = DisjointMassExplosionCoordinator.conservativeRadius(spec.power());
            for (final BlockPos pos : blocks) {
                final float lx = (pos.getX() - minX) + 0.5f;
                final float ly = (pos.getY() - minY) + 0.5f;
                final float lz = (pos.getZ() - minZ) + 0.5f;
                assertTrue(Math.abs(lx - spec.relX()) <= reach);
                assertTrue(Math.abs(ly - spec.relY()) <= reach);
                assertTrue(Math.abs(lz - spec.relZ()) <= reach);
            }
        }

        int totalSetBits = 0;
        for (final int word : res.destroyedBitsetWords()) {
            totalSetBits += Integer.bitCount(word);
        }
        assertEquals(totalSetBits, totalAssigned, "Every destroyed bit in a disjoint wave must map to exactly one explosion");
    }

    @Test
    void testShutdownIsIdempotent() {
        assertDoesNotThrow(() -> {
            GoldLeafExplosionTickBatcher.shutdown();
            GoldLeafExplosionTickBatcher.shutdown();
        });
    }
}
