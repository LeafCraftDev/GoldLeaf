package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.TickThread;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.threadedregions.spi.TickThreadScratchPool;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.ConfigurateException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit and equivalence tests for {@link TickThreadScratchPool} and {@link PathFinder} pooling
 * ({@code goldleaf-ADR-037}).
 */
class TickThreadScratchPoolTest {

    @AfterEach
    void resetPoolDefaults() {
        TickThreadScratchPool.setEnabled(true);
        TickThreadScratchPool.setShrinkIntervalTicks(TickThreadScratchPool.DEFAULT_SHRINK_INTERVAL_TICKS);
    }

    private static void runOnTickThread(final String name, final Runnable action) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final TickThread thread = new TickThread(() -> {
            try {
                action.run();
            } catch (final Throwable t) {
                failure.set(t);
            }
        }, name);
        thread.start();
        thread.join(10_000L);
        if (failure.get() != null) {
            if (failure.get() instanceof Exception ex) {
                throw ex;
            }
            if (failure.get() instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(failure.get());
        }
    }

    @Test
    void currentReturnsNullOffTickAndIsolatedPoolPerTickThread() throws Exception {
        assertNull(TickThreadScratchPool.current(), "Non-TickThread must fall back to null pool");

        final AtomicReference<TickThreadScratchPool> poolA = new AtomicReference<>();
        final AtomicReference<TickThreadScratchPool> poolB = new AtomicReference<>();

        runOnTickThread("scratch-test-a", () -> {
            final TickThreadScratchPool p1 = TickThreadScratchPool.current();
            final TickThreadScratchPool p2 = TickThreadScratchPool.current();
            assertNotNull(p1);
            assertSame(p1, p2);
            poolA.set(p1);

            TickThreadScratchPool.setEnabled(false);
            assertNull(TickThreadScratchPool.current(), "Disabled pool must return null even on TickThread");
            TickThreadScratchPool.setEnabled(true);
        });

        runOnTickThread("scratch-test-b", () -> poolB.set(TickThreadScratchPool.current()));

        assertNotNull(poolA.get());
        assertNotNull(poolB.get());
        assertNotSame(poolA.get(), poolB.get(), "Distinct TickThreads must never share mutable scratch pools");
    }

    @Test
    void borrowReturnReentryFallbackAndReferenceClearing() throws Exception {
        runOnTickThread("scratch-reentry-test", () -> {
            final TickThreadScratchPool pool = TickThreadScratchPool.current();
            assertNotNull(pool);

            // PathScratch borrow, nested re-entry fallback, and null-clearing on release
            final TickThreadScratchPool.PathScratch ps1 = pool.tryAcquirePathScratch();
            assertNotNull(ps1);
            assertNull(pool.tryAcquirePathScratch(), "Re-entrant path acquire must return null");
            assertEquals(1L, pool.pathHits());
            assertEquals(1L, pool.pathReentryFallbacks());

            final Node n0 = new Node(1, 2, 3);
            n0.f = 1.0F;
            ps1.openSet().insert(n0);
            ps1.neighbors()[0] = n0;
            ps1.walkNeighbors()[0] = n0;
            ps1.swimNeighbors()[0] = n0;
            ps1.nodes().put(42, n0);
            ps1.walkPathTypes().put(100L, PathType.WALKABLE);
            ps1.flyPathTypes().put(200L, PathType.OPEN);
            ps1.collisionCache().put(new AABB(0, 0, 0, 1, 1, 1), true);
            pool.releasePathScratch(ps1);

            // Verify zero retained object references in BinaryHeap backing array and neighbor arrays
            try {
                final Field heapField = BinaryHeap.class.getDeclaredField("heap");
                heapField.setAccessible(true);
                final Node[] rawHeap = (Node[]) heapField.get(ps1.openSet());
                assertNull(rawHeap[0], "BinaryHeap#clear must null element slots to prevent Node graph retention");
            } catch (final ReflectiveOperationException ex) {
                throw new RuntimeException(ex);
            }
            assertNull(ps1.neighbors()[0]);
            assertNull(ps1.walkNeighbors()[0]);
            assertNull(ps1.swimNeighbors()[0]);
            assertTrue(ps1.nodes().isEmpty());
            assertTrue(ps1.walkPathTypes().isEmpty());
            assertTrue(ps1.flyPathTypes().isEmpty());
            assertTrue(ps1.collisionCache().isEmpty());

            final TickThreadScratchPool.PathScratch ps2 = pool.tryAcquirePathScratch();
            assertSame(ps1, ps2, "Sequential path acquire must reuse pooled PathScratch");
            pool.releasePathScratch(ps2);
            assertEquals(2L, pool.pathHits());

            // CollisionScratch borrow + nested fallback + exception safety
            final TickThreadScratchPool.CollisionScratch cs1 = pool.tryAcquireCollisionScratch();
            assertNotNull(cs1);
            assertNull(pool.tryAcquireCollisionScratch());
            try {
                cs1.voxels().add(Shapes.block());
                cs1.aabbs().add(new AABB(0, 0, 0, 1, 1, 1));
                throw new IllegalStateException("simulated collision failure");
            } catch (final IllegalStateException ignored) {
                // expected
            } finally {
                pool.releaseCollisionScratch(cs1);
            }
            assertTrue(cs1.voxels().isEmpty());
            assertTrue(cs1.aabbs().isEmpty());
            final TickThreadScratchPool.CollisionScratch cs2 = pool.tryAcquireCollisionScratch();
            assertSame(cs1, cs2);
            pool.releaseCollisionScratch(cs2);

            // Push list borrow + nested fallback
            final ArrayList<Entity> push1 = pool.tryAcquirePushList();
            assertNotNull(push1);
            assertNull(pool.tryAcquirePushList());
            assertEquals(1L, pool.pushReentryFallbacks());
            pool.releasePushList(push1);
            final ArrayList<Entity> push2 = pool.tryAcquirePushList();
            assertSame(push1, push2);
            pool.releasePushList(push2);
        });
    }

