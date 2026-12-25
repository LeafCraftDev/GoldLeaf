package dev.leafcraft.goldleaf.threading;

import dev.leafcraft.goldleaf.storage.GhostChunkInvalidationRegistry;
import dev.leafcraft.goldleaf.storage.GhostViewRingTracker;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.InsideBlockEffectType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gate 1 parity tests for profiler-driven single-threaded hot-path optimizations:
 * lazy {@link InsideBlockEffectApplier.StepBasedCollector}, {@link EntityEquipment} empty/visibility
 * fast paths, {@link TickingBlockEntity#paper$isChunkTicking}, and {@link GhostViewRingTracker}
 * cached pending-invalidation polling ({@code goldleaf-ADR-061}, {@code REQ-GL-SCHED-008}).
 *
 * @governedBy goldleaf-ADR-061, goldleaf-ADR-013
 * @trace REQ-GL-SCHED-008, REQ-GL-PARITY-001, S-002, S-005
 */
class SingleThreadHotPathParityTest {

    @Test
    void lazyStepBasedCollectorSkipsEmptyStepsAndPreservesExactOrdering() {
        final InsideBlockEffectApplier.StepBasedCollector collector = new InsideBlockEffectApplier.StepBasedCollector();
        final Entity entity = mock(Entity.class);
        when(entity.isAlive()).thenReturn(true);

        // Empty steps must be no-ops without throwing
        collector.advanceStep(0, BlockPos.ZERO);
        collector.advanceStep(1, new BlockPos(1, 64, 1));
        collector.applyAndClear(entity);

        // Non-empty step must execute before -> apply -> after in APPLY_ORDER
        final List<String> order = new ArrayList<>();
        collector.advanceStep(2, new BlockPos(2, 64, 2));
        collector.runAfter(InsideBlockEffectType.FREEZE, e -> order.add("after:freeze"));
        collector.runBefore(InsideBlockEffectType.FREEZE, e -> order.add("before:freeze"));
        collector.runBefore(InsideBlockEffectType.FIRE_IGNITE, e -> order.add("before:fire"));
        collector.advanceStep(3, new BlockPos(3, 64, 3));
        collector.runAfter(InsideBlockEffectType.EXTINGUISH, e -> order.add("after:extinguish"));
        collector.applyAndClear(entity);

        assertEquals(
            List.of("before:freeze", "after:freeze", "before:fire", "after:extinguish"),
            order
        );

        // Subsequent empty applyAndClear must not replay previous step effects
        order.clear();
        collector.applyAndClear(entity);
        assertTrue(order.isEmpty());
    }

    @Test
    void entityEquipmentTracksNonEmptyStateAndSkipsVisibilityLoopWhenEmpty() {
        final EntityEquipment eq = new EntityEquipment();
        final Entity target = mock(Entity.class);

        assertTrue(eq.isEmpty());
        assertFalse(eq.paper$hasAnyEquippedItem());
        assertEquals(0.8D, eq.paper$multiplyMobVisibility(target, 0.8D));

        // Setting EMPTY keeps non-empty flag false
        eq.set(EquipmentSlot.HEAD, ItemStack.EMPTY);
        assertTrue(eq.isEmpty());
        assertFalse(eq.paper$hasAnyEquippedItem());

        // clear() resets state cleanly
        eq.clear();
        assertTrue(eq.isEmpty());
    }

    @Test
    void tickingBlockEntityDefaultIsChunkTickingDelegatesToLevelShouldTickBlocksAt() {
        final Level level = mock(Level.class);
        final BlockPos pos = new BlockPos(32, 64, -16);
        when(level.shouldTickBlocksAt(pos)).thenReturn(true);

        final TickingBlockEntity customTicker = new TickingBlockEntity() {
            @Override
            public void tick() {}

            @Override
            public boolean isRemoved() {
                return false;
            }

            @Override
            public BlockPos getPos() {
                return pos;
            }

            @Override
            public String getType() {
                return "test";
            }

            @Override
            public BlockEntity getTileEntity() {
                return null;
            }
        };

        assertTrue(customTicker.paper$isChunkTicking(level));
        verify(level).shouldTickBlocksAt(pos);
    }

    @Test
    void ghostViewRingTrackerCachedInvalidationCounterMatchesRegistryAcrossLifecycle() {
        final GhostChunkInvalidationRegistry registry = new GhostChunkInvalidationRegistry();
        final GhostViewRingTracker tracker = new GhostViewRingTracker(GhostViewRingTracker.Config.defaults(), registry, 77L);

        assertFalse(tracker.hasAnyInvalidated());
        tracker.markGhosted(101L, 0x1234L);
        assertFalse(tracker.hasAnyInvalidated());

        // Cross-region mutation increments cached counter immediately
        assertEquals(1, registry.onChunkMutated(101L));
        assertTrue(tracker.hasAnyInvalidated());

        // Recall clears pending counter and unregisters cleanly (S-002)
        tracker.pollRecallDigest(101L);
        assertFalse(tracker.hasAnyInvalidated());

        // Re-register + clearAll resets cached counter cleanly (S-002)
        tracker.markGhosted(202L, 0x5678L);
        assertEquals(1, registry.onChunkMutated(202L));
        assertTrue(tracker.hasAnyInvalidated());
        tracker.clearAll();
        assertFalse(tracker.hasAnyInvalidated());
    }
}
