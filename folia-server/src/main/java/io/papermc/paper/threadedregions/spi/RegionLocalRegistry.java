package io.papermc.paper.threadedregions.spi;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Layer 1 bootstrap-frozen registry for dense-slot {@link RegionLocal} extension descriptors on
 * {@link RegionizedWorldData} ({@code goldleaf-ADR-046}, {@code REGION-01}, {@code REGION-02},
 * {@code REGION-06}).
 *
 * <p>All Layer 1 and Layer 2 per-region state owners register their {@link RegionLocal}
 * descriptors during bootstrap before {@link #freeze()} seals the slot count. Any attempt to
 * register a new descriptor after {@link #freeze()} fails closed with
 * {@link IllegalStateException} ({@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-046, ADR-115
 * @trace REGION-01, REGION-02, REGION-06, F-001, S-002, S-004
 */
public final class RegionLocalRegistry {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final RegionLocal<?>[] EMPTY_SLOTS = new RegionLocal<?>[0];
    private static final Object[] EMPTY_EXTENSIONS = new Object[0];
    private static final RegionLocalRegistry GLOBAL = new RegionLocalRegistry(true);

    private final boolean autoLoadRegistrars;
    private final Object lock = new Object();
    private final List<RegionLocal<?>> slotList = new ArrayList<>();
    private final Map<String, RegionLocal<?>> byName = new HashMap<>();
    private volatile RegionLocal<?>[] snapshot = EMPTY_SLOTS;
    private volatile boolean registrarsLoaded;
    private volatile boolean frozen;

    private RegionLocalRegistry(final boolean autoLoadRegistrars) {
        this.autoLoadRegistrars = autoLoadRegistrars;
    }

    /**
     * Returns the process-wide global registry used by {@link RegionizedWorldData}.
     *
     * @return the global {@link RegionLocalRegistry} instance
     */
    public static RegionLocalRegistry global() {
        return GLOBAL;
    }

    /**
     * Creates an isolated, unfrozen registry instance for deterministic unit tests without
     * mutating or freezing {@link #global()}.
     *
     * @return a fresh isolated {@link RegionLocalRegistry} instance
     */
    public static RegionLocalRegistry createIsolatedForTest() {
        return new RegionLocalRegistry(false);
    }

    /**
     * Ensures Layer 1 {@link PaperRegionLocals} and any {@link ServiceLoader}-declared
     * {@link RegionLocalRegistrar} implementations have registered their slots on this registry.
     */
    public void ensureRegistrarsLoaded() {
        if (!this.autoLoadRegistrars || this.registrarsLoaded) {
            return;
        }
        synchronized (this.lock) {
            if (this.registrarsLoaded) {
                return;
            }
            this.registrarsLoaded = true;
            PaperRegionLocals.ensureRegistered();
            for (final RegionLocalRegistrar registrar : ServiceLoader.load(
                RegionLocalRegistrar.class,
                RegionLocalRegistry.class.getClassLoader()
            )) {
                registrar.register(this);
            }
        }
    }

    public static <T> RegionLocal<T> register(
        final String name,
        final Function<RegionizedWorldData, T> factory,
        final RegionLocal.MergePolicy mergePolicy,
        final RegionLocal.MergeHandler<T> onMerge,
        final RegionLocal.SplitPolicy splitPolicy,
        final RegionLocal.SplitHandler<T> onSplit,
        final Consumer<T> onReset,
        final Consumer<T> onDestroy
    ) {
        return GLOBAL.registerSlot(name, false, factory, mergePolicy, onMerge, splitPolicy, onSplit, onReset, null, onDestroy);
    }

    public static <T> RegionLocal<T> register(
        final String name,
        final Function<RegionizedWorldData, T> factory,
        final RegionLocal.MergePolicy mergePolicy,
        final RegionLocal.MergeHandler<T> onMerge,
        final RegionLocal.SplitPolicy splitPolicy,
        final RegionLocal.SplitHandler<T> onSplit,
        final Consumer<T> onReset,
        final @Nullable Consumer<T> onRebind,
        final Consumer<T> onDestroy
    ) {
        return GLOBAL.registerSlot(name, false, factory, mergePolicy, onMerge, splitPolicy, onSplit, onReset, onRebind, onDestroy);
    }

    public static <T> RegionLocal<T> registerLazy(
        final String name,
        final RegionLocal.MergePolicy mergePolicy,
        final RegionLocal.MergeHandler<T> onMerge,
        final RegionLocal.SplitPolicy splitPolicy,
        final RegionLocal.SplitHandler<T> onSplit,
        final Consumer<T> onReset,
        final Consumer<T> onDestroy
    ) {
        return GLOBAL.registerSlot(name, true, ignored -> null, mergePolicy, onMerge, splitPolicy, onSplit, onReset, null, onDestroy);
    }

    public <T> RegionLocal<T> registerSlot(
        final String name,
        final boolean lazy,
        final Function<RegionizedWorldData, @Nullable T> factory,
        final RegionLocal.MergePolicy mergePolicy,
        final RegionLocal.MergeHandler<T> onMerge,
        final RegionLocal.SplitPolicy splitPolicy,
        final RegionLocal.SplitHandler<T> onSplit,
        final Consumer<T> onReset,
        final @Nullable Consumer<T> onRebind,
        final Consumer<T> onDestroy
    ) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("RegionLocal name must not be blank");
        }
        synchronized (this.lock) {
            if (this.frozen) {
                throw new IllegalStateException(
                    "RegionLocalRegistry is frozen; cannot register RegionLocal '" + name + "' after bootstrap"
                );
            }
            if (this.byName.containsKey(name)) {
                throw new IllegalStateException("Duplicate RegionLocal registration for name '" + name + "'");
            }
            final int slotId = this.slotList.size();
            final RegionLocal<T> local = new RegionLocal<>(
                slotId,
                name,
                lazy,
                factory,
                mergePolicy,
                onMerge,
                splitPolicy,
                onSplit,
                onReset,
                onRebind,
                onDestroy
            );
            this.slotList.add(local);
            this.byName.put(name, local);
            this.snapshot = this.slotList.toArray(EMPTY_SLOTS);
            return local;
        }
    }

    /**
     * Freezes the global registry at the end of server bootstrap ({@code REGION-01}).
     * Idempotent once frozen; subsequent calls to {@link #register} fail closed with
     * {@link IllegalStateException} ({@code S-004}).
     */
    public static void freeze() {
        GLOBAL.freezeRegistry();
    }

    public void freezeRegistry() {
        this.ensureRegistrarsLoaded();
        synchronized (this.lock) {
            if (this.frozen) {
                return;
            }
            this.snapshot = this.slotList.toArray(EMPTY_SLOTS);
            this.frozen = true;
        }
    }

    public static boolean isFrozen() {
        return GLOBAL.isRegistryFrozen();
    }

    public boolean isRegistryFrozen() {
        return this.frozen;
    }

    public static int slotCount() {
        return GLOBAL.getSlotCount();
    }

    public int getSlotCount() {
        return this.snapshot.length;
    }

    public @Nullable RegionLocal<?> findByName(final String name) {
        synchronized (this.lock) {
            return this.byName.get(name);
        }
    }

    /**
     * Allocates and populates the dense {@code paper$extensions} array for a newly constructed
     * {@link RegionizedWorldData}.
     *
     * @param worldData newly constructed region world data
     * @return dense per-region extension array
     */
    public static Object[] allocateExtensions(final RegionizedWorldData worldData) {
        return GLOBAL.allocateExtensionsFor(worldData);
    }

    public Object[] allocateExtensionsFor(final RegionizedWorldData worldData) {
        this.ensureRegistrarsLoaded();
        final RegionLocal<?>[] slots = this.snapshot;
        if (slots.length == 0) {
            return EMPTY_EXTENSIONS;
        }
        final Object[] extensions = new Object[slots.length];
        for (int i = 0; i < slots.length; i++) {
            final RegionLocal<?> slot = slots[i];
            if (!slot.lazy) {
                final Object value = slot.factory.apply(worldData);
                if (value == null) {
                    throw new IllegalStateException(
                        "Non-lazy RegionLocal '" + slot.name + "' factory returned null"
                    );
                }
                extensions[i] = value;
            }
        }
        return extensions;
    }

    public static void onMerge(
        final RegionizedWorldData from,
        final RegionizedWorldData into,
        final long fromTickOffset,
        final long fromRedstoneTimeOffset
    ) {
        GLOBAL.dispatchMerge(from, into, fromTickOffset, fromRedstoneTimeOffset);
    }

    @SuppressWarnings("unchecked")
    public void dispatchMerge(
        final RegionizedWorldData from,
        final RegionizedWorldData into,
        final long fromTickOffset,
        final long fromRedstoneTimeOffset
    ) {
        final RegionLocal<?>[] slots = this.snapshot;
        final Object[] fromExt = from.paper$extensions;
        final Object[] intoExt = into.paper$extensions;
        final int len = Math.min(slots.length, Math.min(fromExt.length, intoExt.length));
        for (int i = 0; i < len; i++) {
            final RegionLocal<Object> slot = (RegionLocal<Object>) slots[i];
            slot.onMerge.onMerge(
                slot,
                from,
                fromExt[i],
                into,
                intoExt[i],
                fromTickOffset,
                fromRedstoneTimeOffset
            );
        }
    }

    public static void onSplit(
        final RegionizedWorldData from,
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData,
        final ReferenceOpenHashSet<RegionizedWorldData> dataSet
    ) {
        GLOBAL.dispatchSplit(from, chunkToRegionShift, regionToData, dataSet);
    }

    @SuppressWarnings("unchecked")
    public void dispatchSplit(
        final RegionizedWorldData from,
        final int chunkToRegionShift,
        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData,
        final ReferenceOpenHashSet<RegionizedWorldData> dataSet
    ) {
        final RegionLocal<?>[] slots = this.snapshot;
        final Object[] fromExt = from.paper$extensions;
        final int len = Math.min(slots.length, fromExt.length);
        for (int i = 0; i < len; i++) {
            final RegionLocal<Object> slot = (RegionLocal<Object>) slots[i];
            slot.onSplit.onSplit(slot, from, fromExt[i], chunkToRegionShift, regionToData, dataSet);
        }
    }

    public static void onReset(final RegionizedWorldData worldData) {
        GLOBAL.dispatchReset(worldData);
    }

    @SuppressWarnings("unchecked")
    public void dispatchReset(final RegionizedWorldData worldData) {
        final RegionLocal<?>[] slots = this.snapshot;
        final Object[] ext = worldData.paper$extensions;
        final int len = Math.min(slots.length, ext.length);
        Throwable firstError = null;
        for (int i = 0; i < len; i++) {
            final RegionLocal<Object> slot = (RegionLocal<Object>) slots[i];
            final Object value = ext[i];
            if (value == null) {
                continue;
            }
            if (slot.lazy) {
                ext[i] = null;
            }
            try {
                slot.onReset.accept(value);
            } catch (final Throwable t) {
                LOGGER.warn("RegionLocal '{}' onReset failed", slot.name, t);
                if (firstError == null) {
                    firstError = t;
                } else {
                    firstError.addSuppressed(t);
                }
            }
        }
        if (firstError != null) {
            rethrowUnchecked(firstError);
        }
    }

    public static void onRebind(final RegionizedWorldData worldData) {
        GLOBAL.dispatchRebind(worldData);
    }

    @SuppressWarnings("unchecked")
    public void dispatchRebind(final RegionizedWorldData worldData) {
        final RegionLocal<?>[] slots = this.snapshot;
        final Object[] ext = worldData.paper$extensions;
        final int len = Math.min(slots.length, ext.length);
        for (int i = 0; i < len; i++) {
            final RegionLocal<Object> slot = (RegionLocal<Object>) slots[i];
            final Object value = ext[i];
            if (value != null) {
                slot.onRebind.accept(value);
            }
        }
    }

    public static void onDestroy(final RegionizedWorldData worldData) {
        GLOBAL.dispatchDestroy(worldData);
    }

    @SuppressWarnings("unchecked")
    public void dispatchDestroy(final RegionizedWorldData worldData) {
        final RegionLocal<?>[] slots = this.snapshot;
        final Object[] ext = worldData.paper$extensions;
        final int len = Math.min(slots.length, ext.length);
        Throwable firstError = null;
        for (int i = 0; i < len; i++) {
            final RegionLocal<Object> slot = (RegionLocal<Object>) slots[i];
            final Object value = ext[i];
            if (value == null) {
                continue;
            }
            // Clear before invoking onDestroy for idempotent double-destroy safety (S-002).
            ext[i] = null;
            try {
                slot.onDestroy.accept(value);
            } catch (final Throwable t) {
                LOGGER.warn("RegionLocal '{}' onDestroy failed", slot.name, t);
                if (firstError == null) {
                    firstError = t;
                } else {
                    firstError.addSuppressed(t);
                }
            }
        }
        if (firstError != null) {
            rethrowUnchecked(firstError);
        }
    }

    private static void rethrowUnchecked(final Throwable t) {
        if (t instanceof RuntimeException rt) {
            throw rt;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new IllegalStateException("RegionLocal lifecycle hook failed", t);
    }
}
