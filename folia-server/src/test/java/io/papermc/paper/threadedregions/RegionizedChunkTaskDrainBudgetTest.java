package io.papermc.paper.threadedregions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link RegionizedTaskQueue.RegionTaskQueueData#drainTasks(long)} soft per-tick chunk
 * task budgeting: guarantees forward progress ({@code >= 1} chunk task), caps burst draining
 * within the configured nanosecond budget, and leaves unlimited ({@code 0L}) mode intact.
 */
public final class RegionizedChunkTaskDrainBudgetTest {

    @SuppressWarnings("unchecked")
    private static void enqueueGlobalChunkTask(
        final RegionizedTaskQueue.WorldRegionTaskData worldData,
        final Runnable task
    ) throws Exception {
        final Field queueField = RegionizedTaskQueue.WorldRegionTaskData.class.getDeclaredField("globalChunkTask");
        queueField.setAccessible(true);
        final ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue<Runnable> queue =
            (ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue<Runnable>) queueField.get(worldData);
        queue.add(task);
    }

    @Test
    void chunkDrainBudgetCapsBurstWhileGuaranteeingForwardProgress() throws Exception {
        final RegionizedTaskQueue.WorldRegionTaskData worldData = new RegionizedTaskQueue.WorldRegionTaskData(null);
        final RegionizedTaskQueue.RegionTaskQueueData regionData = new RegionizedTaskQueue.RegionTaskQueueData(worldData, null);
        final AtomicInteger executed = new AtomicInteger();

        // Queue 6 slow chunk tasks (~3 ms each = ~18 ms total)
        for (int i = 0; i < 6; i++) {
            enqueueGlobalChunkTask(worldData, () -> {
                executed.incrementAndGet();
                final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3L);
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            });
        }

        // With a 5 ms budget, at least 1 task must run (forward progress), but not all 6
        regionData.drainTasks(TimeUnit.MILLISECONDS.toNanos(5L));
        final int afterBudgeted = executed.get();
        assertTrue(afterBudgeted >= 1 && afterBudgeted < 6,
            "Expected budgeted drain to execute [1..5] tasks, executed " + afterBudgeted);
        assertTrue(worldData.hasGlobalChunkTasks(), "Remaining chunk tasks must stay queued for slack/next tick");

        // With 0L (disabled budget), all remaining chunk tasks drain completely
        regionData.drainTasks(0L);
        assertEquals(6, executed.get());
        assertFalse(worldData.hasGlobalChunkTasks());
    }

    @Test
    void predictiveBudgetPacerStopsBeforeOverrunningRemainingTickHeadroom() throws Exception {
        final RegionizedTaskQueue.WorldRegionTaskData worldData = new RegionizedTaskQueue.WorldRegionTaskData(null);
        final RegionizedTaskQueue.RegionTaskQueueData regionData = new RegionizedTaskQueue.RegionTaskQueueData(worldData, null);
        final dev.leafcraft.goldleaf.scheduler.RegionChunkPacer pacer =
            new dev.leafcraft.goldleaf.scheduler.RegionChunkPacer(
                dev.leafcraft.goldleaf.scheduler.RegionChunkPacer.Config.defaults()
            );
        // Prime EWMA to ~2 ms/task
        for (int i = 0; i < 16; i++) {
            pacer.recordChunkTaskDuration(TimeUnit.MILLISECONDS.toNanos(2L));
        }

        final AtomicInteger executed = new AtomicInteger();
        for (int i = 0; i < 6; i++) {
            enqueueGlobalChunkTask(worldData, () -> {
                executed.incrementAndGet();
                final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2L);
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            });
        }

        // Simulate tick already 45 ms in (0 ms remaining headroom vs 38 ms target):
        // forward progress guarantees exactly 1 task runs, then BudgetPacer stops immediately.
        pacer.onTickStart(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(45L));
        regionData.drainTasks(TimeUnit.MILLISECONDS.toNanos(12L), pacer);
        assertEquals(1, executed.get(), "Zero headroom must run exactly 1 task for forward progress");
        assertTrue(worldData.hasGlobalChunkTasks(), "Remaining tasks must stay queued for inter-tick slack");

        // Drain the rest with disabled budget
        regionData.drainTasks(0L, pacer);
        assertEquals(6, executed.get());
        assertFalse(worldData.hasGlobalChunkTasks());
    }
}
