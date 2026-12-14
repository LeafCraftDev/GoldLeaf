package dev.leafcraft.goldleaf.threading;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.leafcraft.goldleaf.config.GoldLeafConfig;
import io.papermc.paper.spi.PaperThreadingSpi;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 3A verification for {@code goldleaf-ADR-046} ({@code REGION-04}, {@code REGION-05}):
 * simulation-only {@link ThreadedRegionizer} admission ({@code <= 32} + 1-chunk halo + non-visual
 * tickets), zero false region merges across overlapping {@code vd=24, sim=8} visual rings,
 * fail-closed dirty/entity/POI/ticket demotion guards ({@code S-002}, {@code S-004}), and
 * fail-closed write rejection on non-admitted visual-only chunks ({@code F-001}).
 *
 * @governedBy goldleaf-ADR-046
 * @trace REGION-04, REGION-05, F-001, S-002, S-004
 */
class SimulationOnlyRegionizerTest {

    private static final class DummyRegionData implements ThreadedRegionizer.ThreadedRegionData<DummyRegionData, DummySectionData> {
        @Override
        public void split(
            final ThreadedRegionizer<DummyRegionData, DummySectionData> regioniser,
            final it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> into,
            final it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> regions
        ) {
        }

        @Override
        public void mergeInto(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into) {
        }
    }

    private static final class DummySectionData implements ThreadedRegionizer.ThreadedRegionSectionData {
    }

    private static final ThreadedRegionizer.RegionCallbacks<DummyRegionData, DummySectionData> DUMMY_CALLBACKS =
        new ThreadedRegionizer.RegionCallbacks<>() {
            @Override
            public DummySectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
                return new DummySectionData();
            }

            @Override
            public DummyRegionData createNewData(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> forRegion) {
                return new DummyRegionData();
            }

