package dev.leafcraft.goldleaf.lod;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral tests for {@link GoldLeafLodService} ({@code goldleaf-ADR-052}): handshake
 * negotiation, zero-copy off-tick delivery, {@code sync-on-load} {@code STATUS_UNCHANGED} skip,
 * radius/rate caps, bounded distant generation queueing, lock-free {@code onChunkMutated}
 * real-time {@code OP_CHUNK_INVALIDATE} fan-out, and disconnect cleanup ({@code S-002}, {@code S-004}).
 *
 * @governedBy goldleaf-ADR-052
 * @trace S-002, S-004, S-005
 */
class GoldLeafLodServiceTest {

    private static final long REG_HASH = 0x55AA_1234_9988_7766L;

    private static final class StubBackend implements GoldLeafLodService.SupplyBackend {
        final CopyOnWriteArrayList<byte[]> sentPayloads = new CopyOnWriteArrayList<>();
        final Map<Long, LcaRegionFileStorage.PresenceState> presence = new ConcurrentHashMap<>();
        final java.util.Set<Long> unlitChunks = ConcurrentHashMap.newKeySet();
        final CopyOnWriteArrayList<Long> distantGenRequested = new CopyOnWriteArrayList<>();
        volatile CountDownLatch dataLatch = new CountDownLatch(0);
        volatile CountDownLatch statusLatch = new CountDownLatch(0);
        volatile double heapRatio = 0.25D;

        @Override
        public GoldLeafLodService.PlayerViewContext resolvePlayerContext(final UUID playerId) {
            return new GoldLeafLodService.PlayerViewContext(
                "minecraft:overworld", 0, 0, -4, 19, -5, 26, true, false, REG_HASH
            );
        }

        @Override
        public boolean sendPayload(final UUID playerId, final String channelId, final byte[] payload) {
            this.sentPayloads.add(payload);
            final byte op = GoldLeafLodWireCodec.peekOpcode(payload);
            if (op == GoldLeafLodWireCodec.OP_CHUNK_DATA) {
                this.dataLatch.countDown();
            } else if (op == GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH) {
                this.statusLatch.countDown();
            }
            return true;
        }

        @Override
        public LcaRegionFileStorage.PresenceState checkPresenceNonBlocking(
            final String dimensionKey,
            final int chunkX,
            final int chunkZ
        ) {
            return this.presence.getOrDefault(
                CoordinateUtils.getChunkKey(chunkX, chunkZ),
                LcaRegionFileStorage.PresenceState.ABSENT
            );
        }

        @Override
        public boolean isWithinWorldBorder(final UUID playerId, final int chunkX, final int chunkZ) {
            return Math.abs(chunkX) <= 500 && Math.abs(chunkZ) <= 500;
        }

        @Override
        public GoldLeafLodWireCodec.@Nullable ChunkDataFrame readAndEncodeOffTick(
            final String dimensionKey,
            final long sessionGen,
            final int chunkX,
            final int chunkZ,
            final long epoch,
            final byte format,
            final byte detailHint,
            final boolean surfaceOnly,
            final GoldLeafLodService.PlayerViewContext ctx
        ) {
            if (this.unlitChunks.contains(CoordinateUtils.getChunkKey(chunkX, chunkZ))) {
                return null;
            }
            return new GoldLeafLodWireCodec.ChunkDataFrame(
                sessionGen, chunkX, chunkZ, epoch, format,
                GoldLeafLodWireCodec.DATA_FLAG_HAS_SKYLIGHT, -4,
                List.of("minecraft:plains"),
                List.of(new GoldLeafLodWireCodec.SectionLodPayload(
                    4,
                    GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME,
                    0,
                    new byte[] {0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x00, 0x01},
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(0),
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15,
                    null,
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO,
                    null
                ))
            );
        }

