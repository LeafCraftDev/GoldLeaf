package dev.leafcraft.goldleaf.storage;

import dev.leafcraft.goldleaf.compute.GoldLeafComputeServiceImpl;
import dev.leafcraft.goldleaf.compute.GoldLeafWorkloadArbiter;
import dev.leafcraft.goldleaf.compute.LcaSectionPackKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.papermc.paper.compute.ComputeService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for {@link LcaSectionPackKernel} and {@link AutosaveLcaPackCoordinator}
 * ({@code goldleaf-ADR-027} §3.1, §5): voxel-exact Mode A parity, {@code .lca} wire round-trip,
 * {@code P2_STEADY_STATE_IO_NET} preemption, 64-section micro-batching, single-lease accounting,
 * and circuit-breaker fail-open ({@code S-002}, {@code S-004}, {@code S-005}).
 */
class AutosaveLcaPackTest {

    private static GoldLeafWorkloadArbiter.ArbiterPolicy policy(
        final boolean enabled,
        final boolean autosaveEnabled,
        final int minSections,
        final long quietWindowMs
    ) {
        return new GoldLeafWorkloadArbiter.ArbiterPolicy(
            enabled,
            TimeUnit.MILLISECONDS.toNanos(quietWindowMs),
            60,
            128L * 1024L * 1024L,
            TimeUnit.MILLISECONDS.toNanos(2L),
            2,
            50,
            autosaveEnabled,
            minSections,
            false,
            16,
            false,
            4,
            false,
            4,
            false,
            10000
        );
    }

    private static GoldLeafComputeServiceImpl.ComputePolicy computePolicy() {
        return new GoldLeafComputeServiceImpl.ComputePolicy(
            true,
            false,
            Set.of(),
            64L * 1024L * 1024L,
            128L * 1024L * 1024L,
            6,
            2
        );
    }

