package dev.leafcraft.goldleaf.network;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.scheduler.RegionGracefulDegradationController;
import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.Inflater;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.item.SwingAnimationType;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link OutboundBandwidthTelemetry}, {@link RegionBandwidthLimiter},
 * {@link QuicksilverEntityFanOutSender} {@code OP_UPLINK_HINT} proxy negotiation, send-driven
 * degradation coupling, and {@link DictEntityWaveCodec} ({@code GL_ENT_V1}) zero-decompression
 * dictionary-encoded entity waves ({@code goldleaf-ADR-063}).
 *
 * @governedBy goldleaf-ADR-063, goldleaf-ADR-051, goldleaf-ADR-036
 * @trace S-001, S-002, S-004, S-005, F-001
 */
class OutboundBandwidthAndDictWaveTest {

    @AfterEach
    void cleanupStatics() {
        OutboundBandwidthTelemetry.global().resetForTest();
        DictEntityWaveCodec.resetForTest();
    }

    @Test
    void outboundTelemetryComputesHeadroomAndProxyHintWithFailClosedExpiry() {
        final OutboundBandwidthTelemetry tel = new OutboundBandwidthTelemetry();
        final long t0 = 1_000_000_000L;
        final long t1 = t0 + 1_000_000_000L; // +1.0s

        // Prime window at t0
        assertEquals(1.0D, tel.snapshot(t0, 1000, 0).globalSendHeadroom(), 1.0E-6D);

        // Emit 100 MB over 1.0s = 800 Mbps (80% of 1000 Mbps -> headroom between 0 and 1)
        tel.recordOutboundBytes(OutboundBandwidthTelemetry.TRAFFIC_CLASS_COSMETIC, 100_000_000L);
        final OutboundBandwidthTelemetry.UplinkSnapshot s1 = tel.snapshot(t1, 1000, 0);
        assertEquals(800.0D, s1.effectiveWanMbps(), 1.0D);
        assertEquals(0.80D, s1.wanPressureRatio(), 0.01D);
        assertTrue(s1.globalSendHeadroom() > 0.4D && s1.globalSendHeadroom() < 0.65D);
        assertFalse(s1.proxyHintActive());

        // Proxy OP_UPLINK_HINT overrides WAN pressure and reports LAN TX + negotiated ratio
        final byte[] hintFrame = QuicksilverEntityFanOutSender.encodeUplinkHint(950_000, 1_000_000, 200_000, 0.50D);
        assertTrue(QuicksilverEntityFanOutSender.handleProxyUplinkHint(hintFrame, t1 + 500_000_000L));
        final OutboundBandwidthTelemetry.UplinkSnapshot globalSnap =
            OutboundBandwidthTelemetry.global().snapshot(t1 + 600_000_000L, 0, 1000);
        assertTrue(globalSnap.proxyHintActive());
        assertEquals(950.0D, globalSnap.effectiveWanMbps(), 0.5D);
        assertEquals(1000.0D, globalSnap.effectiveWanBudgetMbps(), 0.5D);
        assertEquals(0.50D, globalSnap.negotiatedClientFraction(), 1.0E-4D);
        assertTrue(globalSnap.globalSendHeadroom() < 0.15D);

        // After 2.5s (> 2.0s TTL), stale proxy hint expires fail-closed back to local config
        final OutboundBandwidthTelemetry.UplinkSnapshot expired =
            OutboundBandwidthTelemetry.global().snapshot(t1 + 3_500_000_000L, 0, 0);
        assertFalse(expired.proxyHintActive());
        assertEquals(1.0D, expired.globalSendHeadroom(), 1.0E-6D);

        // Malformed OP_UPLINK_HINT rejected fail-closed (S-004)
        assertFalse(QuicksilverEntityFanOutSender.handleProxyUplinkHint(new byte[] {1, 7, 0}, t1));
    }

    @Test
    void regionBandwidthLimiterEnforcesFairShareTokenBucketAndChannelWritability() {
        final RegionBandwidthLimiter limiter = new RegionBandwidthLimiter();
        final ServerPlayer player = mock(ServerPlayer.class);
        final Channel unwritable = mock(Channel.class);
        when(unwritable.isWritable()).thenReturn(false);

        assertFalse(limiter.hasChunkSendCredit(player, unwritable, false, 100),
            "Unwritable Netty channel must immediately defer outer-ring chunk sends");

        final OutboundBandwidthTelemetry.UplinkSnapshot constrained = new OutboundBandwidthTelemetry.UplinkSnapshot(
            800.0D, 800.0D, 0.0D, 850.0D, 0.0D, 0.94D, 0.0D, 0.12D, false, 0.0D, 1_000_000_000L
        );
        final long t0 = 2_000_000_000L;
        assertTrue(limiter.hasChunkSendCreditWithConfig(player, false, 500, constrained, 256, 15, 0.20D, t0));
        // Exhaust 64 KiB burst with 5 x 16 KiB chunks
        for (int i = 0; i < 5; i++) {
            limiter.consumeEstimatedChunkSend(player, false);
        }
        assertFalse(limiter.hasChunkSendCreditWithConfig(player, false, 500, constrained, 256, 15, 0.20D, t0 + 10_000_000L),
            "Depleted token bucket must defer non-essential outer chunks");

        // After 3 seconds of refill, credit recovers cleanly
        assertTrue(limiter.hasChunkSendCreditWithConfig(player, false, 500, constrained, 256, 15, 0.20D, t0 + 3_000_000_000L));
        limiter.removePlayer(player);
        limiter.clear();
    }