        @Override
        public boolean scheduleDistantGeneration(
            final UUID playerId,
            final String dimensionKey,
            final long sessionGen,
            final int chunkX,
            final int chunkZ,
            final long epoch,
            final byte format,
            final boolean surfaceOnly,
            final boolean hasSkyLight,
            final Consumer<GoldLeafLodWireCodec.@Nullable ChunkDataFrame> onCompleted
        ) {
            this.distantGenRequested.add(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            onCompleted.accept(new GoldLeafLodWireCodec.ChunkDataFrame(
                sessionGen, chunkX, chunkZ, epoch, format,
                (byte) (GoldLeafLodWireCodec.DATA_FLAG_HAS_SKYLIGHT | GoldLeafLodWireCodec.DATA_FLAG_DISTANT_GENERATED),
                -4,
                List.of("minecraft:plains"),
                List.of(new GoldLeafLodWireCodec.SectionLodPayload(
                    4, GoldLeafLodWireCodec.BLOCK_KIND_EMPTY_AIR, 0, null,
                    GoldLeafLodWireCodec.SectionBiomePayload.uniform(0),
                    GoldLeafLodWireCodec.LIGHT_KIND_FULL_15, null,
                    GoldLeafLodWireCodec.LIGHT_KIND_EMPTY_ZERO, null
                ))
            ));
            return true;
        }

        @Override
        public double heapUsedRatio() {
            return this.heapRatio;
        }
    }

    @Test
    void fullLifecycleHandshakeStreamingSyncSkipDistantGenAndInvalidation() throws Exception {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.distantGenEnabled = true;
        cfg.distantGenMaxPerSecondPerPlayer = 2;
        cfg.distantGenMaxInflightGlobal = 4;

        final StubBackend backend = new StubBackend();
        backend.presence.put(CoordinateUtils.getChunkKey(10, 10), LcaRegionFileStorage.PresenceState.PRESENT);
        backend.presence.put(CoordinateUtils.getChunkKey(20, 20), LcaRegionFileStorage.PresenceState.PRESENT);

        final AtomicLong clockMs = new AtomicLong(10_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clockMs::get);
        final UUID playerId = UUID.randomUUID();
        try {
            // Zero active sessions -> onChunkMutated is a no-op
            assertFalse(service.hasActiveSessions());
            service.onChunkMutated("minecraft:overworld", CoordinateUtils.getChunkKey(10, 10));
            assertEquals(1L, service.currentEpoch("minecraft:overworld", CoordinateUtils.getChunkKey(10, 10)));

            // 1. Handshake negotiation
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW
                    | GoldLeafLodWireCodec.CAP_REALTIME_DELTA
                    | GoldLeafLodWireCodec.CAP_DISTANT_GEN
                    | GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD
                    | GoldLeafLodWireCodec.CAP_CLIENT_VOXY
                    | GoldLeafLodWireCodec.CAP_CLIENT_DH,
                128,
                32,
                REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            assertTrue(service.hasActiveSessions());
            assertEquals(1, backend.sentPayloads.size());
            final GoldLeafLodWireCodec.SessionConfigPayload sessionCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(sessionCfg);
            assertEquals(GoldLeafLodWireCodec.FORMAT_LCA_V3_RAW, sessionCfg.preferredFormat());
            assertEquals(64, sessionCfg.maxRadiusChunks()); // clamped to server maxRadiusChunks
            assertTrue(sessionCfg.distantGenAllowed());
            assertTrue(sessionCfg.realtimeUpdatesEnabled());
            final long gen = sessionCfg.sessionGen();

            // 2. Request batch: (10,10) present coarse, (20,20) unchanged epoch=1, (30,30) absent -> distant gen, (99,99) OOB
            backend.sentPayloads.clear();
            backend.dataLatch = new CountDownLatch(2);
            final byte[] reqBatch = GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
                gen,
                List.of(
                    new GoldLeafLodWireCodec.ChunkRequestEntry(10, 10, (byte) 2, 0L),
                    new GoldLeafLodWireCodec.ChunkRequestEntry(20, 20, (byte) 0, 1L),
                    new GoldLeafLodWireCodec.ChunkRequestEntry(30, 30, (byte) 0, 0L),
                    new GoldLeafLodWireCodec.ChunkRequestEntry(99, 99, (byte) 0, 0L)
                )
            ));
            assertTrue(service.handleIncomingPayload(playerId, reqBatch));
            assertTrue(backend.dataLatch.await(5, TimeUnit.SECONDS));
            // backend.sendPayload() decrements dataLatch just before the worker increments totalChunksStreamed.
            final long counterDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (service.totalChunksStreamed() < 2L && System.nanoTime() < counterDeadline) {
                Thread.onSpinWait();
            }

