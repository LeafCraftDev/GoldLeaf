package dev.leafcraft.goldleaf.compute;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.worldgen.OpenClFailureCircuitBreaker;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 2A parity, safety, lifecycle, and FFM boundary suite for {@link NativeComputeRing}
 * ({@code goldleaf-ADR-049}, {@code TICKLESS-05..07}).
 *
 * @governedBy goldleaf-ADR-049, goldleaf-ADR-045, goldleaf-ADR-027, goldleaf-ADR-028, ADR-115
 * @trace TICKLESS-05, TICKLESS-06, TICKLESS-07, S-001, S-002, S-004, S-005, F-001
 */
public final class NativeComputeRingParityTest {

    private static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @AfterEach
    void tearDown() {
        NativeComputeRing.shutdownAll();
        QsbrReclaimer.drainQuiescentForTests();
    }

    @Test
    void singleDoorbellMultiOpcodeWaveMatchesDirectReferenceBitExactly() throws IOException {
        assumeTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available for Gate 2A parity");
        assertEquals(5, GoldLeafNativeBridge.EXPECTED_ABI_VERSION);
        assertEquals(GoldLeafNativeBridge.EXPECTED_ABI_VERSION, GoldLeafNativeBridge.abiVersion());

        try (Arena arena = Arena.ofConfined();
             NativeComputeRing ring = new NativeComputeRing(32, 32);
             K4PathMlpModel k4Model = K4PathMlpModel.loadBundled()) {

            /* 1. Tracker delta fixture */
            final int nTracker = 4;
            final MemorySegment trackerIn = arena.allocate((long) nTracker * 64L, 64L);
            final MemorySegment trackerOutRing = arena.allocate(nTracker, 64L);
            final MemorySegment trackerOutRef = arena.allocate(nTracker, 64L);
            trackerIn.fill((byte) 0);
            trackerOutRing.fill((byte) 0);
            trackerOutRef.fill((byte) 0);
            trackerIn.set(DOUBLE_LE, 0L, 12.25);
            trackerIn.set(DOUBLE_LE, 24L, 12.0);
            trackerIn.set(FLOAT_LE, 64L + 48L, 33.0f);
            trackerIn.set(FLOAT_LE, 128L + 56L, 90.0f);
            RegionEntityTrackerSlab.evaluateJavaReference(trackerIn, trackerOutRef, nTracker);

            /* 2. K4 INT8 MLP fixture */
            final int nK4 = 3;
            final byte[] xArr = new byte[nK4 * k4Model.dIn()];
            for (int i = 0; i < xArr.length; i++) {
                xArr[i] = (byte) ((i * 11) - 55);
            }
            final int[] refLogits = new int[nK4 * k4Model.dOut()];
            final int[] refPacked = new int[nK4];
            k4Model.evalJava(xArr, nK4, refLogits, refPacked);

            final MemorySegment k4XSeg = arena.allocate(xArr.length, 64L);
            MemorySegment.copy(xArr, 0, k4XSeg, ValueLayout.JAVA_BYTE, 0L, xArr.length);
            final MemorySegment k4LogitsRing = arena.allocate((long) refLogits.length * 4L, 64L);
            final MemorySegment k4PackedRing = arena.allocate((long) refPacked.length * 4L, 64L);
            k4LogitsRing.fill((byte) 0);
            k4PackedRing.fill((byte) 0);

            /* 3. Shared GlSparseVoxelGrid fixture (floor at secY=3, air at secY=4) */
            final int tableSize = 16;
            final int tableMask = tableSize - 1;
            final MemorySegment keysSeg = arena.allocate((long) tableSize * 8L, 64L);
            final MemorySegment descsSeg = arena.allocate((long) tableSize * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L);
            descsSeg.fill((byte) 0);
            for (int i = 0; i < tableSize; i++) {
                keysSeg.set(LONG_LE, (long) i * 8L, GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY);
            }
            insertUniformSection(keysSeg, descsSeg, tableMask, 0, 3, 0, (byte) 0x1); // GL_VOXEL_SOLID_FULL
            insertUniformSection(keysSeg, descsSeg, tableMask, 0, 4, 0, (byte) 0x0); // AIR
            final MemorySegment sparseGridSeg = arena.allocate(GoldLeafNativeBridge.GL_SPARSE_VOXEL_GRID_BYTES, 64L);
            sparseGridSeg.set(LONG_LE, 0L, keysSeg.address());
            sparseGridSeg.set(LONG_LE, 8L, descsSeg.address());
            sparseGridSeg.set(INT_LE, 16L, tableMask);
            sparseGridSeg.set(INT_LE, 20L, 0);

            /* 3a. Mob step fixture */
            final MemorySegment mobIn = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_MOB_IN_BYTES, 64L);
            final MemorySegment mobOutRing = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_MOB_OUT_BYTES, 64L);
            final MemorySegment mobOutRef = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_MOB_OUT_BYTES, 64L);
            mobIn.fill((byte) 0);
            mobIn.set(DOUBLE_LE, 0L, 4.5);
            mobIn.set(DOUBLE_LE, 8L, 64.0);
            mobIn.set(DOUBLE_LE, 16L, 4.5);
            mobIn.set(FLOAT_LE, 44L, 0.6f);
            mobIn.set(FLOAT_LE, 48L, 1.8f);
            mobIn.set(FLOAT_LE, 52L, 0.25f);
            mobIn.set(FLOAT_LE, 56L, 16.0f);
            mobIn.set(INT_LE, 72L, 7);
            mobIn.set(INT_LE, 84L, GoldLeafNativeBridge.GL_MOB_FLAG_ON_GROUND);
            mobIn.set(INT_LE, 88L, 0xCAFE);
            assertEquals(
                GoldLeafNativeBridge.GL_OK,
                GoldLeafNativeBridge.parallelMobStepRange(mobIn, mobOutRef, 0, 1, null, 0, sparseGridSeg, -64, 320, 0)
            );

            /* 3b. Kinematic step fixture */
            final MemorySegment kinIn = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_IN_BYTES, 64L);
            final MemorySegment kinOutRing = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_OUT_BYTES, 64L);
            final MemorySegment kinOutRef = arena.allocate(GoldLeafNativeBridge.GL_PARALLEL_KINEMATIC_OUT_BYTES, 64L);
            kinIn.fill((byte) 0);
            kinIn.set(DOUBLE_LE, 0L, 5.5);
            kinIn.set(DOUBLE_LE, 8L, 64.5);
            kinIn.set(DOUBLE_LE, 16L, 5.5);
            kinIn.set(FLOAT_LE, 36L, 0.25f);
            kinIn.set(FLOAT_LE, 40L, 0.25f);
            kinIn.set(FLOAT_LE, 44L, 0.04f);
            kinIn.set(FLOAT_LE, 48L, 0.98f);
            kinIn.set(INT_LE, 52L, GoldLeafNativeBridge.GL_KIN_KIND_ITEM);
            assertEquals(
                GoldLeafNativeBridge.GL_OK,
                GoldLeafNativeBridge.parallelKinematicStepRange(kinIn, kinOutRef, 0, 1, null, 0, sparseGridSeg, -64, 320)
            );

            /* 3c. Sparse voxel A* fixture */
            final int strideNodes = 64;
            final MemorySegment pathReq = arena.allocate(GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES, 64L);
            final MemorySegment pathResRing = arena.allocate(GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES, 64L);
            final MemorySegment pathResRef = arena.allocate(GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES, 64L);
            final MemorySegment pathXyzRing = arena.allocate((long) strideNodes * 12L, 64L);
            final MemorySegment pathXyzRef = arena.allocate((long) strideNodes * 12L, 64L);
            pathReq.fill((byte) 0);
            pathReq.set(INT_LE, 0L, 2);
            pathReq.set(INT_LE, 4L, 64);
            pathReq.set(INT_LE, 8L, 2);
            pathReq.set(INT_LE, 12L, 6);
            pathReq.set(INT_LE, 16L, 64);
            pathReq.set(INT_LE, 20L, 2);
            pathReq.set(FLOAT_LE, 24L, 0.6f);
            pathReq.set(FLOAT_LE, 28L, 1.8f);
            pathReq.set(INT_LE, 32L, 3);
            pathReq.set(INT_LE, 36L, 128);
            pathReq.set(INT_LE, 40L, 1);
            pathReq.set(INT_LE, 44L, strideNodes);
            assertEquals(
                GoldLeafNativeBridge.GL_OK,
                GoldLeafNativeBridge.sparseVoxelAStarWalkRange(sparseGridSeg, -64, 320, pathReq, pathResRef, pathXyzRef, strideNodes, 0, 1)
            );

            /* 3d. EntityComputeSlab K1/K2/K3 fixture */
            try (EntityComputeSlab slabRing = new EntityComputeSlab(64, false);
                 EntityComputeSlab slabRef = new EntityComputeSlab(64, false)) {
                final int modeFlags = EntityComputeSlab.packModeFlags(
                    EntityComputeSlab.MODE_K2 | EntityComputeSlab.MODE_K3, 24
                );
                for (EntityComputeSlab slab : new EntityComputeSlab[] {slabRing, slabRef}) {
                    slab.writeEntity(0, 0, 10.0f, 64.9f, 10.0f, 0.3f, 0.9f, 0.3f, 64.0f * 64.0f, EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
                    slab.writeEntity(0, 1, 10.2f, 64.9f, 10.0f, 0.3f, 0.9f, 0.3f, 64.0f * 64.0f, EntityComputeSlab.FLAG_PUSHABLE | EntityComputeSlab.FLAG_SIMPLE_PUSHABLE);
                    slab.writePlayer(0, 2, 0, 15.0f, 64.0f, 10.0f);
                }
                slabRef.evalJavaReference(0, 2, 1, 0, modeFlags);

                final MemorySegment slabOutRing = arena.allocate(slabRing.outBytes(), 64L);
                slabOutRing.fill((byte) 0);

                /* Enqueue ALL 7 SQEs into ONE single-doorbell wave! */
                final long doorbellsBefore = NativeComputeRing.totalDoorbells();
                assertTrue(ring.enqueueNop(100L, 1));
                assertTrue(ring.enqueueTrackerDelta(101L, trackerIn, trackerOutRing, nTracker));
                assertTrue(ring.enqueueK4Int8Infer(102L, k4XSeg, k4LogitsRing, k4PackedRing, k4Model.nativeModelDesc80(), nK4));
                assertTrue(ring.enqueueMobStep(103L, mobIn, mobOutRing, 0, 1, null, 0, sparseGridSeg, -64, 320, 0));
                assertTrue(ring.enqueueKinematicStep(104L, kinIn, kinOutRing, 0, 1, null, 0, sparseGridSeg, -64, 320));
                assertTrue(ring.enqueueSparseVoxelAStar(105L, sparseGridSeg, -64, 320, pathReq, pathResRing, pathXyzRing, strideNodes, 0, 1));
                assertTrue(ring.enqueueSlabEvalK1K2K3(
                    106L,
                    slabRing.inSegment(0),
                    slabOutRing,
                    64, 2, 0, 2, 1, 0, modeFlags, null, null, 0, null
                ));
                assertEquals(7, ring.pendingSqeCount());

                assertEquals(GoldLeafNativeBridge.GL_OK, ring.submit());
                assertEquals(doorbellsBefore + 1L, NativeComputeRing.totalDoorbells(), "all 7 SQEs must cross FFM via 1 doorbell");

                final List<Long> seenTags = new ArrayList<>();
                final int drained = ring.drainCompletions((userData, status, resultCount) -> {
                    seenTags.add(userData);
                    assertEquals(GoldLeafNativeBridge.GL_OK, status, "CQE userData=" + userData);
                });
                assertEquals(7, drained);
                assertEquals(List.of(100L, 101L, 102L, 103L, 104L, 105L, 106L), seenTags);
                assertEquals(0, ring.unreadCqeCount());

                /* Assert bit-exact output parity for every opcode! */
                assertArrayEquals(
                    trackerOutRef.toArray(ValueLayout.JAVA_BYTE),
                    trackerOutRing.toArray(ValueLayout.JAVA_BYTE),
                    "GL_OP_TRACKER_DELTA bit-exact parity"
                );
                assertArrayEquals(refLogits, k4LogitsRing.toArray(INT_LE), "GL_OP_K4_INT8_INFER logits parity");
                assertArrayEquals(refPacked, k4PackedRing.toArray(INT_LE), "GL_OP_K4_INT8_INFER packed parity");
                assertArrayEquals(
                    mobOutRef.toArray(ValueLayout.JAVA_BYTE),
                    mobOutRing.toArray(ValueLayout.JAVA_BYTE),
                    "GL_OP_MOB_STEP bit-exact parity"
                );
                assertArrayEquals(
                    kinOutRef.toArray(ValueLayout.JAVA_BYTE),
                    kinOutRing.toArray(ValueLayout.JAVA_BYTE),
                    "GL_OP_KINEMATIC_STEP bit-exact parity"
                );
                assertArrayEquals(
                    pathResRef.toArray(ValueLayout.JAVA_BYTE),
                    pathResRing.toArray(ValueLayout.JAVA_BYTE),
                    "GL_OP_VOXEL_ASTAR result parity"
                );
                final int pathLen = pathResRef.get(INT_LE, 4L);
                assertTrue(pathLen > 0);
                for (int i = 0; i < pathLen * 3; i++) {
                    assertEquals(pathXyzRef.get(INT_LE, (long) i * 4L), pathXyzRing.get(INT_LE, (long) i * 4L));
                }

                /* Also verify EntityComputeSlab.evalCpu end-to-end through NativeComputeRing matches Java reference! */
                assertTrue(slabRing.evalCpu(0, 2, 1, 0, modeFlags, null, false));
                assertEquals(slabRef.readOutPushDx(0, 0), slabRing.readOutPushDx(0, 0), 1e-6f);
                assertEquals(slabRef.readOutPushDz(0, 0), slabRing.readOutPushDz(0, 0), 1e-6f);
                assertEquals(slabRef.readOutNearestPlayerDist2(0, 0), slabRing.readOutNearestPlayerDist2(0, 0), 1e-4f);
            }
        }
    }

    @Test
    void failClosedPerCqeUnknownOpcodeAbiMismatchAndCqFull() {
        assumeTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available");

        try (NativeComputeRing ring = new NativeComputeRing(4, 4)) {
            final long failedBefore = NativeComputeRing.totalFailedCqes();

            /* Unknown opcode fails closed per-CQE without aborting valid sibling SQEs (S-004). */
            assertTrue(ring.enqueueNop(1L, 3));
            assertTrue(ring.enqueueRawSqe(0x99, 0, 0, 2L, 0L, 0L, 0L, 0L, 0L, 0L));
            assertTrue(ring.enqueueNop(3L, 5));
            assertEquals(GoldLeafNativeBridge.GL_OK, ring.submit());

            final NativeComputeRing.CqeResult cqe = new NativeComputeRing.CqeResult();
            assertTrue(ring.pollNextCqe(cqe));
            assertEquals(1L, cqe.userData);
            assertEquals(GoldLeafNativeBridge.GL_OK, cqe.status);

            assertTrue(ring.pollNextCqe(cqe));
            assertEquals(2L, cqe.userData);
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, cqe.status);

            assertTrue(ring.pollNextCqe(cqe));
            assertEquals(3L, cqe.userData);
            assertEquals(GoldLeafNativeBridge.GL_OK, cqe.status);
            assertFalse(ring.pollNextCqe(cqe));
            assertTrue(NativeComputeRing.totalFailedCqes() > failedBefore);

            /* CQ-full fails closed with GL_ERR_OUTPUT_TOO_SMALL and rolls back localSqTail cleanly. */
            for (int i = 0; i < 4; i++) {
                assertTrue(ring.enqueueNop(10L + i, 1));
            }
            assertEquals(GoldLeafNativeBridge.GL_OK, ring.submit());
            assertEquals(4, ring.unreadCqeCount());
            assertTrue(ring.enqueueNop(99L, 1));
            assertEquals(GoldLeafNativeBridge.GL_ERR_OUTPUT_TOO_SMALL, ring.submit());
            assertEquals(0, ring.pendingSqeCount(), "failed doorbell must roll back producer cursor");
            assertEquals(4, ring.drainCompletions(null));

            /* Corrupted ABI version in ring header fails closed with GL_ERR_INVALID_ARG (TICKLESS-07). */
            ring.headerSegment().set(INT_LE, NativeComputeRing.RING_OFF_ABI_VERSION, 2);
            assertTrue(ring.enqueueNop(200L, 1));
            assertEquals(GoldLeafNativeBridge.GL_ERR_INVALID_ARG, ring.submit());
            ring.headerSegment().set(INT_LE, NativeComputeRing.RING_OFF_ABI_VERSION, GoldLeafNativeBridge.EXPECTED_ABI_VERSION);
            assertTrue(ring.enqueueNop(201L, 1));
            assertEquals(GoldLeafNativeBridge.GL_OK, ring.submitSingleAndPollStatus());
        }
    }

    @Test
    void qsbrSyncOnlineFrameAndAsyncWaveDeferredRetirementPreventUaf() {
        assumeTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available");

        /* 1. Sync submit balances re-entrant QsbrReclaimer online frame when offline or nested online. */
        assertFalse(QsbrReclaimer.isCurrentThreadOnline());
        try (NativeComputeRing ring = new NativeComputeRing(8, 8)) {
            assertTrue(ring.enqueueNop(1L, 1));
            assertEquals(GoldLeafNativeBridge.GL_OK, ring.submitSingleAndPollStatus());
            assertFalse(QsbrReclaimer.isCurrentThreadOnline(), "must exit QSBR online frame after sync submit");

            QsbrReclaimer.enterOnline();
            try {
                assertTrue(QsbrReclaimer.isCurrentThreadOnline());
                assertTrue(ring.enqueueNop(2L, 1));
                assertEquals(GoldLeafNativeBridge.GL_OK, ring.submitSingleAndPollStatus());
                assertTrue(QsbrReclaimer.isCurrentThreadOnline(), "nested online frame must remain active");
            } finally {
                QsbrReclaimer.exitToQuiescent();
            }
            assertFalse(QsbrReclaimer.isCurrentThreadOnline());
        }

        /* 2. Closing a ring while an async GPU/NPU wave lease is active defers free via QSBR (DSN-2, S-002). */
        NativeComputeRing.shutdownAll();
        QsbrReclaimer.drainQuiescentForTests();
        final long liveBefore = NativeOffHeapAllocator.liveAllocatedBytes();
        final long deferredBefore = NativeComputeRing.totalQsbrDeferredRetirements();

        final NativeComputeRing asyncRing = new NativeComputeRing(8, 8);
        final NativeComputeRing.AsyncWaveLease lease = asyncRing.pinAsyncWave();
        assertEquals(1, asyncRing.inFlightAsyncLeaseCount());
        assertFalse(lease.isReleased());

        /* Close ring while lease is still active (simulating region merge/split mid-async-wave). */
        asyncRing.close();
        assertTrue(asyncRing.isClosed());
        assertEquals(deferredBefore + 1L, NativeComputeRing.totalQsbrDeferredRetirements());
        assertTrue(NativeOffHeapAllocator.liveAllocatedBytes() > liveBefore, "block must stay alive while async lease pinned");

        /* Release lease and advance QSBR epochs -> block is reclaimed deterministically! */
        lease.close();
        assertTrue(lease.isReleased());
        assertEquals(0, asyncRing.inFlightAsyncLeaseCount());
        QsbrReclaimer.drainQuiescentForTests();
        NativeComputeRing.shutdownAll();
        assertEquals(liveBefore, NativeOffHeapAllocator.liveAllocatedBytes(), "0 leaked off-heap bytes after QSBR drain");

        /* 3. EntitySlabTickCoordinator.RegionSlabContext releases both arbiter and ring wave leases (TICKLESS-06, S-002). */
        try (NativeComputeRing slabRing = new NativeComputeRing(8, 8)) {
            final EntitySlabTickCoordinator.RegionSlabContext ctx = new EntitySlabTickCoordinator.RegionSlabContext();
            final NativeComputeRing.AsyncWaveLease wave0 = slabRing.pinAsyncWave();
            final NativeComputeRing.AsyncWaveLease wave1 = slabRing.pinAsyncWave();
            ctx.bufferWaveLeases[0] = wave0;
            ctx.bufferWaveLeases[1] = wave1;
            assertEquals(2, slabRing.inFlightAsyncLeaseCount());
            ctx.releaseLease(0);
            assertTrue(wave0.isReleased());
            assertEquals(1, slabRing.inFlightAsyncLeaseCount());
            ctx.close();
            assertTrue(wave1.isReleased());
            assertEquals(0, slabRing.inFlightAsyncLeaseCount());
        }
        QsbrReclaimer.drainQuiescentForTests();
        assertEquals(
            QsbrReclaimer.currentEpoch(),
            QsbrReclaimer.cachedSafeEpoch(),
            "safe QSBR epoch must catch up after RegionSlabContext close"
        );
    }

    @Test
    void workloadArbiterBackendRoutingAndLeakFreeLifecycleCycles() {
        assumeTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available");

        /* Verify GoldLeafWorkloadArbiter pluggable backend routing (TICKLESS-06). */
        try (NativeComputeRing.BackendRoute npuRoute = NativeComputeRing.resolveBackend(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4096L, 256, 64, false, false, true, null, null
        )) {
            assertEquals(NativeComputeRing.Backend.NPU_INT8, npuRoute.backend());
            assertNull(npuRoute.gpuLease());
        }
        final OpenClFailureCircuitBreaker openBreaker = new OpenClFailureCircuitBreaker("Gate2A-RingTest");
        for (int i = 0; i < 8; i++) {
            openBreaker.recordFailure(-1, "test-spill", null);
        }
        try (NativeComputeRing.BackendRoute spilledRoute = NativeComputeRing.resolveBackend(
            GoldLeafWorkloadArbiter.PriorityLane.P2_STEADY_STATE_IO_NET,
            4096L, 256, 64, true, false, false, openBreaker, GoldLeafWorkloadArbiter.global()
        )) {
            assertEquals(NativeComputeRing.Backend.CPU_SIMD, spilledRoute.backend());
            assertNotNull(spilledRoute.spillReason());
        }

        /* Verify 0 leaked off-heap bytes across 100 ring create/submit/close/shutdownAll cycles (S-002, TICKLESS-07). */
        NativeComputeRing.shutdownAll();
        QsbrReclaimer.drainQuiescentForTests();
        final long baselineBytes = NativeOffHeapAllocator.liveAllocatedBytes();

        for (int cycle = 0; cycle < 100; cycle++) {
            try (NativeComputeRing ring = new NativeComputeRing(16, 16)) {
                assertTrue(ring.enqueueNop(cycle, 1));
                assertEquals(GoldLeafNativeBridge.GL_OK, ring.submitSingleAndPollStatus());
            }
        }
        NativeComputeRing.shutdownAll();
        QsbrReclaimer.drainQuiescentForTests();
        assertEquals(0, NativeComputeRing.activeRingCount());
        assertEquals(baselineBytes, NativeOffHeapAllocator.liveAllocatedBytes(), "0 leaked off-heap bytes across 100 cycles");
    }

    @Test
    void multiEpochWraparoundAndSingleDoorbellFfmBoundaryBenchmark() {
        assumeTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be available");

        try (Arena arena = Arena.ofConfined();
             NativeComputeRing ring = new NativeComputeRing(16, 16)) {
            /* 1. Multi-epoch wraparound stress (256 waves x 5 SQEs = 1,280 SQEs across 16-slot ring). */
            for (int w = 0; w < 256; w++) {
                for (int j = 0; j < 5; j++) {
                    assertTrue(ring.enqueueNop((long) w * 16L + j, j));
                }
                assertEquals(GoldLeafNativeBridge.GL_OK, ring.submit());
                final int[] count = {0};
                ring.drainCompletions((userData, status, resultCount) -> {
                    assertEquals(GoldLeafNativeBridge.GL_OK, status);
                    count[0]++;
                });
                assertEquals(5, count[0]);
            }
            assertEquals(1280L, ring.nativeSubmittedTotal());
            assertEquals(0L, ring.nativeFailedTotal());

            /* 2. Micro-benchmark: 16 tracker-delta ops in 1 ring doorbell vs 16 separate direct FFM calls
             * inside an active Folia TickThread QSBR online frame (TICKLESS-05, TICKLESS-06). */
            final int batchOps = 16;
            final int recordsPerOp = 32;
            final MemorySegment inSeg = arena.allocate((long) recordsPerOp * 64L, 64L);
            final MemorySegment outSeg = arena.allocate(recordsPerOp, 64L);
            inSeg.fill((byte) 0);
            inSeg.set(DOUBLE_LE, 0L, 1.5);

            QsbrReclaimer.enterOnline();
            try {
                // Warmup both paths past C2 Tier-4 compilation threshold
                for (int w = 0; w < 5000; w++) {
                    for (int j = 0; j < batchOps; j++) {
                        GoldLeafNativeBridge.entityTrackerEvalBatch(inSeg, outSeg, recordsPerOp);
                        ring.enqueueTrackerDelta(j, inSeg, outSeg, recordsPerOp);
                    }
                    ring.submit();
                    ring.drainCompletions(null);
                }

                final int waves = 4000;
                final long t0 = System.nanoTime();
                for (int w = 0; w < waves; w++) {
                    for (int j = 0; j < batchOps; j++) {
                        final int rc = GoldLeafNativeBridge.entityTrackerEvalBatch(inSeg, outSeg, recordsPerOp);
                        if (rc != GoldLeafNativeBridge.GL_OK) {
                            throw new AssertionError("Direct FFM failed: " + rc);
                        }
                    }
                }
                final long directNs = System.nanoTime() - t0;

                final long t1 = System.nanoTime();
                for (int w = 0; w < waves; w++) {
                    for (int j = 0; j < batchOps; j++) {
                        ring.enqueueTrackerDelta(j, inSeg, outSeg, recordsPerOp);
                    }
                    final int rc = ring.submit();
                    if (rc != GoldLeafNativeBridge.GL_OK) {
                        throw new AssertionError("Ring doorbell failed: " + rc);
                    }
                    ring.drainCompletions(null);
                }
                final long ringNs = System.nanoTime() - t1;

                System.out.printf(
                    "[Gate2A-ComputeRingBench] waves=%d opsPerWave=%d directMs=%.3f ringMs=%.3f speedup=%.2fx%n",
                    waves, batchOps, directNs / 1_000_000.0, ringNs / 1_000_000.0,
                    (double) directNs / Math.max(1L, ringNs)
                );
            } finally {
                QsbrReclaimer.exitToQuiescent();
            }
            assertEquals(RegionEntityTrackerSlab.FLAG_POS_CHANGED, outSeg.get(ValueLayout.JAVA_BYTE, 0L));
        }
    }

    private static void insertUniformSection(
        final MemorySegment keysSeg,
        final MemorySegment descsSeg,
        final int tableMask,
        final int sx, final int sy, final int sz,
        final byte summaryMask
    ) {
        final long key = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
        int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & tableMask;
        while (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
            slot = (slot + 1) & tableMask;
        }
        keysSeg.set(LONG_LE, (long) slot * 8L, key);
        final long descOff = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;
        descsSeg.set(ValueLayout.JAVA_BYTE, descOff + 29L, SectionVoxelTileArena.TILE_MODE_UNIFORM);
        descsSeg.set(ValueLayout.JAVA_BYTE, descOff + 30L, summaryMask);
    }
}
