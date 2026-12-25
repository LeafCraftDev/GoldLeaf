package dev.leafcraft.goldleaf.compute;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.spi.EntitySleepSpi;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.Phantom;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartCommandBlock;
import net.minecraft.world.entity.vehicle.minecart.MinecartFurnace;
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import net.minecraft.world.entity.vehicle.minecart.MinecartSpawner;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

/**
 * Per-region tickless {@code NO_HZ} entity scheduler backed by {@link HashedEntityTimerWheel}
 * and {@link SectionEpochWaitQueue} ({@code goldleaf-ADR-049}, {@code TICKLESS-01..04}).
 *
 * <p>Eligible quiescent mobs are dequeued strictly from {@code RegionizedWorldData#entityTickList}
 * while remaining resident in {@code EntityLookup}, {@code allEntities}, {@code loadedEntities},
 * {@code trackerEntities}, and chunk entity slices so spatial queries, raycasts, collisions,
 * and minecart/boat pickups behave identically to vanilla. Wake interrupts re-enqueue entities
 * onto {@code entityTickList} and, when firing mid-entity-tick, onto {@code sameTickWakeQueue}
 * guarded by {@code Entity#goldleaf$lastTickedGameTime} for true 0-tick wakeup latency without
 * double-ticking ({@code S-001}, {@code DSN-1}).</p>
 *
 * <p>Strictly owned by one Folia region {@code TickThread} ({@code F-001}). All dormant entities
 * are deterministically woken with lossless catch-up on region {@code merge}/{@code split} and
 * unlinked on entity removal or {@code resetForPool} ({@code DSN-2}, {@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-008, goldleaf-ADR-038, goldleaf-ADR-046, ADR-115
 * @trace TICKLESS-01, TICKLESS-02, TICKLESS-03, TICKLESS-04, S-001, S-002, S-004, S-005, F-001
 */
public final class TicklessEntityScheduler {

    public static final double PASSIVE_PLAYER_WAKE_RADIUS = 16.0D;
    public static final double PASSIVE_PLAYER_WAKE_RADIUS_SQ = PASSIVE_PLAYER_WAKE_RADIUS * PASSIVE_PLAYER_WAKE_RADIUS;
    public static final double HOSTILE_PLAYER_WAKE_RADIUS = 32.0D;
    public static final double HOSTILE_PLAYER_WAKE_RADIUS_SQ = HOSTILE_PLAYER_WAKE_RADIUS * HOSTILE_PLAYER_WAKE_RADIUS;
    public static final double ITEM_PICKUP_WAKE_RADIUS = 2.5D;
    public static final double ITEM_PICKUP_WAKE_RADIUS_SQ = ITEM_PICKUP_WAKE_RADIUS * ITEM_PICKUP_WAKE_RADIUS;
    public static final double ORB_FOLLOW_WAKE_RADIUS = 8.5D;
    public static final double ORB_FOLLOW_WAKE_RADIUS_SQ = ORB_FOLLOW_WAKE_RADIUS * ORB_FOLLOW_WAKE_RADIUS;
    public static final double VEHICLE_PROXIMITY_WAKE_RADIUS = 4.0D;
    public static final double VEHICLE_PROXIMITY_WAKE_RADIUS_SQ = VEHICLE_PROXIMITY_WAKE_RADIUS * VEHICLE_PROXIMITY_WAKE_RADIUS;
    public static final double INSTANT_DESPAWN_RADIUS = 128.0D;
    public static final double INSTANT_DESPAWN_RADIUS_SQ = INSTANT_DESPAWN_RADIUS * INSTANT_DESPAWN_RADIUS;
    private static final long ABSENT_CELL_KEY = Long.MIN_VALUE;
    public static final double VILLAGER_HOSTILE_GUARD_RADIUS = 16.0D;
    public static final int SOFT_DESPAWN_NO_ACTION_THRESHOLD = 600;
    public static final int SOFT_DESPAWN_CHANCE_DENOMINATOR = 800;
    private static final double LOG_ONE_MINUS_DESPAWN_P = Math.log(799.0D / 800.0D);
    private static final long[] SCHEDULE_BOUNDARIES = {2000L, 9000L, 11000L, 12000L};
    private static final long DAY_LENGTH_TICKS = 24000L;
    private static final long SUNRISE_WRAP_START = 23460L;
    private static final long SUNSET_END = 12542L;
    private static final int MAX_SAME_TICK_DRAIN = 65536;
    private static final int INITIAL_SLOT_CAPACITY = 64;

    private static final ThreadLocal<BlockPos.MutableBlockPos> CONFINEMENT_PROBE =
        ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * Releases the calling thread's cached tickless confinement and epoch scratch ({@code S-002}).
     */
    public static void clearThreadLocalScratch() {
        CONFINEMENT_PROBE.remove();
        SpiProvider.clearThreadLocalScratch();
    }

    private static final SpiProvider GLOBAL_PROVIDER = new SpiProvider();

    private final HashedEntityTimerWheel wheel = new HashedEntityTimerWheel();
    private final SectionEpochWaitQueue waitQueue = new SectionEpochWaitQueue();
    private final ArrayDeque<Entity> sameTickWakeQueue = new ArrayDeque<>(32);
    private final IntOpenHashSet sameTickWakeIds = new IntOpenHashSet(32);

    // Per-slot spatial metadata for player proximity / >128-block departure detection (TICKLESS-03)
    private double[] slotX = new double[INITIAL_SLOT_CAPACITY];
    private double[] slotY = new double[INITIAL_SLOT_CAPACITY];
    private double[] slotZ = new double[INITIAL_SLOT_CAPACITY];
    private double[] slotWakeRadiusSq = new double[INITIAL_SLOT_CAPACITY];
    private boolean[] slotHostileDespawnable = new boolean[INITIAL_SLOT_CAPACITY];
    private boolean[] slotWasWithin128 = new boolean[INITIAL_SLOT_CAPACITY];
    private boolean[] slotIsMob = new boolean[INITIAL_SLOT_CAPACITY];
    private boolean[] slotIsOrb = new boolean[INITIAL_SLOT_CAPACITY];
    private boolean[] slotStackedOnEntity = new boolean[INITIAL_SLOT_CAPACITY];
    private int[] slotToMobListIdx = new int[INITIAL_SLOT_CAPACITY];
    private long[] slotProximityCellKey = new long[INITIAL_SLOT_CAPACITY];
    private int[] slotProximityBucketIdx = new int[INITIAL_SLOT_CAPACITY];
    private int[] slotWakeableBucketIdx = new int[INITIAL_SLOT_CAPACITY];
    private final IntArrayList dormantMobSlots = new IntArrayList(32);
    private final Long2ObjectOpenHashMap<IntArrayList> proximityCellBuckets = new Long2ObjectOpenHashMap<>(256);
    private final Long2ObjectOpenHashMap<IntArrayList> wakeableProximityBuckets = new Long2ObjectOpenHashMap<>(64);
    private int dormantOrbCount;
    private int dormantStackedCount;
    private final IntOpenHashSet passiveWokenVehicles = new IntOpenHashSet(32);
    private int[] proximityScratch = new int[32];

    {
        Arrays.fill(this.slotToMobListIdx, -1);
        Arrays.fill(this.slotProximityCellKey, ABSENT_CELL_KEY);
        Arrays.fill(this.slotProximityBucketIdx, -1);
        Arrays.fill(this.slotWakeableBucketIdx, -1);
    }

    // Environmental transition tracking per region
    private boolean envInitialized;
    private long lastDayTime;
    private boolean lastWasDaylight;
    private boolean lastWasRaining;
    private boolean lastWasThundering;
    private long lastPlayerFingerprint = Long.MIN_VALUE;
    private int lastPlayerCount = -1;

    private boolean inEntityTickLoop;
    private long activeTickGameTime;

    // Telemetry counters
    private long totalSleeps;
    private long totalTimerWakes;
    private long totalInterruptWakes;
    private long totalSameTickWakes;

    // Reusable zero-alloc Brain memory visitors
    private final MinTtlVisitor minTtlVisitor = new MinTtlVisitor();
    private final AdvanceTtlVisitor advanceTtlVisitor = new AdvanceTtlVisitor();

    public static SpiProvider globalProvider() {
        return GLOBAL_PROVIDER;
    }

    public HashedEntityTimerWheel timerWheel() {
        return this.wheel;
    }

    public SectionEpochWaitQueue waitQueue() {
        return this.waitQueue;
    }

    public int dormantCount() {
        return this.wheel.size();
    }

    public boolean isInEntityTickLoop() {
        return this.inEntityTickLoop;
    }

    public long totalSleeps() {
        return this.totalSleeps;
    }

    public long totalTimerWakes() {
        return this.totalTimerWakes;
    }

    public long totalInterruptWakes() {
        return this.totalInterruptWakes;
    }

    public long totalSameTickWakes() {
        return this.totalSameTickWakes;
    }

    public boolean isDormant(final Entity entity) {
        return entity.goldleaf$dormant && this.wheel.containsEntityId(entity.getId());
    }

    /**
     * Exact geometric random variable {@code Geom(1/800)} sampling matching vanilla's per-tick
     * {@code random.nextInt(800) == 0} soft-despawn hazard rate ({@code TICKLESS-02}).
     *
     * @return strictly positive tick offset ({@code >= 1}) until the next despawn roll succeeds
     */
    public static int sampleGeometricDespawnTicks(final RandomSource random) {
        // Clamp away from 1.0 so log(1 - u) is strictly finite and negative.
        final double u = Math.min(random.nextDouble(), 1.0D - 1.0E-15D);
        final double sample = Math.floor(Math.log(1.0D - u) / LOG_ONE_MINUS_DESPAWN_P) + 1.0D;
        if (!Double.isFinite(sample) || sample < 1.0D) {
            return 1;
        }
        return (int) Math.min(sample, HashedEntityTimerWheel.MAX_DELAY_TICKS);
    }

    /**
     * Returns the strictly positive number of ticks until the next vanilla villager/bee/fox
     * {@code dayTime} schedule boundary ({@code 2000}, {@code 9000}, {@code 11000}, {@code 12000};
     * {@code TICKLESS-02}).
     */
    public static long ticksUntilNextScheduleBoundary(final long dayTime) {
        final long tod = Math.floorMod(dayTime, DAY_LENGTH_TICKS);
        for (final long boundary : SCHEDULE_BOUNDARIES) {
            if (tod < boundary) {
                return boundary - tod;
            }
        }
        return (DAY_LENGTH_TICKS - tod) + SCHEDULE_BOUNDARIES[0];
    }

    /**
     * Returns {@code true} when {@code dayTime} falls in the vanilla overworld daylight window
     * where exposed undead mobs may burn.
     */
    public static boolean isDaylightWindow(final long dayTime) {
        final long tod = Math.floorMod(dayTime, DAY_LENGTH_TICKS);
        return tod < SUNSET_END || tod >= SUNRISE_WRAP_START;
    }

    /**
     * Returns {@code true} for vanilla sun-sensitive undead classes ({@code TICKLESS-03}).
     */
    public static boolean isSunSensitiveMob(final Mob mob) {
        return mob instanceof Zombie || mob instanceof AbstractSkeleton || mob instanceof Phantom;
    }