            assertEquals(1L, service.totalUnchangedSkips());
            assertEquals(1L, service.totalDistantGenQueued());
            assertEquals(2L, service.totalChunksStreamed());
            assertEquals(1, backend.distantGenRequested.size());

            // Verify raw .lca v3 section frame was streamed for (10,10)
            boolean sawRawLcaSection = false;
            boolean sawStatusUnchanged = false;
            boolean sawStatusOob = false;
            boolean sawStatusQueued = false;
            for (final byte[] wire : backend.sentPayloads) {
                final byte op = GoldLeafLodWireCodec.peekOpcode(wire);
                if (op == GoldLeafLodWireCodec.OP_CHUNK_DATA) {
                    final GoldLeafLodWireCodec.ChunkDataFrame df = GoldLeafLodWireCodec.decodeChunkData(wire);
                    assertNotNull(df);
                    if (df.chunkX() == 10 && df.chunkZ() == 10) {
                        assertEquals(GoldLeafLodWireCodec.BLOCK_KIND_LCA_V3_FRAME, df.sections().get(0).blockKind());
                        sawRawLcaSection = true;
                    }
                } else if (op == GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH) {
                    final GoldLeafLodWireCodec.ChunkStatusBatch sb = GoldLeafLodWireCodec.decodeStatusBatch(wire);
                    assertNotNull(sb);
                    for (final GoldLeafLodWireCodec.ChunkStatusEntry e : sb.entries()) {
                        if (e.chunkX() == 20 && e.status() == GoldLeafLodWireCodec.STATUS_UNCHANGED) {
                            sawStatusUnchanged = true;
                        }
                        if (e.chunkX() == 99 && e.status() == GoldLeafLodWireCodec.STATUS_OUT_OF_BOUNDS) {
                            sawStatusOob = true;
                        }
                        if (e.chunkX() == 30 && e.status() == GoldLeafLodWireCodec.STATUS_QUEUED_GEN) {
                            sawStatusQueued = true;
                        }
                    }
                }
            }
            assertTrue(sawRawLcaSection);
            assertTrue(sawStatusUnchanged);
            assertTrue(sawStatusOob);
            assertTrue(sawStatusQueued);

            // 3. Real-time mutation invalidation coalescing
            backend.sentPayloads.clear();
            final long key = CoordinateUtils.getChunkKey(10, 10);
            service.onChunkMutated("minecraft:overworld", key);
            service.onChunkMutated("minecraft:overworld", key); // coalesced into one entry with latest epoch
            service.onChunkMutated("minecraft:overworld", CoordinateUtils.getChunkKey(120, 120)); // outside radius -> ignored
            service.onPlayerTick(playerId);

            assertEquals(1, backend.sentPayloads.size());
            final GoldLeafLodWireCodec.ChunkInvalidateBatch inv =
                GoldLeafLodWireCodec.decodeInvalidateBatch(backend.sentPayloads.get(0));
            assertNotNull(inv);
            assertEquals(1, inv.entries().size());
            assertEquals(10, inv.entries().get(0).chunkX());
            assertEquals(3L, inv.entries().get(0).serverEpoch());
            assertEquals(1L, service.totalInvalidationsSent());

