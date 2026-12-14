package dev.leafcraft.goldleaf.compute;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link ItemMergeSpatialHash} {@code O(1)} unmergeable/full-stack
 * short-circuiting, spatial partial-stack merge parity, sub-cell updates, and pool cleanup
 * ({@code goldleaf-ADR-049}, {@code S-001}, {@code S-002}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-046, ADR-115
 * @trace S-001, S-002, F-001
 */
@org.bukkit.support.environment.VanillaFeature
class ItemMergeSpatialHashTest {

    private static ItemEntity mockItem(
        final int id,
        final double x,
        final double y,
        final double z,
        final ItemStack stack,
        final int pickupDelay
    ) {
        final ItemEntity item = mock(ItemEntity.class);
        when(item.getId()).thenReturn(id);
        when(item.getX()).thenReturn(x);
        when(item.getY()).thenReturn(y);
        when(item.getZ()).thenReturn(z);
        when(item.getItem()).thenReturn(stack);
        when(item.isAlive()).thenReturn(true);
        when(item.isRemoved()).thenReturn(false);
        when(item.getBoundingBox()).thenReturn(new AABB(x - 0.125D, y, z - 0.125D, x + 0.125D, y + 0.25D, z + 0.125D));
        item.pickupDelay = pickupDelay;
        item.age = 10;
        item.target = null;
        return item;
    }

    @Test
    void shortCircuitsUnmergeableShulkersAndFullStacks() {
        final ItemMergeSpatialHash hash = new ItemMergeSpatialHash();

        assertTrue(ItemMergeSpatialHash.isUnmergeableOrFull(ItemStack.EMPTY));
        assertTrue(ItemMergeSpatialHash.isUnmergeableOrFull(new ItemStack(Items.SHULKER_BOX, 1)));
        assertTrue(ItemMergeSpatialHash.isUnmergeableOrFull(new ItemStack(Items.DIAMOND_PICKAXE, 1)));
        assertTrue(ItemMergeSpatialHash.isUnmergeableOrFull(new ItemStack(Items.COBBLESTONE, 64)));
        assertFalse(ItemMergeSpatialHash.isUnmergeableOrFull(new ItemStack(Items.COBBLESTONE, 16)));

        final ItemEntity shulker = mockItem(1, 0.5, 64.0, 0.5, new ItemStack(Items.SHULKER_BOX, 1), 0);
        final ItemEntity fullCobble = mockItem(2, 0.5, 64.0, 0.5, new ItemStack(Items.COBBLESTONE, 64), 0);
        hash.index(shulker);
        hash.index(fullCobble);

        assertEquals(0, hash.indexedCount());
        assertEquals(0, hash.bucketCount());
        assertNull(hash.findMergeCandidate(shulker, 2.5D, 2.0D));
        assertNull(hash.findMergeCandidate(fullCobble, 2.5D, 2.0D));
    }

    @Test
    void findsCompatiblePartialStackAcrossAdjacentSubCellsAndIgnoresDistantOrDifferentItems() {
        final ItemMergeSpatialHash hash = new ItemMergeSpatialHash();

        final ItemEntity a = mockItem(10, 1.9, 64.0, 1.9, new ItemStack(Items.COBBLESTONE, 12), 0);
        final ItemEntity b = mockItem(11, 2.4, 64.0, 2.2, new ItemStack(Items.COBBLESTONE, 20), 0);
        final ItemEntity dirt = mockItem(12, 2.0, 64.0, 2.0, new ItemStack(Items.DIRT, 10), 0);
        final ItemEntity far = mockItem(13, 12.0, 64.0, 12.0, new ItemStack(Items.COBBLESTONE, 5), 0);
        final ItemEntity infiniteDelay = mockItem(14, 2.0, 64.0, 2.0, new ItemStack(Items.COBBLESTONE, 5), 32767);

        hash.index(a);
        hash.index(b);
        hash.index(dirt);
        hash.index(far);
        hash.index(infiniteDelay);

        final List<ItemEntity> candidates = new ArrayList<>();
        hash.collectMergeCandidates(a, 2.5D, 2.0D, candidates);
        assertEquals(1, candidates.size());
        assertSame(b, candidates.get(0));
        assertSame(b, hash.findMergeCandidate(a, 2.5D, 2.0D));
    }

    @Test
    void updatesSubCellOnMoveAndClearsCleanlyOnRemoveAndPoolReset() {
        final ItemMergeSpatialHash hash = new ItemMergeSpatialHash();
        final ItemEntity moving = mockItem(20, 0.5, 64.0, 0.5, new ItemStack(Items.IRON_INGOT, 4), 0);
        final ItemEntity target = mockItem(21, 10.5, 64.0, 10.5, new ItemStack(Items.IRON_INGOT, 4), 0);

        hash.index(moving);
        hash.index(target);
        assertNull(hash.findMergeCandidate(moving, 2.5D, 2.0D));

        // Move item into target's sub-cell
        when(moving.getX()).thenReturn(10.2);
        when(moving.getZ()).thenReturn(10.2);
        when(moving.getBoundingBox()).thenReturn(new AABB(10.075, 64.0, 10.075, 10.325, 64.25, 10.325));
        hash.updateCellIfMoved(moving);

        assertSame(target, hash.findMergeCandidate(moving, 2.5D, 2.0D));

        hash.remove(target);
        assertNull(hash.findMergeCandidate(moving, 2.5D, 2.0D));
        assertEquals(1, hash.indexedCount());

        hash.clearForPool();
        assertEquals(0, hash.indexedCount());
        assertEquals(0, hash.bucketCount());
    }
}
