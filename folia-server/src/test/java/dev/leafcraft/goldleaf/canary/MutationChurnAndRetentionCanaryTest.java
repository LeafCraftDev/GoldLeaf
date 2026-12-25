package dev.leafcraft.goldleaf.canary;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.compat.CausalTicket;
import dev.leafcraft.goldleaf.compat.CompatWaitForGraph;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.lod.GoldLeafLodService;
import dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodec;
import dev.leafcraft.goldleaf.network.CompressedWireSliceCache;
import dev.leafcraft.goldleaf.sharding.CrowdOffloadCoordinator;
import dev.leafcraft.goldleaf.storage.VramChunkTierCache;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.RawChunkFrameSnapshot;
import io.netty.buffer.PooledByteBufAllocator;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic {@code @Tag("Canary")} soak and retention suite proving bounded heap footprints
 * ({@code S-002}) and data coherency ({@code S-004}) under sustained high-cardinality mutation
 * churn across wire-slice caching, VRAM slab rings, LOD epochs/invalidations, crowd offload
 * hysteresis, and compat wait-for-graph registrations.
 *
 * @governedBy goldleaf-ADR-044, goldleaf-ADR-045, goldleaf-ADR-052, goldleaf-ADR-053
 * @trace S-002, S-004, S-005
 */
@Tag("Canary")
final class MutationChurnAndRetentionCanaryTest {

    private static final long REG_HASH = 0x55AA_1234_9988_7766L;

    @Test
    void wireSlice100kSupersessionsOn2ChunksKeepEvictionQueueEqualToActiveEntries() {
        final byte[] payload = new byte[256];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        try (CompressedWireSliceCache cache = new CompressedWireSliceCache(
            PooledByteBufAllocator.DEFAULT, 16, 4L * 1024L * 1024L, 4, true
        )) {
            for (long epoch = 1L; epoch <= 50_000L; epoch++) {
                cache.putEncodedSections(
                    new CompressedWireSliceCache.SliceKey("minecraft:overworld", 0, 0, epoch),
                    payload,
                    false
                );
                cache.putEncodedSections(
                    new CompressedWireSliceCache.SliceKey("minecraft:overworld", 1, 0, epoch),
                    payload,
                    false
                );
            }
            assertEquals(2, cache.activeEntries());
            assertEquals(2, cache.evictionQueueSize(), "100,000 supersessions must leave zero orphaned FIFO nodes");
            assertEquals(0L, cache.evictions());
            assertEquals(cache.ownedBufAcquires(), cache.ownedBufReleases());
        }
    }

