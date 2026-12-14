package dev.leafcraft.goldleaf.compat;

import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowHandle;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowOutcome;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowParticipant;
import dev.leafcraft.goldleaf.compat.CompatEscrowSpi.EscrowStatus;
import dev.leafcraft.goldleaf.compat.CompatOperationConfig.CompletionOutcome;
import dev.leafcraft.goldleaf.compat.GoldLeafVirtualScoreboardManager.DeltaType;
import dev.leafcraft.goldleaf.compat.GoldLeafVirtualScoreboardManager.ScoreboardPacketDelta;
import dev.leafcraft.goldleaf.compat.intake.AffinitySchedulerBridge;
import dev.leafcraft.goldleaf.compat.intake.AffinitySchedulerBridge.ActorMailbox;
import dev.leafcraft.goldleaf.compat.intake.AffinitySchedulerBridge.AffinityLane;
import dev.leafcraft.goldleaf.compat.intake.AffinitySchedulerBridge.ResolvedAffinity;
import dev.leafcraft.goldleaf.compat.intake.GoldLeafContinuationBridge;
import dev.leafcraft.goldleaf.compat.intake.GoldLeafReflectionIntake;
import dev.leafcraft.goldleaf.compat.intake.InsertionOrderConcurrentMap;
import dev.leafcraft.goldleaf.compat.intake.NullSafeConcurrentMap;
import io.papermc.paper.spi.PaperCompatLocalitySpi;
import io.papermc.paper.spi.PaperCompatLocalitySpi.DispatchOutcome;
import io.papermc.paper.spi.PaperCompatStatusSpi;
import io.papermc.paper.spi.PaperScoreboardSpi.VirtualScoreboardState;
import io.papermc.paper.threadedregions.spi.RegionShardFence;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Comprehensive unit coverage for ADR-044 intake maps, reflection trampoline, affinity bridge,
 * continuation bridge, completion coordinator, in-place escrow, locality router, and virtual
 * scoreboards.
 */
final class CompatIntakeAndSpiCoverageTest {

    public static final class SampleTarget {
        public String label = "init";

        public String greet(final String who) {
            return "hi:" + who;
        }
    }

    public static final class ServerLevel {
        public Object unused;
    }

    public static final class MinecraftServer {
        public Object unused;
    }

    public static final class ChunkMap {
        public Object unused;
    }

    public static final class CraftServer {
        public Object unused;
    }

