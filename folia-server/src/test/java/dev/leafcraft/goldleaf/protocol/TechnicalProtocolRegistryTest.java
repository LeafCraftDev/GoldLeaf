package dev.leafcraft.goldleaf.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Verification tests for {@code goldleaf-ADR-010}: default-off zero-overhead registry,
 * protocol wire round-trips, rate-limit/byte-cap/permission guards, fuzz resilience ({@code ADR-102}),
 * and disconnect cleanup ({@code S-002}, {@code S-004}).
 */
final class TechnicalProtocolRegistryTest {

    @AfterEach
    void cleanup() {
        TechnicalProtocolRegistry.global().clear();
        BuiltInTechnicalProtocolHandlers.setPayloadSender(null);
        BuiltInTechnicalProtocolHandlers.setPlayerStateProvider(null);
        BuiltInTechnicalProtocolHandlers.setServuxResponder(null);
        BuiltInTechnicalProtocolHandlers.setServuxNbtResponder(null);
        BuiltInTechnicalProtocolHandlers.setSyncmaticaResponder(null);
        BuiltInTechnicalProtocolHandlers.setJadeResponder(null);
    }

    @Test
    void allProtocolsDefaultOffAndEmptyRegistryFastPathReturnsNoHandler() {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertFalse(defaults.protocols.servuxEnabled);
        assertFalse(defaults.protocols.syncmaticaEnabled);
        assertFalse(defaults.protocols.jadeEnabled);
        assertFalse(defaults.protocols.appleskinEnabled);
        assertFalse(defaults.protocols.mapWorldIdEnabled);

        final TechnicalProtocolRegistry registry = new TechnicalProtocolRegistry();
        assertTrue(registry.isEmpty());
        assertEquals(
            TechnicalProtocolRegistry.DispatchStatus.NO_HANDLER,
            registry.dispatchIncoming(UUID.randomUUID(), TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[4], null)
        );
    }

    @Test
    void protocolCodecsRoundTripAndAppleSkinDirtyCheckSuppressesUnchanged() {
        // AppleSkin dirty-checked delta
        final TechnicalProtocolCodecs.AppleSkinTracker tracker = new TechnicalProtocolCodecs.AppleSkinTracker();
        final byte[] firstSat = tracker.encodeSaturationDelta(5.5f);
        assertNotNull(firstSat);
        assertEquals(5.5f, TechnicalProtocolCodecs.decodeFloat(firstSat));
        assertNull(tracker.encodeSaturationDelta(5.5f), "Unchanged saturation must allocate nothing and return null");
        assertNotNull(tracker.encodeSaturationDelta(6.0f));

        // Map World-ID deterministic world/shard disambiguation
        final UUID worldId = UUID.randomUUID();
        final int shardA = TechnicalProtocolCodecs.deterministicWorldId(worldId, "shard-a");
        final int shardB = TechnicalProtocolCodecs.deterministicWorldId(worldId, "shard-b");
        assertEquals(shardA, TechnicalProtocolCodecs.deterministicWorldId(worldId, "shard-a"));
        assertNotEquals(shardA, shardB);
        final byte[] encodedWorldId = TechnicalProtocolCodecs.encodeXaeroWorldId(shardA);
        assertEquals(shardA, TechnicalProtocolCodecs.decodeXaeroWorldId(encodedWorldId));

        // Servux structure query
        final var query = new TechnicalProtocolCodecs.ServuxStructureQuery(2, 12, -34, 64);
        assertEquals(query, TechnicalProtocolCodecs.decodeServuxStructureQuery(
            TechnicalProtocolCodecs.encodeServuxStructureQuery(query), 128
        ));
        assertNull(TechnicalProtocolCodecs.decodeServuxStructureQuery(
            TechnicalProtocolCodecs.encodeServuxStructureQuery(new TechnicalProtocolCodecs.ServuxStructureQuery(2, 0, 0, 256)),
            128
        ), "Radius exceeding server cap must fail closed");

        // Jade inspect request
        final var jade = new TechnicalProtocolCodecs.JadeInspectRequest(100, 64, -200, 42);
        assertEquals(jade, TechnicalProtocolCodecs.decodeJadeInspectRequest(
            TechnicalProtocolCodecs.encodeJadeInspectRequest(jade)
        ));

        // Syncmatica header
        final var sync = new TechnicalProtocolCodecs.SyncmaticaPlacementHeader(UUID.randomUUID(), "iron-farm.litematic", 65536);
        assertEquals(sync, TechnicalProtocolCodecs.decodeSyncmaticaHeader(
            TechnicalProtocolCodecs.encodeSyncmaticaHeader(sync), 2 * 1024 * 1024
        ));
        assertNull(TechnicalProtocolCodecs.decodeSyncmaticaHeader(
            TechnicalProtocolCodecs.encodeSyncmaticaHeader(sync), 1024
        ), "File size exceeding cap must fail closed");
    }