    /**
     * Applies exact lossless vanilla state catch-up for {@code sleptTicks} skipped ticks before
     * resuming vanilla ticking ({@code TICKLESS-02}, {@code goldleaf-ADR-008}).
     */
    public void applyLosslessCatchUp(final Entity entity, final long sleptTicks) {
        if (sleptTicks <= 0L) {
            return;
        }
        final int delta = (int) Math.min(sleptTicks, Integer.MAX_VALUE);
        entity.tickCount += delta;
        if (entity instanceof LivingEntity living) {
            living.setNoActionTime(living.getNoActionTime() + delta);
            final Brain<?> brain = living.getBrain();
            if (brain != null && !brain.isBrainDead()) {
                this.advanceBrainMemoryTtls(brain, sleptTicks);
            }
        }
        if (entity instanceof Mob mob) {
            mob.ambientSoundTime += delta;
        }
        if (entity instanceof AgeableMob ageable) {
            final int age = ageable.getAge();
            if (age < 0) {
                ageable.setAge((int) Math.min(0L, (long) age + delta));
            } else if (age > 0) {
                ageable.setAge((int) Math.max(0L, (long) age - delta));
            }
        }
        if (entity instanceof Animal animal) {
            final int love = animal.getInLoveTime();
            if (love > 0) {
                animal.setInLoveTime((int) Math.max(0L, (long) love - delta));
            }
        }
        if (entity instanceof ItemEntity item) {
            if (item.age != -32768) {
                item.age = (int) Math.min(Integer.MAX_VALUE, (long) item.age + delta);
            }
            if (item.pickupDelay > 0 && item.pickupDelay != 32767) {
                item.pickupDelay = (int) Math.max(0L, (long) item.pickupDelay - delta);
            }
        } else if (entity instanceof ExperienceOrb orb) {
            orb.age = (int) Math.min(Integer.MAX_VALUE, (long) orb.age + delta);
        }
    }

    /**
     * Static entry point for unit tests and direct callers needing stateless catch-up.
     */
    public static void applyLosslessCatchUpStatic(final Entity entity, final long sleptTicks) {
        new TicklessEntityScheduler().applyLosslessCatchUp(entity, sleptTicks);
    }

    /**
     * Starts the region entity-tick phase: advances the timer wheel, checks daylight/weather/
     * {@code dayTime}-jump transitions, and checks player proximity/departure bands
     * ({@code TICKLESS-02}, {@code TICKLESS-03}).
     */
    public void beginEntityTick(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final long gameTime
    ) {
        this.beginEntityTick(
            worldData,
            gameTime,
            level.getOverworldClockTime(),
            level.isRaining(),
            level.isThundering(),
            worldData.getLocalPlayers()
        );
    }

    /**
     * Primitive-argument {@code beginEntityTick} core shared by production and zero-mock
     * benchmark paths ({@code TICKLESS-02}, {@code TICKLESS-03}).
     */
    public void beginEntityTick(
        final RegionizedWorldData worldData,
        final long gameTime,
        final long dayTime,
        final boolean isRaining,
        final boolean isThundering,
        final List<ServerPlayer> localPlayers
    ) {
        this.activeTickGameTime = gameTime;
        this.inEntityTickLoop = true;

        final boolean isDaylight = isDaylightWindow(dayTime);

        if (!this.wheel.isEmpty()) {
            // 1. Daylight / weather / non-monotonic dayTime jump interrupts
            if (this.envInitialized) {
                final long dtDelta = dayTime - this.lastDayTime;
                final boolean dayTimeJumped = dtDelta < 0L || dtDelta > 20L;
                final boolean sunriseOrWeatherCleared =
                    (!this.lastWasDaylight && isDaylight)
                        || (this.lastWasRaining && !isRaining)
                        || (this.lastWasThundering && !isThundering);
                if (dayTimeJumped) {
                    this.waitQueue.drainAllDayTimeScheduled(
                        slot -> this.wakeSlotInternal(slot, worldData, gameTime, false, false)
                    );
                    this.waitQueue.drainAllSunSensitive(
                        slot -> this.wakeSlotInternal(slot, worldData, gameTime, false, false)
                    );
                } else if (sunriseOrWeatherCleared) {
                    this.waitQueue.drainAllSunSensitive(
                        slot -> this.wakeSlotInternal(slot, worldData, gameTime, false, false)
                    );
                }
            }

            // 2. Player proximity entry & >128-block departure interrupts
            if (!this.wheel.isEmpty()) {
                this.checkPlayerProximityInterrupts(worldData, localPlayers, gameTime);
            }

            // 3. Advance Hashed Hierarchical Timer Wheel to current gameTime
            if (!this.wheel.isEmpty()) {
                this.wheel.advanceTo(
                    gameTime,
                    slot -> this.wakeSlotInternal(slot, worldData, gameTime, true, false)
                );
            }
        } else {
            this.wheel.syncClockIfEmpty(gameTime);
            this.updatePlayerFingerprintOnly(localPlayers);
        }

        this.envInitialized = true;
        this.lastDayTime = dayTime;
        this.lastWasDaylight = isDaylight;
        this.lastWasRaining = isRaining;
        this.lastWasThundering = isThundering;
    }

    /**
     * Drains mid-tick wakeups enqueued during {@code forEachTickingEntity} with 0-tick latency,
     * skipping any entity already ticked during {@code gameTime} ({@code TICKLESS-03}, {@code DSN-1}).
     */
    public void drainSameTickWakeups(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final long gameTime,
        final Consumer<Entity> tickAction
    ) {
        int drained = 0;
        while (!this.sameTickWakeQueue.isEmpty() && drained < MAX_SAME_TICK_DRAIN) {
            final Entity entity = this.sameTickWakeQueue.pollFirst();
            if (entity == null) {
                break;
            }
            this.sameTickWakeIds.remove(entity.getId());
            if (entity.isRemoved()) {
                continue;
            }
            if (entity.goldleaf$lastTickedGameTime == gameTime) {
                continue;
            }
            if (!worldData.hasEntity(entity)) {
                continue;
            }
            entity.goldleaf$lastTickedGameTime = gameTime;
            this.totalSameTickWakes++;
            drained++;
            tickAction.accept(entity);
        }
        if (!this.sameTickWakeQueue.isEmpty()) {
            // Defensive cap reached: clear queue (entities remain on entityTickList for next tick).
            this.sameTickWakeQueue.clear();
            this.sameTickWakeIds.clear();
        }
    }

    public void endEntityTick() {
        this.inEntityTickLoop = false;
    }

    /**
     * Evaluates lossless vanilla quiescence for {@code mob} and, once its quiet window is met,
     * dequeues it from {@code entityTickList} and registers it in {@link #wheel} and
     * {@link #waitQueue} ({@code TICKLESS-01}, {@code TICKLESS-02}).
     */
    public boolean trySleepMob(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob,
        final long gameTime,
        final int quietWindowTicks,
        final int maxSleepTicks,
        final boolean villagerSleepEnabled
    ) {
        if (mob.isRemoved() || !mob.isAlive() || this.isDormant(mob)) {
            mob.goldleaf$resetSleepQuietTicks();
            return false;
        }
        if (!isSleepEligibleClass(mob, villagerSleepEnabled)) {
            mob.goldleaf$resetSleepQuietTicks();
            return false;
        }
        if (!this.isQuiescentNow(level, worldData, mob)) {
            mob.goldleaf$resetSleepQuietTicks();
            return false;
        }

        final int quiet = mob.goldleaf$incrementSleepQuietTicks();
        if (quiet < quietWindowTicks) {
            return false;
        }

        final long maxDelay = this.computeCappedSleepDelay(level, worldData, mob, maxSleepTicks);
        if (maxDelay <= 0L) {
            mob.goldleaf$resetSleepQuietTicks();
            return false;
        }

        return this.putMobToSleep(level, worldData, mob, gameTime, gameTime + maxDelay);
    }

    /**
     * Directly transitions {@code mob} from active {@code entityTickList} into dormant state with
     * an explicit {@code deadlineTick} (used by {@link #trySleepMob} and deterministic tests).
     */
    public boolean putMobToSleep(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob,
        final long sleepStartTick,
        final long deadlineTick
    ) {
        if (mob.isRemoved() || this.isDormant(mob)) {
            return false;
        }
        // Only dequeue entities that are currently on entityTickList (TICKLESS-01).
        if (!worldData.goldleaf$removeFromEntityTickListDirect(mob)) {
            return false;
        }

        final int slot = this.wheel.schedule(mob, sleepStartTick, deadlineTick);
        this.ensureSlotMetaCapacity(slot + 1);

        final int cx = mob.chunkPosition().x();
        final int cz = mob.chunkPosition().z();
        final int sy = mob.getBlockY() >> 4;
        final boolean sunSensitive = isSunSensitiveMob(mob);
        final boolean dayTimeScheduled = mob instanceof Villager;

        this.waitQueue.register(slot, cx, sy, cz, sunSensitive, dayTimeScheduled);

        final boolean hostile = mob instanceof Enemy;
        final boolean hostileDespawnable = hostile && !mob.isPersistenceRequired();
        final double wakeRadiusSq = hostile ? HOSTILE_PLAYER_WAKE_RADIUS_SQ : PASSIVE_PLAYER_WAKE_RADIUS_SQ;
        final double mx = mob.getX();
        final double my = mob.getY();
        final double mz = mob.getZ();

        this.slotX[slot] = mx;
        this.slotY[slot] = my;
        this.slotZ[slot] = mz;
        this.slotWakeRadiusSq[slot] = wakeRadiusSq;
        this.slotHostileDespawnable[slot] = hostileDespawnable;
        this.slotWasWithin128[slot] = this.isAnyPlayerWithinSq(worldData, mx, my, mz, INSTANT_DESPAWN_RADIUS_SQ);
        this.linkMobSlot(slot);

        mob.goldleaf$dormant = true;
        mob.goldleaf$resetSleepQuietTicks();
        this.totalSleeps++;
        return true;
    }

