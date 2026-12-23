package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.LocalFrameEncoder;
import net.minecraft.network.Varint21FrameDecoder;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.network.ServerPlayerConnection;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurateException;

class BroadcastPacketEncoderTest {

    @BeforeAll
    static void ensureGlobalConfigBootstrapped() {
        if (GlobalConfiguration.get() == null) {
            SharedConstants.tryDetectVersion();
            net.minecraft.server.Bootstrap.bootStrap();
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
    }

    private record MockViewer(String id, boolean hasInterceptor, boolean failSharedWrite) {
    }

    @Test
    void highFanoutEncodesOnceIsolatesInterceptedViewersAndLeaksZeroBuffers() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            final List<MockViewer> viewers = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                // Every 10th viewer has a per-player interceptor (e.g. ProtocolLib / PacketEvents)
                viewers.add(new MockViewer("v-" + i, (i % 10) == 0, false));
            }

            final byte[] expectedBytes = "entity-move-payload-42".getBytes(StandardCharsets.UTF_8);
            final AtomicInteger serializeCalls = new AtomicInteger();
            final AtomicReference<ByteBuf> allocatedRef = new AtomicReference<>();
            final List<String> sharedRecipients = new ArrayList<>();
            final List<String> fallbackRecipients = new ArrayList<>();

            final SharedBroadcastPacketEncoder.BroadcastResult result = SharedBroadcastPacketEncoder.broadcastGeneric(
                viewers,
                "MovePacket#42",
                8,
                pkt -> true,
                MockViewer::hasInterceptor,
                pkt -> {
                    serializeCalls.incrementAndGet();
                    final ByteBuf buf = SharedBroadcastPacketEncoder.allocateBuffer(PooledByteBufAllocator.DEFAULT, expectedBytes);
                    allocatedRef.set(buf);
                    return buf;
                },
                (viewer, slice) -> {
                    try {
                        final byte[] actual = new byte[slice.readableBytes()];
                        slice.readBytes(actual);
                        assertArrayEquals(expectedBytes, actual);
                        sharedRecipients.add(viewer.id());
                    } finally {
                        ReferenceCountUtil.safeRelease(slice);
                    }
                },
                (viewer, pkt) -> fallbackRecipients.add(viewer.id())
            );

