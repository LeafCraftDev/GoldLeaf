package io.papermc.paper.spi;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import org.jspecify.annotations.Nullable;

/**
 * Layer 1 Thin-SPI for tickless {@code NO_HZ} entity scheduling ({@code goldleaf-ADR-049},
 * {@code TICKLESS-01..04}).
 *
 * <p>Consolidates inline dormancy guards and wake hooks across {@code RegionizedWorldData},
 * {@code ServerLevel}, {@code LevelChunk}, {@code Entity}, {@code LivingEntity}, and {@code Mob}
 * behind a single static provider hook. Defaults to disabled ({@code provider == null}) so
 * vanilla entity ticking incurs zero overhead when no Layer 2 provider is registered.</p>
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-008, goldleaf-ADR-038, goldleaf-ADR-046, ADR-115
 * @trace TICKLESS-01, TICKLESS-02, TICKLESS-03, TICKLESS-04, S-001, S-002, S-004, S-005, F-001
 */
public final class EntitySleepSpi {

    /**
     * Layer 2 provider implementing per-region tickless dormancy, timer-wheel advancement,
     * section-epoch waitqueue interrupts, and lossless catch-up on the owning Folia
     * {@code TickThread} ({@code F-001}).
     */
    public interface Provider {

        /**
         * Returns {@code true} when tickless entity scheduling is currently enabled by config.
         *
         * @return {@code true} if tickless entity scheduling is active
         */
        boolean isEnabled();

        /**
         * Advances the region's timer wheel and checks player proximity/departure, daylight,
         * weather, and {@code dayTime} jump interrupts before {@code forEachTickingEntity} runs.
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param gameTime  current region game tick
         */
        void beginEntityTick(ServerLevel level, RegionizedWorldData worldData, long gameTime);

        /**
         * Drains mid-tick wakeups enqueued during {@code forEachTickingEntity} with 0-tick
         * latency, skipping any entity whose {@code goldleaf$lastTickedGameTime == gameTime}
         * ({@code TICKLESS-03}, {@code S-001}).
         *
         * @param level      owning server level
         * @param worldData  owning region world data
         * @param gameTime   current region game tick
         * @param tickAction per-entity tick callback invoked for each woken entity
         */
        void drainSameTickWakeups(
            ServerLevel level,
            RegionizedWorldData worldData,
            long gameTime,
            Consumer<Entity> tickAction
        );

        /**
         * Marks the end of the region's entity-tick loop.
         *
         * @param worldData owning region world data
         */
        void endEntityTick(RegionizedWorldData worldData);

        /**
         * Returns {@code true} if {@code entity} is currently dormant in {@code worldData}'s
         * tickless scheduler (logically entity-ticking even while dequeued from
         * {@code entityTickList}, {@code TICKLESS-01}).
         *
         * @param worldData owning region world data
         * @param entity    entity to query
         * @return {@code true} if {@code entity} is currently dormant
         */
        boolean isDormant(RegionizedWorldData worldData, Entity entity);

        /**
         * Evaluates fallback dormancy skip at the start of {@code Mob#serverAiStep()} when
         * tickless scheduling is disabled ({@code TICKLESS-04}, {@code goldleaf-ADR-038}).
         *
         * @param level owning server level
         * @param mob   mob being stepped
         * @return {@code true} if {@code Mob#serverAiStep()} should return immediately
         */
        default boolean shouldSkipMobAiStep(ServerLevel level, Mob mob) {
            return false;
        }

        /**
         * Evaluates dormancy entry at the end of {@code Mob#serverAiStep()}, routing either to
         * {@link #trySleepMob} when tickless scheduling is enabled or to the fallback confined-mob
         * epoch folder when tickless scheduling is disabled ({@code TICKLESS-01..04}).
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param mob       mob that just completed {@code serverAiStep()}
         * @param gameTime  current region game tick
         */
        default void onPostMobAiStep(
            ServerLevel level,
            RegionizedWorldData worldData,
            Mob mob,
            long gameTime
        ) {
            this.trySleepMob(level, worldData, mob, gameTime);
        }

        /**
         * Evaluates quiescence for {@code mob} at the end of a quiet tick and transitions it
         * off {@code entityTickList} into dormant state when all lossless vanilla preconditions
         * hold ({@code TICKLESS-01}, {@code TICKLESS-02}, {@code goldleaf-ADR-008}).
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param mob       candidate mob
         * @param gameTime  current region game tick
         * @return {@code true} if {@code mob} entered dormant state on this tick
         */
        boolean trySleepMob(ServerLevel level, RegionizedWorldData worldData, Mob mob, long gameTime);