    @Test
    void degradationControllerCouplesChunkLoaderAndIdleMobStridesToUplinkGatingTier() {
        final RegionGracefulDegradationController ctrl = new RegionGracefulDegradationController();
        final OutboundBandwidthTelemetry global = OutboundBandwidthTelemetry.global();
        global.resetForTest();
        try {
            assertEquals(1, ctrl.chunkLoaderStride());
            assertEquals(1, ctrl.idleMobTargetStride());

            // Unconstrained uplink: netTier engages crowd cap without altering CPU strides (ADR-051)
            for (int i = 0; i < 30; i++) {
                ctrl.observeBroadcastDeliveries(20_000L, 8_500_000L, 250);
            }
            assertTrue(ctrl.currentNetTier() >= 1);
            assertEquals(0, ctrl.currentUplinkGatingTier());
            assertEquals(1, ctrl.chunkLoaderStride());
            assertEquals(1, ctrl.idleMobTargetStride());

            // Explicit WAN uplink budget saturated (>= 90%): send-driven compute gating strides chunk & idle mob work
            final byte[] hintFrame = QuicksilverEntityFanOutSender.encodeUplinkHint(920_000, 1_000_000, 0, 0.0D);
            assertTrue(QuicksilverEntityFanOutSender.handleProxyUplinkHint(hintFrame, System.nanoTime()));
            global.snapshot(System.nanoTime() + 500_000_000L, 1000, 0);
            for (int i = 0; i < 15; i++) {
                ctrl.observeBroadcastDeliveries(5_000L, 200_000L, 120);
            }
            assertTrue(ctrl.currentUplinkGatingTier() >= 1, "Saturated uplink budget must engage uplinkGatingTier");
            assertTrue(ctrl.chunkLoaderStride() >= 2, "uplinkGatingTier pressure must stride chunk loader work");
            assertTrue(ctrl.idleMobTargetStride() >= 2, "uplinkGatingTier pressure must stride idle mob targeting");
        } finally {
            global.resetForTest();
        }
    }