    @Test
    void registryEnforcesPermissionsByteCapsRateLimitsFaultIsolationAndQuitCleanup() {
        final TechnicalProtocolRegistry registry = new TechnicalProtocolRegistry();
        final AtomicInteger handled = new AtomicInteger();

        registry.register(new ClientProtocolHandler() {
            @Override
            public String namespace() {
                return "servux";
            }

            @Override
            public Set<String> channelIds() {
                return Set.of(TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES);
            }

            @Override
            public String requiredPermission() {
                return "goldleaf.protocol.servux";
            }

            @Override
            public int maxPayloadBytes() {
                return 64;
            }

            @Override
            public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
                if (payload.length == 1 && payload[0] == (byte) 0xFF) {
                    throw new IllegalStateException("simulated handler crash");
                }
                if (payload.length == 1 && payload[0] == (byte) 0xEE) {
                    return false;
                }
                handled.incrementAndGet();
                return true;
            }
        });

        final UUID player = UUID.randomUUID();

        // Permission gate
        assertEquals(
            TechnicalProtocolRegistry.DispatchStatus.REJECTED_PERMISSION,
            registry.dispatchIncoming(player, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[8], (u, p) -> false, 10L)
        );

        // Oversized payload gate
        assertEquals(
            TechnicalProtocolRegistry.DispatchStatus.REJECTED_OVERSIZED,
            registry.dispatchIncoming(player, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[128], (u, p) -> true, 10L)
        );

        // Malformed payload & throwing handler isolation (S-004)
        assertEquals(
            TechnicalProtocolRegistry.DispatchStatus.REJECTED_MALFORMED,
            registry.dispatchIncoming(player, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[]{(byte) 0xEE}, (u, p) -> true, 10L)
        );
        assertEquals(
            TechnicalProtocolRegistry.DispatchStatus.HANDLER_ERROR,
            registry.dispatchIncoming(player, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[]{(byte) 0xFF}, (u, p) -> true, 10L)
        );

        // Rate limit enforcement within same second
        final int cap = GoldLeafConfig.get().protocols.maxPacketsPerSecond;
        int rateLimited = 0;
        for (int i = 0; i < cap + 5; i++) {
            final var status = registry.dispatchIncoming(player, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, new byte[4], (u, p) -> true, 11L);
            if (status == TechnicalProtocolRegistry.DispatchStatus.REJECTED_RATE_LIMITED) {
                rateLimited++;
            }
        }
        assertEquals(5, rateLimited);
        assertEquals(cap, handled.get());
        assertEquals(1, registry.trackedRateLimiters());

