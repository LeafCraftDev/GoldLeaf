package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.server.ServerEntityLookup;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import io.papermc.paper.configuration.GlobalConfigTestingBase;
import io.papermc.paper.configuration.GlobalConfiguration;
import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.RegionizedTaskQueue;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.LevelCallback;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Regression suite for cross-region survival explorer flight and disconnect churn:
 * <ul>
 *   <li>Re-admission of demoted clean visual chunks into {@link ThreadedRegionizer} when
 *       {@link EntityLookup#moveEntity} or {@link EntityLookup#addEntity} reuses an existing empty
 *       {@link ChunkEntitySlices} ({@code goldleaf-ADR-046}, {@code REGION-04}, {@code F-001}).</li>
 *   <li>Rollback of {@link Entity#setPosRaw} coordinates when {@link EntityInLevelCallback#onMove}
 *       throws off-main ({@code F-001}, {@code S-004}).</li>
 *   <li>Null-safe {@link RegionizedWorldData#REGION_CALLBACK} {@code split()} resolution with
 *       entity-section fallback ({@code F-001}, {@code S-004}).</li>
 *   <li>Stale-snapshot guard and off-region disconnect rescheduling in
 *       {@link RegionizedWorldData#tickConnections} ({@code F-001}, {@code S-002}, {@code S-004}).</li>
 *   <li>Cross-region raytrace ownership guard in {@link ServerGamePacketListenerImpl#handlePunch}
 *       ({@code F-001}).</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-046
 * @trace REGION-04, REGION-05, F-001, S-002, S-004
 */
class CrossRegionFlightAndDisconnectSafetyTest {

    private static final ThreadedRegionizer.RegionCallbacks<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> NOOP_CALLBACKS =
        new ThreadedRegionizer.RegionCallbacks<>() {
            @Override
            public TickRegions.TickRegionSectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
                return null;
            }

            @Override
            public TickRegions.TickRegionData createNewData(
                final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> forRegion
            ) {
                final TickRegions.TickRegionData data = Mockito.mock(TickRegions.TickRegionData.class);
                Mockito.when(data.getRegionStats()).thenReturn(new TickRegions.RegionStats());
                return data;
            }

            @Override
            public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region) {
            }

            @Override
            public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region) {
            }

            @Override
            public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region) {
            }

            @Override
            public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region) {
            }

            @Override
            public void preMerge(
                final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> from,
                final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> into
            ) {
            }

            @Override
            public void preSplit(
                final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> from,
                final List<ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>> into
            ) {
            }
        };

    @BeforeAll
    static void bootstrapMinecraftRegistries() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (GlobalConfiguration.get() == null) {
            GlobalConfigTestingBase.setupGlobalConfigForTest(RegistryAccess.EMPTY);
        }
    }

    /**
     * Subclass stub avoiding {@code Mockito.mock(Connection.class)} so ByteBuddy inline advice does
     * not instrument {@link Connection} bytecode across the shared {@code GoldLeafTestSuite} JVM.
     */
    private static final class StubConnection extends Connection {
        private final AtomicBoolean connected = new AtomicBoolean(true);
        private Runnable tickAction;
        private int disconnectionCalls;

        StubConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        void setConnected(final boolean connected) {
            this.connected.set(connected);
        }

        void setTickAction(final Runnable tickAction) {
            this.tickAction = tickAction;
        }

        int disconnectionCalls() {
            return this.disconnectionCalls;
        }

        @Override
        public boolean isConnected() {
            return this.connected.get();
        }

        @Override
        public void tick() {
            if (this.tickAction != null) {
                this.tickAction.run();
            }
        }

        @Override
        public void handleDisconnection() {
            this.disconnectionCalls++;
        }
    }

    @AfterEach
    void tearDown() {
        PaperThreadingSpi.resetDefault();
    }

    private static void setField(final Object target, final String fieldName, final Object value) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                final Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName + " on " + target.getClass().getName());
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(final Object target, final String fieldName) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                final Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                return (T) f.get(target);
            } catch (final NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName + " on " + target.getClass().getName());
    }

    private static Entity newTestEntity(final ServerLevel level) {
        final EntityType<?> mockType = Mockito.mock(EntityType.class);
        Mockito.when(mockType.getDimensions()).thenReturn(net.minecraft.world.entity.EntityDimensions.fixed(0.6F, 1.8F));
        return new Entity(mockType, level) {
            @Override
            protected void defineSynchedData(final net.minecraft.network.syncher.SynchedEntityData.Builder builder) {
            }

            @Override
            public boolean hurtServer(final ServerLevel serverLevel, final net.minecraft.world.damagesource.DamageSource source, final float amount) {
                return false;
            }

            @Override
            protected void readAdditionalSaveData(final net.minecraft.world.level.storage.ValueInput input) {
            }

            @Override
            protected void addAdditionalSaveData(final net.minecraft.world.level.storage.ValueOutput output) {
            }
        };
    }

    private static ServerLevel mockLevel() throws Exception {
        final ServerLevel level = Mockito.mock(ServerLevel.class);
        final WorldConfiguration worldConfig = Mockito.mock(WorldConfiguration.class);
        worldConfig.hopper = Mockito.mock(WorldConfiguration.Hopper.class);
        worldConfig.misc = Mockito.mock(WorldConfiguration.Misc.class);
        worldConfig.entities = Mockito.mock(WorldConfiguration.Entities.class);
        worldConfig.entities.spawning = Mockito.mock(WorldConfiguration.Entities.Spawning.class);
        worldConfig.entities.spawning.despawnTime = new it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap<>();
        Mockito.when(level.paperConfig()).thenReturn(worldConfig);
        setField(level, "spigotConfig", Mockito.mock(org.spigotmc.SpigotWorldConfig.class));
        final net.minecraft.server.level.ServerChunkCache chunkCache =
            Mockito.mock(net.minecraft.server.level.ServerChunkCache.class);
        Mockito.when(level.getChunkSource()).thenReturn(chunkCache);
        final net.minecraft.server.MinecraftServer mcServer = Mockito.mock(net.minecraft.server.MinecraftServer.class);
        Mockito.when(level.getServer()).thenReturn(mcServer);
        final ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader chunkLoader =
            Mockito.mock(ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader.class);
        Mockito.when(level.moonrise$getPlayerChunkLoader()).thenReturn(chunkLoader);
        @SuppressWarnings("unchecked")
        final ResourceKey<Level> dimKey = Mockito.mock(ResourceKey.class);
        Mockito.when(dimKey.identifier()).thenReturn(Identifier.withDefaultNamespace("overworld"));
        Mockito.when(level.dimension()).thenReturn(dimKey);
        Mockito.when(level.getMinSectionY()).thenReturn(-4);
        Mockito.when(level.getMaxSectionY()).thenReturn(19);
        return level;
    }

    private static void runOnTickThread(
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> region,
        final RegionizedWorldData worldData,
        final ThrowingRunnable action
    ) throws Exception {
        final Class<?> runnerClass = Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler$TickThreadRunner");
        final Constructor<?> ctor = runnerClass.getDeclaredConstructor(ThreadGroup.class, Runnable.class, String.class);
        ctor.setAccessible(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread runner = (Thread) ctor.newInstance(
            Thread.currentThread().getThreadGroup(),
            (Runnable) () -> {
                try {
                    action.run();
                } catch (final Throwable t) {
                    failure.set(t);
                }
            },
            "TestTickThreadRunner"
        );
        setField(runner, "currentTickingRegion", region);
        setField(runner, "currentTickingWorldRegionizedData", worldData);
        runner.start();
        runner.join(10_000L);
        assertFalse(runner.isAlive(), "TickThreadRunner timed out");
        if (failure.get() != null) {
            if (failure.get() instanceof Exception ex) {
                throw ex;
            }
            if (failure.get() instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(failure.get());
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    void movingAndAddingEntityIntoDemotedVisualChunkReadmitsChunkToRegionizer() throws Exception {
        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(true);
        PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(true);

        final ServerLevel level = mockLevel();
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regioniser =
            new ThreadedRegionizer<>(8, 0.5D, 1, 1, 4, level, NOOP_CALLBACKS);
        setField(level, "regioniser", regioniser);

        // Admit chunk (0, 0): Region A owns active section (0, 0) AND empty halo section (1, 0) (chunks 16..31)
        regioniser.addChunk(0, 0);
        final ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regionA =
            regioniser.getRegionAtUnsynchronised(0, 0);
        assertNotNull(regionA);
        assertSame(regionA, regioniser.getRegionAtUnsynchronised(16, 0), "Empty halo section (1, 0) must belong to Region A");

        final ChunkTaskScheduler taskScheduler = Mockito.mock(ChunkTaskScheduler.class);
        final ChunkHolderManager holderManager = new ChunkHolderManager(level, taskScheduler);
        setField(taskScheduler, "chunkHolderManager", holderManager);
        Mockito.when(level.moonrise$getChunkTaskScheduler()).thenReturn(taskScheduler);
        final NearbyPlayers nearbyPlayers = new NearbyPlayers(level);
        Mockito.when(level.moonrise$getNearbyPlayers()).thenReturn(nearbyPlayers);

        final RegionizedWorldData worldData = new RegionizedWorldData(level, regionA.getData());
        Mockito.when(level.getCurrentWorldData()).thenReturn(worldData);

        // Place demoted Level 33 holders at (16, 0) and (17, 0) with paper$inRegioniser == 0
        final NewChunkHolder holder16 = new NewChunkHolder(level, 16, 0, taskScheduler);
        final NewChunkHolder holder17 = new NewChunkHolder(level, 17, 0, taskScheduler);
        setField(holder16, "paper$inRegioniser", 0);
        setField(holder17, "paper$inRegioniser", 0);
        final Field holdersField = ChunkHolderManager.class.getDeclaredField("chunkHolders");
        holdersField.setAccessible(true);
        final Object chunkHolders = holdersField.get(holderManager);
        final Method putMethod = chunkHolders.getClass().getMethod("put", long.class, Object.class);
        putMethod.invoke(chunkHolders, CoordinateUtils.getChunkKey(16, 0), holder16);
        putMethod.invoke(chunkHolders, CoordinateUtils.getChunkKey(17, 0), holder17);

        @SuppressWarnings("unchecked")
        final LevelCallback<Entity> worldCallback = Mockito.mock(LevelCallback.class);
        final ServerEntityLookup lookup = new ServerEntityLookup(level, worldCallback);

        // Pre-populate EntityLookup with existing empty ChunkEntitySlices at (15, 0), (16, 0), and (17, 0)
        // mirroring the state left after NewChunkHolder#paper$tryDemoteFromRegioniser()
        final ChunkEntitySlices slices15 = new ChunkEntitySlices(level, 15, 0, FullChunkStatus.ENTITY_TICKING, null, -4, 19);
        final ChunkEntitySlices slices16 = new ChunkEntitySlices(level, 16, 0, FullChunkStatus.FULL, null, -4, 19);
        final ChunkEntitySlices slices17 = new ChunkEntitySlices(level, 17, 0, FullChunkStatus.FULL, null, -4, 19);
        lookup.addChunk(15, 0, slices15);
        lookup.addChunk(16, 0, slices16);
        lookup.addChunk(17, 0, slices17);

        final Entity mover = newTestEntity(level);
        mover.setUUID(UUID.randomUUID());
        mover.setId(1001);
        mover.setPosRaw(15 * 16 + 8.0, 64.0, 8.0, true);
        ((ChunkSystemEntity) mover).moonrise$setSectionX(15);
        ((ChunkSystemEntity) mover).moonrise$setSectionY(4);
        ((ChunkSystemEntity) mover).moonrise$setSectionZ(0);
        slices15.addEntity(mover, 4);
        mover.goldleaf$owningWorldData = worldData;

        final Entity added = newTestEntity(level);
        added.setUUID(UUID.randomUUID());
        added.setId(1002);
        added.setPosRaw(17 * 16 + 8.0, 64.0, 8.0, true);
        final org.bukkit.craftbukkit.entity.CraftEntity addedBukkit = Mockito.mock(org.bukkit.craftbukkit.entity.CraftEntity.class);
        setField(addedBukkit, "taskScheduler", Mockito.mock(io.papermc.paper.threadedregions.EntityScheduler.class));
        setField(added, "bukkitEntity", addedBukkit);

        final Method moveEntityMethod = EntityLookup.class.getDeclaredMethod("moveEntity", Entity.class);
        moveEntityMethod.setAccessible(true);
        final Method addEntityMethod = EntityLookup.class.getDeclaredMethod("addEntity", Entity.class, boolean.class, boolean.class);
        addEntityMethod.setAccessible(true);

        runOnTickThread(regionA, worldData, () -> {
            // Move entity from (15, 0) into demoted chunk (16, 0) that already has an empty ChunkEntitySlices
            setField(mover, "blockPosition", new BlockPos(16 * 16 + 8, 64, 8));
            setField(mover, "chunkPosition", new ChunkPos(16, 0));
            moveEntityMethod.invoke(lookup, mover);

            assertTrue(
                holder16.paper$isInRegioniser(),
                "Moving an entity into a demoted chunk with an existing empty ChunkEntitySlices MUST re-admit the chunk to ThreadedRegionizer"
            );

            // Add entity directly into demoted chunk (17, 0) that already has an empty ChunkEntitySlices
            assertTrue((Boolean) addEntityMethod.invoke(lookup, added, false, false));
            assertTrue(
                holder17.paper$isInRegioniser(),
                "Adding an entity into a demoted chunk with an existing empty ChunkEntitySlices MUST re-admit the chunk to ThreadedRegionizer"
            );
        });
    }

    @Test
    void entitySetPosRawRollsBackCoordinatesWhenOnMoveThrows() throws Exception {
        final ServerLevel level = mockLevel();
        final Entity entity = newTestEntity(level);
        entity.setPosRaw(8.0, 64.0, 8.0, true);
        assertEquals(new ChunkPos(0, 0), entity.chunkPosition());

        entity.setLevelCallback(new EntityInLevelCallback() {
            @Override
            public void onMove() {
                throw new IllegalStateException("Thread failed main thread check: Cannot move entity off-main");
            }

            @Override
            public void onRemove(final Entity.RemovalReason reason) {
            }
        });

        assertThrows(
            IllegalStateException.class,
            () -> entity.setPosRaw(264.0, 70.0, 12.0, true),
            "Off-main onMove failure must propagate rather than being swallowed (S-004)"
        );
        assertEquals(new Vec3(8.0, 64.0, 8.0), entity.position(), "position must roll back when onMove throws");
        assertEquals(new BlockPos(8, 64, 8), entity.blockPosition(), "blockPosition must roll back when onMove throws");
        assertEquals(new ChunkPos(0, 0), entity.chunkPosition(), "chunkPosition must roll back when onMove throws");
    }

    @Test
    void regionizedWorldDataSplitFallsBackToEntitySectionAndNeverNpesWhenOutsideSplitSections() throws Exception {
        final ServerLevel level = mockLevel();
        final TickRegions.TickRegionData fromRd = Mockito.mock(TickRegions.TickRegionData.class);
        final TickRegions.TickRegionData leftRd = Mockito.mock(TickRegions.TickRegionData.class);
        final TickRegions.TickRegionData rightRd = Mockito.mock(TickRegions.TickRegionData.class);

        final RegionizedWorldData from = new RegionizedWorldData(level, fromRd);
        final RegionizedWorldData left = new RegionizedWorldData(level, leftRd);
        final RegionizedWorldData right = new RegionizedWorldData(level, rightRd);

        // Player A: chunkPosition is outside regionToData (section 4,0), but EntityLookup section is (16, 0) -> section (1,0) = right
        final ServerPlayer playerA = mockSplitPlayer(level, new ChunkPos(64, 0), 16, 0);
        // Player B: BOTH chunkPosition and EntityLookup section are outside regionToData (section 6,0)
        final ServerPlayer playerB = mockSplitPlayer(level, new ChunkPos(96, 0), 96, 0);

        final ReferenceList<Connection> fromConns = getField(from, "connections");
        final ReferenceList<Entity> fromAllEntities = getField(from, "allEntities");
        final List<ServerPlayer> fromLocalPlayers = getField(from, "localPlayers");
        fromConns.add(playerA.connection.connection);
        fromConns.add(playerB.connection.connection);
        fromLocalPlayers.add(playerA);
        fromLocalPlayers.add(playerB);
        fromAllEntities.add(playerA);
        fromAllEntities.add(playerB);

        final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData = new Long2ReferenceOpenHashMap<>();
        regionToData.put(CoordinateUtils.getChunkKey(0, 0), left);
        regionToData.put(CoordinateUtils.getChunkKey(1, 0), right);
        final ReferenceOpenHashSet<RegionizedWorldData> dataSet = new ReferenceOpenHashSet<>();
        dataSet.add(left);
        dataSet.add(right);

        RegionizedWorldData.REGION_CALLBACK.split(from, 4, regionToData, dataSet);

        // Player A must fall back to its EntityLookup section (1,0) -> right
        assertTrue(right.hasConnection(playerA.connection.connection));
        assertTrue(right.getLocalPlayers().contains(playerA));
        assertTrue(right.hasEntity(playerA));

        // Player B must not NPE and must keep connection, localPlayers, and allEntities consistent in one target
        final RegionizedWorldData targetB = left.hasConnection(playerB.connection.connection) ? left : right;
        assertTrue(targetB.hasConnection(playerB.connection.connection));
        assertTrue(targetB.getLocalPlayers().contains(playerB));
        assertTrue(targetB.hasEntity(playerB));
    }

    private static ServerPlayer mockSplitPlayer(
        final ServerLevel level,
        final ChunkPos chunkPos,
        final int sectionX,
        final int sectionZ
    ) throws Exception {
        final ServerPlayer player = Mockito.mock(ServerPlayer.class);
        final CraftPlayer bukkitPlayer = Mockito.mock(CraftPlayer.class);
        final io.papermc.paper.threadedregions.EntityScheduler scheduler =
            Mockito.mock(io.papermc.paper.threadedregions.EntityScheduler.class);
        setField(bukkitPlayer, "taskScheduler", scheduler);
        final ServerGamePacketListenerImpl listener = Mockito.mock(ServerGamePacketListenerImpl.class);
        final StubConnection conn = new StubConnection();
        setField(listener, "connection", conn);
        setField(listener, "player", player);
        setField(conn, "packetListener", listener);
        player.connection = listener;
        Mockito.when(player.level()).thenReturn(level);
        Mockito.when(player.chunkPosition()).thenReturn(chunkPos);
        Mockito.when(((ChunkSystemEntity) player).moonrise$getSectionX()).thenReturn(sectionX);
        Mockito.when(((ChunkSystemEntity) player).moonrise$getSectionZ()).thenReturn(sectionZ);
        Mockito.when(player.getBukkitEntity()).thenReturn(bukkitPlayer);
        return player;
    }

    @Test
    void tickConnectionsSkipsRemovedConnectionBeforeDisconnect() throws Exception {
        final ServerLevel level = mockLevel();
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regioniser =
            new ThreadedRegionizer<>(8, 0.5D, 1, 1, 4, level, NOOP_CALLBACKS);
        setField(level, "regioniser", regioniser);
        regioniser.addChunk(0, 0);
        final var regionA = regioniser.getRegionAtUnsynchronised(0, 0);
        final RegionizedWorldData worldData = new RegionizedWorldData(level, regionA.getData());

        final StubConnection conn1 = new StubConnection();
        final StubConnection conn2 = new StubConnection();
        final AtomicReference<StubConnection> removedConn = new AtomicReference<>();

        final ReferenceList<Connection> worldConns = getField(worldData, "connections");

        // Whichever connection ticks first removes the other from worldData.connections and marks it disconnected
        conn1.setTickAction(() -> {
            if (removedConn.compareAndSet(null, conn2)) {
                worldConns.remove(conn2);
                conn2.setConnected(false);
            }
        });
        conn2.setTickAction(() -> {
            if (removedConn.compareAndSet(null, conn1)) {
                worldConns.remove(conn1);
                conn1.setConnected(false);
            }
        });

        worldConns.add(conn1);
        worldConns.add(conn2);

        runOnTickThread(regionA, worldData, worldData::tickConnections);

        assertNotNull(removedConn.get(), "One of the connections must have been removed during tick");
        assertEquals(0, removedConn.get().disconnectionCalls(), "Removed connection must not have handleDisconnection invoked");
    }

    @Test
    void tickConnectionsReschedulesOffRegionDisconnectOntoOwningRegion() throws Exception {
        final ServerLevel level = mockLevel();
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regioniser =
            new ThreadedRegionizer<>(8, 0.5D, 1, 1, 4, level, NOOP_CALLBACKS);
        setField(level, "regioniser", regioniser);
        regioniser.addChunk(0, 0);
        regioniser.addChunk(64, 0);
        final var regionA = regioniser.getRegionAtUnsynchronised(0, 0);
        final var regionB = regioniser.getRegionAtUnsynchronised(64, 0);
        final RegionizedWorldData worldDataA = new RegionizedWorldData(level, regionA.getData());
        final RegionizedWorldData worldDataB = new RegionizedWorldData(level, regionB.getData());
        Mockito.when(level.getCurrentWorldData()).thenReturn(worldDataA);

        final RegionizedTaskQueue originalTaskQueue = RegionizedServer.getInstance().taskQueue;
        final RegionizedTaskQueue mockTaskQueue = Mockito.mock(RegionizedTaskQueue.class);
        final AtomicReference<Runnable> queuedTask = new AtomicReference<>();
        Mockito.when(mockTaskQueue.queueTickTaskQueue(eq(level), eq(64), eq(0), any(Runnable.class))).thenAnswer(inv -> {
            queuedTask.set(inv.getArgument(3));
            return null;
        });
        setField(RegionizedServer.getInstance(), "taskQueue", mockTaskQueue);
        try {
            final ServerPlayer player = mockSplitPlayer(level, new ChunkPos(64, 0), 64, 0);
            Mockito.when(player.isRemoved()).thenReturn(false);
            Mockito.when(player.getPlainTextName()).thenReturn("ExplorerBot");
            final StubConnection conn = (StubConnection) player.connection.connection;
            conn.setConnected(false);

            final ReferenceList<Connection> worldConns = getField(worldDataA, "connections");
            final ReferenceList<Entity> worldAllEntities = getField(worldDataA, "allEntities");
            final List<ServerPlayer> worldLocalPlayers = getField(worldDataA, "localPlayers");
            worldConns.add(conn);
            worldAllEntities.add(player);
            worldLocalPlayers.add(player);
            player.goldleaf$owningWorldData = worldDataA;

            runOnTickThread(regionA, worldDataA, worldDataA::tickConnections);

            assertEquals(0, conn.disconnectionCalls(), "Off-region tick must not call handleDisconnection");
            assertFalse(worldDataA.hasConnection(conn), "Off-region connection must be detached from non-owning region");
            assertFalse(worldDataA.hasEntity(player), "Off-region player must be detached from non-owning region");
            verify(mockTaskQueue).queueTickTaskQueue(eq(level), eq(64), eq(0), any(Runnable.class));
            assertNotNull(queuedTask.get(), "Rescheduled disconnect runnable must be queued onto owning chunk (64, 0)");

            // Execute rescheduled disconnect on owning Region B and confirm clean disconnection + zero connection leak (S-002)
            Mockito.when(level.getCurrentWorldData()).thenReturn(worldDataB);
            runOnTickThread(regionB, worldDataB, () -> queuedTask.get().run());
            assertEquals(1, conn.disconnectionCalls(), "Owning region must invoke handleDisconnection once");
            assertFalse(worldDataB.hasConnection(conn), "Owning region must remove connection after rescheduled disconnect (S-002)");
        } finally {
            setField(RegionizedServer.getInstance(), "taskQueue", originalTaskQueue);
        }
    }

    @Test
    void handlePunchSkipsCrossRegionRayTraceNearRegionBorder() throws Exception {
        final ServerLevel level = mockLevel();
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regioniser =
            new ThreadedRegionizer<>(8, 0.5D, 1, 1, 4, level, NOOP_CALLBACKS);
        setField(level, "regioniser", regioniser);
        regioniser.addChunk(0, 0);
        final var regionA = regioniser.getRegionAtUnsynchronised(0, 0);
        final RegionizedWorldData worldData = new RegionizedWorldData(level, regionA.getData());

        final CraftWorld craftWorld = Mockito.mock(CraftWorld.class);
        Mockito.when(level.getWorld()).thenReturn(craftWorld);
        Mockito.when(craftWorld.rayTrace(any(), any(), anyDouble(), any(), anyBoolean(), anyDouble(), any()))
            .thenThrow(new IllegalStateException("Thread failed main thread check: Cannot getEntities asynchronously"));

        // Player at x=510 (chunk 31, right at the eastern edge of Region A's empty halo section (1,0)) looking East (+X)
        final ServerPlayer player = Mockito.mock(ServerPlayer.class);
        Mockito.when(player.level()).thenReturn(level);
        Mockito.when(player.isImmobile()).thenReturn(false);
        Mockito.when(player.getEyePosition()).thenReturn(new Vec3(510.5, 65.0, 8.0));
        Mockito.when(player.getYRot()).thenReturn(-90.0F);
        Mockito.when(player.getXRot()).thenReturn(0.0F);
        Mockito.when(player.blockInteractionRange()).thenReturn(4.5D);
        Mockito.when(player.entityInteractionRange()).thenReturn(3.0D);
        final Inventory inv = Mockito.mock(Inventory.class);
        Mockito.when(inv.getSelectedItem()).thenReturn(ItemStack.EMPTY);
        Mockito.when(player.getInventory()).thenReturn(inv);
        Mockito.when(player.getItemInHand(InteractionHand.MAIN_HAND)).thenReturn(ItemStack.EMPTY);

        final ServerGamePacketListenerImpl listener = Mockito.mock(ServerGamePacketListenerImpl.class);
        setField(listener, "player", player);
        Mockito.doCallRealMethod().when(listener).handlePunch(any(ServerboundPunchPacket.class));

        runOnTickThread(regionA, worldData, () -> {
            // Must not invoke CraftWorld#rayTrace across the unowned section (2, 0) (chunk 32)
            try {
                listener.handlePunch(new ServerboundPunchPacket());
            } catch (final NullPointerException ignored) {
                // Downstream Bukkit event factory requires a live CraftServer; rayTrace throws IllegalStateException if invoked
            }
            verify(craftWorld, never()).rayTrace(any(), any(), anyDouble(), any(), anyBoolean(), anyDouble(), any());
        });
    }
}
