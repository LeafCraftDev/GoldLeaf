package dev.leafcraft.goldleaf.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCommandContinuationSpi;
import io.papermc.paper.spi.PaperCommandContinuationSpi.ContinuationResult;
import io.papermc.paper.spi.PaperCommandContinuationSpi.WaypointSnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.timers.TimerCallback;
import net.minecraft.world.level.timers.TimerQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 tests for GLF-11 concurrent state planes and SPI lifecycle: {@link TimerQueue}
 * concurrent schedule/tick/re-entrant callback safety + zero-cost {@code isEmpty()} fast path,
 * {@link CompoundTag#copy()} isolation semantics, {@link PaperCommandContinuationSpi} lifecycle
 * and {@link CommandContinuationBootstrapRegistrar} wiring
 * ({@code goldleaf-ADR-060}, {@code REQ-GL-COMPAT-009}, {@code REQ-GL-COMPAT-012}).
 */
final class Glf11CommandAndStorageParityTest {

    @AfterEach
    void tearDown() {
        CommandContinuationBootstrapRegistrar.shutdown();
    }

    @Test
    void timerQueueSupportsConcurrentScheduleTickAndReentrantSchedulingWithoutDeadlock() throws Exception {
        final TimerQueue<List<String>> queue = new TimerQueue<>();
        assertTrue(queue.isEmpty(), "Empty TimerQueue must report isEmpty() == true");

        final List<String> fired = Collections.synchronizedList(new ArrayList<>());
        final TimerCallback<List<String>> reentrantCallback = new TimerCallback<>() {
            @Override
            public void handle(final List<String> ctx, final TimerQueue<List<String>> q, final long tick) {
                ctx.add("first@" + tick);
                // Re-entrantly schedule a follow-up event during callback execution
                q.schedule("followup", tick + 5L, new TimerCallback<>() {
                    @Override
                    public void handle(final List<String> c2, final TimerQueue<List<String>> q2, final long t2) {
                        c2.add("followup@" + t2);
                    }

                    @Override
                    public com.mojang.serialization.MapCodec<? extends TimerCallback<List<String>>> codec() {
                        return null;
                    }
                });
            }

            @Override
            public com.mojang.serialization.MapCodec<? extends TimerCallback<List<String>>> codec() {
                return null;
            }
        };

        queue.schedule("first", 10L, reentrantCallback);
        assertFalse(queue.isEmpty());

        queue.tick(fired, 9L);
        assertTrue(fired.isEmpty());

        queue.tick(fired, 10L);
        assertEquals(List.of("first@10"), fired);
        assertFalse(queue.isEmpty(), "Re-entrant follow-up must keep queue non-empty");

        queue.tick(fired, 15L);
        assertEquals(List.of("first@10", "followup@15"), fired);
        assertTrue(queue.isEmpty(), "Drained TimerQueue must return to isEmpty() == true");

        // Concurrent multi-region scheduling stress check
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(4);
            final AtomicInteger counter = new AtomicInteger(0);
            for (int t = 0; t < 4; t++) {
                final int worker = t;
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 50; i++) {
                            final String id = "w" + worker + ":" + i;
                            queue.schedule(id, 100L + i, new TimerCallback<>() {
                                @Override
                                public void handle(final List<String> c, final TimerQueue<List<String>> q, final long tick) {
                                    counter.incrementAndGet();
                                }

                                @Override
                                public com.mojang.serialization.MapCodec<? extends TimerCallback<List<String>>> codec() {
                                    return null;
                                }
                            });
                        }
                    } catch (final InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            queue.tick(fired, 200L);
            assertEquals(200, counter.get());
            assertTrue(queue.isEmpty());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void bootstrapRegistrarWiresAndResetsCommandContinuationSpiCleanly() {
        PaperCommandContinuationSpi.resetDefault();
        assertNull(PaperCommandContinuationSpi.get());
        assertEquals(PaperCommandContinuationSpi.DEFAULT_NANOS_PER_TICK, PaperCommandContinuationSpi.currentNanosPerTick());

        CommandContinuationBootstrapRegistrar.register();
        assertSame(RegionSafeExecutionCoordinator.global(), PaperCommandContinuationSpi.get());
        assertTrue(PaperCommandContinuationSpi.nextChainId() > 0L);

        final ContinuationResult done = ContinuationResult.completed(true, 42);
        assertFalse(done.suspended());
        assertTrue(done.succeeded());
        assertEquals(42, done.returnValue());

        final ContinuationResult susp = ContinuationResult.suspendedResult();
        assertTrue(susp.suspended());

        final WaypointSnapshot snap = new WaypointSnapshot(UUID.randomUUID(), 1.0, 64.0, -2.0, true, "red", null);
        assertTrue(snap.transmitting());
        assertEquals("red", snap.teamName());

        CommandContinuationBootstrapRegistrar.shutdown();
        assertNull(PaperCommandContinuationSpi.get());
    }

    @Test
    void defensiveCompoundTagCopyPreventsCrossRegionMutationAliasing() {
        final CompoundTag original = new CompoundTag();
        original.putInt("sleepers", 2);
        final CompoundTag copy = original.copy();
        assertNotSame(original, copy);
        copy.putInt("sleepers", 99);
        assertEquals(2, original.getIntOr("sleepers", 0));
        assertEquals(99, copy.getIntOr("sleepers", 0));
    }
}
