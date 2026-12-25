package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link OrbMergeSpatialHash} ({@code goldleaf-ADR-049}, {@code S-001}, {@code S-002}).
 */
class OrbMergeSpatialHashTest {

    private static ExperienceOrb mockOrb(
        final int id,
        final int value,
        final double x,
        final double y,
        final double z,
        final boolean alive
    ) {
        final ExperienceOrb orb = mock(ExperienceOrb.class);
        when(orb.getId()).thenReturn(id);
        when(orb.getValue()).thenReturn(value);
        when(orb.getX()).thenReturn(x);
        when(orb.getY()).thenReturn(y);
        when(orb.getZ()).thenReturn(z);
        when(orb.isAlive()).thenReturn(alive);
        when(orb.isRemoved()).thenReturn(!alive);
        when(orb.getBoundingBox()).thenReturn(new AABB(x - 0.25D, y, z - 0.25D, x + 0.25D, y + 0.5D, z + 0.25D));
        return orb;
    }

    @Test
    void collectsExactVanillaMergeCandidatesAndExcludesWrongGroupOrValueOrDistance() {
        final OrbMergeSpatialHash hash = new OrbMergeSpatialHash();
        final int orbGroups = 40;

        final ExperienceOrb source = mockOrb(10, 7, 10.0D, 64.0D, 10.0D, true);
        final ExperienceOrb matchingNear = mockOrb(50, 7, 10.4D, 64.0D, 10.3D, true); // (50 - 10) % 40 == 0, value 7
        final ExperienceOrb wrongGroup = mockOrb(51, 7, 10.2D, 64.0D, 10.2D, true);   // (51 - 10) % 40 != 0
        final ExperienceOrb wrongValue = mockOrb(90, 3, 10.2D, 64.0D, 10.2D, true);   // value 3 != 7
        final ExperienceOrb tooFar = mockOrb(130, 7, 15.0D, 64.0D, 10.0D, true);      // outside inflate(0.5)

        hash.index(source);
        hash.index(matchingNear);
        hash.index(wrongGroup);
        hash.index(wrongValue);
        hash.index(tooFar);
        assertEquals(5, hash.size());

        final List<ExperienceOrb> out = new ArrayList<>();
        hash.collectMergeCandidates(source, source.getBoundingBox().inflate(0.5D), orbGroups, out);
        assertEquals(1, out.size(), "Only matching group, value, and AABB candidate may merge");
        assertSame(matchingNear, out.get(0));

        // findMergeTarget mirrors tryMergeToExisting for newly awarded orbs
        final AABB awardBox = AABB.ofSize(new net.minecraft.world.phys.Vec3(10.2D, 64.2D, 10.2D), 1.0D, 1.0D, 1.0D);
        final ExperienceOrb target = hash.findMergeTarget(awardBox, 10, 7, orbGroups);
        assertNotNull(target);
        assertTrue(target == source || target == matchingNear);
        assertNull(hash.findMergeTarget(awardBox, 12, 7, orbGroups), "Non-matching group must return null");
    }

    @Test
    void handlesSubCellMovementRemovalAndClearForPool() {
        final OrbMergeSpatialHash hash = new OrbMergeSpatialHash();
        final ExperienceOrb orb = mockOrb(40, 5, 1.0D, 64.0D, 1.0D, true);
        hash.index(orb);
        assertEquals(1, hash.size());

        // Move across 2x2 sub-cell border
        when(orb.getX()).thenReturn(20.0D);
        when(orb.getZ()).thenReturn(-14.0D);
        when(orb.getBoundingBox()).thenReturn(new AABB(19.75D, 64.0D, -14.25D, 20.25D, 64.5D, -13.75D));
        hash.updateCellIfMoved(orb);
        assertEquals(1, hash.size());

        final AABB oldBox = new AABB(0.0D, 63.5D, 0.0D, 2.0D, 65.0D, 2.0D);
        final AABB newBox = new AABB(19.5D, 63.5D, -14.5D, 20.5D, 65.0D, -13.5D);
        assertNull(hash.findMergeTarget(oldBox, 0, 5, 40), "Old cell must be unlinked after move");
        assertSame(orb, hash.findMergeTarget(newBox, 0, 5, 40), "New cell must contain moved orb");

        hash.remove(orb);
        assertEquals(0, hash.size());
        assertNull(hash.findMergeTarget(newBox, 0, 5, 40));

        // Re-index and verify clearForPool releases all state (S-002)
        hash.index(orb);
        assertEquals(1, hash.size());
        hash.clearForPool();
        assertEquals(0, hash.size());
        assertNull(hash.findMergeTarget(newBox, 0, 5, 40));
    }
}
