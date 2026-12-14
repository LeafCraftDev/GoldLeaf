package dev.leafcraft.goldleaf.compute;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link EntityCollisionGrid} returns bit-exact equivalent candidate sets
 * compared to brute-force {@code O(P^2)} AABB scanning across dense overlapping crowds, and
 * releases all entity references on {@code clear()} ({@code S-001}, {@code S-002}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-051, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, F-001
 */
@org.bukkit.support.environment.VanillaFeature
class EntityCollisionGridTest {

    private static Entity mockEntity(final int id, final double x, final double y, final double z) {
        final Entity e = mock(Entity.class);
        when(e.getId()).thenReturn(id);
        when(e.getX()).thenReturn(x);
        when(e.getY()).thenReturn(y);
        when(e.getZ()).thenReturn(z);
        when(e.getBlockX()).thenReturn((int) Math.floor(x));
        when(e.getBlockZ()).thenReturn((int) Math.floor(z));
        when(e.isRemoved()).thenReturn(false);
        when(e.getBoundingBox()).thenReturn(new AABB(x - 0.3D, y, z - 0.3D, x + 0.3D, y + 1.8D, z + 0.3D));
        return e;
    }

    @Test
    void matchesBruteForcePushCandidateSetsAcrossDenseCrowd() {
        final Random rng = new Random(0x6B67C011L);
        final int count = 200;
        final Entity[] crowd = new Entity[count];
        for (int i = 0; i < count; i++) {
            final double x = 0.5D + rng.nextDouble() * 14.5D; // inside chunk (0,0)
            final double z = 0.5D + rng.nextDouble() * 14.5D;
            crowd[i] = mockEntity(i + 1, x, 64.0D, z);
        }

        final EntityCollisionGrid grid = new EntityCollisionGrid();
        grid.ensureTick(100L);
        grid.indexChunkEntities(0L, crowd, crowd.length);
        assertEquals(count, grid.indexedEntityCount());

        final Predicate<Entity> evenOnly = e -> (e.getId() & 1) == 0;
        final List<Entity> gridOut = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final Entity self = crowd[i];
            final AABB box = self.getBoundingBox();

            final Set<Entity> brute = new HashSet<>();
            for (int j = 0; j < count; j++) {
                final Entity other = crowd[j];
                if (other != self && other.getBoundingBox().intersects(box) && evenOnly.test(other)) {
                    brute.add(other);
                }
            }

            gridOut.clear();
            grid.queryChunk(0, 0, self, box, gridOut, evenOnly);
            assertEquals(brute.size(), gridOut.size(), "candidate count mismatch for entity " + i);
            assertEquals(brute, new HashSet<>(gridOut), "candidate set mismatch for entity " + i);
        }

        grid.clear();
        assertEquals(0, grid.indexedEntityCount());
    }
}
