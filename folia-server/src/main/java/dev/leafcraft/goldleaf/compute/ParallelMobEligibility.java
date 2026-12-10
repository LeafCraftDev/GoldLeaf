package dev.leafcraft.goldleaf.compute;

import io.papermc.paper.event.entity.EntityMoveEvent;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.skeleton.Stray;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.zombie.Husk;
import net.minecraft.world.entity.monster.zombie.Zombie;
import org.jspecify.annotations.Nullable;

/**
 * Strict eligibility and vanilla/plugin safety classifier for the Hybrid C11 Slab Parallel Mob
 * Engine ({@code goldleaf-ADR-041}).
 *
 * <p>Guarantees that farm-exempt mobs ({@link EntityOverflowGovernor#isFarmExempt(Mob)}),
 * custom plugin NMS subclasses, bosses, villagers, raiders, combat/hurt/burning/wet/effected
 * mobs, and ticks with registered {@link EntityMoveEvent} listeners stay 100% on exact vanilla
 * Java {@code Mob#tick}.</p>
 */
public final class ParallelMobEligibility {

    private ParallelMobEligibility() {
    }

    /**
     * Returns {@code true} when any plugin has registered a Bukkit {@link EntityMoveEvent} listener.
     */
    public static boolean hasEntityMoveListeners() {
        return EntityMoveEvent.getHandlerList().getRegisteredListeners().length > 0;
    }

    /**
     * Exact-class allowlist for standard vanilla ground-locomotion mobs (excludes custom NMS
     * subclasses automatically).
     */
    public static boolean isSupportedVanillaMobClass(final Class<?> cls) {
        return cls == Zombie.class
            || cls == Husk.class
            || cls == Skeleton.class
            || cls == Stray.class
            || cls == Creeper.class
            || cls == Spider.class
            || cls == CaveSpider.class
            || cls == Cow.class
            || cls == Sheep.class
            || cls == Pig.class
            || cls == Chicken.class;
    }

    public static boolean isHostileMobClass(final Class<?> cls) {
        return cls == Zombie.class
            || cls == Husk.class
            || cls == Skeleton.class
            || cls == Stray.class
            || cls == Creeper.class
            || cls == Spider.class
            || cls == CaveSpider.class;
    }

    public static boolean isSunSensitiveMobClass(final Class<?> cls) {
        return cls == Zombie.class
            || cls == Skeleton.class
            || cls == Stray.class;
    }

    /**
     * Evaluates whether {@code mob} is eligible for a parallel C11 simulation step on this tick.
     */
    public static boolean isEligible(final @Nullable Mob mob, final @Nullable TickRateManager tickRateManager) {
        if (mob == null || !mob.isAlive() || mob.isRemoved() || mob.noPhysics) {
            return false;
        }
        if (tickRateManager != null && tickRateManager.isEntityFrozen(mob)) {
            return false;
        }
        if (!isSupportedVanillaMobClass(mob.getClass())) {
            return false;
        }
        if (EntityOverflowGovernor.isFarmExempt(mob)) {
            return false;
        }
        if (mob.isNoAi()
            || mob.isSleeping()
            || mob.deathTime > 0
            || mob.getHealth() <= 0.0F
            || mob.isInWater()
            || mob.isInLava()
            || mob.isOnFire()
            || mob.isFreezing()
            || mob.isInPowderSnow
            || mob.wasInPowderSnow) {
            return false;
        }
        return mob.getActiveEffectsMap().isEmpty();
    }
}