            // 4. Cancel bumps sessionGen, disconnect evicts session cleanly (S-002)
            assertTrue(service.handleIncomingPayload(
                playerId, GoldLeafLodWireCodec.encodeCancelRequests(new GoldLeafLodWireCodec.CancelRequestsPayload(gen + 1))
            ));
            assertTrue(service.getSession(playerId).currentSessionGen() > gen);
            service.onPlayerQuit(playerId);
            assertNull(service.getSession(playerId));
            assertFalse(service.hasActiveSessions());
            assertEquals(0, service.globalInFlight());
            assertEquals(0, service.globalDistantGenInFlight());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void configLodValidationFailsClosedOnOutOfBoundsValues() throws Exception {
        final GoldLeafConfig valid = GoldLeafConfig.defaults();
        valid.validate();
        assertFalse(valid.lod.enabled);

        final GoldLeafConfig badRadius = GoldLeafConfig.defaults();
        badRadius.lod.maxRadiusChunks = 4;
        org.junit.jupiter.api.Assertions.assertThrows(
            org.spongepowered.configurate.ConfigurateException.class,
            badRadius::validate
        );

        final GoldLeafConfig badWorkers = GoldLeafConfig.defaults();
        badWorkers.lod.workers = 0;
        org.junit.jupiter.api.Assertions.assertThrows(
            org.spongepowered.configurate.ConfigurateException.class,
            badWorkers::validate
        );

        final GoldLeafConfig highGpu = GoldLeafConfig.defaults();
        highGpu.lod.maxInflightPerPlayer = 512;
        highGpu.lod.distantGenMaxPerSecondPerPlayer = 512;
        highGpu.lod.distantGenMaxInflightGlobal = 512;
        highGpu.validate();

        final GoldLeafConfig badDistantGen = GoldLeafConfig.defaults();
        badDistantGen.lod.distantGenMaxInflightGlobal = 2048;
        org.junit.jupiter.api.Assertions.assertThrows(
            org.spongepowered.configurate.ConfigurateException.class,
            badDistantGen::validate
        );
    }

    @Test
    void smoothTokenBucketRefillsSubSecondWithoutFullSecondStall() throws Exception {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.distantGenEnabled = true;
        cfg.distantGenMaxPerSecondPerPlayer = 10;
        cfg.distantGenMaxInflightGlobal = 32;

        final StubBackend backend = new StubBackend();
        final AtomicLong clock = new AtomicLong(5_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_DISTANT_GEN,
                64, 64, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload sessionCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(sessionCfg);

            // Exhaust all 10 initial tokens at t=0ms
            backend.sentPayloads.clear();
            final List<GoldLeafLodWireCodec.ChunkRequestEntry> first10 = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                first10.add(new GoldLeafLodWireCodec.ChunkRequestEntry(20 + i, 20, (byte) 0, 0L));
            }
            assertTrue(service.handleIncomingPayload(
                playerId,
                GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(sessionCfg.sessionGen(), first10))
            ));
            assertEquals(10L, service.totalDistantGenQueued());