    @Test
    void dictEntityWaveCodecV4PacksEmpiricalLanesBodyDictWaypointsAndFixesRing2PosAmplification() throws Exception {
        final GoldLeafConfig defaults = GoldLeafConfig.defaults();
        assertTrue(defaults.network.dictEntityWireEnabled);
        assertTrue(defaults.network.sendDrivenComputeGating);
        assertEquals(15, defaults.network.uplinkControlReservePct);
        assertEquals(0.20D, defaults.network.negotiatedClientUplinkWeight, 1.0E-6D);
        assertEquals("goldleaf:ent_v4", DictEntityWaveCodec.CHANNEL);
        assertTrue(DictEntityWaveCodec.isAcceptedChannel("goldleaf:ent_v4"));
        assertTrue(DictEntityWaveCodec.isAcceptedChannel("leafanvil:gl_ent_v1"));
        assertFalse(DictEntityWaveCodec.isAcceptedChannel("other:channel"));
        assertEquals(DictEntityWaveCodec.CHANNEL_ID, DictEntityWaveCodec.resolveChannelId("goldleaf:ent_v4"));
        assertEquals(DictEntityWaveCodec.LEGACY_CHANNEL_ID, DictEntityWaveCodec.resolveChannelId("leafanvil:gl_ent_v1"));
        final UUID modernPlayer = new UUID(0L, 1001L);
        final UUID legacyPlayer = new UUID(0L, 1002L);
        DictEntityWaveCodec.markNegotiated(modernPlayer, 4, DictEntityWaveCodec.ALL_CAPS, 4096, DictEntityWaveCodec.CHANNEL_ID);
        DictEntityWaveCodec.markNegotiated(legacyPlayer, 4, DictEntityWaveCodec.ALL_CAPS, 4096, DictEntityWaveCodec.LEGACY_CHANNEL_ID);
        assertFalse(DictEntityWaveCodec.getClientSession(modernPlayer).isLegacyChannel());
        assertTrue(DictEntityWaveCodec.getClientSession(legacyPlayer).isLegacyChannel());
        DictEntityWaveCodec.onPlayerQuit(modernPlayer);
        DictEntityWaveCodec.onPlayerQuit(legacyPlayer);
        assertEquals(65_536, DictEntityWaveCodec.DICT_SLOT_COUNT);
        assertEquals(16_384, DictEntityWaveCodec.BODY_DICT_SLOT_COUNT);

        // Verify BroadcastLodController Ring-2 position stride avoids 41B EntityPositionSync byte amplification
        final BroadcastLodController lod = new BroadcastLodController();
        lod.beginTrackerTickWithBandwidth(200, 20.0D, true, 128, 96, 30.0D, 22.0D, 24, 64, 24, 1000, 800.0D);
        assertEquals(2, lod.ring2Stride());
        assertEquals(4, lod.ring2PosStride(), "Moderate Ring-2 position stride must be >= 4 so 41B/4 < 13B");
        lod.beginTrackerTickWithBandwidth(300, 20.0D, true, 128, 96, 30.0D, 22.0D, 24, 64, 24, 1000, 950.0D);
        assertEquals(4, lod.ring2Stride());
        assertEquals(8, lod.ring2PosStride(), "Uplink-severe Ring-2 position stride must be 8 (2.5 Hz, -61% wire)");

        final byte[] hello = DictEntityWaveCodec.encodeHello(
            DictEntityWaveCodec.CAP_DENSE_LANES | DictEntityWaveCodec.CAP_PROXY_SAFE_STORED_ZLIB,
            2048
        );
        final DictEntityWaveCodec.ClientSession session = DictEntityWaveCodec.decodeHello(hello);
        assertNotNull(session);
        assertEquals(2048, session.maxRecordsPerWave());
        assertTrue(session.prefersStoredZlib());
        assertEquals(-1, DictEntityWaveCodec.decodeHelloMaxRecords(new byte[] {0, 1, 0}));

        // OP_DICT_SYNC_REQ round-trip + fail-closed malformed check
        final byte[] syncReq = DictEntityWaveCodec.encodeDictSyncReq(new int[] {5, 65000});
        final short[] decodedReq = DictEntityWaveCodec.decodeDictSyncReq(syncReq);
        assertNotNull(decodedReq);
        assertEquals(2, decodedReq.length);
        assertEquals(5, decodedReq[0] & 0xFFFF);
        assertEquals(65000, decodedReq[1] & 0xFFFF);
        assertEquals(null, DictEntityWaveCodec.decodeDictSyncReq(new byte[] {2, 4, 0, 5}));

        // Near cell (0, 3, 0) entities -> inside cubic range of viewer at (10, 100, 10)
        final Entity eFull = mock(Entity.class);
        when(eFull.getId()).thenReturn(42);
        when(eFull.getUUID()).thenReturn(new UUID(11L, 22L));
        when(eFull.getX()).thenReturn(12.0D);
        when(eFull.getY()).thenReturn(100.0D);
        when(eFull.getZ()).thenReturn(14.0D);

        final Entity eTiny = mock(Entity.class);
        when(eTiny.getId()).thenReturn(99);
        when(eTiny.getUUID()).thenReturn(new UUID(33L, 44L));
        when(eTiny.getX()).thenReturn(15.0D);
        when(eTiny.getY()).thenReturn(100.0D);
        when(eTiny.getZ()).thenReturn(16.0D);

        final Entity eFlat = mock(Entity.class);
        when(eFlat.getId()).thenReturn(101);
        when(eFlat.getUUID()).thenReturn(new UUID(44L, 55L));
        when(eFlat.getX()).thenReturn(16.0D);
        when(eFlat.getY()).thenReturn(100.0D);
        when(eFlat.getZ()).thenReturn(17.0D);

        final Entity eRotAct = mock(Entity.class);
        when(eRotAct.getId()).thenReturn(105);
        when(eRotAct.getUUID()).thenReturn(new UUID(55L, 66L));
        when(eRotAct.getX()).thenReturn(18.0D);
        when(eRotAct.getY()).thenReturn(100.0D);
        when(eRotAct.getZ()).thenReturn(12.0D);

        final Entity ePosRot = mock(Entity.class);
        when(ePosRot.getId()).thenReturn(210);
        when(ePosRot.getUUID()).thenReturn(new UUID(77L, 88L));
        when(ePosRot.getX()).thenReturn(20.0D);
        when(ePosRot.getY()).thenReturn(100.0D);
        when(ePosRot.getZ()).thenReturn(20.0D);

        final Entity eAbsSync = mock(Entity.class);
        when(eAbsSync.getId()).thenReturn(315);
        when(eAbsSync.getUUID()).thenReturn(new UUID(99L, 111L));
        when(eAbsSync.getX()).thenReturn(24.75D);
        when(eAbsSync.getY()).thenReturn(102.25D);
        when(eAbsSync.getZ()).thenReturn(9.5D);

        // Distant entity in cell (10, 3, 10) -> outside +/-2 cubic cell range (must be excluded!)
        final Entity eFar = mock(Entity.class);
        when(eFar.getId()).thenReturn(777);
        when(eFar.getUUID()).thenReturn(new UUID(222L, 333L));
        when(eFar.getX()).thenReturn(325.0D);
        when(eFar.getY()).thenReturn(100.0D);
        when(eFar.getZ()).thenReturn(325.0D);

        final ServerPlayer viewerPlayer = mock(ServerPlayer.class);
        when(viewerPlayer.getX()).thenReturn(10.0D);
        when(viewerPlayer.getY()).thenReturn(100.0D);
        when(viewerPlayer.getZ()).thenReturn(10.0D);

        final DictEntityWaveCodec.TickWaveBuilder builder = new DictEntityWaveCodec.TickWaveBuilder();
        final List<Packet<?>> emitted = new ArrayList<>();
        final ServerPlayerConnection viewer = new ServerPlayerConnection() {
            @Override
            public ServerPlayer getPlayer() {
                return viewerPlayer;
            }

            @Override
            public void send(final Packet<?> packet) {
                emitted.add(packet);
            }
        };
        // O(1) duplicate registerTarget calls must deduplicate cleanly
        builder.registerTarget(viewer);
        builder.registerTarget(viewer);
        assertEquals(1, builder.targetCount());

        // eFull -> POS_FULL (12 B) + VEL_Q6 (5 B)
        assertTrue(builder.recordPacket(
            eFull,
            new ClientboundMoveEntityPacket.PosRot(
                42, new VecDelta.Linear((short) 16, (short) -8, (short) 32), (byte) 40, (byte) -10, true
            )
        ));
        final ClientboundRotateHeadPacket rotHead = mock(ClientboundRotateHeadPacket.class);
        when(rotHead.getYHeadRot()).thenReturn(Mth.unpackDegrees((byte) 55));
        assertTrue(builder.recordPacket(eFull, rotHead));
        assertTrue(builder.recordPacket(
            eFull, new ClientboundSwingAnimationPacket(42, InteractionHand.MAIN_HAND, new SwingAnimation(SwingAnimationType.WHACK, 6))
        ));
        assertTrue(builder.recordPacket(eFull, new ClientboundHurtAnimationPacket(42, 0.0F)));
        assertTrue(builder.recordPacket(eFull, new ClientboundSetEntityMotionPacket(42, new Vec3(0.5D, 0.25D, -0.5D))));

        // eTiny -> POS_TINY (6 B, non-zero dy) + VEL_ZERO (2 B, zero velocity!)
        assertTrue(builder.recordPacket(
            eTiny, new ClientboundMoveEntityPacket.Pos(99, new VecDelta.Linear((short) 40, (short) -12, (short) -44), true)
        ));
        assertTrue(builder.recordPacket(eTiny, new ClientboundSetEntityMotionPacket(99, Vec3.ZERO)));

        // eFlat -> VecDelta.Stepped (97.4% of live MC 26.3 moves!) with dy == 0 -> POS_FLAT_XZ (5 B!)
        assertTrue(builder.recordPacket(
            eFlat,
            new ClientboundMoveEntityPacket.Pos(
                101,
                new VecDelta.Stepped(List.of(
                    new VecDelta.Stepped.DeltaStep((short) 600, (short) 0, (short) -300, 1),
                    new VecDelta.Stepped.DeltaStep((short) 400, (short) 0, (short) -200, 1)
                )),
                true
            )
        ));

        // eRotAct -> ROT_ACT_ONLY (4 B)
        final ClientboundRotateHeadPacket rotOnly = mock(ClientboundRotateHeadPacket.class);
        when(rotOnly.getYHeadRot()).thenReturn(Mth.unpackDegrees((byte) 77));
        assertTrue(builder.recordPacket(eRotAct, rotOnly));
        assertTrue(builder.recordPacket(
            eRotAct, new ClientboundSwingAnimationPacket(105, InteractionHand.MAIN_HAND, new SwingAnimation(SwingAnimationType.WHACK, 6))
        ));

        // ePosRot -> POS_ROT (8 B)
        assertTrue(builder.recordPacket(
            ePosRot,
            new ClientboundMoveEntityPacket.PosRot(
                210, new VecDelta.Linear((short) 1200, (short) -200, (short) -1400), (byte) 64, (byte) 24, true
            )
        ));

        // eAbsSync -> CELL_ABS_POS (7 B, 3.9 mm precision replacing 40.4 B EntityPositionSyncPacket!)
        assertTrue(builder.recordPacket(
            eAbsSync,
            new ClientboundEntityPositionSyncPacket(
                315, PositionPath.of(new Vec3(24.75D, 102.25D, 9.5D)), 0.0F, 0.0F, true
            )
        ));

        // OrderlessBodyDict: two entities sharing the exact same UPDATE_ATTRIBUTES body -> 1 inline def + 2 x 4B BODY_REF!
        final byte[] sharedAttrBody = "minecraft:base_attack_speed:4.0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(builder.recordBodyDictPacket(eFull, DictEntityWaveCodec.BODY_KIND_ATTRIBUTES, sharedAttrBody, 0, sharedAttrBody.length));
        assertTrue(builder.recordBodyDictPacket(eFlat, DictEntityWaveCodec.BODY_KIND_ATTRIBUTES, sharedAttrBody, 0, sharedAttrBody.length));

        // Compact OP_WAYPOINT_WAVE (6 B/waypoint vs 48.7 B vanilla)
        builder.registerWaypointTarget(viewer);
        assertTrue(builder.recordWaypoint(eFull));
        assertTrue(builder.recordWaypoint(eFar));

        // eFar -> in cell (10, 3, 10), outside cubic range
        assertTrue(builder.recordPacket(
            eFar, new ClientboundMoveEntityPacket.Pos(777, new VecDelta.Linear((short) 8, (short) 0, (short) 8), true)
        ));

        assertEquals(7, builder.recordCount());
        assertEquals(2, builder.bodyRefCount());
        assertEquals(2, builder.entityCellCount());
        builder.prepareEntityCells();

        final byte[] wave = builder.buildCubicWaveForViewerCell(0, 12345, 1);
        assertNotNull(wave);
        final DictEntityWaveCodec.CubicWaveHeader wh = DictEntityWaveCodec.readCubicWaveHeader(wave);
        assertNotNull(wh);
        assertEquals(12345, wh.tickId());
        assertEquals(1, wh.cellCount(), "Out-of-range cubic cell (10,3,10) must be excluded from viewer's wave");

        final DictEntityWaveCodec.CellBlockHeader ch = DictEntityWaveCodec.readCellBlockHeader(wave, DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES);
        assertNotNull(ch);
        assertEquals(0, ch.cellX());
        assertEquals(3, ch.cellY());
        assertEquals(0, ch.cellZ());
        assertEquals(6, ch.entDictAddCount(), "First wave inlines the 6 newly learned entities in cell (0,3,0)");
        assertEquals(1, ch.bodyDictAddCount(), "Shared UPDATE_ATTRIBUTES body must be inlined only ONCE");
        assertEquals(1, ch.absPosCount());
        assertEquals(1, ch.posFlatCount());
        assertEquals(1, ch.rotActCount());
        assertEquals(1, ch.posTinyCount());
        assertEquals(1, ch.posRotCount());
        assertEquals(1, ch.posFullCount());
        assertEquals(1, ch.velZeroCount());
        assertEquals(1, ch.velQ6Count());
        assertEquals(2, ch.bodyRefCount());
        assertEquals(ch.nextBlockOffset(), wave.length);

        // Verify 7 B CELL_ABS_POS 3.9mm exact coordinate decode
        final DictEntityWaveCodec.CellAbsPosRecord rAbs = DictEntityWaveCodec.readCellAbsPos(wave, ch, 0);
        assertEquals(24.75D, rAbs.worldX(ch.cellX()), 0.005D);
        assertEquals(102.25D, rAbs.worldY(ch.cellY()), 0.02D);
        assertEquals(9.5D, rAbs.worldZ(ch.cellZ()), 0.005D);
        assertTrue(rAbs.onGround());

        // Verify 5 B POS_FLAT_XZ summed from VecDelta.Stepped (600+400=1000, -300-200=-500)
        final DictEntityWaveCodec.PosFlatRecord rFlat = DictEntityWaveCodec.readPosFlat(wave, ch, 0);
        assertEquals(1000, rFlat.dx());
        assertEquals(-500, rFlat.dz());

        // Verify other O(1) lanes
        assertEquals(77, DictEntityWaveCodec.readRotAct(wave, ch, 0).headYaw());
        final DictEntityWaveCodec.PosTinyRecord rTiny = DictEntityWaveCodec.readPosTiny(wave, ch, 0);
        assertEquals(40, rTiny.dx());
        assertEquals(-12, rTiny.dy());
        assertEquals(-44, rTiny.dz());
        final DictEntityWaveCodec.PosRotRecord rPosRot = DictEntityWaveCodec.readPosRot(wave, ch, 0);
        assertEquals(1200, rPosRot.dx());
        assertEquals(-200, rPosRot.dy());
        assertEquals(-1400, rPosRot.dz());
        final DictEntityWaveCodec.PosFullRecord rFull = DictEntityWaveCodec.readPosFull(wave, ch, 0);
        assertEquals(16, rFull.dx());
        assertEquals(55, rFull.headYaw());
        final DictEntityWaveCodec.VelQ6Record rVel = DictEntityWaveCodec.readVelQ6(wave, ch, 0);
        assertEquals(32, rVel.vxQ6());
        assertEquals(-32, rVel.vzQ6());
        final DictEntityWaveCodec.BodyRefRecord bRef0 = DictEntityWaveCodec.readBodyRef(wave, ch, 0);
        final DictEntityWaveCodec.BodyRefRecord bRef1 = DictEntityWaveCodec.readBodyRef(wave, ch, 1);
        assertEquals(DictEntityWaveCodec.BODY_KIND_ATTRIBUTES, bRef0.kind2());
        assertEquals(bRef0.bodySlot14(), bRef1.bodySlot14(), "Identical bodies must map to the same 14-bit body dict slot");
        assertNotNull(DictEntityWaveCodec.globalBodyDict().encodeSyncResponse(new short[] {(short) bRef0.bodySlot14()}));

        // Verify 6 B/waypoint OP_WAYPOINT_WAVE decode
        final byte[] wpWave = builder.buildWaypointWave(12345);
        assertNotNull(wpWave);
        final DictEntityWaveCodec.WaypointWaveHeader wpH = DictEntityWaveCodec.readWaypointWaveHeader(wpWave);
        assertNotNull(wpH);
        assertEquals(12345, wpH.tickId());
        assertEquals(2, wpH.waypointCount());
        assertEquals(12, DictEntityWaveCodec.readWaypointRecord(wpWave, wpH, 0).blockX());
        assertEquals(325, DictEntityWaveCodec.readWaypointRecord(wpWave, wpH, 1).blockX());

        // Stored-block Zlib (Deflater.NO_COMPRESSION) zero-LZ wrapper must inflate byte-identical via JDK Inflater
        final byte[] storedZlib = DictEntityWaveCodec.encodeStoredZlibBlocks(wave, 0, wave.length);
        final Inflater inflater = new Inflater();
        try {
            inflater.setInput(storedZlib);
            final byte[] inflated = new byte[wave.length + 16];
            final int inflatedLen = inflater.inflate(inflated);
            assertEquals(wave.length, inflatedLen);
            for (int i = 0; i < wave.length; i++) {
                assertEquals(wave[i], inflated[i]);
            }
        } finally {
            inflater.end();
        }

        // First flush sends OP_WAVE_CUBIC + OP_WAYPOINT_WAVE; second wave on warmed 64K/16K dicts emits 0 inline dict bytes!
        builder.flushAndReset(12345);
        assertEquals(2, emitted.size());
        assertTrue(emitted.get(0) instanceof ClientboundCustomPayloadPacket p0
            && p0.payload() instanceof DiscardedPayload d0
            && d0.data()[0] == DictEntityWaveCodec.OP_WAVE_CUBIC);
        assertTrue(emitted.get(1) instanceof ClientboundCustomPayloadPacket p1
            && p1.payload() instanceof DiscardedPayload d1
            && d1.data()[0] == DictEntityWaveCodec.OP_WAYPOINT_WAVE);
        assertEquals(0, builder.recordCount());

        emitted.clear();
        builder.registerTarget(viewer);
        assertTrue(builder.recordPacket(
            eTiny, new ClientboundMoveEntityPacket.Pos(99, new VecDelta.Linear((short) 4, (short) 0, (short) -4), true)
        ));
        assertTrue(builder.recordBodyDictPacket(eTiny, DictEntityWaveCodec.BODY_KIND_ATTRIBUTES, sharedAttrBody, 0, sharedAttrBody.length));
        builder.prepareEntityCells();
        final byte[] wave2 = builder.buildCubicWaveForViewerCell(0, 12346, 1);
        assertNotNull(wave2);
        final DictEntityWaveCodec.CellBlockHeader ch2 =
            DictEntityWaveCodec.readCellBlockHeader(wave2, DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES);
        assertNotNull(ch2);
        assertEquals(0, ch2.entDictAddCount(), "Warmed 64K orderless entity dict must inline 0 dict bytes");
        assertEquals(0, ch2.bodyDictAddCount(), "Warmed 16K orderless body dict must inline 0 dict bytes");
        assertEquals(1, ch2.posFlatCount(), "dy == 0 move must select 5 B POS_FLAT_XZ lane");
        assertEquals(1, ch2.bodyRefCount());
        assertEquals(
            DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES
                + DictEntityWaveCodec.CELL_BLOCK_HEADER_BYTES
                + DictEntityWaveCodec.LANE_POS_FLAT_BYTES
                + DictEntityWaveCodec.LANE_BODY_REF_BYTES,
            wave2.length
        );
        builder.flushAndReset(12346);
        assertEquals(1, emitted.size());
        assertEquals(0L, DictEntityWaveCodec.globalDict().evictionCount(), "64K dict must have zero evictions");
        assertEquals(0L, DictEntityWaveCodec.globalBodyDict().evictionCount(), "16K body dict must have zero evictions");
    }

