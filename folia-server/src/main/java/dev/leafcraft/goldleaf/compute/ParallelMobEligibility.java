package dev.leafcraft.goldleaf.compute;

import io.papermc.paper.event.entity.EntityMoveEvent;
import net.kyori.adventure.util.TriState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.armadillo.Armadillo;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.cow.MushroomCow;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Donkey;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.equine.Mule;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.feline.Ocelot;
import net.minecraft.world.entity.animal.fox.Fox;
import net.minecraft.world.entity.animal.goat.Goat;
import net.minecraft.world.entity.animal.panda.Panda;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.polarbear.PolarBear;
import net.minecraft.world.entity.animal.rabbit.Rabbit;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.animal.sniffer.Sniffer;
import net.minecraft.world.entity.animal.turtle.Turtle;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Endermite;
import net.minecraft.world.entity.monster.Silverfish;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.entity.monster.skeleton.Bogged;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.skeleton.Stray;
import net.minecraft.world.entity.monster.skeleton.WitherSkeleton;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.entity.monster.zombie.Husk;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.monster.zombie.ZombieVillager;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.arrow.SpectralArrow;
import net.minecraft.world.entity.raid.Raider;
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
            || cls == Drowned.class
            || cls == ZombieVillager.class
            || cls == ZombifiedPiglin.class
            || cls == Skeleton.class
            || cls == Stray.class
            || cls == Bogged.class
            || cls == WitherSkeleton.class
            || cls == Creeper.class
            || cls == Spider.class
            || cls == CaveSpider.class
            || cls == Witch.class
            || cls == Pillager.class
            || cls == Vindicator.class
            || cls == Silverfish.class
            || cls == Endermite.class
            || cls == Cow.class
            || cls == MushroomCow.class
            || cls == Sheep.class
            || cls == Pig.class
            || cls == Chicken.class
            || cls == Rabbit.class
            || cls == Goat.class
            || cls == Fox.class
            || cls == Wolf.class
            || cls == Cat.class
            || cls == Ocelot.class
            || cls == Llama.class
            || cls == Horse.class
            || cls == Donkey.class
            || cls == Mule.class
            || cls == PolarBear.class
            || cls == Turtle.class
            || cls == Panda.class
            || cls == Sniffer.class
            || cls == Armadillo.class
            || cls == Camel.class;
    }

    public static boolean isHostileMobClass(final Class<?> cls) {
        return cls == Zombie.class
            || cls == Husk.class
            || cls == Drowned.class
            || cls == ZombieVillager.class
            || cls == Skeleton.class
            || cls == Stray.class
            || cls == Bogged.class
            || cls == WitherSkeleton.class
            || cls == Creeper.class
            || cls == Spider.class
            || cls == CaveSpider.class
            || cls == Witch.class
            || cls == Pillager.class
            || cls == Vindicator.class
            || cls == Silverfish.class
            || cls == Endermite.class;
    }

    public static boolean isSunSensitiveMobClass(final Class<?> cls) {
        return cls == Zombie.class
            || cls == Drowned.class
            || cls == ZombieVillager.class
            || cls == Skeleton.class
            || cls == Stray.class
            || cls == Bogged.class;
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
        if (mob instanceof ZombieVillager zv && zv.isConverting()) {
            return false;
        }
        if (mob instanceof Raider raider && raider.hasActiveRaid()) {
            return false;
        }
        if (mob instanceof Witch witch && (witch.isDrinkingPotion() || witch.getTargetRaw() != null)) {
            return false;
        }
        if (mob instanceof TamableAnimal tamable && (tamable.isTame() || tamable.isInSittingPose())) {
            return false;
        }
        if (mob instanceof NeutralMob neutral && neutral.isAngry()) {
            return false;
        }
        if (mob instanceof Camel camel && (camel.isCamelSitting() || camel.isVehicle())) {
            return false;
        } else if (mob instanceof AbstractHorse horse && (horse.isTamed() || horse.isEating() || horse.isVehicle())) {
            return false;
        }
        if (mob instanceof Fox fox && fox.isSitting()) {
            return false;
        }
        if (mob instanceof Panda panda && (panda.isSitting() || panda.isEating())) {
            return false;
        }
        if (mob instanceof Turtle turtle && (turtle.isLayingEgg() || turtle.hasEgg())) {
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

    /**
     * Evaluates whether a non-mob kinematic entity ({@link ItemEntity}, {@link ExperienceOrb}, or
     * in-ground {@link Arrow}/{@link SpectralArrow}) is eligible for parallel C11 voxel-grid
     * verification and physics stepping with 100% vanilla farm/pickup/merge/despawn parity.
     */
    public static boolean isEligibleKinematic(
        final @Nullable Entity entity,
        final @Nullable ServerLevel level,
        final @Nullable TickRateManager tickRateManager
    ) {
        if (entity == null || !entity.isAlive() || entity.isRemoved() || entity.isPassenger() || entity.isVehicle()) {
            return false;
        }
        if (tickRateManager != null && tickRateManager.isEntityFrozen(entity)) {
            return false;
        }
        if (entity.isInWater()
            || entity.isInLava()
            || entity.isOnFire()
            || entity.isFreezing()
            || entity.isInPowderSnow
            || entity.wasInPowderSnow) {
            return false;
        }
        final Class<?> cls = entity.getClass();
        if (cls == ItemEntity.class) {
            final ItemEntity item = (ItemEntity) entity;
            if (item.noPhysics
                || item.getItem().isEmpty()
                || item.frictionState != TriState.NOT_SET
                || item.pickupDelay == 32767) {
                return false;
            }
            final int despawnRate = item.paper$getDespawnRate();
            if (item.age != -32768 && (despawnRate <= 0 || item.age >= despawnRate - 2)) {
                return false;
            }
            // Defer any potential merge tick (rate=2 moving, rate=40 stationary) so mergeWithNeighbours runs verbatim
            final boolean stationary = item.onGround()
                && item.getDeltaMovement().horizontalDistanceSqr() <= 1.0E-5D;
            final int mergeRate = stationary ? 40 : 2;
            return (item.tickCount % mergeRate) != 0;
        }
        if (cls == ExperienceOrb.class) {
            final ExperienceOrb orb = (ExperienceOrb) entity;
            if (orb.paper$hasFollowingPlayer() || orb.paper$getAge() >= 5998) {
                return false;
            }
            return (orb.tickCount % 20) != 1;
        }
        if ((cls == Arrow.class || cls == SpectralArrow.class) && level != null) {
            final AbstractArrow arrow = (AbstractArrow) entity;
            if (arrow.isInWaterOrRain()) {
                return false;
            }
            return arrow.paper$isInGroundFastPathEligible(level);
        }
        return false;
    }
}