    @Test
    void highWaterMarkShrinkTrimsOversizedBuffersAt1200Ticks() throws Exception {
        runOnTickThread("scratch-shrink-test", () -> {
            final TickThreadScratchPool pool = TickThreadScratchPool.current();
            assertNotNull(pool);

            // Spike PathScratch well past floor capacities
            final TickThreadScratchPool.PathScratch ps = pool.tryAcquirePathScratch();
            assertNotNull(ps);
            for (int i = 0; i < 2_048; i++) {
                final Node node = new Node(i, 64, 0);
                node.f = i;
                ps.openSet().insert(node);
                ps.nodes().put(i, node);
                ps.walkPathTypes().put(i, PathType.WALKABLE);
                ps.flyPathTypes().put(i, PathType.OPEN);
                ps.collisionCache().put(new AABB(i, 0, 0, i + 1, 1, 1), false);
            }
            assertTrue(ps.openSet().capacity() >= 2_048);
            pool.releasePathScratch(ps);

            // Spike CollisionScratch and pushList past 4x floor (512 > 256)
            final TickThreadScratchPool.CollisionScratch cs = pool.tryAcquireCollisionScratch();
            assertNotNull(cs);
            for (int i = 0; i < 512; i++) {
                cs.voxels().add(Shapes.block());
                cs.stepVoxels().add(Shapes.block());
                cs.aabbs().add(new AABB(i, 0, 0, i + 1, 1, 1));
                cs.entityAABBs().add(new AABB(i, 0, 0, i + 1, 1, 1));
            }
            pool.releaseCollisionScratch(cs);

            final ArrayList<Entity> push = pool.tryAcquirePushList();
            assertNotNull(push);
            for (int i = 0; i < 512; i++) {
                push.add(null);
            }
            pool.releasePushList(push);

            // 1,199 ticks must not trim yet
            for (int t = 1; t < TickThreadScratchPool.DEFAULT_SHRINK_INTERVAL_TICKS; t++) {
                pool.onTickEnd();
            }
            assertEquals(0L, pool.shrinkCount());
            assertTrue(ps.openSet().capacity() >= 2_048);

            // Tick 1,200 trims BinaryHeap, FastUtil maps, and ArrayLists back to floor capacities
            // Note: FastUtil open-hash maps allocate n + 1 slots (extra slot for zero/null key),
            // so trim(256) at 0.75 load factor yields n = 512 -> key.length = 513.
            assertTrue(readArrayLength(ps.nodes(), "key") >= 2_049, "nodes map should have grown during spike");
            pool.onTickEnd();
            assertEquals(1L, pool.shrinkCount());
            assertEquals(TickThreadScratchPool.HEAP_FLOOR_CAPACITY, ps.openSet().capacity());
            assertEquals(513, readArrayLength(ps.nodes(), "key"), "nodes map must trim back to floor (512 + 1)");
            assertEquals(513, readArrayLength(ps.walkPathTypes(), "key"), "walkPathTypes must trim back to floor");
            assertEquals(513, readArrayLength(ps.flyPathTypes(), "key"), "flyPathTypes must trim back to floor");
            assertEquals(513, readArrayLength(ps.collisionCache(), "key"), "collisionCache must trim back to floor");
            assertTrue(cs.voxels().isEmpty());
            assertTrue(push.isEmpty());

            // A subsequent quiet 1,200-tick window performs no further shrink
            for (int t = 0; t < TickThreadScratchPool.DEFAULT_SHRINK_INTERVAL_TICKS; t++) {
                pool.onTickEnd();
            }
            assertEquals(1L, pool.shrinkCount(), "Quiet window after trim must not shrink redundantly");
        });
    }