    private static List<LcaSectionPackKernel.SectionInput> buildDiverseSections(final int count, final long seed) {
        final Random rng = new Random(seed);
        final List<LcaSectionPackKernel.SectionInput> sections = new ArrayList<>(count);
        for (int s = 0; s < count; s++) {
            final int kind = s % 6;
            final byte[] ords = new byte[LcaSectionPackKernel.SECTION_VOXELS];
            final int palLen;
            switch (kind) {
                case 0 -> {
                    // Sparse singleton minority voxel
                    palLen = 2;
                    ords[137] = 1;
                }
                case 1 -> {
                    // Horizontal YZX strata (triggers CURVE_YZX coherence path)
                    palLen = 4;
                    for (int y = 0; y < 16; y++) {
                        final byte ord = (byte) (y < 8 ? 0 : y < 12 ? 1 : y < 14 ? 2 : 3);
                        Arrays.fill(ords, y << 8, (y + 1) << 8, ord);
                    }
                }
                case 2 -> {
                    // Localized 4x4x4 octant cluster (triggers CURVE_H3 octree mask pruning)
                    palLen = 5;
                    for (int y = 4; y < 8; y++) {
                        for (int z = 4; z < 8; z++) {
                            for (int x = 4; x < 8; x++) {
                                ords[(y << 8) | (z << 4) | x] = (byte) (1 + ((x + y + z) & 3));
                            }
                        }
                    }
                }
                case 3 -> {
                    // Busy 16-state survival base / redstone farm section
                    palLen = 16;
                    for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
                        final int r = rng.nextInt(100);
                        ords[i] = r < 72 ? 0 : (byte) (1 + rng.nextInt(15));
                    }
                }
                case 4 -> {
                    // High-entropy random 16-state section (tests overflow -> CPU flat fallback)
                    palLen = 16;
                    for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
                        ords[i] = (byte) rng.nextInt(16);
                    }
                }
                default -> {
                    // Uniform section (tests OUT_MODE_UNIFORM path)
                    palLen = 3;
                    Arrays.fill(ords, (byte) 2);
                }
            }
            final int[] runtimeIds = new int[palLen];
            for (int k = 0; k < palLen; k++) {
                runtimeIds[k] = 100 + s * 32 + k;
            }
            sections.add(new LcaSectionPackKernel.SectionInput(ords, runtimeIds));
        }
        return sections;
    }

    private static int[] expectedRuntimeVoxels(final LcaSectionPackKernel.SectionInput input) {
        final int[] out = new int[LcaSectionPackKernel.SECTION_VOXELS];
        final byte[] ords = input.localOrdinals4096();
        final int[] pal = input.paletteRuntimeIds();
        for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
            out[i] = pal[Byte.toUnsignedInt(ords[i])];
        }
        return out;
    }

    private static int[] decodeResultVoxels(final LcaSectionPackKernel.DecodedSection decoded) {
        final int[] out = new int[LcaSectionPackKernel.SECTION_VOXELS];
        if (decoded.outMode() == LcaSectionPackKernel.OUT_MODE_UNIFORM) {
            Arrays.fill(out, decoded.uniformStateId());
            return out;
        }
        final LcaBlockSection sec = decoded.lcaSection();
        assertNotNull(sec, "Non-uniform decoded section must carry a validated LcaBlockSection");
        final int[] ords = new int[LcaSectionPackKernel.SECTION_VOXELS];
        sec.materializeOrdinals(ords);
        final int[] pal = sec.paletteRuntimeIds();
        for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
            out[i] = pal[ords[i]];
        }
        // Also verify wire serialization succeeds with valid length
        final byte[] wire = sec.toWireSectionFrameBytes();
        assertTrue(wire.length > 0, "Wire section frame must be non-empty");
        return out;
    }

    @Test
    void testGpuAndCpuPackProduceVoxelExactLcaRoundTrip(@TempDir final Path cacheDir) {
        final List<LcaSectionPackKernel.SectionInput> inputs = buildDiverseSections(20, 0xA05A_2026L);
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        final long t0 = TimeUnit.SECONDS.toNanos(100L);

        // 1. CPU-forced path
        try (GoldLeafComputeServiceImpl cpuService = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, true, arbiter
        );
             ComputeService.ComputeKernelHandle cpuHandle = cpuService.openBuiltInKernel(
                 "test:autosave_cpu", LcaSectionPackKernel.KERNEL_ID
             )) {
            final AutosaveLcaPackCoordinator.BatchResult cpuRes = AutosaveLcaPackCoordinator.packBatch(
                inputs, arbiter, cpuService, cpuHandle, t0
            );
            assertEquals(inputs.size(), cpuRes.sections().size());
            assertEquals(0, cpuRes.gpuPackedCount());
            assertEquals(inputs.size(), cpuRes.cpuFallbackCount());
            assertEquals(1, cpuRes.microBatchDispatches());
            for (int i = 0; i < inputs.size(); i++) {
                assertArrayEquals(
                    expectedRuntimeVoxels(inputs.get(i)),
                    decodeResultVoxels(cpuRes.sections().get(i)),
                    "CPU Mode A round-trip mismatch at section " + i
                );
            }
        }

        // 2. Live OpenCL GPU path (when GPU is available on host)
        try (GoldLeafComputeServiceImpl gpuService = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, false, arbiter
        );
             ComputeService.ComputeKernelHandle gpuHandle = gpuService.openBuiltInKernel(
                 "test:autosave_gpu", LcaSectionPackKernel.KERNEL_ID
             )) {
            final AutosaveLcaPackCoordinator.BatchResult gpuRes = AutosaveLcaPackCoordinator.packBatch(
                inputs, arbiter, gpuService, gpuHandle, t0
            );
            assertEquals(inputs.size(), gpuRes.sections().size());
            assertEquals(1, gpuRes.microBatchDispatches());
            if (gpuService.isGpuAvailable()) {
                assertTrue(gpuHandle.isGpuCompiled(), "LcaSectionPackKernel must compile cleanly on OpenCL 1.2 GPU");
                assertTrue(gpuRes.usedGpu(), "Expected OpenCL GPU execution for >= 16 sections");
                assertTrue(gpuRes.gpuPackedCount() >= 14, "Expected majority of sections packed on GPU, got " + gpuRes.gpuPackedCount());
            }
            for (int i = 0; i < inputs.size(); i++) {
                assertArrayEquals(
                    expectedRuntimeVoxels(inputs.get(i)),
                    decodeResultVoxels(gpuRes.sections().get(i)),
                    "GPU Mode A round-trip mismatch at section " + i
                );
            }
            final GoldLeafWorkloadArbiter.ArbiterSnapshot snap = arbiter.snapshot();
            assertEquals(0, snap.activeP2Dispatches(), "P2 active dispatches must return to 0 (S-002)");
            assertEquals(0L, snap.activeSteadyStateVramBytes(), "Steady-state VRAM must return to 0 (S-002)");
        }
    }

    @Test
    void testArbiterPreemptionQuietWindowAndMicroBatchSlicing(@TempDir final Path cacheDir) {
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        final long t0 = TimeUnit.SECONDS.toNanos(50L);

        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, true, arbiter
        );
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel(
                 "test:autosave_arbiter", LcaSectionPackKernel.KERNEL_ID
             )) {
            // Sub-threshold batch (< 16) spills without dispatching
            final List<LcaSectionPackKernel.SectionInput> small = buildDiverseSections(8, 1L);
            final AutosaveLcaPackCoordinator.BatchResult smallRes =
                AutosaveLcaPackCoordinator.packBatch(small, arbiter, service, handle, t0);
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.BELOW_BATCH_THRESHOLD, smallRes.lastSpillReason());
            assertEquals(0, smallRes.microBatchDispatches());
            assertEquals(8, smallRes.sections().size());

            // Active P1 worldgen preempts P2
            final List<LcaSectionPackKernel.SectionInput> wave16 = buildDiverseSections(16, 2L);
            final GoldLeafWorkloadArbiter.Lease wgLease = arbiter.enterWorldgenWave(16L * 1024L * 1024L, t0);
            final AutosaveLcaPackCoordinator.BatchResult wgSpill =
                AutosaveLcaPackCoordinator.packBatch(wave16, arbiter, service, handle, t0);
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, wgSpill.lastSpillReason());
            assertEquals(0, wgSpill.microBatchDispatches());
            wgLease.close();

            // Still within 250ms quiet window -> preempted
            final long tWithinQuiet = t0 + TimeUnit.MILLISECONDS.toNanos(100L);
            final AutosaveLcaPackCoordinator.BatchResult quietSpill =
                AutosaveLcaPackCoordinator.packBatch(wave16, arbiter, service, handle, tWithinQuiet);
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.WORLDGEN_ACTIVE_PREEMPTED, quietSpill.lastSpillReason());
            assertEquals(0, quietSpill.microBatchDispatches());

            // Active P0 burst preempts P2 even after quiet window
            final long tAfterQuiet = t0 + TimeUnit.MILLISECONDS.toNanos(300L);
            final GoldLeafWorkloadArbiter.DispatchAdmission p0 = arbiter.tryAcquireGpuDispatch(
                GoldLeafWorkloadArbiter.PriorityLane.P0_CRITICAL_BURST,
                4L * 1024L * 1024L,
                4,
                4,
                null,
                tAfterQuiet
            );
            assertTrue(p0.admittedGpu());
            try (GoldLeafWorkloadArbiter.Lease ignored = p0.lease()) {
                final AutosaveLcaPackCoordinator.BatchResult p0Spill =
                    AutosaveLcaPackCoordinator.packBatch(wave16, arbiter, service, handle, tAfterQuiet);
                assertEquals(GoldLeafWorkloadArbiter.SpillReason.P0_BURST_PREEMPTED, p0Spill.lastSpillReason());
                assertEquals(0, p0Spill.microBatchDispatches());
            }

            // Large 80-section batch slices into 2 micro-batches (64 + 16) with exactly 2 P2 admissions
            final long admittedBefore = arbiter.snapshot().p2Admitted();
            final List<LcaSectionPackKernel.SectionInput> large80 = buildDiverseSections(80, 3L);
            final AutosaveLcaPackCoordinator.BatchResult largeRes =
                AutosaveLcaPackCoordinator.packBatch(large80, arbiter, service, handle, tAfterQuiet);
            assertEquals(80, largeRes.sections().size());
            assertEquals(2, largeRes.microBatchDispatches());
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.NONE, largeRes.lastSpillReason());
            assertEquals(admittedBefore + 2L, arbiter.snapshot().p2Admitted(), "Must not double-acquire P2 leases");
            assertEquals(0, arbiter.snapshot().activeP2Dispatches());
            assertEquals(0L, arbiter.snapshot().activeSteadyStateVramBytes());
        }
    }

    @Test
    void testCircuitBreakerOpenFailsOpenToCpu(@TempDir final Path cacheDir) {
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        final long t0 = TimeUnit.SECONDS.toNanos(10L);
        final List<LcaSectionPackKernel.SectionInput> inputs = buildDiverseSections(16, 99L);

        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, true, arbiter
        );
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel(
                 "test:autosave_cb", LcaSectionPackKernel.KERNEL_ID
             )) {
            // Trip the compute circuit breaker OPEN
            for (int i = 0; i < 8; i++) {
                service.gpuCircuitBreaker().recordFailure(-5, "simulated-fault", null);
            }
            final AutosaveLcaPackCoordinator.BatchResult res =
                AutosaveLcaPackCoordinator.packBatch(inputs, arbiter, service, handle, t0);
            assertEquals(GoldLeafWorkloadArbiter.SpillReason.CIRCUIT_BREAKER_OPEN, res.lastSpillReason());
            assertEquals(0, res.microBatchDispatches());
            assertEquals(16, res.cpuFallbackCount());
            for (int i = 0; i < inputs.size(); i++) {
                assertArrayEquals(expectedRuntimeVoxels(inputs.get(i)), decodeResultVoxels(res.sections().get(i)));
            }
        }
    }

    @Test
    void testTrySnapshotFromRuntimeVoxelsBounds() {
        final int[] uniform = new int[LcaSectionPackKernel.SECTION_VOXELS];
        Arrays.fill(uniform, 7);
        assertNull(AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(uniform));

        final int[] sixteen = new int[LcaSectionPackKernel.SECTION_VOXELS];
        for (int i = 0; i < sixteen.length; i++) {
            sixteen[i] = 500 + (i & 15);
        }
        final LcaSectionPackKernel.SectionInput snap = AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(sixteen);
        assertNotNull(snap);
        assertEquals(16, snap.paletteRuntimeIds().length);
        assertArrayEquals(sixteen, expectedRuntimeVoxels(snap));

        final int[] seventeen = Arrays.copyOf(sixteen, sixteen.length);
        seventeen[4095] = 9999;
        assertNull(AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(seventeen));
    }

    @Test
    void testDirtyLcaAndOffHeapSnapshotRepackParity(@TempDir final Path cacheDir) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState oakPlanks = Blocks.OAK_PLANKS.defaultBlockState();
        final BlockState cobble = Blocks.COBBLESTONE.defaultBlockState();

        final int airId = Block.getId(air);
        final int stoneId = Block.getId(stone);
        final int dirtId = Block.getId(dirt);
        final int planksId = Block.getId(oakPlanks);
        final int cobbleId = Block.getId(cobble);

        final int[] baseVoxels = new int[LcaSectionPackKernel.SECTION_VOXELS];
        for (int y = 0; y < 16; y++) {
            final int fill = y < 6 ? stoneId : y < 10 ? dirtId : airId;
            Arrays.fill(baseVoxels, y << 8, (y + 1) << 8, fill);
        }

        // 1. Heap GoldLeafDirectBlockSectionBacking dirty snapshot -> repack parity
        final GoldLeafDirectBlockSectionBacking modeA = GoldLeafDirectBlockSectionBacking.fromRuntimeVoxels(
            baseVoxels, "minecraft:overworld", Block::stateById, Block::getId
        );
        assertNotNull(modeA);
        assertNull(modeA.snapshotDirtyMergedVoxels(), "Clean Mode A backing must return null dirty snapshot");

        final int[] expected = Arrays.copyOf(baseVoxels, baseVoxels.length);
        for (int i = 0; i < 16; i++) {
            final int pos = (10 << 8) | (i << 4) | (i & 15);
            final BlockState edit = (i & 1) == 0 ? oakPlanks : cobble;
            modeA.setByIndex(pos, edit);
            expected[pos] = (i & 1) == 0 ? planksId : cobbleId;
        }
        final int[] merged = modeA.snapshotDirtyMergedVoxels();
        assertNotNull(merged);
        assertArrayEquals(expected, merged, "Dirty Mode A merged snapshot must match edits");

        final LcaSectionPackKernel.SectionInput singleInput =
            AutosaveLcaPackCoordinator.trySnapshotFromRuntimeVoxels(merged);
        assertNotNull(singleInput);

        // 2. Pack a 16-section batch (simulating cross-chunk background compaction) and reconstruct Mode A backing
        final List<LcaSectionPackKernel.SectionInput> batch = new ArrayList<>(16);
        for (int s = 0; s < 16; s++) {
            batch.add(singleInput);
        }
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        final long microBefore = AutosaveLcaPackCoordinator.totalMicroBatches();
        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, false, arbiter
        );
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel(
                 "test:bg_compaction_pack", LcaSectionPackKernel.KERNEL_ID
             )) {
            final AutosaveLcaPackCoordinator.BatchResult result = AutosaveLcaPackCoordinator.packBatch(
                batch, arbiter, service, handle, TimeUnit.SECONDS.toNanos(10L)
            );
            assertEquals(16, result.sections().size());
            assertEquals(1, result.microBatchDispatches());
            assertTrue(AutosaveLcaPackCoordinator.totalMicroBatches() > microBefore);

            final LcaBlockSection packed = result.sections().get(0).lcaSection();
            assertNotNull(packed);
            final GoldLeafDirectBlockSectionBacking reconstructed = GoldLeafDirectBlockSectionBacking.fromExtracted(
                packed, "minecraft:overworld", Block::stateById, Block::getId
            );
            assertNotNull(reconstructed);
            for (int i = 0; i < LcaSectionPackKernel.SECTION_VOXELS; i++) {
                assertEquals(expected[i], Block.getId(reconstructed.getByIndex(i)), "Voxel mismatch at " + i);
            }
        }

        // 3. Telemetry summary helper is non-empty and well-formed
        final String summary = GoldLeafSectionLifecycleManager.global().formatTelemetrySummary();
        assertTrue(summary.contains("dirtyCompactions="), summary);
        assertTrue(summary.contains("gpuBatchedCompactions="), summary);
        assertTrue(summary.contains("coordGpuPacked="), summary);
    }

    @Test
    void testDefaultOnGpuCapableAndZeroOverheadCpuOnlyGating(@TempDir final Path cacheDir) {
        // Default config enables autosave LCA packing and aligns ArbiterPolicy.fromConfig(null)
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.compute.arbiter.autosaveLcaPackEnabled);
        assertTrue(GoldLeafWorkloadArbiter.ArbiterPolicy.fromConfig(defaults.compute).autosaveLcaPackEnabled());
        assertTrue(GoldLeafWorkloadArbiter.ArbiterPolicy.fromConfig(null).autosaveLcaPackEnabled());

        final GoldLeafWorkloadArbiter enabledArbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        final GoldLeafWorkloadArbiter disabledFlagArbiter = new GoldLeafWorkloadArbiter(policy(true, false, 16, 250L));
        final GoldLeafWorkloadArbiter disabledArbiter = new GoldLeafWorkloadArbiter(policy(false, true, 16, 250L));

        // CPU-only host (forceCpuFallback = true): must short-circuit false even when config is enabled
        try (GoldLeafComputeServiceImpl cpuOnly = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir.resolve("cpu"), true, enabledArbiter
        )) {
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, cpuOnly));
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, null));
        }

        // Disabled compute service: must short-circuit false
        final GoldLeafComputeServiceImpl.ComputePolicy computeDisabled = new GoldLeafComputeServiceImpl.ComputePolicy(
            false, false, Set.of(), 64L * 1024L * 1024L, 128L * 1024L * 1024L, 6, 2
        );
        try (GoldLeafComputeServiceImpl disabledCompute = new GoldLeafComputeServiceImpl(
            () -> computeDisabled, cacheDir.resolve("disabled"), false, enabledArbiter
        )) {
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, disabledCompute));
        }

        // GPU-capable host: active iff arbiter + autosave flag + compute + already-initialized GPU are all enabled
        try (GoldLeafComputeServiceImpl gpuService = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir.resolve("gpu"), false, enabledArbiter
        )) {
            final boolean wasInitialized = dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.isInitializedAndAvailable();
            assertEquals(
                gpuService.isGpuInitializedAndAvailable(),
                AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, gpuService),
                "isGpuPackingActive must consult non-initializing isGpuInitializedAndAvailable()"
            );
            if (!wasInitialized) {
                assertFalse(
                    dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.isInitializedAndAvailable(),
                    "isGpuPackingActive must not eagerly initialize OpenCL"
                );
                final GoldLeafActivePinnedArena lazyArena = new GoldLeafActivePinnedArena(64 * 1024, 256 * 1024L, 1);
                final GoldLeafActivePinnedArena.ActiveSlab lazySlab = lazyArena.checkoutWriterSlab(0, 64 * 1024);
                try {
                    assertFalse(lazySlab.isPinned(), "ActiveSlab must use NativeOffHeapAllocator while OpenCL is uninitialized");
                    assertFalse(
                        dev.leafcraft.goldleaf.worldgen.GoldLeafOpenClBridge.isInitializedAndAvailable(),
                        "checkoutWriterSlab must not eagerly initialize OpenCL"
                    );
                } finally {
                    lazyArena.returnWriterSlab(lazySlab);
                    lazySlab.retire();
                }
            }

            // Once an explicit GPU caller initializes OpenCL via isGpuAvailable(), background GPU packing activates automatically
            final boolean availableAfterInit = gpuService.isGpuAvailable();
            assertEquals(availableAfterInit, gpuService.isGpuInitializedAndAvailable());
            assertEquals(
                availableAfterInit,
                AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, gpuService)
            );
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(disabledFlagArbiter, gpuService));
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(disabledArbiter, gpuService));
        }

        // forceCpuFallback=true must report false for both isGpuAvailable() and isGpuInitializedAndAvailable()
        try (GoldLeafComputeServiceImpl cpuOnly = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir.resolve("cpuonly"), true, enabledArbiter
        )) {
            assertFalse(cpuOnly.isGpuInitializedAndAvailable());
            assertFalse(AutosaveLcaPackCoordinator.isGpuPackingActive(enabledArbiter, cpuOnly));
        }
    }

    @Test
    void testDirectActiveSlabPackDualConsumerPinsAndCoalescing(@TempDir final Path cacheDir) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState oak = Blocks.OAK_PLANKS.defaultBlockState();
        final int[] palIds = new int[] {Block.getId(air), Block.getId(stone), Block.getId(dirt), Block.getId(oak)};

        final byte[] ords = new byte[LcaSectionPackKernel.SECTION_VOXELS];
        for (int y = 0; y < 16; y++) {
            final byte o = (byte) (y < 6 ? 1 : y < 9 ? 2 : y == 10 ? 3 : 0);
            Arrays.fill(ords, y << 8, (y + 1) << 8, o);
        }
        final LcaSectionPackKernel.SectionInput sectionInput = new LcaSectionPackKernel.SectionInput(ords, palIds);
        final List<LcaSectionPackKernel.SectionInput> batch = new ArrayList<>(16);
        for (int i = 0; i < 16; i++) {
            batch.add(sectionInput);
        }

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(2 * 1024 * 1024, 4L * 1024L * 1024L, 2);
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));

        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, false, arbiter
        );
             ComputeService.ComputeKernelHandle handle = service.openBuiltInKernel(
                 "test:direct_slab_pack", LcaSectionPackKernel.KERNEL_ID
             )) {
            final AutosaveLcaPackCoordinator.SlabBatchResult res =
                AutosaveLcaPackCoordinator.packBatchToSlab(
                    batch,
                    SectionPackSink.ATTACH_RAM_AND_FLUSH_DISK,
                    arbiter,
                    service,
                    handle,
                    arena,
                    TimeUnit.SECONDS.toNanos(10L)
                );
            assertEquals(16, res.slices().size());

            final GoldLeafActivePinnedArena.ActiveSlab slab = res.slices().get(0).slab();
            assertNotNull(slab);
            assertEquals(16, slab.gatherWritePinCount(), "All 16 slices must hold gather-write pins (S-002)");
            assertEquals(16, slab.liveRefCount(), "All 16 slices must hold transient attach pins before activation");

            // Retire the slab while both pins are active: must NOT reclaim/pool yet (S-002)
            slab.retire();
            assertFalse(slab.isFreed());
            assertEquals(0L, arena.totalSlabsRecycled());

            // Activate off-heap RAM backings from slab slices, verify 4,096-voxel parity, emit DirectSectionRef,
            // then release attach pins, RAM leases, and gather-write pins (simulating stale-epoch abort + disk flush).
            for (final AutosaveLcaPackCoordinator.SlabSliceHandle slice : res.slices()) {
                assertNotNull(slice.toDirectSectionRef(), "DirectSectionRef must be non-null");
                final GoldLeafOffHeapBlockSectionBacking offHeap = slice.tryActivateOffHeap("minecraft:overworld");
                assertNotNull(offHeap);
                slice.releaseAttachPin();
                for (int v = 0; v < LcaSectionPackKernel.SECTION_VOXELS; v++) {
                    assertEquals(palIds[Byte.toUnsignedInt(ords[v])], Block.getId(offHeap.getByIndex(v)), "Voxel mismatch at " + v);
                }
                // Release RAM lease (e.g. stale-epoch abort or chunk unload)
                offHeap.releaseSnapshotLease();
                // Release gather-write pin (including idempotent second call)
                slice.releaseGatherWritePin();
                slice.releaseGatherWritePin();
            }

            assertEquals(0, slab.liveRefCount(), "All live RAM/attach refs must return to 0 (S-002)");
            assertEquals(0, slab.gatherWritePinCount(), "All gather-write pins must return to 0 (S-002)");
            assertEquals(1L, arena.totalSlabsRecycled(), "Retired slab must recycle once both counters reach 0");
        }

        // Cross-chunk disk-save coalescing round-trip & pin cleanup
        final var fut1 = AutosaveLcaPackCoordinator.submitCoalescedDiskSave(
            List.of(sectionInput, sectionInput), SectionPackSink.FLUSH_DISK
        );
        final var fut2 = AutosaveLcaPackCoordinator.submitCoalescedDiskSave(
            List.of(sectionInput), SectionPackSink.FLUSH_DISK
        );
        AutosaveLcaPackCoordinator.flushCoalescedDiskSaves();
        final List<AutosaveLcaPackCoordinator.SlabSliceHandle> out1 = fut1.join();
        final List<AutosaveLcaPackCoordinator.SlabSliceHandle> out2 = fut2.join();
        assertEquals(2, out1.size());
        assertEquals(1, out2.size());
        for (final var h : out1) {
            assertNotNull(h.toDirectSectionRef());
            h.releaseAllPins();
        }
        for (final var h : out2) {
            assertNotNull(h.toDirectSectionRef());
            h.releaseAllPins();
        }
    }

    @Test
    void packBatchToSlabAlwaysUsesUnpinnedCpuSlabsAndRespectsGpuWriterHeadroom(@TempDir final Path cacheDir) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final int[] palIds = new int[] {Block.getId(air), Block.getId(stone)};
        final byte[] ords = new byte[LcaSectionPackKernel.SECTION_VOXELS];
        Arrays.fill(ords, 0, 2048, (byte) 1);
        final LcaSectionPackKernel.SectionInput input = new LcaSectionPackKernel.SectionInput(ords, palIds);
        final List<LcaSectionPackKernel.SectionInput> batch = List.of(input, input);

        // Arena cap B = 512 KiB, dedicated GPU headroom H = 256 KiB -> standard CPU ceiling B - H = 256 KiB
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            256 * 1024, 2L * 1024L * 1024L, 2, 512 * 1024L, 256 * 1024L
        );
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(true, true, 16, 250L));
        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, false, arbiter
        )) {
            // Initialize OpenCL if present on this host so computeService.isGpuInitializedAndAvailable() is exercised
            service.isGpuAvailable();

            // 1. Even on a GPU host, packBatchToSlab performs CPU copies and MUST check out deviceIndex = -1
            //    without consuming GPU pinned memory (goldleaf-ADR-053, S-002).
            final AutosaveLcaPackCoordinator.SlabBatchResult res = AutosaveLcaPackCoordinator.packBatchToSlab(
                batch,
                SectionPackSink.ATTACH_RAM,
                arbiter,
                service,
                null,
                arena,
                TimeUnit.SECONDS.toNanos(10L)
            );
            assertEquals(2, res.slices().size());
            final GoldLeafActivePinnedArena.ActiveSlab firstSlab = res.slices().get(0).slab();
            assertNotNull(firstSlab);
            assertEquals(-1, firstSlab.deviceIndex(), "packBatchToSlab must use unpinned CPU (-1) slabs");
            assertFalse(firstSlab.isPinned(), "packBatchToSlab must not allocate GPU pinned slabs");
            assertEquals(0L, arena.livePinnedBytes(), "packBatchToSlab must not inflate GPU livePinnedBytes");

            // Retire firstSlab while pinned so standard CPU ceiling (256 KiB) is completely occupied
            firstSlab.retire();

            // 2. With [0, B - H] saturated, packBatchToSlab must fail closed and NEVER invade [B - H, B] GPU headroom
            final AutosaveLcaPackCoordinator.SlabBatchResult blocked = AutosaveLcaPackCoordinator.packBatchToSlab(
                batch,
                SectionPackSink.ATTACH_RAM,
                arbiter,
                service,
                null,
                arena,
                TimeUnit.SECONDS.toNanos(10L)
            );
            assertTrue(blocked.slices().isEmpty(), "packBatchToSlab must not invade GPU writer headroom");
            assertEquals(
                GoldLeafWorkloadArbiter.SpillReason.OFFHEAP_BUDGET_EXHAUSTED,
                blocked.lastSpillReason()
            );

            // 3. Meanwhile, a real GPU writer (deviceIndex = 0) MUST still succeed inside [B - H, B]
            final GoldLeafActivePinnedArena.ActiveSlab gpuSlab = arena.tryCheckoutWriterSlab(0, 64 * 1024);
            assertNotNull(gpuSlab, "GPU writer must still have protected [B - H, B] headroom");
            assertEquals(0, gpuSlab.deviceIndex());
            gpuSlab.retire();

            for (final var slice : res.slices()) {
                slice.releaseAllPins();
            }
        } finally {
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }

    @Test
    void cpuSlabDirectScratchWriteMatchesReferenceLcaBlockSectionBitForBit(@TempDir final Path cacheDir) {
        final List<LcaSectionPackKernel.SectionInput> diverse = buildDiverseSections(12, 0xA5A5_1234L);
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            512 * 1024, 4L * 1024L * 1024L, 2, 2L * 1024L * 1024L, 0L
        );
        // Disable GPU autosave so every section executes through encodeSingleCpuToSlab
        final GoldLeafWorkloadArbiter arbiter = new GoldLeafWorkloadArbiter(policy(false, false, 64, 250L));
        try (GoldLeafComputeServiceImpl service = new GoldLeafComputeServiceImpl(
            AutosaveLcaPackTest::computePolicy, cacheDir, false, arbiter
        )) {
            final AutosaveLcaPackCoordinator.SlabBatchResult res = AutosaveLcaPackCoordinator.packBatchToSlab(
                diverse,
                SectionPackSink.FLUSH_DISK,
                arbiter,
                service,
                null,
                arena,
                TimeUnit.SECONDS.toNanos(10L)
            );
            assertEquals(diverse.size(), res.slices().size());
            final int[] voxels = new int[LcaSectionPackKernel.SECTION_VOXELS];
            for (int i = 0; i < diverse.size(); i++) {
                final var sec = diverse.get(i);
                final var slice = res.slices().get(i);
                try {
                    sec.writeRuntimeVoxels4096To(voxels);
                    final LcaBlockSection expected = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
                    if (expected == null) {
                        assertEquals(LcaSectionPackKernel.OUT_MODE_UNIFORM, slice.outMode());
                        assertEquals(voxels[0], slice.uniformStateId());
                    } else {
                        assertEquals(expected.curveId(), slice.curveId(), "curveId mismatch at " + i);
                        assertEquals(expected.blockMode(), slice.blockMode(), "blockMode mismatch at " + i);
                        assertEquals(expected.flatBits(), slice.flatBits(), "flatBits mismatch at " + i);
                        assertEquals(expected.octreeMask64(), slice.octreeMask64(), "octreeMask mismatch at " + i);
                        assertArrayEquals(expected.paletteRuntimeIds(), slice.paletteRuntimeIds(), "palette mismatch at " + i);
                        final byte[] expectedWire = expected.toWireSectionFrameBytes();
                        final int payLen = expected.payloadByteLength();
                        final byte[] expectedPayload = Arrays.copyOfRange(
                            expectedWire, expectedWire.length - payLen, expectedWire.length
                        );
                        final byte[] actualPayload = new byte[slice.payloadLength()];
                        slice.slab().buffer().get(slice.payloadOffset(), actualPayload, 0, actualPayload.length);
                        assertArrayEquals(expectedPayload, actualPayload, "Slab payload mismatch at " + i);
                    }
                } finally {
                    slice.releaseAllPins();
                }
            }
        } finally {
            AutosaveLcaPackCoordinator.clearThreadLocalScratch();
            arena.trimPooledSlabs(Long.MAX_VALUE);
        }
    }
}
