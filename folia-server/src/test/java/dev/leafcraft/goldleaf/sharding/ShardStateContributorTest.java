package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import io.papermc.paper.threadedregions.spi.PlayerStateDictionaryCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ShardStateContributor}, {@link ShardStateService},
 * {@link GoldLeafShardStateService}, and {@code 0x1B} replicated shared-server state sync
 * ({@code goldleaf-ADR-034}, {@code S-002}, {@code S-004}, {@code S-005}).
 */
class ShardStateContributorTest {

    @Test
    void playerContributionsAndCompanionsRoundTripOver0x15WithExceptionIsolation() throws Exception {
        final AtomicLong clock = new AtomicLong(10_000L);
        final GoldLeafConfig.Sharding cfgA = newShardingConfig("shard-a");
        final GoldLeafConfig.Sharding cfgB = newShardingConfig("shard-b");
        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine engineA = new GoldLeafShardEngine(
                cfgA, new GoldLeafShardLeaseTable("shard-a"), transportA, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine engineB = new GoldLeafShardEngine(
                cfgB, new GoldLeafShardLeaseTable("shard-b"), transportB, new LcaResidencyManager(64), clock::get
            )
        ) {
            refA.set(engineA);
            refB.set(engineB);

            final GoldLeafShardStateService serviceA = new GoldLeafShardStateService(clock::get);
            final GoldLeafShardStateService serviceB = new GoldLeafShardStateService(clock::get);
            serviceA.attachEngine(engineA);
            serviceB.attachEngine(engineB);

            final UUID playerId = UUID.randomUUID();
            final UUID petId = UUID.randomUUID();
            final UUID mountId = UUID.randomUUID();

            final AtomicReference<ShardStateContributor.StateContribution> receivedFence = new AtomicReference<>();
            final AtomicReference<ShardStateContributor.StateContribution> receivedDelta = new AtomicReference<>();
            final AtomicReference<ShardStateContributor.StateContribution> receivedCompanions = new AtomicReference<>();
            final AtomicReference<ShardStateContributor.PlayerStateContext> receivedCtx = new AtomicReference<>();

            final ShardStateContributor fenceContributor = new ShardStateContributor() {
                @Override
                public String contributorId() {
                    return "luckperms:cache-fence";
                }

                @Override
                public String ownerId() {
                    return "LuckPerms";
                }

                @Override
                public StateContribution capturePlayerState(final PlayerStateContext context) {
                    return StateContribution.ofPayload(
                        PayloadFormat.CACHE_FENCE_TOKEN,
                        42L,
                        "epoch=42".getBytes(StandardCharsets.UTF_8)
                    );
                }

                @Override
                public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
                    receivedCtx.set(context);
                    receivedFence.set(contribution);
                }
            };

            final ShardStateContributor deltaContributor = new ShardStateContributor() {
                @Override
                public String contributorId() {
                    return "essentials:userdata-delta";
                }

                @Override
                public String ownerId() {
                    return "EssentialsX";
                }

                @Override
                public StateContribution capturePlayerState(final PlayerStateContext context) {
                    return StateContribution.ofPayload(
                        PayloadFormat.FIELD_DELTA,
                        7L,
                        "{\"balance\":1500.5}".getBytes(StandardCharsets.UTF_8)
                    );
                }

                @Override
                public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
                    receivedDelta.set(contribution);
                }
            };