        /**
         * Immediately wakes {@code entity} if it is dormant, re-enqueueing it onto
         * {@code entityTickList} (and {@code sameTickWakeQueue} if mid-entity-tick) with
         * lossless timer/TTL catch-up ({@code TICKLESS-03}).
         *
         * @param entity        entity to wake
         * @param blockMutation whether the wake was caused by a surrounding block mutation
         */
        void wakeEntity(Entity entity, boolean blockMutation);

        /**
         * Notifies the region waitqueue that a block/fluid/piston/light mutation occurred in
         * section {@code (chunkX, sectionY, chunkZ)}, waking all dormant entities watching that
         * section (and sun-sensitive mobs in the chunk column when {@code lightPropertiesChanged}).
         *
         * @param level                  owning server level
         * @param worldData              owning region world data
         * @param chunkX                 mutated section chunk X
         * @param sectionY               mutated section Y
         * @param chunkZ                 mutated section chunk Z
         * @param lightPropertiesChanged whether sky/block light properties changed in this section
         */
        void onSectionMutated(
            ServerLevel level,
            RegionizedWorldData worldData,
            int chunkX,
            int sectionY,
            int chunkZ,
            boolean lightPropertiesChanged
        );

        /**
         * Block-granular variant of {@link #onSectionMutated}: wakes dormant mobs watching
         * {@code (blockX >> 4, blockY >> 4, blockZ >> 4)} and only dormant stationary non-mobs
         * within physical interaction range of {@code (blockX, blockY, blockZ)} ({@code S-001}).
         *
         * @param level                  owning server level
         * @param worldData              owning region world data
         * @param blockX                 mutated block X coordinate
         * @param blockY                 mutated block Y coordinate
         * @param blockZ                 mutated block Z coordinate
         * @param lightPropertiesChanged whether sky/block light properties changed at this block
         */
        default void onBlockMutated(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final int blockX,
            final int blockY,
            final int blockZ,
            final boolean lightPropertiesChanged
        ) {
            this.onSectionMutated(level, worldData, blockX >> 4, blockY >> 4, blockZ >> 4, lightPropertiesChanged);
        }

        /**
         * Deterministically unlinks {@code entity} from the timer wheel, waitqueues, and
         * {@code sameTickWakeQueue} on chunk demotion ({@code 31 -> 32}), unload, or removal
         * ({@code S-002}, {@code F-001}).
         *
         * @param worldData owning region world data
         * @param entity    entity being unlinked
         */
        void onEntityRemoved(RegionizedWorldData worldData, Entity entity);

        /**
         * Wakes all dormant entities in {@code from} onto {@code into}'s {@code entityTickList}
         * with lossless catch-up and clears {@code from}'s scheduler state ({@code DSN-1},
         * {@code DSN-2}, {@code S-002}).
         *
         * @param from           source region world data being merged
         * @param into           destination region world data
         * @param fromTickOffset tick offset applied to {@code from} relative to {@code into}
         */
        void onRegionMerge(RegionizedWorldData from, RegionizedWorldData into, long fromTickOffset);

        /**
         * Wakes each dormant entity in {@code from} onto its destination region's
         * {@code entityTickList} with lossless catch-up and clears {@code from}'s scheduler state
         * ({@code DSN-1}, {@code DSN-2}, {@code S-002}).
         *
         * @param from               source region world data being split
         * @param chunkToRegionShift bit-shift converting chunk coordinates to region keys
         * @param regionToData       map from destination region keys to target world data
         */
        void onRegionSplit(
            RegionizedWorldData from,
            int chunkToRegionShift,
            Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
        );

        /**
         * Evaluates quiescence for a resting non-{@link Mob} entity ({@link ItemEntity},
         * {@code ExperienceOrb}, or stationary unmounted {@code Boat}/{@code Minecart}) and
         * transitions it off {@code entityTickList} into dormant state when all lossless vanilla
         * preconditions hold ({@code TICKLESS-01..03}, {@code S-001}).
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param entity    candidate non-mob entity
         * @param gameTime  current region game tick
         * @return {@code true} if {@code entity} entered dormant state on this tick
         */
        default boolean trySleepQuiescentEntity(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final Entity entity,
            final long gameTime
        ) {
            return false;
        }

        /**
         * Wakes dormant {@link ItemEntity} instances in the pickup neighborhood of a hopper
         * accessing block position {@code (blockX, blockY, blockZ)} with 0-tick latency.
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param blockX    hopper block X coordinate
         * @param blockY    hopper block Y coordinate
         * @param blockZ    hopper block Z coordinate
         * @param gameTime  current region game tick
         */
        default void onHopperAccess(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final int blockX,
            final int blockY,
            final int blockZ,
            final long gameTime
        ) {
        }

