package dev.leafcraft.goldleaf.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import io.papermc.paper.spi.TrackerChunkViewerCache;
import io.papermc.paper.spi.TrackerChunkViewerCache.ChunkViewerSnapshot;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class TrackerChunkViewerCacheTest {

    @BeforeAll
    static void bootstrapRegistries() {
        if (GlobalConfiguration.get() == null) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
    }

    @Test
    void reusesSingleSnapshotAcross200EntitiesInSameChunkAndHandlesMultiChunkLookup() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();
        final AtomicInteger probeEvaluations = new AtomicInteger();
        final int viewerCount = 20;

        final long chunkA = 100L;
        final long chunkB = 200L;

        ChunkViewerSnapshot firstA = null;
        for (int entity = 0; entity < 200; entity++) {
            final ChunkViewerSnapshot snap = cache.getOrBuildWithProbe(chunkA, 0, 0, viewerCount, (i, cx, cz, out) -> {
                probeEvaluations.incrementAndGet();
                out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_ELIGIBLE, i * 2.0D, 64.0D, i * 1.5D, 160);
            });
            if (firstA == null) {
                firstA = snap;
            } else {
                assertSame(firstA, snap, "MRU hit must return the exact same snapshot instance");
            }
        }
        assertEquals(viewerCount, probeEvaluations.get(),
            "isChunkTracked / viewer inspection must execute once per viewer across 200 entities in one chunk");
        assertEquals(1, cache.activeSnapshotCount());

        // Second chunk lookup populates map and still finds chunkA on switch back without rebuilding.
        final ChunkViewerSnapshot snapB = cache.getOrBuildWithProbe(chunkB, 1, 0, 4, (i, cx, cz, out) -> {
            probeEvaluations.incrementAndGet();
            out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_ELIGIBLE, 16.0D + i, 70.0D, 0.0D, 128);
        });
        assertEquals(viewerCount + 4, probeEvaluations.get());
        assertEquals(2, cache.activeSnapshotCount());

        final ChunkViewerSnapshot againA = cache.getOrBuildWithProbe(chunkA, 0, 0, viewerCount, (i, cx, cz, out) -> {
            probeEvaluations.incrementAndGet();
        });
        assertSame(firstA, againA, "Multi-chunk map lookup must return cached chunkA without rebuilding");
        assertEquals(viewerCount + 4, probeEvaluations.get());

        final ChunkViewerSnapshot againB = cache.getOrBuildWithProbe(chunkB, 1, 0, 4, (i, cx, cz, out) -> {
            probeEvaluations.incrementAndGet();
        });
        assertSame(snapB, againB);
        assertEquals(viewerCount + 4, probeEvaluations.get());
    }

    @Test
    void boundingBoxFastPathConservativelyChecksHorizontalAndYRange() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();
        // Viewers spanning x in [-20, 20], y in [60, 72], z in [-15, 25], minViewDistBlocks = 96
        final double[][] coords = new double[][] {
            {-20.0D, 60.0D, -15.0D, 160.0D},
            {20.0D, 72.0D, 25.0D, 96.0D},
            {0.0D, 64.0D, 5.0D, 128.0D}
        };
        final ChunkViewerSnapshot snap = cache.getOrBuildWithProbe(7L, 0, 0, coords.length, (i, cx, cz, out) ->
            out.recordViewer(
                i, null, null, TrackerChunkViewerCache.FLAG_ELIGIBLE,
                coords[i][0], coords[i][1], coords[i][2], (int) coords[i][3]
            )
        );

        assertTrue(snap.allSimpleVisible);
        assertEquals(3, snap.eligibleCount);
        assertEquals(96, snap.minViewDistBlocks);
        assertEquals(-20.0D, snap.minX);
        assertEquals(20.0D, snap.maxX);
        assertEquals(60.0D, snap.minY);
        assertEquals(72.0D, snap.maxY);
        assertEquals(-15.0D, snap.minZ);
        assertEquals(25.0D, snap.maxZ);

        // Entity at (0, 66, 5): maxDx = 20, maxDz = 20 -> dist^2 = 800 <= 48^2 (2304). Inside range!
        assertTrue(snap.isEntityWithinAllViewersRange(0.0D, 66.0D, 5.0D, 48, -1.0D));

        // Entity at (0, 66, 5) with tighter effectiveRange = 28 -> 28^2 = 784 < 800 -> must return false!
        assertFalse(snap.isEntityWithinAllViewersRange(0.0D, 66.0D, 5.0D, 28, -1.0D));

        // Entity with large effectiveRange = 200 is still bounded by minViewDistBlocks = 96:
        // Entity at (90, 66, 5): maxDx = 110 > 96 -> must return false!
        assertFalse(snap.isEntityWithinAllViewersRange(90.0D, 66.0D, 5.0D, 200, -1.0D));

        // Y-axis range check: maxDy from 66 to [60, 72] is 6.0 -> rangeY=6 (36.0) passes, rangeY=5 (25.0) fails.
        assertTrue(snap.isEntityWithinAllViewersRange(0.0D, 66.0D, 5.0D, 48, 36.0D));
        assertFalse(snap.isEntityWithinAllViewersRange(0.0D, 66.0D, 5.0D, 48, 25.0D));
    }

    @Test
    void flagsSkipForceHideInvertedVisibilityAndSpectatorControlAllSimpleVisible() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();

        // FLAG_SKIP (shard replica / null connection) must NOT disable allSimpleVisible
        final ChunkViewerSnapshot withSkip = cache.getOrBuildWithProbe(1L, 0, 0, 2, (i, cx, cz, out) -> {
            if (i == 0) {
                out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_SKIP, 0, 0, 0, 0);
            } else {
                out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_ELIGIBLE, 1, 64, 1, 160);
            }
        });
        assertTrue(withSkip.allSimpleVisible, "Skipped shard replicas must not disable O(1) simple-visible fast path");
        assertEquals(1, withSkip.eligibleCount);

        // FLAG_FORCE_HIDE (!isChunkTracked or !isTickThreadFor) disables allSimpleVisible
        final ChunkViewerSnapshot withForceHide = cache.getOrBuildWithProbe(2L, 0, 0, 2, (i, cx, cz, out) -> {
            if (i == 0) {
                out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_FORCE_HIDE, 0, 0, 0, 0);
            } else {
                out.recordViewer(i, null, null, TrackerChunkViewerCache.FLAG_ELIGIBLE, 1, 64, 1, 160);
            }
        });
        assertFalse(withForceHide.allSimpleVisible, "Force-hidden viewer must disable O(1) skip");
        assertEquals(1, withForceHide.eligibleCount);

        // FLAG_HAS_INVERTED_VIS (CraftPlayer vanish override) disables allSimpleVisible
        final ChunkViewerSnapshot withVanish = cache.getOrBuildWithProbe(3L, 0, 0, 1, (i, cx, cz, out) ->
            out.recordViewer(
                i, null, null,
                (byte) (TrackerChunkViewerCache.FLAG_ELIGIBLE | TrackerChunkViewerCache.FLAG_HAS_INVERTED_VIS),
                1, 64, 1, 160
            )
        );
        assertFalse(withVanish.allSimpleVisible, "Viewer with inverted visibility must disable O(1) skip");
        assertEquals(1, withVanish.eligibleCount);

        // FLAG_SPECTATOR disables allSimpleVisible
        final ChunkViewerSnapshot withSpectator = cache.getOrBuildWithProbe(4L, 0, 0, 1, (i, cx, cz, out) ->
            out.recordViewer(
                i, null, null,
                (byte) (TrackerChunkViewerCache.FLAG_ELIGIBLE | TrackerChunkViewerCache.FLAG_SPECTATOR),
                1, 64, 1, 160
            )
        );
        assertFalse(withSpectator.allSimpleVisible, "Spectator viewer must disable O(1) skip");
        assertEquals(1, withSpectator.eligibleCount);
    }

    @Test
    void clearNullsAllPlayerAndConnectionRefsAndResetForPoolReleasesPool() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();
        final ServerPlayer mockPlayer = mock(ServerPlayer.class);
        final ServerPlayerConnection mockConn = mock(ServerPlayerConnection.class);

        final ChunkViewerSnapshot snap = cache.getOrBuildWithProbe(99L, 3, -4, 2, (i, cx, cz, out) ->
            out.recordViewer(i, mockPlayer, mockConn, TrackerChunkViewerCache.FLAG_ELIGIBLE, 5.0D, 64.0D, 5.0D, 160)
        );
        assertSame(mockPlayer, snap.players[0]);
        assertSame(mockConn, snap.connections[1]);
        assertEquals(1, cache.activeSnapshotCount());

        // clear() must null all ServerPlayer / ServerPlayerConnection slots while keeping snapshot pooled (S-002).
        cache.clear();
        assertEquals(0, cache.activeSnapshotCount());
        assertNull(snap.players[0], "clear() must null ServerPlayer references");
        assertNull(snap.players[1], "clear() must null ServerPlayer references");
        assertNull(snap.connections[0], "clear() must null ServerPlayerConnection references");
        assertNull(snap.connections[1], "clear() must null ServerPlayerConnection references");
        assertEquals(0, snap.count);

        // Next tick reuses the cleared snapshot instance without allocating a new one.
        final ChunkViewerSnapshot reused = cache.getOrBuildWithProbe(99L, 3, -4, 1, (i, cx, cz, out) ->
            out.recordViewer(i, mockPlayer, mockConn, TrackerChunkViewerCache.FLAG_ELIGIBLE, 6.0D, 64.0D, 6.0D, 160)
        );
        assertSame(snap, reused, "Snapshot object must be reused across ticks");

        // Grow beyond initial pool capacity, then resetForPool() must shrink back to initial capacity (DSN-2, S-002).
        for (int c = 0; c < 40; c++) {
            cache.getOrBuildWithProbe(1000L + c, c, 0, 1, (i, cx, cz, out) ->
                out.recordViewer(i, mockPlayer, mockConn, TrackerChunkViewerCache.FLAG_ELIGIBLE, 0, 64, 0, 160)
            );
        }
        assertTrue(cache.retainedPoolCapacity() >= 40);

        cache.resetForPool();
        assertEquals(0, cache.activeSnapshotCount());
        assertEquals(16, cache.retainedPoolCapacity(), "resetForPool() must release oversized snapshot pool");
        assertNull(reused.players[0]);
        assertNull(reused.connections[0]);
    }

    @Test
    void craftPlayerVanishHelpersMatchVisibleByDefaultXorInvertedVisibility() throws Exception {
        final CraftPlayer cp = mock(CraftPlayer.class, Mockito.CALLS_REAL_METHODS);
        final Field invField = CraftPlayer.class.getDeclaredField("invertedVisibilityEntities");
        invField.setAccessible(true);
        final Map<UUID, Set<?>> inverted = new HashMap<>();
        invField.set(cp, inverted);

        final UUID entityA = UUID.randomUUID();
        final UUID entityB = UUID.randomUUID();

        assertFalse(cp.goldleaf$hasInvertedVisibility());
        assertTrue(cp.goldleaf$canSeeByUuid(entityA, true));
        assertFalse(cp.goldleaf$canSeeByUuid(entityA, false));

        // Hide entityA (default visible) and explicitly show entityB (default hidden)
        inverted.put(entityA, Set.of());
        inverted.put(entityB, Set.of());
        assertTrue(cp.goldleaf$hasInvertedVisibility());
        assertFalse(cp.goldleaf$canSeeByUuid(entityA, true), "Inverted default-visible entity must be hidden");
        assertTrue(cp.goldleaf$canSeeByUuid(entityB, false), "Inverted default-hidden entity must be visible");
        assertTrue(cp.goldleaf$canSeeByUuid(UUID.randomUUID(), true), "Unlisted default-visible entity stays visible");
    }

    @Test
    void versionedSeenBySetAdvancesMutationEpochOnAllStructuralExternalMutations() {
        final ChunkMap.VersionedSeenBySet seenBy = new ChunkMap.VersionedSeenBySet();
        final ServerPlayerConnection c1 = mock(ServerPlayerConnection.class);
        final ServerPlayerConnection c2 = mock(ServerPlayerConnection.class);
        final ServerPlayerConnection c3 = mock(ServerPlayerConnection.class);

        final int e0 = seenBy.mutationEpoch();
        assertTrue(seenBy.add(c1));
        final int e1 = seenBy.mutationEpoch();
        assertTrue(e1 != e0, "add() must advance mutationEpoch");

        // Duplicate add must NOT advance epoch
        assertFalse(seenBy.add(c1));
        assertEquals(e1, seenBy.mutationEpoch(), "Duplicate add() must not spuriously advance mutationEpoch");

        assertTrue(seenBy.add(c2));
        assertTrue(seenBy.add(c3));
        final int e3 = seenBy.mutationEpoch();
        assertTrue(e3 != e1);

        // Direct external remove() advances epoch; absent remove() does not
        assertTrue(seenBy.remove(c2));
        final int e4 = seenBy.mutationEpoch();
        assertTrue(e4 != e3, "Direct seenBy.remove() must advance mutationEpoch");
        assertFalse(seenBy.remove(c2));
        assertEquals(e4, seenBy.mutationEpoch());

        // External iterator().remove() advances epoch
        final Iterator<ServerPlayerConnection> it = seenBy.iterator();
        assertTrue(it.hasNext());
        it.next();
        it.remove();
        final int e5 = seenBy.mutationEpoch();
        assertTrue(e5 != e4, "External iterator().remove() must advance mutationEpoch");

        // External removeIf() advances epoch
        assertTrue(seenBy.removeIf(conn -> true));
        final int e6 = seenBy.mutationEpoch();
        assertTrue(e6 != e5, "External removeIf() must advance mutationEpoch");

        // Empty clear() does not advance; non-empty clear() advances epoch
        seenBy.clear();
        assertEquals(e6, seenBy.mutationEpoch());
        seenBy.addAll(List.of(c1, c2));
        final int e7 = seenBy.mutationEpoch();
        assertTrue(e7 != e6);
        seenBy.clear();
        assertTrue(seenBy.mutationEpoch() != e7, "Non-empty seenBy.clear() must advance mutationEpoch");
    }

    @Test
    void chunkCachedIsChunkTrackedSkipsLiveProbesAcrossTicksAndInvalidatesOnSentChunksOrUpdateCount() {
        final NearbyPlayers nearby = new NearbyPlayers(null);
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(42L, nearby);
        final int viewerCount = 150;
        final boolean[] out = new boolean[viewerCount];
        final AtomicInteger liveProbes = new AtomicInteger();

        // Tick 1: cache miss populates allTracked fast path (zero bitset allocation).
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> true, i -> {
                liveProbes.incrementAndGet();
                return true;
            }, out
        ));
        assertEquals(viewerCount, liveProbes.get());
        assertTrue(chunk.goldleaf$isTrackedCacheValid(viewerCount));
        assertTrue(chunk.goldleaf$isCachedAllTracked());
        for (int i = 0; i < viewerCount; i++) {
            assertTrue(out[i]);
        }

        // Ticks 2..10: cache hit must invoke zero live isChunkTracked probes.
        for (int tick = 0; tick < 9; tick++) {
            assertTrue(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
                chunk, viewerCount, i -> false, i -> true, i -> {
                    liveProbes.incrementAndGet();
                    return false;
                }, out
            ));
            for (int i = 0; i < viewerCount; i++) {
                assertTrue(out[i]);
            }
        }
        assertEquals(viewerCount, liveProbes.get(), "Steady-state ticks must execute zero live isChunkTracked probes");

        // Invalidate via sentChunksEpoch and test partial tracked status across 64-bit word boundaries.
        chunk.goldleaf$markSentChunksChanged();
        assertFalse(chunk.goldleaf$isTrackedCacheValid(viewerCount));
        final Set<Integer> untracked = Set.of(0, 1, 63, 64, 65, 130, 149);
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> true, i -> {
                liveProbes.incrementAndGet();
                return !untracked.contains(i);
            }, out
        ));
        assertEquals(viewerCount * 2, liveProbes.get());
        assertTrue(chunk.goldleaf$isTrackedCacheValid(viewerCount));
        assertFalse(chunk.goldleaf$isCachedAllTracked());
        for (int i = 0; i < viewerCount; i++) {
            assertEquals(!untracked.contains(i), out[i], "Mismatch at viewer " + i + " on miss");
        }

        // Next tick hits bitset cache with exact parity across all word boundaries and zero live probes.
        final boolean[] outHit = new boolean[viewerCount];
        assertTrue(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> true, i -> {
                liveProbes.incrementAndGet();
                return false;
            }, outHit
        ));
        assertEquals(viewerCount * 2, liveProbes.get());
        for (int i = 0; i < viewerCount; i++) {
            assertEquals(!untracked.contains(i), outHit[i], "Mismatch at viewer " + i + " on bitset hit");
        }

        // Adding a VIEW_DISTANCE player advances goldleaf$viewDistanceUpdateCount and invalidates the cache.
        final ServerPlayer mockPlayer = mock(ServerPlayer.class);
        chunk.addPlayer(mockPlayer, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertFalse(chunk.goldleaf$isTrackedCacheValid(viewerCount));

        // Transition back to allTracked after invalidation must restore allTracked == true.
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> true, i -> true, out
        ));
        assertTrue(chunk.goldleaf$isCachedAllTracked());

        // Non-VIEW_DISTANCE map updates (e.g. intra-spawn GENERAL / SPAWN_RANGE movement) must NOT invalidate cache
        // while VIEW_DISTANCE viewers remain resident in the chunk.
        final ServerPlayer walkingPlayer = mock(ServerPlayer.class);
        chunk.addPlayer(walkingPlayer, NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL);
        chunk.addPlayer(walkingPlayer, NearbyPlayers.NearbyMapType.SPAWN_RANGE);
        assertTrue(
            chunk.goldleaf$isTrackedCacheValid(viewerCount),
            "Non-VIEW_DISTANCE NearbyPlayers updates must not invalidate VIEW_DISTANCE isChunkTracked cache"
        );
        chunk.removePlayer(walkingPlayer, NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL);
        chunk.removePlayer(walkingPlayer, NearbyPlayers.NearbyMapType.SPAWN_RANGE);
        assertTrue(
            chunk.goldleaf$isTrackedCacheValid(viewerCount),
            "Removing non-VIEW_DISTANCE players must not invalidate VIEW_DISTANCE isChunkTracked cache"
        );

        // Removing the last viewer clears cached state.
        chunk.removePlayer(mockPlayer, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertFalse(chunk.goldleaf$isTrackedCacheValid(viewerCount));
        assertFalse(chunk.goldleaf$isCachedAllTracked());
    }

    @Test
    void chunkCachedIsChunkTrackedFailsClosedWhenAnyViewerIsOffTickThread() {
        final NearbyPlayers nearby = new NearbyPlayers(null);
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(77L, nearby);
        final int viewerCount = 8;
        final boolean[] out = new boolean[viewerCount];
        final AtomicInteger liveProbes = new AtomicInteger();

        // Viewer 5 belongs to an adjacent Folia region (!isOnTickThread): cache must NOT be stored (S-001, S-004).
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> i != 5, i -> {
                liveProbes.incrementAndGet();
                return true;
            }, out
        ));
        assertFalse(out[5], "Off-tick-thread viewer must be forced hidden");
        assertTrue(out[0]);
        assertFalse(chunk.goldleaf$isTrackedCacheValid(viewerCount),
            "Cross-region seam chunk must fail closed without populating per-chunk cache");
        assertEquals(viewerCount - 1, liveProbes.get());

        // Next tick must still re-evaluate live isChunkTracked.
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, viewerCount, i -> false, i -> i != 5, i -> {
                liveProbes.incrementAndGet();
                return i != 2;
            }, out
        ));
        assertFalse(out[2]);
        assertFalse(out[5]);
        assertEquals((viewerCount - 1) * 2, liveProbes.get());
    }

    @Test
    void deltaMaintainedAllTrackedCacheProbesOnlyEnteringViewersAndFailsClosed() {
        final NearbyPlayers nearby = new NearbyPlayers(null);
        final NearbyPlayers.TrackedChunk chunk = new NearbyPlayers.TrackedChunk(88L, nearby);
        final int initialCount = 128;
        final boolean[] out = new boolean[initialCount + 2];
        final AtomicInteger fullProbes = new AtomicInteger();

        // Warm allTracked cache at initialCount.
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, initialCount, i -> false, i -> true, i -> {
                fullProbes.incrementAndGet();
                return true;
            }, out
        ));
        assertEquals(initialCount, fullProbes.get());
        assertTrue(chunk.goldleaf$isCachedAllTracked());

        // 1 entering player: O(delta_P) advances cache with 1 live probe and zero full-scan probes.
        final ServerPlayer enterTracked = mock(ServerPlayer.class);
        chunk.addPlayer(enterTracked, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertTrue(chunk.goldleaf$canDeltaAdvanceAllTracked());
        final AtomicInteger deltaProbes = new AtomicInteger();
        assertTrue(TrackerChunkViewerCache.resolveTrackedStatusWithDeltaChunkCache(
            chunk,
            initialCount + 1,
            p -> false,
            p -> true,
            p -> {
                deltaProbes.incrementAndGet();
                return true;
            },
            i -> false,
            i -> true,
            i -> {
                fullProbes.incrementAndGet();
                return true;
            },
            out
        ));
        assertEquals(1, deltaProbes.get(), "Delta advance must probe only the single entering viewer");
        assertEquals(initialCount, fullProbes.get(), "Delta advance must skip O(P) full probes");
        assertTrue(chunk.goldleaf$isTrackedCacheValid(initialCount + 1));

        // 1 entering player whose chunk is NOT tracked yet: must fail closed and fall back to full scan (S-001).
        chunk.goldleaf$clearViewerDeltas();
        final ServerPlayer enterUntracked = mock(ServerPlayer.class);
        chunk.addPlayer(enterUntracked, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithDeltaChunkCache(
            chunk,
            initialCount + 2,
            p -> false,
            p -> true,
            p -> false,
            i -> false,
            i -> true,
            i -> {
                fullProbes.incrementAndGet();
                return i != (initialCount + 1);
            },
            out
        ));
        assertFalse(chunk.goldleaf$isCachedAllTracked());
        assertFalse(out[initialCount + 1]);
        assertEquals(initialCount + (initialCount + 2), fullProbes.get());

        // Monotonic sentChunksAdded invalidates partial cache (!cachedAllTracked),
        // then becomes a no-op once cachedAllTracked == true (S-001).
        final long epochBeforePartialAdd = chunk.goldleaf$getSentChunksEpoch();
        chunk.goldleaf$markSentChunksAdded();
        assertEquals(epochBeforePartialAdd + 1L, chunk.goldleaf$getSentChunksEpoch());

        assertFalse(TrackerChunkViewerCache.resolveTrackedStatusWithChunkCache(
            chunk, initialCount + 2, i -> false, i -> true, i -> true, out
        ));
        assertTrue(chunk.goldleaf$isCachedAllTracked());
        final long epochAtAllTracked = chunk.goldleaf$getSentChunksEpoch();
        chunk.goldleaf$markSentChunksAdded();
        assertEquals(epochAtAllTracked, chunk.goldleaf$getSentChunksEpoch(),
            "Monotonic sentChunks.add must not invalidate an already-proven cachedAllTracked==true chunk");
        assertTrue(chunk.goldleaf$isTrackedCacheValid(initialCount + 2));

        // Unload (markSentChunksChanged) must ALWAYS invalidate even when cachedAllTracked == true.
        chunk.goldleaf$markSentChunksChanged();
        assertEquals(epochAtAllTracked + 1L, chunk.goldleaf$getSentChunksEpoch());
        assertFalse(chunk.goldleaf$isTrackedCacheValid(initialCount + 2));
    }

    @Test
    void regionSimpleBoxShortCircuitsAndFailsClosedOnNonSimpleOrOutOfRange() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();
        assertFalse(cache.isEntityWithinRegionSimpleBox(10, 0.0D, 64.0D, 0.0D, 48, -1.0D));

        cache.configureRegionSimpleBoxForTest(100, 100, true, -32.0D, 32.0D, 60.0D, 70.0D, -32.0D, 32.0D, 160);
        // Inside range (maxDx=32, maxDz=32 -> 2048 <= 48^2 = 2304)
        assertTrue(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 48, -1.0D));
        // Subset of local players in chunk also valid
        assertTrue(cache.isEntityWithinRegionSimpleBox(40, 0.0D, 65.0D, 0.0D, 48, -1.0D));
        // Fail closed when chunk reports more players than region table
        assertFalse(cache.isEntityWithinRegionSimpleBox(101, 0.0D, 65.0D, 0.0D, 48, -1.0D));
        // Fail closed outside horizontal range (45^2 = 2025 < 2048)
        assertFalse(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 45, -1.0D));
        // Fail closed outside Y range (maxDy = 5 -> 25 > 16)
        assertTrue(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 48, 25.0D));
        assertFalse(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 48, 16.0D));
        // Fail closed when any player in region is spectator / vanished
        cache.configureRegionSimpleBoxForTest(100, 100, false, -32.0D, 32.0D, 60.0D, 70.0D, -32.0D, 32.0D, 160);
        assertFalse(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 48, -1.0D));
        // clear() disables region table cleanly (S-002)
        cache.configureRegionSimpleBoxForTest(100, 100, true, -32.0D, 32.0D, 60.0D, 70.0D, -32.0D, 32.0D, 160);
        cache.clear();
        assertFalse(cache.isEntityWithinRegionSimpleBox(100, 0.0D, 65.0D, 0.0D, 48, -1.0D));
    }

    @Test
    void defaultSharedBroadcastThresholdIsTwoAfterWaveOptimization() {
        assertEquals(2, new GoldLeafConfig().network.entityTrackerSharedBroadcastThreshold);
    }

    @Test
    void spatialGridHelpersFailClosedAndClearCleanly() {
        final TrackerChunkViewerCache cache = new TrackerChunkViewerCache();
        assertFalse(cache.isSpatialGridActive());
        assertTrue(cache.allSeenBitsInEligibleTable(null, 0));
        assertFalse(cache.allSeenBitsInEligibleTable(null, 1));
        assertFalse(cache.allSeenBitsInEligibleTable(new long[] {1L}, 1));

        cache.recordSpatialScan();
        assertEquals(1L, cache.totalSpatialScans());
        final long[] scratch = cache.acquireZeroedScratchInRangeBits();
        for (final long w : scratch) {
            assertEquals(0L, w);
        }
        cache.clear();
        assertFalse(cache.isSpatialGridActive());
        cache.resetForPool();
        assertFalse(cache.isSpatialGridActive());
    }

    @Test
    void denseBroadcastTableFailsClosedWhenUnpopulatedOrMissingViewerSlot() {
        final SharedBroadcastPacketEncoder encoder = SharedBroadcastPacketEncoder.createDefault();
        final ChunkMap.VersionedSeenBySet seenBy = new ChunkMap.VersionedSeenBySet();
        final ServerPlayer p1 = mock(ServerPlayer.class);
        final ServerPlayerConnection conn1 = mock(ServerPlayerConnection.class);
        Mockito.when(conn1.getPlayer()).thenReturn(p1);
        Mockito.when(p1.goldleaf$getOrAssignTrackerDenseSlot()).thenReturn(3);
        seenBy.add(conn1);

        encoder.beginTrackerTickBatch();
        try {
            // Unpopulated dense table must fail closed (S-004).
            SharedBroadcastPacketEncoder.refreshLocalPlayersForBatch(List.of());
            assertFalse(SharedBroadcastPacketEncoder.canUseDenseBroadcastTableForCurrentBatch(seenBy, seenBy.size()));
            SharedBroadcastPacketEncoder.setParallelDeferEnabled(true);
            SharedBroadcastPacketEncoder.setParallelDeferEnabled(false);
        } finally {
            encoder.endTrackerTickBatch();
        }
    }

    @Test
    void trackerFanOutScratchRecordsAndResetsPerEntityVisibilityDeltas() {
        final io.papermc.paper.threadedregions.spi.TrackerFanOutScratch scratch =
            new io.papermc.paper.threadedregions.spi.TrackerFanOutScratch();
        scratch.ensureDeltaCapacity(16);
        scratch.clearEntityDelta(3);
        for (int s = 0; s < 12; s++) {
            scratch.recordAddSlot(3, s * 2);
        }
        scratch.recordRemoveSlot(3, 99);
        assertEquals(12, scratch.addCount(3));
        assertEquals(22, scratch.addSlotsRow(3)[11]);
        assertEquals(1, scratch.removeCount(3));
        assertEquals(99, scratch.removeSlotsRow(3)[0]);

        scratch.clearEntityDelta(3);
        assertEquals(0, scratch.addCount(3));
        assertEquals(0, scratch.removeCount(3));

        scratch.reset();
        scratch.ensureDeltaCapacity(4);
        assertEquals(0, scratch.addCount(0));
        assertEquals(0, scratch.removeCount(0));
    }
}