            final ShardStateContributor companionContributor = new ShardStateContributor() {
                @Override
                public String contributorId() {
                    return "mypet:companions";
                }

                @Override
                public String ownerId() {
                    return "MyPet";
                }

                @Override
                public StateContribution capturePlayerState(final PlayerStateContext context) {
                    return StateContribution.ofCompanions(
                        3L,
                        List.of(
                            new CompanionEntityRecord(
                                petId,
                                "minecraft:wolf",
                                CompanionRole.PET,
                                1.5D,
                                0.0D,
                                -0.75D,
                                new byte[]{1, 2, 3, 4}
                            ),
                            new CompanionEntityRecord(
                                mountId,
                                "minecraft:horse",
                                CompanionRole.MOUNT,
                                0.0D,
                                -0.5D,
                                0.0D,
                                new byte[]{9, 8, 7}
                            )
                        )
                    );
                }

                @Override
                public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
                    receivedCompanions.set(contribution);
                }
            };

            final ShardStateContributor failingContributor = new ShardStateContributor() {
                @Override
                public String contributorId() {
                    return "broken:plugin";
                }

                @Override
                public String ownerId() {
                    return "BrokenPlugin";
                }

                @Override
                public StateContribution capturePlayerState(final PlayerStateContext context) {
                    throw new IllegalStateException("simulated plugin failure");
                }
            };

            serviceA.registerContributor(fenceContributor);
            serviceA.registerContributor(deltaContributor);
            serviceA.registerContributor(companionContributor);
            serviceA.registerContributor(failingContributor);

            serviceB.registerContributor(fenceContributor);
            serviceB.registerContributor(deltaContributor);
            serviceB.registerContributor(companionContributor);

            final CompoundTag snapshotTag = new CompoundTag();
            snapshotTag.putFloat("Health", 18.0F);
            final int captured = serviceA.capturePlayerContributions(playerId, "minecraft:overworld", "shard-b", snapshotTag);
            assertEquals(3, captured, "All 3 healthy contributors must be captured despite 1 failing contributor");
            assertEquals(1L, serviceA.contributorErrorsIsolated(), "Failing contributor must be isolated (S-004)");

            final byte[] encoded = PlayerStateDictionaryCodec.encode(snapshotTag);
            engineA.onPlayerStateSnapshotReady(null, playerId, "shard-b", encoded);

            final byte[] wireReceived = engineB.consumePendingPlayerState(playerId);
            assertNotNull(wireReceived, "0x15 snapshot must arrive on shard-b");
            final CompoundTag decodedTag = PlayerStateDictionaryCodec.decode(wireReceived);
            assertEquals(18.0F, decodedTag.getFloat("Health").orElse(0.0F), 0.001F);

            final int applied = serviceB.applyPlayerContributions(playerId, "minecraft:overworld", decodedTag);
            assertEquals(3, applied);

            assertNotNull(receivedCtx.get());
            assertEquals("shard-b", receivedCtx.get().localShardId());
            assertEquals("shard-a", receivedCtx.get().remoteShardId());

            assertNotNull(receivedFence.get());
            assertEquals(ShardStateContributor.PayloadFormat.CACHE_FENCE_TOKEN, receivedFence.get().format());
            assertEquals(42L, receivedFence.get().version());
            assertArrayEquals("epoch=42".getBytes(StandardCharsets.UTF_8), receivedFence.get().payload());

            assertNotNull(receivedDelta.get());
            assertEquals(ShardStateContributor.PayloadFormat.FIELD_DELTA, receivedDelta.get().format());
            assertEquals(7L, receivedDelta.get().version());
            assertArrayEquals("{\"balance\":1500.5}".getBytes(StandardCharsets.UTF_8), receivedDelta.get().payload());

            assertNotNull(receivedCompanions.get());
            assertEquals(ShardStateContributor.PayloadFormat.COMPANION_ENTITIES, receivedCompanions.get().format());
            assertEquals(2, receivedCompanions.get().companions().size());
            assertEquals(petId, receivedCompanions.get().companions().get(0).entityId());
            assertEquals(ShardStateContributor.CompanionRole.PET, receivedCompanions.get().companions().get(0).role());
            assertArrayEquals(new byte[]{1, 2, 3, 4}, receivedCompanions.get().companions().get(0).nbtPayload());
            assertEquals(mountId, receivedCompanions.get().companions().get(1).entityId());
            assertEquals(ShardStateContributor.CompanionRole.MOUNT, receivedCompanions.get().companions().get(1).role());
        }
    }

    @Test
    void sharedServerStateReplicatesOver0x1BWithLwwConflictResolutionAndOwnerTeardown() throws Exception {
        final AtomicLong clock = new AtomicLong(50_000L);
        final GoldLeafConfig.Sharding cfgA = newShardingConfig("shard-a");
        final GoldLeafConfig.Sharding cfgB = newShardingConfig("shard-b");
        final AtomicReference<GoldLeafShardEngine> refA = new AtomicReference<>();
        final AtomicReference<GoldLeafShardEngine> refB = new AtomicReference<>();

        final GoldLeafShardPeerTransport transportA = GoldLeafShardPeerTransport.createLoopback(
            "shard-a",
            Set.of("shard-b"),
            (target, bytes) -> {
                if ("shard-b".equals(target) && refB.get() != null) {
                    refB.get().onInboundFrame("shard-a", bytes);
                }
            }
        );
        final GoldLeafShardPeerTransport transportB = GoldLeafShardPeerTransport.createLoopback(
            "shard-b",
            Set.of("shard-a"),
            (target, bytes) -> {
                if ("shard-a".equals(target) && refA.get() != null) {
                    refA.get().onInboundFrame("shard-b", bytes);
                }
            }
        );

        try (
            GoldLeafShardEngine engineA = new GoldLeafShardEngine(
                cfgA, new GoldLeafShardLeaseTable("shard-a"), transportA, new LcaResidencyManager(64), clock::get
            );
            GoldLeafShardEngine engineB = new GoldLeafShardEngine(
                cfgB, new GoldLeafShardLeaseTable("shard-b"), transportB, new LcaResidencyManager(64), clock::get
            )
        ) {
            refA.set(engineA);
            refB.set(engineB);

            final GoldLeafShardStateService serviceA = new GoldLeafShardStateService(clock::get);
            final GoldLeafShardStateService serviceB = new GoldLeafShardStateService(clock::get);
            serviceA.attachEngine(engineA);
            serviceB.attachEngine(engineB);

            assertTrue(serviceA.isShardingActive());
            assertEquals("shard-a", serviceA.localShardId());

            final CopyOnWriteArrayList<ShardStateService.SharedStateEntry> eventsB = new CopyOnWriteArrayList<>();
            final ShardStateService.RegistrationHandle subHandle = serviceB.subscribeSharedState(
                "Lands",
                "claims:lands",
                eventsB::add
            );
            assertTrue(subHandle.isActive());

            assertTrue(serviceA.publishSharedState(
                "claims:lands",
                "chunk:10:-4",
                ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT,
                10L,
                "owner=alice".getBytes(StandardCharsets.UTF_8)
            ));

            final ShardStateService.SharedStateEntry onB = serviceB.getSharedState("claims:lands", "chunk:10:-4");
            assertNotNull(onB);
            assertEquals(10L, onB.version());
            assertEquals("shard-a", onB.originShardId());
            assertArrayEquals("owner=alice".getBytes(StandardCharsets.UTF_8), onB.payload());
            assertEquals(1, eventsB.size());

            // Stale lower-version update must be rejected by LWW
            assertFalse(serviceB.publishSharedState(
                "claims:lands",
                "chunk:10:-4",
                ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT,
                9L,
                "stale".getBytes(StandardCharsets.UTF_8)
            ));
            assertArrayEquals("owner=alice".getBytes(StandardCharsets.UTF_8),
                serviceB.getSharedState("claims:lands", "chunk:10:-4").payload());

            // Newer version on shard-b replicates back to shard-a
            clock.addAndGet(50L);
            assertTrue(serviceB.publishSharedState(
                "claims:lands",
                "chunk:10:-4",
                ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT,
                11L,
                "owner=bob".getBytes(StandardCharsets.UTF_8)
            ));
            final ShardStateService.SharedStateEntry onA = serviceA.getSharedState("claims:lands", "chunk:10:-4");
            assertNotNull(onA);
            assertEquals(11L, onA.version());
            assertEquals("shard-b", onA.originShardId());
            assertArrayEquals("owner=bob".getBytes(StandardCharsets.UTF_8), onA.payload());

            // S-002 owner-scoped teardown removes both contributors and shared-state subscriptions
            final ShardStateService.RegistrationHandle contribHandle = serviceB.registerContributor(new ShardStateContributor() {
                @Override
                public String contributorId() {
                    return "lands:player-cache";
                }

                @Override
                public String ownerId() {
                    return "Lands";
                }
            });
            assertTrue(contribHandle.isActive());
            assertEquals(2, serviceB.unregisterAllForOwner("Lands"));
            assertFalse(subHandle.isActive());
            assertFalse(contribHandle.isActive());
            assertTrue(serviceB.registeredContributorIds().isEmpty());

            // S-004 CRC-32C corruption rejection on 0x1B frame
            final byte[] raw0x1B = GoldLeafShardPeerTransport.encodeSharedStateSync(
                new GoldLeafShardPeerTransport.SharedStateSync(
                    "mc:teams",
                    "red",
                    ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT.ordinal(),
                    1L,
                    clock.get(),
                    "shard-a",
                    GoldLeafShardPeerTransport.computeCrc32c(new byte[]{1, 2, 3}),
                    new byte[]{1, 2, 3}
                )
            );
            raw0x1B[raw0x1B.length - 1] ^= 0xFF;
            assertThrows(IOException.class, () -> GoldLeafShardPeerTransport.decodeSharedStateSync(raw0x1B));
        }
    }

    private static GoldLeafConfig.Sharding newShardingConfig(final String nodeId) {
        final GoldLeafConfig.Sharding cfg = new GoldLeafConfig.Sharding();
        cfg.enabled = true;
        cfg.nodeId = nodeId;
        cfg.storage.inlinePlayerStateHandoff = true;
        return cfg;
    }
}