        /**
         * Wakes a dormant {@link ItemEntity} when a compatible partial stack arrives in its
         * merge neighborhood so vanilla stacking runs with 0-tick latency.
         *
         * @param level     owning server level
         * @param worldData owning region world data
         * @param target    dormant item entity to wake
         * @param gameTime  current region game tick
         */
        default void onMergeCandidateArrival(
            final ServerLevel level,
            final RegionizedWorldData worldData,
            final ItemEntity target,
            final long gameTime
        ) {
            this.wakeEntity(target, false);
        }

        /**
         * Releases all entity references and resets scheduler state before {@code RegionShellPool}
         * reuse ({@code S-002}).
         *
         * @param worldData region world data being reset
         */
        void onRegionReset(RegionizedWorldData worldData);
    }

    private static volatile @Nullable Provider provider;

    private EntitySleepSpi() {
    }

    public static void register(final @Nullable Provider p) {
        provider = p;
    }

    public static @Nullable Provider get() {
        return provider;
    }

    public static void resetDefault() {
        provider = null;
    }

    public static boolean isEnabled() {
        final Provider p = provider;
        return p != null && p.isEnabled();
    }

    public static void beginEntityTick(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final long gameTime
    ) {
        final Provider p = provider;
        if (p != null) {
            p.beginEntityTick(level, worldData, gameTime);
        }
    }

    public static void drainSameTickWakeups(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final long gameTime,
        final Consumer<Entity> tickAction
    ) {
        final Provider p = provider;
        if (p != null) {
            p.drainSameTickWakeups(level, worldData, gameTime, tickAction);
        }
    }

    public static void endEntityTick(final RegionizedWorldData worldData) {
        final Provider p = provider;
        if (p != null) {
            p.endEntityTick(worldData);
        }
    }

    public static boolean isDormant(final RegionizedWorldData worldData, final Entity entity) {
        final Provider p = provider;
        return p != null && p.isDormant(worldData, entity);
    }

    public static boolean shouldSkipMobAiStep(final ServerLevel level, final Mob mob) {
        final Provider p = provider;
        return p != null && p.shouldSkipMobAiStep(level, mob);
    }

    public static void onPostMobAiStep(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob,
        final long gameTime
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onPostMobAiStep(level, worldData, mob, gameTime);
        }
    }

    public static boolean trySleepMob(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Mob mob,
        final long gameTime
    ) {
        final Provider p = provider;
        return p != null && p.trySleepMob(level, worldData, mob, gameTime);
    }

    public static boolean trySleepQuiescentEntity(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final Entity entity,
        final long gameTime
    ) {
        final Provider p = provider;
        return p != null && p.trySleepQuiescentEntity(level, worldData, entity, gameTime);
    }

    public static void onHopperAccess(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final int blockX,
        final int blockY,
        final int blockZ,
        final long gameTime
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onHopperAccess(level, worldData, blockX, blockY, blockZ, gameTime);
        }
    }

    public static void onMergeCandidateArrival(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final ItemEntity target,
        final long gameTime
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onMergeCandidateArrival(level, worldData, target, gameTime);
        }
    }

    public static void wakeEntity(final Entity entity, final boolean blockMutation) {
        final Provider p = provider;
        if (p != null) {
            p.wakeEntity(entity, blockMutation);
        }
    }

    public static void onSectionMutated(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final int chunkX,
        final int sectionY,
        final int chunkZ,
        final boolean lightPropertiesChanged
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onSectionMutated(level, worldData, chunkX, sectionY, chunkZ, lightPropertiesChanged);
        }
    }

    public static void onBlockMutated(
        final ServerLevel level,
        final RegionizedWorldData worldData,
        final int blockX,
        final int blockY,
        final int blockZ,
        final boolean lightPropertiesChanged
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onBlockMutated(level, worldData, blockX, blockY, blockZ, lightPropertiesChanged);
        }
    }

    public static void onEntityRemoved(final RegionizedWorldData worldData, final Entity entity) {
        final Provider p = provider;
        if (p != null) {
            p.onEntityRemoved(worldData, entity);
        }
    }

    public static void onRegionMerge(
        final RegionizedWorldData from,
        final RegionizedWorldData into,
        final long fromTickOffset
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onRegionMerge(from, into, fromTickOffset);
        }
    }

    public static void onRegionSplit(
        final RegionizedWorldData from,
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData
    ) {
        final Provider p = provider;
        if (p != null) {
            p.onRegionSplit(from, chunkToRegionShift, regionToData);
        }
    }

    public static void onRegionReset(final RegionizedWorldData worldData) {
        final Provider p = provider;
        if (p != null) {
            p.onRegionReset(worldData);
        }
    }
}
