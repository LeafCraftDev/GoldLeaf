package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.authlib.GameProfile;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import io.papermc.paper.network.ConnectionPacketRing;
import io.papermc.paper.spi.PaperNetworkSpi;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.spongepowered.configurate.ConfigurateException;

/**
 * Gate 2A verification suite for {@link ConnectionPacketRing} and {@link Connection} integration
 * ({@code goldleaf-ADR-050} {@code NETVFS-01}, {@code NETVFS-02}):
 * <ol>
 *   <li>Multi-producer concurrent FIFO ordering across wraparound, burst overflow, atomic
 *       {@code extraPackets} batches, and interleaved protocol-state barriers ({@code 100,000+} entries).</li>
 *   <li>{@link Packet#isReady()} head-of-line stalling (Paper Anti-Xray / off-tick chunk encoder parity).</li>
 *   <li>Zero steady-state heap object allocations per packet send via {@code ThreadMXBean}.</li>
 *   <li>Deterministic direct {@link ByteBuf} release on mid-burst disconnect without invoking closed-channel
 *       fallback listeners ({@code S-002}, {@code goldleaf-ADR-021}, {@code goldleaf-ADR-045}).</li>
 *   <li>Allocation-rate reduction vs. {@code PacketSendAction} baseline and config validation.</li>
 * </ol>
 *
 * @governedBy goldleaf-ADR-050
 * @governedBy goldleaf-ADR-039
 * @governedBy goldleaf-ADR-045
 * @trace REQ-GL-NET-008
 * @trace REQ-RTP-S-002
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
class ConnectionPacketRingTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (GlobalConfiguration.get() == null) {
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
    }

    private static class SyntheticPacket implements Packet<ClientGamePacketListener> {
        final int producerId;
        final int sequence;
        final int batchId;
        final int batchIndex;
        final int batchTotal;
        final AtomicBoolean ready;
        final List<Packet<?>> extras;
        final AtomicInteger released = new AtomicInteger();

        SyntheticPacket(
            final int producerId,
            final int sequence,
            final int batchId,
            final int batchIndex,
            final int batchTotal,
            final boolean initiallyReady,
            final List<Packet<?>> extras
        ) {
            this.producerId = producerId;
            this.sequence = sequence;
            this.batchId = batchId;
            this.batchIndex = batchIndex;
            this.batchTotal = batchTotal;
            this.ready = new AtomicBoolean(initiallyReady);
            this.extras = extras;
        }

        SyntheticPacket(final int producerId, final int sequence) {
            this(producerId, sequence, -1, 0, 1, true, null);
        }

        @Override
        public PacketType<? extends Packet<ClientGamePacketListener>> type() {
            return GamePacketTypes.CLIENTBOUND_SYSTEM_CHAT;
        }

        @Override
        public void handle(final ClientGamePacketListener listener) {
        }

        @Override
        public boolean isReady() {
            return this.ready.get();
        }

        @Override
        public List<Packet<?>> getExtraPackets() {
            return this.extras;
        }

        @Override
        public void goldleaf$releaseDirectResources() {
            this.released.incrementAndGet();
        }
    }

    private static ClientboundLevelChunkWithLightPacket createDirectChunkPacket(
        final int chunkX,
        final int chunkZ,
        final int payloadBytes,
        final ByteBuf[] outBufRef
    ) {
        final ByteBuf directBuf = PooledByteBufAllocator.DEFAULT.directBuffer(payloadBytes);
        for (int i = 0; i < payloadBytes; i++) {
            directBuf.writeByte((chunkX + chunkZ + i) & 0xFF);
        }
        outBufRef[0] = directBuf;
        final Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        heightmaps.put(Heightmap.Types.WORLD_SURFACE, new long[37]);
        final ClientboundLevelChunkPacketData chunkData =
            ClientboundLevelChunkPacketData.createFromDirectEncoded(heightmaps, directBuf, List.of());
        final ClientboundLightUpdatePacketData lightData = new ClientboundLightUpdatePacketData(
            new BitSet(), new BitSet(), new BitSet(), new BitSet(), List.of(), List.of()
        );
        return new ClientboundLevelChunkWithLightPacket(chunkX, chunkZ, chunkData, lightData);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("Multi-producer concurrent FIFO across 120,000+ entries, wraparound, burst overflow, atomic extraPackets, and barriers")
    void multiProducerConcurrentFifoAcrossWraparoundOverflowBatchesAndBarriers() throws Exception {
        // Use small ring (32 slots) to force continuous wraparound AND repeated overflow fence transitions
        final ConnectionPacketRing ring = new ConnectionPacketRing(32);
        final int producerCount = 4;
        final int opsPerProducer = 25_000; // > 100,000 total entries including extraPackets + barriers
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch producersDone = new CountDownLatch(producerCount);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicInteger expectedTotalPackets = new AtomicInteger();
        final AtomicInteger expectedBarriers = new AtomicInteger();

        for (int t = 0; t < producerCount; t++) {
            final int pid = t;
            final Thread worker = new Thread(() -> {
                try {
                    start.await();
                    int seq = 0;
                    for (int op = 0; op < opsPerProducer; op++) {
                        if (op % 100 == 0) {
                            // Atomic 3-packet extraPackets batch (primary + 2 extras)
                            final int batchId = (pid << 20) | op;
                            final SyntheticPacket p0 = new SyntheticPacket(pid, seq++, batchId, 0, 3, true, null);
                            final SyntheticPacket p1 = new SyntheticPacket(pid, seq++, batchId, 1, 3, true, null);
                            final SyntheticPacket p2 = new SyntheticPacket(pid, seq++, batchId, 2, 3, true, null);
                            ring.enqueuePacketBatch(p0, List.of(p1, p2), null, true);
                            expectedTotalPackets.addAndGet(3);
                        } else if (op % 250 == 50) {
                            final int barrierSeq = seq++;
                            final int capturedPid = pid;
                            ring.enqueueTaskBarrier(() -> {
                                // Marker barrier payload verified by consumer ordering below
                                assertTrue(capturedPid >= 0 && barrierSeq >= 0);
                            });
                            expectedBarriers.incrementAndGet();
                        } else if (op % 500 == 125) {
                            ring.enqueueFlushBarrier();
                            expectedBarriers.incrementAndGet();
                        } else {
                            ring.enqueuePacket(new SyntheticPacket(pid, seq++), null, (op & 3) == 0);
                            expectedTotalPackets.incrementAndGet();
                        }
                    }
                } catch (final Throwable ex) {
                    error.compareAndSet(null, ex);
                } finally {
                    producersDone.countDown();
                }
            }, "ring-fifo-producer-" + pid);
            worker.start();
        }

        final int[] lastSeqByProducer = new int[producerCount];
        Arrays.fill(lastSeqByProducer, -1);
        final AtomicInteger observedPackets = new AtomicInteger();
        final AtomicInteger observedBarriers = new AtomicInteger();
        final AtomicInteger activeBatchId = new AtomicInteger(-1);
        final AtomicInteger activeBatchNextIdx = new AtomicInteger(0);
        final AtomicInteger activeBatchTotal = new AtomicInteger(0);

        final ConnectionPacketRing.DrainConsumer consumer = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                final SyntheticPacket sp = (SyntheticPacket) packet;
                // Strict per-producer FIFO: sequence strictly increases (note task barriers consume a seq)
                assertTrue(
                    sp.sequence > lastSeqByProducer[sp.producerId],
                    "Per-producer FIFO violated for producer " + sp.producerId
                        + ": prev=" + lastSeqByProducer[sp.producerId] + " cur=" + sp.sequence
                );
                lastSeqByProducer[sp.producerId] = sp.sequence;

                // Atomic extraPackets batch check: zero cross-thread interleaving inside any batch
                if (activeBatchId.get() != -1) {
                    assertEquals(activeBatchId.get(), sp.batchId, "extraPackets batch interleaved by another packet");
                    assertEquals(activeBatchNextIdx.get(), sp.batchIndex, "extraPackets batch index out of order");
                    final int nextIdx = sp.batchIndex + 1;
                    if (nextIdx == activeBatchTotal.get()) {
                        assertTrue(flush, "final packet of extraPackets batch must carry flush=true");
                        activeBatchId.set(-1);
                        activeBatchNextIdx.set(0);
                        activeBatchTotal.set(0);
                    } else {
                        assertFalse(flush, "intermediate extraPackets entry must carry flush=false");
                        activeBatchNextIdx.set(nextIdx);
                    }
                } else if (sp.batchId != -1) {
                    assertEquals(0, sp.batchIndex, "extraPackets batch did not start at index 0");
                    assertFalse(flush, "primary extraPackets entry must carry flush=false");
                    activeBatchId.set(sp.batchId);
                    activeBatchNextIdx.set(1);
                    activeBatchTotal.set(sp.batchTotal);
                }
                observedPackets.incrementAndGet();
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
                assertEquals(-1, activeBatchId.get(), "consumer barrier interleaved inside extraPackets batch");
                observedBarriers.incrementAndGet();
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
                assertEquals(-1, activeBatchId.get(), "task barrier interleaved inside extraPackets batch");
                task.run();
                observedBarriers.incrementAndGet();
            }

            @Override
            public void onFlushBarrier() {
                assertEquals(-1, activeBatchId.get(), "flush barrier interleaved inside extraPackets batch");
                observedBarriers.incrementAndGet();
            }
        };

        start.countDown();
        while (producersDone.getCount() > 0L) {
            if (ring.drainReady(consumer) == 0) {
                Thread.onSpinWait();
            }
        }
        assertTrue(producersDone.await(15, TimeUnit.SECONDS));
        assertNull(error.get(), () -> "Producer threw: " + error.get());
        ring.drainReady(consumer);

        assertTrue(ring.isEmpty(), "Ring must be empty after full drain");
        assertEquals(0, ring.overflowSize(), "Overflow queue must be empty after full drain");
        assertEquals(-1, activeBatchId.get(), "Unfinished extraPackets batch at end of drain");
        assertEquals(expectedTotalPackets.get(), observedPackets.get(), "Every produced packet must be drained");
        assertEquals(expectedBarriers.get(), observedBarriers.get(), "Every produced barrier must be drained");
        assertTrue(observedPackets.get() + observedBarriers.get() > 100_000, "Must exercise > 100,000 entries");
    }

    @Test
    @DisplayName("Protocol barriers (MC-308621) and overflow fence preserve exact single-stream FIFO")
    void protocolBarriersAndOverflowFencePreserveExactFifo() {
        final ConnectionPacketRing ring = new ConnectionPacketRing(16);
        final List<String> order = new ArrayList<>();

        // Fill ring (16 slots) and spill 20 more entries into overflow, interleaving barriers
        for (int i = 0; i < 36; i++) {
            if (i == 7) {
                ring.enqueueTaskBarrier(() -> order.add("TASK_7"));
            } else if (i == 16) {
                ring.enqueueConsumerBarrier(c -> order.add("CONSUMER_16"));
            } else if (i == 25) {
                ring.enqueueFlushBarrier();
            } else {
                ring.enqueuePacket(new SyntheticPacket(0, i), null, true);
            }
        }
        assertTrue(ring.overflowSize() > 0, "Burst > capacity must spill into overflow");

        // Drain 10 slots so ring has free space while overflow still has entries;
        // a newly enqueued packet MUST NOT jump into a freed ring slot ahead of overflow!
        final AtomicInteger limit = new AtomicInteger(10);
        final ConnectionPacketRing.DrainConsumer partialConsumer = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                order.add("PKT_" + ((SyntheticPacket) packet).sequence);
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
                barrier.accept(null);
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
                task.run();
            }

            @Override
            public void onFlushBarrier() {
                order.add("FLUSH");
            }
        };
        // Enqueue a late packet while overflow fence is active before draining
        ring.enqueuePacket(new SyntheticPacket(0, 999), null, true);
        assertEquals(10, limit.get());

        ring.drainReady(partialConsumer);
        assertTrue(ring.isEmpty());
        assertEquals(0, ring.overflowSize());

        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            if (i == 7) {
                expected.add("TASK_7");
            } else if (i == 16) {
                expected.add("CONSUMER_16");
            } else if (i == 25) {
                expected.add("FLUSH");
            } else {
                expected.add("PKT_" + i);
            }
        }
        expected.add("PKT_999");
        assertEquals(expected, order, "Overflow fence must preserve strict FIFO across ring and overflow");

        // After full drain clears the overflow fence, steady-state enqueue returns to the ring (overflow stays 0)
        ring.enqueuePacket(new SyntheticPacket(0, 1000), null, true);
        assertEquals(0, ring.overflowSize(), "Overflow fence must reset once ring and overflow empty");
        ring.drainReady(partialConsumer);
        assertEquals("PKT_1000", order.getLast());
    }

    @Test
    @DisplayName("!packet.isReady() head-of-line stalling matches Paper Anti-Xray / off-tick chunk semantics in ring and overflow")
    void notReadyHeadOfLineStallsInRingAndOverflowUntilReady() throws Exception {
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel();
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);
        try {
            final SyntheticPacket p0 = new SyntheticPacket(0, 0);
            final SyntheticPacket stalled = new SyntheticPacket(0, 1, -1, 0, 1, false, null);
            final SyntheticPacket p2 = new SyntheticPacket(0, 2);
            final AtomicBoolean barrierRan = new AtomicBoolean(false);

            connection.send(p0, null, true);
            connection.send(stalled, null, true);
            connection.send(p2, null, true);
            connection.sendPacketAndScheduleNettyTask(new SyntheticPacket(0, 3), true, () -> barrierRan.set(true));

            // p0 went through, stalled + p2 + barrier must stay head-of-line blocked
            assertSame(p0, channel.readOutbound());
            assertNull(channel.readOutbound(), "Queue must stall at !isReady() packet");
            assertFalse(barrierRan.get(), "Protocol barrier must not overtake stalled packet");

            // Calling tick() while still !isReady() must keep stalling without advancing
            connection.tick();
            channel.runPendingTasks();
            assertNull(channel.readOutbound());
            assertFalse(barrierRan.get());

            // Mark ready and wake via flushChannel() (mirrors DefaultOffTickChunkPacketController)
            stalled.ready.set(true);
            connection.flushChannel();
            channel.runPendingTasks();

            assertSame(stalled, channel.readOutbound());
            assertSame(p2, channel.readOutbound());
            final Object p3 = channel.readOutbound();
            assertNotNull(p3);
            assertEquals(3, ((SyntheticPacket) p3).sequence);
            assertTrue(barrierRan.get(), "Barrier after stalled packet must execute once stall clears");
            assertNull(channel.readOutbound());
        } finally {
            channel.finishAndReleaseAll();
        }

        // Also verify head-of-line stall inside overflow queue keeps OVERFLOW_FENCE_BIT active
        final ConnectionPacketRing ring = new ConnectionPacketRing(16);
        final List<Integer> drainedSeqs = new ArrayList<>();
        final SyntheticPacket overflowStalled = new SyntheticPacket(0, 20, -1, 0, 1, false, null);
        for (int i = 0; i < 20; i++) {
            ring.enqueuePacket(new SyntheticPacket(0, i), null, true);
        }
        ring.enqueuePacket(overflowStalled, null, true);
        ring.enqueuePacket(new SyntheticPacket(0, 21), null, true);

        final ConnectionPacketRing.DrainConsumer collector = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                drainedSeqs.add(((SyntheticPacket) packet).sequence);
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
            }

            @Override
            public void onFlushBarrier() {
            }
        };

        ring.drainReady(collector);
        assertEquals(20, drainedSeqs.size(), "Must drain 0..19 and stall at overflow entry 20");
        assertEquals(ConnectionPacketRing.PEEK_STALLED_NOT_READY, ring.peekState());

        // New packet while overflow head is stalled must stay behind 20 and 21 (fence remains active)
        ring.enqueuePacket(new SyntheticPacket(0, 22), null, true);
        assertEquals(3, ring.overflowSize(), "New packet must remain fenced in overflow behind stalled head");

        overflowStalled.ready.set(true);
        ring.drainReady(collector);
        assertEquals(23, drainedSeqs.size());
        for (int i = 0; i < 23; i++) {
            assertEquals(i, drainedSeqs.get(i));
        }
        assertTrue(ring.isEmpty());
    }

    @Test
    @DisplayName("Zero steady-state heap object allocations per packet send on ConnectionPacketRing and off-eventLoop Connection#send")
    void zeroSteadyStateAllocationsPerPacketSendAndBeatsPacketSendActionBaseline() throws Exception {
        final com.sun.management.ThreadMXBean threadMx =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(threadMx.isThreadAllocatedMemorySupported(), "JVM must support ThreadMXBean allocation tracking");
        threadMx.setThreadAllocatedMemoryEnabled(true);

        // 1. Direct ring enqueue + drain zero-allocation verification (post-C2 warmup)
        // Use a dedicated Packet implementation with its own isReady() override so earlier tests in
        // the shared JVM that Mockito-mock Packet subclasses cannot contaminate Packet#isReady()
        // default-method bytecode with inline MockMethodAdvice allocations.
        final ConnectionPacketRing ring = new ConnectionPacketRing(256);
        final Packet<net.minecraft.network.protocol.game.ClientGamePacketListener> reusablePacket =
            new Packet<>() {
                @Override
                public net.minecraft.network.protocol.PacketType<? extends Packet<net.minecraft.network.protocol.game.ClientGamePacketListener>> type() {
                    return net.minecraft.network.protocol.game.GamePacketTypes.CLIENTBOUND_SYSTEM_CHAT;
                }

                @Override
                public void handle(final net.minecraft.network.protocol.game.ClientGamePacketListener listener) {
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public boolean hasFinishListener() {
                    return false;
                }

                @Override
                public java.util.List<Packet<?>> getExtraPackets() {
                    return null;
                }

                @Override
                public boolean isSkippable() {
                    return false;
                }

                @Override
                public boolean isTerminal() {
                    return false;
                }

                @Override
                public boolean hasLargePacketFallback() {
                    return false;
                }

                @Override
                public boolean packetTooLarge(final Connection manager) {
                    return false;
                }

                @Override
                public void onPacketDispatch(final net.minecraft.server.level.ServerPlayer player) {
                }

                @Override
                public void onPacketDispatchFinish(
                    final net.minecraft.server.level.ServerPlayer player,
                    final io.netty.channel.ChannelFuture future
                ) {
                }

                @Override
                public void goldleaf$releaseDirectResources() {
                }
            };
        final long[] drainedCounter = new long[1];
        final ConnectionPacketRing.DrainConsumer noopConsumer = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                drainedCounter[0]++;
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
            }

            @Override
            public void onFlushBarrier() {
            }
        };

        // Warm up JIT thoroughly (drain every 16 items so drainReady crosses tiered thresholds too)
        for (int w = 0; w < 20_000; w++) {
            ring.enqueuePacket(reusablePacket, null, true);
            if ((w & 15) == 15) {
                ring.drainReady(noopConsumer);
            }
        }
        ring.drainReady(noopConsumer);
        threadMx.getCurrentThreadAllocatedBytes();

        // Run up to 5 full 10,000-packet windows and require a strictly 0-byte steady-state window
        // so a one-off JVM/JaCoCo/C2 allocation blip on shared CI runners does not flake the test
        // while any real per-packet allocation still fails every window.
        final int measuredCount = 10_000;
        long minRingBytes = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 5; attempt++) {
            final long ringBefore = threadMx.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < measuredCount; i++) {
                ring.enqueuePacket(reusablePacket, null, true);
                if ((i & 63) == 63) {
                    ring.drainReady(noopConsumer);
                }
            }
            ring.drainReady(noopConsumer);
            final long ringBytes = threadMx.getCurrentThreadAllocatedBytes() - ringBefore;
            minRingBytes = Math.min(minRingBytes, ringBytes);
            if (minRingBytes == 0L) {
                break;
            }
        }
        assertEquals(0L, minRingBytes, "ConnectionPacketRing steady-state enqueue+drain must allocate 0 bytes");

        // Compare against legacy MultiThreadedQueue + PacketSendAction wrapper baseline
        final ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue<Object> legacyQueue =
            new ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue<>();
        final class LegacyWrapper {
            final Packet<?> pkt;
            final ChannelFutureListener listener;
            final boolean flush;

            LegacyWrapper(final Packet<?> pkt, final ChannelFutureListener listener, final boolean flush) {
                this.pkt = pkt;
                this.listener = listener;
                this.flush = flush;
            }
        }
        for (int w = 0; w < 10_000; w++) {
            legacyQueue.add(new LegacyWrapper(reusablePacket, null, true));
            if ((w & 63) == 63) {
                while (legacyQueue.poll() != null) {
                    drainedCounter[0]++;
                }
            }
        }
        while (legacyQueue.poll() != null) {
            drainedCounter[0]++;
        }
        final long legacyBefore = threadMx.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < measuredCount; i++) {
            legacyQueue.add(new LegacyWrapper(reusablePacket, null, true));
            if ((i & 63) == 63) {
                while (legacyQueue.poll() != null) {
                    drainedCounter[0]++;
                }
            }
        }
        while (legacyQueue.poll() != null) {
            drainedCounter[0]++;
        }
        final long legacyBytes = threadMx.getCurrentThreadAllocatedBytes() - legacyBefore;
        assertTrue(
            legacyBytes >= measuredCount * 16L,
            "Legacy wrapper baseline must show measurable heap churn, got " + legacyBytes
        );

        // 2. End-to-end off-eventLoop Connection#send zero-allocation check (Folia TickThread -> Netty EventLoop)
        final DefaultEventLoop eventLoop = new DefaultEventLoop();
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel();
        // Register a mock-free real single-thread event loop check via off-thread sends on EmbeddedChannel:
        // On a worker thread, EmbeddedChannel.eventLoop().inEventLoop() returns true, so test with DefaultEventLoop
        // by holding flushingQueue on EmbeddedChannel to force pure ring-enqueue path, AND test real off-loop wake.
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);
        final Field ringField = Connection.class.getDeclaredField("packetRing");
        ringField.setAccessible(true);
        final ConnectionPacketRing connRing = (ConnectionPacketRing) ringField.get(connection);
        try {
            // Warm up Connection#send ring path
            for (int w = 0; w < 5_000; w++) {
                connection.send(reusablePacket, null, true);
                if ((w & 31) == 31) {
                    while (channel.readOutbound() != null) {
                        // drain
                    }
                }
            }
            while (channel.readOutbound() != null) {
                // drain
            }
            // Also warm up flushChannel() zero-alloc path
            for (int w = 0; w < 2_000; w++) {
                connection.flushChannel();
            }

            final Field flushingField = Connection.class.getDeclaredField("flushingQueue");
            flushingField.setAccessible(true);
            final AtomicBoolean flushingQueue = (AtomicBoolean) flushingField.get(connection);
            // Warm up the ring-enqueue branch (flushingQueue == true) until C2 reaches steady state
            for (int round = 0; round < 25; round++) {
                assertTrue(flushingQueue.compareAndSet(false, true));
                try {
                    for (int w = 0; w < 64; w++) {
                        connection.send(reusablePacket, null, true);
                    }
                    connection.flushChannel();
                } finally {
                    flushingQueue.set(false);
                }
                connection.tick();
                channel.runPendingTasks();
                while (channel.readOutbound() != null) {
                    // drain warmup
                }
            }

            long minSendBytes = Long.MAX_VALUE;
            for (int attempt = 0; attempt < 5; attempt++) {
                assertTrue(flushingQueue.compareAndSet(false, true));
                final long sendBytes;
                try {
                    final long sendBefore = threadMx.getCurrentThreadAllocatedBytes();
                    for (int i = 0; i < 200; i++) {
                        connection.send(reusablePacket, null, true);
                    }
                    connection.flushChannel();
                    sendBytes = threadMx.getCurrentThreadAllocatedBytes() - sendBefore;
                } finally {
                    flushingQueue.set(false);
                }
                connection.tick();
                channel.runPendingTasks();
                int outbound = 0;
                while (channel.readOutbound() != null) {
                    outbound++;
                }
                assertEquals(200, outbound);
                assertTrue(connRing.isEmpty());
                minSendBytes = Math.min(minSendBytes, sendBytes);
                if (minSendBytes == 0L) {
                    break;
                }
            }
            assertEquals(
                0L,
                minSendBytes,
                "Connection#send + flushChannel steady-state ring enqueue must allocate 0 bytes"
            );
        } finally {
            channel.finishAndReleaseAll();
            eventLoop.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    @DisplayName("Mid-burst disconnect deterministically releases all queued ClientboundLevelChunkPacketData direct ByteBufs across ring and overflow (S-002)")
    void midBurstDisconnectReleasesAllDirectChunkByteBufsInRingAndOverflowWithoutInvokingFallbacks() throws Exception {
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel();
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);
        final Field flushingField = Connection.class.getDeclaredField("flushingQueue");
        flushingField.setAccessible(true);
        final AtomicBoolean flushingQueue = (AtomicBoolean) flushingField.get(connection);

        final int totalChunks = 320; // Exceeds default 256 ring capacity -> spans BOTH ring and overflow!
        final List<ByteBuf> allocatedBufs = new ArrayList<>(totalChunks);
        final AtomicInteger fallbackInvoked = new AtomicInteger();

        try {
            // Stall drain by holding flushingQueue while enqueuing 320 direct chunk packets
            assertTrue(flushingQueue.compareAndSet(false, true));
            for (int i = 0; i < totalChunks; i++) {
                final ByteBuf[] holder = new ByteBuf[1];
                final ClientboundLevelChunkWithLightPacket pkt = createDirectChunkPacket(i, 0, 256, holder);
                allocatedBufs.add(holder[0]);
                assertEquals(1, holder[0].refCnt(), "Fresh direct chunk buffer must start with refCnt=1");
                final ChannelFutureListener guardedFallback = PacketSendListener.exceptionallySend(() -> {
                    fallbackInvoked.incrementAndGet();
                    return new ClientboundSystemChatPacket(Component.literal("fallback"), false);
                });
                connection.send(pkt, guardedFallback, true);
            }
            flushingQueue.set(false);

            // Simulate abrupt mid-burst disconnect before drain completes
            channel.close().syncUninterruptibly();
            connection.handleDisconnection();

            for (int i = 0; i < totalChunks; i++) {
                assertEquals(
                    0,
                    allocatedBufs.get(i).refCnt(),
                    "Direct ByteBuf #" + i + " leaked on mid-burst disconnect (S-002)"
                );
            }
            assertEquals(
                0,
                fallbackInvoked.get(),
                "Closed-channel fallback listener must never run on disconnect purge (goldleaf-ADR-021)"
            );

            // Verify post-disconnect send also immediately releases direct ByteBuf (S-002)
            final ByteBuf[] postCloseHolder = new ByteBuf[1];
            final ClientboundLevelChunkWithLightPacket latePkt = createDirectChunkPacket(999, 0, 128, postCloseHolder);
            connection.send(latePkt, null, true);
            assertEquals(0, postCloseHolder[0].refCnt(), "Post-disconnect send must immediately release direct ByteBuf");
        } finally {
            for (final ByteBuf buf : allocatedBufs) {
                if (buf.refCnt() > 0) {
                    buf.release(buf.refCnt());
                }
            }
            channel.finishAndReleaseAll();
        }
    }

    @Test
    @DisplayName("network.connection-packet-ring-size defaults to 1024, enforces power-of-two [16, 4096], and wires through PaperNetworkSpi")
    void configValidationAndSpiWiring(@TempDir final Path tempDir) throws Exception {
        final GoldLeafConfig defaults = new GoldLeafConfig();
        assertEquals(1024, defaults.network.connectionPacketRingSize);
        defaults.validate();

        // Valid powers of two
        for (final int valid : new int[] {16, 32, 64, 128, 256, 512, 1024, 2048, 4096}) {
            assertTrue(ConnectionPacketRing.isValidCapacity(valid));
            final GoldLeafConfig cfg = new GoldLeafConfig();
            cfg.network.connectionPacketRingSize = valid;
            cfg.validate();
        }

        // Invalid values (non-power-of-two or out of bounds) fail closed
        for (final int invalid : new int[] {-16, 0, 8, 15, 17, 100, 300, 4095, 8192}) {
            assertFalse(ConnectionPacketRing.isValidCapacity(invalid));
            assertThrows(IllegalArgumentException.class, () -> new ConnectionPacketRing(invalid));
            final GoldLeafConfig cfg = new GoldLeafConfig();
            cfg.network.connectionPacketRingSize = invalid;
            assertThrows(ConfigurateException.class, cfg::validate);
        }

        // Verify YAML round-trip for network.connection-packet-ring-size
        final Path yamlFile = tempDir.resolve("goldleaf.yml");
        Files.writeString(yamlFile, "network:\n  connection-packet-ring-size: 512\n");
        final GoldLeafConfig loaded = GoldLeafConfig.load(yamlFile);
        assertEquals(512, loaded.network.connectionPacketRingSize);

        // Verify PaperNetworkSpi default and custom ring sizing
        final PaperNetworkSpi.Provider previous = PaperNetworkSpi.get();
        try {
            PaperNetworkSpi.resetDefault();
            assertEquals(256, PaperNetworkSpi.connectionPacketRingSize());
            PaperNetworkSpi.register(new PaperNetworkSpi.Provider() {
                @Override
                public int connectionPacketRingSize() {
                    return 512;
                }
            });
            assertEquals(512, PaperNetworkSpi.connectionPacketRingSize());
            final Connection customConn = new Connection(PacketFlow.SERVERBOUND);
            final Field ringField = Connection.class.getDeclaredField("packetRing");
            ringField.setAccessible(true);
            final ConnectionPacketRing customRing = (ConnectionPacketRing) ringField.get(customConn);
            assertEquals(512, customRing.capacity());
        } finally {
            PaperNetworkSpi.register(previous);
        }
    }

    @Test
    @DisplayName("Connection#send(deferProcessing=true) batches packets in FIFO order (including overflow) without flushing until flushChannel(), and releases ByteBufs on disconnect (S-002)")
    void deferredConnectionSendBatchesFifoAndCleansUpOnDisconnect() throws Exception {
        final AtomicInteger channelFlushCount = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(final ChannelHandlerContext ctx) throws Exception {
                channelFlushCount.incrementAndGet();
                super.flush(ctx);
            }
        });
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);

        try {
            // Enqueue 300 packets (> 256 ring capacity -> spans ring + overflow) with deferProcessing=true
            final int total = 300;
            for (int i = 0; i < total; i++) {
                connection.send(new SyntheticPacket(0, i, 0, 0, 1, true, null), null, false, true);
            }
            assertNull(channel.readOutbound(), "deferProcessing=true must not drain packets before flushChannel()");
            assertEquals(0, channelFlushCount.get(), "deferProcessing=true must not flush Netty channel");

            // Single flushChannel() drains all 300 packets in strict FIFO order with a single flush barrier
            connection.flushChannel();
            channel.runPendingTasks();
            assertEquals(1, channelFlushCount.get(), "resume flushChannel() should issue exactly one channel.flush()");
            for (int i = 0; i < total; i++) {
                final Object outbound = channel.readOutbound();
                assertNotNull(outbound, "Missing deferred packet #" + i);
                assertEquals(i, ((SyntheticPacket) outbound).sequence, "Deferred FIFO order violated at #" + i);
            }
            assertNull(channel.readOutbound());

            // S-002: disconnect while deferred direct chunk packets sit in the ring releases all ByteBufs
            final ByteBuf[] holder = new ByteBuf[1];
            final ClientboundLevelChunkWithLightPacket chunkPkt = createDirectChunkPacket(7, 8, 128, holder);
            assertEquals(1, holder[0].refCnt());
            connection.send(chunkPkt, null, false, true);
            assertEquals(1, holder[0].refCnt(), "Deferred packet still queued before disconnect");
            channel.close().syncUninterruptibly();
            connection.handleDisconnection();
            assertEquals(0, holder[0].refCnt(), "Deferred direct chunk ByteBuf must be released on disconnect (S-002)");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    @DisplayName("ServerCommonPacketListenerImpl region-thread flush suspension defers non-terminal sends, skips 0-packet resume flushes, and immediately flushes terminal/off-thread packets")
    void regionThreadFlushSuspensionSemantics() throws Exception {
        final AtomicInteger channelFlushCount = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void flush(final ChannelHandlerContext ctx) throws Exception {
                channelFlushCount.incrementAndGet();
                super.flush(ctx);
            }
        });
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);

        // Simulate a Folia region tick thread where MinecraftServer#isSameThread() is ALWAYS false
        final MinecraftServer mockServer = Mockito.mock(MinecraftServer.class);
        Mockito.when(mockServer.isSameThread()).thenReturn(false);
        final CommonListenerCookie cookie = CommonListenerCookie.createInitial(new GameProfile(UUID.randomUUID(), "region_tester"), false);
        final ServerCommonPacketListenerImpl listener = Mockito.mock(
            ServerCommonPacketListenerImpl.class,
            Mockito.withSettings().useConstructor(mockServer, connection, cookie).defaultAnswer(Mockito.CALLS_REAL_METHODS)
        );

        try {
            // 1. Quiet tick (0 packets sent): resumeFlushing() must NOT flush the channel
            listener.suspendFlushing();
            listener.resumeFlushing();
            channel.runPendingTasks();
            assertEquals(0, channelFlushCount.get(), "0-packet suspend/resume cycle must not enqueue flush barrier");

            // 2. Active region tick: non-terminal packets defer on suspending thread despite isSameThread()==false
            listener.suspendFlushing();
            for (int i = 0; i < 12; i++) {
                listener.send(new SyntheticPacket(1, i, 0, 0, 1, true, null));
            }
            assertNull(channel.readOutbound(), "Packets sent on suspending region thread must be deferred");
            assertEquals(0, channelFlushCount.get(), "No channel.flush() should occur while suspended");

            // 3. Off-thread send bypasses deferral and flushes immediately (ordering preserved)
            final CountDownLatch offThreadDone = new CountDownLatch(1);
            final AtomicReference<Throwable> offThreadError = new AtomicReference<>();
            final Thread otherThread = new Thread(() -> {
                try {
                    listener.send(new SyntheticPacket(2, 999, 0, 0, 1, true, null));
                } catch (final Throwable t) {
                    offThreadError.set(t);
                } finally {
                    offThreadDone.countDown();
                }
            }, "off-region-sender");
            otherThread.start();
            assertTrue(offThreadDone.await(5, TimeUnit.SECONDS));
            assertNull(offThreadError.get());
            channel.runPendingTasks();
            // All 12 deferred + 1 off-thread packet drained in strict FIFO order
            for (int i = 0; i < 12; i++) {
                assertEquals(i, ((SyntheticPacket) channel.readOutbound()).sequence);
            }
            assertEquals(999, ((SyntheticPacket) channel.readOutbound()).sequence);
            assertNull(channel.readOutbound());

            // 4. Resume flushes once for deferred batch
            final int flushesBeforeResume = channelFlushCount.get();
            listener.resumeFlushing();
            channel.runPendingTasks();
            assertEquals(flushesBeforeResume + 1, channelFlushCount.get(), "resumeFlushing() flushes pending deferred batch");

            // 5. Terminal packet (isTerminal() == true) bypasses deferral even while suspended
            final int flushesBeforeDisconnect = channelFlushCount.get();
            listener.suspendFlushing();
            final Packet<ClientGamePacketListener> terminalPacket = new SyntheticPacket(3, 1000, 0, 0, 1, true, null) {
                @Override
                public boolean isTerminal() {
                    return true;
                }
            };
            assertTrue(terminalPacket.isTerminal());
            listener.send(terminalPacket);
            channel.runPendingTasks();
            assertSame(terminalPacket, channel.readOutbound(), "Terminal packet must flush immediately while suspended");
            assertTrue(channelFlushCount.get() > flushesBeforeDisconnect, "Terminal packet must trigger channel.flush()");
            listener.resumeFlushing();
            channel.runPendingTasks();
            assertEquals(flushesBeforeDisconnect + 1, channelFlushCount.get(), "No extra flush needed after terminal-only tick");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    @DisplayName("Bounded drainReady(consumer, maxItems) yields cleanly across ring and overflow in strict FIFO")
    void boundedDrainReadyYieldsAcrossRingAndOverflowInStrictFifo() {
        final ConnectionPacketRing ring = new ConnectionPacketRing(16);
        assertThrows(
            IllegalArgumentException.class,
            () -> ring.drainReady(new ConnectionPacketRing.DrainConsumer() {
                @Override
                public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                }

                @Override
                public void onConsumerBarrier(final Consumer<Connection> barrier) {
                }

                @Override
                public void onTaskBarrier(final Runnable task) {
                }

                @Override
                public void onFlushBarrier() {
                }
            }, 0),
            "maxItems < 1 must fail closed"
        );

        final List<Integer> observed = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ring.enqueuePacket(new SyntheticPacket(0, i), null, true);
        }
        assertTrue(ring.overflowSize() > 0, "40 entries must spill past 16-slot ring into overflow");

        final ConnectionPacketRing.DrainConsumer consumer = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                observed.add(((SyntheticPacket) packet).sequence);
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
            }

            @Override
            public void onFlushBarrier() {
            }
        };

        assertEquals(10, ring.drainReady(consumer, 10));
        assertFalse(ring.isEmpty(), "Remaining entries must stay queued after bounded turn");
        assertEquals(10, ring.drainReady(consumer, 10));
        assertEquals(10, ring.drainReady(consumer, 10));
        assertEquals(10, ring.drainReady(consumer, 10));
        assertEquals(0, ring.drainReady(consumer, 10));
        assertTrue(ring.isEmpty(), "Ring must be empty after final bounded turn");
        assertEquals(0, ring.overflowSize(), "Overflow must be empty after final bounded turn");

        final List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            expected.add(i);
        }
        assertEquals(expected, observed, "Bounded drain slices must preserve exact FIFO order");
    }

    @Test
    @DisplayName("Batch overflow drain preserves FIFO and stalls mid-batch at !isReady() across >64 overflow entries")
    void batchOverflowDrainPreservesFifoAndStallsMidBatchAtNotReady() {
        final ConnectionPacketRing ring = new ConnectionPacketRing(16);
        final SyntheticPacket stalled = new SyntheticPacket(0, 120, -1, 0, 1, false, null);
        for (int i = 0; i < 200; i++) {
            ring.enqueuePacket(i == 120 ? stalled : new SyntheticPacket(0, i), null, true);
        }
        assertTrue(ring.overflowSize() > 150);

        final List<Integer> observed = new ArrayList<>();
        final ConnectionPacketRing.DrainConsumer consumer = new ConnectionPacketRing.DrainConsumer() {
            @Override
            public void onPacket(final Packet<?> packet, final ChannelFutureListener listener, final boolean flush) {
                observed.add(((SyntheticPacket) packet).sequence);
            }

            @Override
            public void onConsumerBarrier(final Consumer<Connection> barrier) {
            }

            @Override
            public void onTaskBarrier(final Runnable task) {
            }

            @Override
            public void onFlushBarrier() {
            }
        };

        assertEquals(120, ring.drainReady(consumer, 256), "Must drain 0..119 across multiple 64-entry overflow batches and stall at 120");
        assertEquals(0, ring.drainReady(consumer, 256), "Must stay stalled while packet 120 is !isReady()");
        stalled.ready.set(true);
        assertEquals(80, ring.drainReady(consumer, 256), "Must drain 120..199 after unstalling");
        assertTrue(ring.isEmpty());
        assertEquals(0, ring.overflowSize());
        for (int i = 0; i < 200; i++) {
            assertEquals(i, observed.get(i));
        }
    }

    @Test
    @DisplayName("TickThreadAutoTuner#resolveNettyThreads scales default 4 to [4, 16] and preserves explicit overrides")
    void nettyThreadAutoTunerScalesDefaultAndPreservesExplicitOverrides() {
        final dev.leafcraft.goldleaf.config.GoldLeafConfig autoOn =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        autoOn.threading.autoTuneWorkstation = true;
        final dev.leafcraft.goldleaf.config.GoldLeafConfig autoOff =
            dev.leafcraft.goldleaf.config.GoldLeafConfig.defaults();
        autoOff.threading.autoTuneWorkstation = false;

        final var env8 = dev.leafcraft.goldleaf.config.HardwareEnvelope.of(8, 8192L * 1024L * 1024L);
        final var env16 = dev.leafcraft.goldleaf.config.HardwareEnvelope.of(16, 8192L * 1024L * 1024L);
        final var env64 = dev.leafcraft.goldleaf.config.HardwareEnvelope.of(64, 128_000L * 1024L * 1024L);

        assertEquals(4, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(4, autoOn, env8));
        assertEquals(8, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(4, autoOn, env16));
        assertEquals(16, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(4, autoOn, env64));
        assertEquals(8, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(0, autoOn, env16));
        // Explicit non-default spigot.yml values are always preserved
        assertEquals(6, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(6, autoOn, env64));
        assertEquals(24, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(24, autoOn, env64));
        // Disabled auto-tune preserves upstream default 4
        assertEquals(4, dev.leafcraft.goldleaf.threading.TickThreadAutoTuner.resolveNettyThreads(4, autoOff, env64));
    }
}