    @Test
    void densityCohortBudgetStationarySkipAndAmbientPolicyScaleProgressivelyWithoutStarvingCombat() {
        // Progressive density/uplink knobs remain lossless when calm and tighten smoothly under pressure
        assertEquals(1, DictEntityWaveCodec.computeInCellCohortStride(40, 1.0D, 0));
        assertEquals(2, DictEntityWaveCodec.computeInCellCohortStride(100, 1.0D, 0));
        assertEquals(3, DictEntityWaveCodec.computeInCellCohortStride(160, 1.0D, 0));
        assertEquals(4, DictEntityWaveCodec.computeInCellCohortStride(240, 1.0D, 0));
        assertEquals(2, DictEntityWaveCodec.computeCubicRangeCells(100, 1.0D, 0));
        assertEquals(1, DictEntityWaveCodec.computeCubicRangeCells(200, 1.0D, 0));
        assertEquals(Integer.MAX_VALUE, BroadcastLodController.ambientBroadcastMaxRecipients(24, 1.0D));
        assertEquals(32, BroadcastLodController.ambientBroadcastMaxRecipients(64, 1.0D));
        assertEquals(12, BroadcastLodController.ambientBroadcastMaxRecipients(200, 1.0D));
        assertEquals(1.0D, BroadcastLodController.ambientBroadcastRadiusScale(24, 1.0D), 1.0E-6D);
        assertTrue(BroadcastLodController.ambientBroadcastRadiusScale(200, 1.0D) < 0.35D);

        // BroadcastLodController uplinkSevere tightens Ring 1 while keeping combatPinRadius intact (S-001)
        final BroadcastLodController lod = new BroadcastLodController();
        lod.beginTrackerTickWithBandwidth(250, 20.0D, true, 128, 96, 30.0D, 22.0D, 24, 64, 24, 1000, 950.0D);
        assertTrue(lod.ring1RadiusSq() < 24.0D * 24.0D, "Uplink-severe must tighten unpinned Ring 1 radius");
        assertEquals(24.0D * 24.0D, lod.combatPinRadiusSq(), 1.0E-6D, "Combat pin radius must remain 24b");

        final ServerPlayer viewerPlayer = mock(ServerPlayer.class);
        when(viewerPlayer.getX()).thenReturn(10.0D);
        when(viewerPlayer.getY()).thenReturn(100.0D);
        when(viewerPlayer.getZ()).thenReturn(10.0D);
        final ServerPlayerConnection viewer = new ServerPlayerConnection() {
            @Override
            public ServerPlayer getPlayer() {
                return viewerPlayer;
            }

            @Override
            public void send(final Packet<?> packet) {
            }
        };

        final Entity eCalm = mock(Entity.class);
        when(eCalm.getId()).thenReturn(501);
        when(eCalm.getUUID()).thenReturn(new UUID(501L, 1L));
        when(eCalm.getX()).thenReturn(14.5D);
        when(eCalm.getY()).thenReturn(100.0D);
        when(eCalm.getZ()).thenReturn(14.5D);

        final Entity eCombat = mock(Entity.class);
        when(eCombat.getId()).thenReturn(502);
        when(eCombat.getUUID()).thenReturn(new UUID(502L, 2L));
        when(eCombat.getX()).thenReturn(15.0D);
        when(eCombat.getY()).thenReturn(100.0D);
        when(eCombat.getZ()).thenReturn(15.0D);

        final DictEntityWaveCodec.TickWaveBuilder builder = new DictEntityWaveCodec.TickWaveBuilder();
        final ClientboundEntityPositionSyncPacket stationaryPkt = new ClientboundEntityPositionSyncPacket(
            501, PositionPath.of(new Vec3(14.5D, 100.0D, 14.5D)), 0.0F, 0.0F, true
        );

        // Tick 1: newly learned entity emits CELL_ABS_POS
        builder.registerTarget(viewer);
        assertTrue(builder.recordPacket(eCalm, stationaryPkt));
        builder.prepareEntityCells(1, 20, 1.0D, 0);
        final byte[] w1 = builder.buildCubicWaveForViewerCell(0, 1, 1, 20, 1.0D, 0);
        assertNotNull(w1);
        assertEquals(1, DictEntityWaveCodec.readCellBlockHeader(w1, DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES).absPosCount());
        builder.resetTick();

        // Tick 2: identical position -> skipped (0 bytes!)
        builder.registerTarget(viewer);
        assertTrue(builder.recordPacket(eCalm, stationaryPkt));
        builder.prepareEntityCells(2, 20, 1.0D, 0);
        assertEquals(null, builder.buildCubicWaveForViewerCell(0, 2, 1, 20, 1.0D, 0),
            "Stationary duplicate CELL_ABS_POS within keyframe window must emit 0 bytes");
        assertTrue(DictEntityWaveCodec.totalStationarySkips() >= 1L);
        builder.resetTick();

        // Tick 102 (>= 100 ticks elapsed): forced keyframe re-emits CELL_ABS_POS so client cannot drift
        builder.registerTarget(viewer);
        assertTrue(builder.recordPacket(eCalm, stationaryPkt));
        builder.prepareEntityCells(102, 20, 1.0D, 0);
        final byte[] wKf = builder.buildCubicWaveForViewerCell(0, 102, 1, 20, 1.0D, 0);
        assertNotNull(wKf);
        assertEquals(1, DictEntityWaveCodec.readCellBlockHeader(wKf, DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES).absPosCount());
        builder.resetTick();

        // Dense 240p crowd (inCellStride=4): combat entity with FLAG_HURT emits EVERY tick (4/4 = 20 Hz),
        // while background moving entity emits exactly 1/4 ticks (zero starvation, linear bandwidth)
        // Warm eCombat dict first
        builder.registerTarget(viewer);
        builder.recordPacket(eCombat, new ClientboundMoveEntityPacket.Pos(502, new VecDelta.Linear((short) 8, (short) 0, (short) 8), true));
        builder.prepareEntityCells(200, 20, 1.0D, 0);
        builder.resetTick();

        int calmHits = 0;
        int combatHits = 0;
        for (int t = 201; t < 205; t++) {
            builder.registerTarget(viewer);
            builder.recordPacket(eCalm, new ClientboundMoveEntityPacket.Pos(501, new VecDelta.Linear((short) 16, (short) 0, (short) 16), true));
            builder.recordPacket(eCombat, new ClientboundMoveEntityPacket.Pos(502, new VecDelta.Linear((short) 16, (short) 0, (short) 16), true));
            builder.recordPacket(eCombat, new ClientboundHurtAnimationPacket(502, 0.0F));
            builder.prepareEntityCells(t, 240, 0.20D, 2);
            final byte[] wt = builder.buildCubicWaveForViewerCell(0, t, 4, 240, 0.20D, 2);
            assertNotNull(wt);
            final DictEntityWaveCodec.CellBlockHeader h =
                DictEntityWaveCodec.readCellBlockHeader(wt, DictEntityWaveCodec.WAVE_CUBIC_HEADER_BYTES);
            assertNotNull(h);
            if (h.posFlatCount() > 0) {
                calmHits++;
            }
            if (h.posRotCount() > 0 || h.posFullCount() > 0) {
                combatHits++;
            }
            builder.resetTick();
        }
        assertEquals(1, calmHits, "Background entity in 240p crowd must emit exactly 1 out of 4 ticks");
        assertEquals(4, combatHits, "Combat-pinned hurt entity must emit all 4 out of 4 ticks (20 Hz lossless)");
    }

