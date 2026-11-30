package dev.leafcraft.goldleaf.compute;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.ElderGuardian;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.raid.Raider;
import org.jspecify.annotations.NullMarked;

/**
 * Per-region closed-loop Tier 3 entity AI overflow governor ({@code goldleaf-ADR-035} §2.6).
 *
 * <p>Owned exclusively by a single Folia region thread ({@code F-001}) inside
 * {@link EntitySlabTickCoordinator.RegionSlabContext}. Tracks per-region EWMA MSPT with
 * hysteresis ({@code NORMAL} &harr; {@code HARD_OVERFLOW} &harr; {@code EMERGENCY}) and computes
 * deterministic {@link Mob#serverAiStep()} cadence intervals fed by the GPU {@code K3a}
 * nearest-player distance while enforcing a hard technical-farm exemption mask
 * ({@code goldleaf-ADR-008}).</p>
 *
 * @governedBy goldleaf-ADR-035, goldleaf-ADR-008, goldleaf-ADR-033, goldleaf-ADR-027
 * @trace F-001, S-001, S-004, S-005
 */
@NullMarked
public final class EntityOverflowGovernor {

    public enum State {
        NORMAL,
        SOFT_OVERFLOW,
        HARD_OVERFLOW,
        EMERGENCY
    }

    static final double EWMA_ALPHA = 0.1D;
    static final double DISTANCE_RAMP_SPAN_BLOCKS = 48.0D;
    static final float NO_PLAYER_DIST_SQ_SENTINEL = 1.0e12f;

    private volatile boolean initialized;
    private volatile double ewmaMspt;
    private volatile State state = State.NORMAL;

    public EntityOverflowGovernor() {
    }

    public State state() {
        return this.state;
    }

    public double ewmaMspt() {
        return this.ewmaMspt;
    }

    public void reset() {
        this.initialized = false;
        this.ewmaMspt = 0.0D;
        this.state = State.NORMAL;
    }

    /**
     * Records one completed region tick duration in milliseconds and updates the hysteresis state.
     */
    public State recordTickDurationMs(
        final double tickMs,
        final double enterMspt,
        final double exitMspt,
        final double emergencyMspt
    ) {
        return recordTickDurationMs(tickMs, Double.POSITIVE_INFINITY, 0.0D, enterMspt, exitMspt, emergencyMspt);
    }

    /**
     * Records one completed region tick duration in milliseconds and updates the 4-state
     * hysteresis state machine ({@code NORMAL} &harr; {@code SOFT_OVERFLOW} &harr;
     * {@code HARD_OVERFLOW} &harr; {@code EMERGENCY}).
     */
    public State recordTickDurationMs(
        final double tickMs,
        final double softEnterMspt,
        final double softExitMspt,
        final double hardEnterMspt,
        final double hardExitMspt,
        final double emergencyMspt
    ) {
        if (!Double.isFinite(tickMs) || tickMs < 0.0D) {
            return this.state;
        }
        if (!this.initialized) {
            this.ewmaMspt = tickMs;
            this.initialized = true;
        } else {
            this.ewmaMspt = (EWMA_ALPHA * tickMs) + ((1.0D - EWMA_ALPHA) * this.ewmaMspt);
        }

        final boolean softEnabled = Double.isFinite(softEnterMspt) && softEnterMspt < hardEnterMspt;
        switch (this.state) {
            case NORMAL -> {
                if (this.ewmaMspt >= emergencyMspt) {
                    this.state = State.EMERGENCY;
                } else if (this.ewmaMspt >= hardEnterMspt) {
                    this.state = State.HARD_OVERFLOW;
                } else if (softEnabled && this.ewmaMspt >= softEnterMspt) {
                    this.state = State.SOFT_OVERFLOW;
                }
            }
            case SOFT_OVERFLOW -> {
                if (this.ewmaMspt >= emergencyMspt) {
                    this.state = State.EMERGENCY;
                } else if (this.ewmaMspt >= hardEnterMspt) {
                    this.state = State.HARD_OVERFLOW;
                } else if (!softEnabled || this.ewmaMspt < softExitMspt) {
                    this.state = State.NORMAL;
                }
            }
            case HARD_OVERFLOW -> {
                if (this.ewmaMspt >= emergencyMspt) {
                    this.state = State.EMERGENCY;
                } else if (this.ewmaMspt < hardExitMspt) {
                    this.state = (softEnabled && this.ewmaMspt >= softExitMspt) ? State.SOFT_OVERFLOW : State.NORMAL;
                }
            }
            case EMERGENCY -> {
                if (this.ewmaMspt < hardExitMspt) {
                    this.state = (softEnabled && this.ewmaMspt >= softExitMspt) ? State.SOFT_OVERFLOW : State.NORMAL;
                } else if (this.ewmaMspt < hardEnterMspt) {
                    this.state = State.HARD_OVERFLOW;
                }
            }
        }
        return this.state;
    }