    @Test
    void pathFinderProducesBitExactEquivalentPathsPooledUnpooledAndReentrant() throws Exception {
        final BlockPos start = new BlockPos(0, 64, 0);
        final BlockPos goal = new BlockPos(8, 64, 6);
        final Set<BlockPos> wall = Set.of(
            new BlockPos(3, 64, 0),
            new BlockPos(3, 64, 1),
            new BlockPos(3, 64, 2),
            new BlockPos(3, 64, 3),
            new BlockPos(3, 64, 4)
        );

        // 1. Baseline off-tick (unpooled)
        final PathFinder unpooledFinder = new PathFinder(new SyntheticGridEvaluator(start, wall, null), 512);
        final net.minecraft.world.level.pathfinder.Path baseline = unpooledFinder.findPath(
            null, null, Set.of(goal), 32.0F, 0, 1.0F
        );
        assertNotNull(baseline);
        assertTrue(baseline.canReach());
        final List<BlockPos> expectedCoords = extractCoords(baseline);

        // 2. Pooled on TickThread + sequential reuse + nested re-entrant findPath triggered mid-search
        runOnTickThread("scratch-path-parity", () -> {
            final TickThreadScratchPool pool = TickThreadScratchPool.current();
            assertNotNull(pool);

            final AtomicBoolean triggeredNested = new AtomicBoolean(false);
            final AtomicReference<List<BlockPos>> nestedCoords = new AtomicReference<>();
            final PathFinder nestedFinder = new PathFinder(new SyntheticGridEvaluator(new BlockPos(1, 64, 1), wall, null), 256);

            final PathFinder pooledFinder = new PathFinder(new SyntheticGridEvaluator(start, wall, () -> {
                if (triggeredNested.compareAndSet(false, true)) {
                    final net.minecraft.world.level.pathfinder.Path inner = nestedFinder.findPath(
                        null, null, Set.of(new BlockPos(6, 64, 5)), 32.0F, 0, 1.0F
                    );
                    assertNotNull(inner);
                    assertTrue(inner.canReach());
                    nestedCoords.set(extractCoords(inner));
                }
            }), 512);

            for (int run = 0; run < 5; run++) {
                final net.minecraft.world.level.pathfinder.Path pooledPath = pooledFinder.findPath(
                    null, null, Set.of(goal), 32.0F, 0, 1.0F
                );
                assertNotNull(pooledPath);
                assertEquals(baseline.canReach(), pooledPath.canReach());
                assertEquals(baseline.getDistToTarget(), pooledPath.getDistToTarget(), 1.0e-6F);
                assertEquals(expectedCoords, extractCoords(pooledPath));
            }

            assertTrue(triggeredNested.get(), "Nested re-entrant findPath should have executed");
            assertNotNull(nestedCoords.get());
            assertEquals(5L, pool.pathHits());
            assertEquals(1L, pool.pathReentryFallbacks());
        });
    }

