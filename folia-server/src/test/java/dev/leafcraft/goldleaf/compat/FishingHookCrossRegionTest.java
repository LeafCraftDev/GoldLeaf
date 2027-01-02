package dev.leafcraft.goldleaf.compat;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit regression test verifying {@link FishingHook} guards cross-region {@code hookedIn}
 * accesses and velocity mutations via {@link TickThread#isTickThreadFor(Entity)} ({@code F-001}).
 */
final class FishingHookCrossRegionTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void pullEntityReturnsEarlyForOffRegionTargetWithoutMutatingVelocity() {
        final FishingHook hook = mock(FishingHook.class);
        final Entity owner = mock(Entity.class);
        final Entity offRegionMob = mock(Entity.class);
        final ServerPlayer offRegionPlayer = mock(ServerPlayer.class);

        when(hook.getOwner()).thenReturn(owner);
        when(offRegionMob.hasNullCallback()).thenReturn(false);
        when(offRegionMob.canSimulateMovement()).thenReturn(true);
        when(offRegionPlayer.canSimulateMovement()).thenReturn(true);
        doCallRealMethod().when(hook).pullEntity(any());

        assertFalse(TickThread.isTickThreadFor(offRegionMob));
        assertFalse(TickThread.isTickThreadFor(offRegionPlayer));

        hook.pullEntity(offRegionMob);
        hook.pullEntity(offRegionPlayer);

        verify(offRegionMob, never()).setDeltaMovement(any(Vec3.class));
        verify(offRegionMob, never()).canSimulateMovement();
        verify(offRegionPlayer, never()).setDeltaMovement(any(Vec3.class));
        verify(offRegionPlayer, never()).canSimulateMovement();
    }

    @Test
    void pullEntityMutatesVelocityNormallyForOwnedTarget() {
        final FishingHook hook = mock(FishingHook.class);
        final Entity owner = mock(Entity.class);
        final Entity ownedTarget = mock(Entity.class);

        when(hook.getOwner()).thenReturn(owner);
        when(owner.getX()).thenReturn(10.0);
        when(owner.getY()).thenReturn(65.0);
        when(owner.getZ()).thenReturn(20.0);
        when(hook.getX()).thenReturn(0.0);
        when(hook.getY()).thenReturn(64.0);
        when(hook.getZ()).thenReturn(0.0);
        when(ownedTarget.hasNullCallback()).thenReturn(true);
        when(ownedTarget.isRemoved()).thenReturn(false);
        when(ownedTarget.canSimulateMovement()).thenReturn(true);
        when(ownedTarget.getDeltaMovement()).thenReturn(Vec3.ZERO);
        doCallRealMethod().when(hook).pullEntity(any());

        assertTrue(TickThread.isTickThreadFor(ownedTarget));

        hook.pullEntity(ownedTarget);

        verify(ownedTarget).setDeltaMovement(new Vec3(1.0, 0.1, 2.0));
    }

    @Test
    void retrieveReleasesOffRegionHookedEntityBeforeReelingOrEventDispatch() throws Exception {
        final FishingHook hook = mock(FishingHook.class);
        final Level level = mock(Level.class);
        final Player owner = mock(Player.class);
        final Entity offRegionTarget = mock(Entity.class);
        final ItemStack fishingRod = mock(ItemStack.class);
        final ItemStack offHand = mock(ItemStack.class);
        final Field hookedInField = FishingHook.class.getDeclaredField("hookedIn");
        hookedInField.setAccessible(true);

        when(fishingRod.is(Items.FISHING_ROD)).thenReturn(true);
        when(owner.hasNullCallback()).thenReturn(true);
        when(owner.isRemoved()).thenReturn(false);
        when(owner.canInteractWithLevel()).thenReturn(true);
        when(owner.getMainHandItem()).thenReturn(fishingRod);
        when(owner.getOffhandItem()).thenReturn(offHand);
        when(offRegionTarget.hasNullCallback()).thenReturn(false);
        when(offRegionTarget.getBukkitEntity()).thenThrow(
            new AssertionError("retrieve must release off-region hookedIn before touching its Bukkit entity")
        );
        when(hook.level()).thenReturn(level);
        when(level.isClientSide()).thenReturn(false);
        when(hook.getPlayerOwner()).thenReturn(owner);
        when(hook.distanceToSqr(owner)).thenReturn(0.0);
        when(hook.onGround()).thenReturn(false);
        hookedInField.set(hook, offRegionTarget);
        doAnswer(invocation -> {
            hookedInField.set(hook, null);
            return null;
        }).when(hook).setHookedEntity(null);
        doCallRealMethod().when(hook).retrieve(any(), any());

        try {
            hook.retrieve(ItemStack.EMPTY, InteractionHand.MAIN_HAND);
        } catch (final NullPointerException ignored) {
            // Expected in headless unit test when REEL_IN PlayerFishEvent#callEvent sees Bukkit.server == null
        }

        verify(hook).setHookedEntity(null);
        verify(hook, never()).pullEntity(any());
        verify(offRegionTarget, never()).getBukkitEntity();
    }
}