    /**
     * Computes the deterministic AI tick cadence interval ({@code 1} = every tick,
     * {@code [2..maxTickInterval]} = run 1 out of every {@code interval} ticks).
     *
     * <p>{@code nearestPlayerDistSq < 0} means distance is unavailable and fails safe to {@code 1}.
     * Values {@code >= 1e12f} indicate no player is present in the region.</p>
     */
    public static int computeTickInterval(
        final State state,
        final float nearestPlayerDistSq,
        final int startDistance,
        final int maxTickInterval
    ) {
        if (state == State.NORMAL || state == State.SOFT_OVERFLOW || nearestPlayerDistSq < 0.0f) {
            return 1;
        }
        final int clampedMax = Math.max(2, Math.min(20, maxTickInterval));
        if (nearestPlayerDistSq >= NO_PLAYER_DIST_SQ_SENTINEL) {
            return clampedMax;
        }
        final double startDist = Math.max(0, startDistance);
        final double startSq = startDist * startDist;
        if (nearestPlayerDistSq <= startSq) {
            return state == State.EMERGENCY ? 2 : 1;
        }
        final double dist = Math.sqrt(nearestPlayerDistSq);
        final double t = Math.min(1.0D, (dist - startDist) / DISTANCE_RAMP_SPAN_BLOCKS);
        final int minRemoteInterval = state == State.EMERGENCY ? Math.min(3, clampedMax) : 2;
        final int scaled = minRemoteInterval + (int) Math.round(t * (clampedMax - minRemoteInterval));
        return Math.max(minRemoteInterval, Math.min(clampedMax, scaled));
    }

    /**
     * Murmur3 32-bit avalanche mixer used to decorrelate sequential entity IDs from spawn ticks
     * and break even-interval resonance with vanilla {@code (tickCount + id) % 2} goal ticks.
     */
    static int mix32(int x) {
        x ^= (x >>> 16);
        x *= 0x85EBCA6B;
        x ^= (x >>> 13);
        x *= 0xC2B2AE35;
        x ^= (x >>> 16);
        return x;
    }

    /**
     * Deterministic cadence check: returns {@code true} when this tick's {@code serverAiStep()}
     * should be skipped for an entity with {@code gameTime} and {@code entityId}.
     */
    public static boolean shouldSkipTick(final long gameTime, final int entityId, final int interval) {
        if (interval <= 1) {
            return false;
        }
        return (((int) gameTime + mix32(entityId)) & Integer.MAX_VALUE) % interval != 0;
    }

    /**
     * Backward-compatible overload delegating to {@link #shouldSkipTick(long, int, int)}.
     */
    public static boolean shouldSkipTick(final int tickCount, final int entityId, final int interval) {
        return shouldSkipTick((long) tickCount, entityId, interval);
    }

    /**
     * Hard technical-farm and gameplay-critical exemption mask ({@code goldleaf-ADR-008},
     * {@code goldleaf-ADR-035} §2.6). Exempt mobs are never throttled by Tier 3 overflow.
     */
    public static boolean isFarmExempt(final Mob mob) {
        if (mob.hasCustomName()
            || mob.isLeashed()
            || mob.isVehicle()
            || mob.isPassenger()
            || mob.getTarget() != null
            || mob.hurtTime > 0) {
            return true;
        }
        if (mob instanceof TamableAnimal tamable && tamable.isTame()) {
            return true;
        }
        if (mob instanceof Raider) {
            return true;
        }
        if (mob instanceof EnderDragon
            || mob instanceof WitherBoss
            || mob instanceof Warden
            || mob instanceof ElderGuardian) {
            return true;
        }
        if (mob instanceof Villager villager) {
            if (villager.isTrading() || villager.isSleeping()) {
                return true;
            }
            final Brain<Villager> brain = villager.getBrain();
            return brain.hasMemoryValue(MemoryModuleType.NEAREST_HOSTILE)
                || brain.hasMemoryValue(MemoryModuleType.HURT_BY)
                || brain.hasMemoryValue(MemoryModuleType.HURT_BY_ENTITY)
                || brain.hasMemoryValue(MemoryModuleType.DANGER_DETECTED_RECENTLY)
                || brain.hasMemoryValue(MemoryModuleType.HOME)
                || brain.hasMemoryValue(MemoryModuleType.JOB_SITE);
        }
        if (mob instanceof Piglin piglin) {
            if (!piglin.getOffhandItem().isEmpty()) {
                return true;
            }
            final Brain<Piglin> brain = piglin.getBrain();
            return brain.hasMemoryValue(MemoryModuleType.ADMIRING_ITEM)
                || brain.hasMemoryValue(MemoryModuleType.NEAREST_VISIBLE_WANTED_ITEM);
        }
        if (mob instanceof Hoglin hoglin) {
            final Brain<Hoglin> brain = hoglin.getBrain();
            return brain.hasMemoryValue(MemoryModuleType.NEAREST_REPELLENT)
                || brain.hasMemoryValue(MemoryModuleType.AVOID_TARGET);
        }
        return false;
    }
}
