package dev.leafcraft.goldleaf.network;

import com.mojang.serialization.Lifecycle;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.storage.LcaDirectSectionSerializer;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.Nbt;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 3A lifecycle, parity, and zero-leak verification for {@code goldleaf-ADR-045} Milestone 3:
 * {@link ClientboundLevelChunkPacketData} custom {@code STREAM_CODEC} direct {@link ByteBuf},
 * {@link PacketEncoder}-scoped release, {@code 0018} {@code PacketTooLargeException}
 * {@code withoutBlockEntities()} ownership transfer, mid-flight disconnect races, legacy
 * {@code getReadBuffer()} compatibility, multi-viewer {@link CompressedWireSliceCache} direct
 * fan-out, and {@link CompressionEncoder} direct {@code libdeflate} fallback.
 *
 * @governedBy goldleaf-ADR-045
 * @trace S-002, S-004, S-005
 */
class DirectChunkWireLifecycleTest {

    private static ProtocolInfo<ClientGamePacketListener> clientboundGameProtocol;
    private static MappedRegistry<Biome> biomeRegistry;
    private static Holder<Biome> plainsBiome;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (GlobalConfiguration.get() == null) {
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
        final RegistryAccess.Frozen registryAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        clientboundGameProtocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(registryAccess)
        );
        biomeRegistry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        final Biome biome = new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8F)
            .downfall(0.4F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
        plainsBiome = biomeRegistry.register(
            ResourceKey.create(Registries.BIOME, Identifier.parse("minecraft:plains")),
            biome,
            RegistrationInfo.BUILT_IN
        );
        biomeRegistry.freeze();
    }

    @BeforeEach
    void enableLeakTracking() {
        ClientboundLevelChunkPacketData.resetDirectBufferLeakCount();
        ClientboundLevelChunkPacketData.setDirectLeakTrackingEnabled(true);
    }

    @AfterEach
    void disableLeakTracking() {
        ClientboundLevelChunkPacketData.setDirectLeakTrackingEnabled(false);
    }

    private static ClientboundLightUpdatePacketData emptyLightData() {
        return new ClientboundLightUpdatePacketData(
            new BitSet(), new BitSet(), new BitSet(), new BitSet(), List.of(), List.of()
        );
    }

    private static Map<Heightmap.Types, long[]> sampleHeightmaps() {
        final Map<Heightmap.Types, long[]> map = new EnumMap<>(Heightmap.Types.class);
        final long[] data = new long[37];
        Arrays.fill(data, 0x0102030405060708L);
        map.put(Heightmap.Types.WORLD_SURFACE, data);
        return map;
    }

    private static List<ClientboundLevelChunkPacketData.BlockEntityInfo> sampleBlockEntities(final int count, final int payloadBytesEach) {
        final List<ClientboundLevelChunkPacketData.BlockEntityInfo> list = new ArrayList<>(count);
        final byte[] blob = new byte[payloadBytesEach];
        Arrays.fill(blob, (byte) 0x5A);
        final BlockEntityType<?> chestType = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.parse("minecraft:chest"));
        assertNotNull(chestType);
        for (int i = 0; i < count; i++) {
            final CompoundTag tag = new CompoundTag();
            tag.putString("id", "minecraft:chest");
            tag.putInt("idx", i);
            if (payloadBytesEach > 0) {
                tag.putByteArray("pad", blob.clone());
            }
            list.add(ClientboundLevelChunkPacketData.createBlockEntityInfo(
                (byte) ((i & 0xF) << 4 | ((i >> 4) & 0xF)),
                (short) (64 + (i % 16)),
                chestType,
                tag
            ));
        }
        return list;
    }

    private static byte[] drainOutboundBytes(final EmbeddedChannel ch) {
        final ByteBuf frame = ch.readOutbound();
        assertNotNull(frame, "Expected encoded outbound ByteBuf");
        try {
            final byte[] out = new byte[frame.readableBytes()];
            frame.readBytes(out);
            return out;
        } finally {
            ReferenceCountUtil.safeRelease(frame);
        }
    }

    private static long activeDirectAllocations(final PooledByteBufAllocator alloc) {
        long sum = 0L;
        for (final PoolArenaMetric arena : alloc.metric().directArenas()) {
            sum += arena.numActiveAllocations();
        }
        return sum;
    }

    private static void assertAllocatorReturnedToBaseline(final PooledByteBufAllocator alloc, final String context) {
        alloc.trimCurrentThreadCache();
        long totalAllocs = 0L;
        long totalDeallocs = 0L;
        for (final PoolArenaMetric arena : alloc.metric().directArenas()) {
            totalAllocs += arena.numAllocations();
            totalDeallocs += arena.numDeallocations();
        }
        assertEquals(0L, activeDirectAllocations(alloc),
            context + ": active direct allocations must return to 0 (S-002)");
        assertEquals(totalAllocs, totalDeallocs,
            context + ": total direct allocations must equal deallocations (S-002)");
        assertEquals(0L, alloc.pinnedDirectMemory(),
            context + ": pinned direct memory must return to 0 (S-002)");
    }

    private static Connection newDisconnectedConnection() {
        final Connection conn = new Connection(PacketFlow.SERVERBOUND);
        conn.disconnect(Component.literal("test-disconnected"));
        return conn;
    }

    private static void forceGcAndAssertZeroLeaks() {
        for (int i = 0; i < 4; i++) {
            System.gc();
            try {
                Thread.sleep(15L);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        assertEquals(0L, ClientboundLevelChunkPacketData.directBufferLeakCount(),
            "Expected zero GC-reclaimed directBuffer leaks (S-002)");
    }

    @Test
    void embeddedChannelDirectVsHeapByteExactParityAndImmediatePacketEncoderRelease() {
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        final byte[] payload = new byte[24_576];
        new Random(0x4503_0001L).nextBytes(payload);
        final Map<Heightmap.Types, long[]> heightmaps = sampleHeightmaps();
        final List<ClientboundLevelChunkPacketData.BlockEntityInfo> blockEntities = sampleBlockEntities(4, 32);

        final ClientboundLevelChunkWithLightPacket heapPacket = new ClientboundLevelChunkWithLightPacket(
            3, -7,
            ClientboundLevelChunkPacketData.createFromDirectEncoded(heightmaps, payload, blockEntities),
            emptyLightData()
        );

        final ByteBuf directBuf = alloc.directBuffer(payload.length);
        directBuf.writeBytes(payload);
        final ClientboundLevelChunkPacketData directData =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(heightmaps, directBuf, blockEntities);
        final ClientboundLevelChunkWithLightPacket directPacket =
            new ClientboundLevelChunkWithLightPacket(3, -7, directData, emptyLightData());

        assertTrue(directData.hasDirectBuffer());
        assertTrue(directData.hasBuffer());
        assertEquals(1, directBuf.refCnt());

        final EmbeddedChannel chHeap = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
        final EmbeddedChannel chDirect = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
        try {
            assertTrue(chHeap.writeOutbound(heapPacket));
            // Use channel.write() WITHOUT flush() to prove PacketEncoder releases directBuf immediately
            // after copying into Netty's outbound frame buffer rather than pinning until socket flush.
            chDirect.write(directPacket);
            assertEquals(0, directBuf.refCnt(),
                "PacketEncoder must release directBuffer immediately upon clean encode before socket flush (ADR-045 §4)");
            assertFalse(directData.hasDirectBuffer());
            chDirect.flush();

            final byte[] heapWire = drainOutboundBytes(chHeap);
            final byte[] directWire = drainOutboundBytes(chDirect);
            assertArrayEquals(heapWire, directWire, "Direct ByteBuf STREAM_CODEC wire output must be byte-exact vs heap");
        } finally {
            chHeap.finishAndReleaseAll();
            chDirect.finishAndReleaseAll();
        }

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "EmbeddedChannel parity");
    }

    @Test
    void packetTooLargeRetryTransfersDirectBufferOwnershipAndReleasesOriginal() {
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        // 1.85 MiB section payload (<= TWO_MEGABYTES) + ~350 KiB of block entities (> MAX_FINAL_PACKET_SIZE = 2,097,151 B)
        final byte[] sectionPayload = new byte[1_850_000];
        new Random(0x4503_0002L).nextBytes(sectionPayload);
        final List<ClientboundLevelChunkPacketData.BlockEntityInfo> largeBes = sampleBlockEntities(16, 24_000);

        final ByteBuf directBuf = alloc.directBuffer(sectionPayload.length);
        directBuf.writeBytes(sectionPayload);
        final ClientboundLevelChunkPacketData directData =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), directBuf, largeBes);
        final ClientboundLevelChunkWithLightPacket oversizedPacket =
            new ClientboundLevelChunkWithLightPacket(11, 22, directData, emptyLightData());

        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel ch = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol), connection);
        try {
            // Connection.send routes through PacketEncoder -> throws PacketTooLargeException (directBuf stays alive)
            // -> Connection.exceptionCaught invokes oversizedPacket.packetTooLarge(connection)
            // -> withoutBlockEntities() retains duplicate for stripped packet + Connection enqueues stripped & BE packets
            // -> exceptionCaught finally releases original packet!
            connection.send(oversizedPacket);
            ch.runPendingTasks();

            assertFalse(directData.hasDirectBuffer(),
                "Original oversized packet must release its directBuffer reference after 0018 fallback");
            assertEquals(0, directBuf.refCnt(),
                "Stripped replacement chunk packet must finish encoding and release transferred directBuffer (refCnt == 0)");

            // First outbound frame must be the stripped chunk packet (1 + 16 BE packets total = 17 frames)
            int frameCount = 0;
            ByteBuf firstFrame = null;
            for (ByteBuf f; (f = ch.readOutbound()) != null; ) {
                if (frameCount == 0) {
                    firstFrame = f;
                } else {
                    ReferenceCountUtil.safeRelease(f);
                }
                frameCount++;
            }
            assertEquals(1 + largeBes.size(), frameCount,
                "Expected 1 stripped chunk packet + 16 split block-entity packets");
            assertNotNull(firstFrame);
            try {
                // Verify stripped chunk packet is <= MAX_FINAL_PACKET_SIZE and decodes cleanly with 0 BEs
                assertTrue(firstFrame.readableBytes() < 2_097_151);
                // Compare against reference bare heap packet
                final EmbeddedChannel refCh = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
                try {
                    final ClientboundLevelChunkWithLightPacket refBare = new ClientboundLevelChunkWithLightPacket(
                        11, 22,
                        ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), sectionPayload, List.of()),
                        emptyLightData()
                    );
                    assertTrue(refCh.writeOutbound(refBare));
                    final byte[] expectedBare = drainOutboundBytes(refCh);
                    final byte[] actualBare = new byte[firstFrame.readableBytes()];
                    firstFrame.readBytes(actualBare);
                    assertArrayEquals(expectedBare, actualBare,
                        "Stripped direct ByteBuf chunk packet must match bare heap packet byte-for-byte");
                } finally {
                    refCh.finishAndReleaseAll();
                }
            } finally {
                ReferenceCountUtil.safeRelease(firstFrame);
            }
        } finally {
            ch.finishAndReleaseAll();
        }

        // Also test PacketTooLargeException abort path when packet has NO block entities (packetTooLarge() returns false):
        // original directBuffer MUST still be released without leak.
        final ByteBuf oversizedDirect = alloc.directBuffer(2_097_152);
        oversizedDirect.writeZero(2_097_152); // 2 MiB section payload + headers/heightmaps > MAX_FINAL_PACKET_SIZE
        final ClientboundLevelChunkPacketData noBeData =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), oversizedDirect, List.of());
        final ClientboundLevelChunkWithLightPacket noBeOversized =
            new ClientboundLevelChunkWithLightPacket(12, 23, noBeData, emptyLightData());

        final EmbeddedChannel rawEncoderCh = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
        try {
            final EncoderException encEx = assertThrows(EncoderException.class, () -> rawEncoderCh.writeOutbound(noBeOversized));
            assertInstanceOf(PacketEncoder.PacketTooLargeException.class, encEx.getCause());
            // PacketEncoder kept directBuf alive for fallback; caller/Connection releases on abort
            assertEquals(1, oversizedDirect.refCnt());
            assertFalse(noBeOversized.packetTooLarge(new Connection(PacketFlow.SERVERBOUND)));
            noBeOversized.goldleaf$releaseDirectResources();
            assertEquals(0, oversizedDirect.refCnt());
            assertFalse(noBeData.hasDirectBuffer());
        } finally {
            rawEncoderCh.finishAndReleaseAll();
        }

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "PacketTooLarge retry and abort");
    }

    @Test
    void disconnectStormAndLateWorkerCompletionRaceLeaksZeroBuffers() throws Exception {
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        // 1. Disconnected Connection#send early-return immediately releases directBuffer
        final Connection disconnected = newDisconnectedConnection();
        final ByteBuf dropBuf = alloc.directBuffer(1024);
        dropBuf.writeZero(1024);
        final ClientboundLevelChunkWithLightPacket dropPkt = new ClientboundLevelChunkWithLightPacket(
            0, 0,
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), dropBuf, List.of()),
            emptyLightData()
        );
        disconnected.send(dropPkt);
        assertEquals(0, dropBuf.refCnt(), "Disconnected Connection#send must release directBuffer immediately");

        // 1b. Packet queued while preparing=true is released when disconnect() purges queue
        final Connection preparingConn = new Connection(PacketFlow.SERVERBOUND);
        final ByteBuf prepBuf = alloc.directBuffer(1024);
        prepBuf.writeZero(1024);
        final ClientboundLevelChunkWithLightPacket prepPkt = new ClientboundLevelChunkWithLightPacket(
            1, 2,
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), prepBuf, List.of()),
            emptyLightData()
        );
        preparingConn.send(prepPkt);
        assertEquals(1, prepBuf.refCnt());
        preparingConn.disconnect(Component.literal("quit_lt1s"));
        assertEquals(0, prepBuf.refCnt(), "disconnect() during preparing state must purge and release directBuffer");

        // 2. clearPacketQueue() before late worker completeDeferredDirectBuffer() race
        final Connection conn = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel ch = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol), conn);
        try {
            final ClientboundLevelChunkPacketData deferredData =
                ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), new byte[0], List.of());
            deferredData.setReady(false);
            final ClientboundLevelChunkWithLightPacket deferredPkt =
                new ClientboundLevelChunkWithLightPacket(5, 6, deferredData, emptyLightData());
            conn.send(deferredPkt); // queued because ready == false
            conn.clearPacketQueue(); // marks directReleased = true

            final ByteBuf lateBuf = alloc.directBuffer(2048);
            lateBuf.writeZero(2048);
            deferredData.completeDeferredDirectBuffer(lateBuf);
            assertEquals(0, lateBuf.refCnt(),
                "Late completeDeferredDirectBuffer after queue purge must immediately release ByteBuf (S-002)");
            assertFalse(deferredData.hasDirectBuffer());
        } finally {
            ch.finishAndReleaseAll();
        }

        // 3. Multi-threaded race storm: concurrent completeDeferredDirectBuffer, retain/getReadBuffer, and releaseDirectBuffer
        final int iterations = 1_500;
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        final AtomicInteger unexpectedErrors = new AtomicInteger();
        try {
            for (int iter = 0; iter < iterations; iter++) {
                final byte expectedByte = (byte) (iter & 0x7F);
                final byte[] payload = new byte[512];
                Arrays.fill(payload, expectedByte);
                final ByteBuf direct = alloc.directBuffer(payload.length);
                direct.writeBytes(payload);

                // Create packet with no buffer yet (ready=false)
                final ClientboundLevelChunkPacketData data =
                    ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), (byte[]) null, List.of());
                data.setReady(false);

                final CountDownLatch start = new CountDownLatch(1);
                final Future<?> fComplete = pool.submit(() -> {
                    try {
                        start.await();
                        data.completeDeferredDirectBuffer(direct);
                    } catch (final Throwable t) {
                        unexpectedErrors.incrementAndGet();
                    }
                });
                final Future<?> fRelease = pool.submit(() -> {
                    try {
                        start.await();
                        data.releaseDirectBuffer();
                    } catch (final Throwable t) {
                        unexpectedErrors.incrementAndGet();
                    }
                });
                final Future<?> fRead = pool.submit(() -> {
                    try {
                        start.await();
                        final ByteBuf pin = data.retainDirectBufferForRead();
                        if (pin != null) {
                            try {
                                if (pin.readableBytes() != payload.length
                                    || pin.getByte(pin.readerIndex()) != expectedByte) {
                                    unexpectedErrors.incrementAndGet();
                                }
                            } finally {
                                ReferenceCountUtil.safeRelease(pin);
                            }
                        }
                    } catch (final Throwable t) {
                        unexpectedErrors.incrementAndGet();
                    }
                });
                start.countDown();
                fComplete.get(5, TimeUnit.SECONDS);
                fRelease.get(5, TimeUnit.SECONDS);
                fRead.get(5, TimeUnit.SECONDS);

                // Ensure final release (idempotent)
                data.releaseDirectBuffer();
                assertEquals(0, direct.refCnt(), "ByteBuf leaked in race iteration " + iter);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
        assertEquals(0, unexpectedErrors.get(), "Zero TOCTOU/IllegalReferenceCountException errors allowed under concurrency");

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "Concurrent disconnect storm");
    }

    @Test
    void legacyPluginGetReadBufferZeroLeakParity() {
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        final byte[] expected = new byte[4096];
        new Random(0x4503_0003L).nextBytes(expected);
        final ByteBuf direct = alloc.directBuffer(expected.length);
        direct.writeBytes(expected);

        final ClientboundLevelChunkPacketData data =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), direct, List.of());

        // Legacy plugin calls getReadBuffer() repeatedly and NEVER calls .release()
        for (int i = 0; i < 3; i++) {
            final FriendlyByteBuf pluginView = data.getReadBuffer();
            assertFalse(pluginView.isDirect(), "getReadBuffer() must return heap-backed FriendlyByteBuf (ADR-045 §4.2)");
            final byte[] read = new byte[pluginView.readableBytes()];
            pluginView.readBytes(read);
            assertArrayEquals(expected, read);
        }

        // Direct buffer lifecycle must remain intact until released by PacketEncoder / disconnect
        assertEquals(1, direct.refCnt());
        assertTrue(data.hasDirectBuffer());

        assertTrue(data.releaseDirectBuffer());
        assertFalse(data.releaseDirectBuffer(), "Second releaseDirectBuffer() must be an idempotent no-op");
        assertEquals(0, direct.refCnt());

        // Even after directBuffer release, lazily materialized heap copy remains readable
        final FriendlyByteBuf postReleaseView = data.getReadBuffer();
        final byte[] postRead = new byte[postReleaseView.readableBytes()];
        postReleaseView.readBytes(postRead);
        assertArrayEquals(expected, postRead);

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "Legacy getReadBuffer");
    }

    @Test
    void multiViewerCompressedWireSliceCacheDirectFanOutZeroCopyAndZeroLeak() {
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        final CompressedWireSliceCache cache = new CompressedWireSliceCache(alloc, 64, 4L * 1024L * 1024L, 4, true);
        final byte[] sectionPayload = new byte[12_288];
        new Random(0x4503_0004L).nextBytes(sectionPayload);
        final CompressedWireSliceCache.SliceKey key =
            new CompressedWireSliceCache.SliceKey("minecraft:overworld", 4, -9, 0xCAFE_BABEL);

        final ByteBuf producerDirect = alloc.directBuffer(sectionPayload.length);
        producerDirect.writeBytes(sectionPayload);

        // Mirror DefaultOffTickChunkPacketController order: populate cache BEFORE completeDeferredDirectBuffer
        cache.putEncodedSectionsDirect(key, producerDirect, false);
        assertEquals(2, producerDirect.refCnt(), "Cache must hold its own retained slice alongside producer");

        final ClientboundLevelChunkWithLightPacket firstViewer = new ClientboundLevelChunkWithLightPacket(
            4, -9,
            ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), producerDirect, List.of()),
            emptyLightData()
        );
        final EmbeddedChannel ch0 = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
        byte[] expectedWire;
        try {
            assertTrue(ch0.writeOutbound(firstViewer));
            expectedWire = drainOutboundBytes(ch0);
        } finally {
            ch0.finishAndReleaseAll();
        }
        // First viewer released its ref; cache still owns 1 ref
        assertEquals(1, producerDirect.refCnt());

        // Fan out to 16 viewers: half encode cleanly, half disconnect before send
        for (int v = 0; v < 16; v++) {
            final ByteBuf slice = cache.acquireUncompressedSlice(key);
            assertNotNull(slice);
            final ClientboundLevelChunkWithLightPacket viewerPkt = new ClientboundLevelChunkWithLightPacket(
                4, -9,
                ClientboundLevelChunkPacketData.createFromDirectEncoded(sampleHeightmaps(), slice, List.of()),
                emptyLightData()
            );
            if ((v & 1) == 0) {
                final EmbeddedChannel vCh = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
                try {
                    assertTrue(vCh.writeOutbound(viewerPkt));
                    assertArrayEquals(expectedWire, drainOutboundBytes(vCh));
                } finally {
                    vCh.finishAndReleaseAll();
                }
            } else {
                // Disconnected viewer path
                newDisconnectedConnection().send(viewerPkt);
            }
        }

        cache.clear();
        assertEquals(0, producerDirect.refCnt());
        assertEquals(cache.ownedBufAcquires(), cache.ownedBufReleases());

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "Multi-viewer CompressedWireSliceCache fan-out");
    }

    @Test
    void compressionEncoderDirectLibdeflateFallbackRoundTripAndHeapFallback() {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "Expected native libdeflate bridge available on host");
        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        // compressor == null exercises the direct libdeflate fallback inside CompressionEncoder
        final EmbeddedChannel encCh = new EmbeddedChannel(new CompressionEncoder(64));
        encCh.config().setAllocator(alloc);
        final EmbeddedChannel decCh = new EmbeddedChannel(new CompressionDecoder(64, true));
        try {
            // 1. Below threshold (< 64 B) -> VarInt(0) uncompressed passthrough
            final byte[] tiny = new byte[32];
            Arrays.fill(tiny, (byte) 0x33);
            assertRoundTripCompressed(encCh, decCh, alloc, tiny, true);

            // 2. Compressible chunk-like direct payload (16 KiB)
            final byte[] compressible = new byte[16_384];
            for (int i = 0; i < compressible.length; i++) {
                compressible[i] = (byte) ((i / 17) & 0x0F);
            }
            assertRoundTripCompressed(encCh, decCh, alloc, compressible, true);

            // 3. Incompressible random direct payload (32 KiB)
            final byte[] randomPayload = new byte[32_768];
            new Random(0x4503_0005L).nextBytes(randomPayload);
            assertRoundTripCompressed(encCh, decCh, alloc, randomPayload, true);

            // 4. Heap ByteBuf input -> clean JDK Deflater fallback parity
            assertRoundTripCompressed(encCh, decCh, alloc, compressible, false);

            // 5. Pre-compressed leafanvil:lca_chunk_batch channel bypass -> VarInt(0) passthrough
            final ByteBuf lcaBatch = alloc.directBuffer(256);
            VarInt.write(lcaBatch, 0x19); // 1-byte custom payload packet id
            final byte[] chName = "leafanvil:lca_chunk_batch".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            VarInt.write(lcaBatch, chName.length);
            lcaBatch.writeBytes(chName);
            lcaBatch.writeZero(128);
            final byte[] expectedRaw = new byte[lcaBatch.readableBytes()];
            lcaBatch.getBytes(lcaBatch.readerIndex(), expectedRaw);
            assertTrue(encCh.writeOutbound(lcaBatch));
            final ByteBuf encodedBatch = encCh.readOutbound();
            assertNotNull(encodedBatch);
            try {
                assertEquals(0, VarInt.read(encodedBatch), "Pre-compressed LCA batch must keep VarInt(0) bypass");
                final byte[] actualRaw = new byte[encodedBatch.readableBytes()];
                encodedBatch.readBytes(actualRaw);
                assertArrayEquals(expectedRaw, actualRaw);
            } finally {
                ReferenceCountUtil.safeRelease(encodedBatch);
            }
        } finally {
            encCh.finishAndReleaseAll();
            decCh.finishAndReleaseAll();
        }

        assertAllocatorReturnedToBaseline(alloc, "CompressionEncoder direct libdeflate fallback");
    }

    private static void assertRoundTripCompressed(
        final EmbeddedChannel encCh,
        final EmbeddedChannel decCh,
        final PooledByteBufAllocator alloc,
        final byte[] payload,
        final boolean directInput
    ) {
        final ByteBuf in = directInput ? alloc.directBuffer(payload.length) : Unpooled.buffer(payload.length);
        in.writeBytes(payload);
        assertTrue(encCh.writeOutbound(in));
        final ByteBuf compressed = encCh.readOutbound();
        assertNotNull(compressed);
        try {
            assertTrue(decCh.writeInbound(compressed.retain()));
            final ByteBuf decoded = decCh.readInbound();
            assertNotNull(decoded);
            try {
                final byte[] actual = new byte[decoded.readableBytes()];
                decoded.readBytes(actual);
                assertArrayEquals(payload, actual);
            } finally {
                ReferenceCountUtil.safeRelease(decoded);
            }
        } finally {
            ReferenceCountUtil.safeRelease(compressed);
        }
    }

    @Test
    void directLcaVisualStreamerDirectByteBufParityAndStaleDiscardZeroLeak(@TempDir final Path tempDir) throws Exception {
        assertTrue(GoldLeafConfig.defaults().network.directChunkWireBuffers,
            "network.direct-chunk-wire-buffers must default true after Gate 4A qualification");

        final PooledByteBufAllocator alloc = new PooledByteBufAllocator(true, 1, 1, 8192, 9, 0, 0, true);

        // Write a minimal FULL lit chunk to .lca and encode via DirectLcaVisualStreamer in both heap and direct modes
        final LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", 4786);
        root.put("xPos", 2);
        root.put("zPos", -3);
        root.put("yPos", -4);
        root.put("Status", "minecraft:full");
        root.put("isLightOn", (byte) 1);

        final List<Object> sections = new ArrayList<>();
        for (int sy = -4; sy < 0; sy++) {
            final LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
            sec.put("Y", (byte) sy);
            final LinkedHashMap<String, Object> bs = new LinkedHashMap<>();
            final List<Object> pal = new ArrayList<>();
            final LinkedHashMap<String, Object> p0 = new LinkedHashMap<>();
            p0.put("Name", sy == -4 ? "minecraft:stone" : "minecraft:air");
            pal.add(p0);
            if (sy == -3) {
                final LinkedHashMap<String, Object> p1 = new LinkedHashMap<>();
                p1.put("Name", "minecraft:dirt");
                pal.add(p1);
                final long[] packed = new long[256];
                Arrays.fill(packed, 0x1010101010101010L);
                bs.put("data", packed);
            }
            bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, pal));
            sec.put("block_states", bs);

            final LinkedHashMap<String, Object> biomes = new LinkedHashMap<>();
            biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains")));
            sec.put("biomes", biomes);
            sections.add(sec);
        }
        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, sections));

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(tempDir)) {
            storage.writeChunkCompound(2, -3, root);
            storage.flush();

            final LcaRegionReader.DirectOffHeapChunkView rawView = storage.readDirectOffHeapChunkView(
                2, -3, LcaDirectSectionSerializer.canonicalToRuntimeStateLookup()
            );
            assertNotNull(rawView);
            final LcaRegionReader.DirectOffHeapChunkView view = rawView.bind();
            assertNotNull(view);
            final LcaDecodedChunkMeta meta = view.directMeta();
            assertNotNull(meta);

            final DirectLcaVisualStreamer.EncodedDirectPacket heapRes =
                DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                    2, -3, "minecraft:overworld", view, meta,
                    biomeRegistry, plainsBiome, -4, -1, -5, 6, true, false, alloc
                );
            final DirectLcaVisualStreamer.EncodedDirectPacket directRes =
                DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                    2, -3, "minecraft:overworld", view, meta,
                    biomeRegistry, plainsBiome, -4, -1, -5, 6, true, true, alloc
                );
            assertNotNull(heapRes);
            assertNotNull(directRes);
            assertFalse(heapRes.packet().chunkData().hasDirectBuffer());
            assertTrue(directRes.packet().chunkData().hasDirectBuffer());

            // Compare encoded wire frames byte-for-byte via PacketEncoder
            final EmbeddedChannel chHeap = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
            final EmbeddedChannel chDirect = new EmbeddedChannel(new PacketEncoder<>(clientboundGameProtocol));
            try {
                assertTrue(chHeap.writeOutbound(heapRes.packet()));
                assertTrue(chDirect.writeOutbound(directRes.packet()));
                assertArrayEquals(drainOutboundBytes(chHeap), drainOutboundBytes(chDirect));
                assertFalse(directRes.packet().chunkData().hasDirectBuffer());
            } finally {
                chHeap.finishAndReleaseAll();
                chDirect.finishAndReleaseAll();
            }

            // Stale/retired discard path must release direct buffer cleanly
            final DirectLcaVisualStreamer.EncodedDirectPacket staleRes =
                DirectLcaVisualStreamer.encodeDirectVanillaPacket(
                    2, -3, "minecraft:overworld", view, meta,
                    biomeRegistry, plainsBiome, -4, -1, -5, 6, true, true, alloc
                );
            assertNotNull(staleRes);
            assertTrue(staleRes.packet().chunkData().hasDirectBuffer());
            staleRes.packet().goldleaf$releaseDirectResources();
            assertFalse(staleRes.packet().chunkData().hasDirectBuffer());
        }

        forceGcAndAssertZeroLeaks();
        assertAllocatorReturnedToBaseline(alloc, "DirectLcaVisualStreamer direct ByteBuf");
    }

    @Test
    void directBackingWriteCleanWirePooledScratchMatchesPalettedContainerBitForBit() {
        final int airId = net.minecraft.world.level.block.Block.getId(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        final int stoneId = net.minecraft.world.level.block.Block.getId(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        final int dirtId = net.minecraft.world.level.block.Block.getId(net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
        final int oakId = net.minecraft.world.level.block.Block.getId(net.minecraft.world.level.block.Blocks.OAK_PLANKS.defaultBlockState());

        final int[] voxA = new int[4096];
        final int[] voxB = new int[4096];
        for (int i = 0; i < 4096; i++) {
            voxA[i] = (i % 7 == 0) ? stoneId : ((i % 11 == 0) ? dirtId : airId);
            voxB[i] = (i % 5 == 0) ? oakId : stoneId;
        }
        final var backA = dev.leafcraft.goldleaf.storage.GoldLeafDirectBlockSectionBacking.fromRuntimeVoxels(
            voxA, "minecraft:overworld", net.minecraft.world.level.block.Block::stateById, net.minecraft.world.level.block.Block::getId
        );
        final var backB = dev.leafcraft.goldleaf.storage.GoldLeafDirectBlockSectionBacking.fromRuntimeVoxels(
            voxB, "minecraft:overworld", net.minecraft.world.level.block.Block::stateById, net.minecraft.world.level.block.Block::getId
        );
        assertNotNull(backA);
        assertNotNull(backB);

        final var strategy = net.minecraft.world.level.chunk.Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
        for (int iter = 0; iter < 4; iter++) {
            final var backing = (iter & 1) == 0 ? backA : backB;
            final int[] expected = (iter & 1) == 0 ? voxA : voxB;
            final FriendlyByteBuf wire = new FriendlyByteBuf(Unpooled.buffer(4096));
            try {
                backing.writeVanilla(wire, net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
                assertEquals(backing.getSerializedSize(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY), wire.readableBytes());
                final var decoded = new net.minecraft.world.level.chunk.PalettedContainer<>(
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), strategy, null
                );
                decoded.read(wire);
                for (int i = 0; i < 4096; i++) {
                    assertEquals(
                        net.minecraft.world.level.block.Block.stateById(expected[i]),
                        decoded.get(i),
                        "Wire mismatch iter=" + iter + " i=" + i
                    );
                }
            } finally {
                wire.release();
            }
        }
    }

    @Test
    void clientboundLevelChunkPacketDataHeightmapEnumMapFiltersSendToClientAndClonesArrays() {
        final net.minecraft.world.level.chunk.LevelChunk mockChunk =
            org.mockito.Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class);
        final Heightmap worldSurface = org.mockito.Mockito.mock(Heightmap.class);
        final Heightmap motionBlocking = org.mockito.Mockito.mock(Heightmap.class);
        final Heightmap worldSurfaceWg = org.mockito.Mockito.mock(Heightmap.class);
        final long[] wsRaw = new long[] {1L, 2L, 3L};
        final long[] mbRaw = new long[] {4L, 5L, 6L};
        final long[] wgRaw = new long[] {7L, 8L, 9L};
        org.mockito.Mockito.when(worldSurface.getRawData()).thenReturn(wsRaw);
        org.mockito.Mockito.when(motionBlocking.getRawData()).thenReturn(mbRaw);
        org.mockito.Mockito.when(worldSurfaceWg.getRawData()).thenReturn(wgRaw);

        final Map<Heightmap.Types, Heightmap> hms = new EnumMap<>(Heightmap.Types.class);
        hms.put(Heightmap.Types.WORLD_SURFACE, worldSurface);
        hms.put(Heightmap.Types.MOTION_BLOCKING, motionBlocking);
        hms.put(Heightmap.Types.WORLD_SURFACE_WG, worldSurfaceWg);
        org.mockito.Mockito.when(mockChunk.getHeightmaps()).thenReturn(hms.entrySet());
        org.mockito.Mockito.when(mockChunk.getBlockEntities()).thenReturn(java.util.Collections.emptyMap());

        final ClientboundLevelChunkPacketData packetData = ClientboundLevelChunkPacketData.createDeferred(mockChunk);
        final Map<Heightmap.Types, long[]> copied = packetData.getHeightmaps();
        assertTrue(copied.containsKey(Heightmap.Types.WORLD_SURFACE));
        assertTrue(copied.containsKey(Heightmap.Types.MOTION_BLOCKING));
        assertFalse(copied.containsKey(Heightmap.Types.WORLD_SURFACE_WG), "Non-client heightmaps must be filtered out");
        assertArrayEquals(new long[] {1L, 2L, 3L}, copied.get(Heightmap.Types.WORLD_SURFACE));
        assertArrayEquals(new long[] {4L, 5L, 6L}, copied.get(Heightmap.Types.MOTION_BLOCKING));

        // Mutating source raw data after packet construction must not mutate cloned packet heightmaps
        wsRaw[0] = 999L;
        assertEquals(1L, copied.get(Heightmap.Types.WORLD_SURFACE)[0]);
    }
}
