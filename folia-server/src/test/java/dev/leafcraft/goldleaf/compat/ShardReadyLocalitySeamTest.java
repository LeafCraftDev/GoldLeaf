package dev.leafcraft.goldleaf.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi.DispatchOutcome;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Gate 1A tests for shard-ready seams: sealed {@link TypedLocalityIntent} wire codec round-trip,
 * receiver-side {@code (chainId, chainSeq)} idempotency deduplication, seam replica mutation
 * fencing, remote-leased section forwarding, and non-blocking Tier 4 remote read rejection
 * ({@code goldleaf-ADR-044} §7.2, §12 Gate 1A, {@code COMPAT-09}, {@code S-005}).
 */
final class ShardReadyLocalitySeamTest {

    private EngineManagedLocalityRouter router;
    private GlobalStatusPlane statusPlane;

    @BeforeEach
    void setUp() {
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        this.statusPlane = new GlobalStatusPlane();
        this.router = new EngineManagedLocalityRouter(3);
        PaperCompatStatusSpi.register(this.statusPlane);
        PaperCompatLocalitySpi.register(this.router);
    }

    @AfterEach
    void tearDown() {
        RegionShardFence.resetDefault();
        PaperCompatLocalitySpi.resetDefault();
        PaperCompatStatusSpi.resetDefault();
    }

    @Test
    void roundTripsAllSealedTypedLocalityIntentsAndDeduplicatesInboundFrames() throws IOException {
        final CausalTicket.Clock clock = this.router.ticketClock();
        final UUID playerId = UUID.randomUUID();
        final List<TypedLocalityIntent> samples = List.of(
            new TypedLocalityIntent.SendMessage(clock.newRoot("p:" + playerId), 11L, playerId, "hi", true),
            new TypedLocalityIntent.SetGameMode(clock.newRoot("p:" + playerId), 12L, playerId, 1),
            new TypedLocalityIntent.SetHealth(clock.newRoot("e:" + playerId), 13L, playerId, 15.5d),
            new TypedLocalityIntent.GiveExp(clock.newRoot("p:" + playerId), 14L, playerId, 25),
            new TypedLocalityIntent.KickPlayer(clock.newRoot("p:" + playerId), 15L, playerId, "bye"),
            new TypedLocalityIntent.DispatchCommand(clock.newRoot("c:1"), 16L, playerId, "world", 1, 64, 2, "say ok"),
            new TypedLocalityIntent.SetSingleBlock(clock.newRoot("b:1"), 17L, "world", 32, 70, -16, "minecraft:gold_block", true),
            new TypedLocalityIntent.TeleportEntity(clock.newRoot("e:" + playerId), 18L, playerId, "world_nether", 1.5d, 65.0d, 2.5d, 90.0f, -10.0f),
            new TypedLocalityIntent.VirtualScoreboardDelta(clock.newRoot("sb:1"), 19L, playerId, 99L, "kills", "Alice", 7, false)
        );

        final List<TypedLocalityIntent> accepted = new ArrayList<>();
        for (final TypedLocalityIntent sample : samples) {
            final byte[] wire = TypedLocalityIntent.encode(sample);
            final TypedLocalityIntent decoded = TypedLocalityIntent.decode(wire);
            assertEquals(sample, decoded);

            assertTrue(this.router.receiveRemoteIntentFrame(wire, accepted::add));
            // Duplicate re-delivery of the same (chainId, chainSeq) must be dropped idempotently.
            assertFalse(this.router.receiveRemoteIntentFrame(wire, accepted::add));
        }

        assertEquals(samples.size(), accepted.size());
        assertEquals(samples.size(), this.router.inboundDuplicatesDropped());
    }

    @Test
    void forwardsClass3IntentsTargetingSeamReplicaAndBlocksDirectReplicaNmsMutation() {
        final UUID remotePlayer = UUID.randomUUID();
        this.statusPlane.seedPlayerJoin(new PaperCompatStatusSpi.EntityStatusSnapshot(
            remotePlayer, "Bob", "world", 512.0d, 64.0d, 512.0d, 0.0f, 0.0f,
            20.0d, 20.0d, 20, 0, 0, true, true, true, "shard-east", 10L
        ));

        final List<String> forwardedShards = new ArrayList<>();
        final List<byte[]> forwardedPayloads = new ArrayList<>();
        this.router.setRemoteForwarder((shardId, payload) -> {
            forwardedShards.add(shardId);
            forwardedPayloads.add(payload);
            return true;
        });

        // Class 3 intent targeting a seam replica forwards cleanly to the authoritative shard.
        assertEquals(
            DispatchOutcome.FORWARDED_REMOTE_SHARD,
            PaperCompatLocalitySpi.dispatchPlayerMessage(remotePlayer, "Welcome to shard-east", false)
        );
        assertEquals(List.of("shard-east"), forwardedShards);
        assertEquals(1, forwardedPayloads.size());

        // Direct Class 4 NMS mutation against a seam replica fails closed (COMPAT-09, S-001, S-004).
        assertEquals(
            DispatchOutcome.REJECTED_REPLICA_MUTATION,
            this.router.guardDirectMutationOnPlayer(remotePlayer, true)
        );
        assertEquals(1L, this.router.replicaMutationsBlocked());
    }

    @Test
    void rejectsNonResidentTier4BlockingChunkReadsAndForwardsRemoteBlockIntents() {
        RegionShardFence.register(new RegionShardFence() {
            @Override
            public boolean isMergeFenced(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz,
                final int nx,
                final int nz
            ) {
                return true;
            }

            @Override
            public boolean isRemoteLeasedSection(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz
            ) {
                return sx == 10 && sz == 10;
            }

            @Override
            public String resolveRemoteShardId(
                final net.minecraft.server.level.ServerLevel world,
                final int sx,
                final int sz
            ) {
                return (sx == 10 && sz == 10) ? "shard-10-10" : null;
            }
        });

        // Resident in Tier 0-1 / local halo succeeds lock-free; non-resident remote chunk rejects blocking Tier 4 RPC (S-005).
        this.router.setChunkLocalityProbe((world, cx, cz) -> cx == 160 && cz == 160);
        assertEquals(DispatchOutcome.EXECUTED_INLINE, this.router.evaluateSyncCrossRegionChunkRead("world", 160, 160));
        assertEquals(DispatchOutcome.REJECTED_REMOTE_TIER4_BLOCKING, this.router.evaluateSyncCrossRegionChunkRead("world", 161, 161));
        assertEquals(1L, this.router.tier4BlockingReadsRejected());

        // Single-block intent targeting remote-leased section forwards over LSHD.
        final List<String> targets = new ArrayList<>();
        this.router.setRemoteForwarder((shard, frame) -> {
            targets.add(shard);
            return true;
        });
        assertEquals(
            DispatchOutcome.FORWARDED_REMOTE_SHARD,
            PaperCompatLocalitySpi.dispatchSingleBlockSet("world", 161 << 4, 64, 161 << 4, "minecraft:diamond_block", false)
        );
        assertEquals(List.of("shard-10-10"), targets);
    }
}
