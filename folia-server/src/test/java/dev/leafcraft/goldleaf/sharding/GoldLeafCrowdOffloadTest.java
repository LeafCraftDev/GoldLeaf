package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 1 tests for Same-Section Shared-World Crowd Offload spillover ({@code goldleaf-ADR-036}
 * §3.3, §3.4.3, A.1.3, A.1.6, A.6, {@code S-002}, {@code S-004}, {@code S-005}).
 */
class GoldLeafCrowdOffloadTest {

    @Test
    void codecsRoundTrip0x1E0x10v110x12v11And0x1Cv11AndRejectCorruptionFailClosed() throws Exception {
        final String secret = "crowd-offload-secret";

        // 0x1E FRAME_CROWD_OFFLOAD_SYNC round-trip + HMAC/CRC fail-closed
        final var offloadSync = new GoldLeafShardPeerTransport.CrowdOffloadSync(
            "minecraft:overworld",
            2,
            -3,
            "shard-primary",
            7L,
            80,
            500_000L,
            List.of("shard-offload-1", "shard-offload-2"),
            GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR,
            "",
            0,
            400_000L
        );
        final byte[] encoded1E = GoldLeafShardPeerTransport.encodeCrowdOffloadSync(offloadSync, secret);
        assertEquals(GoldLeafShardPeerTransport.FRAME_CROWD_OFFLOAD_SYNC, GoldLeafShardPeerTransport.peekFrameType(encoded1E));
        assertEquals(offloadSync, GoldLeafShardPeerTransport.decodeCrowdOffloadSync(encoded1E, secret));
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodeCrowdOffloadSync(encoded1E, "wrong-secret"));