        // S-002 quit cleanup
        registry.onPlayerQuit(player);
        assertEquals(0, registry.trackedRateLimiters());
    }

    @Test
    void fuzzProtocolDecodersFailClosedWithZeroExceptions() {
        final Random rng = new Random(0xA010_F022L);
        assertDoesNotThrow(() -> {
            for (int i = 0; i < 500; i++) {
                final byte[] buf = new byte[rng.nextInt(128)];
                rng.nextBytes(buf);
                // Must never throw on arbitrary truncated/malformed input
                TechnicalProtocolCodecs.decodeFloat(buf);
                TechnicalProtocolCodecs.decodeXaeroWorldId(buf);
                TechnicalProtocolCodecs.decodeServuxStructureQuery(buf, 128);
                TechnicalProtocolCodecs.decodeServuxStructureResponse(buf);
                TechnicalProtocolCodecs.decodeServuxNbtPacket(buf);
                TechnicalProtocolCodecs.decodeJadeInspectRequest(buf);
                TechnicalProtocolCodecs.decodeJadeInspectResponse(buf);
                TechnicalProtocolCodecs.decodeSyncmaticaHeader(buf, 65536);
                TechnicalProtocolCodecs.decodeSyncmaticaAck(buf);
            }
        });
    }

    @Test
    void builtInRespondersEmitAppleSkinDeltasAndXaeroWorldIdOutbounds() {
        final java.util.List<String> sentChannels = new java.util.ArrayList<>();
        final java.util.List<byte[]> sentPayloads = new java.util.ArrayList<>();
        final UUID playerId = UUID.randomUUID();
        final UUID worldUuid = UUID.randomUUID();
        final float[] sat = new float[] {5.0f};
        final float[] exh = new float[] {0.25f};

        BuiltInTechnicalProtocolHandlers.setPayloadSender((id, ch, payload) -> {
            if (playerId.equals(id)) {
                sentChannels.add(ch);
                sentPayloads.add(payload);
                return true;
            }
            return false;
        });
        BuiltInTechnicalProtocolHandlers.setPlayerStateProvider(id ->
            playerId.equals(id)
                ? new BuiltInTechnicalProtocolHandlers.PlayerProtocolState(worldUuid, sat[0], exh[0])
                : null
        );

        final var apple = BuiltInTechnicalProtocolHandlers.appleskin();
        apple.onPlayerQuit(playerId);
        apple.onPlayerTick(playerId);
        assertEquals(2, sentChannels.size(), "First tick must emit saturation + exhaustion deltas");
        assertEquals(TechnicalProtocolCodecs.CHANNEL_APPLESKIN_SATURATION, sentChannels.get(0));
        assertEquals(5.0f, TechnicalProtocolCodecs.decodeFloat(sentPayloads.get(0)));
        assertEquals(TechnicalProtocolCodecs.CHANNEL_APPLESKIN_EXHAUSTION, sentChannels.get(1));
        assertEquals(0.25f, TechnicalProtocolCodecs.decodeFloat(sentPayloads.get(1)));

        // Unchanged tick must emit zero packets
        apple.onPlayerTick(playerId);
        assertEquals(2, sentChannels.size(), "Unchanged saturation/exhaustion must emit nothing");

        // Changed saturation only -> 1 packet
        sat[0] = 6.5f;
        apple.onPlayerTick(playerId);
        assertEquals(3, sentChannels.size());
        assertEquals(6.5f, TechnicalProtocolCodecs.decodeFloat(sentPayloads.get(2)));
        apple.onPlayerQuit(playerId);

        // Map World-ID emission on join and forced re-emission on channel register
        final var map = BuiltInTechnicalProtocolHandlers.mapWorldId();
        map.onPlayerQuit(playerId);
        map.onPlayerJoin(playerId);
        assertEquals(4, sentChannels.size());
        assertEquals(TechnicalProtocolCodecs.CHANNEL_XAERO_WORLD_ID, sentChannels.get(3));
        assertEquals(
            TechnicalProtocolCodecs.deterministicWorldId(worldUuid, null),
            TechnicalProtocolCodecs.decodeXaeroWorldId(sentPayloads.get(3))
        );
        map.onChannelRegister(playerId, TechnicalProtocolCodecs.CHANNEL_XAERO_WORLD_ID);
        assertEquals(5, sentChannels.size(), "Channel registration must emit Xaero world ID");
        map.onPlayerQuit(playerId);
    }

    @Test
    void servuxSyncmaticaAndJadeHandlersEmitConfiguredOutboundResponses() {
        final java.util.List<String> sentChannels = new java.util.ArrayList<>();
        final UUID playerId = UUID.randomUUID();
        BuiltInTechnicalProtocolHandlers.setPayloadSender((id, ch, payload) -> {
            if (playerId.equals(id) && payload.length > 0) {
                sentChannels.add(ch);
                return true;
            }
            return false;
        });
        BuiltInTechnicalProtocolHandlers.setServuxResponder((id, q) ->
            TechnicalProtocolCodecs.encodeServuxStructureQuery(q)
        );
        BuiltInTechnicalProtocolHandlers.setSyncmaticaResponder((id, h) ->
            TechnicalProtocolCodecs.encodeSyncmaticaHeader(h)
        );
        BuiltInTechnicalProtocolHandlers.setJadeResponder((id, r) ->
            TechnicalProtocolCodecs.encodeJadeInspectRequest(r)
        );

        final var servux = BuiltInTechnicalProtocolHandlers.servux();
        final long servuxBefore = servux.outboundPackets();
        assertTrue(servux.onCustomPayload(
            playerId,
            TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES,
            TechnicalProtocolCodecs.encodeServuxStructureQuery(
                new TechnicalProtocolCodecs.ServuxStructureQuery(1, 1, -2, 8)
            )
        ));
        assertEquals(servuxBefore + 1L, servux.outboundPackets());

        final var sync = BuiltInTechnicalProtocolHandlers.syncmatica();
        final long syncBefore = sync.outboundPackets();
        assertTrue(sync.onCustomPayload(
            playerId,
            TechnicalProtocolCodecs.CHANNEL_SYNCMATICA_MAIN,
            TechnicalProtocolCodecs.encodeSyncmaticaHeader(
                new TechnicalProtocolCodecs.SyncmaticaPlacementHeader(UUID.randomUUID(), "sorter.litematic", 4096)
            )
        ));
        assertEquals(syncBefore + 1L, sync.outboundPackets());

        final var jade = BuiltInTechnicalProtocolHandlers.jade();
        final long jadeBefore = jade.outboundPackets();
        assertTrue(jade.onCustomPayload(
            playerId,
            TechnicalProtocolCodecs.CHANNEL_JADE_REQUEST,
            TechnicalProtocolCodecs.encodeJadeInspectRequest(
                new TechnicalProtocolCodecs.JadeInspectRequest(10, 64, -5, -1)
            )
        ));
        assertEquals(jadeBefore + 1L, jade.outboundPackets());

        assertEquals(
            java.util.List.of(
                TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES,
                TechnicalProtocolCodecs.CHANNEL_SYNCMATICA_MAIN,
                TechnicalProtocolCodecs.CHANNEL_JADE_REQUEST
            ),
            sentChannels
        );
        servux.onPlayerQuit(playerId);
        sync.onPlayerQuit(playerId);
        jade.onPlayerQuit(playerId);
    }

    @Test
    void fatalJvmErrorPropagatesInsteadOfBeingSwallowed() {
        final TechnicalProtocolRegistry registry = new TechnicalProtocolRegistry();
        registry.register(new ClientProtocolHandler() {
            @Override
            public String namespace() {
                return "error-test";
            }

            @Override
            public Set<String> channelIds() {
                return Set.of("error-test:boom");
            }

            @Override
            public String requiredPermission() {
                return "";
            }

            @Override
            public int maxPayloadBytes() {
                return 64;
            }

            @Override
            public boolean onCustomPayload(final UUID playerId, final String channelId, final byte[] payload) {
                throw new OutOfMemoryError("simulated OOM");
            }
        });

        org.junit.jupiter.api.Assertions.assertThrows(
            OutOfMemoryError.class,
            () -> registry.dispatchIncoming(UUID.randomUUID(), "error-test:boom", new byte[1], (u, p) -> true, 1L)
        );
    }

    @Test
    void responseCodecsAndServuxNbtFramingRoundTripCleanly() {
        final var structure = new TechnicalProtocolCodecs.ServuxStructureEntry(
            "minecraft:fortress",
            3, -4,
            40, 48, -70,
            88, 72, -20,
            java.util.List.of(new int[] {42, 48, -68, 60, 64, -40})
        );
        final var servuxResp = new TechnicalProtocolCodecs.ServuxStructureResponse(
            2, 3, -4, 8, java.util.List.of(structure)
        );
        final var decodedServux = TechnicalProtocolCodecs.decodeServuxStructureResponse(
            TechnicalProtocolCodecs.encodeServuxStructureResponse(servuxResp)
        );
        assertNotNull(decodedServux);
        assertEquals(1, decodedServux.structures().size());
        assertEquals("minecraft:fortress", decodedServux.structures().get(0).structureId());
        assertEquals(1, decodedServux.structures().get(0).pieceBoxes().size());

        final net.minecraft.nbt.CompoundTag meta = new net.minecraft.nbt.CompoundTag();
        meta.putString("id", TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES);
        meta.putInt("version", 2);
        final var nbtPkt = new TechnicalProtocolCodecs.ServuxNbtPacket(
            TechnicalProtocolCodecs.SERVUX_PACKET_S2C_METADATA, meta
        );
        final var decodedNbt = TechnicalProtocolCodecs.decodeServuxNbtPacket(
            TechnicalProtocolCodecs.encodeServuxNbtPacket(nbtPkt)
        );
        assertNotNull(decodedNbt);
        assertEquals(TechnicalProtocolCodecs.SERVUX_PACKET_S2C_METADATA, decodedNbt.packetType());
        assertEquals(2, decodedNbt.payload().getIntOr("version", -1));

        final var jadeResp = new TechnicalProtocolCodecs.JadeInspectResponse(
            12, 65, -8, -1, "minecraft:furnace", false,
            java.util.Map.of("lit_time", 200, "cook_progress", 45, "cook_total", 200)
        );
        final var decodedJade = TechnicalProtocolCodecs.decodeJadeInspectResponse(
            TechnicalProtocolCodecs.encodeJadeInspectResponse(jadeResp)
        );
        assertNotNull(decodedJade);
        assertEquals("minecraft:furnace", decodedJade.targetId());
        assertFalse(decodedJade.locked());
        assertEquals(45, decodedJade.metrics().get("cook_progress"));

        final UUID placementId = UUID.randomUUID();
        final var ack = new TechnicalProtocolCodecs.SyncmaticaPlacementAck(placementId, true, 3, "ACCEPTED");
        final var decodedAck = TechnicalProtocolCodecs.decodeSyncmaticaAck(
            TechnicalProtocolCodecs.encodeSyncmaticaAck(ack)
        );
        assertEquals(ack, decodedAck);
    }

    @Test
    void realRespondersPersistSyncmaticaAsyncRejectTraversalAndHandleServuxNbt(
        @org.junit.jupiter.api.io.TempDir final java.nio.file.Path tempDir
    ) throws Exception {
        final GoldLeafTechnicalProtocolResponders responders =
            GoldLeafTechnicalProtocolResponders.createForTesting(tempDir);
        try {
            final UUID playerId = UUID.randomUUID();
            final UUID placementId = UUID.randomUUID();

            // Valid placement persists asynchronously to placements.json (S-005)
            final byte[] okWire = responders.respondSyncmatica(
                playerId,
                new TechnicalProtocolCodecs.SyncmaticaPlacementHeader(placementId, "witch-farm.litematic", 8192)
            );
            final var okAck = TechnicalProtocolCodecs.decodeSyncmaticaAck(okWire);
            assertNotNull(okAck);
            assertTrue(okAck.accepted());
            assertEquals("ACCEPTED", okAck.status());
            assertEquals(1, okAck.storedCount());

            responders.flushSyncmaticaAsyncForTest().get(5, java.util.concurrent.TimeUnit.SECONDS);
            final java.nio.file.Path indexFile = tempDir.resolve("placements.json");
            assertTrue(java.nio.file.Files.isRegularFile(indexFile));
            final String json = java.nio.file.Files.readString(indexFile);
            assertTrue(json.contains("witch-farm.litematic"));
            assertTrue(json.contains(placementId.toString()));

            // Path traversal attempt must fail closed with INVALID_NAME (ADR-102, S-004)
            final byte[] badWire = responders.respondSyncmatica(
                playerId,
                new TechnicalProtocolCodecs.SyncmaticaPlacementHeader(UUID.randomUUID(), "../evil.litematic", 1024)
            );
            final var badAck = TechnicalProtocolCodecs.decodeSyncmaticaAck(badWire);
            assertNotNull(badAck);
            assertFalse(badAck.accepted());
            assertEquals("INVALID_NAME", badAck.status());
            assertEquals(1, responders.syncmaticaPlacementCount());

            // ServuxHandler must accept real Servux VarInt+NBT metadata requests
            final java.util.List<byte[]> outbound = new java.util.ArrayList<>();
            BuiltInTechnicalProtocolHandlers.setPayloadSender((id, ch, payload) -> {
                outbound.add(payload);
                return true;
            });
            BuiltInTechnicalProtocolHandlers.setServuxNbtResponder((id, pkt) -> {
                final net.minecraft.nbt.CompoundTag meta = new net.minecraft.nbt.CompoundTag();
                meta.putString("servux", "GoldLeaf");
                return TechnicalProtocolCodecs.encodeServuxNbtPacket(
                    new TechnicalProtocolCodecs.ServuxNbtPacket(TechnicalProtocolCodecs.SERVUX_PACKET_S2C_METADATA, meta)
                );
            });
            final byte[] metaReq = TechnicalProtocolCodecs.encodeServuxNbtPacket(
                new TechnicalProtocolCodecs.ServuxNbtPacket(
                    TechnicalProtocolCodecs.SERVUX_PACKET_C2S_METADATA_REQUEST,
                    new net.minecraft.nbt.CompoundTag()
                )
            );
            assertTrue(BuiltInTechnicalProtocolHandlers.servux().onCustomPayload(
                playerId, TechnicalProtocolCodecs.CHANNEL_SERVUX_STRUCTURES, metaReq
            ));
            assertEquals(1, outbound.size());
            final var metaResp = TechnicalProtocolCodecs.decodeServuxNbtPacket(outbound.get(0));
            assertNotNull(metaResp);
            assertEquals(TechnicalProtocolCodecs.SERVUX_PACKET_S2C_METADATA, metaResp.packetType());
            assertEquals("GoldLeaf", metaResp.payload().getStringOr("servux", ""));
        } finally {
            responders.shutdown();
        }
    }
}
