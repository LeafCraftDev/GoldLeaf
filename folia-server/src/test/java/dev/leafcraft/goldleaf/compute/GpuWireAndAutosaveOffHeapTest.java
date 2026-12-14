package dev.leafcraft.goldleaf.compute;

import com.sun.management.ThreadMXBean;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer;
import dev.leafcraft.goldleaf.network.ChunkWireLease;
import dev.leafcraft.goldleaf.network.DefaultOffTickChunkPacketController;
import dev.leafcraft.goldleaf.network.DeferredChunkSectionCodec;
import dev.leafcraft.goldleaf.storage.AutosaveLcaPackCoordinator;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import dev.leafcraft.goldleaf.storage.SectionPackSink;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.compute.ComputeService;
import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 4A verification for {@code goldleaf-ADR-045} Milestone 4 ({@code ZCR-07}):
 * <ul>
 *   <li>Zero-{@code long[]} off-heap {@code ActiveSlab} {@code 1/2/3/4/8}-bit {@code FLAT_BITPACK}
 *       batched OpenCL {@code 1.2} GPU wire + CPU fallback + linear direct {@link ByteBuf} readback
 *       parity and zero cold-section rejection ({@code S-001}, {@code S-002}).</li>
 *   <li>Zero-{@code byte[4096]} off-heap {@code ActiveSlab} + 8-byte {@code OffHeapDirtyOverlay}
 *       (linear and Fibonacci hash) autosave packing parity across {@code FLAT_BITPACK}, all 4
 *       {@code DELTA_ROARING} curves, and hot 4-bit {@code long[256]} inputs ({@code S-001},
 *       {@code S-002}, {@code S-004}).</li>
 *   <li>Deterministic {@link ThreadMXBean#getThreadAllocatedBytes} allocation-rate and chunk-send
 *       throughput A/B proof comparing legacy 2-pass Java encoding vs. {@code ADR-045}
 *       {@link ChunkWireLease} + single-pass C11 SIMD + direct {@link ByteBuf}.</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-027, goldleaf-ADR-031
 * @trace S-001, S-002, S-004, S-005
 */
class GpuWireAndAutosaveOffHeapTest {

    private static BlockState[] SAMPLE_STATES;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void bootMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final List<BlockState> states = new ArrayList<>(32);
        states.add(Blocks.AIR.defaultBlockState());
        states.add(Blocks.STONE.defaultBlockState());
        states.add(Blocks.DEEPSLATE.defaultBlockState());
        states.add(Blocks.DIRT.defaultBlockState());
        states.add(Blocks.GRASS_BLOCK.defaultBlockState());
        states.add(Blocks.DIAMOND_ORE.defaultBlockState());
        states.add(Blocks.IRON_ORE.defaultBlockState());
        states.add(Blocks.GOLD_ORE.defaultBlockState());
        states.add(Blocks.COAL_ORE.defaultBlockState());
        states.add(Blocks.COPPER_ORE.defaultBlockState());
        states.add(Blocks.REDSTONE_ORE.defaultBlockState());
        states.add(Blocks.LAPIS_ORE.defaultBlockState());
        states.add(Blocks.EMERALD_ORE.defaultBlockState());
        states.add(Blocks.GRAVEL.defaultBlockState());
        states.add(Blocks.SAND.defaultBlockState());
        states.add(Blocks.GRANITE.defaultBlockState());
        states.add(Blocks.DIORITE.defaultBlockState());
        states.add(Blocks.ANDESITE.defaultBlockState());
        states.add(Blocks.TUFF.defaultBlockState());
        states.add(Blocks.CALCITE.defaultBlockState());
        states.add(Blocks.OAK_PLANKS.defaultBlockState());
        states.add(Blocks.COBBLESTONE.defaultBlockState());
        states.add(Blocks.BEDROCK.defaultBlockState());
        states.add(Blocks.OBSIDIAN.defaultBlockState());
        SAMPLE_STATES = states.toArray(BlockState[]::new);
    }

    @AfterEach
    void tearDown() {
        GpuChunkWirePipeline.shutdownPool();
        LcaSectionPackKernel.shutdownPool();
        QsbrReclaimer.drainAllOnShutdown();
    }

    private static GoldLeafWorkloadArbiter newArbiter() {
        final GoldLeafWorkloadArbiter.ArbiterPolicy policy = new GoldLeafWorkloadArbiter.ArbiterPolicy(
            true, TimeUnit.MILLISECONDS.toNanos(100), 60, 512L * 1024L * 1024L,
            TimeUnit.MILLISECONDS.toNanos(4), 2, 50,
            true, 4, true, 4, false, 4, true, 2, true, 10_000,
            false, 128, 8192, "cpu",
            false, 35.0, 28.0, 46.0, 32, 4,
            false, "off", 30.0, 24.0, true, 8, 60, ""
        );
        return new GoldLeafWorkloadArbiter(() -> policy);
    }

    private static GoldLeafComputeServiceImpl newService(final Path dir, final GoldLeafWorkloadArbiter arbiter) {
        final GoldLeafComputeServiceImpl.ComputePolicy policy = new GoldLeafComputeServiceImpl.ComputePolicy(
            true,
            false,
            Set.of(),
            128L * 1024L * 1024L,
            512L * 1024L * 1024L,
            6_000_000L,
            2
        );
        return new GoldLeafComputeServiceImpl(() -> policy, dir.resolve("cl-cache"), false, arbiter);
    }

    private static GoldLeafOffHeapBlockSectionBacking buildFlatBacking(
        final GoldLeafActivePinnedArena arena,
        final int flatBits,
        final int palLen,
        final int[] ordinals4096
    ) {
        final BlockState[] palette = Arrays.copyOf(SAMPLE_STATES, palLen);
        final int byteLen = (4096 * flatBits + 7) >>> 3;
        final ByteBuffer buf = ByteBuffer.allocateDirect(byteLen).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < byteLen; i++) {
            buf.put(i, (byte) 0);
        }
        for (int i = 0; i < 4096; i++) {
            final int ord = ordinals4096[i] % palLen;
            if (flatBits == 1) {
                final int bIdx = i >>> 3;
                buf.put(bIdx, (byte) (buf.get(bIdx) | ((ord & 1) << (i & 7))));
            } else if (flatBits == 2) {
                final int bIdx = i >>> 2;
                buf.put(bIdx, (byte) (buf.get(bIdx) | ((ord & 3) << ((i & 3) << 1))));
            } else if (flatBits == 4) {
                final int bIdx = i >>> 1;
                buf.put(bIdx, (byte) (buf.get(bIdx) | ((ord & 0xF) << ((i & 1) << 2))));
            } else if (flatBits == 8) {
                buf.put(i, (byte) (ord & 0xFF));
            } else {
                final int bitPos = i * flatBits;
                for (int b = 0; b < flatBits; b++) {
                    if (((ord >>> b) & 1) != 0) {
                        final int absBit = bitPos + b;
                        final int bIdx = absBit >>> 3;
                        buf.put(bIdx, (byte) (buf.get(bIdx) | (1 << (absBit & 7))));
                    }
                }
            }
        }
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapFlatBufferToActiveSlab(
                buf,
                0,
                flatBits,
                palette,
                -1L,
                "minecraft:overworld",
                arena
            );
        assertNotNull(backing, "Expected ActiveSlab FLAT_BITPACK activation for flatBits=" + flatBits);
        return backing;
    }

    private static GoldLeafOffHeapBlockSectionBacking buildDeltaRoaringBacking(
        final GoldLeafActivePinnedArena arena,
        final int[] runtimeVoxels4096
    ) {
        final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(runtimeVoxels4096);
        assertNotNull(encoded, "Expected non-uniform Delta-Roaring section");
        final int payLen = encoded.payloadByteLength();
        final byte[] wireFrame = encoded.toWireSectionFrameBytes();
        final ByteBuffer src = ByteBuffer.allocateDirect(payLen).order(ByteOrder.LITTLE_ENDIAN);
        src.put(wireFrame, wireFrame.length - payLen, payLen);
        src.flip();
        final int[] palIds = encoded.paletteRuntimeIds();
        final BlockState[] states = new BlockState[palIds.length];
        for (int i = 0; i < palIds.length; i++) {
            states[i] = Block.stateById(palIds[i]);
        }
        final GoldLeafOffHeapBlockSectionBacking backing =
            GoldLeafOffHeapBlockSectionBacking.fromOffHeapDeltaRoaringToActiveSlab(
                src,
                0,
                payLen,
                encoded.curveId(),
                encoded.blockMode(),
                encoded.octreeMask64(),
                states,
                palIds,
                "minecraft:overworld",
                arena
            );
        assertNotNull(backing, "Expected ActiveSlab DELTA_ROARING activation");
        return backing;
    }

    @Test
    void offHeapFlatBitpackGpuWireMatchesHeapAcross12348BitsModesAndDirectReadback() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            4 * 1024 * 1024,
            32L * 1024L * 1024L,
            4
        );
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        final GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter);
        final Random rng = new Random(0x45_0004L);

        int maxBlockId = 0;
        for (final BlockState st : SAMPLE_STATES) {
            maxBlockId = Math.max(maxBlockId, Block.getId(st));
        }
        final boolean[] opaqueMask = new boolean[maxBlockId + 1];
        final boolean[] hiddenOreMask = new boolean[maxBlockId + 1];
        final byte[] pathTypeLut = new byte[maxBlockId + 1];
        Arrays.fill(pathTypeLut, ChunkEpochPathTypeCache.SENTINEL_DYNAMIC_OVERRIDE);
        for (int i = 1; i < SAMPLE_STATES.length; i++) {
            final int id = Block.getId(SAMPLE_STATES[i]);
            opaqueMask[id] = true;
            hiddenOreMask[id] = (i >= 5 && i <= 12);
            pathTypeLut[id] = (byte) (2 + (i % 6));
        }
        pathTypeLut[Block.getId(Blocks.AIR.defaultBlockState())] = 1;
        final int[] replMode1 = new int[] { Block.getId(Blocks.STONE.defaultBlockState()) };
        final int[] replMode2 = new int[] {
            Block.getId(Blocks.STONE.defaultBlockState()),
            Block.getId(Blocks.DIAMOND_ORE.defaultBlockState()),
            Block.getId(Blocks.IRON_ORE.defaultBlockState()),
            Block.getId(Blocks.DEEPSLATE.defaultBlockState())
        };
        final byte[] biomeTrailer = new byte[] { 0, 1 };

        final int[][] cases = {
            { 1, 2 },
            { 2, 4 },
            { 3, 7 },
            { 4, 14 },
            { 8, 24 },
        };

        final List<GoldLeafOffHeapBlockSectionBacking> backings = new ArrayList<>();
        final List<GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot> slots = new ArrayList<>();
        final QsbrReclaimer.EpochPinCounter epochPin = QsbrReclaimer.pinAsyncLease();
        try {
            final List<GpuChunkWirePipeline.PalettedWireSectionInput> offHeapSections = new ArrayList<>();
            final List<GpuChunkWirePipeline.PalettedWireSectionInput> heapSections = new ArrayList<>();
            for (final int[] c : cases) {
                final int flatBits = c[0];
                final int palLen = c[1];
                final int[] ords = new int[4096];
                for (int i = 0; i < 4096; i++) {
                    ords[i] = rng.nextInt(palLen);
                }
                final GoldLeafOffHeapBlockSectionBacking backing = buildFlatBacking(arena, flatBits, palLen, ords);
                backings.add(backing);
                assertTrue(
                    DefaultOffTickChunkPacketController.isColdBackingGpuWireEligible(backing),
                    "Clean FLAT_BITPACK flatBits=" + flatBits + " palLen=" + palLen + " must be GPU-wire eligible (rejectCold==0)"
                );

                final GoldLeafOffHeapBlockSectionBacking.WireLeaseSlot slot = backing.tryCaptureWireLeaseSlot(epochPin.epoch());
                assertNotNull(slot);
                slots.add(slot);
                final MemorySegment offSeg = MemorySegment.ofAddress(slot.payloadAddr).reinterpret(slot.payloadLen);

                final int inBitsHeap = flatBits == 8 ? 8 : 4;
                final SimpleBitStorage heapStorage = new SimpleBitStorage(inBitsHeap, 4096);
                for (int i = 0; i < 4096; i++) {
                    heapStorage.set(i, ords[i]);
                }

                for (final int mode : new int[] {
                    GpuChunkWirePipeline.MODE_CLEAN_WIRE,
                    GpuChunkWirePipeline.MODE_ANTIXRAY_1,
                    GpuChunkWirePipeline.MODE_ANTIXRAY_2
                }) {
                    final int[] repl = mode == GpuChunkWirePipeline.MODE_ANTIXRAY_1
                        ? replMode1
                        : (mode == GpuChunkWirePipeline.MODE_ANTIXRAY_2 ? replMode2 : null);
                    final var offIn = GpuChunkWirePipeline.fromOffHeapFlatSection(
                        (short) 3900,
                        (short) 0,
                        slot.paletteRuntimeIds,
                        flatBits,
                        offSeg,
                        biomeTrailer,
                        mode,
                        hiddenOreMask,
                        opaqueMask,
                        pathTypeLut,
                        repl,
                        null,
                        true,
                        true
                    );
                    final var heapIn = GpuChunkWirePipeline.fromPalettedSection(
                        (short) 3900,
                        (short) 0,
                        slot.paletteRuntimeIds,
                        inBitsHeap,
                        heapStorage.getRaw(),
                        biomeTrailer,
                        mode,
                        hiddenOreMask,
                        opaqueMask,
                        pathTypeLut,
                        repl,
                        null,
                        true,
                        true
                    );
                    assertNotNull(offIn, "fromOffHeapFlatSection returned null for flatBits=" + flatBits + " mode=" + mode);
                    assertNotNull(heapIn);
                    assertTrue(offIn.isOffHeapFlatInput());
                    assertEquals(0, offIn.packedInputLongs().length, "Off-heap GPU wire input must not allocate heap long[]");
                    offHeapSections.add(offIn);
                    heapSections.add(heapIn);
                }
            }

            // Negative eligibility checks: dirty section and DELTA_ROARING must NOT be treated as clean FLAT_BITPACK
            final GoldLeafOffHeapBlockSectionBacking dirtySample = backings.get(3);
            dirtySample.setByIndex(0, SAMPLE_STATES[5]);
            assertFalse(DefaultOffTickChunkPacketController.isColdBackingGpuWireEligible(dirtySample));

            // 1. CPU fallback parity (off-heap vs heap)
            final var cpuOff = GpuChunkWirePipeline.executeChunksBatch(
                List.of(offHeapSections),
                null,
                arbiter,
                null,
                1,
                System.nanoTime()
            ).get(0);
            final var cpuHeap = GpuChunkWirePipeline.executeChunksBatch(
                List.of(heapSections),
                null,
                arbiter,
                null,
                1,
                System.nanoTime()
            ).get(0);
            assertArrayEquals(cpuHeap.chunkWireBytes(), cpuOff.chunkWireBytes(), "CPU off-heap vs heap wire mismatch");
            for (int s = 0; s < offHeapSections.size(); s++) {
                assertArrayEquals(cpuHeap.sectionPathTypeNibbles()[s], cpuOff.sectionPathTypeNibbles()[s]);
            }

            // 2. OpenCL GPU (if available) + direct ByteBuf readback parity & single-owner claim (S-002)
            final var gpuDirectRes = GpuChunkWirePipeline.executeChunksBatch(
                List.of(offHeapSections),
                new boolean[] { true },
                service,
                arbiter,
                service.gpuCircuitBreaker(),
                4,
                System.nanoTime()
            ).get(0);
            final ByteBuf claimed = gpuDirectRes.claimDirectWireBuffer();
            assertNotNull(claimed, "preferDirectPerChunk=true must yield a pooled direct ByteBuf");
            assertNull(gpuDirectRes.claimDirectWireBuffer(), "Second claimDirectWireBuffer() must return null (linear S-002)");
            try {
                final byte[] actual = new byte[claimed.readableBytes()];
                claimed.getBytes(claimed.readerIndex(), actual);
                assertArrayEquals(
                    cpuHeap.chunkWireBytes(),
                    actual,
                    "GPU/direct off-heap ActiveSlab wire mismatch (executedOnGpu=" + gpuDirectRes.executedOnGpu() + ")"
                );
            } finally {
                ReferenceCountUtil.safeRelease(claimed);
            }
            System.out.printf(
                "[Gate4A-GpuWireOffHeap] sections=%d executedOnGpu=%s wireBytes=%d%n",
                offHeapSections.size(),
                gpuDirectRes.executedOnGpu(),
                cpuHeap.chunkWireBytes().length
            );
        } finally {
            for (final var slot : slots) {
                slot.release();
            }
            QsbrReclaimer.releaseAsyncLease(epochPin);
            for (final var b : backings) {
                b.releaseSnapshotLease();
            }
            service.close();
        }
    }

    @Test
    void autosaveOffHeapLeaseMatchesHeapSnapshotAcrossFlatDeltaRoaringDirtyOverlaysAndHotLongs() throws Exception {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            4 * 1024 * 1024,
            32L * 1024L * 1024L,
            4
        );
        final GoldLeafWorkloadArbiter arbiter = newArbiter();
        final GoldLeafComputeServiceImpl service = newService(this.tempDir, arbiter);
        final ComputeService.ComputeKernelHandle handle = service.isGpuInitializedAndAvailable()
            ? service.openBuiltInKernel("test:gate4a_autosave", LcaSectionPackKernel.KERNEL_ID)
            : null;
        final Random rng = new Random(0x45_A05AL);
        final List<GoldLeafOffHeapBlockSectionBacking> backings = new ArrayList<>();
        final List<LcaSectionPackKernel.SectionInput> offHeapInputs = new ArrayList<>();
        final List<int[]> expectedVoxels = new ArrayList<>();
        try {
            // 1. Clean 2-bit FLAT_BITPACK
            final int[] ords2 = new int[4096];
            for (int i = 0; i < 4096; i++) {
                ords2[i] = (i >>> 8) & 3;
            }
            final var flat2 = buildFlatBacking(arena, 2, 4, ords2);
            backings.add(flat2);

            // 2. Dirty 4-bit FLAT_BITPACK with linear OffHeapDirtyOverlay (<= 8 edits + brand-new runtime state IDs)
            final int[] ords4Lin = new int[4096];
            for (int i = 0; i < 4096; i++) {
                ords4Lin[i] = rng.nextInt(5);
            }
            final var flat4Lin = buildFlatBacking(arena, 4, 5, ords4Lin);
            backings.add(flat4Lin);
            flat4Lin.setByIndex(17, SAMPLE_STATES[7]);
            flat4Lin.setByIndex(512, SAMPLE_STATES[8]);
            flat4Lin.setByIndex(2047, SAMPLE_STATES[9]);
            flat4Lin.setByIndex(17, SAMPLE_STATES[10]); // overwrite same pos12 in linear mode

            // 3. Dirty 4-bit FLAT_BITPACK with Fibonacci-hashed OffHeapDirtyOverlay (>= 14 edits)
            final int[] ords4Hash = new int[4096];
            for (int i = 0; i < 4096; i++) {
                ords4Hash[i] = rng.nextInt(4);
            }
            final var flat4Hash = buildFlatBacking(arena, 4, 4, ords4Hash);
            backings.add(flat4Hash);
            for (int e = 0; e < 18; e++) {
                flat4Hash.setByIndex((e * 193) & 4095, SAMPLE_STATES[4 + (e % 6)]);
            }

            // 4. Dirty DELTA_ROARING (H3 octant cluster + linear/hash dirty edits)
            final int[] drVoxels = new int[4096];
            final int stoneId = Block.getId(SAMPLE_STATES[1]);
            Arrays.fill(drVoxels, stoneId);
            for (int y = 4; y < 8; y++) {
                for (int z = 4; z < 8; z++) {
                    for (int x = 4; x < 8; x++) {
                        drVoxels[(y << 8) | (z << 4) | x] = Block.getId(SAMPLE_STATES[2 + ((x + y + z) & 3)]);
                    }
                }
            }
            final var drBacking = buildDeltaRoaringBacking(arena, drVoxels);
            backings.add(drBacking);
            for (int e = 0; e < 12; e++) {
                drBacking.setByIndex((e * 257) & 4095, SAMPLE_STATES[6 + (e % 4)]);
            }

            // 5. > 16 distinct states must return null fail-closed and not leak pins (S-002)
            final int[] ords20 = new int[4096];
            for (int i = 0; i < 4096; i++) {
                ords20[i] = i % 20;
            }
            final var flat20 = buildFlatBacking(arena, 8, 20, ords20);
            backings.add(flat20);
            assertNull(
                AutosaveLcaPackCoordinator.tryLeaseFromOffHeapBacking(flat20),
                "> 16 distinct states must fail closed to null"
            );

            for (final var backing : List.of(flat2, flat4Lin, flat4Hash, drBacking)) {
                final LcaSectionPackKernel.SectionInput leased =
                    AutosaveLcaPackCoordinator.tryLeaseFromOffHeapBacking(backing);
                assertNotNull(leased);
                assertTrue(leased.isOffHeapBacked());
                assertFalse(leased.hasHeapOrdinalArray(), "Off-heap autosave lease must not hold heap byte[4096]");
                offHeapInputs.add(leased);
                final int[] exp = new int[4096];
                for (int v = 0; v < 4096; v++) {
                    exp[v] = Block.getId(backing.getByIndex(v));
                }
                expectedVoxels.add(exp);
            }

            // 6. Hot 4-bit long[256] zero-byte[] input
            final int[] hotPal = new int[] {
                Block.getId(SAMPLE_STATES[0]),
                Block.getId(SAMPLE_STATES[1]),
                Block.getId(SAMPLE_STATES[5]),
                Block.getId(SAMPLE_STATES[6])
            };
            final SimpleBitStorage hotStorage = new SimpleBitStorage(4, 4096);
            final int[] hotExpected = new int[4096];
            for (int i = 0; i < 4096; i++) {
                final int o = (i * 7 + (i >>> 6)) & 3;
                hotStorage.set(i, o);
                hotExpected[i] = hotPal[o];
            }
            final LcaSectionPackKernel.SectionInput hotInput =
                AutosaveLcaPackCoordinator.fromHot4BitLongs(hotStorage.getRaw(), hotPal);
            assertNotNull(hotInput);
            assertFalse(hotInput.hasHeapOrdinalArray(), "Hot 4-bit input must not hold heap byte[4096]");
            offHeapInputs.add(hotInput);
            expectedVoxels.add(hotExpected);

            // Pack via BOTH packBatch (CPU/GPU) and packBatchToSlab (ATTACH_RAM)
            final AutosaveLcaPackCoordinator.BatchResult batchRes = AutosaveLcaPackCoordinator.packBatch(
                offHeapInputs,
                arbiter,
                service,
                handle,
                System.nanoTime()
            );
            assertEquals(offHeapInputs.size(), batchRes.sections().size());
            for (int i = 0; i < offHeapInputs.size(); i++) {
                final var dec = batchRes.sections().get(i);
                final int[] exp = expectedVoxels.get(i);
                assertEquals(LcaSectionPackKernel.OUT_MODE_DELTA_ROARING, dec.outMode());
                assertNotNull(dec.lcaSection());
                final int[] decOrds = new int[4096];
                dec.lcaSection().materializeOrdinals(decOrds);
                final int[] decPal = dec.lcaSection().paletteRuntimeIds();
                for (int v = 0; v < 4096; v++) {
                    assertEquals(exp[v], decPal[decOrds[v]], "Mismatch section=" + i + " voxel=" + v);
                }
            }

            final AutosaveLcaPackCoordinator.SlabBatchResult slabRes = AutosaveLcaPackCoordinator.packBatchToSlab(
                offHeapInputs,
                SectionPackSink.ATTACH_RAM,
                arbiter,
                service,
                handle,
                arena,
                System.nanoTime()
            );
            assertEquals(offHeapInputs.size(), slabRes.slices().size());
            for (int i = 0; i < slabRes.slices().size(); i++) {
                final var slice = slabRes.slices().get(i);
                try {
                    final GoldLeafOffHeapBlockSectionBacking activated = slice.tryActivateOffHeap("minecraft:overworld");
                    assertNotNull(activated);
                    try {
                        final int[] exp = expectedVoxels.get(i);
                        for (int v = 0; v < 4096; v++) {
                            assertEquals(exp[v], Block.getId(activated.getByIndex(v)), "Slab mismatch section=" + i + " v=" + v);
                        }
                    } finally {
                        activated.releaseSnapshotLease();
                    }
                } finally {
                    slice.releaseAttachPin();
                }
            }

            // Verify concurrent writeToDirectSlot vs close() race safety (DSN-1, S-002)
            final LcaSectionPackKernel.SectionInput raceInput =
                AutosaveLcaPackCoordinator.tryLeaseFromOffHeapBacking(flat4Hash);
            assertNotNull(raceInput);
            final ExecutorService exec = Executors.newFixedThreadPool(2);
            try {
                final CountDownLatch go = new CountDownLatch(1);
                final Future<?> reader = exec.submit(() -> {
                    try {
                        go.await();
                        final byte[] scratch = new byte[4096];
                        raceInput.writeToDirectSlot(MemorySegment.ofArray(scratch), 0L);
                    } catch (final IllegalStateException expectedIfClosedFirst) {
                        // Fail-closed after close() is valid
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                final Future<?> closer = exec.submit(() -> {
                    try {
                        go.await();
                        raceInput.releaseOffHeap();
                        raceInput.releaseOffHeap(); // idempotent double-close
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                go.countDown();
                reader.get(5, TimeUnit.SECONDS);
                closer.get(5, TimeUnit.SECONDS);
            } finally {
                exec.shutdownNow();
            }

            System.out.printf(
                "[Gate4A-AutosaveOffHeap] sections=%d gpuPacked=%d cpuFallback=%d%n",
                offHeapInputs.size(),
                slabRes.gpuPackedCount(),
                slabRes.cpuFallbackCount()
            );
        } finally {
            for (final var in : offHeapInputs) {
                in.releaseOffHeap();
            }
            for (final var b : backings) {
                b.releaseSnapshotLease();
            }
            if (handle != null) {
                handle.close();
            }
            service.close();
        }
    }

    @Test
    void adr045DirectWireReducesHeapAllocationRateAndAcceleratesChunkSendThroughput() {
        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(
            4 * 1024 * 1024,
            32L * 1024L * 1024L,
            4
        );
        final Random rng = new Random(0x45_AB04L);
        final int sectionCount = 24;
        final List<GoldLeafOffHeapBlockSectionBacking> backings = new ArrayList<>();
        final LevelChunkSection[] sections = new LevelChunkSection[sectionCount];
        final Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(
            new net.minecraft.core.IdMap<>() {
                private final Holder<Biome> dummy = Holder.direct(null);

                @Override
                public int getId(final Holder<Biome> value) {
                    return 0;
                }

                @Override
                public Holder<Biome> byId(final int id) {
                    return this.dummy;
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<Holder<Biome>> iterator() {
                    return List.of(this.dummy).iterator();
                }
            }
        );

        try {
            for (int s = 0; s < sectionCount; s++) {
                final PalettedContainer<BlockState> states = new PalettedContainer<>(
                    Blocks.AIR.defaultBlockState(),
                    Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
                );
                final PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(
                    biomeStrategy.globalMap().byId(0),
                    biomeStrategy
                );
                final LevelChunkSection sec = new LevelChunkSection(states, biomes);
                if (s < 16) {
                    final int[] ords = new int[4096];
                    for (int i = 0; i < 4096; i++) {
                        ords[i] = rng.nextInt(10);
                    }
                    final var backing = buildFlatBacking(arena, 4, 10, ords);
                    if (s % 4 == 0) {
                        for (int e = 0; e < 6; e++) {
                            backing.setByIndex((e * 173) & 4095, SAMPLE_STATES[10 + (e % 4)]);
                        }
                    }
                    backings.add(backing);
                    sec.paper$swapDirectBacking(sec.paper$getSectionEpoch(), backing, SAMPLE_STATES[0]);
                }
                sections[s] = sec;
            }

            final ZeroOverheadChunk stubChunk = ZeroOverheadChunk.create(sections);

            final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true);
            final ThreadMXBean threadBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long tid = Thread.currentThread().threadId();

            // Warmup both paths (pre-ADR-045 2-pass Java + snapshotCopy vs ADR-045 ChunkWireLease + C11 SIMD + direct ByteBuf)
            for (int w = 0; w < 20; w++) {
                final var snaps = captureLegacySnapshots(stubChunk);
                final byte[] legacyBytes = encodeLegacy2PassJava(snaps);
                releaseLegacySnapshots(snaps);
                assertTrue(legacyBytes.length > 0);
                try (ChunkWireLease lease = DeferredChunkSectionCodec.captureChunkWireLease(stubChunk)) {
                    final ByteBuf direct = DeferredChunkSectionCodec.encodeChunkWireLeaseToDirect(lease, alloc);
                    assertEquals(legacyBytes.length, direct.readableBytes());
                    ReferenceCountUtil.safeRelease(direct);
                }
            }

            final int iterations = 120;
            final long legacyAllocStart = threadBean.getThreadAllocatedBytes(tid);
            final long legacyTimeStart = System.nanoTime();
            long legacyChecksum = 0L;
            for (int i = 0; i < iterations; i++) {
                final var snaps = captureLegacySnapshots(stubChunk);
                final byte[] legacyBytes = encodeLegacy2PassJava(snaps);
                legacyChecksum += legacyBytes.length;
                releaseLegacySnapshots(snaps);
            }
            final long legacyElapsedNs = System.nanoTime() - legacyTimeStart;
            final long legacyAllocBytes = Math.max(1L, threadBean.getThreadAllocatedBytes(tid) - legacyAllocStart);

            final long adr045AllocStart = threadBean.getThreadAllocatedBytes(tid);
            final long adr045TimeStart = System.nanoTime();
            long adr045Checksum = 0L;
            for (int i = 0; i < iterations; i++) {
                try (ChunkWireLease lease = DeferredChunkSectionCodec.captureChunkWireLease(stubChunk)) {
                    final ByteBuf direct = DeferredChunkSectionCodec.encodeChunkWireLeaseToDirect(lease, alloc);
                    adr045Checksum += direct.readableBytes();
                    ReferenceCountUtil.safeRelease(direct);
                }
            }
            final long adr045ElapsedNs = System.nanoTime() - adr045TimeStart;
            final long adr045AllocBytes = Math.max(1L, threadBean.getThreadAllocatedBytes(tid) - adr045AllocStart);

            assertEquals(legacyChecksum, adr045Checksum, "Wire byte count mismatch between legacy and ADR-045 direct path");
            final double allocReductionX = (double) legacyAllocBytes / (double) adr045AllocBytes;
            final double speedupX = (double) legacyElapsedNs / (double) Math.max(1L, adr045ElapsedNs);
            final double legacyCps = (iterations * 1e9) / Math.max(1L, legacyElapsedNs);
            final double adr045Cps = (iterations * 1e9) / Math.max(1L, adr045ElapsedNs);

            // Verify zero pooled direct ByteBuf leaks (S-002)
            assertEquals(0L, alloc.pinnedDirectMemory(), "Isolated PooledByteBufAllocator must have 0 pinned direct bytes");
            long activeDirectAllocs = 0L;
            for (final var arenaMetric : alloc.metric().directArenas()) {
                activeDirectAllocs += arenaMetric.numActiveAllocations();
            }
            assertEquals(0L, activeDirectAllocs, "All pooled direct ByteBuf allocations must be released (S-002)");

            System.out.printf(
                "[Gate4A-ChunkWireAB] legacyAlloc=%d B/ch adr045Alloc=%d B/ch allocReduction=%.2fx legacyCps=%.0f ch/s adr045Cps=%.0f ch/s speedup=%.2fx%n",
                legacyAllocBytes / iterations,
                adr045AllocBytes / iterations,
                allocReductionX,
                legacyCps,
                adr045Cps,
                speedupX
            );
            assertTrue(
                allocReductionX >= 3.0,
                "Expected >= 3.0x Java heap allocation reduction with ChunkWireLease + direct ByteBuf, got " + allocReductionX
            );
            assertTrue(
                speedupX >= 1.15,
                "Expected >= 1.15x chunk-send throughput speedup (Gate 10), got " + speedupX
            );
        } finally {
            for (final var b : backings) {
                b.releaseSnapshotLease();
            }
        }
    }

    private static ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] captureLegacySnapshots(
        final LevelChunk chunk
    ) {
        final int count = chunk.paper$getSectionCountRaw();
        final var snaps = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[count];
        for (int i = 0; i < count; i++) {
            final LevelChunkSection sec = chunk.paper$getSectionIfMaterialized(i);
            final var directCold = sec.paper$getDirectBacking();
            if (directCold != null) {
                snaps[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    sec.goldleaf$getNonEmptyBlockCount(),
                    sec.goldleaf$getFluidCount(),
                    directCold.snapshotCopy(),
                    null,
                    null,
                    sec.getBiomes().copy()
                );
            } else {
                snaps[i] = new ClientboundLevelChunkPacketData.SectionEncodeSnapshot(
                    sec.goldleaf$getNonEmptyBlockCount(),
                    sec.goldleaf$getFluidCount(),
                    null,
                    null,
                    sec.getStates().copy(),
                    sec.getBiomes().copy()
                );
            }
        }
        return snaps;
    }

    private static byte[] encodeLegacy2PassJava(
        final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snaps
    ) {
        int size = 0;
        for (final var snap : snaps) {
            size += snap.serializedSize();
        }
        final byte[] out = new byte[size];
        final ByteBuf wrapped = Unpooled.wrappedBuffer(out);
        wrapped.writerIndex(0);
        final FriendlyByteBuf fbb = new FriendlyByteBuf(wrapped);
        for (int i = 0; i < snaps.length; i++) {
            snaps[i].writeTo(fbb, i);
        }
        return out;
    }

    private static void releaseLegacySnapshots(final ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] snaps) {
        for (final var s : snaps) {
            if (s != null) {
                s.release();
            }
        }
    }

    private static final class ZeroOverheadChunk extends LevelChunk {
        private LevelChunkSection[] testSections;

        private ZeroOverheadChunk() {
            super(null, null);
        }

        static ZeroOverheadChunk create(final LevelChunkSection[] sections) {
            try {
                final var f = Unsafe.class.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                final Unsafe u = (Unsafe) f.get(null);
                final ZeroOverheadChunk inst = (ZeroOverheadChunk) u.allocateInstance(ZeroOverheadChunk.class);
                inst.testSections = sections;
                return inst;
            } catch (final ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi paper$getSparseDescriptor() {
            return null;
        }

        @Override
        public int paper$getSectionCountRaw() {
            return this.testSections.length;
        }

        @Override
        public LevelChunkSection paper$getSectionIfMaterialized(final int index) {
            return this.testSections[index];
        }

        @Override
        public LevelChunkSection getSection(final int index) {
            return this.testSections[index];
        }
    }
}
