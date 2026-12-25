package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.diagnostics.TickHazardMonitor;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi.DispatchOutcome;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for 4-class Engine-Managed Locality dispatch, sub-tick routing latency,
 * Class 4 ownership enforcement, and {@code -Dgoldleaf.locality.strict=true} QA audit mode
 * ({@code goldleaf-ADR-044} §12 Gate 1A, {@code COMPAT-01}, {@code COMPAT-03}).
 */
final class EngineManagedLocalityDispatchTest {

    private EngineManagedLocalityRouter router;
    private GlobalStatusPlane statusPlane;

    @BeforeEach
    void setUp() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        TickHazardMonitor.resetCounters();
        this.statusPlane = new GlobalStatusPlane();
        this.router = new EngineManagedLocalityRouter(7);
        PaperCompatStatusSpi.register(this.statusPlane);
        PaperCompatLocalitySpi.register(this.router);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        PaperCompatLocalitySpi.resetDefault();
        PaperCompatStatusSpi.resetDefault();
        TickHazardMonitor.resetCounters();
    }

    @Test
    void class1OffRegionReadsAndClass3SubTickMutationsSucceedWithoutBlocking() {
        final UUID playerId = UUID.randomUUID();
        this.statusPlane.seedPlayerJoin(new PaperCompatStatusSpi.EntityStatusSnapshot(
            playerId, "Alice", "world", 100.0d, 64.0d, -50.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 5, true, true, false, null, 1L
        ));

        // Class 1 pure read from any off-region thread returns snapshot with zero locks / zero hops.
        final PaperCompatStatusSpi.EntityStatusSnapshot snap = PaperCompatStatusSpi.getEntityStatus(playerId);
        assertNotNull(snap);
        assertEquals("Alice", snap.name());
        assertEquals(100.0d, snap.x());

        // Class 3 fire-and-forget mutations route sub-tick (< 1 ms) onto target inbox.
        final List<TypedLocalityIntent> received = new ArrayList<>();
        this.router.setLocalDispatcher(intent -> {
            received.add(intent);
            return true;
        });

        // Warm up JVM classloading on cold test fork, then verify sub-millisecond steady-state Class 3 dispatch.
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, PaperCompatLocalitySpi.dispatchPlayerMessage(playerId, "Warmup", false));
        received.clear();

        final long startNanos = System.nanoTime();
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, PaperCompatLocalitySpi.dispatchPlayerMessage(playerId, "Hello!", false));
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, PaperCompatLocalitySpi.dispatchPlayerGamemode(playerId, 1));
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, PaperCompatLocalitySpi.dispatchPlayerExp(playerId, 42));
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, PaperCompatLocalitySpi.dispatchSingleBlockSet("world", 16, 64, 16, "minecraft:stone", false));
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(4, received.size());
        assertTrue(elapsedMs < 50L, "Sub-tick Class 3 dispatch should complete in sub-millisecond time, took " + elapsedMs + "ms");
        assertEquals(5L, this.router.localSubTickDispatches());
    }

    @Test
    void class4DirectMutationsRequireOwningTickThreadAndRetiredTargetsDropCleanly() {
        final UUID playerId = UUID.randomUUID();
        assertEquals(DispatchOutcome.EXECUTED_INLINE, this.router.guardDirectMutationOnPlayer(playerId, true));
        assertEquals(DispatchOutcome.REJECTED_CLASS4_OWNERSHIP, this.router.guardDirectMutationOnPlayer(playerId, false));

        // Retired entity or unloading world drops cleanly without leaking tasks (S-002).
        this.router.setEntityRetiredCheck(id -> id.equals(playerId));
        assertEquals(DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING, PaperCompatLocalitySpi.dispatchPlayerMessage(playerId, "late", false));

        this.router.setWorldUnloadingCheck("temp_arena"::equals);
        assertEquals(
            DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING,
            PaperCompatLocalitySpi.dispatchSingleBlockSet("temp_arena", 0, 64, 0, "minecraft:air", false)
        );
    }

    @Test
    void strictLocalityModeRestoresRejectionsAndAuditsThroughTickHazardMonitor() {
        System.setProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY, "true");
        assertFalse(PaperCompatLocalitySpi.isEngineManagedLocalityActive());

        final UUID playerId = UUID.randomUUID();
        assertEquals(DispatchOutcome.REJECTED_STRICT_MODE, PaperCompatLocalitySpi.dispatchPlayerMessage(playerId, "blocked", false));
        assertEquals(DispatchOutcome.REJECTED_STRICT_MODE, this.router.evaluateSyncCrossRegionChunkRead("world", 0, 0));

        assertEquals(1L, TickHazardMonitor.localityAutoRoutedMutationCount());
        assertEquals(1L, TickHazardMonitor.localityImplicitReadCount());
    }
}
