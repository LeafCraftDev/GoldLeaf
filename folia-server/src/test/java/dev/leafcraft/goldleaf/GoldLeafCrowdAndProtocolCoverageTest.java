package dev.leafcraft.goldleaf;

import dev.leafcraft.goldleaf.protocol.ClientProtocolHandler;
import dev.leafcraft.goldleaf.protocol.TechnicalProtocolRegistry;
import dev.leafcraft.goldleaf.sharding.CrowdOffloadCoordinator;
import dev.leafcraft.goldleaf.sharding.GoldLeafShardPeerTransport;
import dev.leafcraft.goldleaf.sharding.ShardPlacementPolicy;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafCrowdAndProtocolCoverageTest {

    @Test
    void crowdOffloadCoordinatorSelectionRostersHysteresisRewindAndArbitration() {
        assertTrue(CrowdOffloadCoordinator.selectOffloadCandidates("us-east", List.of(), true, 2).isEmpty());
        assertTrue(CrowdOffloadCoordinator.selectOffloadCandidates("us-east", null, true, 2).isEmpty());

        final List<CrowdOffloadCoordinator.OffloadCandidate> candidates = List.of(
            new CrowdOffloadCoordinator.OffloadCandidate("s-remote", "eu-west", false, false, true, 5.0, 1000),
            new CrowdOffloadCoordinator.OffloadCandidate("s-cold-sat", "us-east", false, false, false, 5.0, 1000),
            new CrowdOffloadCoordinator.OffloadCandidate("s-warm-hi", "us-east", true, false, true, 20.0, 1000),
            new CrowdOffloadCoordinator.OffloadCandidate("s-warm-lo-w1", "us-east", false, true, true, 10.0, 1000),
            new CrowdOffloadCoordinator.OffloadCandidate("s-warm-lo-w2", "us-east", false, true, true, 10.0, 2000),
            new CrowdOffloadCoordinator.OffloadCandidate("s-warm-lo-w2b", "us-east", false, true, true, 10.0, 2000)
        );
        final List<String> ranked = CrowdOffloadCoordinator.selectOffloadCandidates("us-east", candidates, true, 6);
        assertEquals("s-warm-lo-w2", ranked.get(0));
        assertEquals("s-warm-lo-w2b", ranked.get(1));
        assertEquals("s-warm-lo-w1", ranked.get(2));
        assertEquals("s-warm-hi", ranked.get(3));
        assertEquals("s-cold-sat", ranked.get(4));
        assertEquals("s-remote", ranked.get(5));

        final CrowdOffloadCoordinator coord = new CrowdOffloadCoordinator();
        final var roster = new GoldLeafShardPeerTransport.CrowdOffloadSync(
            "world", 0, 0, "p1", 1L, 50, 2000L, List.of("o1", "o2"),
            GoldLeafShardPeerTransport.TOPOLOGY_STAR_AGGREGATOR, "", 0, 1000L
        );
        assertFalse(coord.applyRoster(roster, 99L, 1000L));
        assertTrue(coord.applyRoster(roster, 1L, 1000L));
        assertEquals(1, coord.listActiveRosters(1500L).size());
        assertFalse(coord.isActiveOffloadMemberForRegion(null, 0, 0, "o1", 4, 1500L));
        assertFalse(coord.isActiveOffloadMemberForRegion("world", 0, 0, " ", 4, 1500L));
        assertFalse(coord.isActiveOffloadMemberForRegion("nether", 0, 0, "o1", 4, 1500L));
        assertTrue(coord.isActiveOffloadMemberForRegion("world", 0, 0, "o1", 4, 1500L));
        assertEquals(Set.of("o1", "o2"), coord.collectActiveOffloadShardsForRegion("world", 0, 0, 4, 1500L));
        assertTrue(coord.collectActiveOffloadShardsForRegion(null, 0, 0, 4, 1500L).isEmpty());
        // Expired roster is pruned
        assertFalse(coord.isActiveOffloadMemberForRegion("world", 0, 0, "o1", 4, 3000L));
        assertTrue(coord.listActiveRosters(3000L).isEmpty());

        // Hysteresis scale up & down
        final var secKey = new CrowdOffloadCoordinator.SectionCoordKey("world", 1, 2);
        assertEquals(CrowdOffloadCoordinator.HysteresisAction.NONE,
            coord.evaluateSectionHysteresis(secKey, 100, 40.0, 0, 2, 50, 20, 35.0, 5000L, 5000L, 1000L));
        assertEquals(CrowdOffloadCoordinator.HysteresisAction.SCALE_UP,
            coord.evaluateSectionHysteresis(secKey, 100, 40.0, 0, 2, 50, 20, 35.0, 5000L, 5000L, 7000L));
        assertEquals(CrowdOffloadCoordinator.HysteresisAction.NONE,
            coord.evaluateSectionHysteresis(secKey, 5, 10.0, 1, 2, 50, 20, 35.0, 5000L, 5000L, 8000L));
        assertEquals(CrowdOffloadCoordinator.HysteresisAction.SCALE_DOWN,
            coord.evaluateSectionHysteresis(secKey, 5, 10.0, 1, 2, 50, 20, 35.0, 5000L, 5000L, 14000L));

        // Rewind pre-filter
        final UUID victim = UUID.randomUUID();
        assertFalse(coord.evaluateAttackerRewindPreFilter(victim, "world", 0, 64, 0, 4.0, 40, 20, 150, 500, 1000L).preVerified());
        coord.recordRemoteHitboxSample(victim, "world", 1.0, 64.0, 0.0, 900L);
        coord.recordRemoteHitboxSample(victim, "world", 3.0, 64.0, 0.0, 1000L);
        assertEquals(2, coord.getHitboxSampleCount(victim));
        assertFalse(coord.evaluateAttackerRewindPreFilter(victim, "nether", 0, 64, 0, 4.0, 40, 20, 150, 500, 1000L).preVerified());
        assertTrue(coord.evaluateAttackerRewindPreFilter(victim, "world", 2.0, 64.0, 0.0, 4.0, 60, 20, 150, 500, 1000L).preVerified());
        assertFalse(coord.evaluateAttackerRewindPreFilter(victim, "world", 50.0, 64.0, 0.0, 4.0, 60, 20, 150, 500, 1000L).preVerified());
        coord.purgeHitboxHistory(null);
        coord.purgeHitboxHistory(victim);
        assertEquals(0, coord.getHitboxSampleCount(victim));

        // Primary combat hit arbitration
        assertTrue(CrowdOffloadCoordinator.arbitratePrimaryCombatHits(List.of(),
            new CrowdOffloadCoordinator.VictimDefenseState(false, false, false, 0L, 0L), 1000L).isEmpty());
        final UUID a1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final UUID a2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        final var hit1 = new GoldLeafShardPeerTransport.CombatArbitration("world", victim, a2, 5f, "player", false, false, 1, 1000L, 20, 5L, 0);
        final var hit2 = new GoldLeafShardPeerTransport.CombatArbitration("world", victim, a1, 5f, "player", false, false, 1, 1000L, 20, 5L, 0);
        final var hit3 = new GoldLeafShardPeerTransport.CombatArbitration("world", victim, a1, 5f, "player", false, false, 1, 1000L, 10, 5L, 0);
        final var res = CrowdOffloadCoordinator.arbitratePrimaryCombatHits(
            List.of(hit1, hit2, hit3),
            new CrowdOffloadCoordinator.VictimDefenseState(false, false, false, 0L, 0L),
            1100L
        );
        assertEquals(3, res.size());
        assertTrue(res.get(0).approved());
        assertTrue(res.get(1).isDefenseCancelled());
    }

    @Test
    void technicalProtocolRegistryAllLifecycleAndDispatchPaths() {
        final TechnicalProtocolRegistry reg = new TechnicalProtocolRegistry();
        final UUID player = UUID.randomUUID();
        assertTrue(reg.isEmpty());
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.NO_HANDLER, reg.dispatchIncoming(player, "test:ch", new byte[0], null, 1L));
        reg.onChannelRegister(player, "test:ch");
        reg.onPlayerJoin(player);
        reg.onPlayerTick(player);
        reg.onPlayerQuit(player);
        reg.unregister(null);

        assertThrows(IllegalArgumentException.class, () -> reg.register(new ClientProtocolHandler() {
            @Override public String namespace() { return "bad"; }
            @Override public Set<String> channelIds() { return Set.of(); }
            @Override public boolean onCustomPayload(UUID p, String ch, byte[] payload) { return true; }
        }));
        assertThrows(IllegalArgumentException.class, () -> reg.register(new ClientProtocolHandler() {
            @Override public String namespace() { return "bad2"; }
            @Override public Set<String> channelIds() { return Set.of("  "); }
            @Override public boolean onCustomPayload(UUID p, String ch, byte[] payload) { return true; }
        }));

        final AtomicInteger events = new AtomicInteger();
        final ClientProtocolHandler okHandler = new ClientProtocolHandler() {
            @Override public String namespace() { return "ok"; }
            @Override public Set<String> channelIds() { return Set.of("test:ok"); }
            @Override public String requiredPermission() { return "perm.ok"; }
            @Override public int maxPayloadBytes() { return 16; }
            @Override public boolean onCustomPayload(UUID p, String ch, byte[] payload) {
                if (payload.length == 1 && payload[0] == 99) {
                    throw new RuntimeException("boom");
                }
                return payload.length > 0 && payload[0] == 1;
            }
            @Override public void onChannelRegister(UUID p, String ch) { events.incrementAndGet(); }
            @Override public void onPlayerJoin(UUID p) { events.incrementAndGet(); }
            @Override public void onPlayerTick(UUID p) { events.incrementAndGet(); }
            @Override public void onPlayerQuit(UUID p) { events.incrementAndGet(); }
        };
        reg.register(okHandler);
        assertEquals(1, reg.registeredChannelsView().size());
        assertThrows(IllegalStateException.class, () -> reg.register(new ClientProtocolHandler() {
            @Override public String namespace() { return "dup"; }
            @Override public Set<String> channelIds() { return Set.of("test:ok"); }
            @Override public boolean onCustomPayload(UUID p, String ch, byte[] payload) { return true; }
        }));

        assertEquals(TechnicalProtocolRegistry.DispatchStatus.NO_HANDLER, reg.dispatchIncoming(player, "test:missing", new byte[0], null, 1L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.REJECTED_PERMISSION, reg.dispatchIncoming(player, "test:ok", new byte[]{1}, (u, perm) -> false, 1L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.REJECTED_OVERSIZED, reg.dispatchIncoming(player, "test:ok", null, (u, perm) -> true, 1L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.REJECTED_OVERSIZED, reg.dispatchIncoming(player, "test:ok", new byte[32], (u, perm) -> true, 1L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.HANDLED, reg.dispatchIncoming(player, "test:ok", new byte[]{1}, (u, perm) -> true, 1L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.REJECTED_MALFORMED, reg.dispatchIncoming(player, "test:ok", new byte[]{0}, (u, perm) -> true, 2L));
        assertEquals(TechnicalProtocolRegistry.DispatchStatus.HANDLER_ERROR, reg.dispatchIncoming(player, "test:ok", new byte[]{99}, (u, perm) -> true, 3L));
        assertEquals(1L, reg.handledCount());
        assertTrue(reg.rejectedCount() >= 4L);
        assertEquals(1, reg.trackedRateLimiters());

        // Lifecycle hooks + throwing handler isolation
        final ClientProtocolHandler throwingHandler = new ClientProtocolHandler() {
            @Override public String namespace() { return "throw"; }
            @Override public Set<String> channelIds() { return Set.of("test:throw"); }
            @Override public boolean onCustomPayload(UUID p, String ch, byte[] payload) { return true; }
            @Override public void onChannelRegister(UUID p, String ch) { throw new RuntimeException("reg"); }
            @Override public void onPlayerJoin(UUID p) { throw new RuntimeException("join"); }
            @Override public void onPlayerTick(UUID p) { throw new RuntimeException("tick"); }
            @Override public void onPlayerQuit(UUID p) { throw new RuntimeException("quit"); }
        };
        reg.register(throwingHandler);
        reg.onChannelRegister(player, "test:ok");
        reg.onChannelRegister(player, "test:throw");
        reg.onChannelRegister(player, "test:unknown");
        reg.onPlayerJoin(player);
        reg.onPlayerTick(player);
        reg.onPlayerQuit(player);
        assertEquals(4, events.get());

        reg.unregister(okHandler);
        reg.clear();
        assertTrue(reg.isEmpty());
    }

    @Test
    void shardPlacementPolicyValidationAndEdgeCases() {
        assertEquals(ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1, ShardPlacementPolicy.PolicyMode.parse(null));
        assertEquals(ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1, ShardPlacementPolicy.PolicyMode.parse(" "));
        assertEquals(ShardPlacementPolicy.PolicyMode.NONE, ShardPlacementPolicy.PolicyMode.parse("none"));
        assertEquals(ShardPlacementPolicy.PolicyMode.STATIC, ShardPlacementPolicy.PolicyMode.parse("STATIC"));
        assertEquals(ShardPlacementPolicy.PolicyMode.SPATIAL_DECLUSTERED_RAID1, ShardPlacementPolicy.PolicyMode.parse("other"));

        assertThrows(IllegalArgumentException.class, () -> new ShardPlacementPolicy.ShardCandidate(" ", "us", 1000, 0, 0.0, true));
        final var cand = new ShardPlacementPolicy.ShardCandidate("s1", " US-EAST ", 1, -5, Double.NaN, true);
        assertEquals("us-east", cand.localeGroup());
        assertEquals(ShardPlacementPolicy.MIN_CAPACITY_WEIGHT_MILLI, cand.capacityWeightMilli());
        assertEquals(0, cand.activePlayers());
        assertEquals(0.0, cand.msptMean());
        assertTrue(cand.isUnsaturated(10, 40.0));
        assertFalse(cand.isUnsaturated(0, 40.0));

        assertThrows(IllegalArgumentException.class, () -> new ShardPlacementPolicy.StaticTerritory(" ", 0, 1, 0, 1, "s1"));
        assertThrows(IllegalArgumentException.class, () -> new ShardPlacementPolicy.StaticTerritory("world", 0, 1, 0, 1, " "));
        assertThrows(IllegalArgumentException.class, () -> new ShardPlacementPolicy.StaticTerritory("world", 2, 1, 0, 1, "s1"));
        assertThrows(IllegalArgumentException.class, () -> new ShardPlacementPolicy.StaticTerritory("world", 0, 1, 2, 1, "s1"));
        final var st = new ShardPlacementPolicy.StaticTerritory("world", -1, 1, -1, 1, "s1");
        assertTrue(st.matches("world", 0, 0));
        assertFalse(st.matches("nether", 0, 0));
        assertFalse(st.matches("world", 5, 0));
        assertFalse(st.matches("world", 0, 5));
    }
}
