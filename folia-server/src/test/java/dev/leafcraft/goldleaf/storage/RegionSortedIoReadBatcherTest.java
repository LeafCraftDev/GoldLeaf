package dev.leafcraft.goldleaf.storage;

import ca.spottedleaf.concurrentutil.util.Priority;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionSortedIoReadBatcherTest {

    @Test
    void groupsInterleavedRegionsIntoFairFifoCoalescedBurstsWithCap() {
        final ArrayDeque<Runnable> manualQueue = new ArrayDeque<>();
        final List<String> executedOrder = new ArrayList<>();

        final RegionSortedIoReadBatcher batcher = new RegionSortedIoReadBatcher(
            new RegionSortedIoReadBatcher.Config(true, 3, 1),
            (cx, cz, task, priority) -> {
                manualQueue.addLast(task);
                return null;
            }
        );

        // First enqueue starts an active drain immediately (zero idle latency).
        batcher.enqueue(0, 0, () -> executedOrder.add("r(0,0):0"), Priority.NORMAL);
        assertEquals(1, manualQueue.size());

        // While first drain is in flight, submit interleaved reads across r(2,0), r(-1,0), r(1,0).
        batcher.enqueue(64, 0, () -> executedOrder.add("r(2,0):a"), Priority.NORMAL);
        batcher.enqueue(-32, 0, () -> executedOrder.add("r(-1,0):a"), Priority.NORMAL);
        batcher.enqueue(32, 0, () -> executedOrder.add("r(1,0):a"), Priority.NORMAL);
        batcher.enqueue(65, 0, () -> executedOrder.add("r(2,0):b"), Priority.NORMAL);
        batcher.enqueue(33, 0, () -> executedOrder.add("r(1,0):b"), Priority.NORMAL);
        batcher.enqueue(-31, 0, () -> executedOrder.add("r(-1,0):b"), Priority.NORMAL);
        batcher.enqueue(34, 0, () -> executedOrder.add("r(1,0):c"), Priority.NORMAL);
        batcher.enqueue(35, 0, () -> executedOrder.add("r(1,0):d"), Priority.NORMAL); // exceeds cap 3 -> re-queued at tail

        // Drain all scheduled bursts deterministically.
        while (!manualQueue.isEmpty()) {
            manualQueue.pollFirst().run();
        }

        // FIFO region arrival order: r(2,0) first [a,b], then r(-1,0) [a,b], then r(1,0) [a,b,c] capped at 3, then remainder r(1,0):d
        assertEquals(
            List.of(
                "r(0,0):0",
                "r(2,0):a", "r(2,0):b",
                "r(-1,0):a", "r(-1,0):b",
                "r(1,0):a", "r(1,0):b", "r(1,0):c",
                "r(1,0):d"
            ),
            executedOrder
        );
        assertEquals(9L, batcher.batchedReadsEnqueued());
        assertEquals(9L, batcher.batchedReadsExecuted());
        assertEquals(0, batcher.pendingRegions());
        assertEquals(0, batcher.activeDrains());
    }

    @Test
    void urgentPriorityPromotionDetachesQueuedReadAndExecutesExactlyOnce() {
        final ArrayDeque<Runnable> batchedQueue = new ArrayDeque<>();
        final ArrayDeque<Runnable> urgentQueue = new ArrayDeque<>();
        final AtomicInteger promotedExecCount = new AtomicInteger();
        final AtomicReference<Priority> inFlightRaisedPriority = new AtomicReference<>();

        final RegionSortedIoReadBatcher batcher = new RegionSortedIoReadBatcher(
            new RegionSortedIoReadBatcher.Config(true, 8, 1),
            (cx, cz, task, priority) -> {
                if (priority.isHigherOrEqualPriority(Priority.HIGHER)) {
                    urgentQueue.addLast(task);
                    return null;
                }
                batchedQueue.addLast(task);
                return p -> inFlightRaisedPriority.set(p);
            }
        );

        final RegionSortedIoReadBatcher.QueuedReadHandle firstHandle =
            batcher.enqueue(0, 0, () -> {}, Priority.NORMAL);
        final RegionSortedIoReadBatcher.QueuedReadHandle queuedHandle =
            batcher.enqueue(64, 0, promotedExecCount::incrementAndGet, Priority.NORMAL);

        // Promoting an already-claimed in-flight handle raises its burst priority instead of duplicating execution.
        assertFalse(firstHandle.updatePriority(Priority.HIGHEST));
        assertEquals(Priority.HIGHEST, inFlightRaisedPriority.get());

        // Promoting a still-queued handle detaches it immediately to direct dispatch.
        assertTrue(queuedHandle.updatePriority(Priority.BLOCKING));
        assertEquals(1, urgentQueue.size());
        assertEquals(1L, batcher.urgentPromotions());

        // Second promotion is a no-op (exact-once guarantee).
        assertFalse(queuedHandle.updatePriority(Priority.BLOCKING));

        // Execute both urgent and batched queues; promoted task must run exactly once.
        while (!urgentQueue.isEmpty()) {
            urgentQueue.pollFirst().run();
        }
        while (!batchedQueue.isEmpty()) {
            batchedQueue.pollFirst().run();
        }
        assertEquals(1, promotedExecCount.get());
        assertEquals(0, batcher.pendingRegions());
        assertEquals(0, batcher.activeDrains());
    }

    @Test
    void concurrentProducersAndPriorityPromotionsPreserveExactOnceExecution() throws Exception {
        final ExecutorService ioPool = Executors.newFixedThreadPool(2);
        final ExecutorService producers = Executors.newFixedThreadPool(4);
        try {
            final int totalTasks = 400;
            final CountDownLatch allDone = new CountDownLatch(totalTasks);
            final Map<Integer, AtomicInteger> execCounts = new ConcurrentHashMap<>();
            for (int i = 0; i < totalTasks; i++) {
                execCounts.put(i, new AtomicInteger());
            }

            final RegionSortedIoReadBatcher batcher = new RegionSortedIoReadBatcher(
                new RegionSortedIoReadBatcher.Config(true, 16, 2),
                (cx, cz, task, priority) -> {
                    ioPool.execute(task);
                    return null;
                }
            );

            final CountDownLatch start = new CountDownLatch(1);
            for (int p = 0; p < 4; p++) {
                final int producerId = p;
                producers.execute(() -> {
                    try {
                        start.await();
                    } catch (final InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = producerId; i < totalTasks; i += 4) {
                        final int id = i;
                        final int cx = ((id % 12) - 6) * 32 + (id & 7);
                        final int cz = (((id / 12) % 8) - 4) * 32 + ((id >> 3) & 7);
                        final RegionSortedIoReadBatcher.QueuedReadHandle h = batcher.enqueue(
                            cx,
                            cz,
                            () -> {
                                execCounts.get(id).incrementAndGet();
                                allDone.countDown();
                            },
                            Priority.NORMAL
                        );
                        if (id % 19 == 0) {
                            h.updatePriority(Priority.HIGHER);
                        }
                    }
                });
            }
            start.countDown();
            assertTrue(allDone.await(15, TimeUnit.SECONDS), "All batched and promoted tasks must complete");
            for (int i = 0; i < totalTasks; i++) {
                assertEquals(1, execCounts.get(i).get(), "Task " + i + " must execute exactly once");
            }
        } finally {
            producers.shutdownNow();
            ioPool.shutdownNow();
        }
    }

    @Test
    void detectsRotationalAndNonRotationalLinuxMountsIncludingPartitionsAndDmSlaves(@TempDir final Path tmp)
        throws IOException {
        final Path sysBlock = tmp.resolve("sys/block");
        // Rotational HDD partition /dev/sdd3 -> /sys/block/sdd/sdd3 + queue/rotational=1
        Files.createDirectories(sysBlock.resolve("sdd/queue"));
        Files.createDirectories(sysBlock.resolve("sdd/sdd3"));
        Files.writeString(sysBlock.resolve("sdd/queue/rotational"), "1\n");

        // NVMe SSD partition /dev/nvme0n1p3 -> /sys/block/nvme0n1/nvme0n1p3 + queue/rotational=0
        Files.createDirectories(sysBlock.resolve("nvme0n1/queue"));
        Files.createDirectories(sysBlock.resolve("nvme0n1/nvme0n1p3"));
        Files.writeString(sysBlock.resolve("nvme0n1/queue/rotational"), "0\n");

        // DM device /dev/dm-0 backed by rotational slave sdd3
        Files.createDirectories(sysBlock.resolve("dm-0/queue"));
        Files.createDirectories(sysBlock.resolve("dm-0/slaves/sdd3"));
        Files.writeString(sysBlock.resolve("dm-0/queue/rotational"), "0\n");

        final Path mountInfo = tmp.resolve("mountinfo");
        Files.write(
            mountInfo,
            List.of(
                "45 1 0:37 /root / rw,relatime shared:1 - btrfs /dev/nvme0n1p3 rw,ssd",
                "895 45 0:64 / /mnt/storage rw,relatime shared:392 - btrfs /dev/sdd3 rw,compress=zstd:3",
                "900 45 253:0 / /mnt/lvm\\040hdd rw,relatime - ext4 /dev/dm-0 rw"
            )
        );

        assertTrue(RegionSortedIoReadBatcher.detectRotationalLinux(
            Path.of("/mnt/storage/world/region"), mountInfo, sysBlock
        ));
        assertFalse(RegionSortedIoReadBatcher.detectRotationalLinux(
            Path.of("/home/leaf26/server/world/region"), mountInfo, sysBlock
        ));
        assertTrue(RegionSortedIoReadBatcher.detectRotationalLinux(
            Path.of("/mnt/lvm hdd/world"), mountInfo, sysBlock
        ));
        assertEquals("/dev/sdd3", RegionSortedIoReadBatcher.findMountSource(
            Path.of("/mnt/storage/sub/file.lca"),
            Files.readAllLines(mountInfo)
        ));
        assertEquals(Collections.emptyList().size(), 0);
        assertTrue(RegionSortedIoReadBatcher.resolveEnabledForPath("true", null));
        assertFalse(RegionSortedIoReadBatcher.resolveEnabledForPath("false", Path.of("/mnt/storage")));
        assertFalse(RegionSortedIoReadBatcher.resolveEnabledForPath("auto", null));
    }

    @Test
    void priorityFilterSeparatesUrgentFromBatchedPriorities() {
        assertTrue(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.NORMAL));
        assertTrue(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.LOWER));
        assertTrue(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.LOWEST));
        assertTrue(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.IDLE));

        assertFalse(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.HIGHER));
        assertFalse(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.HIGHEST));
        assertFalse(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.COMPLETING));
        assertFalse(RegionSortedIoReadBatcher.shouldBatchPriority(Priority.BLOCKING));
    }
}
