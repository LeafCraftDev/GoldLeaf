package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.GoldLeafActivePinnedArena;
import dev.leafcraft.goldleaf.storage.GoldLeafOffHeapBlockSectionBacking;
import io.github.dailystruggle.anvil.LcaBlockSection;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class OffTickAntiXrayTest {

    private static final int AIR = 0;
    private static final int STONE = 1;
    private static final int DIAMOND_ORE = 2;

    @Test
    void chunkPacketPlanDetectsSectionEpochInvalidation() {
        final OffTickChunkPacketController.SectionSnapshot[] snaps = new OffTickChunkPacketController.SectionSnapshot[] {
            new OffTickChunkPacketController.SectionSnapshot(0, 10, false, 4, 0xFFFFL),
            new OffTickChunkPacketController.SectionSnapshot(1, 3, true, 1, 0L)
        };
        final OffTickChunkPacketController.ChunkPacketPlan plan =
            new OffTickChunkPacketController.ChunkPacketPlan(5, -7, true, snaps);

        assertFalse(plan.isStale(new int[] {10, 3}));
        assertTrue(plan.isStale(new int[] {11, 3}), "Mutated section epoch must invalidate plan");
        assertTrue(plan.isStale(new int[] {10}), "Mismatched section count must invalidate plan");
        assertTrue(plan.section(1).isUniformOrEmpty());
        assertFalse(plan.section(0).isUniformOrEmpty());
    }

    @Test
    void offTickSubmissionRunsOnDedicatedDaemonWorkerThread() throws Exception {
        final OffTickChunkPacketController.ChunkPacketPlan plan =
            new OffTickChunkPacketController.ChunkPacketPlan(
                1,
                2,
                true,
                new OffTickChunkPacketController.SectionSnapshot[0]
            );
        final String workerThreadName = OffTickChunkPacketController.submitOffTick(
            plan,
            p -> Thread.currentThread().getName()
        ).get(5, TimeUnit.SECONDS);

        assertTrue(
            workerThreadName.startsWith("GoldLeaf-ChunkEncode-"),
            "Expected GoldLeaf-ChunkEncode-* worker thread, got " + workerThreadName
        );
    }

    @Test
    void lcaAntiXrayFastPathClassifiesUniformOccludedAndOreSections() {
        final boolean[] hiddenOres = new boolean[4];
        hiddenOres[DIAMOND_ORE] = true;

        assertEquals(
            LcaAntiXrayFastPath.SectionAction.SKIP_UNIFORM_OR_NO_ORES,
            LcaAntiXrayFastPath.classifySection(true, new int[] {AIR}, hiddenOres, 1, false, false)
        );
        assertEquals(
            LcaAntiXrayFastPath.SectionAction.SKIP_UNIFORM_OR_NO_ORES,
            LcaAntiXrayFastPath.classifySection(false, new int[] {AIR, STONE}, hiddenOres, 1, false, false)
        );
        assertEquals(
            LcaAntiXrayFastPath.SectionAction.BYPASS_NEGOTIATED_OCCLUSION,
            LcaAntiXrayFastPath.classifySection(false, new int[] {STONE, DIAMOND_ORE}, hiddenOres, 2, true, true)
        );
        assertEquals(
            LcaAntiXrayFastPath.SectionAction.OBFUSCATE_WITH_OCTREE,
            LcaAntiXrayFastPath.classifySection(false, new int[] {STONE, DIAMOND_ORE}, hiddenOres, 1, false, false)
        );
    }

    @Test
    void lcaAntiXrayObfuscatesOccludedOresSkipsEmptySubCubesAndRevealsOnBlockBreak() {
        final boolean[] hiddenOres = new boolean[4];
        hiddenOres[DIAMOND_ORE] = true;
        final boolean[] opaque = new boolean[4];
        opaque[STONE] = true;
        opaque[DIAMOND_ORE] = true;

        final int[] blocks = new int[LcaAntiXrayFastPath.SECTION_BLOCKS];
        Arrays.fill(blocks, AIR);

        // Build a solid 3x3x3 stone cube around (6, 6, 6) with DIAMOND_ORE at center (6, 6, 6)
        for (int y = 5; y <= 7; y++) {
            for (int z = 5; z <= 7; z++) {
                for (int x = 5; x <= 7; x++) {
                    blocks[(y << 8) | (z << 4) | x] = STONE;
                }
            }
        }
        final int occludedOreIdx = (6 << 8) | (6 << 4) | 6;
        blocks[occludedOreIdx] = DIAMOND_ORE;

        // Place an exposed DIAMOND_ORE at (10, 10, 10) surrounded by air
        final int exposedOreIdx = (10 << 8) | (10 << 4) | 10;
        blocks[exposedOreIdx] = DIAMOND_ORE;

        final long octreeMask = LcaAntiXrayFastPath.computeOctreeOccupancyMask64(blocks, AIR);
        final int[] obfuscated = new int[LcaAntiXrayFastPath.SECTION_BLOCKS];
        final LcaAntiXrayFastPath.ObfuscationStats stats = LcaAntiXrayFastPath.obfuscateEngineMode1(
            blocks,
            obfuscated,
            octreeMask,
            hiddenOres,
            opaque,
            STONE,
            false
        );

        assertEquals(1, stats.blocksObfuscated(), "Only the fully occluded ore should be masked");
        assertTrue(stats.subCubesSkipped() >= 60, "Empty 4x4x4 sub-cubes should be skipped via octreeOccupancyMask64");
        assertEquals(STONE, obfuscated[occludedOreIdx], "Occluded ore must be replaced by stone");
        assertEquals(DIAMOND_ORE, obfuscated[exposedOreIdx], "Exposed ore must remain visible");

        // Break adjacent stone at (7, 6, 6): verify neighbor reveal finds (6, 6, 6) immediately
        final int[] revealed = LcaAntiXrayFastPath.findRevealedOreNeighborsOnBreak(blocks, 7, 6, 6, hiddenOres);
        assertEquals(1, revealed.length);
        assertEquals(occludedOreIdx, revealed[0]);

        // After breaking (7, 6, 6) to AIR, re-obfuscating must NOT hide (6, 6, 6)
        blocks[(6 << 8) | (6 << 4) | 7] = AIR;
        final int[] afterBreak = new int[LcaAntiXrayFastPath.SECTION_BLOCKS];
        LcaAntiXrayFastPath.obfuscateEngineMode1(
            blocks,
            afterBreak,
            LcaAntiXrayFastPath.computeOctreeOccupancyMask64(blocks, AIR),
            hiddenOres,
            opaque,
            STONE,
            false
        );
        assertEquals(DIAMOND_ORE, afterBreak[occludedOreIdx], "Ore exposed by block break must not be hidden");
    }

    @Test
    void defaultControllerDispatchesFreshPacketInOrderAndFallsBackOnStaleOrError() {
        final DefaultOffTickChunkPacketController controller = new DefaultOffTickChunkPacketController();
        final ServerGamePacketListenerImpl connection = Mockito.mock(ServerGamePacketListenerImpl.class);
        final LevelChunk chunk = Mockito.mock(LevelChunk.class);
        final LevelChunkSection section = Mockito.mock(LevelChunkSection.class);
        final ClientboundLevelChunkWithLightPacket packet = Mockito.mock(ClientboundLevelChunkWithLightPacket.class);

        Mockito.when(connection.isAcceptingMessages()).thenReturn(true);
        Mockito.when(chunk.getSections()).thenReturn(new LevelChunkSection[] {section});
        Mockito.when(section.paper$getSectionEpoch()).thenReturn(7);

        final OffTickChunkPacketController.ChunkPacketPlan plan =
            new OffTickChunkPacketController.ChunkPacketPlan(
                3,
                -4,
                true,
                new OffTickChunkPacketController.SectionSnapshot[] {
                    new OffTickChunkPacketController.SectionSnapshot(0, 7, false, 4, 1L)
                }
            );

        // Fresh plan: sends packet immediately in FIFO order and returns true
        assertTrue(controller.dispatchPreparedPacket(connection, chunk, plan, packet));
        Mockito.verify(connection, Mockito.times(1)).send(packet);
        assertEquals(1L, controller.offTickSentCount());
        assertEquals(0L, controller.staleFallbackCount());

        // Stale section epoch: must return false so PlayerChunkSender falls back synchronously (never drop chunk)
        Mockito.when(section.paper$getSectionEpoch()).thenReturn(8);
        assertFalse(controller.dispatchPreparedPacket(connection, chunk, plan, packet));
        Mockito.verify(connection, Mockito.times(1)).send(packet);
        assertEquals(1L, controller.offTickSentCount());
        assertEquals(1L, controller.staleFallbackCount());

        // Send exception: must return false so PlayerChunkSender falls back synchronously (S-004)
        Mockito.when(section.paper$getSectionEpoch()).thenReturn(7);
        Mockito.doThrow(new IllegalStateException("simulated send fault")).when(connection).send(packet);
        assertFalse(controller.dispatchPreparedPacket(connection, chunk, plan, packet));
        assertEquals(1L, controller.offTickSentCount());
        assertEquals(2L, controller.staleFallbackCount());

        // Closed connection: returns false without sending
        Mockito.when(connection.isAcceptingMessages()).thenReturn(false);
        assertFalse(controller.dispatchPreparedPacket(connection, chunk, plan, packet));
        assertEquals(2L, controller.staleFallbackCount());
    }

    @Test
    void prepareAndDispatchAsyncOffloadsToWorkerPoolAndFallsBackOnStaleOrWorkerError() throws Exception {
        final DefaultOffTickChunkPacketController controller = new DefaultOffTickChunkPacketController();
        final ServerGamePacketListenerImpl connection = Mockito.mock(ServerGamePacketListenerImpl.class);
        final LevelChunk chunk = Mockito.mock(LevelChunk.class);
        final LevelChunkSection section = Mockito.mock(LevelChunkSection.class);
        final ClientboundLevelChunkWithLightPacket packet = Mockito.mock(ClientboundLevelChunkWithLightPacket.class);

        Mockito.when(connection.isAcceptingMessages()).thenReturn(true);
        Mockito.when(chunk.getSections()).thenReturn(new LevelChunkSection[] {section});
        Mockito.when(section.paper$getSectionEpoch()).thenReturn(12);

        final OffTickChunkPacketController.ChunkPacketPlan plan =
            new OffTickChunkPacketController.ChunkPacketPlan(
                4,
                -2,
                true,
                new OffTickChunkPacketController.SectionSnapshot[] {
                    new OffTickChunkPacketController.SectionSnapshot(0, 12, false, 3, ~0L)
                }
            );

        final java.util.concurrent.atomic.AtomicReference<String> workerThread = new java.util.concurrent.atomic.AtomicReference<>();
        final boolean sent = controller.prepareAndDispatchAsync(connection, chunk, plan, p -> {
            workerThread.set(Thread.currentThread().getName());
            return packet;
        }).get(5, TimeUnit.SECONDS);

        assertTrue(sent);
        assertTrue(workerThread.get() != null && workerThread.get().startsWith("GoldLeaf-ChunkEncode-"));
        assertEquals(1L, controller.offTickSentCount());

        // Worker exception must fail closed (false + staleFallbackCount++)
        final boolean failed = controller.prepareAndDispatchAsync(connection, chunk, plan, p -> {
            throw new IllegalStateException("simulated encoder error");
        }).get(5, TimeUnit.SECONDS);
        assertFalse(failed);
        assertEquals(1L, controller.staleFallbackCount());

        // Stale epoch detected after async preparation
        Mockito.when(section.paper$getSectionEpoch()).thenReturn(13);
        final boolean stale = controller.prepareAndDispatchAsync(connection, chunk, plan, p -> packet)
            .get(5, TimeUnit.SECONDS);
        assertFalse(stale);
        assertEquals(2L, controller.staleFallbackCount());
    }

    @Test
    void deferredWireEncodeMatchesVanillaBitForBitAcrossDeltaRoaringFlatBitpackAndDirtySections() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState dirt = Blocks.DIRT.defaultBlockState();
        final BlockState oak = Blocks.OAK_PLANKS.defaultBlockState();
        final BlockState[] pal = new BlockState[] {air, stone, dirt, oak};
        final int[] palIds = new int[] {Block.getId(air), Block.getId(stone), Block.getId(dirt), Block.getId(oak)};

        final int[] voxels = new int[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final int yzx = (y << 8) | (z << 4) | x;
                    voxels[yzx] = (y < 6) ? palIds[1] : (y < 9 ? palIds[2] : (x == z && y == 10 ? palIds[3] : palIds[0]));
                }
            }
        }
        final LcaBlockSection encodedDr = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
        assertNotNull(encodedDr);

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(1024 * 1024, 2L * 1024L * 1024L, 2);
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, 65536);
        try {
            final int drLen = encodedDr.payloadByteLength();
            final byte[] drWire = encodedDr.toWireSectionFrameBytes();
            final int drSrcOff = drWire.length - drLen;
            final int drOff = slab.commitBytes(drLen);
            final ByteBuffer slabBuf = slab.buffer();
            slabBuf.put(drOff, drWire, drSrcOff, drLen);
            final int[] drPalIds = encodedDr.paletteRuntimeIds();
            final BlockState[] drPal = new BlockState[drPalIds.length];
            for (int i = 0; i < drPalIds.length; i++) {
                drPal[i] = Block.stateById(drPalIds[i]);
            }
            final GoldLeafOffHeapBlockSectionBacking drBacking =
                GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    slab,
                    slabBuf,
                    drOff,
                    drLen,
                    encodedDr.curveId(),
                    encodedDr.blockMode(),
                    encodedDr.octreeMask64(),
                    drPal,
                    drPalIds,
                    "test"
                );
            assertNotNull(drBacking);

            // Clean Delta-Roaring parity against reference PalettedContainer
            final Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            final PalettedContainer<BlockState> refContainer = new PalettedContainer<>(air, strategy);
            for (int i = 0; i < 4096; i++) {
                refContainer.set(i, Block.stateById(voxels[i]));
            }
            assertVanillaWireParity(drBacking, refContainer);

            // Prime READ_CACHE and verify bit-exact parity on READ_CACHE hit path
            for (int r = 0; r < 6; r++) {
                drBacking.queryVoxelOrdinal(r);
            }
            assertVanillaWireParity(drBacking, refContainer);

            // Dirty overlay parity + per-thread WireScratch dirty cache reuse
            drBacking.set(3, 5, 7, oak);
            drBacking.set(1, 2, 3, dirt);
            refContainer.set(3, 5, 7, oak);
            refContainer.set(1, 2, 3, dirt);
            assertVanillaWireParity(drBacking, refContainer);

            // Flat-bitpack direct streaming parity
            final byte[] flatPacked = new byte[2048];
            for (int i = 0; i < 4096; i++) {
                final int ord = (i * 7 + (i >>> 4)) & 3;
                final int byteIdx = i >>> 1;
                if ((i & 1) == 0) {
                    flatPacked[byteIdx] |= (byte) ord;
                } else {
                    flatPacked[byteIdx] |= (byte) (ord << 4);
                }
            }
            final int flatOff = slab.commitBytes(flatPacked.length);
            for (int i = 0; i < flatPacked.length; i++) {
                slabBuf.put(flatOff + i, flatPacked[i]);
            }
            final GoldLeafOffHeapBlockSectionBacking flatBacking =
                GoldLeafOffHeapBlockSectionBacking.tryActivateFlatBitpackFromOffHeap(
                    slab,
                    slabBuf,
                    flatOff,
                    flatPacked.length,
                    4,
                    pal,
                    palIds,
                    "test"
                );
            assertNotNull(flatBacking);
            final PalettedContainer<BlockState> flatRef = new PalettedContainer<>(air, strategy);
            for (int i = 0; i < 4096; i++) {
                flatRef.set(i, pal[(i * 7 + (i >>> 4)) & 3]);
            }
            assertVanillaWireParity(flatBacking, flatRef);

            // Snapshot lease release check (S-002): snapshotCopy + releaseSnapshotLease returns liveRefCount cleanly
            final int refsBefore = slab.liveRefCount();
            final var snap = drBacking.snapshotCopy();
            assertNotNull(snap);
            assertEquals(refsBefore + 1, slab.liveRefCount());
            snap.releaseSnapshotLease();
            assertEquals(refsBefore, slab.liveRefCount());
            // Idempotent second release must not underflow
            snap.releaseSnapshotLease();
            assertEquals(refsBefore, slab.liveRefCount());

            drBacking.releaseSnapshotLease();
            flatBacking.releaseSnapshotLease();
            assertEquals(0, slab.liveRefCount());
        } finally {
            arena.returnWriterSlab(slab);
        }
    }

    private static void assertVanillaWireParity(
        final GoldLeafOffHeapBlockSectionBacking backing,
        final PalettedContainer<BlockState> refContainer
    ) {
        final int expectedSize = backing.getSerializedSize(Block.BLOCK_STATE_REGISTRY);
        final byte[] actualBytes = new byte[expectedSize];
        final ByteBuf raw = Unpooled.wrappedBuffer(actualBytes);
        raw.writerIndex(0);
        backing.writeVanilla(new FriendlyByteBuf(raw), Block.BLOCK_STATE_REGISTRY);
        assertEquals(expectedSize, raw.writerIndex(), "writeVanilla must fill exact getSerializedSize() bytes");

        // Round-trip deserialize via vanilla PalettedContainer#read and verify all 4,096 voxels match refContainer
        final Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        final PalettedContainer<BlockState> decoded = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        decoded.read(new FriendlyByteBuf(Unpooled.wrappedBuffer(actualBytes)));
        for (int i = 0; i < 4096; i++) {
            assertEquals(refContainer.get(i), decoded.get(i), "Voxel mismatch at yzx=" + i);
        }
    }

    @Test
    void deferredPacketFailClosedRecoveryReleasesSnapshotsAndFlushesChannel() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        final GoldLeafActivePinnedArena arena = new GoldLeafActivePinnedArena(1024 * 1024, 2L * 1024L * 1024L, 2);
        final GoldLeafActivePinnedArena.ActiveSlab slab = arena.checkoutWriterSlab(-1, 65536);
        try {
            final BlockState air = Blocks.AIR.defaultBlockState();
            final BlockState stone = Blocks.STONE.defaultBlockState();
            final int[] voxels = new int[4096];
            Arrays.fill(voxels, 0, 2048, Block.getId(stone));
            Arrays.fill(voxels, 2048, 4096, Block.getId(air));
            final LcaBlockSection encoded = LcaBlockSection.encodeFromRuntimeVoxels(voxels);
            assertNotNull(encoded);
            final int payLen = encoded.payloadByteLength();
            final byte[] wire = encoded.toWireSectionFrameBytes();
            final int off = slab.commitBytes(payLen);
            slab.buffer().put(off, wire, wire.length - payLen, payLen);
            final int[] pIds = encoded.paletteRuntimeIds();
            final BlockState[] pal = new BlockState[] {Block.stateById(pIds[0]), Block.stateById(pIds[1])};
            final GoldLeafOffHeapBlockSectionBacking backing =
                GoldLeafOffHeapBlockSectionBacking.tryActivateFromOffHeap(
                    slab, slab.buffer(), off, payLen, encoded.curveId(), encoded.blockMode(), encoded.octreeMask64(), pal, pIds, "test"
                );
            assertNotNull(backing);

            final DefaultOffTickChunkPacketController controller = new DefaultOffTickChunkPacketController();
            @SuppressWarnings("unchecked")
            final PalettedContainerRO<Holder<Biome>> dummyBiomes = Mockito.mock(PalettedContainerRO.class);
            final LevelChunk mockChunk = Mockito.mock(LevelChunk.class);
            Mockito.when(mockChunk.getPos()).thenReturn(new ChunkPos(2, -3));
            Mockito.when(mockChunk.getHeightmaps()).thenReturn(Collections.emptyList());
            Mockito.when(mockChunk.getBlockEntities()).thenReturn(Map.of());

            // Case 1: Primary encoder throws -> Tier 0 fallback succeeds, buffer published before ready=true, lease released, flushChannel called
            final var snap1 = backing.snapshotCopy();
            assertNotNull(snap1);
            assertEquals(2, slab.liveRefCount());
            final ClientboundLevelChunkPacketData data1 = ClientboundLevelChunkPacketData.createDeferred(mockChunk);
            assertFalse(data1.isReady());
            assertFalse(data1.hasBuffer());
            final var pkt1 = new ClientboundLevelChunkWithLightPacket(2, -3, data1, null);
            final var def1 = new ClientboundLevelChunkWithLightPacket.DeferredChunkPacket(
                pkt1,
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] {
                    new ClientboundLevelChunkPacketData.SectionEncodeSnapshot((short) 2048, (short) 0, snap1, Block.BLOCK_STATE_REGISTRY, null, dummyBiomes)
                }
            );
            final java.util.concurrent.atomic.AtomicInteger flush1 = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger disc1 = new java.util.concurrent.atomic.AtomicInteger();
            final Connection conn1 = new Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND) {
                @Override
                public void flushChannel() {
                    flush1.incrementAndGet();
                }

                @Override
                public void disconnect(final Component disconnectReason) {
                    disc1.incrementAndGet();
                }
            };
            final byte[] expectedWire = new byte[] {1, 2, 3, 4};
            controller.completeDeferredOnWorker(
                def1,
                conn1,
                snaps -> {
                    throw new IllegalStateException("simulated primary worker fault");
                },
                snaps -> expectedWire
            );
            assertTrue(pkt1.isReady(), "Fallback must flip ready=true after publishing buffer");
            assertTrue(data1.hasBuffer());
            assertEquals(1, slab.liveRefCount(), "Snapshot lease must be deterministically released in finally (S-002)");
            assertEquals(1, flush1.get());
            assertEquals(0, disc1.get());
            assertEquals(1L, controller.deferredEncodeFallbackCount());
            assertEquals(1L, controller.deferredEncodeCompletedCount());

            // Case 2: Both primary and fallback throw -> ready stays false, buffer stays null, client disconnected, lease released, flushChannel called
            final var snap2 = backing.snapshotCopy();
            assertNotNull(snap2);
            assertEquals(2, slab.liveRefCount());
            final ClientboundLevelChunkPacketData data2 = ClientboundLevelChunkPacketData.createDeferred(mockChunk);
            final var pkt2 = new ClientboundLevelChunkWithLightPacket(2, -3, data2, null);
            final var def2 = new ClientboundLevelChunkWithLightPacket.DeferredChunkPacket(
                pkt2,
                new ClientboundLevelChunkPacketData.SectionEncodeSnapshot[] {
                    new ClientboundLevelChunkPacketData.SectionEncodeSnapshot((short) 2048, (short) 0, snap2, Block.BLOCK_STATE_REGISTRY, null, dummyBiomes)
                }
            );
            final java.util.concurrent.atomic.AtomicInteger flush2 = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger disc2 = new java.util.concurrent.atomic.AtomicInteger();
            final Connection conn2 = new Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND) {
                @Override
                public void flushChannel() {
                    flush2.incrementAndGet();
                }

                @Override
                public void disconnect(final Component disconnectReason) {
                    disc2.incrementAndGet();
                }
            };
            controller.completeDeferredOnWorker(
                def2,
                conn2,
                snaps -> {
                    throw new IllegalStateException("primary fault");
                },
                snaps -> {
                    throw new IllegalStateException("fallback fault");
                }
            );
            assertFalse(pkt2.isReady(), "Double failure must NEVER flip ready=true with null buffer (S-001)");
            assertFalse(data2.hasBuffer());
            assertEquals(1, slab.liveRefCount(), "Snapshot lease must be released even on double failure (S-002)");
            assertEquals(1, disc2.get());
            assertEquals(1, flush2.get());

            backing.releaseSnapshotLease();
            assertEquals(0, slab.liveRefCount());
        } finally {
            arena.returnWriterSlab(slab);
        }

        // Verify ADR-031 §4 defaults
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.network.offTickChunkPacketEncoding);
        assertTrue(defaults.compute.arbiter.autosaveLcaPackDirectSlab);
        assertTrue(defaults.compute.arbiter.autosaveLcaPackCoalesceDiskSaves);
        assertFalse(defaults.compute.arbiter.wireUnpackGpuEnabled);
        assertEquals(32, defaults.compute.arbiter.wireUnpackMinSections);
        assertEquals(16, defaults.compute.arbiter.antiXrayMinSections);
        assertEquals(8, defaults.compute.arbiter.wireUnpackIgpuMinSections);
    }
}