            // Advance by 250ms -> smooth refill grants 2 tokens (no 1-second cliff!)
            clock.addAndGet(250L);
            final List<GoldLeafLodWireCodec.ChunkRequestEntry> next4 = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                next4.add(new GoldLeafLodWireCodec.ChunkRequestEntry(40 + i, 20, (byte) 0, 0L));
            }
            assertTrue(service.handleIncomingPayload(
                playerId,
                GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(sessionCfg.sessionGen(), next4))
            ));
            assertEquals(12L, service.totalDistantGenQueued(), "250ms at 10/s must refill 2 tokens smoothly");
            assertEquals(2L, service.totalRateLimited());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void partialUnlitPresentChunkPromotesToDistantGenWhenAllowed() throws Exception {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.distantGenEnabled = true;

        final StubBackend backend = new StubBackend();
        final long partialKey = CoordinateUtils.getChunkKey(14, 14);
        backend.presence.put(partialKey, LcaRegionFileStorage.PresenceState.PRESENT);
        backend.unlitChunks.add(partialKey);

        final AtomicLong clock = new AtomicLong(2_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_DISTANT_GEN | GoldLeafLodWireCodec.CAP_CLIENT_VOXY,
                64, 32, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload sessionCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(sessionCfg);

            backend.sentPayloads.clear();
            backend.dataLatch = new CountDownLatch(1);
            backend.statusLatch = new CountDownLatch(1);
            final byte[] req = GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
                sessionCfg.sessionGen(),
                List.of(new GoldLeafLodWireCodec.ChunkRequestEntry(14, 14, (byte) 0, 0L))
            ));
            assertTrue(service.handleIncomingPayload(playerId, req));
            assertTrue(backend.dataLatch.await(5, TimeUnit.SECONDS));
            assertTrue(backend.statusLatch.await(5, TimeUnit.SECONDS));

            assertEquals(1, backend.distantGenRequested.size());
            assertEquals(partialKey, backend.distantGenRequested.get(0));
            assertEquals(1L, service.totalDistantGenQueued());
            assertEquals(1L, service.totalChunksStreamed());
            boolean sawQueued = false;
            boolean sawUnlitSkipped = false;
            for (final byte[] wire : backend.sentPayloads) {
                if (GoldLeafLodWireCodec.peekOpcode(wire) == GoldLeafLodWireCodec.OP_CHUNK_STATUS_BATCH) {
                    final GoldLeafLodWireCodec.ChunkStatusBatch sb = GoldLeafLodWireCodec.decodeStatusBatch(wire);
                    assertNotNull(sb);
                    for (final GoldLeafLodWireCodec.ChunkStatusEntry e : sb.entries()) {
                        if (e.status() == GoldLeafLodWireCodec.STATUS_QUEUED_GEN) {
                            sawQueued = true;
                        }
                        if (e.status() == GoldLeafLodWireCodec.STATUS_UNLIT_SKIPPED) {
                            sawUnlitSkipped = true;
                        }
                    }
                }
            }
            assertTrue(sawQueued, "Partial/unlit .lca chunk must promote to distant gen when enabled");
            assertFalse(sawUnlitSkipped, "Must not permanently emit STATUS_UNLIT_SKIPPED when distantGenAllowed=true");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void chunkEpochsRemainStrictlyMonotonicAcrossRolloverBoundaryWithoutFalseUnchangedSkips() throws Exception {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.syncOnLoadEnabled = true;
        cfg.realtimeUpdatesEnabled = true;

        final StubBackend backend = new StubBackend();
        final long key00 = CoordinateUtils.getChunkKey(0, 0);
        backend.presence.put(key00, LcaRegionFileStorage.PresenceState.PRESENT);
        final AtomicLong clock = new AtomicLong(3_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD | GoldLeafLodWireCodec.CAP_REALTIME_DELTA,
                64, 32, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload sessionCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(sessionCfg);

            // Mutate (0, 0) twice -> client caches epochBefore (3L)
            service.onChunkMutated("minecraft:overworld", key00);
            service.onChunkMutated("minecraft:overworld", key00);
            final long epochBefore = service.currentEpoch("minecraft:overworld", key00);
            assertTrue(epochBefore > 1L);

            // Mutate 262,145 distinct chunks to cross MAX_EPOCH_ENTRIES_PER_DIM rollover boundary
            for (int i = 1; i <= 262_145; i++) {
                service.onChunkMutated("minecraft:overworld", CoordinateUtils.getChunkKey(1000 + (i & 1023), 1000 + (i >>> 10)));
            }

            // Mutate (0, 0) twice more -> epoch MUST stay strictly > epochBefore
            service.onChunkMutated("minecraft:overworld", key00);
            service.onChunkMutated("minecraft:overworld", key00);
            final long epochAfter = service.currentEpoch("minecraft:overworld", key00);
            assertTrue(
                epochAfter > epochBefore,
                "Post-rollover epoch must exceed historical epochBefore=" + epochBefore + ", got " + epochAfter
            );

            backend.sentPayloads.clear();
            backend.dataLatch = new CountDownLatch(1);
            final byte[] req = GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
                sessionCfg.sessionGen(),
                List.of(new GoldLeafLodWireCodec.ChunkRequestEntry(0, 0, (byte) 0, epochBefore))
            ));
            assertTrue(service.handleIncomingPayload(playerId, req));
            assertEquals(0L, service.totalUnchangedSkips(), "Historical pre-rollover epoch must never trigger false STATUS_UNCHANGED");
            assertTrue(backend.dataLatch.await(5, TimeUnit.SECONDS), "Mutated chunk must stream fresh LOD data");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void invalidationQueueOverflowTriggersSessionConfigResync() {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.realtimeUpdatesEnabled = true;

        final StubBackend backend = new StubBackend();
        final AtomicLong clock = new AtomicLong(4_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_REALTIME_DELTA,
                64, 32, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload initialCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(initialCfg);

            backend.sentPayloads.clear();
            // Mutate 700 distinct chunks inside radius 64 (> MAX_PENDING_INVALIDATIONS_PER_PLAYER = 512)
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
            assertNotNull(resyncCfg, "Overflowing 512 pending invalidations must trigger OP_SESSION_CONFIG full resync");
            assertTrue(
                resyncCfg.sessionGen() > initialCfg.sessionGen(),
                "Resync OP_SESSION_CONFIG must carry bumped sessionGen"
            );
            assertEquals(1L, service.totalInvalidationOverflows(), "Overflow telemetry must record the burst once");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void unchangedEpochSkipsStreamingAndDisconnectCancelAndDimensionUnloadCleanState() {
        final GoldLeafConfig.Lod cfg = new GoldLeafConfig.Lod();
        cfg.enabled = true;
        cfg.maxRadiusChunks = 64;
        cfg.workers = 2;
        cfg.syncOnLoadEnabled = true;
        cfg.realtimeUpdatesEnabled = true;

        final StubBackend backend = new StubBackend();
        final long key = CoordinateUtils.getChunkKey(2, 3);
        backend.presence.put(key, LcaRegionFileStorage.PresenceState.PRESENT);
        final AtomicLong clock = new AtomicLong(6_000_000L);
        final GoldLeafLodService service = GoldLeafLodService.createForTesting(() -> cfg, backend, clock::get);
        final UUID playerId = UUID.randomUUID();
        try {
            assertEquals(1L, service.currentEpoch("minecraft:unknown_dim", key));

            final byte[] hello = GoldLeafLodWireCodec.encodeHello(new GoldLeafLodWireCodec.HelloPayload(
                GoldLeafLodWireCodec.PROTOCOL_VERSION,
                GoldLeafLodWireCodec.CAP_LCA_V3_RAW | GoldLeafLodWireCodec.CAP_SYNC_ON_LOAD | GoldLeafLodWireCodec.CAP_REALTIME_DELTA,
                64, 32, REG_HASH
            ));
            assertTrue(service.handleIncomingPayload(playerId, hello));
            final GoldLeafLodWireCodec.SessionConfigPayload sessionCfg =
                GoldLeafLodWireCodec.decodeSessionConfig(backend.sentPayloads.get(0));
            assertNotNull(sessionCfg);

            service.onChunkMutated("minecraft:overworld", key);
            final long currentEpoch = service.currentEpoch("minecraft:overworld", key);
            assertTrue(currentEpoch > 1L);

            // Requesting with exact matching clientEpoch returns STATUS_UNCHANGED and increments totalUnchangedSkips
            backend.sentPayloads.clear();
            final byte[] req = GoldLeafLodWireCodec.encodeChunkRequestBatch(new GoldLeafLodWireCodec.ChunkRequestBatch(
                sessionCfg.sessionGen(),
                List.of(new GoldLeafLodWireCodec.ChunkRequestEntry(2, 3, (byte) 0, currentEpoch))
            ));
            assertTrue(service.handleIncomingPayload(playerId, req));
            assertEquals(1L, service.totalUnchangedSkips());

            // OP_CANCEL_REQUESTS succeeds cleanly, dimension unload resets epoch state, and disconnect removes session
            assertTrue(service.handleIncomingPayload(
                playerId,
                GoldLeafLodWireCodec.encodeCancelRequests(new GoldLeafLodWireCodec.CancelRequestsPayload(sessionCfg.sessionGen()))
            ));
            service.onDimensionUnload("minecraft:overworld");
            assertEquals(1L, service.currentEpoch("minecraft:overworld", key));
            service.onPlayerQuit(playerId);
            assertFalse(service.handleIncomingPayload(playerId, req), "Disconnected player request must fail closed");
        } finally {
            service.shutdown();
        }
    }
}