    @Test
    void orderlessEntityDictReclaimsRemovedAndStaleSlotsWithoutGhostSaturationLeak() {
        final DictEntityWaveCodec.OrderlessAtomicEntityDict dict = new DictEntityWaveCodec.OrderlessAtomicEntityDict();
        final boolean[] isNew = new boolean[1];
        final int[] curId = new int[1];
        final Entity stub = mock(Entity.class, org.mockito.Mockito.withSettings().stubOnly());
        when(stub.getUUID()).thenReturn(new UUID(1L, 2L));
        when(stub.getId()).thenAnswer(inv -> curId[0]);

        // 1. Simulate 100,000 transient entities (dropped items/arrows/mobs) spawning & despawning:
        //    must have ZERO null miss fallbacks (previously saturated 65,536 slots with ghosts!)
        for (int id = 1; id <= 100_000; id++) {
            curId[0] = id;
            final DictEntityWaveCodec.DictSlotEntry e = dict.getOrInsert(stub, isNew, 100);
            assertNotNull(e, "Transient entity " + id + " must not fail dict insertion after prior removals");
            assertTrue(isNew[0]);
            assertTrue(dict.removeEntity(id), "Despawn removal must reclaim slot immediately (S-002)");
        }
        assertEquals(0L, dict.missFallbackCount());

        // 2. Stale-timestamp failsafe: even if an unremoved ghost reached MAX_RESIDENT_HITS on all 4 ways,
        //    advancing coarseSec by >= 30s lets a live newcomer reclaim a slot on the very first touch!
        final int targetId = 777_777;
        final int targetHash = DictEntityWaveCodec.OrderlessAtomicEntityDict.mixEntityId(targetId);
        final int[] targetSlots = new int[4];
        for (int w = 0; w < 4; w++) {
            targetSlots[w] = DictEntityWaveCodec.OrderlessAtomicEntityDict.probeSlot16(targetHash, w);
        }
        int filled = 0;
        for (int probeId = 200_000; filled < 4 && probeId < 2_000_000; probeId++) {
            final int ph = DictEntityWaveCodec.OrderlessAtomicEntityDict.mixEntityId(probeId);
            final int s0 = DictEntityWaveCodec.OrderlessAtomicEntityDict.probeSlot16(ph, 0);
            for (int w = 0; w < 4; w++) {
                if (s0 == targetSlots[w] && dict.getSlot(s0) == null) {
                    curId[0] = probeId;
                    for (int rep = 0; rep < 20; rep++) {
                        dict.getOrInsert(stub, isNew, 100);
                    }
                    filled++;
                    break;
                }
            }
        }
        assertEquals(4, filled, "All 4 probe slots of targetId should be occupied by hot residents");

        // At t=105s (hot residents, < 30s old): targetId must NOT immediately evict hot residents on 1 hit
        curId[0] = targetId;
        assertEquals(null, dict.getOrInsert(stub, isNew, 105),
            "Hot live residents (<30s old) must remain protected against single-hit thrashing");

        // At t=140s (>= 30s untouched): stale residents become immediately evictable on first touch!
        final DictEntityWaveCodec.DictSlotEntry reclaimed = dict.getOrInsert(stub, isNew, 140);
        assertNotNull(reclaimed, "Stale unremoved ghost residents (>=30s untouched) must yield immediately");
        assertTrue(isNew[0]);
        assertEquals(targetId, reclaimed.entityId());
    }