    /**
     * Evaluates quiescence for a resting non-{@link Mob} entity ({@link ItemEntity},
     * {@link ExperienceOrb}, or stationary unmounted {@link AbstractBoat}/{@link AbstractMinecart})
     * and transitions it off {@code entityTickList} into dormant state when all lossless vanilla
     * preconditions hold ({@code TICKLESS-01..03}, {@code S-001}).
     */
    public boolean trySleepQuiescentEntity(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Entity entity,
        final long gameTime,
        final int quietWindowTicks,
        final int maxSleepTicks
    ) {
        if (entity == null || entity.isRemoved() || !entity.isAlive() || this.isDormant(entity)) {
            return false;
        }
        if (!this.passiveWokenVehicles.isEmpty()
            && (entity instanceof AbstractBoat || entity instanceof AbstractMinecart)
            && this.passiveWokenVehicles.contains(entity.getId())) {
            final double pdx = entity.getX() - entity.xo;
            final double pdy = entity.getY() - entity.yo;
            final double pdz = entity.getZ() - entity.zo;
            final boolean vehicleDisturbed = (pdx * pdx + pdy * pdy + pdz * pdz) > 1.0E-6D
                || !entity.onGround()
                || (entity instanceof AbstractBoat b && (b.getHurtTime() > 0 || b.getDamage() > 0.0F))
                || (entity instanceof AbstractMinecart c && (c.getHurtTime() > 0 || c.getDamage() > 0.0F))
                || (entity.isVehicle() && !hasOnlySleepEligibleVehiclePassengers(entity));
            if (vehicleDisturbed) {
                this.passiveWokenVehicles.remove(entity.getId());
                this.wakeStackedColumnNeighbors(worldData, entity.xo, entity.yo, entity.zo, gameTime, this.inEntityTickLoop);
            }
        }
        if (entity.isPassenger()
            || (entity.isVehicle() && (!isSleepEligibleVehicle(entity) || !hasOnlySleepEligibleVehiclePassengers(entity)))
            || entity.isInWater()
            || entity.isInLava()
            || entity.isOnFire()
            || entity.isInPowderSnow
            || entity.portalProcess != null
            || !entity.onGround()) {
            entity.goldleaf$resetNonMobQuietTicks();
            return false;
        }
        final net.minecraft.world.phys.Vec3 vel = entity.getDeltaMovement();
        final double dx = entity.getX() - entity.xo;
        final double dy = entity.getY() - entity.yo;
        final double dz = entity.getZ() - entity.zo;
        final double moveSq = dx * dx + dy * dy + dz * dz;
        if (entity instanceof ItemEntity) {
            // ItemEntity applies gravity before Paper's 3-of-4 move() skip, leaving vy in [-0.25, 0.05] at rest.
            if (vel.horizontalDistanceSqr() > 1.0E-5D || vel.y > 0.05D || vel.y < -0.25D || moveSq > 1.0E-6D) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
        } else if (entity instanceof ExperienceOrb orb) {
            if (orb.paper$hasFollowingPlayer()) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            // Orbs resting inside dense boat/minecart piles may receive tiny horizontal unstuck/bounce nudges
            // while remaining confined to their resting anchor for the full quiet window (wakes at 8b on player approach).
            if (Math.abs(dy) > 1.0E-3D
                || vel.y > 0.10D
                || vel.y < -0.25D
                || moveSq > 1.0E-2D
                || !entity.goldleaf$checkEquilibriumAnchor(entity.getX(), entity.getZ(), 0.25D)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
        } else if (isSleepEligibleVehicle(entity)) {
            // Equilibrium resting vehicle piles may retain residual downward gravity or reciprocal micro-push
            // velocities while making zero net vertical motion and staying within 0.5 blocks of their resting anchor
            // for the full quiet window (moving minecarts travel 8-16 blocks in 40 ticks; ridden/water boats excluded).
            if (Math.abs(dy) > 1.0E-3D
                || moveSq > 4.0E-2D
                || !entity.goldleaf$checkEquilibriumAnchor(entity.getX(), entity.getZ(), 0.25D)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
        } else if (vel.lengthSqr() > 1.0E-5D || moveSq > 1.0E-6D) {
            entity.goldleaf$resetNonMobQuietTicks();
            return false;
        }

        final long delay;
        final double wakeRadiusSq;
        final boolean stackedOnEntity;
        if (entity instanceof ItemEntity item) {
            final int despawnRate = item.paper$getDespawnRate();
            if (despawnRate <= 0) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            if (item.age != -32768 && item.age >= despawnRate - 1) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            final int quiet = entity.goldleaf$incrementNonMobQuietTicks();
            if (quiet < quietWindowTicks) {
                return false;
            }
            final int floorKind = verifySolidFloorKind(level, entity, false);
            if (floorKind == 0) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            stackedOnEntity = floorKind == 2;
            wakeRadiusSq = (item.pickupDelay == 32767) ? 0.0D : ITEM_PICKUP_WAKE_RADIUS_SQ;
            if (wakeRadiusSq > 0.0D
                && this.isAnyPlayerWithinSq(worldData, item.getX(), item.getY(), item.getZ(), wakeRadiusSq)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            long d = (item.age == -32768)
                ? HashedEntityTimerWheel.MAX_DELAY_TICKS
                : Math.max(1L, (long) despawnRate - (long) item.age);
            if (item.pickupDelay > 0 && item.pickupDelay != 32767) {
                d = Math.min(d, (long) item.pickupDelay);
            }
            delay = Math.max(1L, Math.min(d, HashedEntityTimerWheel.MAX_DELAY_TICKS));
        } else if (entity instanceof ExperienceOrb orb) {
            if (orb.age >= 5999) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            final int quiet = entity.goldleaf$incrementNonMobQuietTicks();
            if (quiet < quietWindowTicks) {
                return false;
            }
            final int floorKind = verifySolidFloorKind(level, entity, false);
            if (floorKind == 0) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            stackedOnEntity = floorKind == 2;
            wakeRadiusSq = ORB_FOLLOW_WAKE_RADIUS_SQ;
            if (this.isAnyPlayerWithinSq(worldData, orb.getX(), orb.getY(), orb.getZ(), wakeRadiusSq)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            delay = Math.max(1L, Math.min(6000L - (long) orb.age, HashedEntityTimerWheel.MAX_DELAY_TICKS));
        } else if (isSleepEligibleVehicle(entity)) {
            if (org.bukkit.event.vehicle.VehicleUpdateEvent.getHandlerList().getRegisteredListeners().length > 0) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            if (entity instanceof AbstractBoat boat && (boat.getHurtTime() > 0 || boat.getDamage() > 0.0F)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            if (entity instanceof AbstractMinecart cart && (cart.getHurtTime() > 0 || cart.getDamage() > 0.0F)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            final int quiet = entity.goldleaf$incrementNonMobQuietTicks();
            if (quiet < quietWindowTicks) {
                return false;
            }
            final int floorKind = verifySolidFloorKind(level, entity, entity instanceof AbstractMinecart);
            if (floorKind == 0) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            stackedOnEntity = floorKind == 2;
            wakeRadiusSq = VEHICLE_PROXIMITY_WAKE_RADIUS_SQ;
            if (this.isAnyPlayerWithinSq(worldData, entity.getX(), entity.getY(), entity.getZ(), wakeRadiusSq)) {
                entity.goldleaf$resetNonMobQuietTicks();
                return false;
            }
            entity.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
            delay = Math.max(1L, Math.min(maxSleepTicks, HashedEntityTimerWheel.MAX_DELAY_TICKS));
        } else {
            return false;
        }

        return this.putNonMobToSleepInternal(worldData, entity, gameTime, gameTime + delay, wakeRadiusSq, stackedOnEntity);
    }

    /**
     * Directly transitions a quiescent non-{@link Mob} entity into dormant state with an explicit
     * {@code deadlineTick} and {@code wakeRadiusSq} (shared by production and deterministic tests).
     */
    public boolean putNonMobToSleep(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long sleepStartTick,
        final long deadlineTick,
        final double wakeRadiusSq
    ) {
        return this.putNonMobToSleepInternal(worldData, entity, sleepStartTick, deadlineTick, wakeRadiusSq, false);
    }

    private boolean putNonMobToSleepInternal(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long sleepStartTick,
        final long deadlineTick,
        final double wakeRadiusSq,
        final boolean stackedOnEntity
    ) {
        if (entity.isRemoved() || this.isDormant(entity)) {
            return false;
        }
        if (!worldData.goldleaf$removeFromEntityTickListDirect(entity)) {
            return false;
        }

        final int slot = this.wheel.schedule(entity, sleepStartTick, deadlineTick);
        this.ensureSlotMetaCapacity(slot + 1);

        // Stationary non-mobs wake spatially via O(1) proximityCellBuckets on local block edits (<=2.5b),
        // avoiding 27-section waitqueue fan-out when distant leaves/grass mutate (ADR-049, S-001).
        final double ex = entity.getX();
        final double ey = entity.getY();
        final double ez = entity.getZ();
        this.slotX[slot] = ex;
        this.slotY[slot] = ey;
        this.slotZ[slot] = ez;
        this.slotWakeRadiusSq[slot] = wakeRadiusSq;
        this.slotHostileDespawnable[slot] = false;
        this.slotWasWithin128[slot] = false;
        this.slotStackedOnEntity[slot] = stackedOnEntity;
        if (stackedOnEntity) {
            this.dormantStackedCount++;
        }
        this.passiveWokenVehicles.remove(entity.getId());
        this.linkNonMobSlot(slot, Mth.floor(ex) >> 2, Mth.floor(ez) >> 2, entity instanceof ExperienceOrb);

        entity.goldleaf$dormant = true;
        entity.goldleaf$resetNonMobQuietTicks();
        if (entity.isVehicle()) {
            final List<Entity> passengers = entity.getPassengers();
            for (int i = 0, n = passengers.size(); i < n; i++) {
                final Entity p = passengers.get(i);
                if (p != null) {
                    p.goldleaf$dormant = true;
                    p.goldleaf$resetNonMobQuietTicks();
                }
            }
        }
        this.totalSleeps++;
        return true;
    }

    /**
     * Wakes dormant {@link ItemEntity} instances within the pickup box of a hopper at
     * {@code (blockX, blockY, blockZ)} with 0-tick latency.
     */
    public int onHopperAccess(
        final RegionizedWorldData worldData,
        final int blockX,
        final int blockY,
        final int blockZ,
        final long currentGameTime
    ) {
        if (this.proximityCellBuckets.isEmpty()) {
            return 0;
        }
        final int centerCellX = blockX >> 2;
        final int centerCellZ = blockZ >> 2;
        final double hx = blockX + 0.5D;
        final double hz = blockZ + 0.5D;
        int toWakeCount = 0;

        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                final IntArrayList bucket = this.proximityCellBuckets.get(packProximityCellKey(centerCellX + dx, centerCellZ + dz));
                if (bucket == null || bucket.isEmpty()) {
                    continue;
                }
                for (int i = 0, n = bucket.size(); i < n; i++) {
                    final int slot = bucket.getInt(i);
                    final Entity e = this.wheel.entityAt(slot);
                    if (!(e instanceof ItemEntity)) {
                        continue;
                    }
                    if (Math.abs(this.slotX[slot] - hx) <= 2.5D
                        && Math.abs(this.slotZ[slot] - hz) <= 2.5D
                        && this.slotY[slot] >= blockY - 1.0D
                        && this.slotY[slot] <= blockY + 3.0D) {
                        if (toWakeCount >= this.proximityScratch.length) {
                            this.proximityScratch = Arrays.copyOf(this.proximityScratch, this.proximityScratch.length << 1);
                        }
                        this.proximityScratch[toWakeCount++] = slot;
                    }
                }
            }
        }
        int woken = 0;
        for (int i = 0; i < toWakeCount; i++) {
            if (this.wakeSlotInternal(this.proximityScratch[i], worldData, currentGameTime, false, this.inEntityTickLoop)) {
                woken++;
            }
        }
        return woken;
    }

    private static boolean isSleepEligibleVehicle(final Entity entity) {
        if (entity instanceof AbstractBoat) {
            return true;
        }
        if (entity instanceof AbstractMinecart) {
            return !(entity instanceof MinecartHopper)
                && !(entity instanceof MinecartFurnace)
                && !(entity instanceof MinecartCommandBlock)
                && !(entity instanceof MinecartSpawner);
        }
        return false;
    }

    private static boolean hasOnlySleepEligibleVehiclePassengers(final Entity vehicle) {
        final List<Entity> passengers = vehicle.getPassengers();
        if (passengers.isEmpty()) {
            return true;
        }
        for (int i = 0, n = passengers.size(); i < n; i++) {
            final Entity p = passengers.get(i);
            if (p == null
                || !isSleepEligibleVehicle(p)
                || p.isVehicle()
                || p.isRemoved()
                || !p.isAlive()
                || p.isInWater()
                || p.isInLava()
                || p.isOnFire()
                || p.isInPowderSnow
                || p.portalProcess != null) {
                return false;
            }
            if (p instanceof AbstractBoat b && (b.getHurtTime() > 0 || b.getDamage() > 0.0F)) {
                return false;
            }
            if (p instanceof AbstractMinecart c && (c.getHurtTime() > 0 || c.getDamage() > 0.0F)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSpecialNonSleepFloor(final BlockState state) {
        return state.is(Blocks.SLIME_BLOCK)
            || state.is(Blocks.HONEY_BLOCK)
            || state.is(Blocks.SOUL_SAND)
            || state.is(Blocks.MAGMA_BLOCK)
            || state.is(Blocks.ICE)
            || state.is(Blocks.PACKED_ICE)
            || state.is(Blocks.BLUE_ICE)
            || state.is(Blocks.BUBBLE_COLUMN)
            || state.is(Blocks.HOPPER);
    }

    private static int verifySolidFloorKind(
        final ServerLevel level,
        final Entity entity,
        final boolean allowRail
    ) {
        final BlockPos.MutableBlockPos probe = CONFINEMENT_PROBE.get();
        final int bx = Mth.floor(entity.getX());
        final int by = Mth.floor(entity.getY() - 0.05D);
        final int bz = Mth.floor(entity.getZ());
        probe.set(bx, by, bz);
        final BlockState floor = level.getBlockStateIfLoaded(probe);
        if (floor == null) {
            return 0;
        }
        if (allowRail && floor.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock railBlock) {
            return isSafeFlatUnpoweredRail(floor, railBlock) ? 1 : 0;
        }
        if (isSpecialNonSleepFloor(floor)) {
            return 0;
        }
        if (!floor.isCollisionShapeFullBlock(level, probe)) {
            // Entities resting atop dry passable vegetation (SHORT_GRASS/FLOWERS) or hard-colliding
            // boats/compound vehicles (height 0.5625..1.125) have onGround()=true over solid floor 1..2
            // blocks below; onBlockMutated wakes all non-mobs within [by-1.5, by+2.5] (S-001).
            if (!floor.getFluidState().isEmpty()
                || !floor.getCollisionShape(level, probe).isEmpty()
                || !entity.onGround()
                || !(entity instanceof ItemEntity || entity instanceof ExperienceOrb || isSleepEligibleVehicle(entity))) {
                return 0;
            }
            probe.set(bx, by - 1, bz);
            final BlockState lowerFloor = level.getBlockStateIfLoaded(probe);
            if (lowerFloor == null || isSpecialNonSleepFloor(lowerFloor)) {
                return 0;
            }
            boolean lowerOk = (allowRail && lowerFloor.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock railBlock)
                ? isSafeFlatUnpoweredRail(lowerFloor, railBlock)
                : lowerFloor.isCollisionShapeFullBlock(level, probe);
            if (!lowerOk) {
                if (!lowerFloor.getFluidState().isEmpty() || !lowerFloor.getCollisionShape(level, probe).isEmpty()) {
                    return 0;
                }
                probe.set(bx, by - 2, bz);
                final BlockState lower2 = level.getBlockStateIfLoaded(probe);
                if (lower2 == null || isSpecialNonSleepFloor(lower2)) {
                    return 0;
                }
                lowerOk = (allowRail && lower2.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock railBlock2)
                    ? isSafeFlatUnpoweredRail(lower2, railBlock2)
                    : lower2.isCollisionShapeFullBlock(level, probe);
                if (!lowerOk) {
                    return 0;
                }
            }
            probe.set(bx, by + 1, bz);
            final BlockState above = level.getBlockStateIfLoaded(probe);
            return (above != null && above.getFluidState().isEmpty()) ? 2 : 0;
        }
        probe.set(bx, by + 1, bz);
        final BlockState atEntity = level.getBlockStateIfLoaded(probe);
        if (atEntity == null) {
            return 0;
        }
        if (allowRail && atEntity.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock railBlock) {
            return isSafeFlatUnpoweredRail(atEntity, railBlock) ? 1 : 0;
        }
        return atEntity.getFluidState().isEmpty() ? 1 : 0;
    }

    private static boolean isSafeFlatUnpoweredRail(
        final BlockState state,
        final net.minecraft.world.level.block.BaseRailBlock railBlock
    ) {
        if ((state.is(Blocks.POWERED_RAIL) || state.is(Blocks.ACTIVATOR_RAIL))
            && state.hasProperty(net.minecraft.world.level.block.PoweredRailBlock.POWERED)
            && state.getValue(net.minecraft.world.level.block.PoweredRailBlock.POWERED)) {
            return false;
        }
        final net.minecraft.world.level.block.state.properties.RailShape shape =
            state.getValue(railBlock.getShapeProperty());
        if (shape != null && shape.isSlope()) {
            return false;
        }
        return state.getFluidState().isEmpty();
    }

    /**
     * Immediately wakes {@code entity} if dormant, applying lossless catch-up, re-adding it to
     * {@code entityTickList}, and enqueueing onto {@code sameTickWakeQueue} if mid-entity-tick
     * ({@code TICKLESS-03}).
     */
    public boolean wakeEntity(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long currentGameTime
    ) {
        if (entity instanceof Mob mob) {
            mob.goldleaf$resetSleepQuietTicks();
        }
        boolean wokeRoot = false;
        if (entity.isPassenger()) {
            final Entity root = entity.getRootVehicle();
            if (root != null && root != entity) {
                wokeRoot = this.wakeEntity(worldData, root, currentGameTime);
            }
        }
        final int slot = this.wheel.slotOf(entity.getId());
        if (slot < 0) {
            return wokeRoot;
        }
        return this.wakeSlotInternal(slot, worldData, currentGameTime, false, this.inEntityTickLoop) || wokeRoot;
    }

    /**
     * Block-granular mutation interrupt: wakes all dormant mobs watching section
     * {@code (blockX >> 4, blockY >> 4, blockZ >> 4)} (and sun-sensitive mobs on light edits),
     * plus dormant non-mobs within physical interaction range ({@code <= 2.5} blocks) of
     * {@code (blockX, blockY, blockZ)} ({@code TICKLESS-03}, {@code S-001}).
     */
    public int onBlockMutated(
        final RegionizedWorldData worldData,
        final int blockX,
        final int blockY,
        final int blockZ,
        final boolean lightPropertiesChanged,
        final long currentGameTime
    ) {
        if (this.wheel.isEmpty()) {
            return 0;
        }
        final int chunkX = blockX >> 4;
        final int sectionY = blockY >> 4;
        final int chunkZ = blockZ >> 4;
        final boolean enqueueSameTick = this.inEntityTickLoop;
        int woken = this.waitQueue.drainSection(
            chunkX,
            sectionY,
            chunkZ,
            slot -> this.wakeSlotInternal(slot, worldData, currentGameTime, false, enqueueSameTick)
        );
        if (lightPropertiesChanged && this.waitQueue.sunSensitiveCount() > 0) {
            woken += this.waitQueue.drainSunColumn(
                chunkX,
                chunkZ,
                slot -> this.wakeSlotInternal(slot, worldData, currentGameTime, false, enqueueSameTick)
            );
        }
        if (!this.proximityCellBuckets.isEmpty()) {
            final double centerX = blockX + 0.5D;
            final double centerZ = blockZ + 0.5D;
            final double minY = blockY - 1.5D;
            final double maxY = blockY + 2.5D;
            final int cellX = blockX >> 2;
            final int cellZ = blockZ >> 2;
            int wakeCount = 0;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final IntArrayList bucket = this.proximityCellBuckets.get(packProximityCellKey(cellX + dx, cellZ + dz));
                    if (bucket == null || bucket.isEmpty()) {
                        continue;
                    }
                    for (int i = 0, n = bucket.size(); i < n; i++) {
                        final int s = bucket.getInt(i);
                        final double sy = this.slotY[s];
                        if (sy >= minY && sy <= maxY
                            && Math.abs(this.slotX[s] - centerX) <= 2.5D
                            && Math.abs(this.slotZ[s] - centerZ) <= 2.5D) {
                            if (wakeCount >= this.proximityScratch.length) {
                                this.proximityScratch = Arrays.copyOf(this.proximityScratch, this.proximityScratch.length << 1);
                            }
                            this.proximityScratch[wakeCount++] = s;
                        }
                    }
                }
            }
            for (int i = 0; i < wakeCount; i++) {
                if (this.wakeSlotInternal(this.proximityScratch[i], worldData, currentGameTime, false, enqueueSameTick)) {
                    woken++;
                }
            }
        }
        return woken;
    }

    /**
     * Wakes all dormant entities watching section {@code (chunkX, sectionY, chunkZ)}, and when
     * {@code lightPropertiesChanged} is {@code true}, also wakes all sun-sensitive dormant mobs
     * in chunk column {@code (chunkX, chunkZ)} ({@code TICKLESS-03}).
     */
    public int onSectionMutated(
        final RegionizedWorldData worldData,
        final int chunkX,
        final int sectionY,
        final int chunkZ,
        final boolean lightPropertiesChanged,
        final long currentGameTime
    ) {
        if (this.wheel.isEmpty()) {
            return 0;
        }
        final boolean enqueueSameTick = this.inEntityTickLoop;
        int woken = this.waitQueue.drainSection(
            chunkX,
            sectionY,
            chunkZ,
            slot -> this.wakeSlotInternal(slot, worldData, currentGameTime, false, enqueueSameTick)
        );
        if (lightPropertiesChanged && this.waitQueue.sunSensitiveCount() > 0) {
            woken += this.waitQueue.drainSunColumn(
                chunkX,
                chunkZ,
                slot -> this.wakeSlotInternal(slot, worldData, currentGameTime, false, enqueueSameTick)
            );
        }
        if (!this.proximityCellBuckets.isEmpty()) {
            final int baseCellX = chunkX << 2;
            final int baseCellZ = chunkZ << 2;
            int wakeCount = 0;
            for (int dz = 0; dz < 4; dz++) {
                for (int dx = 0; dx < 4; dx++) {
                    final IntArrayList bucket = this.proximityCellBuckets.get(packProximityCellKey(baseCellX + dx, baseCellZ + dz));
                    if (bucket == null || bucket.isEmpty()) {
                        continue;
                    }
                    for (int i = 0, n = bucket.size(); i < n; i++) {
                        final int s = bucket.getInt(i);
                        final int by = Mth.floor(this.slotY[s]);
                        if ((by >> 4) == sectionY || ((by - 1) >> 4) == sectionY) {
                            if (wakeCount >= this.proximityScratch.length) {
                                this.proximityScratch = Arrays.copyOf(this.proximityScratch, this.proximityScratch.length << 1);
                            }
                            this.proximityScratch[wakeCount++] = s;
                        }
                    }
                }
            }
            for (int i = 0; i < wakeCount; i++) {
                if (this.wakeSlotInternal(this.proximityScratch[i], worldData, currentGameTime, false, enqueueSameTick)) {
                    woken++;
                }
            }
        }
        return woken;
    }

    /**
     * Deterministically unlinks {@code entity} on chunk demotion ({@code 31 -> 32}), unload, or
     * removal, clearing its {@code lastTickedGameTime} stamp ({@code DSN-1}, {@code S-002}).
     */
    public void onEntityRemoved(final Entity entity) {
        entity.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
        entity.goldleaf$dormant = false;
        entity.goldleaf$resetNonMobQuietTicks();
        if (entity instanceof Mob mob) {
            mob.goldleaf$resetSleepQuietTicks();
        }
        final int eid = entity.getId();
        this.passiveWokenVehicles.remove(eid);
        final int slot = this.wheel.slotOf(eid);
        if (slot >= 0) {
            this.unlinkSlotSpatial(slot);
            this.waitQueue.unlink(slot);
            this.wheel.unlinkSlot(slot);
        }
        if (this.sameTickWakeIds.remove(eid)) {
            this.sameTickWakeQueue.remove(entity);
        }
    }

    /**
     * Unlinks a removed entity and, when a supporting vehicle is removed while stacked dormant
     * entities exist, immediately wakes any dormant entities resting in its column ({@code S-001}, {@code S-002}).
     */
    public void onEntityRemoved(
        final RegionizedWorldData worldData,
        final Entity entity,
        final long currentGameTime
    ) {
        this.onEntityRemoved(entity);
        if (this.dormantStackedCount > 0 && (entity instanceof AbstractBoat || entity instanceof AbstractMinecart)) {
            this.wakeStackedColumnNeighbors(worldData, entity.getX(), entity.getY(), entity.getZ(), currentGameTime, this.inEntityTickLoop);
        }
    }

    /**
     * Wakes all dormant entities from {@code from} onto {@code into.entityTickList} with lossless
     * catch-up and resets their {@code lastTickedGameTime} before clearing {@code from}'s
     * scheduler ({@code DSN-1}, {@code DSN-2}, {@code S-002}).
     */
    public void migrateAllToActiveOnMerge(final RegionizedWorldData into) {
        if (this.wheel.isEmpty()) {
            this.reset();
            return;
        }
        final long lastTick = this.wheel.currentTick();
        this.wheel.collectAllActiveSlots(slot -> {
            final long sleepStart = this.wheel.sleepStartTickAt(slot);
            this.unlinkSlotSpatial(slot);
            final Entity entity = this.wheel.unlinkSlot(slot);
            this.waitQueue.unlink(slot);
            if (entity != null) {
                entity.goldleaf$dormant = false;
                clearPassengerDormantFlags(entity);
                if (!entity.isRemoved()) {
                    final long sleptTicks = Math.max(0L, lastTick - sleepStart);
                    this.applyLosslessCatchUp(entity, sleptTicks);
                    entity.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
                    entity.goldleaf$resetNonMobQuietTicks();
                    if (entity instanceof Mob mob) {
                        mob.goldleaf$resetSleepQuietTicks();
                    }
                    into.goldleaf$addToEntityTickListDirect(entity);
                }
            }
        });
        this.reset();
    }

    /**
     * Wakes each dormant entity in {@code from} onto its destination region's
     * {@code entityTickList} with lossless catch-up and resets its {@code lastTickedGameTime}
     * before clearing {@code from}'s scheduler ({@code DSN-1}, {@code DSN-2}, {@code S-002}).
     */
    public void migrateAllToActiveOnSplit(
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
    ) {
        if (this.wheel.isEmpty()) {
            this.reset();
            return;
        }
        final long lastTick = this.wheel.currentTick();
        this.wheel.collectAllActiveSlots(slot -> {
            final long sleepStart = this.wheel.sleepStartTickAt(slot);
            this.unlinkSlotSpatial(slot);
            final Entity entity = this.wheel.unlinkSlot(slot);
            this.waitQueue.unlink(slot);
            if (entity != null) {
                entity.goldleaf$dormant = false;
                clearPassengerDormantFlags(entity);
                if (!entity.isRemoved()) {
                    final long sleptTicks = Math.max(0L, lastTick - sleepStart);
                    this.applyLosslessCatchUp(entity, sleptTicks);
                    entity.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
                    entity.goldleaf$resetNonMobQuietTicks();
                    if (entity instanceof Mob mob) {
                        mob.goldleaf$resetSleepQuietTicks();
                    }
                    final ChunkPos pos = entity.chunkPosition();
                    final long regionKey = CoordinateUtils.getChunkKey(
                        pos.x() >> chunkToRegionShift,
                        pos.z() >> chunkToRegionShift
                    );
                    final RegionizedWorldData into = regionToData.get(regionKey);
                    if (into != null) {
                        into.goldleaf$addToEntityTickListDirect(entity);
                    }
                }
            }
        });
        this.reset();
    }

    /**
     * Releases all entity references and resets all scheduler state ({@code S-002}).
     */
    public void reset() {
        if (!this.wheel.isEmpty()) {
            this.wheel.collectAllActiveSlots(slot -> {
                final Entity entity = this.wheel.entityAt(slot);
                if (entity != null) {
                    entity.goldleaf$dormant = false;
                    clearPassengerDormantFlags(entity);
                }
            });
        }
        this.wheel.clear();
        this.waitQueue.clear();
        this.dormantMobSlots.clear();
        this.proximityCellBuckets.clear();
        this.wakeableProximityBuckets.clear();
        this.dormantOrbCount = 0;
        this.dormantStackedCount = 0;
        this.passiveWokenVehicles.clear();
        Arrays.fill(this.slotIsMob, false);
        Arrays.fill(this.slotIsOrb, false);
        Arrays.fill(this.slotStackedOnEntity, false);
        Arrays.fill(this.slotToMobListIdx, -1);
        Arrays.fill(this.slotProximityCellKey, ABSENT_CELL_KEY);
        Arrays.fill(this.slotProximityBucketIdx, -1);
        Arrays.fill(this.slotWakeableBucketIdx, -1);
        this.sameTickWakeQueue.clear();
        this.sameTickWakeIds.clear();
        this.envInitialized = false;
        this.lastDayTime = 0L;
        this.lastWasDaylight = false;
        this.lastWasRaining = false;
        this.lastWasThundering = false;
        this.lastPlayerFingerprint = Long.MIN_VALUE;
        this.lastPlayerCount = -1;
        this.inEntityTickLoop = false;
        this.activeTickGameTime = 0L;
    }

    private boolean wakeSlotInternal(
        final int slot,
        final RegionizedWorldData worldData,
        final long currentGameTime,
        final boolean fromTimer,
        final boolean enqueueSameTick
    ) {
        return this.wakeSlotInternal(slot, worldData, currentGameTime, fromTimer, enqueueSameTick, !fromTimer);
    }

    private boolean wakeSlotInternal(
        final int slot,
        final RegionizedWorldData worldData,
        final long currentGameTime,
        final boolean fromTimer,
        final boolean enqueueSameTick,
        final boolean wakeStacked
    ) {
        final long sleepStart = this.wheel.sleepStartTickAt(slot);
        final Entity entity = this.wheel.unlinkSlot(slot);
        this.unlinkSlotSpatial(slot);
        this.waitQueue.unlink(slot);
        if (entity == null) {
            return false;
        }
        entity.goldleaf$dormant = false;
        clearPassengerDormantFlags(entity);
        if (entity.isRemoved()) {
            return false;
        }
        // Entity ticked at sleepStart and is about to tick at currentGameTime,
        // so skipped ticks = max(0, currentGameTime - sleepStart - 1).
        final long sleptTicks = Math.max(0L, currentGameTime - sleepStart - 1L);
        this.applyLosslessCatchUp(entity, sleptTicks);
        entity.goldleaf$resetNonMobQuietTicks();
        if (entity instanceof Mob mob) {
            mob.goldleaf$resetSleepQuietTicks();
        }
        final var curRegion = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
        if (curRegion != null) {
            entity.activatedTick = Math.max(entity.activatedTick, curRegion.getData().getCurrentTick());
        }
        worldData.goldleaf$addToEntityTickListDirect(entity);
        if (worldData.paper$extensions != null) {
            final dev.leafcraft.goldleaf.network.DormantTrackerPark park =
                dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.DORMANT_TRACKER_PARK.get(worldData);
            if (park != null) {
                park.unparkEntity(worldData, entity, true);
                if (entity.isVehicle()) {
                    final List<Entity> passengers = entity.getPassengers();
                    for (int i = 0, n = passengers.size(); i < n; i++) {
                        final Entity p = passengers.get(i);
                        if (p != null) {
                            park.unparkEntity(worldData, p, true);
                        }
                    }
                }
            }
        }
        if (fromTimer) {
            this.totalTimerWakes++;
        } else {
            this.totalInterruptWakes++;
        }
        if (enqueueSameTick && entity.goldleaf$lastTickedGameTime != currentGameTime) {
            if (this.sameTickWakeIds.add(entity.getId())) {
                this.sameTickWakeQueue.addLast(entity);
            }
        }
        // If a hard-colliding supporting vehicle wakes via interrupt, wake any dormant entities resting on top (S-001).
        // Passive player-proximity wakes defer stacked wake until actual movement/damage/boarding/removal.
        if (entity instanceof AbstractBoat || entity instanceof AbstractMinecart) {
            if (wakeStacked) {
                this.passiveWokenVehicles.remove(entity.getId());
                if (this.dormantStackedCount > 0) {
                    this.wakeStackedColumnNeighbors(worldData, entity.getX(), entity.getY(), entity.getZ(), currentGameTime, enqueueSameTick);
                }
            } else if (!fromTimer && this.dormantStackedCount > 0) {
                this.passiveWokenVehicles.add(entity.getId());
            }
        }
        return true;
    }

    private static void clearPassengerDormantFlags(final Entity entity) {
        if (entity.isVehicle()) {
            final List<Entity> passengers = entity.getPassengers();
            for (int i = 0, n = passengers.size(); i < n; i++) {
                final Entity p = passengers.get(i);
                if (p != null) {
                    p.goldleaf$dormant = false;
                    p.goldleaf$resetNonMobQuietTicks();
                }
            }
        }
    }

    private void wakeStackedColumnNeighbors(
        final RegionizedWorldData worldData,
        final double vx,
        final double vy,
        final double vz,
        final long currentGameTime,
        final boolean enqueueSameTick
    ) {
        if (this.proximityCellBuckets.isEmpty()) {
            return;
        }
        final int cx = Mth.floor(vx) >> 2;
        final int cz = Mth.floor(vz) >> 2;
        int[] wakeSlots = null;
        int wakeCount = 0;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                final IntArrayList bucket = this.proximityCellBuckets.get(packProximityCellKey(cx + dx, cz + dz));
                if (bucket == null || bucket.isEmpty()) {
                    continue;
                }
                for (int i = 0, n = bucket.size(); i < n; i++) {
                    final int s = bucket.getInt(i);
                    if (this.slotStackedOnEntity[s]
                        && Math.abs(this.slotX[s] - vx) <= 1.6D
                        && Math.abs(this.slotZ[s] - vz) <= 1.6D
                        && this.slotY[s] >= vy + 0.20D
                        && this.slotY[s] <= vy + 2.0D) {
                        if (wakeSlots == null) {
                            wakeSlots = new int[8];
                        } else if (wakeCount >= wakeSlots.length) {
                            wakeSlots = Arrays.copyOf(wakeSlots, wakeSlots.length << 1);
                        }
                        wakeSlots[wakeCount++] = s;
                    }
                }
            }
        }
        for (int i = 0; i < wakeCount; i++) {
            this.wakeSlotInternal(wakeSlots[i], worldData, currentGameTime, false, enqueueSameTick);
        }
    }

    private void checkPlayerProximityInterrupts(
        final RegionizedWorldData worldData,
        final List<ServerPlayer> players,
        final long gameTime
    ) {
        final int count = players.size();
        final long fingerprint = computePlayerFingerprint(players);
        if (count == this.lastPlayerCount && fingerprint == this.lastPlayerFingerprint) {
            return;
        }
        this.lastPlayerCount = count;
        this.lastPlayerFingerprint = fingerprint;

        int toWakeCount = 0;

        // 1. Dormant Mob lane (compact list, 0 iterations when only non-Mob entities sleep)
        for (int i = 0, n = this.dormantMobSlots.size(); i < n; i++) {
            final int slot = this.dormantMobSlots.getInt(i);
            final Entity entity = this.wheel.entityAt(slot);
            if (entity == null) {
                continue;
            }
            final double mx = this.slotX[slot];
            final double my = this.slotY[slot];
            final double mz = this.slotZ[slot];
            final double minDistSq = minLocalPlayerDistSq(players, mx, my, mz);
            final boolean nowWithin128 = minDistSq <= INSTANT_DESPAWN_RADIUS_SQ;
            final boolean shouldWake =
                minDistSq <= this.slotWakeRadiusSq[slot]
                    || (this.slotHostileDespawnable[slot] && this.slotWasWithin128[slot] && !nowWithin128);
            this.slotWasWithin128[slot] = nowWithin128;
            if (shouldWake) {
                if (toWakeCount >= this.proximityScratch.length) {
                    this.proximityScratch = Arrays.copyOf(this.proximityScratch, this.proximityScratch.length << 1);
                }
                this.proximityScratch[toWakeCount++] = slot;
            }
        }

        // 2. Dormant non-Mob O(P) spatial-cell lane (probes only wakeRadiusSq > 0 buckets, skipping unpickable shulkers in O(1))
        if (!this.wakeableProximityBuckets.isEmpty() && count > 0) {
            final int cellRadius = this.dormantOrbCount > 0 ? 2 : 1;
            for (int pi = 0; pi < count; pi++) {
                final ServerPlayer p = players.get(pi);
                if (p.isSpectator() || p.isRemoved()) {
                    continue;
                }
                final double px = p.getX();
                final double py = p.getY();
                final double pz = p.getZ();
                final int pcx = Mth.floor(px) >> 2;
                final int pcz = Mth.floor(pz) >> 2;
                for (int dz = -cellRadius; dz <= cellRadius; dz++) {
                    for (int dx = -cellRadius; dx <= cellRadius; dx++) {
                        final IntArrayList bucket = this.wakeableProximityBuckets.get(packProximityCellKey(pcx + dx, pcz + dz));
                        if (bucket == null || bucket.isEmpty()) {
                            continue;
                        }
                        for (int bi = 0, bn = bucket.size(); bi < bn; bi++) {
                            final int slot = bucket.getInt(bi);
                            final double wakeSq = this.slotWakeRadiusSq[slot];
                            if (wakeSq <= 0.0D) {
                                continue;
                            }
                            final double ddx = this.slotX[slot] - px;
                            final double ddy = this.slotY[slot] - py;
                            final double ddz = this.slotZ[slot] - pz;
                            if (ddx * ddx + ddy * ddy + ddz * ddz <= wakeSq) {
                                if (toWakeCount >= this.proximityScratch.length) {
                                    this.proximityScratch = Arrays.copyOf(this.proximityScratch, this.proximityScratch.length << 1);
                                }
                                this.proximityScratch[toWakeCount++] = slot;
                            }
                        }
                    }
                }
            }
        }

        for (int i = 0; i < toWakeCount; i++) {
            this.wakeSlotInternal(this.proximityScratch[i], worldData, gameTime, false, false, false);
        }
    }

    private static long packProximityCellKey(final int cellX, final int cellZ) {
        final long key = (((long) cellX) << 32) | (cellZ & 0xFFFFFFFFL);
        return key == ABSENT_CELL_KEY ? (key ^ 1L) : key;
    }

    private void linkMobSlot(final int slot) {
        this.slotIsMob[slot] = true;
        this.slotIsOrb[slot] = false;
        this.slotProximityCellKey[slot] = ABSENT_CELL_KEY;
        this.slotToMobListIdx[slot] = this.dormantMobSlots.size();
        this.dormantMobSlots.add(slot);
    }

    private void linkNonMobSlot(final int slot, final int cellX, final int cellZ, final boolean isOrb) {
        this.slotIsMob[slot] = false;
        this.slotIsOrb[slot] = isOrb;
        this.slotToMobListIdx[slot] = -1;
        if (isOrb) {
            this.dormantOrbCount++;
        }
        final long key = packProximityCellKey(cellX, cellZ);
        this.slotProximityCellKey[slot] = key;
        IntArrayList bucket = this.proximityCellBuckets.get(key);
        if (bucket == null) {
            bucket = new IntArrayList(4);
            this.proximityCellBuckets.put(key, bucket);
        }
        this.slotProximityBucketIdx[slot] = bucket.size();
        bucket.add(slot);
        if (this.slotWakeRadiusSq[slot] > 0.0D) {
            IntArrayList wakeBucket = this.wakeableProximityBuckets.get(key);
            if (wakeBucket == null) {
                wakeBucket = new IntArrayList(4);
                this.wakeableProximityBuckets.put(key, wakeBucket);
            }
            this.slotWakeableBucketIdx[slot] = wakeBucket.size();
            wakeBucket.add(slot);
        } else {
            this.slotWakeableBucketIdx[slot] = -1;
        }
    }

    private void unlinkSlotSpatial(final int slot) {
        if (slot < 0 || slot >= this.slotIsMob.length) {
            return;
        }
        if (this.slotIsMob[slot]) {
            final int idx = this.slotToMobListIdx[slot];
            if (idx >= 0 && idx < this.dormantMobSlots.size()) {
                final int lastIdx = this.dormantMobSlots.size() - 1;
                final int movedSlot = this.dormantMobSlots.getInt(lastIdx);
                if (idx != lastIdx) {
                    this.dormantMobSlots.set(idx, movedSlot);
                    this.slotToMobListIdx[movedSlot] = idx;
                }
                this.dormantMobSlots.removeInt(lastIdx);
            }
            this.slotIsMob[slot] = false;
            this.slotToMobListIdx[slot] = -1;
            return;
        }
        final long key = this.slotProximityCellKey[slot];
        if (key != ABSENT_CELL_KEY) {
            final IntArrayList bucket = this.proximityCellBuckets.get(key);
            final int idx = this.slotProximityBucketIdx[slot];
            if (bucket != null && idx >= 0 && idx < bucket.size() && bucket.getInt(idx) == slot) {
                final int last = bucket.size() - 1;
                if (idx != last) {
                    final int movedSlot = bucket.getInt(last);
                    bucket.set(idx, movedSlot);
                    this.slotProximityBucketIdx[movedSlot] = idx;
                }
                bucket.removeInt(last);
                if (bucket.isEmpty()) {
                    this.proximityCellBuckets.remove(key);
                }
            }
            final int wakeIdx = this.slotWakeableBucketIdx[slot];
            if (wakeIdx >= 0) {
                final IntArrayList wakeBucket = this.wakeableProximityBuckets.get(key);
                if (wakeBucket != null && wakeIdx < wakeBucket.size() && wakeBucket.getInt(wakeIdx) == slot) {
                    final int last = wakeBucket.size() - 1;
                    if (wakeIdx != last) {
                        final int movedSlot = wakeBucket.getInt(last);
                        wakeBucket.set(wakeIdx, movedSlot);
                        this.slotWakeableBucketIdx[movedSlot] = wakeIdx;
                    }
                    wakeBucket.removeInt(last);
                    if (wakeBucket.isEmpty()) {
                        this.wakeableProximityBuckets.remove(key);
                    }
                }
                this.slotWakeableBucketIdx[slot] = -1;
            }
            this.slotProximityCellKey[slot] = ABSENT_CELL_KEY;
            this.slotProximityBucketIdx[slot] = -1;
        }
        if (this.slotStackedOnEntity[slot]) {
            this.slotStackedOnEntity[slot] = false;
            if (this.dormantStackedCount > 0) {
                this.dormantStackedCount--;
            }
        }
        if (this.slotIsOrb[slot]) {
            this.slotIsOrb[slot] = false;
            if (this.dormantOrbCount > 0) {
                this.dormantOrbCount--;
            }
        }
    }

    private void updatePlayerFingerprintOnly(final List<ServerPlayer> players) {
        this.lastPlayerCount = players.size();
        this.lastPlayerFingerprint = computePlayerFingerprint(players);
    }

    private static long computePlayerFingerprint(final List<ServerPlayer> players) {
        long h = 0x9E3779B97F4A7C15L ^ players.size();
        for (int i = 0, n = players.size(); i < n; i++) {
            final ServerPlayer p = players.get(i);
            if (p.isSpectator()) {
                continue;
            }
            final long bx = (long) (p.getBlockX() >> 1);
            final long by = (long) (p.getBlockY() >> 2);
            final long bz = (long) (p.getBlockZ() >> 1);
            h = Long.rotateLeft(h ^ (bx * 0xBF58476D1CE4E5B9L) ^ (bz * 0x94D049BB133111EBL) ^ by, 13);
        }
        return h;
    }

    private static double minLocalPlayerDistSq(
        final List<ServerPlayer> players,
        final double x,
        final double y,
        final double z
    ) {
        double best = Double.POSITIVE_INFINITY;
        for (int i = 0, n = players.size(); i < n; i++) {
            final ServerPlayer p = players.get(i);
            if (p.isSpectator() || p.isRemoved()) {
                continue;
            }
            final double dx = p.getX() - x;
            final double dy = p.getY() - y;
            final double dz = p.getZ() - z;
            final double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < best) {
                best = d2;
            }
        }
        return best;
    }

    private boolean isAnyPlayerWithinSq(
        final RegionizedWorldData worldData,
        final double x,
        final double y,
        final double z,
        final double radiusSq
    ) {
        return minLocalPlayerDistSq(worldData.getLocalPlayers(), x, y, z) <= radiusSq;
    }

    /**
     * Fail-closed vanilla class eligibility check ({@code TICKLESS-01}, {@code S-001},
     * {@code goldleaf-ADR-008}).
     */
    public static boolean isSleepEligibleClass(final Mob mob, final boolean villagerSleepEnabled) {
        if (!ConfinedMobEpochFolder.isVanillaEligibleMobClass(mob.getClass())) {
            return false;
        }
        if (mob instanceof IronGolem || mob.isLeashed() || mob.isBaby()) {
            return false;
        }
        if (mob instanceof Animal animal && animal.isInLove()) {
            return false;
        }
        if (mob instanceof Villager villager) {
            return villagerSleepEnabled
                && !villager.isTrading()
                && !villager.isSleeping();
        }
        // Fail closed on other Brain-driven mobs (Piglin, Hoglin, Warden, Allay, Bee, Frog, etc.)
        final Brain<?> brain = mob.goldleaf$getBrainIfInitialized();
        if (brain != null && !brain.isBrainDead()) {
            return false;
        }
        return mob.goldleaf$hasOnlyVanillaGoals();
    }

    private boolean isQuiescentNow(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob
    ) {
        if (!mob.onGround()
            || mob.hurtTime > 0
            || mob.isOnFire()
            || mob.getRemainingFireTicks() > 0
            || mob.isInWater()
            || mob.isInLava()
            || mob.isInPowderSnow
            || mob.isPassenger()
            || mob.isVehicle()
            || mob.getNavigation().isInProgress()
            || mob.getTarget() != null
            || mob.getLastHurtByMob() != null
            || !mob.getActiveEffects().isEmpty()) {
            return false;
        }
        final var vel = mob.getDeltaMovement();
        if (vel.x * vel.x + vel.z * vel.z > 1.0E-6D || vel.y > 1.0E-6D) {
            return false;
        }
        final double wakeRadiusSq = mob instanceof Enemy ? HOSTILE_PLAYER_WAKE_RADIUS_SQ : PASSIVE_PLAYER_WAKE_RADIUS_SQ;
        if (this.isAnyPlayerWithinSq(worldData, mob.getX(), mob.getY(), mob.getZ(), wakeRadiusSq)) {
            return false;
        }
        // Sun-sensitive undead mobs exposed to burning daylight must stay awake to burn.
        if (isSunSensitiveMob(mob) && isDaylightWindow(level.getOverworldClockTime()) && !level.isRaining()) {
            if (level.canSeeSky(mob.blockPosition())) {
                return false;
            }
        }
        // Villagers must stay awake if any hostile mob is within panic/iron-farm radius (ADR-008 P1).
        if (mob instanceof Villager) {
            final AABB guardBox = mob.getBoundingBox().inflate(VILLAGER_HOSTILE_GUARD_RADIUS);
            if (!level.getEntitiesOfClass(Monster.class, guardBox, Entity::isAlive).isEmpty()) {
                return false;
            }
        }
        // Ensure solid supporting block below and confined cell (or full-cube floor + walls).
        if (!isGroundedAndConfined(level, mob)) {
            return false;
        }
        return areWatchedChunksLoaded(level, mob);
    }

    private static boolean isGroundedAndConfined(final ServerLevel level, final Mob mob) {
        final BlockPos pos = mob.blockPosition();
        final int x = pos.getX();
        final int y = pos.getY();
        final int z = pos.getZ();
        final BlockPos.MutableBlockPos probe = CONFINEMENT_PROBE.get();

        // Support block beneath feet must be solid non-fluid.
        probe.set(x, y - 1, z);
        final BlockState floor = level.getBlockStateIfLoaded(probe);
        if (floor == null
            || !floor.getFluidState().isEmpty()
            || floor.getCollisionShape(level, probe).isEmpty()) {
            return false;
        }

        // Four horizontal walls (single-cell confinement: trading hall, farm cell, corral).
        probe.set(x + 1, y, z);
        final BlockState east = level.getBlockStateIfLoaded(probe);
        if (east == null || east.getCollisionShape(level, probe).isEmpty()) {
            return false;
        }
        probe.set(x - 1, y, z);
        final BlockState west = level.getBlockStateIfLoaded(probe);
        if (west == null || west.getCollisionShape(level, probe).isEmpty()) {
            return false;
        }
        probe.set(x, y, z + 1);
        final BlockState south = level.getBlockStateIfLoaded(probe);
        if (south == null || south.getCollisionShape(level, probe).isEmpty()) {
            return false;
        }
        probe.set(x, y, z - 1);
        final BlockState north = level.getBlockStateIfLoaded(probe);
        return north != null && !north.getCollisionShape(level, probe).isEmpty();
    }

    private static boolean areWatchedChunksLoaded(final ServerLevel level, final Mob mob) {
        final ChunkSystemLevel chunkLevel = (ChunkSystemLevel) level;
        final int cx = mob.chunkPosition().x();
        final int cz = mob.chunkPosition().z();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                final LevelChunk chunk = chunkLevel.moonrise$getFullChunkIfLoaded(cx + dx, cz + dz);
                if (chunk == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private long computeCappedSleepDelay(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob,
        final int maxSleepTicks
    ) {
        long delay = Math.max(1, Math.min(maxSleepTicks, HashedEntityTimerWheel.MAX_DELAY_TICKS));

        // 1. AgeableMob cooldown boundary
        if (mob instanceof AgeableMob ageable) {
            final int age = ageable.getAge();
            if (age > 0) {
                delay = Math.min(delay, age);
            }
        }

        // 2. Brain memory TTLs & schedule boundaries (Villager)
        final Brain<?> brain = mob.getBrain();
        if (brain != null && !brain.isBrainDead()) {
            this.minTtlVisitor.reset();
            brain.forEach(this.minTtlVisitor);
            if (this.minTtlVisitor.blockedByActiveMemory) {
                return 0L;
            }
            if (this.minTtlVisitor.minTtl < delay) {
                delay = this.minTtlVisitor.minTtl;
            }
            if (mob instanceof Villager) {
                final long untilSchedule = ticksUntilNextScheduleBoundary(level.getOverworldClockTime());
                delay = Math.min(delay, untilSchedule);
            }
        }

        // 3. Soft-despawn eligible hostile mobs (32..128 blocks, !persistent): exact Geom(1/800) (TICKLESS-02)
        if (mob instanceof Enemy && !mob.isPersistenceRequired()) {
            final double distSq = minLocalPlayerDistSq(worldData.getLocalPlayers(), mob.getX(), mob.getY(), mob.getZ());
            if (distSq > HOSTILE_PLAYER_WAKE_RADIUS_SQ && distSq <= INSTANT_DESPAWN_RADIUS_SQ) {
                final int noAction = mob.getNoActionTime();
                if (noAction <= SOFT_DESPAWN_NO_ACTION_THRESHOLD) {
                    delay = Math.min(delay, (SOFT_DESPAWN_NO_ACTION_THRESHOLD + 1) - noAction);
                } else {
                    delay = Math.min(delay, sampleGeometricDespawnTicks(mob.getRandom()));
                }
            }
        }

        return Math.max(0L, delay);
    }

    private void advanceBrainMemoryTtls(final Brain<?> brain, final long sleptTicks) {
        this.advanceTtlVisitor.reset(sleptTicks);
        brain.forEach(this.advanceTtlVisitor);
        this.advanceTtlVisitor.applyTo(brain);
    }

    private void ensureSlotMetaCapacity(final int needed) {
        final int oldCap = this.slotX.length;
        if (needed <= oldCap) {
            return;
        }
        int newCap = oldCap;
        while (newCap < needed) {
            newCap <<= 1;
        }
        this.slotX = Arrays.copyOf(this.slotX, newCap);
        this.slotY = Arrays.copyOf(this.slotY, newCap);
        this.slotZ = Arrays.copyOf(this.slotZ, newCap);
        this.slotWakeRadiusSq = Arrays.copyOf(this.slotWakeRadiusSq, newCap);
        this.slotHostileDespawnable = Arrays.copyOf(this.slotHostileDespawnable, newCap);
        this.slotWasWithin128 = Arrays.copyOf(this.slotWasWithin128, newCap);
        this.slotIsMob = Arrays.copyOf(this.slotIsMob, newCap);
        this.slotIsOrb = Arrays.copyOf(this.slotIsOrb, newCap);
        this.slotStackedOnEntity = Arrays.copyOf(this.slotStackedOnEntity, newCap);
        this.slotToMobListIdx = Arrays.copyOf(this.slotToMobListIdx, newCap);
        Arrays.fill(this.slotToMobListIdx, oldCap, newCap, -1);
        this.slotProximityCellKey = Arrays.copyOf(this.slotProximityCellKey, newCap);
        Arrays.fill(this.slotProximityCellKey, oldCap, newCap, ABSENT_CELL_KEY);
        this.slotProximityBucketIdx = Arrays.copyOf(this.slotProximityBucketIdx, newCap);
        Arrays.fill(this.slotProximityBucketIdx, oldCap, newCap, -1);
        this.slotWakeableBucketIdx = Arrays.copyOf(this.slotWakeableBucketIdx, newCap);
        Arrays.fill(this.slotWakeableBucketIdx, oldCap, newCap, -1);
    }

    private static final class MinTtlVisitor implements Brain.Visitor {
        long minTtl = Long.MAX_VALUE;
        boolean blockedByActiveMemory;

        void reset() {
            this.minTtl = Long.MAX_VALUE;
            this.blockedByActiveMemory = false;
        }

        @Override
        public <U> void acceptEmpty(final MemoryModuleType<U> type) {
        }

        @Override
        public <U> void accept(final MemoryModuleType<U> type, final U value) {
            if (isBlockingSideEffectMemory(type)) {
                this.blockedByActiveMemory = true;
            }
        }

        @Override
        public <U> void accept(final MemoryModuleType<U> type, final U value, final long timeToLive) {
            if (isBlockingSideEffectMemory(type)) {
                this.blockedByActiveMemory = true;
                return;
            }
            if (timeToLive <= 0L) {
                this.minTtl = 0L;
            } else if (timeToLive < this.minTtl) {
                this.minTtl = timeToLive;
            }
        }

        private static boolean isBlockingSideEffectMemory(final MemoryModuleType<?> type) {
            return type == MemoryModuleType.HURT_BY
                || type == MemoryModuleType.HURT_BY_ENTITY
                || type == MemoryModuleType.NEAREST_HOSTILE
                || type == MemoryModuleType.GOLEM_DETECTED_RECENTLY
                || type == MemoryModuleType.ATTACK_TARGET
                || type == MemoryModuleType.WALK_TARGET
                || type == MemoryModuleType.ANGRY_AT;
        }
    }

    private static final class AdvanceTtlVisitor implements Brain.Visitor {
        private MemoryModuleType<?>[] types = new MemoryModuleType<?>[16];
        private Object[] values = new Object[16];
        private long[] newTtls = new long[16];
        private int count;
        private long sleptTicks;

        void reset(final long sleptTicks) {
            this.count = 0;
            this.sleptTicks = sleptTicks;
        }

        @Override
        public <U> void acceptEmpty(final MemoryModuleType<U> type) {
        }

        @Override
        public <U> void accept(final MemoryModuleType<U> type, final U value) {
        }

        @Override
        public <U> void accept(final MemoryModuleType<U> type, final U value, final long timeToLive) {
            if (this.count >= this.types.length) {
                final int next = this.types.length << 1;
                this.types = Arrays.copyOf(this.types, next);
                this.values = Arrays.copyOf(this.values, next);
                this.newTtls = Arrays.copyOf(this.newTtls, next);
            }
            this.types[this.count] = type;
            this.values[this.count] = value;
            // MemorySlot#tick decrements when ttl > 0 and clears on the tick after ttl == 0.
            this.newTtls[this.count] = timeToLive - this.sleptTicks;
            this.count++;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        void applyTo(final Brain<?> brain) {
            for (int i = 0; i < this.count; i++) {
                final MemoryModuleType type = this.types[i];
                final long remaining = this.newTtls[i];
                if (remaining < 0L) {
                    brain.eraseMemory(type);
                } else {
                    brain.setMemoryWithExpiry(type, this.values[i], remaining);
                }
                this.types[i] = null;
                this.values[i] = null;
            }
            this.count = 0;
        }
    }

    /**
     * Global {@link EntitySleepSpi.Provider} dispatching to the owning region's
     * {@link TicklessEntityScheduler} on {@code RegionizedWorldData#goldleafTicklessScheduler}.
     */
    public static final class SpiProvider implements EntitySleepSpi.Provider {

        private static final ThreadLocal<int[]> CONFINED_EPOCH_SCRATCH =
            ThreadLocal.withInitial(() -> new int[ConfinedMobEpochFolder.MAX_WATCHED_SECTIONS]);

        static void clearThreadLocalScratch() {
            CONFINED_EPOCH_SCRATCH.remove();
        }

        private volatile boolean enabled;
        private volatile int quietWindowTicks = 40;
        private volatile int maxSleepTicks = 200;
        private volatile boolean villagerSleepEnabled = true;
        private volatile @Nullable ConfinedMobEpochFolder confinedFolderCache;

        private ConfinedMobEpochFolder resolveConfinedFolder(final GoldLeafConfig.Entities cfg) {
            ConfinedMobEpochFolder folder = this.confinedFolderCache;
            if (folder != null
                && folder.config().enabled() == cfg.confinedMobEpochFolding
                && folder.config().quietWindowTicks() == cfg.confinedMobQuietWindowTicks
                && folder.config().maxFoldedTicksBeforeAudit() == cfg.confinedMobMaxFoldedTicks) {
                return folder;
            }
            folder = new ConfinedMobEpochFolder(
                new ConfinedMobEpochFolder.Config(
                    cfg.confinedMobEpochFolding,
                    Math.max(1, cfg.confinedMobQuietWindowTicks),
                    Math.max(1, cfg.confinedMobMaxFoldedTicks)
                )
            );
            this.confinedFolderCache = folder;
            return folder;
        }

        private static boolean isConfinedFoldEligibleMob(final Mob mob) {
            final Brain<?> brain = mob.goldleaf$getBrainIfInitialized();
            if (brain != null && !brain.isBrainDead()) {
                return false;
            }
            if (mob instanceof IronGolem || mob.isLeashed() || mob.isBaby()) {
                return false;
            }
            if (mob instanceof Animal animal && animal.isInLove()) {
                return false;
            }
            return ConfinedMobEpochFolder.isVanillaEligibleMobClass(mob.getClass());
        }

        private static boolean isNearAnyLocalPlayer(final ServerLevel level, final Mob mob, final double radiusSq) {
            for (final ServerPlayer player : level.getLocalPlayers()) {
                if (!player.isSpectator() && player.distanceToSqr(mob) <= radiusSq) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isConfinedInSingleCell(final ServerLevel level, final Mob mob) {
            final BlockPos pos = mob.blockPosition();
            final int x = pos.getX();
            final int y = pos.getY();
            final int z = pos.getZ();
            final BlockPos.MutableBlockPos probe = CONFINEMENT_PROBE.get();
            probe.set(x + 1, y, z);
            final BlockState east = level.getBlockStateIfLoaded(probe);
            if (east == null || east.getCollisionShape(level, probe).isEmpty()) {
                return false;
            }
            probe.set(x - 1, y, z);
            final BlockState west = level.getBlockStateIfLoaded(probe);
            if (west == null || west.getCollisionShape(level, probe).isEmpty()) {
                return false;
            }
            probe.set(x, y, z + 1);
            final BlockState south = level.getBlockStateIfLoaded(probe);
            if (south == null || south.getCollisionShape(level, probe).isEmpty()) {
                return false;
            }
            probe.set(x, y, z - 1);
            final BlockState north = level.getBlockStateIfLoaded(probe);
            return north != null && !north.getCollisionShape(level, probe).isEmpty();
        }

        private static boolean sampleWatchedSectionEpochsInto(
            final ServerLevel level,
            final Mob mob,
            final int[] epochs
        ) {
            final ChunkSystemLevel chunkLevel = (ChunkSystemLevel) level;
            final int centerChunkX = mob.chunkPosition().x();
            final int centerChunkZ = mob.chunkPosition().z();
            final int centerBlockY = mob.getBlockY();
            int idx = 0;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final LevelChunk chunk = chunkLevel.moonrise$getFullChunkIfLoaded(centerChunkX + dx, centerChunkZ + dz);
                    if (chunk == null) {
                        return false;
                    }
                    final int baseSectionIdx = chunk.getSectionIndex(centerBlockY);
                    final int sectionsLen = chunk.paper$getSectionCountRaw();
                    for (int dy = -1; dy <= 1; dy++) {
                        final int sIdx = baseSectionIdx + dy;
                        if (sIdx >= 0 && sIdx < sectionsLen) {
                            epochs[idx++] = chunk.paper$getSectionEpoch(sIdx);
                        } else {
                            epochs[idx++] = 0;
                        }
                    }
                }
            }
            return true;
        }

        public void reconfigure(
            final boolean enabled,
            final int quietWindowTicks,
            final int maxSleepTicks,
            final boolean villagerSleepEnabled
        ) {
            this.enabled = enabled;
            this.quietWindowTicks = Math.max(1, quietWindowTicks);
            this.maxSleepTicks = Math.max(1, Math.min(maxSleepTicks, HashedEntityTimerWheel.MAX_DELAY_TICKS));
            this.villagerSleepEnabled = villagerSleepEnabled;
        }

        public int quietWindowTicks() {
            return this.quietWindowTicks;
        }

        public int maxSleepTicks() {
            return this.maxSleepTicks;
        }

        public boolean villagerSleepEnabled() {
            return this.villagerSleepEnabled;
        }

        @Override
        public boolean isEnabled() {
            return this.enabled;
        }

        private static @Nullable TicklessEntityScheduler getExisting(final RegionizedWorldData worldData) {
            return dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.TICKLESS_SCHEDULER.get(worldData);
        }

        private static TicklessEntityScheduler getOrCreate(final RegionizedWorldData worldData) {
            return dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.TICKLESS_SCHEDULER.getOrCreate(
                worldData,
                TicklessEntityScheduler::new
            );
        }

        @Override
        public void beginEntityTick(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final long gameTime
        ) {
            if (!this.enabled) {
                final TicklessEntityScheduler existing = getExisting(worldData);
                if (existing != null && existing.dormantCount() > 0) {
                    existing.migrateAllToActiveOnMerge(worldData);
                }
                return;
            }
            getOrCreate(worldData).beginEntityTick(level, worldData, gameTime);
        }

        @Override
        public void drainSameTickWakeups(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final long gameTime,
            final Consumer<Entity> tickAction
        ) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing != null) {
                existing.drainSameTickWakeups(level, worldData, gameTime, tickAction);
            }
        }

        @Override
        public void endEntityTick(final RegionizedWorldData worldData) {
            if (worldData.paper$extensions != null) {
                final EntityCollisionGrid grid =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ENTITY_COLLISION_GRID.get(worldData);
                if (grid != null) {
                    grid.clear();
                }
                final EntityCollisionGrid itemGrid =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ITEM_PICKUP_GRID.get(worldData);
                if (itemGrid != null) {
                    itemGrid.clear();
                }
                final EntityCollisionGrid hardGrid =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.HARD_COLLISION_GRID.get(worldData);
                if (hardGrid != null) {
                    hardGrid.clear();
                }
            }
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing != null) {
                existing.endEntityTick();
            }
        }

        @Override
        public boolean isDormant(final RegionizedWorldData worldData, final Entity entity) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            return existing != null && existing.isDormant(entity);
        }

        @Override
        public boolean shouldSkipMobAiStep(final ServerLevel level, final Mob mob) {
            if (this.enabled) {
                if (mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState stale) {
                    stale.reset();
                    mob.goldleaf$confinedFoldState = null;
                }
                return false;
            }
            final GoldLeafConfig.Entities cfg = GoldLeafConfig.get().entities;
            if (!cfg.confinedMobEpochFolding || !isConfinedFoldEligibleMob(mob)) {
                if (mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState stale) {
                    stale.reset();
                    mob.goldleaf$confinedFoldState = null;
                }
                return false;
            }
            if (!(mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState state) || !state.isFolded()) {
                return false;
            }
            final ConfinedMobEpochFolder folder = this.resolveConfinedFolder(cfg);
            final boolean externalEvent = mob.hurtTime > 0
                || mob.isOnFire()
                || mob.isInWater()
                || mob.isInLava()
                || mob.isInPowderSnow
                || mob.isPassenger()
                || mob.isVehicle()
                || mob.getTarget() != null
                || mob.getLastHurtByMob() != null
                || !mob.onGround()
                || mob.getDeltaMovement().horizontalDistanceSqr() > 1.0E-6D
                || isNearAnyLocalPlayer(level, mob, 64.0D);
            final int[] epochScratch = externalEvent ? null : CONFINED_EPOCH_SCRATCH.get();
            final int[] sampled = (epochScratch != null && sampleWatchedSectionEpochsInto(level, mob, epochScratch))
                ? epochScratch
                : null;
            return !folder.shouldWakeImmediately(state, sampled, externalEvent, level.getGameTime());
        }

        @Override
        public void onPostMobAiStep(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final Mob mob,
            final long gameTime
        ) {
            if (this.enabled) {
                this.trySleepMob(level, worldData, mob, gameTime);
                return;
            }
            final GoldLeafConfig.Entities cfg = GoldLeafConfig.get().entities;
            if (!cfg.confinedMobEpochFolding || !isConfinedFoldEligibleMob(mob)) {
                return;
            }
            final ConfinedMobEpochFolder folder = this.resolveConfinedFolder(cfg);
            final boolean fastQuiet = mob.onGround()
                && mob.hurtTime == 0
                && !mob.isOnFire()
                && !mob.isInWater()
                && !mob.isInLava()
                && !mob.isInPowderSnow
                && !mob.isPassenger()
                && !mob.isVehicle()
                && !mob.getNavigation().isInProgress()
                && mob.getTarget() == null
                && mob.getLastHurtByMob() == null
                && mob.getDeltaMovement().horizontalDistanceSqr() <= 1.0E-6D
                && mob.getActiveEffects().isEmpty()
                && !isNearAnyLocalPlayer(level, mob, 64.0D)
                && isConfinedInSingleCell(level, mob);
            if (!fastQuiet) {
                if (mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState existing) {
                    existing.reset();
                }
                return;
            }
            final int[] epochScratch = CONFINED_EPOCH_SCRATCH.get();
            if (!sampleWatchedSectionEpochsInto(level, mob, epochScratch)) {
                if (mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState existing) {
                    existing.reset();
                }
                return;
            }
            ConfinedMobEpochFolder.FoldState state =
                mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState existing
                    ? existing
                    : null;
            if (state == null) {
                state = new ConfinedMobEpochFolder.FoldState();
                mob.goldleaf$confinedFoldState = state;
            }
            final long nextWakeup = ConfinedMobEpochFolder.computeNextScheduledWakeupTick(
                gameTime,
                folder.config().maxFoldedTicksBeforeAudit(),
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                Long.MAX_VALUE
            );
            folder.evaluateAndMaybeFoldZeroAlloc(
                state,
                mob.goldleaf$hasOnlyVanillaGoals(),
                true,
                true,
                true,
                mob.chunkPosition().x(),
                mob.chunkPosition().z(),
                mob.getBlockY() >> 4,
                epochScratch,
                ConfinedMobEpochFolder.MAX_WATCHED_SECTIONS,
                nextWakeup,
                gameTime
            );
        }

        @Override
        public boolean trySleepMob(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final Mob mob,
            final long gameTime
        ) {
            if (!this.enabled) {
                return false;
            }
            return getOrCreate(worldData).trySleepMob(
                level,
                worldData,
                mob,
                gameTime,
                this.quietWindowTicks,
                this.maxSleepTicks,
                this.villagerSleepEnabled
            );
        }

        // ServerLevel#getCurrentWorldData() can return null in headless unit tests or off-region mocks.
        @SuppressWarnings("java:S2583")
        @Override
        public void wakeEntity(final Entity entity, final boolean blockMutation) {
            if (entity instanceof Mob mob
                && mob.goldleaf$confinedFoldState instanceof ConfinedMobEpochFolder.FoldState state) {
                final ConfinedMobEpochFolder folder = this.resolveConfinedFolder(GoldLeafConfig.get().entities);
                if (blockMutation) {
                    folder.wakeOnBlockMutation(state);
                } else {
                    folder.wakeOnDamageOrImpulse(state);
                }
            }
            if (!(entity.level() instanceof ServerLevel serverLevel)) {
                return;
            }
            if (!TickThread.isTickThreadFor(entity)) {
                return;
            }
            final RegionizedWorldData worldData = serverLevel.getCurrentWorldData();
            if (worldData == null) {
                return;
            }
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing != null) {
                final long gameTime = existing.isInEntityTickLoop()
                    ? existing.activeTickGameTime
                    : serverLevel.getGameTime();
                existing.wakeEntity(worldData, entity, gameTime);
            } else if (entity instanceof Mob mob) {
                mob.goldleaf$resetSleepQuietTicks();
            }
        }

        @Override
        public void onSectionMutated(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final int chunkX,
            final int sectionY,
            final int chunkZ,
            final boolean lightPropertiesChanged
        ) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing == null || existing.dormantCount() == 0) {
                return;
            }
            final long gameTime = existing.isInEntityTickLoop()
                ? existing.activeTickGameTime
                : level.getGameTime();
            existing.onSectionMutated(worldData, chunkX, sectionY, chunkZ, lightPropertiesChanged, gameTime);
        }

        @Override
        public void onBlockMutated(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final int blockX,
            final int blockY,
            final int blockZ,
            final boolean lightPropertiesChanged
        ) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing == null || existing.dormantCount() == 0) {
                return;
            }
            final long gameTime = existing.isInEntityTickLoop()
                ? existing.activeTickGameTime
                : level.getGameTime();
            existing.onBlockMutated(worldData, blockX, blockY, blockZ, lightPropertiesChanged, gameTime);
        }

        @Override
        public boolean trySleepQuiescentEntity(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final Entity entity,
            final long gameTime
        ) {
            if (!this.enabled) {
                return false;
            }
            final GoldLeafConfig.Entities cfg = GoldLeafConfig.get().entities;
            if (!cfg.ticklessNonMobSleepEnabled) {
                return false;
            }
            return getOrCreate(worldData).trySleepQuiescentEntity(
                level,
                worldData,
                entity,
                gameTime,
                Math.max(1, cfg.ticklessNonMobQuietWindowTicks),
                this.maxSleepTicks
            );
        }

        @Override
        public void onHopperAccess(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final int blockX,
            final int blockY,
            final int blockZ,
            final long gameTime
        ) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing == null || existing.dormantCount() == 0) {
                return;
            }
            final long t = existing.isInEntityTickLoop() ? existing.activeTickGameTime : gameTime;
            existing.onHopperAccess(worldData, blockX, blockY, blockZ, t);
        }

        @Override
        public void onMergeCandidateArrival(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final ItemEntity target,
            final long gameTime
        ) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing == null || !existing.isDormant(target)) {
                return;
            }
            final long t = existing.isInEntityTickLoop() ? existing.activeTickGameTime : gameTime;
            existing.wakeEntity(worldData, target, t);
        }

        @Override
        public void onEntityRemoved(final RegionizedWorldData worldData, final Entity entity) {
            if (entity != null) {
                dev.leafcraft.goldleaf.network.DictEntityWaveCodec.onEntityRemoved(entity.getId());
            }
            if (worldData.paper$extensions != null) {
                final dev.leafcraft.goldleaf.network.DormantTrackerPark park =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.DORMANT_TRACKER_PARK.get(worldData);
                if (park != null) {
                    park.unparkEntity(worldData, entity, false);
                }
            }
            if (entity instanceof ItemEntity item && worldData.paper$extensions != null) {
                final ItemMergeSpatialHash mergeHash =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ITEM_MERGE_HASH.get(worldData);
                if (mergeHash != null) {
                    mergeHash.remove(item);
                }
            } else if (entity instanceof ExperienceOrb orb && worldData.paper$extensions != null) {
                final OrbMergeSpatialHash orbHash =
                    dev.leafcraft.goldleaf.threading.GoldLeafRegionLocals.ORB_MERGE_HASH.get(worldData);
                if (orbHash != null) {
                    orbHash.remove(orb);
                }
            }
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing != null) {
                final long t = existing.isInEntityTickLoop()
                    ? existing.activeTickGameTime
                    : (entity.level() instanceof ServerLevel sl ? sl.getGameTime() : existing.wheel.currentTick());
                existing.onEntityRemoved(worldData, entity, t);
            } else {
                entity.goldleaf$lastTickedGameTime = Long.MIN_VALUE;
                entity.goldleaf$dormant = false;
            }
        }

        @Override
        public void onRegionMerge(
            final RegionizedWorldData from,
            final RegionizedWorldData into,
            final long fromTickOffset
        ) {
            final TicklessEntityScheduler existing = getExisting(from);
            if (existing != null) {
                existing.migrateAllToActiveOnMerge(into);
            }
            final TicklessEntityScheduler intoExisting = getExisting(into);
            if (intoExisting != null) {
                intoExisting.migrateAllToActiveOnMerge(into);
            }
        }

        @Override
        public void onRegionSplit(
            final RegionizedWorldData from,
            final int chunkToRegionShift,
            final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
        ) {
            final TicklessEntityScheduler existing = getExisting(from);
            if (existing != null) {
                existing.migrateAllToActiveOnSplit(chunkToRegionShift, regionToData);
            }
        }

        @Override
        public void onRegionReset(final RegionizedWorldData worldData) {
            final TicklessEntityScheduler existing = getExisting(worldData);
            if (existing != null) {
                existing.reset();
            }
        }
    }
}