            assertTrue(result.usedSharedBuffer());
            assertEquals(1, serializeCalls.get(), "High-fanout packet must serialize exactly once");
            assertEquals(180, result.sharedDeliveredCount());
            assertEquals(20, result.fallbackDeliveredCount());
            assertEquals(180, sharedRecipients.size());
            assertEquals(20, fallbackRecipients.size());
            assertEquals(0, allocatedRef.get().refCnt(), "Shared ByteBuf refCnt must be 0 after broadcast (S-002)");
        } finally {
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void sliceSinkFailureReleasesSliceFallsBackAndBalancesRefCount() {
        final List<MockViewer> viewers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            viewers.add(new MockViewer("v-" + i, false, i == 3 || i == 7));
        }

        final AtomicReference<ByteBuf> allocatedRef = new AtomicReference<>();
        final AtomicInteger fallbackCalls = new AtomicInteger();

        final SharedBroadcastPacketEncoder.BroadcastResult result = SharedBroadcastPacketEncoder.broadcastGeneric(
            viewers,
            "MetaPacket#9",
            4,
            pkt -> true,
            MockViewer::hasInterceptor,
            pkt -> {
                final ByteBuf buf = SharedBroadcastPacketEncoder.allocateBuffer(
                    PooledByteBufAllocator.DEFAULT,
                    new byte[] {1, 2, 3, 4}
                );
                allocatedRef.set(buf);
                return buf;
            },
            (viewer, slice) -> {
                if (viewer.failSharedWrite()) {
                    throw new IllegalStateException("simulated channel write failure");
                }
                ReferenceCountUtil.safeRelease(slice);
            },
            (viewer, pkt) -> fallbackCalls.incrementAndGet()
        );

        assertTrue(result.usedSharedBuffer());
        assertEquals(8, result.sharedDeliveredCount());
        assertEquals(2, result.fallbackDeliveredCount());
        assertEquals(2, fallbackCalls.get());
        assertEquals(0, allocatedRef.get().refCnt(), "Shared ByteBuf refCnt must be 0 even after sink failures (S-002)");
    }

    @Test
    void belowThresholdOrDisabledDeclinesSharedBroadcast() {
        final List<MockViewer> viewers = List.of(
            new MockViewer("v-0", false, false),
            new MockViewer("v-1", false, false)
        );
        final AtomicInteger serializeCalls = new AtomicInteger();

        final SharedBroadcastPacketEncoder.BroadcastResult belowThreshold = SharedBroadcastPacketEncoder.broadcastGeneric(
            viewers,
            "MovePacket",
            8,
            pkt -> true,
            MockViewer::hasInterceptor,
            pkt -> {
                serializeCalls.incrementAndGet();
                return null;
            },
            (v, s) -> ReferenceCountUtil.safeRelease(s),
            (v, p) -> {
            }
        );

        assertFalse(belowThreshold.usedSharedBuffer());
        assertEquals(0, serializeCalls.get());
    }

    @Test
    void configValidationFailsClosedOnInvalidSharedBroadcastThreshold() throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertEquals(2, defaults.network.entityTrackerSharedBroadcastThreshold,
            "Empirically tuned post-wave default threshold must be 2");
        final GoldLeafConfig validDisabled = GoldLeafConfig.defaults();
        validDisabled.network.entityTrackerSharedBroadcastThreshold = 0;
        validDisabled.validate();

        final GoldLeafConfig validEnabled = GoldLeafConfig.defaults();
        validEnabled.network.entityTrackerSharedBroadcastThreshold = 2;
        validEnabled.validate();

        final GoldLeafConfig invalidOne = GoldLeafConfig.defaults();
        invalidOne.network.entityTrackerSharedBroadcastThreshold = 1;
        assertThrows(ConfigurateException.class, invalidOne::validate);

        final GoldLeafConfig invalidNeg = GoldLeafConfig.defaults();
        invalidNeg.network.entityTrackerSharedBroadcastThreshold = -5;
        assertThrows(ConfigurateException.class, invalidNeg::validate);
    }

    @Test
    void broadcastGenericChecksInterceptorOncePerViewerAndMatchesHandlerNamesCaseInsensitively() {
        final List<MockViewer> viewers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            viewers.add(new MockViewer("v-" + i, i == 0 || i == 5, false));
        }
        final AtomicInteger guardCalls = new AtomicInteger();
        final SharedBroadcastPacketEncoder.BroadcastResult result = SharedBroadcastPacketEncoder.broadcastGeneric(
            viewers,
            "SyncPacket",
            4,
            pkt -> true,
            viewer -> {
                guardCalls.incrementAndGet();
                return viewer.hasInterceptor();
            },
            pkt -> SharedBroadcastPacketEncoder.allocateBuffer(PooledByteBufAllocator.DEFAULT, new byte[] {7, 8}),
            (v, s) -> ReferenceCountUtil.safeRelease(s),
            (v, p) -> {
            }
        );

        assertTrue(result.usedSharedBuffer());
        assertEquals(viewers.size(), guardCalls.get(),
            "Interceptor guard must run at most once per viewer (single-pass mask)");
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("ProtocolLib_encoder"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("PE-decoder"));
        assertTrue(SharedBroadcastPacketEncoder.isInterceptorHandlerName("ViaBackwards"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("encoder"));
        assertFalse(SharedBroadcastPacketEncoder.isInterceptorHandlerName("packet_handler"));

        final var syncPkt = new net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket(
            42,
            net.minecraft.world.entity.PositionPath.of(net.minecraft.world.phys.Vec3.ZERO),
            0.0F,
            0.0F,
            true
        );
        assertTrue(SharedBroadcastPacketEncoder.isEligiblePacket(syncPkt),
            "MC 26.3 ClientboundEntityPositionSyncPacket must be eligible for shared broadcast");

        // Survival action/combat packets are viewer-independent and must encode once into the shared slab
        // while staying PACKET_CRITICAL in BroadcastLodController (never LOD-dropped).
        for (final Packet<?> survivalPkt : List.of(
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundAnimatePacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundDamageEventPacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket.class),
            org.mockito.Mockito.mock(net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket.class)
        )) {
            assertTrue(SharedBroadcastPacketEncoder.isEligiblePacket(survivalPkt),
                survivalPkt.getClass().getSimpleName() + " must be eligible for shared broadcast");
            assertEquals(BroadcastLodController.PACKET_CRITICAL, BroadcastLodController.classifyPacket(survivalPkt),
                survivalPkt.getClass().getSimpleName() + " must remain PACKET_CRITICAL under BroadcastLodController");
        }
    }

    @Test
    void channelStateCachesEncoderInvalidatesOnRemovalAndCoalescesTrackerTickFlushes() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final AtomicInteger writeCalls = new AtomicInteger();
        final AtomicInteger voidPromiseWrites = new AtomicInteger();
        final AtomicInteger flushCalls = new AtomicInteger();

        final EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast("timeout", new ChannelDuplexHandler());
            channel.pipeline().addLast("splitter", new ChannelDuplexHandler());
            channel.pipeline().addLast("decoder", new ChannelDuplexHandler());
            channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) {
                    writeCalls.incrementAndGet();
                    if (promise.isVoid()) {
                        voidPromiseWrites.incrementAndGet();
                    }
                    ReferenceCountUtil.safeRelease(msg);
                }

                @Override
                public void flush(final ChannelHandlerContext ctx) {
                    flushCalls.incrementAndGet();
                    ctx.flush();
                }
            });
            channel.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
            channel.pipeline().addLast("packet_handler", new ChannelDuplexHandler());

            // Outside a tracker batch, currentBatchEpoch() is Long.MIN_VALUE (immediate revalidation, Folia-safe).
            assertEquals(Long.MIN_VALUE, SharedBroadcastPacketEncoder.currentBatchEpoch());

            final SharedBroadcastPacketEncoder.ChannelBroadcastState stateTick1 =
                SharedBroadcastPacketEncoder.resolveChannelState(channel, 100L);
            assertFalse(stateTick1.isIntercepted(), "Standard vanilla pipeline must not be flagged as intercepted");
            assertTrue(stateTick1.getEncoderCtx() != null && !stateTick1.getEncoderCtx().isRemoved());

            // Within a tracker tick batch, 5 writes to the same channel must coalesce into exactly 1 flush.
            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            final ByteBuf shared = SharedBroadcastPacketEncoder.allocateBuffer(
                PooledByteBufAllocator.DEFAULT,
                new byte[] {9, 8, 7, 6}
            );
            try {
                encoder.beginTrackerTickBatch();
                final long epoch1 = SharedBroadcastPacketEncoder.currentBatchEpoch();
                assertTrue(epoch1 > 0L, "Active tracker batch must expose positive monotonic region epoch");
                try {
                    for (int i = 0; i < 5; i++) {
                        SharedBroadcastPacketEncoder.writeSliceToChannel(channel, stateTick1, shared.retainedSlice());
                    }
                    assertEquals(5, writeCalls.get());
                    assertEquals(5, voidPromiseWrites.get(), "All shared slice writes must use channel.voidPromise()");
                    assertEquals(0, flushCalls.get(), "Flushes must be deferred until endTrackerTickBatch()");
                } finally {
                    encoder.endTrackerTickBatch();
                }
                assertEquals(Long.MIN_VALUE, SharedBroadcastPacketEncoder.currentBatchEpoch());
                assertEquals(1, flushCalls.get(), "Tracker batch must flush each touched channel exactly once");

                // Next tracker batch advances the epoch monotonically without touching MinecraftServer.getTickCount().
                encoder.beginTrackerTickBatch();
                try {
                    assertTrue(SharedBroadcastPacketEncoder.currentBatchEpoch() > epoch1);
                } finally {
                    encoder.endTrackerTickBatch();
                }

                // Outside a tracker batch, writes must flush immediately so packets never stall.
                SharedBroadcastPacketEncoder.writeSliceToChannel(channel, stateTick1, shared.retainedSlice());
                assertEquals(6, writeCalls.get());
                assertEquals(6, voidPromiseWrites.get());
                assertEquals(2, flushCalls.get(), "Unbatched write must flush immediately");
            } finally {
                ReferenceCountUtil.safeRelease(shared);
            }
            assertEquals(0, shared.refCnt(), "Shared buffer must have zero leaked references (S-002)");

            // Dynamically injected interceptor is picked up on the next server tick.
            channel.pipeline().addAfter(HandlerNames.ENCODER, "ProtocolLib_custom", new ChannelDuplexHandler());
            assertFalse(
                SharedBroadcastPacketEncoder.resolveChannelState(channel, 100L).isIntercepted(),
                "Same-tick cached state avoids re-walking pipeline per packet"
            );
            assertTrue(
                SharedBroadcastPacketEncoder.resolveChannelState(channel, 101L).isIntercepted(),
                "Next server tick must detect newly injected interceptor handler"
            );

            // Removing the encoder handler invalidates cached state immediately even on the same tick.
            channel.pipeline().remove(HandlerNames.ENCODER);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState afterRemove =
                SharedBroadcastPacketEncoder.resolveChannelState(channel, 101L);
            assertTrue(afterRemove.getEncoderCtx() == null || afterRemove.isIntercepted());
        } finally {
            channel.finishAndReleaseAll();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void loopbackCoalescedFlushDeliversExactBytesWithZeroLeaks() throws Exception {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final boolean useEpoll = Epoll.isAvailable();
        final IoHandlerFactory ioFactory = useEpoll ? EpollIoHandler.newFactory() : NioIoHandler.newFactory();
        final EventLoopGroup serverBoss = new MultiThreadIoEventLoopGroup(1, ioFactory);
        final EventLoopGroup serverWorkers = new MultiThreadIoEventLoopGroup(2, ioFactory);
        final EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(2, ioFactory);
        final int viewerCount = 32;
        final int packetsPerTick = 15;
        final int ticks = 4;
        final byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        final long expectedBytes = (long) viewerCount * packetsPerTick * ticks * payload.length;
        final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
        final List<Channel> clientChannels = new ArrayList<>(viewerCount);
        final CountDownLatch connected = new CountDownLatch(viewerCount);
        final AtomicLong receivedBytes = new AtomicLong();
        final CountDownLatch allReceived = new CountDownLatch(1);
        Channel serverBind = null;

        try {
            final ServerBootstrap sb = new ServerBootstrap()
                .group(serverBoss, serverWorkers)
                .channel(useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline().addLast("timeout", new ChannelDuplexHandler());
                        ch.pipeline().addLast("prepender", new ChannelDuplexHandler());
                        ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                        ch.pipeline().addLast("packet_handler", new ChannelDuplexHandler());
                        serverChannels.add(ch);
                        connected.countDown();
                    }
                });
            serverBind = sb.bind("127.0.0.1", 0).sync().channel();
            final int port = ((InetSocketAddress) serverBind.localAddress()).getPort();

            final Bootstrap cb = new Bootstrap()
                .group(clientGroup)
                .channel(useEpoll ? EpollSocketChannel.class : NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                                if (msg instanceof ByteBuf buf) {
                                    try {
                                        if (receivedBytes.addAndGet(buf.readableBytes()) >= expectedBytes) {
                                            allReceived.countDown();
                                        }
                                    } finally {
                                        buf.release();
                                    }
                                } else {
                                    ReferenceCountUtil.safeRelease(msg);
                                }
                            }
                        });
                    }
                });
            for (int i = 0; i < viewerCount; i++) {
                clientChannels.add(cb.connect("127.0.0.1", port).sync().channel());
            }
            assertTrue(connected.await(10, TimeUnit.SECONDS), "All loopback viewers must connect");

            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            for (int tick = 0; tick < ticks; tick++) {
                encoder.beginTrackerTickBatch();
                final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
                try {
                    for (int p = 0; p < packetsPerTick; p++) {
                        final ByteBuf shared = SharedBroadcastPacketEncoder.allocateBuffer(
                            PooledByteBufAllocator.DEFAULT,
                            payload
                        );
                        try {
                            for (final Channel ch : serverChannels) {
                                final SharedBroadcastPacketEncoder.ChannelBroadcastState st =
                                    SharedBroadcastPacketEncoder.resolveChannelState(ch, epoch);
                                assertFalse(st.isIntercepted());
                                SharedBroadcastPacketEncoder.writeSliceToChannel(ch, st, shared.retainedSlice());
                            }
                        } finally {
                            ReferenceCountUtil.safeRelease(shared);
                        }
                    }
                } finally {
                    encoder.endTrackerTickBatch();
                }
            }

            assertTrue(allReceived.await(10, TimeUnit.SECONDS), "All coalesced wire bytes must drain to clients");
            assertEquals(expectedBytes, receivedBytes.get(), "Exact byte parity required across all viewers (S-001)");
        } finally {
            for (final Channel ch : clientChannels) {
                ch.close().syncUninterruptibly();
            }
            if (serverBind != null) {
                serverBind.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverWorkers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverBoss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    private static byte[] encodeViaVanillaPipeline(final byte[] payload, final int threshold) {
        final EmbeddedChannel ch = threshold < 0
            ? new EmbeddedChannel(new Varint21LengthFieldPrepender())
            : new EmbeddedChannel(new Varint21LengthFieldPrepender(), new CompressionEncoder(threshold));
        try {
            final ByteBuf in = Unpooled.wrappedBuffer(payload);
            assertTrue(ch.writeOutbound(in));
            ch.flushOutbound();
            final ByteBuf out = ch.readOutbound();
            assertNotNull(out);
            try {
                final byte[] bytes = new byte[out.readableBytes()];
                out.readBytes(bytes);
                return bytes;
            } finally {
                out.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static List<byte[]> decodeViaVanillaPipeline(final byte[] wireBytes, final int threshold) {
        final EmbeddedChannel ch = threshold < 0
            ? new EmbeddedChannel(new Varint21FrameDecoder(null))
            : new EmbeddedChannel(new Varint21FrameDecoder(null), new CompressionDecoder(null, threshold, true));
        try {
            assertTrue(ch.writeInbound(Unpooled.wrappedBuffer(wireBytes)));
            final List<byte[]> decoded = new ArrayList<>();
            ByteBuf frame;
            while ((frame = ch.readInbound()) != null) {
                try {
                    final byte[] bytes = new byte[frame.readableBytes()];
                    frame.readBytes(bytes);
                    decoded.add(bytes);
                } finally {
                    frame.release();
                }
            }
            return decoded;
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void wireFramingMatchesVanillaPipelineBitForBitAcrossAllThreeCompressionModes() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            final byte[] smallPayload = "move-entity-delta-17B".getBytes(StandardCharsets.UTF_8);
            final byte[] largePayload = new byte[512];
            for (int i = 0; i < largePayload.length; i++) {
                largePayload[i] = (byte) ((i * 7 + (i / 16)) & 0xFF);
            }

            // 1. Uncompressed (threshold = -1)
            final ByteBuf smallBuf = PooledByteBufAllocator.DEFAULT.buffer(smallPayload.length).writeBytes(smallPayload);
            try {
                final byte[] preFramed = SharedBroadcastPacketEncoder.frameWirePacket(smallBuf, -1);
                assertNotNull(preFramed);
                final byte[] vanilla = encodeViaVanillaPipeline(smallPayload, -1);
                assertArrayEquals(vanilla, preFramed, "Uncompressed wire bytes must match Varint21LengthFieldPrepender bit-for-bit");
                final List<byte[]> decoded = decodeViaVanillaPipeline(preFramed, -1);
                assertEquals(1, decoded.size());
                assertArrayEquals(smallPayload, decoded.get(0));
            } finally {
                smallBuf.release();
            }

            // 2. Below compression threshold (0 <= len < threshold)
            final ByteBuf belowBuf = PooledByteBufAllocator.DEFAULT.directBuffer(smallPayload.length).writeBytes(smallPayload);
            try {
                final byte[] preFramed = SharedBroadcastPacketEncoder.frameWirePacket(belowBuf, 256);
                assertNotNull(preFramed);
                final byte[] vanilla = encodeViaVanillaPipeline(smallPayload, 256);
                assertArrayEquals(vanilla, preFramed, "Below-threshold wire bytes must match CompressionEncoder+Prepender bit-for-bit");
                final List<byte[]> decoded = decodeViaVanillaPipeline(preFramed, 256);
                assertEquals(1, decoded.size());
                assertArrayEquals(smallPayload, decoded.get(0));
            } finally {
                belowBuf.release();
            }

            // 3. At/above compression threshold (len >= threshold) — both heap and direct ByteBuf inputs
            for (final boolean direct : new boolean[] {false, true}) {
                final ByteBuf aboveBuf = direct
                    ? PooledByteBufAllocator.DEFAULT.directBuffer(largePayload.length).writeBytes(largePayload)
                    : PooledByteBufAllocator.DEFAULT.heapBuffer(largePayload.length).writeBytes(largePayload);
                try {
                    final byte[] preFramed = SharedBroadcastPacketEncoder.frameWirePacket(aboveBuf, 256);
                    assertNotNull(preFramed);
                    final byte[] vanilla = encodeViaVanillaPipeline(largePayload, 256);
                    assertArrayEquals(vanilla, preFramed, "Compressed wire bytes must match JDK CompressionEncoder+Prepender bit-for-bit");
                    final List<byte[]> decoded = decodeViaVanillaPipeline(preFramed, 256);
                    assertEquals(1, decoded.size());
                    assertArrayEquals(largePayload, decoded.get(0));
                } finally {
                    aboveBuf.release();
                }
            }

            // 4. Oversize fail-closed checks (S-004): > 8,388,608 or VarInt > 3 bytes (>= 2,097,152)
            final ByteBuf varInt4Buf = Unpooled.wrappedBuffer(new byte[2_097_152]);
            assertNull(SharedBroadcastPacketEncoder.frameWirePacket(varInt4Buf, -1),
                "Uncompressed payload requiring 4-byte VarInt length must fail closed");
            final ByteBuf tooBigBuf = Unpooled.wrappedBuffer(new byte[8_388_609]);
            assertNull(SharedBroadcastPacketEncoder.frameWirePacket(tooBigBuf, 256),
                "Payload > 8,388,608 bytes must fail closed");
        } finally {
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void pipelineGuardsFailClosedOnNonTcpPrependerCustomBetweenHandlerAndUseDirectConnectionSlot() {
        final EmbeddedChannel vanilla = new EmbeddedChannel();
        final EmbeddedChannel localCh = new EmbeddedChannel();
        final EmbeddedChannel customBetween = new EmbeddedChannel();
        try {
            // Standard vanilla pipeline with FlushConsolidationHandler + FlowControlHandler + compress + hackfix
            vanilla.pipeline().addLast(new FlushConsolidationHandler(256, true));
            vanilla.pipeline().addLast(HandlerNames.TIMEOUT, new ChannelDuplexHandler());
            vanilla.pipeline().addLast(HandlerNames.SPLITTER, new ChannelDuplexHandler());
            vanilla.pipeline().addLast(new FlowControlHandler());
            vanilla.pipeline().addLast(HandlerNames.DECODER, new ChannelDuplexHandler());
            vanilla.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            vanilla.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(256));
            vanilla.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
            vanilla.pipeline().addLast("hackfix", new ChannelDuplexHandler());
            vanilla.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelDuplexHandler());

            final Connection conn = new Connection(PacketFlow.SERVERBOUND);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st =
                SharedBroadcastPacketEncoder.resolveConnectionState(conn, vanilla, 42L);
            assertSame(st, conn.goldleaf$broadcastState, "Broadcast state must reside directly on Connection.goldleaf$broadcastState");
            assertFalse(st.isIntercepted());
            assertTrue(st.isPreFrameEligible(), "Standard vanilla pipeline must allow pre-framing");
            assertFalse(st.isEncrypted());
            assertEquals(256, st.getCompressionThreshold());

            // Adding encrypt marks encrypted=true while keeping pre-framing enabled
            vanilla.pipeline().addBefore(HandlerNames.PREPENDER, HandlerNames.ENCRYPT, new ChannelDuplexHandler());
            final SharedBroadcastPacketEncoder.ChannelBroadcastState stEnc =
                SharedBroadcastPacketEncoder.resolveConnectionState(conn, vanilla, 43L);
            assertSame(st, stEnc);
            assertTrue(stEnc.isPreFrameEligible());
            assertTrue(stEnc.isEncrypted());

            // Non-TCP LocalFrameEncoder must fail closed (canPreFrame == false)
            localCh.pipeline().addLast(HandlerNames.PREPENDER, new LocalFrameEncoder());
            localCh.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
            final SharedBroadcastPacketEncoder.ChannelBroadcastState localSt =
                SharedBroadcastPacketEncoder.resolveChannelState(localCh, 42L);
            assertFalse(localSt.isIntercepted());
            assertFalse(localSt.isPreFrameEligible(), "LocalFrameEncoder prepender must fail closed to encoderCtx");

            // Any unknown handler strictly between prepender and encoder must fail closed (S-004)
            customBetween.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            customBetween.pipeline().addLast("custom_tag_outbound", new ChannelDuplexHandler());
            customBetween.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
            final SharedBroadcastPacketEncoder.ChannelBroadcastState betweenSt =
                SharedBroadcastPacketEncoder.resolveChannelState(customBetween, 42L);
            assertFalse(betweenSt.isIntercepted());
            assertFalse(betweenSt.isPreFrameEligible(), "Unknown handler between prepender and encoder must disable pre-framing");
        } finally {
            vanilla.finishAndReleaseAll();
            localCh.finishAndReleaseAll();
            customBetween.finishAndReleaseAll();
        }
    }

    @Test
    void inPlaceEncryptionReceivesUnsharedViewerOwnedBufferWithoutCrossViewerAliasing() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final int viewerCount = 4;
        final EmbeddedChannel[] channels = new EmbeddedChannel[viewerCount];
        final SharedBroadcastPacketEncoder.ChannelBroadcastState[] states =
            new SharedBroadcastPacketEncoder.ChannelBroadcastState[viewerCount];
        final byte[] keys = new byte[] {0x11, 0x37, 0x5A, (byte) 0xA5};
        final AtomicInteger nonUniqueRefCntSeen = new AtomicInteger();

        try {
            for (int v = 0; v < viewerCount; v++) {
                final byte key = keys[v];
                final EmbeddedChannel ch = new EmbeddedChannel();
                ch.pipeline().addLast(HandlerNames.ENCRYPT, new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) {
                        if (msg instanceof ByteBuf buf) {
                            if (buf.refCnt() != 1) {
                                nonUniqueRefCntSeen.incrementAndGet();
                            }
                            // Mutate in-place exactly like Velocity CipherEncoder AES-CFB8
                            final int start = buf.readerIndex();
                            final int len = buf.readableBytes();
                            for (int i = 0; i < len; i++) {
                                buf.setByte(start + i, buf.getByte(start + i) ^ key);
                            }
                        }
                        ctx.write(msg, promise);
                    }
                });
                ch.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                ch.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(64));
                ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                channels[v] = ch;
            }

            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            final List<byte[]> expectedPayloads = new ArrayList<>();
            encoder.beginTrackerTickBatch();
            final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
            try {
                for (int v = 0; v < viewerCount; v++) {
                    states[v] = SharedBroadcastPacketEncoder.resolveChannelState(channels[v], epoch);
                    assertTrue(states[v].isPreFrameEligible());
                    assertTrue(states[v].isEncrypted());
                }
                for (int p = 0; p < 5; p++) {
                    final byte[] raw = (p % 2 == 0)
                        ? ("enc-small-" + p).getBytes(StandardCharsets.UTF_8)
                        : ("enc-large-payload-repeated-".repeat(6) + p).getBytes(StandardCharsets.UTF_8);
                    expectedPayloads.add(raw);
                    final ByteBuf payload = Unpooled.wrappedBuffer(raw);
                    SharedBroadcastPacketEncoder.dispatchPayloadToChannels(payload, channels, states, viewerCount, null, null);
                }
            } finally {
                encoder.endTrackerTickBatch();
            }
            for (int v = 0; v < viewerCount; v++) {
                channels[v].runPendingTasks();
            }

            // Also send 1 unbatched packet (depth == 0) to verify unbatched encrypted isolation.
            final byte[] unbatchedRaw = "unbatched-encrypted-packet".getBytes(StandardCharsets.UTF_8);
            expectedPayloads.add(unbatchedRaw);
            SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                Unpooled.wrappedBuffer(unbatchedRaw), channels, states, viewerCount, null, null
            );

            assertEquals(0, nonUniqueRefCntSeen.get(), "CipherEncoder must always receive refCnt == 1 unshared ByteBuf (S-001)");

            for (int v = 0; v < viewerCount; v++) {
                channels[v].runPendingTasks();
                final byte key = keys[v];
                final ByteBuf merged = Unpooled.buffer();
                try {
                    ByteBuf out;
                    while ((out = channels[v].readOutbound()) != null) {
                        try {
                            while (out.isReadable()) {
                                merged.writeByte(out.readByte() ^ key);
                            }
                        } finally {
                            out.release();
                        }
                    }
                    final byte[] decryptedWire = new byte[merged.readableBytes()];
                    merged.readBytes(decryptedWire);
                    final List<byte[]> decoded = decodeViaVanillaPipeline(decryptedWire, 64);
                    assertEquals(expectedPayloads.size(), decoded.size(), "Viewer " + v + " must receive all packets");
                    for (int p = 0; p < expectedPayloads.size(); p++) {
                        assertArrayEquals(expectedPayloads.get(p), decoded.get(p), "Viewer " + v + " packet " + p);
                    }
                } finally {
                    merged.release();
                }
            }
        } finally {
            for (final EmbeddedChannel ch : channels) {
                if (ch != null) {
                    ch.finishAndReleaseAll();
                }
            }
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void mixedCompressionThresholdsClosedMidWaveAndRejectedExecutionFailClosedWithoutLeaks() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final EmbeddedChannel chCompressed = new EmbeddedChannel();
        final EmbeddedChannel chUncompressed = new EmbeddedChannel();
        final EmbeddedChannel chCustomBetween = new EmbeddedChannel();
        final EmbeddedChannel chClosedMidWave = new EmbeddedChannel();
        final EventLoopGroup stoppedGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            chCompressed.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            chCompressed.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(256));
            chCompressed.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());

            chUncompressed.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            chUncompressed.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());

            chCustomBetween.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            chCustomBetween.pipeline().addLast("custom_mid", new ChannelDuplexHandler());
            chCustomBetween.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());

            chClosedMidWave.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
            chClosedMidWave.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(256));
            chClosedMidWave.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());

            final Channel[] chs = new Channel[] {chCompressed, chUncompressed, chCustomBetween, chClosedMidWave};
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] sts =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[chs.length];
            final byte[] raw = "mixed-threshold-payload".getBytes(StandardCharsets.UTF_8);

            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            encoder.beginTrackerTickBatch();
            final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
            try {
                for (int i = 0; i < chs.length; i++) {
                    sts[i] = SharedBroadcastPacketEncoder.resolveChannelState(chs[i], epoch);
                }
                assertTrue(sts[0].isPreFrameEligible() && sts[0].getCompressionThreshold() == 256);
                assertTrue(sts[1].isPreFrameEligible() && sts[1].getCompressionThreshold() == -1);
                assertFalse(sts[2].isPreFrameEligible());
                assertTrue(sts[3].isPreFrameEligible() && sts[3].getCompressionThreshold() == 256);

                SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                    Unpooled.wrappedBuffer(raw), chs, sts, chs.length, null, null
                );
                // Close chClosedMidWave before endTrackerTickBatch runs the wave
                chClosedMidWave.close();
            } finally {
                encoder.endTrackerTickBatch();
            }

            chCompressed.runPendingTasks();
            chUncompressed.runPendingTasks();
            chCustomBetween.runPendingTasks();
            chClosedMidWave.runPendingTasks();

            assertArrayEquals(encodeViaVanillaPipeline(raw, 256), drainOutboundBytes(chCompressed));
            assertArrayEquals(encodeViaVanillaPipeline(raw, -1), drainOutboundBytes(chUncompressed));
            assertArrayEquals(encodeViaVanillaPipeline(raw, -1), drainOutboundBytes(chCustomBetween));
            assertEquals(0, drainOutboundBytes(chClosedMidWave).length);

            // Shutdown EventLoop rejecting wave must return false cleanly with zero leaks (S-002, S-004).
            stoppedGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            final EventLoopBroadcastWave dummyWave = new EventLoopBroadcastWave(
                new byte[] {1, 2},
                new Channel[] {chCompressed},
                new ChannelHandlerContext[] {sts[0].getPrependerCtx()},
                new int[] {2},
                new int[] {0},
                new int[] {2},
                new int[] {1},
                new int[] {0}
            );
            assertFalse(SharedBroadcastPacketEncoder.submitWaveToEventLoop(stoppedGroup.next(), dummyWave),
                "RejectedExecutionException on shutdown EventLoop must fail closed cleanly");
        } finally {
            chCompressed.finishAndReleaseAll();
            chUncompressed.finishAndReleaseAll();
            chCustomBetween.finishAndReleaseAll();
            chClosedMidWave.finishAndReleaseAll();
            stoppedGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    private static byte[] drainOutboundBytes(final EmbeddedChannel ch) {
        final ByteBuf merged = Unpooled.buffer();
        try {
            ByteBuf out;
            while ((out = ch.readOutbound()) != null) {
                try {
                    merged.writeBytes(out);
                } finally {
                    out.release();
                }
            }
            final byte[] res = new byte[merged.readableBytes()];
            merged.readBytes(res);
            return res;
        } finally {
            merged.release();
        }
    }

    @Test
    void multiEventLoopWaveLoopbackDeliversExactFramedPacketsInFifoOrderWithZeroLeaks() throws Exception {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final boolean useEpoll = Epoll.isAvailable();
        final IoHandlerFactory ioFactory = useEpoll ? EpollIoHandler.newFactory() : NioIoHandler.newFactory();
        final EventLoopGroup serverBoss = new MultiThreadIoEventLoopGroup(1, ioFactory);
        final EventLoopGroup serverWorkers = new MultiThreadIoEventLoopGroup(2, ioFactory);
        final EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(2, ioFactory);
        final int viewerCount = 32;
        final int packetsPerTick = 15;
        final int ticks = 4;
        final int totalPacketsPerViewer = packetsPerTick * ticks;
        final int compressionThreshold = 64;

        final List<byte[]> expectedPayloads = new ArrayList<>(totalPacketsPerViewer);
        for (int idx = 0; idx < totalPacketsPerViewer; idx++) {
            final byte[] p = (idx % 3 == 0)
                ? ("wave-large-packet-body-".repeat(7) + idx).getBytes(StandardCharsets.UTF_8)
                : ("wave-small-pkt-" + idx).getBytes(StandardCharsets.UTF_8);
            expectedPayloads.add(p);
        }

        final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
        final List<Channel> clientChannels = new ArrayList<>(viewerCount);
        final List<List<byte[]>> receivedPerViewer = new ArrayList<>(viewerCount);
        for (int i = 0; i < viewerCount; i++) {
            receivedPerViewer.add(new CopyOnWriteArrayList<>());
        }
        final CountDownLatch connected = new CountDownLatch(viewerCount);
        final CountDownLatch allViewersDone = new CountDownLatch(viewerCount);
        final AtomicInteger viewerAssign = new AtomicInteger();
        Channel serverBind = null;

        try {
            final ServerBootstrap sb = new ServerBootstrap()
                .group(serverBoss, serverWorkers)
                .channel(useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline().addLast(new FlushConsolidationHandler(256, true));
                        ch.pipeline().addLast(HandlerNames.TIMEOUT, new ChannelDuplexHandler());
                        ch.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                        ch.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(compressionThreshold));
                        ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                        ch.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelDuplexHandler());
                        serverChannels.add(ch);
                        connected.countDown();
                    }
                });
            serverBind = sb.bind("127.0.0.1", 0).sync().channel();
            final int port = ((InetSocketAddress) serverBind.localAddress()).getPort();

            final Bootstrap cb = new Bootstrap()
                .group(clientGroup)
                .channel(useEpoll ? EpollSocketChannel.class : NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        final int myIdx = viewerAssign.getAndIncrement();
                        final List<byte[]> myList = receivedPerViewer.get(myIdx);
                        ch.pipeline().addLast(new Varint21FrameDecoder(null));
                        ch.pipeline().addLast(new CompressionDecoder(null, compressionThreshold, true));
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                                if (msg instanceof ByteBuf buf) {
                                    try {
                                        final byte[] bytes = new byte[buf.readableBytes()];
                                        buf.readBytes(bytes);
                                        myList.add(bytes);
                                        if (myList.size() == totalPacketsPerViewer) {
                                            allViewersDone.countDown();
                                        }
                                    } finally {
                                        buf.release();
                                    }
                                } else {
                                    ReferenceCountUtil.safeRelease(msg);
                                }
                            }
                        });
                    }
                });
            for (int i = 0; i < viewerCount; i++) {
                clientChannels.add(cb.connect("127.0.0.1", port).sync().channel());
            }
            assertTrue(connected.await(10, TimeUnit.SECONDS), "All 32 viewers must connect");

            final Channel[] chArray = serverChannels.toArray(new Channel[0]);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] stArray =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[chArray.length];
            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            int pktIdx = 0;
            for (int tick = 0; tick < ticks; tick++) {
                encoder.beginTrackerTickBatch();
                final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
                try {
                    for (int i = 0; i < chArray.length; i++) {
                        stArray[i] = SharedBroadcastPacketEncoder.resolveChannelState(chArray[i], epoch);
                        assertTrue(stArray[i].isPreFrameEligible(), "Loopback vanilla channel must use pre-framed wave");
                        assertEquals(compressionThreshold, stArray[i].getCompressionThreshold());
                    }
                    for (int p = 0; p < packetsPerTick; p++) {
                        final ByteBuf payload = Unpooled.wrappedBuffer(expectedPayloads.get(pktIdx++));
                        SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                            payload, chArray, stArray, chArray.length, null, null
                        );
                    }
                } finally {
                    encoder.endTrackerTickBatch();
                }
            }

            assertTrue(allViewersDone.await(10, TimeUnit.SECONDS), "All 32 viewers across 2 EventLoops must receive 60 packets");
            for (int v = 0; v < viewerCount; v++) {
                final List<byte[]> actual = receivedPerViewer.get(v);
                assertEquals(totalPacketsPerViewer, actual.size(), "Viewer " + v + " packet count mismatch");
                for (int p = 0; p < totalPacketsPerViewer; p++) {
                    assertArrayEquals(expectedPayloads.get(p), actual.get(p), "Viewer " + v + " FIFO payload " + p);
                }
            }
        } finally {
            for (final Channel ch : clientChannels) {
                ch.close().syncUninterruptibly();
            }
            if (serverBind != null) {
                serverBind.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverWorkers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverBoss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void versionedSeenBySetClearsBroadcastCacheAndVerifiedChunkOnEveryMutation() {
        final ChunkMap.VersionedSeenBySet set = new ChunkMap.VersionedSeenBySet();
        final NearbyPlayers nearbyPlayers = new NearbyPlayers(null);
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(17L, nearbyPlayers);

        final ServerPlayerConnection c1 = new StubPlayerConnection();
        final ServerPlayerConnection c2 = new StubPlayerConnection();
        final ServerPlayerConnection c3 = new StubPlayerConnection();

        set.add(c1);
        set.add(c2);
        set.goldleaf$broadcastCache = new Object();
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount());
        assertSame(chunk, set.goldleaf$getVerifiedChunkIfCurrent());

        // add() must clear both broadcastCache and verifiedChunk immediately (S-002)
        assertTrue(set.add(c3));
        assertNull(set.goldleaf$broadcastCache);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());

        // remove() must clear both
        set.goldleaf$broadcastCache = new Object();
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount());
        assertTrue(set.remove(c3));
        assertNull(set.goldleaf$broadcastCache);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());

        // iterator().remove() must clear both
        set.goldleaf$broadcastCache = new Object();
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount());
        final var it = set.iterator();
        assertTrue(it.hasNext());
        it.next();
        it.remove();
        assertNull(set.goldleaf$broadcastCache);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());

        // removeIf() must clear both
        set.add(c3);
        set.goldleaf$broadcastCache = new Object();
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount());
        assertTrue(set.removeIf(conn -> conn == c3));
        assertNull(set.goldleaf$broadcastCache);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());

        // clear() must clear both
        set.goldleaf$broadcastCache = new Object();
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount());
        set.clear();
        assertNull(set.goldleaf$broadcastCache);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());

        // Stale chunk updateCount must fail closed even without set mutation
        set.add(c1);
        set.goldleaf$markVerifiedChunk(chunk, chunk.getUpdateCount() - 1L);
        assertNull(set.goldleaf$getVerifiedChunkIfCurrent());
    }

    @Test
    void groupExcludeWaveDeduplicatesChunksAndPreservesSelfExclusionNonMemberGuardAndEncryption() {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        final int viewerCount = 6;
        final EmbeddedChannel[] channels = new EmbeddedChannel[viewerCount];
        final SharedBroadcastPacketEncoder.ChannelBroadcastState[] states =
            new SharedBroadcastPacketEncoder.ChannelBroadcastState[viewerCount];
        final byte[] keys = new byte[] {0x13, 0x29, 0x41, 0x57, 0x6B, (byte) 0x8F};
        final AtomicInteger nonUniqueRefCntSeen = new AtomicInteger();

        try {
            for (int v = 0; v < viewerCount; v++) {
                final byte key = keys[v];
                final EmbeddedChannel ch = new EmbeddedChannel();
                ch.pipeline().addLast(HandlerNames.ENCRYPT, new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) {
                        if (msg instanceof ByteBuf buf) {
                            if (buf.refCnt() != 1) {
                                nonUniqueRefCntSeen.incrementAndGet();
                            }
                            final int start = buf.readerIndex();
                            final int len = buf.readableBytes();
                            for (int i = 0; i < len; i++) {
                                buf.setByte(start + i, buf.getByte(start + i) ^ key);
                            }
                        }
                        ctx.write(msg, promise);
                    }
                });
                ch.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                ch.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(64));
                ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                channels[v] = ch;
            }

            final byte[] pMob = new byte[] {0x2B, 0x01, 0x02, 0x03, 0x04, 0x05};
            final byte[] pSelf0 = new byte[] {0x2B, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15};
            final byte[] pIndiv = new byte[] {0x2B, 0x55, 0x56, 0x57};
            final byte[] pSelf0Rot = new byte[] {0x4C, 0x20, 0x21, 0x22};
            final byte[] pSub = new byte[] {0x2B, 0x70, 0x71, 0x72, 0x73, 0x74};

            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            encoder.beginTrackerTickBatch();
            try {
                final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
                for (int v = 0; v < viewerCount; v++) {
                    states[v] = SharedBroadcastPacketEncoder.resolveChannelState(channels[v], epoch);
                    assertTrue(states[v].isPreFrameEligible());
                    assertTrue(states[v].isEncrypted());
                }

                // Group 1 (viewers 0..5) and reversed-order Group 1b must deduplicate to 1 unique group
                final SharedBroadcastPacketEncoder.WaveViewerGroup gFull =
                    SharedBroadcastPacketEncoder.registerGroupForTest(channels, states, viewerCount);
                final Channel[] reversedCh = new Channel[viewerCount];
                final SharedBroadcastPacketEncoder.ChannelBroadcastState[] reversedSt =
                    new SharedBroadcastPacketEncoder.ChannelBroadcastState[viewerCount];
                for (int i = 0; i < viewerCount; i++) {
                    reversedCh[i] = channels[viewerCount - 1 - i];
                    reversedSt[i] = states[viewerCount - 1 - i];
                }
                final SharedBroadcastPacketEncoder.WaveViewerGroup gFullDup =
                    SharedBroadcastPacketEncoder.registerGroupForTest(reversedCh, reversedSt, viewerCount);
                assertSame(gFull, gFullDup, "Identical pure viewer sets in different orders must deduplicate");
                assertEquals(1, SharedBroadcastPacketEncoder.currentUniqueGroupCountForTest());

                // Group 2 (subset viewers 0..3) creates a distinct 2nd group
                final SharedBroadcastPacketEncoder.WaveViewerGroup gSub =
                    SharedBroadcastPacketEncoder.registerGroupForTest(
                        Arrays.copyOf(channels, 4), Arrays.copyOf(states, 4), 4
                    );
                assertNotSame(gFull, gSub);
                assertEquals(2, SharedBroadcastPacketEncoder.currentUniqueGroupCountForTest());

                // Emit gFull mob (no excl), gFull self0 (excl v0), interleaved individual (to v0,v1 — forces non-contiguous slab),
                // gFull self0Rot (excl v0), and gSub with NON-MEMBER exclusion (v5 is NOT in gSub — bitset must guard!)
                SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(pMob), gFull, null);
                SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(pSelf0), gFull, states[0]);
                SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                    Unpooled.wrappedBuffer(pIndiv),
                    new Channel[] {channels[0], channels[1]},
                    new SharedBroadcastPacketEncoder.ChannelBroadcastState[] {states[0], states[1]},
                    2,
                    null,
                    null
                );
                SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(pSelf0Rot), gFull, states[0]);
                SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(pSub), gSub, states[5]);
            } finally {
                encoder.endTrackerTickBatch();
            }

            assertEquals(0, SharedBroadcastPacketEncoder.currentUniqueGroupCountForTest(), "Groups must clear in finally (S-002)");
            for (int v = 0; v < viewerCount; v++) {
                channels[v].runPendingTasks();
            }
            assertEquals(0, nonUniqueRefCntSeen.get(), "CipherEncoder must always observe refCnt == 1");

            // Expected per-viewer decoded packets (group 0, then group 1, then individual):
            // v0: [pMob, pSub, pIndiv] (excluded from pSelf0 & pSelf0Rot)
            // v1: [pMob, pSelf0, pSelf0Rot, pSub, pIndiv]
            // v2, v3: [pMob, pSelf0, pSelf0Rot, pSub]
            // v4, v5: [pMob, pSelf0, pSelf0Rot] (v5 non-member exclusion on gSub did NOT corrupt v5's byte count!)
            final List<List<byte[]>> expected = List.of(
                List.of(pMob, pSub, pIndiv),
                List.of(pMob, pSelf0, pSelf0Rot, pSub, pIndiv),
                List.of(pMob, pSelf0, pSelf0Rot, pSub),
                List.of(pMob, pSelf0, pSelf0Rot, pSub),
                List.of(pMob, pSelf0, pSelf0Rot),
                List.of(pMob, pSelf0, pSelf0Rot)
            );
            for (int v = 0; v < viewerCount; v++) {
                final ByteBuf out = channels[v].readOutbound();
                assertNotNull(out, "Viewer " + v + " must receive coalesced encrypted buffer");
                assertNull(channels[v].readOutbound(), "Viewer " + v + " must receive exactly 1 coalesced buffer");
                try {
                    final byte key = keys[v];
                    final byte[] decrypted = new byte[out.readableBytes()];
                    out.readBytes(decrypted);
                    for (int i = 0; i < decrypted.length; i++) {
                        decrypted[i] = (byte) (decrypted[i] ^ key);
                    }
                    final EmbeddedChannel decoder = new EmbeddedChannel(
                        new Varint21FrameDecoder(null),
                        new CompressionDecoder(64, false)
                    );
                    try {
                        decoder.writeInbound(Unpooled.wrappedBuffer(decrypted));
                        final List<byte[]> expList = expected.get(v);
                        for (int p = 0; p < expList.size(); p++) {
                            final ByteBuf decoded = decoder.readInbound();
                            assertNotNull(decoded, "Viewer " + v + " missing packet " + p);
                            try {
                                final byte[] actual = new byte[decoded.readableBytes()];
                                decoded.readBytes(actual);
                                assertArrayEquals(expList.get(p), actual, "Viewer " + v + " packet " + p);
                            } finally {
                                decoded.release();
                            }
                        }
                        assertNull(decoder.readInbound(), "Viewer " + v + " received unexpected extra packet");
                    } finally {
                        decoder.finishAndReleaseAll();
                    }
                } finally {
                    out.release();
                }
            }
        } finally {
            for (final EmbeddedChannel ch : channels) {
                if (ch != null) {
                    ch.finishAndReleaseAll();
                }
            }
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void multiEventLoopGroupExcludeWaveLoopbackDeliversExactPerViewerStreamUnderParanoid() throws Exception {
        final ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);

        final int viewerCount = 24;
        final int ticks = 3;
        final int compressionThreshold = 64;
        final int[] expectedPerViewerCount = new int[viewerCount];
        final List<List<byte[]>> expectedPerViewer = new ArrayList<>(viewerCount);
        for (int v = 0; v < viewerCount; v++) {
            expectedPerViewer.add(new ArrayList<>());
            expectedPerViewerCount[v] = ticks * ((viewerCount - 1) * 2 + 2 + ((v & 1) == 0 ? 1 : 0));
        }

        final IoHandlerFactory ioFactory = NioIoHandler.newFactory();
        final EventLoopGroup serverBoss = new MultiThreadIoEventLoopGroup(1, ioFactory);
        final EventLoopGroup serverWorkers = new MultiThreadIoEventLoopGroup(2, ioFactory);
        final EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(2, ioFactory);

        final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
        final List<Channel> clientChannels = new ArrayList<>();
        final CountDownLatch connected = new CountDownLatch(viewerCount);
        final CountDownLatch allDone = new CountDownLatch(viewerCount);
        final List<List<byte[]>> receivedPerViewer = new ArrayList<>(viewerCount);
        for (int i = 0; i < viewerCount; i++) {
            receivedPerViewer.add(Collections.synchronizedList(new ArrayList<>()));
        }

        Channel serverBind = null;
        try {
            final ServerBootstrap sb = new ServerBootstrap()
                .group(serverBoss, serverWorkers)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                        ch.pipeline().addLast(HandlerNames.COMPRESS, new CompressionEncoder(compressionThreshold));
                        ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                        serverChannels.add(ch);
                        connected.countDown();
                    }
                });
            serverBind = sb.bind("127.0.0.1", 0).sync().channel();
            final int port = ((InetSocketAddress) serverBind.localAddress()).getPort();

            final AtomicInteger clientIdxGen = new AtomicInteger();
            final Bootstrap cb = new Bootstrap()
                .group(clientGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        final int myIdx = clientIdxGen.getAndIncrement();
                        final List<byte[]> myList = receivedPerViewer.get(myIdx);
                        final int targetCount = expectedPerViewerCount[myIdx];
                        ch.pipeline().addLast(new Varint21FrameDecoder(null));
                        ch.pipeline().addLast(new CompressionDecoder(compressionThreshold, false));
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                                if (msg instanceof ByteBuf buf) {
                                    try {
                                        final byte[] bytes = new byte[buf.readableBytes()];
                                        buf.readBytes(bytes);
                                        myList.add(bytes);
                                        if (myList.size() == targetCount) {
                                            allDone.countDown();
                                        }
                                    } finally {
                                        buf.release();
                                    }
                                } else {
                                    ReferenceCountUtil.safeRelease(msg);
                                }
                            }
                        });
                    }
                });

            for (int i = 0; i < viewerCount; i++) {
                clientChannels.add(cb.connect("127.0.0.1", port).sync().channel());
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (serverChannels.size() <= i && System.nanoTime() < deadline) {
                    Thread.yield();
                }
            }
            assertTrue(connected.await(10, TimeUnit.SECONDS));

            final Channel[] chArray = serverChannels.toArray(new Channel[0]);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] stArray =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[viewerCount];
            final Channel[] evenCh = new Channel[viewerCount / 2];
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] evenSt =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[viewerCount / 2];

            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            for (int tick = 0; tick < ticks; tick++) {
                encoder.beginTrackerTickBatch();
                final long epoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
                try {
                    for (int i = 0; i < viewerCount; i++) {
                        stArray[i] = SharedBroadcastPacketEncoder.resolveChannelState(chArray[i], epoch);
                    }
                    for (int i = 0; i < viewerCount / 2; i++) {
                        evenCh[i] = chArray[i * 2];
                        evenSt[i] = stArray[i * 2];
                    }
                    final SharedBroadcastPacketEncoder.WaveViewerGroup group =
                        SharedBroadcastPacketEncoder.registerGroupForTest(chArray, stArray, viewerCount);

                    final byte[] mob1 = new byte[] {0x2B, (byte) tick, 0x01, 0x0A, 0x0B};
                    SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(mob1), group, null);
                    for (int v = 0; v < viewerCount; v++) {
                        expectedPerViewer.get(v).add(mob1);
                    }

                    for (int src = 0; src < viewerCount; src++) {
                        final byte[] move = new byte[] {0x2B, (byte) tick, (byte) src, 0x11, 0x22, 0x33};
                        final byte[] rot = new byte[] {0x4C, (byte) tick, (byte) src, 0x44};
                        SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(
                            Unpooled.wrappedBuffer(move), group, stArray[src]
                        );
                        SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(
                            Unpooled.wrappedBuffer(rot), group, stArray[src]
                        );
                        for (int v = 0; v < viewerCount; v++) {
                            if (v != src) {
                                expectedPerViewer.get(v).add(move);
                                expectedPerViewer.get(v).add(rot);
                            }
                        }
                    }

                    final byte[] indiv = new byte[] {0x2B, (byte) tick, 0x7F, 0x7E, 0x7D};
                    SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                        Unpooled.wrappedBuffer(indiv), evenCh, evenSt, evenCh.length, null, null
                    );

                    final byte[] mob2 = new byte[120];
                    mob2[0] = 0x2B;
                    mob2[1] = (byte) tick;
                    for (int b = 2; b < mob2.length; b++) {
                        mob2[b] = (byte) ((b / 4) + tick);
                    }
                    SharedBroadcastPacketEncoder.dispatchGroupPayloadForTest(Unpooled.wrappedBuffer(mob2), group, null);
                    for (int v = 0; v < viewerCount; v++) {
                        expectedPerViewer.get(v).add(mob2);
                    }
                    for (int v = 0; v < viewerCount; v += 2) {
                        expectedPerViewer.get(v).add(indiv);
                    }
                } finally {
                    encoder.endTrackerTickBatch();
                }
            }

            assertTrue(allDone.await(10, TimeUnit.SECONDS), "All 24 viewers across 2 EventLoops must receive exact group-exclude waves");
            for (int v = 0; v < viewerCount; v++) {
                final List<byte[]> exp = expectedPerViewer.get(v);
                final List<byte[]> act = receivedPerViewer.get(v);
                assertEquals(exp.size(), act.size(), "Viewer " + v + " packet count mismatch");
                for (int p = 0; p < exp.size(); p++) {
                    assertArrayEquals(exp.get(p), act.get(p), "Viewer " + v + " packet " + p + " mismatch");
                }
            }
        } finally {
            for (final Channel ch : clientChannels) {
                ch.close().syncUninterruptibly();
            }
            if (serverBind != null) {
                serverBind.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverWorkers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverBoss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void concurrentRegionBatchesSharingChannelBroadcastStateNeverCorruptWaveViewerIds() throws Exception {
        final int totalViewers = 70; // >64 on one EventLoop so localViewerId crosses initial EventLoopBucket capacity (64)
        final int smallRegionCount = 12; // matches 12-viewer bucket length observed in 4200p AIOOBE
        final int ticks = 80;
        final int packetsPerTick = 8;

        final IoHandlerFactory ioFactory = NioIoHandler.newFactory();
        final EventLoopGroup serverBoss = new MultiThreadIoEventLoopGroup(1, ioFactory);
        final EventLoopGroup serverWorkers = new MultiThreadIoEventLoopGroup(1, ioFactory);
        final EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(2, ioFactory);

        final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
        final List<Channel> clientChannels = new ArrayList<>(totalViewers);
        final CountDownLatch connected = new CountDownLatch(totalViewers);
        final AtomicInteger[] receivedCounts = new AtomicInteger[totalViewers];
        final int[] expectedCounts = new int[totalViewers];
        final CountDownLatch allReceived = new CountDownLatch(totalViewers);

        for (int i = 0; i < totalViewers; i++) {
            receivedCounts[i] = new AtomicInteger();
            // Viewers 0..9, 16, and 64 are dispatched by BOTH regions; all 0..69 by Region A.
            final boolean inSmallRegion = (i < smallRegionCount - 2) || i == 16 || i == 64;
            expectedCounts[i] = ticks * packetsPerTick * (inSmallRegion ? 2 : 1);
        }

        Channel serverBind = null;
        try {
            final ServerBootstrap sb = new ServerBootstrap()
                .group(serverBoss, serverWorkers)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        ch.pipeline().addLast(HandlerNames.PREPENDER, new Varint21LengthFieldPrepender());
                        ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelDuplexHandler());
                        serverChannels.add(ch);
                        connected.countDown();
                    }
                });
            serverBind = sb.bind("127.0.0.1", 0).sync().channel();
            final int port = ((InetSocketAddress) serverBind.localAddress()).getPort();

            final AtomicInteger clientIdxGen = new AtomicInteger();
            final Bootstrap cb = new Bootstrap()
                .group(clientGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel ch) {
                        final int myIdx = clientIdxGen.getAndIncrement();
                        final AtomicInteger counter = receivedCounts[myIdx];
                        final int target = expectedCounts[myIdx];
                        ch.pipeline().addLast(new Varint21FrameDecoder(null));
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                                try {
                                    if (counter.incrementAndGet() == target) {
                                        allReceived.countDown();
                                    }
                                } finally {
                                    ReferenceCountUtil.safeRelease(msg);
                                }
                            }
                        });
                    }
                });

            for (int i = 0; i < totalViewers; i++) {
                clientChannels.add(cb.connect("127.0.0.1", port).sync().channel());
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (serverChannels.size() <= i && System.nanoTime() < deadline) {
                    Thread.yield();
                }
            }
            assertTrue(connected.await(10, TimeUnit.SECONDS));

            final Channel[] regionACh = serverChannels.toArray(new Channel[0]);
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] regionASt =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[totalViewers];
            final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
            encoder.beginTrackerTickBatch();
            try {
                final long initEpoch = SharedBroadcastPacketEncoder.currentBatchEpoch();
                for (int i = 0; i < totalViewers; i++) {
                    regionASt[i] = SharedBroadcastPacketEncoder.resolveChannelState(regionACh[i], initEpoch);
                }
            } finally {
                encoder.endTrackerTickBatch();
            }

            final Channel[] regionBCh = new Channel[smallRegionCount];
            final SharedBroadcastPacketEncoder.ChannelBroadcastState[] regionBSt =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState[smallRegionCount];
            for (int i = 0; i < smallRegionCount - 2; i++) {
                regionBCh[i] = regionACh[i];
                regionBSt[i] = regionASt[i];
            }
            regionBCh[smallRegionCount - 2] = regionACh[16];
            regionBSt[smallRegionCount - 2] = regionASt[16];
            regionBCh[smallRegionCount - 1] = regionACh[64];
            regionBSt[smallRegionCount - 1] = regionASt[64];

            final CountDownLatch startGate = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            final Thread regionAThread = new Thread(() -> {
                try {
                    startGate.await();
                    final byte[] payload = new byte[] {0x2B, 0x0A, 0x01, 0x02, 0x03};
                    for (int t = 0; t < ticks && failure.get() == null; t++) {
                        encoder.beginTrackerTickBatch();
                        try {
                            for (int p = 0; p < packetsPerTick; p++) {
                                SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                                    Unpooled.wrappedBuffer(payload), regionACh, regionASt, regionACh.length, null, null
                                );
                            }
                        } finally {
                            encoder.endTrackerTickBatch();
                        }
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, "region-A-wave-race");

            final Thread regionBThread = new Thread(() -> {
                try {
                    startGate.await();
                    final byte[] payload = new byte[] {0x2B, 0x0B, 0x04, 0x05, 0x06};
                    for (int t = 0; t < ticks && failure.get() == null; t++) {
                        encoder.beginTrackerTickBatch();
                        try {
                            for (int p = 0; p < packetsPerTick; p++) {
                                SharedBroadcastPacketEncoder.dispatchPayloadToChannels(
                                    Unpooled.wrappedBuffer(payload), regionBCh, regionBSt, regionBCh.length, null, null
                                );
                            }
                        } finally {
                            encoder.endTrackerTickBatch();
                        }
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, "region-B-wave-race");

            regionAThread.start();
            regionBThread.start();
            startGate.countDown();
            regionAThread.join(15_000L);
            regionBThread.join(15_000L);

            assertNull(failure.get(), () -> "Concurrent region batches threw: " + failure.get());
            assertTrue(
                allReceived.await(10, TimeUnit.SECONDS),
                "All viewers must receive every wave packet without EventLoopBroadcastWave AIOOBE"
            );
            for (int i = 0; i < totalViewers; i++) {
                assertEquals(expectedCounts[i], receivedCounts[i].get(), "Viewer " + i + " delivery count mismatch");
            }
        } finally {
            for (final Channel ch : clientChannels) {
                ch.close().syncUninterruptibly();
            }
            if (serverBind != null) {
                serverBind.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverWorkers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverBoss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static final class StubPlayerConnection implements ServerPlayerConnection {
        @Override
        public net.minecraft.server.level.ServerPlayer getPlayer() {
            return null;
        }

        @Override
        public void send(final Packet<?> packet) {
        }
    }
}