    @Test
    void multipleConsecutivePacketsInEventLoopBucketClosePreviousPacketViewerEndBounds() {
        // Gate 1 regression test for multi-viewer-cell OP_WAVE_CUBIC flush into a shared EventLoopBucket
        final byte[] slab = new byte[128];
        Arrays.fill(slab, 0, 16, (byte) 0x11);
        Arrays.fill(slab, 16, 48, (byte) 0x22);

        final io.netty.channel.embedded.EmbeddedChannel ch0 = new io.netty.channel.embedded.EmbeddedChannel();
        final io.netty.channel.embedded.EmbeddedChannel ch1 = new io.netty.channel.embedded.EmbeddedChannel();
        try {
            ch0.pipeline().addLast("prepender", new io.netty.channel.ChannelOutboundHandlerAdapter());
            ch1.pipeline().addLast("prepender", new io.netty.channel.ChannelOutboundHandlerAdapter());
            final io.netty.channel.ChannelHandlerContext ctx0 = ch0.pipeline().context("prepender");
            final io.netty.channel.ChannelHandlerContext ctx1 = ch1.pipeline().context("prepender");

            final SharedBroadcastPacketEncoder.EventLoopBucket bucket =
                new SharedBroadcastPacketEncoder.EventLoopBucket();
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st0 =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState();
            final SharedBroadcastPacketEncoder.ChannelBroadcastState st1 =
                new SharedBroadcastPacketEncoder.ChannelBroadcastState();
            final int v0 = bucket.registerViewer(st0, ch0, ctx0, null);
            final int v1 = bucket.registerViewer(st1, ch1, ctx1, null);
            // Append two distinct slab slices back-to-back without manual finishCurrentPacket() between them
            bucket.appendDeliveryForPacket(v0, 0, 16);
            bucket.appendDeliveryForPacket(v1, 16, 32);

            final EventLoopBroadcastWave wave = bucket.snapshotAndReset(slab);
            assertNotNull(wave);
            assertEquals(16L, st0.accumulatedBroadcastBytes, "Per-viewer broadcast byte counter must credit exact slice bytes");
            assertEquals(32L, st1.accumulatedBroadcastBytes);
            wave.run();
            final io.netty.buffer.ByteBuf out0 = ch0.readOutbound();
            final io.netty.buffer.ByteBuf out1 = ch1.readOutbound();
            assertNotNull(out0);
            assertNotNull(out1);
            assertEquals(16, out0.readableBytes());
            assertEquals(32, out1.readableBytes());
            out0.release();
            out1.release();
        } finally {
            ch0.finishAndReleaseAll();
            ch1.finishAndReleaseAll();
        }
    }