            @Override
            public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
            }

            @Override
            public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
            }

            @Override
            public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
            }

            @Override
            public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> region) {
            }

            @Override
            public void preMerge(
                final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> into
            ) {
            }

            @Override
            public void preSplit(
                final ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData> from,
                final List<ThreadedRegionizer.ThreadedRegion<DummyRegionData, DummySectionData>> into
            ) {
            }
        };

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void restoreSpiState() {
        PaperThreadingSpi.resetDefault();
    }

    private static ThreadedRegionizer<DummyRegionData, DummySectionData> newRegionizer(final ServerLevel world) {
        // Production Folia geometry: 16x16 sections (shift=4), emptySectionCreateRadius=1, mergeRadius=1
        return new ThreadedRegionizer<>(8, 0.5D, 1, 1, 4, world, DUMMY_CALLBACKS);
    }

    private static int countDistinctRegions(
        final ThreadedRegionizer<DummyRegionData, DummySectionData> regionizer,
        final int[] sampleCoords
    ) {
        final Set<Long> ids = new HashSet<>();
        for (int i = 0; i < sampleCoords.length; i += 2) {
            final var r = regionizer.getRegionAtUnsynchronised(sampleCoords[i], sampleCoords[i + 1]);
            if (r != null) {
                ids.add(r.id);
            }
        }
        return ids.size();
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

    @Test
    void overlappingVisualRingsAtVd24Sim8StayDisjointUnderSimulationOnlyAdmission() {
        final ServerLevel world = Mockito.mock(ServerLevel.class);
        @SuppressWarnings("unchecked")
        final net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimKey =
            Mockito.mock(net.minecraft.resources.ResourceKey.class);
        Mockito.when(dimKey.identifier()).thenReturn(net.minecraft.resources.Identifier.withDefaultNamespace("overworld"));
        Mockito.when(world.dimension()).thenReturn(dimKey);
        final int playerAX = 0;
        // With 16-chunk sections + createRadius=1 + mergeRadius=1:
        //   - Legacy vd=24 merges up to 2*24 + 3*16 = 96 chunks apart -> 80 chunks falsely merges into 1 region.
        //   - Simulation-only (sim=8 + 1-chunk halo) merges only up to 2*9 + 3*16 = 66 chunks -> 80 chunks stays 2 disjoint regions.
        final int playerBX = 80;
        final int simRadius = 8;
        final int visualRadius = 24;

        // Baseline (legacy Level <= 33 admission): admitting full visual rings merges A and B into 1 region
        final var legacyRegionizer = newRegionizer(world);
        final Set<Long> legacyAdded = new HashSet<>();
        for (int dx = -visualRadius; dx <= visualRadius; dx++) {
            for (int dz = -visualRadius; dz <= visualRadius; dz++) {
                if (legacyAdded.add(CoordinateUtils.getChunkKey(playerAX + dx, dz))) {
                    legacyRegionizer.addChunk(playerAX + dx, dz);
                }
                if (legacyAdded.add(CoordinateUtils.getChunkKey(playerBX + dx, dz))) {
                    legacyRegionizer.addChunk(playerBX + dx, dz);
                }
            }
        }
        assertEquals(
            1,
            countDistinctRegions(legacyRegionizer, new int[]{playerAX, 0, playerBX, 0}),
            "Legacy <=33 visual-ring admission falsely merges two players 80 chunks apart at vd=24"
        );

        // ADR-046 (REGION-04, REGION-05): admit only <= 32 simulation chunks + 1-chunk collision/fluid halo
        final var simOnlyRegionizer = newRegionizer(world);
        final int admittedRadius = simRadius + 1;
        for (int dx = -admittedRadius; dx <= admittedRadius; dx++) {
            for (int dz = -admittedRadius; dz <= admittedRadius; dz++) {
                simOnlyRegionizer.addChunk(playerAX + dx, dz);
                simOnlyRegionizer.addChunk(playerBX + dx, dz);
            }
        }
        assertEquals(
            2,
            countDistinctRegions(simOnlyRegionizer, new int[]{playerAX, 0, playerBX, 0}),
            "REGION-04/05: simulation-only admission + 1-chunk halo MUST keep players at vd=24, sim=8 in 2 disjoint regions"
        );

        // Verify midpoint chunk (40, 0) between the two players is completely unowned under simulation-only
        // admission (whereas legacy vd=24 merged both regions across it) and rejects writes fail-closed (F-001, S-004)
        assertNull(simOnlyRegionizer.getRegionAtUnsynchronised(40, 0));
        assertNotNull(simOnlyRegionizer.getRegionAtUnsynchronised(playerAX + simRadius + 1, 0), "1-chunk halo must be admitted");
        assertNotNull(simOnlyRegionizer.getRegionAtUnsynchronised(playerBX - simRadius - 1, 0), "1-chunk halo must be admitted");

        // Fail-closed write guard on non-admitted visual chunk
        assertFalse(TickThread.isTickThreadFor(world, 40, 0));
        assertThrows(
            IllegalStateException.class,
            () -> TickThread.ensureTickThread(world, 40, 0, "Cannot mutate non-admitted visual-only chunk")
        );
    }

    @Test
    void admissionPredicateHonorsSimLevelOneChunkHaloAndNonVisualTickets() throws Exception {
        final ServerLevel world = Mockito.mock(ServerLevel.class);
        final ServerChunkCache chunkCache = Mockito.mock(ServerChunkCache.class);
        Mockito.when(world.getChunkSource()).thenReturn(chunkCache);
        final ChunkTaskScheduler taskScheduler = Mockito.mock(ChunkTaskScheduler.class);
        final ChunkHolderManager manager = new ChunkHolderManager(world, taskScheduler);
        setField(taskScheduler, "chunkHolderManager", manager);

        assertTrue(ChunkHolderManager.isPureVisualTicketType(RegionizedPlayerChunkLoader.PLAYER_TICKET));
        assertTrue(ChunkHolderManager.isPureVisualTicketType(RegionizedPlayerChunkLoader.PLAYER_TICKET_DELAYED));
        assertFalse(ChunkHolderManager.isPureVisualTicketType(ChunkTaskScheduler.CHUNK_LOAD));
        assertFalse(ChunkHolderManager.isPureVisualTicketType(TicketType.FORCED));
        assertFalse(ChunkHolderManager.isPureVisualTicketType(TicketType.PORTAL));

        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(true);
        PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(true);

        // Pure visual PLAYER_TICKET at Level 33 far from any simulation chunk -> NOT admitted
        manager.addTicketAtLevel(
            RegionizedPlayerChunkLoader.PLAYER_TICKET,
            CoordinateUtils.getChunkKey(20, 0),
            ChunkHolderManager.FULL_LOADED_TICKET_LEVEL,
            1L
        );
        assertFalse(
            manager.shouldAdmitToRegionizer(20, 0, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL),
            "Pure visual PLAYER_TICKET at Level 33 outside 1-chunk halo must NOT be admitted"
        );

        // Non-visual CHUNK_LOAD ticket (getChunkAtAsync / plugin load) at Level 33 -> ADMITTED (0043 contract)
        manager.addTicketAtLevel(
            ChunkTaskScheduler.CHUNK_LOAD,
            CoordinateUtils.getChunkKey(25, 0),
            ChunkHolderManager.FULL_LOADED_TICKET_LEVEL,
            99L
        );
        assertTrue(
            manager.shouldAdmitToRegionizer(25, 0, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL),
            "Non-visual ticket at Level 33 MUST remain admitted (0043 safety contract)"
        );

        // Level <= 32 simulation chunk -> ADMITTED
        assertTrue(manager.shouldAdmitToRegionizer(8, 0, ChunkHolderManager.BLOCK_TICKING_TICKET_LEVEL));
        assertTrue(manager.shouldAdmitToRegionizer(8, 0, ChunkHolderManager.ENTITY_TICKING_TICKET_LEVEL));

        // 1-chunk halo check: place a Level 32 holder at (8, 0) in chunkHolders
        final NewChunkHolder simHolder = new NewChunkHolder(world, 8, 0, taskScheduler);
        setField(simHolder, "currentTicketLevel", ChunkHolderManager.BLOCK_TICKING_TICKET_LEVEL);
        final Field holdersField = ChunkHolderManager.class.getDeclaredField("chunkHolders");
        holdersField.setAccessible(true);
        final Object chunkHolders = holdersField.get(manager);
        final Method putMethod = chunkHolders.getClass().getMethod("put", long.class, Object.class);
        putMethod.invoke(chunkHolders, CoordinateUtils.getChunkKey(8, 0), simHolder);

        assertTrue(
            manager.shouldAdmitToRegionizer(9, 0, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL),
            "Direct 1-chunk neighbor of Level <= 32 chunk MUST be admitted as collision/fluid halo"
        );
        assertTrue(
            manager.shouldAdmitToRegionizer(9, 1, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL),
            "Diagonal 1-chunk neighbor of Level <= 32 chunk MUST be admitted as collision/fluid halo"
        );
        assertFalse(
            manager.shouldAdmitToRegionizer(10, 0, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL),
            "Distance-2 Level 33 chunk outside 1-chunk halo must NOT be admitted"
        );

        // When feature flag is disabled, legacy Level <= 33 admission applies
        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(false);
        assertTrue(manager.shouldAdmitToRegionizer(20, 0, ChunkHolderManager.FULL_LOADED_TICKET_LEVEL));
    }

    @Test
    void demotionAndUnownedCleanFullEvictionFailClosedOnDirtyState() throws Exception {
        final ServerLevel world = Mockito.mock(ServerLevel.class);
        final ServerChunkCache chunkCache = Mockito.mock(ServerChunkCache.class);
        Mockito.when(world.getChunkSource()).thenReturn(chunkCache);
        final ChunkTaskScheduler taskScheduler = Mockito.mock(ChunkTaskScheduler.class);
        final ChunkHolderManager manager = new ChunkHolderManager(world, taskScheduler);
        setField(taskScheduler, "chunkHolderManager", manager);

        PaperThreadingSpi.setSimulationOnlyRegionizerAdmissionEnabled(true);
        PaperThreadingSpi.setDeferUnloadedRegionizerStubsEnabled(true);

        final NewChunkHolder holder = new NewChunkHolder(world, 30, 0, taskScheduler);
        final LevelChunk chunk = Mockito.mock(LevelChunk.class);
        Mockito.when(chunk.isUnsaved()).thenReturn(false);
        Mockito.when(chunk.goldleaf$takeWaveSlotId()).thenReturn(-1);
        Mockito.when(((ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemLevelChunk) chunk).moonrise$isPostProcessingDone()).thenReturn(true);

        // Configure holder as admitted, FULL, Level 33, clean, pure visual ticket
        setField(holder, "paper$inRegioniser", 1);
        setField(holder, "currentFullChunkStatus", FullChunkStatus.FULL);
        setField(holder, "pendingFullChunkStatus", FullChunkStatus.FULL);
        setField(holder, "currentTicketLevel", ChunkHolderManager.FULL_LOADED_TICKET_LEVEL);
        setField(holder, "currentChunk", chunk);

        manager.addTicketAtLevel(
            RegionizedPlayerChunkLoader.PLAYER_TICKET,
            CoordinateUtils.getChunkKey(30, 0),
            ChunkHolderManager.FULL_LOADED_TICKET_LEVEL,
            7L
        );

        // Untouched fresh generated chunk (isUnsaved == true, generatedFresh == true, !postGenModified) is eligible for demotion
        Mockito.when(chunk.isUnsaved()).thenReturn(true);
        Mockito.when(chunk.goldleaf$isGeneratedFresh()).thenReturn(true);
        Mockito.when(chunk.goldleaf$isPostGenModified()).thenReturn(false);
        assertTrue(holder.paper$canDemoteCleanVisualFull(), "Untouched freshly generated visual chunk should be demotable");
        // Post-gen modified fresh chunk MUST fail closed
        Mockito.when(chunk.goldleaf$isPostGenModified()).thenReturn(true);
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Post-gen modified visual chunk must fail closed");
        Mockito.when(chunk.goldleaf$isGeneratedFresh()).thenReturn(false);
        Mockito.when(chunk.goldleaf$isPostGenModified()).thenReturn(false);
        Mockito.when(chunk.isUnsaved()).thenReturn(false);

        // Strictly clean visual Level 33 -> eligible for demotion
        assertTrue(holder.paper$canDemoteCleanVisualFull());

        // Guard 1: dirty chunk (isUnsaved == true) MUST fail closed
        Mockito.when(chunk.isUnsaved()).thenReturn(true);
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Dirty chunk must fail closed and stay admitted (S-002)");
        Mockito.when(chunk.isUnsaved()).thenReturn(false);

        // Guard 2: live entities (saved OR transient) MUST fail closed so RegionizedWorldData#split never orphans entities
        final ChunkEntitySlices liveEntities = Mockito.mock(ChunkEntitySlices.class);
        Mockito.when(liveEntities.isTransient()).thenReturn(false);
        Mockito.when(liveEntities.isEmpty()).thenReturn(false);
        setField(holder, "entityChunk", liveEntities);
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Chunk with live entities must fail closed");
        Mockito.when(liveEntities.isTransient()).thenReturn(true);
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Chunk with transient entities must fail closed");
        setField(holder, "entityChunk", null);

        // Guard 3: dirty POI MUST fail closed
        final PoiChunk dirtyPoi = Mockito.mock(PoiChunk.class);
        Mockito.when(dirtyPoi.isDirty()).thenReturn(true);
        setField(holder, "poiChunk", dirtyPoi);
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Chunk with dirty POI must fail closed");
        setField(holder, "poiChunk", null);

        // Guard 4: non-visual ticket MUST fail closed
        manager.addTicketAtLevel(
            TicketType.FORCED,
            CoordinateUtils.getChunkKey(30, 0),
            ChunkHolderManager.FULL_LOADED_TICKET_LEVEL,
            null
        );
        assertFalse(holder.paper$canDemoteCleanVisualFull(), "Non-visual ticket must block demotion");
        manager.removeTicketAtLevel(
            TicketType.FORCED,
            CoordinateUtils.getChunkKey(30, 0),
            ChunkHolderManager.FULL_LOADED_TICKET_LEVEL,
            null
        );
        assertTrue(holder.paper$canDemoteCleanVisualFull());

        // Simulate demoted state and verify direct clean unowned FULL eviction releases resources (S-002)
        setField(holder, "paper$inRegioniser", 0);
        setField(holder, "paper$demotedVisualFull", true);
        final var evictMethod = NewChunkHolder.class.getDeclaredMethod("paper$evictCleanUnownedVisualFull");
        evictMethod.setAccessible(true);
        assertTrue((Boolean) evictMethod.invoke(holder));
        assertFalse(holder.paper$isDemotedVisualFull());
        assertNull(holder.getCurrentChunk());
        Mockito.verify(chunk).setLoaded(false);
        Mockito.verify(chunkCache).moonrise$setFullChunk(30, 0, null);
    }

    @Test
    void configDefaultsToEnabledAndBridgesThroughThreadingBootstrapRegistrar() {
        final GoldLeafConfig cfg = new GoldLeafConfig();
        assertTrue(cfg.threading.simulationOnlyRegionizerAdmission, "simulation-only-regionizer-admission must default to true");
        ThreadingBootstrapRegistrar.register(cfg);
        assertTrue(PaperThreadingSpi.isSimulationOnlyRegionizerAdmissionEnabled());

        cfg.threading.simulationOnlyRegionizerAdmission = false;
        ThreadingBootstrapRegistrar.register(cfg);
        assertFalse(PaperThreadingSpi.isSimulationOnlyRegionizerAdmissionEnabled());
    }
}
