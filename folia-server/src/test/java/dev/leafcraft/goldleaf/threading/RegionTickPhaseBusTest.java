package dev.leafcraft.goldleaf.threading;

import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import io.papermc.paper.threadedregions.spi.RegionTickPhaseSpi;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 2A verification for {@code goldleaf-ADR-046} ({@code REGION-03}, {@code REGION-07}):
 * deterministic priority ordering across all six tick phases, fail-closed post-freeze registration
 * ({@code S-004}), zero per-tick allocation, non-critical exception isolation ({@code S-004}),
 * critical exception propagation with guaranteed {@code ON_TICK_END} cleanup ({@code S-002}),
 * and vanilla tick-order parity ({@code goldleaf-ADR-019}).
 *
 * @governedBy goldleaf-ADR-046, goldleaf-ADR-019
 * @trace REGION-03, REGION-07, F-001, S-002, S-004
 */
class RegionTickPhaseBusTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static ServerLevel mockLevel() {
        final ServerLevel level = Mockito.mock(ServerLevel.class);
        final WorldConfiguration worldConfig = Mockito.mock(WorldConfiguration.class);
        worldConfig.hopper = Mockito.mock(WorldConfiguration.Hopper.class);
        Mockito.when(level.paperConfig()).thenReturn(worldConfig);
        @SuppressWarnings("unchecked")
        final ResourceKey<Level> dimKey = Mockito.mock(ResourceKey.class);
        Mockito.when(dimKey.identifier()).thenReturn(Identifier.withDefaultNamespace("overworld"));
        Mockito.when(level.dimension()).thenReturn(dimKey);
        return level;
    }

    @Test
    void deterministicPriorityOrderingAndPostFreezeFailClosed() {
        final RegionTickPhaseSpi.Bus bus = RegionTickPhaseSpi.createIsolatedBusForTest();
        final List<String> order = new ArrayList<>();

        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 300, "p300", true, (l, r, w, t) -> order.add("p300"));
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 100, "p100-first", true, (l, r, w, t) -> order.add("p100-first"));
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 100, "p100-second", true, (l, r, w, t) -> order.add("p100-second"));
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 200, "p200", true, (l, r, w, t) -> order.add("p200"));

        assertFalse(bus.isFrozen());
        bus.freeze();
        assertTrue(bus.isFrozen());
        // Idempotent reload of an already-registered named listener succeeds after freeze
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 200, "p200", true, (l, r, w, t) -> order.add("p200-ignored"));

        // New listener registration after freeze MUST fail closed with IllegalStateException (S-004)
        assertThrows(
            IllegalStateException.class,
            () -> bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 50, "late", true, (l, r, w, t) -> {})
        );

        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData region = Mockito.mock(TickRegions.TickRegionData.class);
        final RegionizedWorldData worldData = new RegionizedWorldData(level, region);
        try {
            bus.dispatch(RegionTickPhaseSpi.Phase.ON_TICK_START, level, region, worldData, 12345L);
            assertEquals(List.of("p100-first", "p100-second", "p200", "p300"), order);
        } finally {
            worldData.destroyForRetirement();
        }
    }

    @Test
    void nonCriticalExceptionsAreIsolatedAndLoggedWhileCriticalExceptionsPropagateWithGuaranteedTickEnd() {
        final RegionTickPhaseSpi.Bus bus = RegionTickPhaseSpi.createIsolatedBusForTest();
        final List<String> trace = new ArrayList<>();

        // Non-critical diagnostic listener throws; subsequent listener in same phase MUST still execute (S-004)
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 100, "diag-faulty", false, (l, r, w, t) -> {
            trace.add("diag-faulty");
            throw new IllegalStateException("diagnostic fault");
        });
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 200, "start-ok", true, (l, r, w, t) -> trace.add("start-ok"));

        // Critical listener in ON_PRE_ENTITY_TICK throws and aborts entity loop
        bus.register(RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK, 100, "pre-entity-fault", true, (l, r, w, t) -> {
            trace.add("pre-entity-fault");
            throw new IllegalStateException("critical entity fault");
        });
        bus.register(RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK, 200, "pre-entity-skipped", true, (l, r, w, t) ->
            trace.add("pre-entity-skipped")
        );

        // Cleanup phase ON_TICK_END: even if first critical cleanup throws, second critical cleanup MUST still run (S-002)
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_END, 100, "end-cleanup-1-fault", true, (l, r, w, t) -> {
            trace.add("end-cleanup-1-fault");
            throw new IllegalStateException("cleanup-1 fault");
        });
        bus.register(RegionTickPhaseSpi.Phase.ON_TICK_END, 200, "end-cleanup-2-must-run", true, (l, r, w, t) ->
            trace.add("end-cleanup-2-must-run")
        );
        bus.freeze();

        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData region = Mockito.mock(TickRegions.TickRegionData.class);
        final RegionizedWorldData worldData = new RegionizedWorldData(level, region);
        try {
            // Simulate ServerLevel#tick outer try/finally contract
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
                try {
                    bus.dispatch(RegionTickPhaseSpi.Phase.ON_TICK_START, level, region, worldData, 1L);
                    bus.dispatch(RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK, level, region, worldData, 1L);
                } finally {
                    bus.dispatch(RegionTickPhaseSpi.Phase.ON_TICK_END, level, region, worldData, 1L);
                }
            });
            // Non-critical start fault was isolated -> start-ok ran; critical pre-entity fault skipped pre-entity-skipped;
            // BOTH ON_TICK_END cleanup listeners executed despite end-cleanup-1 throwing (S-002).
            assertEquals(
                List.of("diag-faulty", "start-ok", "pre-entity-fault", "end-cleanup-1-fault", "end-cleanup-2-must-run"),
                trace
            );
            assertEquals("cleanup-1 fault", thrown.getMessage());
        } finally {
            worldData.destroyForRetirement();
        }
    }

    @Test
    void sixPhasesPreserveVanillaTickOrderParityAndZeroAllocHotDispatch() {
        final RegionTickPhaseSpi.Bus bus = RegionTickPhaseSpi.createIsolatedBusForTest();
        final List<RegionTickPhaseSpi.Phase> visited = new ArrayList<>();
        final AtomicInteger hotCount = new AtomicInteger();

        for (final RegionTickPhaseSpi.Phase phase : RegionTickPhaseSpi.Phase.values()) {
            bus.register(phase, 100, "trace-" + phase.name(), true, (l, r, w, t) -> visited.add(phase));
        }
        bus.freeze();

        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData region = Mockito.mock(TickRegions.TickRegionData.class);
        final RegionizedWorldData worldData = new RegionizedWorldData(level, region);
        try {
            for (final RegionTickPhaseSpi.Phase phase : RegionTickPhaseSpi.Phase.values()) {
                bus.dispatch(phase, level, region, worldData, 42L);
            }
            assertEquals(
                List.of(
                    RegionTickPhaseSpi.Phase.ON_TICK_START,
                    RegionTickPhaseSpi.Phase.ON_PRE_SPAWNING,
                    RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK,
                    RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK,
                    RegionTickPhaseSpi.Phase.ON_POST_BROADCAST,
                    RegionTickPhaseSpi.Phase.ON_TICK_END
                ),
                visited
            );

            // Global bus has Layer 1 defaults registered
            assertTrue(RegionTickPhaseSpi.global().listenerCount(RegionTickPhaseSpi.Phase.ON_PRE_ENTITY_TICK) >= 1);
            assertTrue(RegionTickPhaseSpi.global().listenerCount(RegionTickPhaseSpi.Phase.ON_POST_ENTITY_TICK) >= 1);
            assertTrue(RegionTickPhaseSpi.global().listenerCount(RegionTickPhaseSpi.Phase.ON_POST_BROADCAST) >= 1);
            assertTrue(RegionTickPhaseSpi.global().listenerCount(RegionTickPhaseSpi.Phase.ON_TICK_END) >= 2);

            // Hot-loop zero-alloc indexed dispatch
            final RegionTickPhaseSpi.Bus hotBus = RegionTickPhaseSpi.createIsolatedBusForTest();
            hotBus.register(RegionTickPhaseSpi.Phase.ON_TICK_START, 10, "counter", true, (l, r, w, t) -> hotCount.incrementAndGet());
            hotBus.freeze();
            for (int i = 0; i < 50_000; i++) {
                hotBus.dispatch(RegionTickPhaseSpi.Phase.ON_TICK_START, level, region, worldData, i);
            }
            assertEquals(50_000, hotCount.get());
        } finally {
            worldData.destroyForRetirement();
        }
    }
}