        // 0x10 v1.1 HaloVoxelBatchV11 + 4-byte causal micro-deltas round-trip + CRC fail-closed
        final int microDelta = GoldLeafShardPeerTransport.packCausalMicroDelta(3, 11, 7, 15, 320, true);
        final var unpacked = GoldLeafShardPeerTransport.unpackCausalMicroDelta(microDelta);
        assertEquals(new GoldLeafShardPeerTransport.CausalMicroDelta(3, 11, 7, 15, 320, true), unpacked);
        final byte[] bulk = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        final var batch10 = new GoldLeafShardPeerTransport.HaloVoxelBatchV11(
            "minecraft:overworld",
            42L,
            GoldLeafShardPeerTransport.HALO_V11_FLAG_LCA_WIRE_ENCODED
                | GoldLeafShardPeerTransport.HALO_V11_FLAG_HAS_CAUSAL_MICRO_DELTAS,
            99L,
            0,
            bulk,
            new int[]{microDelta}
        );
        final byte[] encoded10 = GoldLeafShardPeerTransport.encodeHaloVoxelBatchV11(batch10);
        assertTrue(GoldLeafShardPeerTransport.isHaloVoxelBatchV11(encoded10));
        final var decoded10 = GoldLeafShardPeerTransport.decodeHaloVoxelBatchV11(encoded10);
        assertEquals("minecraft:overworld", decoded10.worldId());
        assertEquals(99L, decoded10.regionMutationSeq());
        assertTrue(decoded10.isLcaWireEncoded());
        assertTrue(decoded10.hasCausalMicroDeltas());
        assertArrayEquals(bulk, decoded10.payload());
        assertArrayEquals(new int[]{microDelta}, decoded10.causalMicroDeltas());
        final byte[] corrupted10 = encoded10.clone();
        corrupted10[corrupted10.length - 8] ^= 0x5A;
        assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodeHaloVoxelBatchV11(corrupted10));

        // 0x12 v1.1 CombatArbitration backward-compatible 22-byte rewind trailer
        final UUID victim = UUID.randomUUID();
        final UUID attacker = UUID.randomUUID();
        final var combatV11 = new GoldLeafShardPeerTransport.CombatArbitration(
            "minecraft:overworld",
            victim,
            attacker,
            6.5F,
            "minecraft:player_attack",
            false,
            false,
            GoldLeafShardPeerTransport.COMBAT_EXT_VERSION_V11,
            123_456L,
            45,
            88L,
            GoldLeafShardPeerTransport.COMBAT_FLAG_PRE_VERIFIED_REWIND
        );
        final byte[] encoded12 = GoldLeafShardPeerTransport.encodeCombatArbitration(combatV11);
        final var decoded12 = GoldLeafShardPeerTransport.decodeCombatArbitration(encoded12);
        assertEquals(combatV11, decoded12);
        assertTrue(decoded12.isPreVerifiedRewind());
        assertFalse(decoded12.isDefenseCancelled());

        // Legacy 0x12 v1 frame without trailer still decodes with extVersion == 0
        final var combatV1 = new GoldLeafShardPeerTransport.CombatArbitration(
            "minecraft:overworld", victim, attacker, 4.0F, "minecraft:player_attack", true, true
        );
        final var decodedV1 = GoldLeafShardPeerTransport.decodeCombatArbitration(
            GoldLeafShardPeerTransport.encodeCombatArbitration(combatV1)
        );
        assertEquals(0, decodedV1.extVersion());
        assertEquals(combatV1, decodedV1);

        // 0x1C v1.1 QuantizedKinematicBatchV11 (24-byte structs)
        final UUID p1 = UUID.randomUUID();
        final var sample = GoldLeafShardPeerTransport.QuantizedKinematic24B.fromWorldCoords(
            7, 1, -1, 520.25D, 64.5D, -500.75D, 90.0F, -15.0F, 90.0F,
            (byte) (GoldLeafShardPeerTransport.KINEMATIC_FLAG_ON_GROUND
                | GoldLeafShardPeerTransport.KINEMATIC_FLAG_RING2_DECIMATED),
            0.25D, -0.5D
        );
        final var batch1C = new GoldLeafShardPeerTransport.QuantizedKinematicBatchV11(
            "shard-offload-1",
            "minecraft:overworld",
            GoldLeafShardPeerTransport.KINEMATIC_SUBMODE_DIRECT_QUANTIZED,
            501L,
            1,
            -1,
            List.of(new GoldLeafShardPeerTransport.KinematicIdentityEntry(7, p1, "Alice")),
            List.of(sample)
        );
        final byte[] encoded1C = GoldLeafShardPeerTransport.encodeQuantizedKinematicBatchV11(batch1C);
        assertTrue(GoldLeafShardPeerTransport.isPlayerKinematicBatchV11(encoded1C));
        final var decoded1C = GoldLeafShardPeerTransport.decodeQuantizedKinematicBatchV11(encoded1C);
        assertEquals(batch1C, decoded1C);
        assertEquals(520.25D, decoded1C.samples().get(0).toWorldX(1), 0.001D);
        assertEquals(64.5D, decoded1C.samples().get(0).toWorldY(), 0.001D);
        assertEquals(-500.75D, decoded1C.samples().get(0).toWorldZ(-1), 0.001D);
        assertTrue(decoded1C.samples().get(0).isRing2Decimated());
    }

    @Test
    void scaleUpHysteresisOffloadAsReplicaStarRelayCoalescingAndScaleDown() {
        final AtomicLong clock = new AtomicLong(100_000L);
        final Map<String, GoldLeafShardEngine> nodes = new ConcurrentHashMap<>();
        final GoldLeafShardEngine primary = createNode("shard-primary", "eu-central", nodes, clock);
        final GoldLeafShardEngine offloadEu = createNode("shard-offload-eu", "eu-central", nodes, clock);
        final GoldLeafShardEngine offloadNa = createNode("shard-offload-na", "na-east", nodes, clock);

        final List<GoldLeafShardPeerTransport.HaloVoxelBatchV11> receivedV11 = new CopyOnWriteArrayList<>();
        offloadEu.setHaloBatchV11Listener(receivedV11::add);
        final List<GoldLeafShardPeerTransport.QuantizedKinematicBatchV11> relayedKinematics = new CopyOnWriteArrayList<>();
        offloadNa.setQuantizedKinematicsListener(relayedKinematics::add);

        try {
            // Exchange heartbeats so primary knows both peers' locales & health
            primary.broadcastHeartbeat(10_000, 12_000, 85, 50_000L);
            offloadEu.broadcastHeartbeat(8_000, 10_000, 5, 50_000L);
            offloadNa.broadcastHeartbeat(5_000, 6_000, 2, 50_000L);

            // Primary acquires section (0, 0) and replicates lease to peers via 0x13
            final var lease = primary.leaseTable().tryAcquireLease("minecraft:overworld", 0, 0, "shard-primary", 0L, 30_000L);
            assertNotNull(lease);
            final byte[] leaseFrame = GoldLeafShardPeerTransport.wrapPeerFrame(
                GoldLeafShardPeerTransport.encodeLeaseSync(lease),
                "crowd-secret"
            );
            offloadEu.onInboundFrame("shard-primary", leaseFrame);
            offloadNa.onInboundFrame("shard-primary", leaseFrame);

            // First pressure tick starts hold window (holdSec = 5s) -> no scale-up yet
            assertNull(primary.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 90, 25.0D));
            clock.addAndGet(5_000L);

            // Sustained pressure triggers scale-up; same-PoP offloadEu wins over lower-load offloadNa
            final var scaledUp = primary.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 90, 25.0D);
            assertNotNull(scaledUp);
            assertEquals(List.of("shard-offload-eu"), scaledUp.offloadShardIds());

            // Offload shard auto-ingested 0x1E, auto-subscribed (0x18), and is marked active offload member
            assertTrue(offloadEu.isActiveOffloadMemberForRegion("minecraft:overworld", 0, 0));
            assertTrue(offloadEu.isSubscribedToRegion("minecraft:overworld", 0, 0));

            // Offload-as-Replica (§3.4.3): active offload shard is designated RAID-1 backup
            assertEquals(List.of("shard-offload-eu"), primary.selectBackupShardsForRegion("minecraft:overworld", 0, 0));

            // 0x10 v1.1 coalescing buffer: bulk delta waits coalesceTicks=2, immediate causal flushes at once
            final long regionId = ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(0, 0);
            primary.crowdOffloadCoordinator().enqueueWorldDelta("minecraft:overworld", regionId, new byte[]{10, 20}, null, 1L);
            assertEquals(0, primary.flushCoalescedWorldDeltas(2L));
            assertEquals(1, primary.flushCoalescedWorldDeltas(3L));
            assertEquals(1, receivedV11.size());
            assertArrayEquals(new byte[]{10, 20}, receivedV11.get(0).payload());

            final int causal = GoldLeafShardPeerTransport.packCausalMicroDelta(0, 0, 1, 2, 64, true);
            primary.crowdOffloadCoordinator().enqueueWorldDelta("minecraft:overworld", regionId, new byte[]{30}, new int[]{causal}, 4L);
            assertEquals(1, primary.flushCoalescedWorldDeltas(4L));
            assertEquals(2, receivedV11.size());
            assertArrayEquals(new int[]{causal}, receivedV11.get(1).causalMicroDeltas());

            // Scale up a second offload shard so STAR_AGGREGATOR relay has another offload target
            clock.addAndGet(5_000L);
            offloadEu.broadcastHeartbeat(8_000, 10_000, 25, 50_000L);
            offloadNa.broadcastHeartbeat(5_000, 6_000, 2, 50_000L);
            final var scaledUp2 = primary.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 120, 38.0D);
            assertNotNull(scaledUp2);
            assertEquals(List.of("shard-offload-eu", "shard-offload-na"), scaledUp2.offloadShardIds());

            // Offload-eu sends DIRECT_QUANTIZED 0x1C v1.1 to primary -> primary relays STAR_AGGREGATED to offload-na
            final UUID playerUuid = UUID.randomUUID();
            final var qBatch = new GoldLeafShardPeerTransport.QuantizedKinematicBatchV11(
                "shard-offload-eu",
                "minecraft:overworld",
                GoldLeafShardPeerTransport.KINEMATIC_SUBMODE_DIRECT_QUANTIZED,
                10L,
                0,
                0,
                List.of(new GoldLeafShardPeerTransport.KinematicIdentityEntry(1, playerUuid, "Bob")),
                List.of(GoldLeafShardPeerTransport.QuantizedKinematic24B.fromWorldCoords(
                    1, 0, 0, 12.0D, 64.0D, 12.0D, 0.0F, 0.0F, 0.0F, (byte) 0, 0.0D, 0.0D
                ))
            );
            assertEquals(1, offloadEu.broadcastQuantizedKinematicsV11(qBatch, List.of("shard-primary")));
            assertEquals(1L, primary.starAggregatedKinematicsRelayed());
            assertEquals(1, relayedKinematics.size());
            assertEquals(GoldLeafShardPeerTransport.KINEMATIC_SUBMODE_STAR_AGGREGATED, relayedKinematics.get(0).subMode());

            // Stale leaseEpoch 0x1E is rejected fail-closed (S-004)
            final var staleRoster = new GoldLeafShardPeerTransport.CrowdOffloadSync(
                "minecraft:overworld", 0, 0, "shard-primary", lease.leaseEpoch() + 99L,
                80, clock.get() + 30_000L, List.of("shard-offload-eu"),
                GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, clock.get()
            );
            offloadEu.onInboundFrame(
                "shard-primary",
                GoldLeafShardPeerTransport.encodeCrowdOffloadSync(staleRoster, "crowd-secret")
            );
            assertTrue(offloadEu.crowdOffloadSyncsRejected() >= 1L);

            // Scale-down hysteresis (cooldownSec = 10s) removes offload shards when occupancy drops
            assertNull(primary.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 20, 12.0D));
            clock.addAndGet(10_000L);
            final var scaledDown = primary.evaluateCrowdOffloadForSection("minecraft:overworld", 0, 0, 20, 12.0D);
            assertNotNull(scaledDown);
            assertEquals(List.of("shard-offload-eu"), scaledDown.offloadShardIds());
        } catch (final IOException ex) {
            throw new RuntimeException(ex);
        } finally {
            primary.close();
            offloadEu.close();
            offloadNa.close();
        }
    }

    @Test
    void combatRewindWithDefenseCancelAndSetbackPurge() {
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
        final UUID victim = UUID.randomUUID();
        final UUID attackerLowPing = UUID.randomUUID();
        final UUID attackerHighPing = UUID.randomUUID();

        // Victim moved from x=10.0 at t=1000 to x=16.0 at t=1200 (moving away from attacker at x=9.0)
        coordinator.recordRemoteHitboxSample(victim, "minecraft:overworld", 10.0D, 64.0D, 0.0D, 1_000L);
        coordinator.recordRemoteHitboxSample(victim, "minecraft:overworld", 13.0D, 64.0D, 0.0D, 1_100L);
        coordinator.recordRemoteHitboxSample(victim, "minecraft:overworld", 16.0D, 64.0D, 0.0D, 1_200L);

        // At t=1200, live position (16.0) is out of 3.0 reach from x=9.0, but rewinding by 150ms -> x=11.5 (dist=2.5) passes!
        final var preVerified = coordinator.evaluateAttackerRewindPreFilter(
            victim, "minecraft:overworld", 9.0D, 64.0D, 0.0D, 3.0D, 200, 50, 200, 350, 1_200L
        );
        assertTrue(preVerified.preVerified());
        assertEquals(150, preVerified.clampedRewindMs());
        assertEquals(11.5D, preVerified.rewoundX(), 0.001D);

        // Clamped to combatRewindMaxMs=200 even if RTT=1000ms
        final var clamped = coordinator.evaluateAttackerRewindPreFilter(
            victim, "minecraft:overworld", 9.0D, 64.0D, 0.0D, 3.0D, 1_000, 100, 200, 350, 1_200L
        );
        assertEquals(200, clamped.clampedRewindMs());

        // SETBACK_PURGE immediately clears hitbox history so pre-setback ghosts cannot be hit
        coordinator.purgeHitboxHistory(victim);
        assertEquals(0, coordinator.getHitboxSampleCount(victim));
        assertFalse(coordinator.evaluateAttackerRewindPreFilter(
            victim, "minecraft:overworld", 9.0D, 64.0D, 0.0D, 3.0D, 200, 50, 200, 350, 1_200L
        ).preVerified());

        // Stage-2 deterministic ordering + hurt-time invulnerability + Defense-Cancel
        final var highPingIntent = new GoldLeafShardPeerTransport.CombatArbitration(
            "minecraft:overworld", victim, attackerHighPing, 5.0F, "minecraft:player_attack",
            false, false, 1, 1_150L, 90, 10L, GoldLeafShardPeerTransport.COMBAT_FLAG_PRE_VERIFIED_REWIND
        );
        final var lowPingIntent = new GoldLeafShardPeerTransport.CombatArbitration(
            "minecraft:overworld", victim, attackerLowPing, 5.0F, "minecraft:player_attack",
            false, false, 1, 1_150L, 20, 10L, GoldLeafShardPeerTransport.COMBAT_FLAG_PRE_VERIFIED_REWIND
        );
        final var openDefense = new CrowdOffloadCoordinator.VictimDefenseState(false, false, false, 0L, 10L);
        final var resolved = CrowdOffloadCoordinator.arbitratePrimaryCombatHits(
            List.of(highPingIntent, lowPingIntent), openDefense, 1_200L
        );
        assertEquals(2, resolved.size());
        assertEquals(attackerLowPing, resolved.get(0).attackerId());
        assertTrue(resolved.get(0).approved());
        // Second concurrent hit within 500ms hurt-time is defense-cancelled
        assertEquals(attackerHighPing, resolved.get(1).attackerId());
        assertFalse(resolved.get(1).approved());
        assertTrue(resolved.get(1).isDefenseCancelled());

        // Occluding block placed after intent's regionMutationSeq cancels the hit
        final var occludedDefense = new CrowdOffloadCoordinator.VictimDefenseState(false, false, false, 0L, 11L);
        final var occludedResult = CrowdOffloadCoordinator.arbitratePrimaryCombatHits(
            List.of(lowPingIntent), occludedDefense, 1_200L
        );
        assertFalse(occludedResult.get(0).approved());
        assertTrue(occludedResult.get(0).isDefenseCancelled());
    }

    @Test
    void threeRingLodRespectsLocalTaperingByteBudgetAndStaggerOffsets() {
        final List<CrowdOffloadCoordinator.ObserverTarget> crowd = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            crowd.add(new CrowdOffloadCoordinator.ObserverTarget(
                new UUID(0L, i + 1L),
                i * 1.5D,
                0.0D,
                i < 2
            ));
        }

        // 10 local same-shard players taper Ring 1 from 40 down to 30; budget 32768 B/s bounds total
        final var plan = CrowdOffloadCoordinator.classifyKinematics3RingLod(
            0.0D, 0.0D, 10, crowd, 40, 120, 4, 32_768, Set.of()
        );
        assertEquals(30, plan.ring1Live().size());
        assertEquals(120, plan.ring2Decimated().size());
        assertEquals(50, plan.ring3Culled().size());
        assertTrue(plan.estimatedBytesPerSec() <= 32_768);

        // Tighter byte budget forces earlier Ring 3 culling while preserving priority combat targets
        final var tightPlan = CrowdOffloadCoordinator.classifyKinematics3RingLod(
            0.0D, 0.0D, 0, crowd, 40, 120, 4, 2_400, Set.of()
        );
        assertTrue(tightPlan.estimatedBytesPerSec() <= 2_400);
        assertEquals(5, tightPlan.ring1Live().size()); // 5 * 480 B/s = 2400 B/s
        assertEquals(0, tightPlan.ring2Decimated().size());
        assertEquals(195, tightPlan.ring3Culled().size());

        // Stagger offsets distribute K=4 offload shards evenly across the 50ms tick window
        assertEquals(0L, CrowdOffloadCoordinator.computeStaggerOffsetMs(0, 4));
        assertEquals(12L, CrowdOffloadCoordinator.computeStaggerOffsetMs(1, 4));
        assertEquals(25L, CrowdOffloadCoordinator.computeStaggerOffsetMs(2, 4));
        assertEquals(37L, CrowdOffloadCoordinator.computeStaggerOffsetMs(3, 4));
    }

    @Test
    void idleSectionsRetainZeroHysteresisWindowsAndAbandonedPressureWindowsStayBounded() {
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();

        // 20,000 idle sections (neither under pressure nor releasing) must retain zero map entries (S-002)
        for (int i = 0; i < 20_000; i++) {
            final var action = coordinator.evaluateSectionHysteresis(
                new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", i, 0),
                5, 10.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 1_000L + i
            );
            assertEquals(CrowdOffloadCoordinator.HysteresisAction.NONE, action);
        }
        assertEquals(0, coordinator.trackedHysteresisWindowCount(), "Idle sections must never allocate hysteresis windows");

        // Returning from pressured -> neutral immediately removes the section's window
        final var activeKey = new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", 99, 99);
        coordinator.evaluateSectionHysteresis(activeKey, 90, 40.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 50_000L);
        assertEquals(1, coordinator.trackedHysteresisWindowCount());
        coordinator.evaluateSectionHysteresis(activeKey, 10, 12.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 51_000L);
        assertEquals(0, coordinator.trackedHysteresisWindowCount(), "Return to neutral must immediately reclaim window");

        // 10,000 abandoned pressured sections stay strictly bounded at MAX_HYSTERESIS_WINDOWS (4096)
        for (int i = 0; i < 10_000; i++) {
            coordinator.evaluateSectionHysteresis(
                new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", i, 1),
                95, 42.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 100_000L + i
            );
        }
        assertTrue(
            coordinator.trackedHysteresisWindowCount() <= CrowdOffloadCoordinator.MAX_HYSTERESIS_WINDOWS,
            "Abandoned hysteresis windows must remain <= " + CrowdOffloadCoordinator.MAX_HYSTERESIS_WINDOWS
        );

        // Idle TTL pruning reclaims stale abandoned windows cleanly
        final int pruned = coordinator.pruneExpiredHysteresisWindows(200_000L, 30_000L);
        assertTrue(pruned > 0);
        assertEquals(0, coordinator.trackedHysteresisWindowCount());
    }

    @Test
    void leakyHysteresisScalesUpUnder989PercentJitteryOverloadAndReclaimsWindowAfterDecay() {
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
        final var key = new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", 7, -3);

        // 98.9% overload: 89 samples at 45 ms (>= 40 ms), 1 sample at 39 ms (neutral) every 90 samples (100ms step, 5 min)
        int scaleUps = 0;
        long nowMs = 1_000_000L;
        for (int step = 0; step < 3_000; step++) {
            nowMs += 100L;
            final double mspt = (step % 90 == 89) ? 39.0D : 45.0D;
            final var action = coordinator.evaluateSectionHysteresis(
                key, 60, mspt, 0, 4, 80, 55, 40.0D, 10_000L, 15_000L, nowMs
            );
            if (action == CrowdOffloadCoordinator.HysteresisAction.SCALE_UP) {
                scaleUps++;
            }
        }
        assertTrue(scaleUps >= 20, "98.9% jittery overload must trigger SCALE_UP cleanly, got " + scaleUps);

        // Sustained neutral ticks decay remaining accumulator back to 0 and remove the window from the map
        for (int step = 0; step < 200; step++) {
            nowMs += 100L;
            coordinator.evaluateSectionHysteresis(
                key, 20, 15.0D, 0, 4, 80, 55, 40.0D, 10_000L, 15_000L, nowMs
            );
        }
        assertEquals(0, coordinator.trackedHysteresisWindowCount(), "Decayed neutral section window must be removed");
    }

    @Test
    void hysteresisReleaseScaleDownStaggerBoundariesAndClearCleanup() {
        final CrowdOffloadCoordinator coordinator = new CrowdOffloadCoordinator();
        assertEquals(0L, CrowdOffloadCoordinator.computeStaggerOffsetMs(0, 1));
        assertEquals(0L, CrowdOffloadCoordinator.computeStaggerOffsetMs(0, 0));

        final var key = new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", 3, 4);
        // Active offload count = 1, below releaseThreshold (55) and below msptThreshold (35.0) -> accumulates release -> SCALE_DOWN
        long nowMs = 10_000L;
        CrowdOffloadCoordinator.HysteresisAction lastAction = CrowdOffloadCoordinator.HysteresisAction.NONE;
        for (int step = 0; step < 12; step++) {
            nowMs += 1_000L;
            lastAction = coordinator.evaluateSectionHysteresis(
                key, 20, 15.0D, 1, 4, 80, 55, 35.0D, 5_000L, 10_000L, nowMs
            );
            if (lastAction == CrowdOffloadCoordinator.HysteresisAction.SCALE_DOWN) {
                break;
            }
        }
        assertEquals(CrowdOffloadCoordinator.HysteresisAction.SCALE_DOWN, lastAction);

        // pruneExpiredHysteresisWindows respects exact maxIdleMs boundary and clear() wipes state
        coordinator.clear();
        final var k2 = new CrowdOffloadCoordinator.SectionCoordKey("minecraft:overworld", 8, 9);
        coordinator.evaluateSectionHysteresis(k2, 90, 42.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 100_000L);
        assertEquals(0, coordinator.pruneExpiredHysteresisWindows(109_999L, 10_000L));
        assertEquals(1, coordinator.trackedHysteresisWindowCount());
        assertEquals(1, coordinator.pruneExpiredHysteresisWindows(110_000L, 10_000L));
        coordinator.evaluateSectionHysteresis(k2, 90, 42.0D, 0, 4, 80, 55, 35.0D, 5_000L, 10_000L, 120_000L);
        coordinator.clear();
        assertEquals(0, coordinator.trackedHysteresisWindowCount());
    }

    private static GoldLeafShardEngine createNode(
        final String nodeId,
        final String localeGroup,
        final Map<String, GoldLeafShardEngine> registry,
        final AtomicLong clock
    ) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.localeGroup = localeGroup;
        cfg.clusterSecret = "crowd-secret";
        cfg.clockSkewMaxMs = 30_000L;
        cfg.leaseTtlMs = 30_000L;
        cfg.placement.heartbeatIntervalMs = 2_000L;
        cfg.placement.heartbeatMissThreshold = 3;
        cfg.placement.replicationFactor = 2;
        cfg.placement.offloadAsReplica = true;
        cfg.crowdOffload.enabled = true;
        cfg.crowdOffload.playerThreshold = 80;
        cfg.crowdOffload.releaseThreshold = 55;
        cfg.crowdOffload.msptThreshold = 35.0D;
        cfg.crowdOffload.holdSec = 5;
        cfg.crowdOffload.cooldownSec = 10;
        cfg.crowdOffload.maxOffloadShardsPerSection = 4;
        cfg.crowdOffload.worldDeltaCoalesceTicks = 2;

        final Set<String> peers = new java.util.LinkedHashSet<>(List.of("shard-primary", "shard-offload-eu", "shard-offload-na"));
        peers.remove(nodeId);
        final GoldLeafShardLeaseTable leaseTable = new GoldLeafShardLeaseTable(nodeId, clock::get);
        final GoldLeafShardPeerTransport transport = GoldLeafShardPeerTransport.createLoopback(
            nodeId,
            peers,
            (targetId, frame) -> {
                final GoldLeafShardEngine target = registry.get(targetId);
                if (target != null) {
                    target.onInboundFrame(nodeId, frame);
                }
            }
        );
        final GoldLeafShardEngine engine = new GoldLeafShardEngine(
            cfg, leaseTable, transport, new LcaResidencyManager(64), clock::get
        );
        registry.put(nodeId, engine);
        return engine;
    }
}