    @AfterEach
    void cleanupGlobalState() {
        PaperCompatLocalitySpi.resetDefault();
        PaperCompatStatusSpi.resetDefault();
        RegionShardFence.resetDefault();
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);
        AffinitySchedulerBridge.removePluginMailbox("cov-plugin");
    }

    @Test
    void nullSafeConcurrentMapCoversNullKeysValuesEntriesAndMutations() {
        final NullSafeConcurrentMap<String, String> empty = new NullSafeConcurrentMap<>(4);
        assertTrue(empty.isEmpty());
        assertEquals(0, empty.size());

        final Map<String, String> seed = new HashMap<>();
        seed.put(null, null);
        seed.put("k1", "v1");
        final NullSafeConcurrentMap<String, String> map = new NullSafeConcurrentMap<>(seed);
        assertEquals(2, map.size());
        assertFalse(map.isEmpty());
        assertTrue(map.containsKey(null));
        assertTrue(map.containsValue(null));
        assertNull(map.get(null));
        assertEquals("v1", map.get("k1"));

        assertNull(map.putIfAbsent(null, "nv"));
        assertNull(map.putIfAbsent("k2", null));
        assertTrue(map.containsKey("k2"));
        assertEquals("v1", map.put("k1", "v1b"));
        assertFalse(map.remove("k1", "wrong"));
        assertTrue(map.remove("k1", "v1b"));
        assertNull(map.remove("k2"));

        final Iterator<Map.Entry<String, String>> it = map.entrySet().iterator();
        assertTrue(it.hasNext());
        final Map.Entry<String, String> entry = it.next();
        assertNull(entry.getKey());
        assertNull(entry.getValue());
        assertNull(entry.setValue("updated"));
        assertEquals("updated", entry.getValue());
        assertEquals(entry, Map.entry("x", "y").equals(entry) ? null : new java.util.AbstractMap.SimpleEntry<>(null, "updated"));
        final Object notAnEntry = "not-an-entry";
        assertNotEquals(entry, notAnEntry);
        assertNotEquals(entry, new java.util.AbstractMap.SimpleEntry<>("other", "updated"));
        assertEquals("updated".hashCode(), entry.hashCode());
        assertEquals(1, map.entrySet().size());
        it.remove();
        assertTrue(map.isEmpty());

        map.put("z", "1");
        map.clear();
        assertTrue(map.isEmpty());

        final NullSafeConcurrentMap<String, String> fromNull = new NullSafeConcurrentMap<>((Map<String, String>) null);
        assertTrue(fromNull.isEmpty());
    }

    @Test
    void insertionOrderConcurrentMapPreservesOrderNullsAndSnapshotIteration() {
        final Map<String, String> seed = new LinkedHashMap<>();
        seed.put("first", "1");
        seed.put(null, null);
        seed.put("third", "3");
        final InsertionOrderConcurrentMap<String, String> map = new InsertionOrderConcurrentMap<>(seed);
        assertEquals(3, map.size());
        assertFalse(map.isEmpty());
        assertTrue(map.containsKey(null));
        assertEquals("1", map.get("first"));
        assertNull(map.get(null));
        assertEquals("3", map.remove("third"));
        assertEquals(2, map.entrySet().size());

        final List<String> keys = new ArrayList<>();
        for (final Map.Entry<String, String> e : map.entrySet()) {
            keys.add(e.getKey());
        }
        assertEquals(java.util.Arrays.asList("first", null), keys);

        map.clear();
        assertTrue(map.isEmpty());

        final InsertionOrderConcurrentMap<String, String> sized = new InsertionOrderConcurrentMap<>(8);
        sized.put("a", "b");
        assertEquals("b", sized.get("a"));
        final InsertionOrderConcurrentMap<String, String> fromNull =
            new InsertionOrderConcurrentMap<>((Map<String, String>) null);
        assertTrue(fromNull.isEmpty());
    }

    @Test
    void reflectionIntakeCoversNormalizationSentinelsMethodHandlesAndForbiddenChecks() throws Throwable {
        assertEquals(
            "org.bukkit.craftbukkit.CraftServer",
            GoldLeafReflectionIntake.normalizeClassName("org.bukkit.craftbukkit.v1_20_R3.CraftServer")
        );
        assertEquals(String.class, GoldLeafReflectionIntake.forName("java.lang.String"));
        assertEquals(
            Integer.class,
            GoldLeafReflectionIntake.forName("java.lang.Integer", false, Integer.class.getClassLoader())
        );

        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.forName("net.minecraft.network.Connection")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.forName("net.minecraft.network.Connection", false, null)
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.getDeclaredField(net.minecraft.network.Connection.class, "packetRing")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.getField(net.minecraft.network.Connection.class, "packetRing")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.getDeclaredMethod(net.minecraft.network.Connection.class, "toString")
        );
        assertThrows(
            SecurityException.class,
            () -> GoldLeafReflectionIntake.getMethod(net.minecraft.network.Connection.class, "toString")
        );

        final Field fEntityTick = GoldLeafReflectionIntake.getDeclaredField(ServerLevel.class, "entityTickList");
        final Field fProc = GoldLeafReflectionIntake.getField(MinecraftServer.class, "processQueue");
        final Field fEntityMap = GoldLeafReflectionIntake.getDeclaredField(ChunkMap.class, "entityMap");
        final Field fCraftQueue = GoldLeafReflectionIntake.getField(CraftServer.class, "processQueue");
        assertTrue(GoldLeafReflectionIntake.isSentinelField(fEntityTick));
        assertTrue(GoldLeafReflectionIntake.isSentinelField(fProc));
        assertTrue(GoldLeafReflectionIntake.isSentinelField(fEntityMap));
        assertTrue(GoldLeafReflectionIntake.isSentinelField(fCraftQueue));

        assertNotNull(GoldLeafReflectionIntake.getFieldValue(fEntityTick, null));
        assertNotNull(GoldLeafReflectionIntake.getFieldValue(fEntityMap, null));
        assertNotNull(GoldLeafReflectionIntake.getFieldValue(fProc, null));
        assertNotNull(GoldLeafReflectionIntake.getFieldValue(fCraftQueue, null));
        assertThrows(SecurityException.class, () -> GoldLeafReflectionIntake.setFieldValue(fProc, null, "x"));

        final Method mTps = GoldLeafReflectionIntake.getDeclaredMethod(CraftServer.class, "getTPS");
        final Method mOnline = GoldLeafReflectionIntake.getMethod(MinecraftServer.class, "getOnlinePlayers");
        assertTrue(GoldLeafReflectionIntake.isSentinelMethod(mTps));
        assertTrue(GoldLeafReflectionIntake.isSentinelMethod(mOnline));
        assertArrayEquals(new double[] {20.0D, 20.0D, 20.0D}, (double[]) GoldLeafReflectionIntake.invokeMethod(mTps, null));
        assertEquals(List.of(), GoldLeafReflectionIntake.invokeMethod(mOnline, null));
        assertThrows(
            IllegalStateException.class,
            () -> GoldLeafReflectionIntake.invokeMappedVirtualMethod("unknown#key")
        );

        final SampleTarget target = new SampleTarget();
        final Field normalField = GoldLeafReflectionIntake.getField(SampleTarget.class, "label");
        assertFalse(GoldLeafReflectionIntake.isSentinelField(normalField));
        assertEquals("init", GoldLeafReflectionIntake.getFieldValue(normalField, target));
        GoldLeafReflectionIntake.setFieldValue(normalField, target, "changed");
        assertEquals("changed", target.label);

        final Method normalMethod = GoldLeafReflectionIntake.getMethod(SampleTarget.class, "greet", String.class);
        assertFalse(GoldLeafReflectionIntake.isSentinelMethod(normalMethod));
        assertEquals("hi:leaf", GoldLeafReflectionIntake.invokeMethod(normalMethod, target, "leaf"));

        final MethodHandle mhSentinel = GoldLeafReflectionIntake.findVirtual(
            MethodHandles.lookup(),
            CraftServer.class,
            "getTPS",
            MethodType.methodType(double[].class)
        );
        final double[] mhTps = (double[]) mhSentinel.invoke(new CraftServer());
        assertEquals(3, mhTps.length);

        final MethodHandle mhNormal = GoldLeafReflectionIntake.findVirtual(
            MethodHandles.lookup(),
            SampleTarget.class,
            "greet",
            MethodType.methodType(String.class, String.class)
        );
        assertEquals("hi:mh", mhNormal.invoke(target, "mh"));
    }

    @Test
    void affinitySchedulerBridgeResolvesAllFieldKindsAndDrainsMailbox() {
        assertEquals(ResolvedAffinity.GLOBAL_DEFAULT, AffinitySchedulerBridge.resolveAffinity((Object) null));
        final Runnable plain = () -> {
        };
        assertEquals(AffinityLane.GLOBAL, AffinitySchedulerBridge.resolveAffinity(plain).lane());

        final World world = mock(World.class);
        final Entity entityA = mock(Entity.class);
        final Entity entityB = mock(Entity.class);
        final Location locValid = new Location(world, 10, 64, 20);
        final Location locNoWorld = new Location(null, 0, 0, 0);
        final Block block = mock(Block.class);
        when(block.getLocation()).thenReturn(locValid);
        final Block blockNullLoc = mock(Block.class);
        when(blockNullLoc.getLocation()).thenReturn(null);
        final Chunk chunk = mock(Chunk.class);
        when(chunk.getWorld()).thenReturn(world);
        when(chunk.getX()).thenReturn(2);
        when(chunk.getZ()).thenReturn(-3);
        final Chunk chunkNoWorld = mock(Chunk.class);
        when(chunkNoWorld.getWorld()).thenReturn(null);

        final Runnable entityTask = () -> entityA.isValid();
        final ResolvedAffinity rEntity = AffinitySchedulerBridge.resolveAffinity(entityTask);
        assertEquals(AffinityLane.ENTITY, rEntity.lane());
        assertSame(entityA, rEntity.entity());

        final Runnable locTask = () -> locValid.getX();
        assertEquals(AffinityLane.REGION, AffinitySchedulerBridge.resolveAffinity(locTask).lane());

        final Runnable nullWorldLocTask = () -> locNoWorld.getX();
        assertEquals(AffinityLane.GLOBAL, AffinitySchedulerBridge.resolveAffinity(nullWorldLocTask).lane());

        final Runnable blockTask = () -> block.getLocation();
        assertEquals(AffinityLane.REGION, AffinitySchedulerBridge.resolveAffinity(blockTask).lane());

        final Runnable blockNullTask = () -> blockNullLoc.getLocation();
        assertEquals(AffinityLane.GLOBAL, AffinitySchedulerBridge.resolveAffinity(blockNullTask).lane());

        final Runnable chunkTask = () -> chunk.getWorld();
        assertEquals(AffinityLane.REGION, AffinitySchedulerBridge.resolveAffinity(chunkTask).lane());

        final Runnable chunkNullTask = () -> chunkNoWorld.getWorld();
        assertEquals(AffinityLane.GLOBAL, AffinitySchedulerBridge.resolveAffinity(chunkNullTask).lane());

        final Runnable worldOnlyTask = () -> world.getName();
        final ResolvedAffinity rWorld = AffinitySchedulerBridge.resolveAffinity(worldOnlyTask);
        assertEquals(AffinityLane.GLOBAL, rWorld.lane());
        assertSame(world, rWorld.world());

        final Runnable multiTask = () -> {
            entityA.isValid();
            entityB.isValid();
            locValid.getX();
            block.getLocation();
            chunk.getWorld();
        };
        final ResolvedAffinity rMulti = AffinitySchedulerBridge.resolveAffinity(multiTask);
        assertEquals(AffinityLane.MULTI_TARGET_ESCROW, rMulti.lane());
        assertTrue(rMulti.distinctTargets() >= 2);

        final ActorMailbox mailbox = AffinitySchedulerBridge.mailboxForPlugin("cov-plugin");
        assertEquals("cov-plugin", mailbox.pluginName());
        assertThrows(
            IllegalStateException.class,
            () -> mailbox.enqueueNonCancellable(() -> {
            }, true, Runnable::run)
        );
        final AtomicInteger ran = new AtomicInteger();
        mailbox.enqueueNonCancellable(ran::incrementAndGet, false, Runnable::run);
        assertEquals(1, ran.get());
        assertEquals(0, mailbox.pendingSize());
        AffinitySchedulerBridge.removePluginMailbox(null);
        AffinitySchedulerBridge.removePluginMailbox("cov-plugin");
    }

    @Test
    void continuationBridgeCoversFallbackAndAsyncPaths() {
        final Entity entity = mock(Entity.class);
        final World world = mock(World.class);
        final Location dest = new Location(world, 1, 64, 1);

        // Engine-managed locality inactive -> synchronous teleport + tail
        final AtomicInteger tailCount = new AtomicInteger();
        when(entity.teleport(dest, PlayerTeleportEvent.TeleportCause.PLUGIN)).thenReturn(true);
        GoldLeafContinuationBridge.teleportThenRun(entity, dest, tailCount::incrementAndGet);
        assertEquals(1, tailCount.get());

        // Engine-managed locality active -> async path (success, false, failure)
        PaperCompatLocalitySpi.register(new PaperCompatLocalitySpi.Provider() {
            @Override
            public boolean isLocalityEnabled() {
                return true;
            }
        });
        when(entity.isValid()).thenReturn(true);
        when(entity.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.PLUGIN))
            .thenReturn(CompletableFuture.completedFuture(Boolean.TRUE));
        GoldLeafContinuationBridge.teleportThenRun(entity, dest, null, tailCount::incrementAndGet);
        assertEquals(2, tailCount.get());

        when(entity.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.COMMAND))
            .thenReturn(CompletableFuture.completedFuture(Boolean.FALSE));
        GoldLeafContinuationBridge.teleportThenRun(
            entity,
            dest,
            PlayerTeleportEvent.TeleportCause.COMMAND,
            tailCount::incrementAndGet
        );
        assertEquals(2, tailCount.get());

        when(entity.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.ENDER_PEARL))
            .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));
        GoldLeafContinuationBridge.teleportThenRun(
            entity,
            dest,
            PlayerTeleportEvent.TeleportCause.ENDER_PEARL,
            tailCount::incrementAndGet
        );
        assertEquals(2, tailCount.get());
    }

    @Test
    void compatCompletionCoordinatorAndEscrowCoverCommitRollbackWoundAndAborts() {
        final CompatCompletionCoordinator coord = new CompatCompletionCoordinator();
        assertNotNull(CompatCompletionCoordinator.global());
        assertNotNull(coord.orderingQueue());
        assertNotNull(coord.escrowSpi());
        assertNotNull(coord.waitForGraph());

        assertThrows(
            IllegalStateException.class,
            () -> coord.drainCompletions(CompatCompletionCoordinator.InboxLane.MID_TICK_READ_DRAIN, 10)
        );
        final CausalTicket.Clock clock = new CausalTicket.Clock(1);
        assertThrows(
            IllegalArgumentException.class,
            () -> new CompatOperationConfig(clock.newRoot("t"), "   ", 0L, () -> true, () -> {
            }, null, null)
        );

        final List<CompletionOutcome> outcomes = new ArrayList<>();
        final AtomicInteger committed = new AtomicInteger();
        final AtomicInteger rolledBack = new AtomicInteger();

        // 1. Successful commit advances epoch 0 -> 1
        assertTrue(coord.configure(new CompatOperationConfig(
            clock.newRoot("k"), "k", 0L, () -> true, committed::incrementAndGet, rolledBack::incrementAndGet, outcomes::add
        )));
        // 2. Epoch mismatch (expects 0, actual 1)
        assertTrue(coord.configure(new CompatOperationConfig(
            clock.newRoot("k"), "k", 0L, () -> true, committed::incrementAndGet, rolledBack::incrementAndGet, outcomes::add
        )));
        // 3. Precondition failed
        assertTrue(coord.configure(new CompatOperationConfig(
            clock.newRoot("k"), "k", -1L, () -> false, committed::incrementAndGet, rolledBack::incrementAndGet, outcomes::add
        )));
        assertEquals(3, coord.drainCompletions(CompatCompletionCoordinator.InboxLane.INTER_TICK_ENTITY, 16));
        assertEquals(1, committed.get());
        assertEquals(2, rolledBack.get());
        assertEquals(1L, coord.currentEpoch("k"));
        assertEquals(1L, coord.committedOps());
        assertEquals(2L, coord.rejectedOps());
        assertEquals(
            List.of(CompletionOutcome.COMMITTED, CompletionOutcome.EPOCH_MISMATCH, CompletionOutcome.PRECONDITION_FAILED),
            outcomes
        );

        // Escrow SPI full lifecycle
        final CompatEscrowSpi escrow = new CompatEscrowSpi();
        assertThrows(IllegalArgumentException.class, () -> escrow.beginEscrow(clock.newRoot("e"), List.of(), null));
        assertThrows(IllegalStateException.class, () -> escrow.commitEscrow(9999L));

        final UUID p1 = UUID.randomUUID();
        final UUID p2 = UUID.randomUUID();
        final EscrowHandle hCommit = escrow.beginEscrow(
            clock.newRoot("e1"),
            List.of(new SimpleParticipant("res:1", p1, 10L, true, false, false)),
            null
        );
        assertFalse(hCommit.isFinalized());
        assertEquals(1, escrow.activeEscrowCount());
        final EscrowOutcome outCommit = hCommit.commit();
        assertEquals(EscrowStatus.COMMITTED, outCommit.status());
        assertEquals(1, outCommit.committedParticipants());
        assertTrue(hCommit.isFinalized());
        assertEquals(outCommit, hCommit.future().join());
        assertEquals(1L, escrow.committedCount());

        // Participant throwing during commit fails closed and rolls back remaining
        final EscrowHandle hCommitFail = escrow.beginEscrow(
            clock.newRoot("e2"),
            List.of(
                new SimpleParticipant("res:2a", p1, 10L, true, true, false),
                new SimpleParticipant("res:2b", p2, 10L, true, false, false)
            ),
            null
        );
        assertEquals(EscrowStatus.ABORTED_PRECONDITION, hCommitFail.commit().status());

        // Disconnect / save abort hook
        final EscrowHandle hDisc = escrow.beginEscrow(
            clock.newRoot("e3"),
            List.of(new SimpleParticipant("res:3", p1, 20L, true, false, true)),
            null
        );
        assertEquals(0, escrow.abortOnPlayerDisconnectOrSave(UUID.randomUUID()));
        assertEquals(1, escrow.abortOnPlayerDisconnectOrSave(p1));
        assertEquals(EscrowStatus.ABORTED_DISCONNECT_OR_SAVE, hDisc.future().join().status());

        // Region split abort hook
        final EscrowHandle hSplit = escrow.beginEscrow(
            clock.newRoot("e4"),
            List.of(new SimpleParticipant("res:4", null, 30L, true, false, false)),
            null
        );
        assertEquals(0, escrow.abortOnRegionSplit(999L));
        assertEquals(1, escrow.abortOnRegionSplit(30L));
        assertEquals(EscrowStatus.ABORTED_REGION_SPLIT, hSplit.future().join().status());
        assertFalse(hSplit.abort(EscrowStatus.ABORTED_WOUNDED));

        // Resource contention with and without wait-for graph
        final CausalTicket older = clock.newRoot("older");
        final CausalTicket younger = clock.newRoot("younger");
        final CompatWaitForGraph wfg = new CompatWaitForGraph();
        final EscrowHandle hold = escrow.beginEscrow(
            older,
            List.of(new SimpleParticipant("shared:key", p1, 40L, true, false, false)),
            wfg
        );
        final EscrowHandle blockedNoWfg = escrow.beginEscrow(
            younger,
            List.of(new SimpleParticipant("shared:key", p2, 40L, true, false, false)),
            null
        );
        assertEquals(EscrowStatus.ABORTED_PRECONDITION, blockedNoWfg.future().join().status());
        final EscrowHandle wounded = escrow.beginEscrow(
            clock.newRoot("younger2"),
            List.of(new SimpleParticipant("shared:key", p2, 40L, true, false, false)),
            wfg
        );
        assertTrue(wounded.isFinalized());
        assertTrue(escrow.abortEscrowByChain(older.chainId(), EscrowStatus.ABORTED_WOUNDED));
        assertFalse(escrow.abortEscrowByChain(older.chainId(), EscrowStatus.ABORTED_WOUNDED));
        assertEquals(EscrowStatus.ABORTED_WOUNDED, hold.future().join().status());

        // Reserve returns false
        final EscrowHandle reserveFail = escrow.beginEscrow(
            clock.newRoot("rf"),
            List.of(new SimpleParticipant("res:rf", p1, 50L, false, false, false)),
            null
        );
        assertEquals(EscrowStatus.ABORTED_PRECONDITION, reserveFail.future().join().status());
        assertTrue(escrow.abortedCount() >= 5L);
    }

    @Test
    void engineManagedLocalityRouterAndVirtualScoreboardCoverAllBranches() throws IOException {
        final EngineManagedLocalityRouter router = new EngineManagedLocalityRouter(7);
        assertNotNull(EngineManagedLocalityRouter.global());
        assertNotNull(router.ticketClock());
        assertNotNull(router.localInbox());
        router.resetForTest();

        final UUID playerId = UUID.randomUUID();
        final UUID replicaId = UUID.randomUUID();
        final UUID retiredId = UUID.randomUUID();

        // Sync chunk read: local probe hit, remote lease rejection, strict mode
        router.setChunkLocalityProbe((w, cx, cz) -> cx == 1);
        assertEquals(DispatchOutcome.EXECUTED_INLINE, router.evaluateSyncCrossRegionChunkRead("world", 1, 0));
        final RegionShardFence fence = mock(RegionShardFence.class);
        when(fence.isRemoteLeasedSection(any(), Mockito.anyInt(), Mockito.anyInt())).thenReturn(true);
        when(fence.resolveRemoteShardId(any(), Mockito.anyInt(), Mockito.anyInt())).thenReturn("shard-remote");
        RegionShardFence.register(fence);
        assertEquals(
            DispatchOutcome.REJECTED_REMOTE_TIER4_BLOCKING,
            router.evaluateSyncCrossRegionChunkRead("world", 32, 32)
        );
        assertEquals(1L, router.tier4BlockingReadsRejected());

        // Replica & ownership guards
        router.setReplicaResolver(new EngineManagedLocalityRouter.ReplicaAuthorityResolver() {
            @Override
            public boolean isReplica(final UUID id) {
                return id.equals(replicaId);
            }

            @Override
            public @Nullable String resolveRemoteShard(final UUID id) {
                return id.equals(replicaId) ? "shard-2" : null;
            }
        });
        assertEquals(DispatchOutcome.REJECTED_REPLICA_MUTATION, router.guardDirectMutationOnPlayer(replicaId, true));
        assertEquals(DispatchOutcome.REJECTED_CLASS4_OWNERSHIP, router.guardDirectMutationOnPlayer(playerId, false));
        assertEquals(DispatchOutcome.EXECUTED_INLINE, router.guardDirectMutationOnPlayer(playerId, true));
        assertEquals(1L, router.inlineExecutions());
        assertEquals(1L, router.replicaMutationsBlocked());

        // Retired entity & unloading world
        router.setEntityRetiredCheck(retiredId::equals);
        router.setWorldUnloadingCheck("unloading"::equals);
        assertEquals(
            DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING,
            router.dispatchPlayerMessage(retiredId, "hi", false)
        );
        assertEquals(
            DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING,
            router.dispatchSingleBlockSet("unloading", 0, 64, 0, "minecraft:stone", false)
        );

        // Remote forwarding without and with forwarder
        assertEquals(
            DispatchOutcome.REJECTED_REPLICA_MUTATION,
            router.dispatchPlayerGamemode(replicaId, 1)
        );
        final AtomicReference<byte[]> sentFrame = new AtomicReference<>();
        router.setRemoteForwarder(EngineManagedLocalityRouter.toFrameForwarder((shard, bytes) -> sentFrame.set(bytes)));
        assertEquals(
            DispatchOutcome.FORWARDED_REMOTE_SHARD,
            router.dispatchPlayerHealth(replicaId, 18.0D)
        );
        assertEquals(1L, router.remoteShardForwards());
        assertNotNull(sentFrame.get());

        // Inbound frame dedup
        final AtomicInteger accepted = new AtomicInteger();
        assertTrue(router.receiveRemoteIntentFrame(sentFrame.get(), intent -> accepted.incrementAndGet()));
        assertFalse(router.receiveRemoteIntentFrame(sentFrame.get(), intent -> accepted.incrementAndGet()));
        assertEquals(1, accepted.get());
        assertEquals(1L, router.inboundDuplicatesDropped());

        // Remote block set via RegionShardFence
        assertEquals(
            DispatchOutcome.FORWARDED_REMOTE_SHARD,
            router.dispatchSingleBlockSet("world", 64, 64, 64, "minecraft:oak_planks", true)
        );

        // Local sub-tick dispatch (default inbox & custom dispatcher)
        RegionShardFence.resetDefault();
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, router.dispatchPlayerExp(playerId, 10));
        assertEquals(DispatchOutcome.ROUTED_LOCAL_SUB_TICK, router.dispatchPlayerKick(playerId, "bye"));
        assertEquals(
            DispatchOutcome.ROUTED_LOCAL_SUB_TICK,
            router.dispatchEntityCommand(null, "world", 0, 64, 0, "say hi")
        );
        router.setLocalDispatcher(intent -> false);
        assertEquals(
            DispatchOutcome.DROPPED_RETIRED_OR_UNLOADING,
            router.dispatchEntityCommand(playerId, null, 0, 0, 0, "say hi")
        );
        assertTrue(router.localSubTickDispatches() >= 3L);

        // Task affinity resolution
        assertEquals(PaperCompatLocalitySpi.TaskAffinity.GLOBAL_DEFAULT, router.resolveTaskAffinity(null));
        final Entity mockEntity = mock(Entity.class);
        final Runnable entityRun = () -> mockEntity.isValid();
        assertEquals(
            PaperCompatLocalitySpi.TaskAffinityLane.ENTITY,
            router.resolveTaskAffinity(entityRun).lane()
        );
        final World mockWorld = mock(World.class);
        final Location loc = new Location(mockWorld, 1, 64, 1);
        final Runnable regionRun = () -> loc.getX();
        assertEquals(
            PaperCompatLocalitySpi.TaskAffinityLane.REGION,
            router.resolveTaskAffinity(regionRun).lane()
        );

        // Strict locality mode
        System.setProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY, "true");
        assertEquals(
            DispatchOutcome.REJECTED_STRICT_MODE,
            router.evaluateSyncCrossRegionChunkRead("world", 0, 0)
        );
        assertEquals(
            DispatchOutcome.REJECTED_STRICT_MODE,
            router.dispatchPlayerMessage(playerId, "blocked", false)
        );
        System.clearProperty(PaperCompatLocalitySpi.STRICT_LOCALITY_PROPERTY);

        // Virtual scoreboard manager
        final GoldLeafVirtualScoreboardManager sb = new GoldLeafVirtualScoreboardManager();
        assertNotNull(GoldLeafVirtualScoreboardManager.global());
        final List<ScoreboardPacketDelta> deltas = new ArrayList<>();
        sb.setPacketSink(deltas::add);
        final AtomicBoolean coordinated = new AtomicBoolean();
        sb.setMainBoardCoordinator(r -> {
            coordinated.set(true);
            r.run();
        });
        sb.coordinateMainScoreboardMutation(() -> {
        });
        assertTrue(coordinated.get());
        sb.setMainBoardCoordinator(null);
        sb.coordinateMainScoreboardMutation(() -> {
        });

        final VirtualScoreboardState b1 = sb.createVirtualBoard();
        final VirtualScoreboardState b2 = sb.createVirtualBoard();
        assertThrows(
            IllegalArgumentException.class,
            () -> sb.assignPlayerToVirtualBoard(playerId, mock(VirtualScoreboardState.class))
        );
        sb.assignPlayerToVirtualBoard(playerId, b1);
        assertSame(b1, sb.getPlayerVirtualBoard(playerId));
        assertNull(sb.getPlayerVirtualBoard(null));

        assertTrue(b1.registerObjective("obj", "dummy", "Title"));
        assertFalse(b1.registerObjective("obj", "dummy", "Title"));
        assertTrue(b1.hasObjective("obj"));
        assertFalse(b1.hasObjective(null));
        assertEquals(java.util.Set.of("obj"), b1.objectiveNames());

        b1.setScore("obj", "alice", 42);
        assertEquals(42, b1.getScore("obj", "alice"));
        assertNull(b1.getScore("missing", "alice"));
        assertThrows(IllegalArgumentException.class, () -> b1.setScore("missing", "alice", 1));

        b1.setDisplaySlot("SIDEBAR", "obj");
        assertEquals("obj", b1.getObjectiveInSlot("SIDEBAR"));
        assertNull(b1.getObjectiveInSlot(null));
        assertThrows(IllegalArgumentException.class, () -> b1.setDisplaySlot("SIDEBAR", "missing"));
        b1.setDisplaySlot("SIDEBAR", null);
        assertNull(b1.getObjectiveInSlot("SIDEBAR"));

        b1.resetScores("alice");
        assertNull(b1.getScore("obj", "alice"));
        assertTrue(b1.unregisterObjective("obj"));
        assertFalse(b1.unregisterObjective("obj"));

        assertTrue(b1.registerTeam("red"));
        assertFalse(b1.registerTeam("red"));
        assertTrue(b1.hasTeam("red"));
        assertFalse(b1.hasTeam(null));
        assertEquals(java.util.Set.of("red"), b1.teamNames());
        b1.addTeamEntry("red", "alice");
        assertEquals(java.util.Set.of("alice"), b1.getTeamEntries("red"));
        assertEquals(java.util.Set.of(), b1.getTeamEntries("missing"));
        assertThrows(IllegalArgumentException.class, () -> b1.addTeamEntry("missing", "alice"));
        assertTrue(b1.removeTeamEntry("red", "alice"));
        assertFalse(b1.removeTeamEntry("missing", "alice"));
        assertTrue(b1.unregisterTeam("red"));
        assertFalse(b1.unregisterTeam("red"));
        assertEquals(1, b1.viewers().size());

        sb.assignPlayerToVirtualBoard(playerId, b2);
        assertEquals(0, b1.viewers().size());
        sb.clearPlayerVirtualBoard(null);
        sb.clearPlayerVirtualBoard(playerId);
        assertNull(sb.getPlayerVirtualBoard(playerId));
        assertTrue(deltas.stream().anyMatch(d -> d.type() == DeltaType.BOARD_CLEARED));
        sb.resetForTest();
    }

    private static final class SimpleParticipant implements EscrowParticipant {
        private final String key;
        private final @Nullable UUID playerId;
        private final long regionId;
        private final boolean reserveOk;
        private final boolean throwOnCommit;
        private final boolean throwOnRollback;

        SimpleParticipant(
            final String key,
            final @Nullable UUID playerId,
            final long regionId,
            final boolean reserveOk,
            final boolean throwOnCommit,
            final boolean throwOnRollback
        ) {
            this.key = key;
            this.playerId = playerId;
            this.regionId = regionId;
            this.reserveOk = reserveOk;
            this.throwOnCommit = throwOnCommit;
            this.throwOnRollback = throwOnRollback;
        }

        @Override
        public String resourceKey() {
            return this.key;
        }

        @Override
        public @Nullable UUID playerId() {
            return this.playerId;
        }

        @Override
        public long regionId() {
            return this.regionId;
        }

        @Override
        public boolean reserveInPlace(final long escrowId) {
            return this.reserveOk;
        }

        @Override
        public void commitAndClearFence(final long escrowId) {
            if (this.throwOnCommit) {
                throw new IllegalStateException("commit fault");
            }
        }

        @Override
        public void releaseFenceAndRollback(final long escrowId) {
            if (this.throwOnRollback) {
                throw new IllegalStateException("rollback fault");
            }
        }
    }
}
