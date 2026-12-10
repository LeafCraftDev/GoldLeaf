package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.threadedregions.spi.TickThreadScratchPool;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@code goldleaf-ADR-039} Pillar 1 invariants:
 * zero-lambda {@link Connection} {@code PacketSendAction} + FIFO-safe fast-path,
 * scalarized {@link BlockGetter#forEachBlockIntersectedBetween} parity &amp; re-entrancy safety,
 * and {@link TickThreadScratchPool} {@code BlockStepScratch}, {@code CollisionContextScratch},
 * and 4x4 {@code LevelChunk} cache invalidation.
 */
@VanillaFeature
class ConnectionZeroLambdaAndAllocTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
    }

    @Test
    void packetSendActionImplementsRunnableAndWrappedConsumerHasNoAtomicBoolean() throws Exception {
        Class<?> wrappedConsumerClass = null;
        Class<?> packetSendActionClass = null;
        for (final Class<?> nested : Connection.class.getDeclaredClasses()) {
            if ("WrappedConsumer".equals(nested.getSimpleName())) {
                wrappedConsumerClass = nested;
            } else if ("PacketSendAction".equals(nested.getSimpleName())) {
                packetSendActionClass = nested;
            }
        }
        assertNotNull(wrappedConsumerClass, "WrappedConsumer must exist");
        assertNotNull(packetSendActionClass, "PacketSendAction must exist");
        assertTrue(Runnable.class.isAssignableFrom(packetSendActionClass),
            "PacketSendAction must implement Runnable directly to avoid Netty lambda allocations");
        for (final Field field : wrappedConsumerClass.getDeclaredFields()) {
            assertFalse(
                java.util.concurrent.atomic.AtomicBoolean.class.equals(field.getType()),
                "WrappedConsumer must not carry an unused AtomicBoolean field: " + field.getName()
            );
        }
    }

    @Test
    void connectionSendUncontendedFastPathAndContendedDrainPreserveStrictFifoOrder() throws Exception {
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel = new EmbeddedChannel();
        final Field channelField = Connection.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(connection, channel);
        try {
            // 1. Uncontended sequential sends on eventLoop thread (direct fast-path)
            final int directCount = 64;
            for (int i = 0; i < directCount; i++) {
                connection.send(new ClientboundSystemChatPacket(Component.literal("direct-" + i), false), null, true);
            }
            for (int i = 0; i < directCount; i++) {
                final Object out = channel.readOutbound();
                assertNotNull(out, "missing packet " + i);
                final ClientboundSystemChatPacket pkt = (ClientboundSystemChatPacket) out;
                assertEquals("direct-" + i, pkt.content().getString(), "direct FIFO mismatch at " + i);
            }
            assertNull(channel.readOutbound());

            // 2. Contended multi-threaded burst: hold flushingQueue briefly to force queue path + re-drain
            final Field flushingQueueField = Connection.class.getDeclaredField("flushingQueue");
            flushingQueueField.setAccessible(true);
            final java.util.concurrent.atomic.AtomicBoolean flushingQueue =
                (java.util.concurrent.atomic.AtomicBoolean) flushingQueueField.get(connection);

            assertTrue(flushingQueue.compareAndSet(false, true));
            for (int i = 0; i < 32; i++) {
                connection.send(new ClientboundSystemChatPacket(Component.literal("queued-" + i), false), null, true);
            }
            // Nothing flushed while flushingQueue is held
            assertNull(channel.readOutbound());
            flushingQueue.set(false);

            // Next send must NOT overtake queued-0..31; it must preserve FIFO order!
            connection.send(new ClientboundSystemChatPacket(Component.literal("after-queue"), false), null, true);
            channel.runPendingTasks();

            for (int i = 0; i < 32; i++) {
                final ClientboundSystemChatPacket pkt = (ClientboundSystemChatPacket) channel.readOutbound();
                assertNotNull(pkt, "missing queued packet " + i);
                assertEquals("queued-" + i, pkt.content().getString(), "queued FIFO violated at " + i);
            }
            final ClientboundSystemChatPacket tail = (ClientboundSystemChatPacket) channel.readOutbound();
            assertNotNull(tail, "missing tail packet");
            assertEquals("after-queue", tail.content().getString(), "fast-path overtook queued packets");
            assertNull(channel.readOutbound());

            // 3. Multi-threaded concurrent senders: all packets delivered with strict per-sender monotonic order
            final int threads = 4;
            final int perThread = 100;
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threads);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                final Thread worker = new Thread(() -> {
                    try {
                        start.await();
                        for (int seq = 0; seq < perThread; seq++) {
                            connection.send(new ClientboundSystemChatPacket(Component.literal(tid + ":" + seq), false), null, true);
                        }
                    } catch (final Throwable ex) {
                        failure.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }, "conn-fifo-test-" + tid);
                worker.start();
            }
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertNull(failure.get());
            connection.tick();
            channel.runPendingTasks();

            final int[] lastSeen = new int[threads];
            java.util.Arrays.fill(lastSeen, -1);
            int totalReceived = 0;
            Object obj;
            while ((obj = channel.readOutbound()) != null) {
                final String msg = ((ClientboundSystemChatPacket) obj).content().getString();
                final int sep = msg.indexOf(':');
                final int tid = Integer.parseInt(msg.substring(0, sep));
                final int seq = Integer.parseInt(msg.substring(sep + 1));
                assertEquals(lastSeen[tid] + 1, seq, "per-sender FIFO violated for thread " + tid);
                lastSeen[tid] = seq;
                totalReceived++;
            }
            assertEquals(threads * perThread, totalReceived, "every concurrent packet must be delivered");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void blockGetterForEachBlockIntersectedBetweenMatchesVanillaAcrossAllCases() throws Exception {
        final Random rng = new Random(0xC0FFEE42L);
        final List<TestCase> cases = new ArrayList<>();
        // Stationary
        cases.add(new TestCase(new Vec3(1.5, 64.2, -3.7), new Vec3(1.5, 64.2, -3.7), new AABB(1.2, 64.0, -4.0, 1.8, 65.8, -3.4)));
        // Same-block-box small move
        cases.add(new TestCase(new Vec3(1.25, 64.2, 2.25), new Vec3(1.30, 64.22, 2.28), new AABB(1.1, 64.1, 2.1, 1.6, 65.7, 2.6)));
        // Exact integer boundary negative move
        cases.add(new TestCase(new Vec3(2.0, 64.0, 2.0), new Vec3(1.7, 63.8, 1.9), new AABB(1.4, 63.8, 1.6, 2.0, 65.6, 2.2)));
        // Random multi-block diagonal moves in all octants
        for (int i = 0; i < 200; i++) {
            final double fx = (rng.nextDouble() - 0.5) * 20.0;
            final double fy = (rng.nextDouble() - 0.5) * 20.0;
            final double fz = (rng.nextDouble() - 0.5) * 20.0;
            final double dx = (rng.nextDouble() - 0.5) * 6.0;
            final double dy = (rng.nextDouble() - 0.5) * 6.0;
            final double dz = (rng.nextDouble() - 0.5) * 6.0;
            final double w = 0.2 + rng.nextDouble() * 1.5;
            final double h = 0.2 + rng.nextDouble() * 2.2;
            final Vec3 from = new Vec3(fx, fy, fz);
            final Vec3 to = new Vec3(fx + dx, fy + dy, fz + dz);
            final AABB atTarget = new AABB(to.x - w * 0.5, to.y, to.z - w * 0.5, to.x + w * 0.5, to.y + h, to.z + w * 0.5);
            cases.add(new TestCase(from, to, atTarget));
        }

        // Run inside a TickThread so TickThreadScratchPool is exercised too
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final TickThread tickThread = new TickThread(() -> {
            try {
                final TickThreadScratchPool pool = TickThreadScratchPool.current();
                assertNotNull(pool);
                for (int idx = 0; idx < cases.size(); idx++) {
                    final TestCase tc = cases.get(idx);
                    final List<String> expected = new ArrayList<>();
                    final List<String> actual = new ArrayList<>();
                    final boolean expRes = vanillaForEachBlockIntersectedBetween(tc.from, tc.to, tc.aabbAtTarget, (pos, step) -> {
                        expected.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + step);
                        return true;
                    });
                    final boolean actRes = BlockGetter.forEachBlockIntersectedBetween(tc.from, tc.to, tc.aabbAtTarget, (pos, step) -> {
                        actual.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + step);
                        return true;
                    });
                    assertEquals(expRes, actRes, "return value mismatch on case " + idx);
                    assertEquals(expected, actual, "visited sequence mismatch on case " + idx);
                }

                // Re-entrant nested call inside visitor must fall back safely with zero aliasing
                final long beforeReentry = pool.blockStepReentryFallbacks();
                final AtomicInteger innerVisited = new AtomicInteger();
                final TestCase outerCase = cases.get(10);
                final TestCase innerCase = cases.get(20);
                final List<String> outerActual = new ArrayList<>();
                BlockGetter.forEachBlockIntersectedBetween(outerCase.from, outerCase.to, outerCase.aabbAtTarget, (pos, step) -> {
                    outerActual.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + step);
                    BlockGetter.forEachBlockIntersectedBetween(innerCase.from, innerCase.to, innerCase.aabbAtTarget, (ip, is) -> {
                        innerVisited.incrementAndGet();
                        return true;
                    });
                    return true;
                });
                final List<String> outerExpected = new ArrayList<>();
                vanillaForEachBlockIntersectedBetween(outerCase.from, outerCase.to, outerCase.aabbAtTarget, (pos, step) -> {
                    outerExpected.add(pos.getX() + "," + pos.getY() + "," + pos.getZ() + "@" + step);
                    return true;
                });
                assertEquals(outerExpected, outerActual, "re-entrant visitor corrupted outer traversal");
                assertTrue(innerVisited.get() > 0);
                assertTrue(pool.blockStepReentryFallbacks() > beforeReentry, "re-entry fallback counter must increment");
            } catch (final Throwable t) {
                failure.set(t);
            }
        }, "block-step-parity-tick");
        tickThread.start();
        tickThread.join(10_000L);
        assertNull(failure.get());
    }

    @Test
    void tickThreadChunkCacheRespectsLoadedFlagWorldSwitchAndTickEndClear() throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final TickThread tickThread = new TickThread(() -> {
            try {
                final TickThreadScratchPool pool = TickThreadScratchPool.current();
                assertNotNull(pool);

                final ServerLevel worldA = mock(ServerLevel.class);
                final ServerLevel worldB = mock(ServerLevel.class);
                final LevelChunk chunk1 = mock(LevelChunk.class);
                final LevelChunk chunk2 = mock(LevelChunk.class);
                when(chunk1.isLoaded()).thenReturn(true);
                when(chunk2.isLoaded()).thenReturn(false);

                // Unloaded chunk is never cached
                pool.putCachedFullChunk(worldA, 3, -5, chunk2);
                assertNull(pool.getCachedFullChunk(worldA, 3, -5));

                // Loaded chunk hits cache
                pool.putCachedFullChunk(worldA, 3, -5, chunk1);
                assertSame(chunk1, pool.getCachedFullChunk(worldA, 3, -5));

                // Wrong world misses cache
                assertNull(pool.getCachedFullChunk(worldB, 3, -5));

                // Unloading chunk invalidates cache immediately on read
                when(chunk1.isLoaded()).thenReturn(false);
                assertNull(pool.getCachedFullChunk(worldA, 3, -5));

                // Reloading + onTickEnd() wipes cache unconditionally
                when(chunk1.isLoaded()).thenReturn(true);
                pool.putCachedFullChunk(worldA, 3, -5, chunk1);
                assertSame(chunk1, pool.getCachedFullChunk(worldA, 3, -5));
                pool.onTickEnd();
                assertNull(pool.getCachedFullChunk(worldA, 3, -5));

                // CollisionContextScratch re-entrancy & release check
                final TickThreadScratchPool.CollisionContextScratch ctx = pool.tryAcquireCollisionContextScratch(null);
                assertNotNull(ctx);
                assertNull(pool.tryAcquireCollisionContextScratch(null), "nested collision context must return null");
                pool.releaseCollisionContextScratch(ctx);
                assertSame(ctx, pool.tryAcquireCollisionContextScratch(null), "released collision context must be reused");
                pool.releaseCollisionContextScratch(ctx);
            } catch (final Throwable t) {
                failure.set(t);
            }
        }, "chunk-cache-test-tick");
        tickThread.start();
        tickThread.join(10_000L);
        assertNull(failure.get());
    }

    private record TestCase(Vec3 from, Vec3 to, AABB aabbAtTarget) {}

    // Exact copy of vanilla BlockGetter#forEachBlockIntersectedBetween for bit-exact parity comparison.
    private static boolean vanillaForEachBlockIntersectedBetween(
        final Vec3 from, final Vec3 to, final AABB aabbAtTarget, final BlockGetter.BlockStepVisitor visitor
    ) {
        final Vec3 travel = to.subtract(from);
        if (travel.lengthSqr() < Mth.square(1.0E-5F)) {
            for (final BlockPos blockPos : BlockPos.betweenClosed(aabbAtTarget)) {
                if (!visitor.visit(blockPos, 0)) {
                    return false;
                }
            }
            return true;
        }
        final LongSet visitedBlocks = new LongOpenHashSet();
        for (final BlockPos blockPos : BlockPos.betweenCornersInDirection(aabbAtTarget.move(travel.scale(-1.0)), travel)) {
            if (!visitor.visit(blockPos, 0)) {
                return false;
            }
            visitedBlocks.add(blockPos.asLong());
        }
        final int iterations = vanillaAddCollisionsAlongTravel(visitedBlocks, travel, aabbAtTarget, visitor);
        if (iterations < 0) {
            return false;
        }
        for (final BlockPos blockPos : BlockPos.betweenCornersInDirection(aabbAtTarget, travel)) {
            if (visitedBlocks.add(blockPos.asLong()) && !visitor.visit(blockPos, iterations + 1)) {
                return false;
            }
        }
        return true;
    }

    private static int vanillaAddCollisionsAlongTravel(
        final LongSet visitedBlocks, final Vec3 deltaMove, final AABB aabbAtTarget, final BlockGetter.BlockStepVisitor visitor
    ) {
        final double boxSizeX = aabbAtTarget.getXsize();
        final double boxSizeY = aabbAtTarget.getYsize();
        final double boxSizeZ = aabbAtTarget.getZsize();
        final Vec3i cornerDir = vanillaGetFurthestCorner(deltaMove);
        final Vec3 toCenter = aabbAtTarget.getCenter();
        final Vec3 toCorner = new Vec3(
            toCenter.x() + boxSizeX * 0.5 * cornerDir.getX(),
            toCenter.y() + boxSizeY * 0.5 * cornerDir.getY(),
            toCenter.z() + boxSizeZ * 0.5 * cornerDir.getZ()
        );
        final Vec3 fromCorner = toCorner.subtract(deltaMove);
        int cornerVisitedBlockX = Mth.floor(fromCorner.x);
        int cornerVisitedBlockY = Mth.floor(fromCorner.y);
        int cornerVisitedBlockZ = Mth.floor(fromCorner.z);
        final int signX = Mth.sign(deltaMove.x);
        final int signY = Mth.sign(deltaMove.y);
        final int signZ = Mth.sign(deltaMove.z);
        final double tDeltaX = signX == 0 ? Double.MAX_VALUE : signX / deltaMove.x;
        final double tDeltaY = signY == 0 ? Double.MAX_VALUE : signY / deltaMove.y;
        final double tDeltaZ = signZ == 0 ? Double.MAX_VALUE : signZ / deltaMove.z;
        double tX = tDeltaX * (signX > 0 ? 1.0 - Mth.frac(fromCorner.x) : Mth.frac(fromCorner.x));
        double tY = tDeltaY * (signY > 0 ? 1.0 - Mth.frac(fromCorner.y) : Mth.frac(fromCorner.y));
        double tZ = tDeltaZ * (signZ > 0 ? 1.0 - Mth.frac(fromCorner.z) : Mth.frac(fromCorner.z));
        int iterations = 0;

        while (tX <= 1.0 || tY <= 1.0 || tZ <= 1.0) {
            if (tX < tY) {
                if (tX < tZ) {
                    cornerVisitedBlockX += signX;
                    tX += tDeltaX;
                } else {
                    cornerVisitedBlockZ += signZ;
                    tZ += tDeltaZ;
                }
            } else if (tY < tZ) {
                cornerVisitedBlockY += signY;
                tY += tDeltaY;
            } else {
                cornerVisitedBlockZ += signZ;
                tZ += tDeltaZ;
            }

            final Optional<Vec3> hitPointOpt = AABB.clip(
                cornerVisitedBlockX,
                cornerVisitedBlockY,
                cornerVisitedBlockZ,
                cornerVisitedBlockX + 1,
                cornerVisitedBlockY + 1,
                cornerVisitedBlockZ + 1,
                fromCorner,
                toCorner
            );
            if (!hitPointOpt.isEmpty()) {
                iterations++;
                final Vec3 hitPoint = hitPointOpt.get();
                final double cornerHitX = Mth.clamp(hitPoint.x, cornerVisitedBlockX + 1.0E-5F, cornerVisitedBlockX + 1.0 - 1.0E-5F);
                final double cornerHitY = Mth.clamp(hitPoint.y, cornerVisitedBlockY + 1.0E-5F, cornerVisitedBlockY + 1.0 - 1.0E-5F);
                final double cornerHitZ = Mth.clamp(hitPoint.z, cornerVisitedBlockZ + 1.0E-5F, cornerVisitedBlockZ + 1.0 - 1.0E-5F);
                final int oppositeCornerX = Mth.floor(cornerHitX - boxSizeX * cornerDir.getX());
                final int oppositeCornerY = Mth.floor(cornerHitY - boxSizeY * cornerDir.getY());
                final int oppositeCornerZ = Mth.floor(cornerHitZ - boxSizeZ * cornerDir.getZ());
                final int currentIteration = iterations;

                for (final BlockPos pos : BlockPos.betweenCornersInDirection(
                    cornerVisitedBlockX, cornerVisitedBlockY, cornerVisitedBlockZ, oppositeCornerX, oppositeCornerY, oppositeCornerZ, deltaMove
                )) {
                    if (visitedBlocks.add(pos.asLong()) && !visitor.visit(pos, currentIteration)) {
                        return -1;
                    }
                }
            }
        }
        return iterations;
    }

    private static Vec3i vanillaGetFurthestCorner(final Vec3 direction) {
        final double xDot = Math.abs(Vec3.X_AXIS.dot(direction));
        final double yDot = Math.abs(Vec3.Y_AXIS.dot(direction));
        final double zDot = Math.abs(Vec3.Z_AXIS.dot(direction));
        final int xSign = direction.x >= 0.0 ? 1 : -1;
        final int ySign = direction.y >= 0.0 ? 1 : -1;
        final int zSign = direction.z >= 0.0 ? 1 : -1;
        if (xDot <= yDot && xDot <= zDot) {
            return new Vec3i(-xSign, -zSign, ySign);
        } else {
            return yDot <= zDot ? new Vec3i(zSign, -ySign, -xSign) : new Vec3i(-ySign, xSign, -zSign);
        }
    }
}
