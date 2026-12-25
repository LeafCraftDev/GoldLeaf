package dev.leafcraft.goldleaf.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WaveChunkArenaTest {

    @Test
    void stateTransitionsAndAbaSafeUnloadDuringSave() {
        final WaveChunkArena arena = new WaveChunkArena(64, 24);
        final int slot = arena.acquireForGpuGen(42L);
        assertTrue(slot >= 0);
        assertEquals(WaveChunkArena.STATE_GPU_GEN, arena.stateOf(slot));
        assertEquals(1, arena.activeSlots());
        assertEquals(42L, arena.chunkKeyOf(slot));

        final byte[] bufA = arena.sectionFlatBuffer(slot, 3);
        assertEquals(WaveChunkArena.FLAT_4BIT_SECTION_BYTES, bufA.length);
        assertSame(bufA, arena.sectionFlatBuffer(slot, 3), "Section buffer must be reused across accesses");

        assertTrue(arena.markLive(slot));
        assertEquals(WaveChunkArena.STATE_LIVE, arena.stateOf(slot));

        assertTrue(arena.tryBeginSave(slot));
        assertEquals(WaveChunkArena.STATE_SAVE_IN_FLIGHT, arena.stateOf(slot));

        // Unloading while save is in flight must pin the slot in STATE_UNLOADED_SAVING (S-002)
        assertTrue(arena.markUnloaded(slot));
        assertEquals(WaveChunkArena.STATE_UNLOADED_SAVING, arena.stateOf(slot));
        assertEquals(1, arena.activeSlots());
        assertEquals(1L, arena.deferredUnloadReleases());

        // Completing the save transitions STATE_UNLOADED_SAVING -> STATE_FREE
        assertTrue(arena.completeSave(slot));
        assertEquals(WaveChunkArena.STATE_FREE, arena.stateOf(slot));
        assertEquals(0, arena.activeSlots());
    }

    @Test
    void waveAllocationReusesFreedSlotsAndDetachesPastHighWaterMark() {
        final WaveChunkArena arena = new WaveChunkArena(64, 4);
        final int[] wave1 = new int[48];
        for (int i = 0; i < 48; i++) {
            wave1[i] = arena.acquireForGpuGen(i);
            assertTrue(wave1[i] >= 0);
            assertTrue(arena.markLive(wave1[i]));
        }
        assertTrue(arena.shouldDetachLongLived(), "75% occupancy must signal long-lived detach");

        // Free wave 1 -> wave 2 must reuse slots cleanly with zero exhaustion
        for (int i = 0; i < 48; i++) {
            assertTrue(arena.markUnloaded(wave1[i]));
        }
        assertEquals(0, arena.activeSlots());
        assertFalse(arena.shouldDetachLongLived());

        for (int i = 0; i < 64; i++) {
            final int slot = arena.acquireForGpuGen(1000L + i);
            assertTrue(slot >= 0);
        }
        assertEquals(64, arena.activeSlots());
        assertEquals(-1, arena.acquireForGpuGen(9999L), "Saturated arena must return -1 for heap fallback");
        assertEquals(1L, arena.exhaustionFallbacks());
    }

    @Test
    void multiWorldChunkKeysAreIsolatedAcrossDimensions() {
        final WaveChunkArena arena = new WaveChunkArena(64, 4);
        final long sharedChunkKey = 0x0000_0001_0000_0002L;
        final int owSlot = arena.acquireForGpuGen("minecraft:overworld", sharedChunkKey);
        final int netherSlot = arena.acquireForGpuGen("minecraft:the_nether", sharedChunkKey);
        assertTrue(owSlot >= 0 && netherSlot >= 0 && owSlot != netherSlot);
        assertTrue(arena.markLive(owSlot));
        assertTrue(arena.markLive(netherSlot));
        assertEquals(new WaveChunkArena.WorldChunkKey("minecraft:overworld", sharedChunkKey), arena.worldChunkKeyOf(owSlot));
        assertEquals(new WaveChunkArena.WorldChunkKey("minecraft:the_nether", sharedChunkKey), arena.worldChunkKeyOf(netherSlot));

        // Unloading Overworld (x, z) must NEVER release Nether (x, z) (S-002)
        assertTrue(arena.markUnloadedByChunkKey("minecraft:overworld", sharedChunkKey));
        assertEquals(WaveChunkArena.STATE_FREE, arena.stateOf(owSlot));
        assertEquals(WaveChunkArena.STATE_LIVE, arena.stateOf(netherSlot));
        assertEquals(1, arena.activeSlots());

        // Subsequent Overworld unload is a no-op; Nether slot unloads cleanly via its own worldId
        assertFalse(arena.markUnloadedByChunkKey("minecraft:overworld", sharedChunkKey));
        assertTrue(arena.markUnloadedByChunkKey("minecraft:the_nether", sharedChunkKey));
        assertEquals(WaveChunkArena.STATE_FREE, arena.stateOf(netherSlot));
        assertEquals(0, arena.activeSlots());
    }

    @Test
    void concurrentUnloadAndReacquirePreservesNewWorldChunkMapping() throws Exception {
        final WaveChunkArena arena = new WaveChunkArena(64, 1);
        final int iterations = 2_000;
        final java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger liveCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.ConcurrentLinkedQueue<Integer> toUnload = new java.util.concurrent.ConcurrentLinkedQueue<>();

        final Thread producer = new Thread(() -> {
            try {
                for (int i = 0; i < iterations; i++) {
                    final String world = (i & 1) == 0 ? "minecraft:overworld" : "minecraft:the_end";
                    final int slot = arena.acquireForGpuGen(world, i);
                    if (slot >= 0) {
                        assertTrue(arena.markLive(slot));
                        liveCount.incrementAndGet();
                        toUnload.add(slot);
                    }
                }
            } catch (final Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "wave-arena-producer");

        final Thread unloader = new Thread(() -> {
            try {
                while (producer.isAlive() || !toUnload.isEmpty()) {
                    final Integer slot = toUnload.poll();
                    if (slot != null) {
                        if (arena.markUnloaded(slot)) {
                            liveCount.decrementAndGet();
                        }
                    } else {
                        Thread.yield();
                    }
                }
            } catch (final Throwable t) {
                error.compareAndSet(null, t);
            }
        }, "wave-arena-unloader");

        producer.start();
        unloader.start();
        producer.join(15_000L);
        unloader.join(15_000L);
        if (error.get() != null) {
            org.junit.jupiter.api.Assertions.fail("Concurrent wave acquire/unload threw", error.get());
        }
        assertEquals(0, liveCount.get());
        assertEquals(0, arena.activeSlots());

        // Final mapping integrity check after high-churn slot reuse
        final int finalSlot = arena.acquireForGpuGen("minecraft:the_nether", 777_777L);
        assertTrue(finalSlot >= 0);
        assertTrue(arena.markLive(finalSlot));
        assertTrue(arena.markUnloadedByChunkKey("minecraft:the_nether", 777_777L));
        assertEquals(0, arena.activeSlots());
    }
}
