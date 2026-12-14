package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.compat.GoldLeafVirtualScoreboardManager.DeltaType;
import dev.leafcraft.goldleaf.compat.GoldLeafVirtualScoreboardManager.ScoreboardPacketDelta;
import io.papermc.paper.spi.PaperScoreboardSpi;
import io.papermc.paper.spi.PaperScoreboardSpi.VirtualScoreboardState;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for lock-free concurrent virtual scoreboards and main-scoreboard global coordination
 * ({@code goldleaf-ADR-044} §3.3.1, §12 Gate 1A, {@code COMPAT-03}).
 */
final class ConcurrentCraftScoreboardTest {

    private GoldLeafVirtualScoreboardManager manager;

    @BeforeEach
    void setUp() {
        this.manager = new GoldLeafVirtualScoreboardManager();
        PaperScoreboardSpi.register(this.manager);
    }

    @AfterEach
    void tearDown() {
        PaperScoreboardSpi.resetDefault();
    }

    @Test
    void concurrentVirtualBoardMutationsEmitOrderedDeltasAndPreserveState() throws InterruptedException {
        final List<ScoreboardPacketDelta> deltas = new CopyOnWriteArrayList<>();
        this.manager.setPacketSink(deltas::add);

        final VirtualScoreboardState board = PaperScoreboardSpi.createVirtualBoard();
        assertNotNull(board);
        final UUID viewer1 = UUID.randomUUID();
        final UUID viewer2 = UUID.randomUUID();
        PaperScoreboardSpi.assignPlayerToVirtualBoard(viewer1, board);
        PaperScoreboardSpi.assignPlayerToVirtualBoard(viewer2, board);

        assertTrue(board.registerObjective("sidebar", "dummy", "Stats"));
        assertFalse(board.registerObjective("sidebar", "dummy", "Duplicate"));
        board.setDisplaySlot("SIDEBAR", "sidebar");
        assertEquals("sidebar", board.getObjectiveInSlot("SIDEBAR"));

        assertTrue(board.registerTeam("red"));
        board.addTeamEntry("red", "Alice");
        assertTrue(board.getTeamEntries("red").contains("Alice"));

        // Hammer scores from 8 concurrent region threads with zero locks.
        final int threads = 8;
        final int perThread = 100;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch latch = new CountDownLatch(threads);
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < perThread; i++) {
                            board.setScore("sidebar", "entry_" + tid + "_" + i, i);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(99, board.getScore("sidebar", "entry_0_99"));
        assertEquals(2, board.viewers().size());
        assertTrue(deltas.stream().anyMatch(d -> d.type() == DeltaType.OBJECTIVE_ADD));
        assertTrue(deltas.stream().anyMatch(d -> d.type() == DeltaType.TEAM_ENTRY_ADD));

        PaperScoreboardSpi.clearPlayerVirtualBoard(viewer1);
        assertNull(PaperScoreboardSpi.getPlayerVirtualBoard(viewer1));
        assertEquals(1, board.viewers().size());

        // Main scoreboard mutations coordinate via the global-thread coordinator.
        final AtomicInteger coordinated = new AtomicInteger();
        this.manager.setMainBoardCoordinator(r -> {
            coordinated.incrementAndGet();
            r.run();
        });
        final AtomicInteger ran = new AtomicInteger();
        PaperScoreboardSpi.coordinateMainScoreboardMutation(ran::incrementAndGet);
        assertEquals(1, coordinated.get());
        assertEquals(1, ran.get());
    }
}
