package dev.leafcraft.goldleaf.compat.intake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Gate 3A tests for null-safe concurrent collection adapters ({@link NullSafeConcurrentMap},
 * {@link NullSafeConcurrentSet}, {@link InsertionOrderConcurrentMap}) and {@code S-003}
 * {@code Cancellable} event protection on {@link AffinitySchedulerBridge.ActorMailbox}
 * ({@code goldleaf-ADR-044} §4.1.4, §12 Gate 3A, {@code COMPAT-04}, {@code S-003}).
 */
final class NullSafeCollectionHardeningTest {

    private record NonComparableKey(String id) {
    }

    @Test
    void preservesNullKeysValuesElementsAndInsertionOrderUnderConcurrency() throws InterruptedException {
        final NullSafeConcurrentMap<String, String> map = new NullSafeConcurrentMap<>();
        assertNull(map.put(null, "nullKeyVal"));
        assertEquals("nullKeyVal", map.get(null));
        assertTrue(map.containsKey(null));
        assertNull(map.put("nullValKey", null));
        assertTrue(map.containsKey("nullValKey"));
        assertTrue(map.containsValue(null));
        assertNull(map.get("nullValKey"));

        final NullSafeConcurrentSet<String> set = new NullSafeConcurrentSet<>();
        assertTrue(set.add(null));
        assertFalse(set.add(null));
        assertTrue(set.contains(null));
        assertTrue(set.remove(null));
        assertFalse(set.contains(null));

        // InsertionOrderConcurrentMap handles non-Comparable keys & null keys while preserving exact insertion order.
        final InsertionOrderConcurrentMap<NonComparableKey, Integer> ordered = new InsertionOrderConcurrentMap<>();
        final NonComparableKey k1 = new NonComparableKey("first");
        final NonComparableKey k2 = new NonComparableKey("second");
        ordered.put(k1, 1);
        ordered.put(null, 2);
        ordered.put(k2, 3);
        final List<NonComparableKey> keys = new ArrayList<>(ordered.keySet());
        assertEquals(Arrays.asList(k1, null, k2), keys);

        // Concurrent stress: zero ConcurrentModificationException and accurate final size.
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        final CountDownLatch latch = new CountDownLatch(8);
        try {
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < 200; i++) {
                            map.put("t" + tid + "_" + i, (i % 10 == 0) ? null : "v" + i);
                            set.add("s" + tid + "_" + i);
                            ordered.put(new NonComparableKey("o" + tid + "_" + i), i);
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
        assertTrue(map.size() >= 1_600);
        assertEquals(1_600, set.size());
    }

    @Test
    void actorMailboxExecutesNonCancellableVoidCallbacksAndRejectsCancellableEvents() {
        final AffinitySchedulerBridge.ActorMailbox mailbox = AffinitySchedulerBridge.mailboxForPlugin("TestEcon");
        final AtomicInteger ran = new AtomicInteger();

        mailbox.enqueueNonCancellable(ran::incrementAndGet, false, Runnable::run);
        assertEquals(1, ran.get());

        // Synchronous Cancellable events MUST NEVER bounce onto ActorMailbox (S-003, COMPAT-04).
        assertThrows(
            IllegalStateException.class,
            () -> mailbox.enqueueNonCancellable(ran::incrementAndGet, true, Runnable::run)
        );
        assertEquals(1, ran.get());
        AffinitySchedulerBridge.removePluginMailbox("TestEcon");
    }
}