    @Test
    void goldLeafConfigValidatesScratchPoolShrinkIntervalFailClosed(@TempDir final Path tempDir) throws Exception {
        final Path badCfg = tempDir.resolve("bad-scratch.yml");
        Files.writeString(badCfg, "threading:\n  scratch-pool-shrink-interval-ticks: 10\n");
        assertThrows(ConfigurateException.class, () -> GoldLeafConfig.load(badCfg));
        assertThrows(IllegalArgumentException.class, () -> TickThreadScratchPool.setShrinkIntervalTicks(19));
    }

    @Test
    void invalidateCachedFullChunkEvictsSingleSlotWithoutDisturbingNeighbors() throws Exception {
        runOnTickThread("scratch-chunk-invalidate-test", () -> {
            final TickThreadScratchPool pool = TickThreadScratchPool.current();
            assertNotNull(pool);
            final net.minecraft.server.level.ServerLevel world =
                org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
            final net.minecraft.world.level.chunk.LevelChunk chunkA =
                org.mockito.Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class);
            final net.minecraft.world.level.chunk.LevelChunk chunkB =
                org.mockito.Mockito.mock(net.minecraft.world.level.chunk.LevelChunk.class);
            org.mockito.Mockito.when(chunkA.isLoaded()).thenReturn(true);
            org.mockito.Mockito.when(chunkB.isLoaded()).thenReturn(true);

            pool.putCachedFullChunk(world, 2, 3, chunkA);
            pool.putCachedFullChunk(world, 3, 3, chunkB);
            assertSame(chunkA, pool.getCachedFullChunk(world, 2, 3));
            assertSame(chunkB, pool.getCachedFullChunk(world, 3, 3));

            pool.invalidateCachedFullChunk(world, 2, 3);
            assertNull(pool.getCachedFullChunk(world, 2, 3));
            assertSame(chunkB, pool.getCachedFullChunk(world, 3, 3));
            pool.clearChunkCache();
        });
    }

    private static List<BlockPos> extractCoords(final net.minecraft.world.level.pathfinder.Path path) {
        final List<BlockPos> coords = new ArrayList<>(path.getNodeCount());
        for (int i = 0; i < path.getNodeCount(); i++) {
            final Node n = path.getNode(i);
            coords.add(new BlockPos(n.x, n.y, n.z));
        }
        return coords;
    }

    private static int readArrayLength(final Object target, final String fieldName) {
        try {
            final Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return java.lang.reflect.Array.getLength(f.get(target));
        } catch (final ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static final class SyntheticGridEvaluator extends NodeEvaluator {
        private final BlockPos start;
        private final Set<BlockPos> blocked;
        private final Runnable onExpandHook;

        private SyntheticGridEvaluator(final BlockPos start, final Set<BlockPos> blocked, final Runnable onExpandHook) {
            this.start = start;
            this.blocked = blocked;
            this.onExpandHook = onExpandHook;
        }

        @Override
        public void prepare(final PathNavigationRegion level, final Mob entity) {
            if (this.activeScratch != null) {
                this.nodes = this.activeScratch.nodes();
            } else {
                this.nodes = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
            }
            this.nodes.clear();
        }

        @Override
        public Node getStart() {
            return this.getNode(this.start);
        }

        @Override
        public Target getTarget(final double x, final double y, final double z) {
            return this.getTargetNodeAt(x, y, z);
        }

        @Override
        public int getNeighbors(final Node[] neighbors, final Node pos) {
            if (this.onExpandHook != null) {
                this.onExpandHook.run();
            }
            int count = 0;
            final int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
            for (final int[] d : dirs) {
                final int nx = pos.x + d[0];
                final int nz = pos.z + d[1];
                if (nx < -2 || nx > 12 || nz < -2 || nz > 12) {
                    continue;
                }
                if (this.blocked.contains(new BlockPos(nx, pos.y, nz))) {
                    continue;
                }
                final Node candidate = this.getNode(nx, pos.y, nz);
                if (!candidate.closed) {
                    neighbors[count++] = candidate;
                }
            }
            return count;
        }

        @Override
        public PathType getPathTypeOfMob(final PathfindingContext context, final int x, final int y, final int z, final Mob mob) {
            return PathType.WALKABLE;
        }

        @Override
        public PathType getPathType(final PathfindingContext context, final int x, final int y, final int z) {
            return PathType.WALKABLE;
        }
    }
}