    @Test
    void predictivePerClientQosIsolatesModdedClientsAndPreservesCloseCombat() {
        final RegionBandwidthLimiter limiter = new RegionBandwidthLimiter();
        final ServerPlayer vanillaPlayer = mock(ServerPlayer.class);
        final ServerPlayer moddedPlayer = mock(ServerPlayer.class);

        final OutboundBandwidthTelemetry.UplinkSnapshot unconstrained =
            OutboundBandwidthTelemetry.UplinkSnapshot.UNCONSTRAINED;
        final long t0 = 1_000_000_000L;

        // 1. Work-conserving default: uncapped server keeps both players at TIER_0_FULL
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL, limiter.evaluatePlayerQosTierWithConfig(
            vanillaPlayer, false, 100_000L, 150, 500, unconstrained, 0, 15, true, t0
        ));
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL, limiter.evaluatePlayerQosTierWithConfig(
            moddedPlayer, true, 15_000L, 150, 500, unconstrained, 0, 15, true, t0
        ));

        // 2. Equal fair-share per-player cap (400 kbps = 50,000 B/s) in a 150-entity town:
        //    - goldleaf-net (150 * 110 B/s = 16.5 KiB/s -> util 0.33) stays TIER_0_FULL
        //    - vanilla (150 * 760 B/s = 114 KiB/s -> util 2.28) steps to TIER_3_SEVERE
        final long t1 = t0 + 300_000_000L;
        final byte moddedTier = limiter.evaluatePlayerQosTierWithConfig(
            moddedPlayer, true, 4_000L, 150, 500, unconstrained, 400, 15, true, t1
        );
        final byte vanillaTier = limiter.evaluatePlayerQosTierWithConfig(
            vanillaPlayer, false, 30_000L, 150, 500, unconstrained, 400, 15, true, t1
        );
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL, moddedTier,
            "goldleaf-net client inside equal 50 KiB/s byte budget must remain TIER_0_FULL");
        assertEquals(RegionBandwidthLimiter.TIER_3_SEVERE, vanillaTier,
            "Vanilla client exceeding equal 50 KiB/s byte budget in 150-entity crowd must enter TIER_3_SEVERE");

        // 3. Hysteresis anti-oscillation: sub-250ms re-evaluation holds previous tier, and recovery uses hysteresis band
        assertEquals(RegionBandwidthLimiter.TIER_3_SEVERE, limiter.evaluatePlayerQosTierWithConfig(
            vanillaPlayer, false, 0L, 0, 500, unconstrained, 400, 15, true, t1 + 50_000_000L
        ), "Must not flap inside 250 ms hysteresis interval");
        assertEquals(RegionBandwidthLimiter.TIER_3_SEVERE,
            RegionBandwidthLimiter.transitionTierWithHysteresis(RegionBandwidthLimiter.TIER_3_SEVERE, 1.25D));
        assertEquals(RegionBandwidthLimiter.TIER_2_TIGHT,
            RegionBandwidthLimiter.transitionTierWithHysteresis(RegionBandwidthLimiter.TIER_3_SEVERE, 1.05D));
        assertEquals(RegionBandwidthLimiter.TIER_1_MODERATE,
            RegionBandwidthLimiter.transitionTierWithHysteresis(RegionBandwidthLimiter.TIER_1_MODERATE, 0.65D));
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL,
            RegionBandwidthLimiter.transitionTierWithHysteresis(RegionBandwidthLimiter.TIER_1_MODERATE, 0.55D));

        // 4. Unified chunk budget: goldleaf-net retains far more chunk send credit inside the same 50 KiB/s cap
        limiter.hasChunkSendCreditWithConfig(vanillaPlayer, false, 500, unconstrained, 400, 15, 0.20D, t1);
        limiter.hasChunkSendCreditWithConfig(moddedPlayer, true, 500, unconstrained, 400, 15, 0.20D, t1);
        limiter.consumeChunkSendBytes(vanillaPlayer, 80_000L);
        limiter.consumeChunkSendBytes(moddedPlayer, 80_000L);
        final long tRefill = t1 + 1_000_000_000L; // +1 s: vanilla refills 8 KiB/s floor (-6.2 KiB); modded refills ~33.5 KiB/s (+20.5 KiB)
        assertFalse(limiter.hasChunkSendCreditWithConfig(vanillaPlayer, false, 500, unconstrained, 400, 15, 0.20D, tRefill));
        assertTrue(limiter.hasChunkSendCreditWithConfig(moddedPlayer, true, 500, unconstrained, 400, 15, 0.20D, tRefill));

        // 5. S-001 close-combat safety: <= 12b always stays Ring 1 (20 Hz) even at TIER_3_SEVERE
        final BroadcastLodController lod = new BroadcastLodController();
        lod.beginTrackerTickWithConfig(200, 20.0D, true, 128, 96, 30.0D, 22.0D, 24, 64);
        assertEquals(BroadcastLodController.RING_1,
            lod.ringForDistanceSqForTier(10.0D * 10.0D, false, RegionBandwidthLimiter.TIER_3_SEVERE));
        assertTrue(BroadcastLodController.shouldDeliverToRingForTier(
            BroadcastLodController.RING_1, 42, 1001L, BroadcastLodController.PACKET_COSMETIC_POS,
            RegionBandwidthLimiter.TIER_3_SEVERE
        ));
        assertEquals(BroadcastLodController.RING_2,
            lod.ringForDistanceSqForTier(20.0D * 20.0D, false, RegionBandwidthLimiter.TIER_3_SEVERE));
        assertEquals(8, BroadcastLodController.ring2StrideForTier(
            RegionBandwidthLimiter.TIER_3_SEVERE, BroadcastLodController.PACKET_COSMETIC_POS
        ));
        assertEquals(1, BroadcastLodController.ring2StrideForTier(
            RegionBandwidthLimiter.TIER_0_FULL, BroadcastLodController.PACKET_COSMETIC_POS
        ));

        // 6. S-002 disconnect cleanup resets cached tier and EWMA
        limiter.removePlayer(vanillaPlayer);
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL, limiter.cachedPlayerQosTier(vanillaPlayer));
        assertEquals(0.0D, limiter.cachedPlayerEntityEwmaBps(vanillaPlayer), 1.0E-9D);
    }

    @Test
    void bodyDictEntryUsesArrayContentEqualityAndSafeToString() {
        final DictEntityWaveCodec.BodyDictEntry a = new DictEntityWaveCodec.BodyDictEntry(
            7, 1, 0x4007, 0x12345678, new byte[]{1, 2, 3, 4}
        );
        final DictEntityWaveCodec.BodyDictEntry b = new DictEntityWaveCodec.BodyDictEntry(
            7, 1, 0x4007, 0x12345678, new byte[]{1, 2, 3, 4}
        );
        final DictEntityWaveCodec.BodyDictEntry diffBytes = new DictEntityWaveCodec.BodyDictEntry(
            7, 1, 0x4007, 0x12345678, new byte[]{1, 2, 3, 5}
        );
        final DictEntityWaveCodec.BodyDictEntry diffSlot = new DictEntityWaveCodec.BodyDictEntry(
            8, 1, 0x4007, 0x12345678, new byte[]{1, 2, 3, 4}
        );
        assertEquals(a, a);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, diffBytes);
        assertNotEquals(a, diffSlot);
        assertNotEquals(a, "not-an-entry");
        assertTrue(a.toString().contains("bodyBytesLen=4"));
    }

    @Test
    void observedEntityEwmaPreventsRegionWideCrowdOverestimateFromClampingChunks() {
        final RegionBandwidthLimiter limiter = new RegionBandwidthLimiter();
        final ServerPlayer moddedPlayer = mock(ServerPlayer.class);
        final OutboundBandwidthTelemetry.UplinkSnapshot wan850 = new OutboundBandwidthTelemetry.UplinkSnapshot(
            500.0D, 500.0D, 0.0D, 850.0D, 0.0D, 0.59D, 0.0D, 0.70D, false, 1.0D, 1_000_000_000L
        );
        final long t0 = 1_000_000_000L;
        final long t1 = t0 + 300_000_000L;
        // First sample establishes timestamp; second sample observes 6 KiB/s real wire burn despite
        // a large region-wide entity count (1,200 entities -> 132 KiB/s coarse prediction).
        limiter.evaluatePlayerQosTierWithConfig(moddedPlayer, true, 0L, 1_200, 3_000, wan850, 0, 15, true, t0);
        final byte tier = limiter.evaluatePlayerQosTierWithConfig(
            moddedPlayer, true, 1_800L, 1_200, 3_000, wan850, 0, 15, true, t1
        );
        assertEquals(RegionBandwidthLimiter.TIER_0_FULL, tier,
            "Low observed entity EWMA (6 KiB/s) inside 30 KiB/s fair share must remain TIER_0_FULL");
        // Chunk send credit must refill near ~24 KiB/s (totalPlayerBudget - observedEwma), NOT 8 KiB/s floor.
        assertTrue(limiter.hasChunkSendCreditWithConfig(moddedPlayer, true, 3_000, wan850, 0, 15, 0.20D, t1));
        limiter.consumeChunkSendBytes(moddedPlayer, 75_000L);
        assertTrue(limiter.hasChunkSendCreditWithConfig(
            moddedPlayer, true, 3_000, wan850, 0, 15, 0.20D, t1 + 1_000_000_000L
        ), "Refill must use observed 6 KiB/s EWMA (~24 KiB/s chunk headroom) rather than 8 KiB/s floor");
    }
}
