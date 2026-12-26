package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.papermc.paper.spi.PaperWorldLifecycleSpi;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for region-safe {@code createWorld}/{@code unloadWorld} + async lifecycle SPIs
 * and cooperative non-deadlocking region retirement drain
 * ({@code goldleaf-ADR-044} §3.3.2, §12 Gate 1A, {@code COMPAT-03}, {@code S-002}, {@code S-004},
 * {@code S-005}).
 */
final class WorldLifecycleRegionSafetyTest {

    private GoldLeafWorldLifecycleService service;

    @BeforeEach
    void setUp() {
        this.service = new GoldLeafWorldLifecycleService();
        PaperWorldLifecycleSpi.register(this.service);
    }

    @AfterEach
    void tearDown() {
        PaperWorldLifecycleSpi.resetDefault();
    }

    @Test
    void cooperativeUnloadPumpsGlobalContinuationsAndClosesStorageWithoutDeadlock() {
        final World customWorld = mock(World.class);
        when(customWorld.getName()).thenReturn("arena_1");

        final World overworld = mock(World.class);
        when(overworld.getName()).thenReturn("world");

        final AtomicInteger activeRegions = new AtomicInteger(3);
        final AtomicBoolean storageClosed = new AtomicBoolean(false);
        final AtomicBoolean deregistered = new AtomicBoolean(false);
        final AtomicBoolean onRegionThread = new AtomicBoolean(false);
        final AtomicBoolean hasPlayers = new AtomicBoolean(false);
        final Queue<Runnable> globalContinuations = new ArrayDeque<>();

        // Simulate 3 retiring regions each requiring a global-thread continuation before retiring.
        for (int i = 0; i < 3; i++) {
            globalContinuations.add(activeRegions::decrementAndGet);
        }

        this.service.setRuntimeAdapter(new GoldLeafWorldLifecycleService.WorldRuntimeAdapter() {
            @Override
            public boolean isRegionTickThread() {
                return onRegionThread.get();
            }

            @Override
            public boolean isGlobalOrStartupThread() {
                return !onRegionThread.get();
            }

            @Override
            public boolean isDefaultOverworld(final World world) {
                return "world".equals(world.getName());
            }

            @Override
            public boolean hasResidentPlayers(final World world) {
                return hasPlayers.get();
            }

            @Override
            public CompletableFuture<Boolean> evacuatePlayersAsync(final World world) {
                hasPlayers.set(false);
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }

            @Override
            public World createAndRegisterWorldOnGlobalThread(final WorldCreator creator) {
                return customWorld;
            }

            @Override
            public void markWorldFencedForUnload(final World world) {
            }

            @Override
            public boolean hasActiveRegions(final World world) {
                return activeRegions.get() > 0;
            }

            @Override
            public boolean pumpOneGlobalContinuation() {
                final Runnable next = globalContinuations.poll();
                if (next != null) {
                    next.run();
                    return true;
                }
                return false;
            }

            @Override
            public void flushAndCloseStorage(final World world, final boolean save) {
                assertEquals(0, activeRegions.get(), "All regions must retire before storage closes (S-002)");
                storageClosed.set(true);
            }

            @Override
            public void deregisterWorld(final World world) {
                deregistered.set(true);
            }
        });

        // 1. Direct sync calls from a region tick thread must fail closed (S-005).
        final WorldCreator creator = mock(WorldCreator.class);
        onRegionThread.set(true);
        assertThrows(IllegalStateException.class, () -> PaperWorldLifecycleSpi.unloadWorldSync(customWorld, true));
        assertThrows(IllegalStateException.class, () -> PaperWorldLifecycleSpi.createWorldSync(creator));

        // 2. Global-thread sync createWorld succeeds; default overworld unload rejected fail-closed.
        onRegionThread.set(false);
        assertNotNull(PaperWorldLifecycleSpi.createWorldSync(creator));
        assertFalse(PaperWorldLifecycleSpi.unloadWorldSync(overworld, true));

        // 3. Resident players cause sync unloadWorld to return false.
        hasPlayers.set(true);
        assertFalse(PaperWorldLifecycleSpi.unloadWorldSync(customWorld, true));

        // 4. Cooperative sync unload pumps global continuations, retires regions, and closes storage cleanly.
        hasPlayers.set(false);
        assertTrue(PaperWorldLifecycleSpi.unloadWorldSync(customWorld, true));
        assertTrue(storageClosed.get());
        assertTrue(deregistered.get());

        // 5. Async unload evacuates resident players and succeeds.
        hasPlayers.set(true);
        storageClosed.set(false);
        deregistered.set(false);
        assertTrue(PaperWorldLifecycleSpi.unloadWorldAsync(customWorld, true).join());
        assertTrue(storageClosed.get());
        assertTrue(deregistered.get());
    }

    @Test
    void createWorldPatchPreloadsSpawnChunkWithNonPersistentCooldownTicket() throws Exception {
        final String rel = "paper-patches/features/0027-GoldLeaf-preload-spawn-chunk-on-createWorld.patch";
        java.nio.file.Path resolved = null;
        for (java.nio.file.Path dir = java.nio.file.Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            final java.nio.file.Path direct = dir.resolve(rel);
            if (java.nio.file.Files.isRegularFile(direct)) {
                resolved = direct;
                break;
            }
            final java.nio.file.Path nested = dir.resolve("folia-server").resolve(rel);
            if (java.nio.file.Files.isRegularFile(nested)) {
                resolved = nested;
                break;
            }
        }
        assertNotNull(resolved, "Expected CraftServer createWorld preload patch (" + rel + ") under repo root");
        final String content = java.nio.file.Files.readString(resolved);
        assertTrue(content.contains("scheduleChunkLoad("), "createWorld must preload spawn chunk to ChunkStatus.FULL");
        assertTrue(content.contains("UNLOAD_COOLDOWN"), "spawn preload must use non-persistent UNLOAD_COOLDOWN ticket (S-002)");
        assertFalse(content.contains("TicketType.PORTAL"), "must not attach persistent PORTAL tickets during createWorld");
    }
}
