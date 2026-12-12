package dev.leafcraft.goldleaf.sharding;

import dev.leafcraft.goldleaf.compute.MassExplosionRaycastKernel;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import dev.leafcraft.goldleaf.storage.LcaResidencyManager;
import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoldLeafShardStateAndTelemetryCoverageTest {

    @Test
    void shardStateServiceRegistrationCaptureApplyAndErrorIsolation() {
        final AtomicLong clock = new AtomicLong(1_000L);
        final GoldLeafShardStateService service = new GoldLeafShardStateService(clock::get);

        assertFalse(service.isShardingActive());
        assertEquals("local", service.localShardId());
        assertNull(GoldLeafShardStateService.currentHandoffPlayer());
        assertEquals(0, service.unregisterAllForOwner(null));
        assertEquals(0, service.unregisterAllForOwner("   "));

        // Validation on blank contributorId / ownerId
        assertThrows(IllegalArgumentException.class, () -> service.registerContributor(new StubContributor("  ", "own", null, false)));
        assertThrows(IllegalArgumentException.class, () -> service.registerContributor(new StubContributor("id", "   ", null, false)));

        final UUID companionId = UUID.randomUUID();
        final ShardStateContributor.CompanionEntityRecord companion = new ShardStateContributor.CompanionEntityRecord(
            companionId,
            "minecraft:wolf",
            ShardStateContributor.CompanionRole.PET,
            1.5d,
            0.0d,
            -2.0d,
            new byte[]{10, 20}
        );
        final ShardStateContributor.StateContribution validContribution = new ShardStateContributor.StateContribution(
            ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT,
            7L,
            new byte[]{1, 2, 3},
            List.of(companion)
        );
        final StubContributor okContributor = new StubContributor("plugin:ok", "ownerA", validContribution, false);
        final StubContributor nullContributor = new StubContributor("plugin:null", "ownerA", null, false);
        final StubContributor throwingContributor = new StubContributor("plugin:boom", "ownerB", null, true);

        final UUID playerId = UUID.randomUUID();
        final CompoundTag emptySnap = new CompoundTag();
        assertEquals(0, service.capturePlayerContributions(playerId, "world", "shard-2", emptySnap));

        final ShardStateService.RegistrationHandle h1 = service.registerContributor(okContributor);
        final ShardStateService.RegistrationHandle h2 = service.registerContributor(nullContributor);
        final ShardStateService.RegistrationHandle h3 = service.registerContributor(throwingContributor);
        assertTrue(h1.isActive());
        assertEquals(3, service.registeredContributorIds().size());

        final CompoundTag snap = new CompoundTag();
        assertEquals(1, service.capturePlayerContributions(playerId, "world", "shard-2", snap));
        assertEquals(1L, service.contributionsCaptured());
        assertEquals(1L, service.contributorErrorsIsolated());

        // Apply valid snapshot
        assertEquals(1, service.applyPlayerContributions(playerId, "world", snap));
        assertEquals(1L, service.contributionsApplied());
        assertNotNull(okContributor.lastApplied.get());
        assertArrayEquals(new byte[]{1, 2, 3}, okContributor.lastApplied.get().payload());
        assertEquals(1, okContributor.lastApplied.get().companions().size());
        assertEquals(companionId, okContributor.lastApplied.get().companions().get(0).entityId());

        // Apply edge cases: null, missing key, non-compound root, empty entries, malformed entries
        assertEquals(0, service.applyPlayerContributions(playerId, "world", null));
        assertEquals(0, service.applyPlayerContributions(playerId, "world", new CompoundTag()));

        final CompoundTag nonCompoundRoot = new CompoundTag();
        nonCompoundRoot.putString(GoldLeafShardStateService.NBT_ROOT_KEY, "not-a-compound");
        assertEquals(0, service.applyPlayerContributions(playerId, "world", nonCompoundRoot));

        final CompoundTag emptyEntriesSnap = new CompoundTag();
        final CompoundTag emptyRoot = new CompoundTag();
        emptyRoot.put("Entries", new ListTag());
        emptyEntriesSnap.put(GoldLeafShardStateService.NBT_ROOT_KEY, emptyRoot);
        assertEquals(0, service.applyPlayerContributions(playerId, "world", emptyEntriesSnap));

        // Malformed entries: non-compound, blank Id, unknown contributor, bad Format, bad Role, throwing apply
        final CompoundTag malformedSnap = new CompoundTag();
        final CompoundTag mRoot = new CompoundTag();
        final ListTag mEntries = new ListTag();
        mEntries.add(StringTag.valueOf("bad-entry"));

        final CompoundTag blankIdEntry = new CompoundTag();
        blankIdEntry.putString("Id", "");
        mEntries.add(blankIdEntry);

        final CompoundTag unknownIdEntry = new CompoundTag();
        unknownIdEntry.putString("Id", "plugin:missing");
        mEntries.add(unknownIdEntry);

        final CompoundTag badFormatEntry = new CompoundTag();
        badFormatEntry.putString("Id", "plugin:ok");
        badFormatEntry.putInt("Format", 999);
        mEntries.add(badFormatEntry);

        final CompoundTag badRoleEntry = new CompoundTag();
        badRoleEntry.putString("Id", "plugin:ok");
        badRoleEntry.putInt("Format", 0);
        final ListTag badComps = new ListTag();
        badComps.add(StringTag.valueOf("not-compound-comp"));
        final CompoundTag badComp = new CompoundTag();
        badComp.putString("Type", "minecraft:wolf");
        badComp.putInt("Role", 999);
        badComps.add(badComp);
        badRoleEntry.put("Companions", badComps);
        mEntries.add(badRoleEntry);

        final CompoundTag throwingApplyEntry = new CompoundTag();
        throwingApplyEntry.putString("Id", "plugin:boom");
        throwingApplyEntry.putInt("Format", 0);
        mEntries.add(throwingApplyEntry);

        mRoot.put("Entries", mEntries);
        malformedSnap.put(GoldLeafShardStateService.NBT_ROOT_KEY, mRoot);
        assertEquals(0, service.applyPlayerContributions(playerId, "world", malformedSnap));
        assertTrue(service.contributorErrorsIsolated() >= 4L);

        // Close handle and unregisterAllForOwner
        h2.close();
        assertFalse(h2.isActive());
        h2.close(); // idempotent
        assertEquals(1, service.unregisterAllForOwner("ownerA"));
        assertFalse(h1.isActive());
        h3.close();
    }

    @Test
    void shardStateServiceSharedStateLwwListenersAndInboundSync() throws Exception {
        final AtomicLong clock = new AtomicLong(1_000L);
        final GoldLeafShardStateService service = new GoldLeafShardStateService(clock::get);

        final List<ShardStateService.SharedStateEntry> received = new ArrayList<>();
        final ShardStateService.RegistrationHandle goodSub = service.subscribeSharedState("ownerA", "economy", received::add);
        final ShardStateService.RegistrationHandle badSub = service.subscribeSharedState("ownerB", "economy", e -> {
            throw new IllegalStateException("listener boom");
        });
        assertTrue(goodSub.isActive());
        assertTrue(badSub.isActive());

        // Publish v1 @ t=1000
        assertTrue(service.publishSharedState("economy", "tax", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{1}));
        assertEquals(1L, service.sharedStatePublished());
        assertEquals(1, received.size());
        assertEquals(1L, service.contributorErrorsIsolated());

        // Older version rejected
        assertFalse(service.publishSharedState("economy", "tax", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 0L, new byte[]{0}));
        // Same version, same timestamp, same shardId rejected
        assertFalse(service.publishSharedState("economy", "tax", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{2}));
        // Same version, newer timestamp accepted
        clock.set(2_000L);
        assertTrue(service.publishSharedState("economy", "tax", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 1L, new byte[]{3}));
        // Newer version accepted
        assertTrue(service.publishSharedState("economy", "tax", ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT, 2L, new byte[]{4}));
        assertEquals(3, received.size());

        // Inbound 0x1B sync via attached engine
        final GoldLeafConfig.Sharding cfg1 = new GoldLeafConfig.Sharding();
        cfg1.enabled = true;
        cfg1.nodeId = "shard-b";
        final GoldLeafConfig.Sharding cfg2 = new GoldLeafConfig.Sharding();
        cfg2.enabled = true;
        cfg2.nodeId = "shard-z";
        try (GoldLeafShardPeerTransport t1 = GoldLeafShardPeerTransport.createLoopback("shard-b", Set.of("shard-z"), (tgt, f) -> {});
             GoldLeafShardPeerTransport t2 = GoldLeafShardPeerTransport.createLoopback("shard-z", Set.of("shard-b"), (tgt, f) -> {});
             GoldLeafShardEngine engine = new GoldLeafShardEngine(cfg1, new GoldLeafShardLeaseTable("shard-b"), t1, new LcaResidencyManager(64), clock::get);
             GoldLeafShardEngine engine2 = new GoldLeafShardEngine(cfg2, new GoldLeafShardLeaseTable("shard-z"), t2, new LcaResidencyManager(64), clock::get)) {
            service.attachEngine(engine);
            assertTrue(service.isShardingActive());
            assertEquals("shard-b", service.localShardId());

            // Valid inbound sync with higher version
            final byte[] p9 = new byte[]{9};
            final byte[] validFrame = GoldLeafShardPeerTransport.encodeSharedStateSync(
                new GoldLeafShardPeerTransport.SharedStateSync(
                    "economy", "tax", ShardStateContributor.PayloadFormat.FIELD_DELTA.ordinal(),
                    5L, 2_000L, "shard-z", GoldLeafShardPeerTransport.computeCrc32c(p9), p9
                )
            );
            engine.onInboundFrame("shard-z", validFrame);
            assertEquals(1L, service.sharedStateInboundApplied());

            // Tie-break by originShardId (shard-zz > shard-z at same version/timestamp)
            final byte[] p10 = new byte[]{10};
            final byte[] tieWinFrame = GoldLeafShardPeerTransport.encodeSharedStateSync(
                new GoldLeafShardPeerTransport.SharedStateSync(
                    "economy", "tax", ShardStateContributor.PayloadFormat.FIELD_DELTA.ordinal(),
                    5L, 2_000L, "shard-zz", GoldLeafShardPeerTransport.computeCrc32c(p10), p10
                )
            );
            engine.onInboundFrame("shard-zz", tieWinFrame);
            assertEquals(2L, service.sharedStateInboundApplied());

            // Unknown format ordinal -> ignored cleanly
            final byte[] p11 = new byte[]{11};
            final byte[] badFmtFrame = GoldLeafShardPeerTransport.encodeSharedStateSync(
                new GoldLeafShardPeerTransport.SharedStateSync(
                    "economy", "tax", 99, 6L, 3_000L, "shard-z", GoldLeafShardPeerTransport.computeCrc32c(p11), p11
                )
            );
            engine.onInboundFrame("shard-z", badFmtFrame);
            assertEquals(2L, service.sharedStateInboundApplied());

            // Switch engine and detach
            service.attachEngine(engine2);
            assertEquals("shard-z", service.localShardId());
            service.attachEngine(null);
            assertFalse(service.isShardingActive());
        }

        // Unsubscribe & clearAll
        assertEquals(1, service.unregisterAllForOwner("ownerB"));
        assertFalse(badSub.isActive());
        goodSub.close();
        assertFalse(goodSub.isActive());
        service.clearAll();
    }

    @Test
    void massExplosionRaycastKernelPackedBatchEqualityAndBitCounting() {
        final float[] resistances = new float[8 * 8 * 8];
        final List<MassExplosionRaycastKernel.ExplosionSpec> sources = List.of(
            new MassExplosionRaycastKernel.ExplosionSpec(4.0f, 4.0f, 4.0f, 4.0f, 12345)
        );
        final MassExplosionRaycastKernel.PackedBatch batch = MassExplosionRaycastKernel.packBatch(8, 8, 8, resistances, sources);
        MassExplosionRaycastKernel.executeCpu(
            batch.inputBuffer(),
            null,
            batch.outputBuffer(),
            batch.params(),
            batch.globalWorkItems()
        );
        final int count = batch.countDestroyedVoxels();
        assertTrue(count > 0);
        assertEquals(count, batch.decodeDestroyedVoxels().size());
        assertNotNull(batch.toDispatchRequest());

        final ByteBuffer in2 = ByteBuffer.allocateDirect(batch.inputBytes());
        final ByteBuffer out2 = ByteBuffer.allocateDirect(batch.outputBytes());
        final MassExplosionRaycastKernel.PackedBatch same = new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params().clone(), batch.globalWorkItems()
        );
        assertEquals(batch, batch);
        assertEquals(batch, same);
        assertEquals(batch.hashCode(), same.hashCode());
        assertTrue(batch.toString().contains("PackedBatch["));
        assertNotEquals(batch, "not-a-batch");
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            7, batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), 7, batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), 7, batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), 2,
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            in2, batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes() + 1, batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), out2, batch.outputBytes(),
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes() + 1,
            batch.params(), batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            new int[]{999}, batch.globalWorkItems()
        ));
        assertNotEquals(batch, new MassExplosionRaycastKernel.PackedBatch(
            batch.sizeX(), batch.sizeY(), batch.sizeZ(), batch.explosionCount(),
            batch.inputBuffer(), batch.inputBytes(), batch.outputBuffer(), batch.outputBytes(),
            batch.params(), batch.globalWorkItems() + 1
        ));
    }

    private static final class StubContributor implements ShardStateContributor {
        private final String contributorId;
        private final String ownerId;
        private final StateContribution toReturn;
        private final boolean fail;
        private final AtomicReference<StateContribution> lastApplied = new AtomicReference<>();

        private StubContributor(
            final String contributorId,
            final String ownerId,
            final StateContribution toReturn,
            final boolean fail
        ) {
            this.contributorId = contributorId;
            this.ownerId = ownerId;
            this.toReturn = toReturn;
            this.fail = fail;
        }

        @Override
        public String contributorId() {
            return this.contributorId;
        }

        @Override
        public String ownerId() {
            return this.ownerId;
        }

        @Override
        public StateContribution capturePlayerState(final PlayerStateContext context) {
            if (this.fail) {
                throw new IllegalStateException("capture boom");
            }
            return this.toReturn;
        }

        @Override
        public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
            if (this.fail) {
                throw new IllegalStateException("apply boom");
            }
            this.lastApplied.set(contribution);
        }
    }
}
