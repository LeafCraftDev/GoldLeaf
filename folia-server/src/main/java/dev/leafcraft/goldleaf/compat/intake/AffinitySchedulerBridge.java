package dev.leafcraft.goldleaf.compat.intake;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * Two-tier {@code BukkitScheduler#runTask*} affinity bridge using a runtime
 * {@link ClassValue} cache for opaque {@link Runnable}s and dynamically synthesized lambda hidden
 * classes, plus a lock-free per-plugin {@link ActorMailbox} restricted strictly to non-cancellable
 * {@code void} callbacks ({@code goldleaf-ADR-044} §4.1.2, §4.1.4, {@code COMPAT-04}, {@code S-003},
 * {@code S-005}).
 */
public final class AffinitySchedulerBridge {

    public enum AffinityLane {
        ENTITY,
        REGION,
        GLOBAL,
        MULTI_TARGET_ESCROW
    }

    public record ResolvedAffinity(
        AffinityLane lane,
        @Nullable Entity entity,
        @Nullable Location location,
        @Nullable World world,
        int distinctTargets
    ) {
        public static final ResolvedAffinity GLOBAL_DEFAULT =
            new ResolvedAffinity(AffinityLane.GLOBAL, null, null, null, 0);
    }

    private record FieldReader(Field field, int kind) {
        static final int KIND_ENTITY = 1;
        static final int KIND_LOCATION = 2;
        static final int KIND_BLOCK = 3;
        static final int KIND_CHUNK = 4;
        static final int KIND_WORLD = 5;
    }

    private static final ClassValue<List<FieldReader>> EXTRACTOR_CACHE = new ClassValue<>() {
        @Override
        protected List<FieldReader> computeValue(final Class<?> type) {
            final List<FieldReader> readers = new ArrayList<>();
            Class<?> cursor = type;
            while (cursor != null && cursor != Object.class) {
                for (final Field field : cursor.getDeclaredFields()) {
                    final int kind = classifyFieldType(field.getType());
                    if (kind != 0) {
                        try {
                            field.setAccessible(true);
                            readers.add(new FieldReader(field, kind));
                        } catch (final RuntimeException ignored) {
                            // Inaccessible module field; skip cleanly and fall back to global lane.
                        }
                    }
                }
                cursor = cursor.getSuperclass();
            }
            return List.copyOf(readers);
        }
    };

    private static final ConcurrentHashMap<String, ActorMailbox> PLUGIN_MAILBOXES = new ConcurrentHashMap<>();

    private AffinitySchedulerBridge() {
    }

    /**
     * Resolves the execution lane for an arbitrary {@link Runnable} or Java lambda hidden class in
     * {@code O(1)} after first {@link ClassValue} cache population.
     */
    public static ResolvedAffinity resolveAffinity(final Runnable task) {
        Objects.requireNonNull(task, "task");
        return resolveAffinity((Object) task);
    }

    /**
     * Resolves the execution lane for any scheduled callback object ({@link Runnable},
     * {@link Consumer}, or Java lambda hidden class) in {@code O(1)} after first
     * {@link ClassValue} cache population.
     */
    public static ResolvedAffinity resolveAffinity(final @Nullable Object task) {
        if (task == null) {
            return ResolvedAffinity.GLOBAL_DEFAULT;
        }
        final List<FieldReader> readers = EXTRACTOR_CACHE.get(task.getClass());
        if (readers.isEmpty()) {
            return ResolvedAffinity.GLOBAL_DEFAULT;
        }
        Entity foundEntity = null;
        Location foundLocation = null;
        World foundWorld = null;
        int targetCount = 0;

        for (final FieldReader reader : readers) {
            final Object value;
            try {
                value = reader.field().get(task);
            } catch (final IllegalAccessException ignored) {
                continue;
            }
            if (value == null) {
                continue;
            }
            switch (reader.kind()) {
                case FieldReader.KIND_ENTITY -> {
                    final Entity e = (Entity) value;
                    if (foundEntity == null) {
                        foundEntity = e;
                        targetCount++;
                    } else if (foundEntity != e) {
                        targetCount++;
                    }
                }
                case FieldReader.KIND_LOCATION -> {
                    final Location loc = (Location) value;
                    if (loc.getWorld() == null) {
                        continue;
                    }
                    if (foundLocation == null) {
                        foundLocation = loc;
                        targetCount++;
                    } else {
                        targetCount++;
                    }
                }
                case FieldReader.KIND_BLOCK -> {
                    final Block block = (Block) value;
                    final Location loc = block.getLocation();
                    if (loc == null || loc.getWorld() == null) {
                        continue;
                    }
                    if (foundLocation == null) {
                        foundLocation = loc;
                        targetCount++;
                    } else {
                        targetCount++;
                    }
                }
                case FieldReader.KIND_CHUNK -> {
                    final Chunk chunk = (Chunk) value;
                    final World w = chunk.getWorld();
                    if (w == null) {
                        continue;
                    }
                    if (foundLocation == null) {
                        foundLocation = new Location(w, (chunk.getX() << 4) + 8, 64, (chunk.getZ() << 4) + 8);
                        targetCount++;
                    } else {
                        targetCount++;
                    }
                }
                case FieldReader.KIND_WORLD -> {
                    foundWorld = (World) value;
                }
                default -> {
                }
            }
        }

        if (targetCount > 1) {
            return new ResolvedAffinity(AffinityLane.MULTI_TARGET_ESCROW, foundEntity, foundLocation, foundWorld, targetCount);
        }
        if (foundEntity != null) {
            return new ResolvedAffinity(AffinityLane.ENTITY, foundEntity, null, foundWorld, 1);
        }
        if (foundLocation != null) {
            return new ResolvedAffinity(AffinityLane.REGION, null, foundLocation, foundLocation.getWorld(), 1);
        }
        return new ResolvedAffinity(AffinityLane.GLOBAL, null, null, foundWorld, 0);
    }

    private static int classifyFieldType(final Class<?> type) {
        if (Entity.class.isAssignableFrom(type)) {
            return FieldReader.KIND_ENTITY;
        }
        if (Location.class.isAssignableFrom(type)) {
            return FieldReader.KIND_LOCATION;
        }
        if (Block.class.isAssignableFrom(type)) {
            return FieldReader.KIND_BLOCK;
        }
        if (Chunk.class.isAssignableFrom(type)) {
            return FieldReader.KIND_CHUNK;
        }
        if (World.class.isAssignableFrom(type)) {
            return FieldReader.KIND_WORLD;
        }
        return 0;
    }

    public static ActorMailbox mailboxForPlugin(final String pluginName) {
        Objects.requireNonNull(pluginName, "pluginName");
        return PLUGIN_MAILBOXES.computeIfAbsent(pluginName, ActorMailbox::new);
    }

    public static void removePluginMailbox(final String pluginName) {
        if (pluginName != null) {
            PLUGIN_MAILBOXES.remove(pluginName);
        }
    }

    /**
     * Lock-free per-plugin serialized actor mailbox restricted strictly to non-cancellable
     * {@code void} callbacks ({@code COMPAT-04}, {@code S-003}).
     */
    public static final class ActorMailbox {
        private final String pluginName;
        private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean draining = new AtomicBoolean(false);

        ActorMailbox(final String pluginName) {
            this.pluginName = pluginName;
        }

        public String pluginName() {
            return this.pluginName;
        }

        /**
         * Enqueues a non-cancellable {@code void} callback. Rejects synchronous {@code Cancellable}
         * Bukkit events fail-closed ({@code S-003}).
         */
        public void enqueueNonCancellable(
            final Runnable callback,
            final boolean isCancellableEvent,
            final Consumer<Runnable> schedulerDispatch
        ) {
            Objects.requireNonNull(callback, "callback");
            Objects.requireNonNull(schedulerDispatch, "schedulerDispatch");
            if (isCancellableEvent) {
                throw new IllegalStateException(
                    "Synchronous Cancellable Bukkit events must NEVER be bounced onto ActorMailbox (S-003, COMPAT-04)"
                );
            }
            this.queue.add(callback);
            if (this.draining.compareAndSet(false, true)) {
                schedulerDispatch.accept(this::drainBatch);
            }
        }

        private void drainBatch() {
            try {
                Runnable next;
                while ((next = this.queue.poll()) != null) {
                    next.run();
                }
            } finally {
                this.draining.set(false);
                if (!this.queue.isEmpty() && this.draining.compareAndSet(false, true)) {
                    drainBatch();
                }
            }
        }

        public int pendingSize() {
            return this.queue.size();
        }
    }
}
