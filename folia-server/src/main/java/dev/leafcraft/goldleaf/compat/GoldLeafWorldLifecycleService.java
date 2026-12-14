package dev.leafcraft.goldleaf.compat;

import io.papermc.paper.spi.PaperWorldLifecycleSpi;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jspecify.annotations.Nullable;

/**
 * Region-safe dynamic world lifecycle coordinator ({@code goldleaf-ADR-044} §3.3.2,
 * {@code COMPAT-03}, {@code S-002}, {@code S-004}, {@code S-005}).
 *
 * <p>Provides first-class async lifecycle APIs ({@link #createWorldAsync(WorldCreator)},
 * {@link #unloadWorldAsync(World, boolean)}) and {@code S-005}-safe synchronous
 * {@link #createWorldSync(WorldCreator)} / {@link #unloadWorldSync(World, boolean)}:</p>
 * <ul>
 *   <li>Direct synchronous calls from region tick threads fail closed ({@link IllegalStateException})
 *       rather than stalling a region loop ({@code S-005}).</li>
 *   <li>Rejects unloading the default overworld fail-closed ({@code S-004}).</li>
 *   <li>Synchronous {@code unloadWorld} returns {@code false} if resident players remain, and
 *       retires all world regions through a cooperative non-deadlocking drain loop that pumps
 *       pending global-thread continuations before flushing and closing storage handles
 *       ({@code S-002}, {@code S-004}, {@code S-005}).</li>
 * </ul>
 */
public final class GoldLeafWorldLifecycleService implements PaperWorldLifecycleSpi.Provider {

    public interface WorldRuntimeAdapter {
        boolean isRegionTickThread();

        boolean isGlobalOrStartupThread();

        boolean isDefaultOverworld(World world);

        boolean hasResidentPlayers(World world);

        CompletableFuture<Boolean> evacuatePlayersAsync(World world);

        @Nullable World createAndRegisterWorldOnGlobalThread(WorldCreator creator);

        void markWorldFencedForUnload(World world);

        boolean hasActiveRegions(World world);

        /** Pumps pending global-thread tasks needed by retiring regions so drain never deadlocks. */
        boolean pumpOneGlobalContinuation();

        void flushAndCloseStorage(World world, boolean save);

        void deregisterWorld(World world);
    }

    private static final int MAX_COOPERATIVE_DRAIN_ITERS = 100_000;
    private static final GoldLeafWorldLifecycleService GLOBAL = new GoldLeafWorldLifecycleService();

    private final Set<String> unloadingWorlds = ConcurrentHashMap.newKeySet();
    private volatile @Nullable WorldRuntimeAdapter runtimeAdapter;

    public GoldLeafWorldLifecycleService() {
    }

    public static GoldLeafWorldLifecycleService global() {
        return GLOBAL;
    }

    public void setRuntimeAdapter(final @Nullable WorldRuntimeAdapter adapter) {
        this.runtimeAdapter = adapter;
    }

    public boolean isWorldUnloading(final String worldName) {
        return worldName != null && this.unloadingWorlds.contains(worldName);
    }

    @Override
    public CompletableFuture<@Nullable World> createWorldAsync(final WorldCreator creator) {
        Objects.requireNonNull(creator, "creator");
        final WorldRuntimeAdapter adapter = this.runtimeAdapter;
        if (adapter == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("World lifecycle runtime adapter is not initialized")
            );
        }
        return CompletableFuture.supplyAsync(() -> adapter.createAndRegisterWorldOnGlobalThread(creator));
    }

    @Override
    public CompletableFuture<Boolean> unloadWorldAsync(final World world, final boolean save) {
        Objects.requireNonNull(world, "world");
        final WorldRuntimeAdapter adapter = this.runtimeAdapter;
        if (adapter == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("World lifecycle runtime adapter is not initialized")
            );
        }
        if (adapter.isDefaultOverworld(world)) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        final CompletableFuture<Boolean> evacuated = adapter.hasResidentPlayers(world)
            ? adapter.evacuatePlayersAsync(world)
            : CompletableFuture.completedFuture(Boolean.TRUE);
        return evacuated.thenApply(ok -> {
            if (!Boolean.TRUE.equals(ok) || adapter.hasResidentPlayers(world)) {
                return Boolean.FALSE;
            }
            return completeCooperativeUnload(adapter, world, save);
        });
    }

    @Override
    public @Nullable World createWorldSync(final WorldCreator creator) {
        Objects.requireNonNull(creator, "creator");
        final WorldRuntimeAdapter adapter = requireAdapter();
        if (adapter.isRegionTickThread()) {
            throw new IllegalStateException(
                "Synchronous createWorld cannot run on a region tick thread (S-005); "
                    + "use createWorldAsync or GlobalRegionScheduler"
            );
        }
        if (!adapter.isGlobalOrStartupThread()) {
            throw new IllegalStateException(
                "Synchronous createWorld requires the Global Region Thread or server startup phase"
            );
        }
        return adapter.createAndRegisterWorldOnGlobalThread(creator);
    }

    @Override
    public boolean unloadWorldSync(final World world, final boolean save) {
        Objects.requireNonNull(world, "world");
        final WorldRuntimeAdapter adapter = requireAdapter();
        if (adapter.isRegionTickThread()) {
            throw new IllegalStateException(
                "Synchronous unloadWorld cannot run on a region tick thread (S-005); "
                    + "use unloadWorldAsync or GlobalRegionScheduler"
            );
        }
        if (!adapter.isGlobalOrStartupThread()) {
            throw new IllegalStateException(
                "Synchronous unloadWorld requires the Global Region Thread or server startup phase"
            );
        }
        if (adapter.isDefaultOverworld(world)) {
            return false;
        }
        if (adapter.hasResidentPlayers(world)) {
            return false;
        }
        return completeCooperativeUnload(adapter, world, save);
    }

    private boolean completeCooperativeUnload(
        final WorldRuntimeAdapter adapter,
        final World world,
        final boolean save
    ) {
        final String worldName = world.getName();
        if (!this.unloadingWorlds.add(worldName)) {
            return false;
        }
        try {
            adapter.markWorldFencedForUnload(world);
            int iterations = 0;
            while (adapter.hasActiveRegions(world)) {
                if (++iterations > MAX_COOPERATIVE_DRAIN_ITERS) {
                    throw new IllegalStateException(
                        "Cooperative region retirement exceeded bound for world '" + worldName + "'"
                    );
                }
                final boolean pumped = adapter.pumpOneGlobalContinuation();
                if (!pumped && adapter.hasActiveRegions(world)) {
                    Thread.onSpinWait();
                }
            }
            adapter.flushAndCloseStorage(world, save);
            adapter.deregisterWorld(world);
            return true;
        } finally {
            this.unloadingWorlds.remove(worldName);
        }
    }

    private WorldRuntimeAdapter requireAdapter() {
        final WorldRuntimeAdapter adapter = this.runtimeAdapter;
        if (adapter == null) {
            throw new IllegalStateException("World lifecycle runtime adapter is not initialized");
        }
        return adapter;
    }

    public void resetForTest() {
        this.unloadingWorlds.clear();
        this.runtimeAdapter = null;
    }
}