    @Test
    void vram10kUniqueChunksThrough16KiBRingBoundHostIndexAndPreserveEntriesOnStalledWrap() throws Exception {
        final InMemoryVramBackend backend = new InMemoryVramBackend(2);
        final int[] dict = new int[] {0, 1};
        try (VramChunkTierCache cache = new VramChunkTierCache(backend, 8 * 1024, 4 * 1024, 1)) {
            for (int i = 0; i < 10_000; i++) {
                final long tok = cache.beginWrite("minecraft:overworld", i, 0);
                cache.commitWrite(
                    tok,
                    "minecraft:overworld",
                    i,
                    0,
                    sampleFrame(i, 1280, dict),
                    sampleMeta(i, 0, i)
                );
            }
            assertTrue(cache.slabRotations() > 1_000L, "Expected >1,000 slab wraps across 10k chunks, got " + cache.slabRotations());
            assertTrue(
                cache.cachedEntryCount() <= 16,
                "indexByWorld must remain bounded to active slabs, got " + cache.cachedEntryCount()
            );
            assertEquals(0, cache.activeWriteFenceCount(), "Completed writes must leak zero activeWriteFences");
        }

        // Stalled-read (> 2 ms) wrap onto slab 0 must abort without bumping generation or losing valid entries
        final InMemoryVramBackend stallBackend = new InMemoryVramBackend(2);
        try (VramChunkTierCache cache = new VramChunkTierCache(stallBackend, 8 * 1024, 4 * 1024, 1)) {
            for (int i = 0; i < 4; i++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", i, 0, sampleFrame(i, 1800, dict), sampleMeta(i, 0, i)));
            }
            assertEquals(0L, cache.slabRotations(), "First 4 entries must fit in slab 0");
            for (int i = 4; i < 8; i++) {
                assertTrue(cache.putCleanFrame("minecraft:overworld", i, 0, sampleFrame(i, 1800, dict), sampleMeta(i, 0, i)));
            }
            assertEquals(1L, cache.slabRotations(), "Next 4 entries must fill slab 1");

            final CountDownLatch readEntered = new CountDownLatch(1);
            final CountDownLatch releaseRead = new CountDownLatch(1);
            stallBackend.handles.get(0).onReadHook.set(() -> {
                readEntered.countDown();
                try {
                    releaseRead.await(5L, TimeUnit.SECONDS);
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });

            final AtomicReference<VramChunkTierCache.VramCachedChunk> readOut = new AtomicReference<>();
            final Thread reader = new Thread(() -> readOut.set(cache.tryRead("minecraft:overworld", 0, 0)));
            reader.start();
            assertTrue(readEntered.await(5L, TimeUnit.SECONDS));

            assertFalse(cache.putCleanFrame("minecraft:overworld", 8, 0, sampleFrame(8, 1800, dict), sampleMeta(8, 0, 8L)));
            assertEquals(1L, cache.slabRotations());

            stallBackend.handles.get(0).onReadHook.set(null);
            releaseRead.countDown();
            reader.join(5_000L);
            assertNotNull(readOut.get());

            for (int i = 0; i < 4; i++) {
                assertNotNull(cache.tryRead("minecraft:overworld", i, 0), "Valid slab 0 entry (" + i + ",0) must survive aborted wrap");
            }
        }
    }

    @Test
    void lod262kEpochRolloverAnd700ChunkInvalidationBurstPreserveCoherency() throws Exception {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.syncOnLoadEnabled = true;
        cfg.realtimeUpdatesEnabled = true;

        final CanaryLodBackend backend = new CanaryLodBackend();
        final long key00 = CoordinateUtils.getChunkKey(0, 0);
        backend.presence.put(key00, LcaRegionFileStorage.PresenceState.PRESENT);
        final AtomicLong clock = new AtomicLong(10_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD | GoldLeafLodWireCodec.CAP_REALTIME_DELTA,
                64, 32, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload initialCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(initialCfg);

            // 1. 262,145+ chunk rollover must never reset (0,0) back into historical epoch collision
            service.onChunkMutated("minecraft:overworld", key00);
            service.onChunkMutated("minecraft:overworld", key00);
            final long epochBefore = service.currentEpoch("minecraft:overworld", key00);
            for (int i = 1; i <= 262_145; i++) {
                service.onChunkMutated("minecraft:overworld", CoordinateUtils.getChunkKey(2000 + (i & 1023), 2000 + (i >>> 10)));
            }
            service.onChunkMutated("minecraft:overworld", key00);
            service.onChunkMutated("minecraft:overworld", key00);
            assertTrue(service.currentEpoch("minecraft:overworld", key00) > epochBefore);

            backend.sentPayloads.clear();
            backend.dataLatch = new CountDownLatch(1);
            assertTrue(service.handleIncomingPayload(
                playerId,
                GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
                    initialCfg.sessionGen(),
                    List.of(new GoldLeafLodWireCodec.ChunkRequestEntry(0, 0, (byte) 0, epochBefore))
                ))
            ));
            assertEquals(0L, service.totalUnchangedSkips());
            assertTrue(backend.dataLatch.await(5L, TimeUnit.SECONDS));

            // 2. 700-chunk in-radius invalidation burst overflows 512 queue and emits OP_SESSION_CONFIG resync
            backend.sentPayloads.clear();
            for (int i = 0; i < 700; i++) {
                final int cx = (i % 30) - 15;
                final int cz = (i / 30) - 15;
                service.onChunkMutated("minecraft:overworld", CoordinateUtils.getChunkKey(cx, cz));
            }
            service.onPlayerTick(playerId);

            GoldLeafLodWireCodec.SessionConfigPayload resyncCfg = null;
            for (final byte[] wire : backend.sentPayloads) {
                if (GoldLeafLodWireCodec.peekOpcode(wire) == GoldLeafLodWireCodec.OP_SESSION_CONFIG) {
                    resyncCfg = GoldLeafLodWireCodec.decodeSessionConfig(wire);
                }
            }
            assertNotNull(resyncCfg, "700-chunk burst must emit OP_SESSION_CONFIG resync");
            assertTrue(resyncCfg.sessionGen() > initialCfg.sessionGen());
            assertEquals(1L, service.totalInvalidationOverflows());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void offload20kIdleSectionsAnd5kAbandonedWfgRegistrationsStayStrictlyBounded() {
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
        for (int i = 0; i < 20_000; i++) {
            assertEquals(
                CrowdOffloadCoordinator.HysteresisAction.NONE,
                coordinator.evaluateSectionHysteresis(
                    new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", i, 0),
                    4, 12.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 1_000L + i
                )
            );
        }
        assertEquals(0, coordinator.trackedHysteresisWindowCount(), "20,000 idle sections must retain 0 hysteresis windows");

        for (int i = 0; i < 10_000; i++) {
            coordinator.evaluateSectionHysteresis(
                new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", i, 1),
                95, 44.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 50_000L + i
            );
        }
        assertTrue(coordinator.trackedHysteresisWindowCount() <= CrowdOffloadCoordinator.MAX_HYSTERESIS_WINDOWS);

        final CompatWaitForGraph wfg = new CompatWaitForGraph();
        for (int i = 1; i <= 5_000; i++) {
            wfg.registerChainTicket(new CausalTicket(100_000L + i, 1L, 0L, 100_000L + i, 1, "abandoned:" + i));
        }
        assertTrue(wfg.trackedChainCount() <= CompatWaitForGraph.MAX_TRACKED_CHAINS);
    }

    private static RawChunkFrameSnapshot sampleFrame(final int seed, final int payloadLen, final int[] dict) {
        final byte[] bytes = new byte[payloadLen];
        for (int i = 0; i < payloadLen; i++) {
            bytes[i] = (byte) ((seed * 31 + i) & 0xFF);
        }
        return new RawChunkFrameSnapshot(bytes, 4189, -4, 24, payloadLen, dict);
    }

    private static LcaDecodedChunkMeta sampleMeta(final int cx, final int cz, final long tick) {
        return new LcaDecodedChunkMeta(
            4325,
            cx,
            cz,
            -4,
            "minecraft:full",
            tick,
            0L,
            0x03,
            1,
            2,
            List.of("minecraft:plains"),
            new int[] {0},
            new String[0],
            new long[0][],
            new LcaDecodedChunkMeta.DecodedSectionMeta[0],
            new byte[0]
        );
    }

    private static final class InMemorySlabHandle implements VramChunkTierCache.VramSlabHandle {
        private final byte[] mem;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicReference<Runnable> onReadHook = new AtomicReference<>();

        InMemorySlabHandle(final int sizeBytes) {
            this.mem = new byte[sizeBytes];
        }

        @Override
        public int sizeBytes() {
            return this.mem.length;
        }

        @Override
        public boolean writeSlice(final int vramOffset, final ByteBuffer srcDirectBuf, final int srcOffset, final int length) {
            if (this.closed.get() || !srcDirectBuf.isDirect() || vramOffset < 0 || length <= 0 || vramOffset > this.mem.length - length) {
                return false;
            }
            final ByteBuffer dup = srcDirectBuf.duplicate();
            dup.position(srcOffset);
            dup.get(this.mem, vramOffset, length);
            return true;
        }

        @Override
        public boolean readSlice(final int vramOffset, final ByteBuffer dstDirectBuf, final int dstOffset, final int length) {
            final Runnable hook = this.onReadHook.get();
            if (hook != null) {
                hook.run();
            }
            if (this.closed.get() || !dstDirectBuf.isDirect() || vramOffset < 0 || length <= 0 || vramOffset > this.mem.length - length) {
                return false;
            }
            final ByteBuffer dup = dstDirectBuf.duplicate();
            dup.position(dstOffset);
            dup.put(this.mem, vramOffset, length);
            return true;
        }

        @Override
        public void close() {
            this.closed.set(true);
        }
    }

    private static final class InMemoryVramBackend implements VramChunkTierCache.VramSlabBackend {
        private final int maxSlabs;
        private final AtomicInteger allocated = new AtomicInteger(0);
        final List<InMemorySlabHandle> handles = new ArrayList<>();

        InMemoryVramBackend(final int maxSlabs) {
            this.maxSlabs = maxSlabs;
        }

        @Override
        public boolean isDiscreteGpuAvailable() {
            return true;
        }

        @Override
        public long deviceGlobalMemBytes() {
            return 64L * 1024L * 1024L;
        }

        @Override
        public VramChunkTierCache.@Nullable VramSlabHandle allocateSlab(final int slabBytes) {
            if (this.allocated.get() >= this.maxSlabs) {
                return null;
            }
            this.allocated.incrementAndGet();
            final InMemorySlabHandle handle = new InMemorySlabHandle(slabBytes);
            this.handles.add(handle);
            return handle;
        }
    }

    private static final class CanaryLodBackend implements GoldLeafLodService.SupplyBackend {
        final CopyOnWriteArrayList<byte[]> sentPayloads = new CopyOnWriteArrayList<>();
        final Map<Long, LcaRegionFileStorage.PresenceState> presence = new ConcurrentHashMap<>();
        volatile CountDownLatch dataLatch = new CountDownLatch(0);

        @Override
        public GoldLeafLodService.PlayerViewContext resolvePlayerContext(final UUID playerId) {
            return new GoldLeafLodService.PlayerViewContext(
                "minecraft:overworld", 0, 0, -4, 19, -5, 26, true, false, REG_HASH
            );
        }

        @Override
        public boolean sendPayload(final UUID playerId, final String channelId, final byte[] payload) {
            this.sentPayloads.add(payload);
            if (GoldLeafLodWireCodec.peekOpcode(payload) == GoldLeafLodWireCodec.OP_CHUNK_DATA) {
                this.dataLatch.countDown();
            }
            return true;
        }

        @Override
        public LcaRegionFileStorage.PresenceState checkPresenceNonBlocking(final String dim, final int cx, final int cz) {
            return this.presence.getOrDefault(CoordinateUtils.getChunkKey(cx, cz), LcaRegionFileStorage.PresenceState.ABSENT);
        }

        @Override
        public boolean isWithinWorldBorder(final UUID playerId, final int cx, final int cz) {
            return Math.abs(cx) <= 500 && Math.abs(cz) <= 500;
        }

        @Override
        public GoldLeafLodWireCodec.@Nullable ChunkDataFrame readAndEncodeOffTick(
            final String dim, final long sessionGen, final int cx, final int cz, final long epoch,
            final byte format, final byte detailHint, final boolean surfaceOnly,
            final GoldLeafLodService.PlayerViewContext ctx
        ) {
            return new GoldLeafLodWireCodec.ChunkDataFrame(
                sessionGen, cx, cz, epoch, format, GoldLeafLodWireCodec.DATA_FLAG_HAS_SKYLIGHT, -4,
                List.of("minecraft:plains"),
                List.of(new GoldLeafLodWireCodec.SectionLodPayload(
                    4, GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR, 0, null,
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(0),
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15, null,
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO, null
                ))
            );
        }

        @Override
        public boolean scheduleDistantGeneration(
            final UUID playerId, final String dim, final long sessionGen, final int cx, final int cz,
            final long epoch, final byte format, final boolean surfaceOnly, final boolean hasSkyLight,
            final Consumer<GoldLeafLodWireCodec.@Nullable ChunkDataFrame> onCompleted
        ) {
            onCompleted.accept(null);
            return true;
        }

        @Override
        public double heapUsedRatio() {
            return 0.25D;
        }
    }
}
