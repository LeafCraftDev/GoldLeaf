package dev.leafcraft.goldleaf.compute;

import dev.leafcraft.goldleaf.nativeaccel.GoldLeafNativeBridge;
import dev.leafcraft.goldleaf.nativeaccel.NativeOffHeapAllocator;
import dev.leafcraft.goldleaf.threading.RegionReadOnlyFanOut;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.entity.ai.sensing.PlayerSensor;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.fox.Fox;
import net.minecraft.world.entity.animal.goat.Goat;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.rabbit.Rabbit;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.skeleton.WitherSkeleton;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate 1 differential parity and concurrency tests for Track B:
 * B1 auto-scaled workers, B2 widened safe ground-mob allowlist, B3 parallel read-only Brain
 * sensor pre-pass, and B4 multi-threaded C11 {@code gl_sparse_voxel_astar_walk_range}
 * ({@code goldleaf-ADR-039}, {@code goldleaf-ADR-041}).
 */
class ParallelBrainSensorAndPathfindingTest {

    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Test
    @DisplayName("B1 auto-scaled worker resolution and B2 widened ground-mob allowlist keep Brain/farm mobs excluded")
    void autoScaleWorkersAndWidenedAllowlistContract() {
        final int auto = RegionReadOnlyFanOut.resolveEffectiveMaxWorkers(0);
        assertTrue(auto >= 1 && auto <= 16, "Auto-scaled workers must lie in [1, 16], got " + auto);
        assertEquals(6, RegionReadOnlyFanOut.resolveEffectiveMaxWorkers(6));
        assertEquals(32, RegionReadOnlyFanOut.resolveEffectiveMaxWorkers(64));

        // Newly added safe ground mobs
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Rabbit.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Goat.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Fox.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Wolf.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Cat.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Horse.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Llama.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Camel.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Pillager.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(Vindicator.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(WitherSkeleton.class));
        assertTrue(ParallelMobEligibility.isSupportedVanillaMobClass(ZombifiedPiglin.class));

        // Brain / farm / special mobs remain strictly excluded
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Villager.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Piglin.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Hoglin.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(IronGolem.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Enderman.class));
        assertFalse(ParallelMobEligibility.isSupportedVanillaMobClass(Slime.class));
    }

    @Test
    @DisplayName("B3 ParallelBrainSensorCoordinator matches vanilla NearestLivingEntitySensor and PlayerSensor bit-exactly")
    void parallelBrainSensorsMatchVanillaAcross4WorkerThreads() throws Exception {
        final Random rng = new Random(0x5E50BEEFL);
        final int nLiving = 160;
        final int nPlayers = 24;
        final List<Entity> loadedEntities = new ArrayList<>(nLiving);
        final List<LivingEntity> allLiving = new ArrayList<>(nLiving);
        final List<ServerPlayer> localPlayers = new ArrayList<>(nPlayers);
        final List<NearestLivingEntitySensor<LivingEntity>> livingSensors = new ArrayList<>();
        final List<PlayerSensor> playerSensors = new ArrayList<>();
        final List<LivingEntity> sensorOwners = new ArrayList<>();

        for (int i = 0; i < nPlayers; i++) {
            final ServerPlayer sp = mock(ServerPlayer.class);
            final double x = rng.nextDouble() * 80.0D - 40.0D;
            final double y = 64.0D + rng.nextDouble() * 8.0D;
            final double z = rng.nextDouble() * 80.0D - 40.0D;
            final boolean spectator = (i % 5 == 0);
            when(sp.getX()).thenReturn(x);
            when(sp.getY()).thenReturn(y);
            when(sp.getZ()).thenReturn(z);
            when(sp.isSpectator()).thenReturn(spectator);
            when(sp.isAlive()).thenReturn(true);
            when(sp.isRemoved()).thenReturn(false);
            when(sp.getBoundingBox()).thenReturn(new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
            when(sp.goldleaf$getBrainIfInitialized()).thenReturn(null);
            localPlayers.add(sp);
            loadedEntities.add(sp);
            allLiving.add(sp);
        }

        for (int i = 0; i < nLiving - nPlayers; i++) {
            final LivingEntity mob = mock(LivingEntity.class);
            final double x = rng.nextDouble() * 80.0D - 40.0D;
            final double y = 64.0D + rng.nextDouble() * 8.0D;
            final double z = rng.nextDouble() * 80.0D - 40.0D;
            final double hw = (i % 13 == 0) ? 1.4D : 0.35D; // include wide AABBs crossing chunk borders
            final double follow = 16.0D + (i % 3) * 8.0D;
            when(mob.getX()).thenReturn(x);
            when(mob.getY()).thenReturn(y);
            when(mob.getZ()).thenReturn(z);
            when(mob.isAlive()).thenReturn(true);
            when(mob.isRemoved()).thenReturn(false);
            when(mob.getBoundingBox()).thenReturn(new AABB(x - hw, y, z - hw, x + hw, y + 1.9, z + hw));
            when(mob.getAttributeValue(Attributes.FOLLOW_RANGE)).thenReturn(follow);

            if (i < 40) {
                @SuppressWarnings("unchecked")
                final Brain<LivingEntity> brain = mock(Brain.class);
                final NearestLivingEntitySensor<LivingEntity> nles = new NearestLivingEntitySensor<>();
                final PlayerSensor ps = new PlayerSensor();
                // Default timeToTick = 0 -> goldleaf$isDueThisTick() == true
                final List<Sensor<? super LivingEntity>> sList = List.of(nles, ps);
                when(brain.goldleaf$getSensors()).thenReturn((List) sList);
                org.mockito.Mockito.doReturn(brain).when(mob).goldleaf$getBrainIfInitialized();
                livingSensors.add(nles);
                playerSensors.add(ps);
                sensorOwners.add(mob);
            } else {
                when(mob.goldleaf$getBrainIfInitialized()).thenReturn(null);
            }
            loadedEntities.add(mob);
            allLiving.add(mob);
        }

        final ServerLevel level = mock(ServerLevel.class);
        when(level.getGameTime()).thenReturn(12345L);
        when(level.getMinY()).thenReturn(-64);
        when(level.getHeight()).thenReturn(384);
        final RegionizedWorldData worldData = mock(RegionizedWorldData.class);
        when(worldData.getLoadedEntities()).thenReturn(loadedEntities);
        when(worldData.getLocalPlayers()).thenReturn(localPlayers);
        when(worldData.getEntityCount()).thenReturn(loadedEntities.size());

        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            final ParallelBrainSensorCoordinator coord = new ParallelBrainSensorCoordinator(
                true,
                8,
                (totalWork, minSlice, task) -> {
                    final int slices = 4;
                    final int chunk = (totalWork + slices - 1) / slices;
                    final CountDownLatch latch = new CountDownLatch(slices);
                    final AtomicInteger errs = new AtomicInteger();
                    for (int s = 0; s < slices; s++) {
                        final int lo = s * chunk;
                        final int hi = Math.min(totalWork, lo + chunk);
                        pool.execute(() -> {
                            try {
                                if (lo < hi) {
                                    task.accept(lo, hi);
                                }
                            } catch (final Throwable t) {
                                errs.incrementAndGet();
                            } finally {
                                latch.countDown();
                            }
                        });
                    }
                    try {
                        latch.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    return errs.get() == 0;
                }
            );

            final int precomputed = coord.runPrePass(level, worldData);
            assertEquals(80, precomputed, "Expected 40 NearestLiving + 40 Player sensors precomputed");

            // Verify every precomputed list matches exact vanilla brute-force AABB & distance sort
            final var nlesField = NearestLivingEntitySensor.class.getDeclaredField("goldleafPrecomputedEntities");
            nlesField.setAccessible(true);
            final var psField = PlayerSensor.class.getDeclaredField("goldleafPrecomputedPlayers");
            psField.setAccessible(true);

            for (int i = 0; i < sensorOwners.size(); i++) {
                final LivingEntity body = sensorOwners.get(i);
                final double follow = body.getAttributeValue(Attributes.FOLLOW_RANGE);
                final AABB queryBox = body.getBoundingBox().inflate(follow, follow, follow);
                final List<LivingEntity> expectedLiving = new ArrayList<>();
                for (final LivingEntity cand : allLiving) {
                    if (cand != body && cand.isAlive() && cand.getBoundingBox().intersects(queryBox)) {
                        expectedLiving.add(cand);
                    }
                }
                expectedLiving.sort(Comparator.comparingDouble(e -> distSq(body, e)));
                @SuppressWarnings("unchecked")
                final List<LivingEntity> actualLiving = (List<LivingEntity>) nlesField.get(livingSensors.get(i));
                assertEquals(expectedLiving.size(), actualLiving.size(), "Living sensor count mismatch at mob " + i);
                for (int k = 0; k < expectedLiving.size(); k++) {
                    assertEquals(
                        distSq(body, expectedLiving.get(k)),
                        distSq(body, actualLiving.get(k)),
                        1.0E-9D,
                        "Living sensor distance ordering mismatch at mob " + i + " idx " + k
                    );
                }

                final double rangeSq = follow * follow;
                final List<Player> expectedPlayers = new ArrayList<>();
                for (final ServerPlayer sp : localPlayers) {
                    if (!sp.isSpectator() && distSq(body, sp) < rangeSq) {
                        expectedPlayers.add(sp);
                    }
                }
                expectedPlayers.sort(Comparator.comparingDouble(e -> distSq(body, e)));
                @SuppressWarnings("unchecked")
                final List<Player> actualPlayers = (List<Player>) psField.get(playerSensors.get(i));
                assertEquals(expectedPlayers, actualPlayers, "PlayerSensor mismatch at mob " + i);
            }

            // Clear must nullify all unconsumed slots (S-002)
            coord.clearTickPrecomputedSlots();
            for (final var s : livingSensors) {
                assertEquals(null, nlesField.get(s), "Unconsumed living sensor slot must be cleared");
            }
            for (final var s : playerSensors) {
                assertEquals(null, psField.get(s), "Unconsumed player sensor slot must be cleared");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("B4 gl_sparse_voxel_astar_walk_range solves 64 requests concurrently across 4 threads with zero races")
    void nativeSparseVoxelAStarRunsConcurrentlyAcross4WorkerThreads() throws Exception {
        assertTrue(GoldLeafNativeBridge.isAvailable(), "libgoldleaf_native must be loaded");

        final byte[] tile = new byte[SectionVoxelTileArena.TILE_BYTES];
        // Solid stone floor at y=1, wall at x=6 (y=2..4, z=2..7), 1-block step at x=9..12 (y=2), hazard at (3,2,12)
        final byte solid = (byte) (SectionVoxelTileArena.VOXEL_SOLID_FULL | SectionVoxelTileArena.VOXEL_NON_EMPTY_COL);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                setNibble(tile, x, 1, z, solid);
            }
        }
        for (int z = 2; z <= 7; z++) {
            for (int y = 2; y <= 4; y++) {
                setNibble(tile, 6, y, z, solid);
            }
        }
        for (int x = 9; x <= 12; x++) {
            for (int z = 0; z < 16; z++) {
                setNibble(tile, x, 2, z, solid);
            }
        }
        setNibble(tile, 3, 2, 12, (byte) SectionVoxelTileArena.VOXEL_HAZARD_SPECIAL);

        final int tableSize = 16;
        final int tableMask = tableSize - 1;
        final int nReqs = 64;
        final int strideNodes = 96;

        final NativeOffHeapAllocator.NativeBlock tileBlock = NativeOffHeapAllocator.allocateZeroed(tile.length, 64L, true);
        final NativeOffHeapAllocator.NativeBlock keysBlock = NativeOffHeapAllocator.allocateZeroed((long) tableSize * 8L, 64L, true);
        final NativeOffHeapAllocator.NativeBlock descsBlock = NativeOffHeapAllocator.allocateZeroed((long) tableSize * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES, 64L, true);
        final NativeOffHeapAllocator.NativeBlock gridBlock = NativeOffHeapAllocator.allocateZeroed(GoldLeafNativeBridge.GL_SPARSE_VOXEL_GRID_BYTES, 64L, true);
        final NativeOffHeapAllocator.NativeBlock reqsBlock = NativeOffHeapAllocator.allocateZeroed((long) nReqs * GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES, 64L, true);
        final NativeOffHeapAllocator.NativeBlock resBlock = NativeOffHeapAllocator.allocateZeroed((long) nReqs * GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES, 64L, true);
        final NativeOffHeapAllocator.NativeBlock outPoolBlock = NativeOffHeapAllocator.allocateZeroed((long) nReqs * strideNodes * 3L * 4L, 64L, true);

        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            MemorySegment.copy(tile, 0, tileBlock.segment(), ValueLayout.JAVA_BYTE, 0L, tile.length);
            final MemorySegment keysSeg = keysBlock.segment();
            final MemorySegment descsSeg = descsBlock.segment();
            for (int i = 0; i < tableSize; i++) {
                keysSeg.set(LONG_LE, (long) i * 8L, GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY);
            }
            insertNibbleDesc(keysSeg, descsSeg, tableMask, 0, 0, 0, tileBlock.segment().address());
            insertUniformAirDesc(keysSeg, descsSeg, tableMask, 0, 1, 0);

            final MemorySegment gridSeg = gridBlock.segment();
            gridSeg.set(LONG_LE, 0L, keysSeg.address());
            gridSeg.set(LONG_LE, 8L, descsSeg.address());
            gridSeg.set(INT_LE, 16L, tableMask);
            gridSeg.set(INT_LE, 20L, 0);

            final MemorySegment reqsSeg = reqsBlock.segment();
            for (int i = 0; i < nReqs; i++) {
                final long base = (long) i * GoldLeafNativeBridge.GL_SPARSE_PATH_REQ_BYTES;
                if (i % 4 == 3) {
                    // Hazard-adjacent request -> must fail closed SPECIAL
                    reqsSeg.set(INT_LE, base, 3);
                    reqsSeg.set(INT_LE, base + 4L, 2);
                    reqsSeg.set(INT_LE, base + 8L, 11);
                    reqsSeg.set(INT_LE, base + 12L, 3);
                    reqsSeg.set(INT_LE, base + 16L, 2);
                    reqsSeg.set(INT_LE, base + 20L, 13);
                } else {
                    // Detour + 1-block step-up
                    reqsSeg.set(INT_LE, base, 2);
                    reqsSeg.set(INT_LE, base + 4L, 2);
                    reqsSeg.set(INT_LE, base + 8L, 4);
                    reqsSeg.set(INT_LE, base + 12L, 10);
                    reqsSeg.set(INT_LE, base + 16L, 3);
                    reqsSeg.set(INT_LE, base + 20L, 4);
                }
                reqsSeg.set(FLOAT_LE, base + 24L, 0.6F);
                reqsSeg.set(FLOAT_LE, base + 28L, 1.8F);
                reqsSeg.set(INT_LE, base + 32L, 3);
                reqsSeg.set(INT_LE, base + 36L, 512);
                reqsSeg.set(INT_LE, base + 40L, 0);
                reqsSeg.set(INT_LE, base + 44L, strideNodes);
            }

            final CountDownLatch latch = new CountDownLatch(4);
            final AtomicInteger nativeErr = new AtomicInteger();
            for (int s = 0; s < 4; s++) {
                final int lo = s * 16;
                final int hi = lo + 16;
                pool.execute(() -> {
                    try {
                        final int rc = GoldLeafNativeBridge.sparseVoxelAStarWalkRange(
                            gridSeg, -64, 320, reqsSeg, resBlock.segment(), outPoolBlock.segment(), strideNodes, lo, hi
                        );
                        if (rc != GoldLeafNativeBridge.GL_OK) {
                            nativeErr.compareAndSet(0, rc);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
            assertEquals(0, nativeErr.get(), "All 4 concurrent worker slices must return GL_OK");

            final MemorySegment resSeg = resBlock.segment();
            final MemorySegment outSeg = outPoolBlock.segment();
            for (int i = 0; i < nReqs; i++) {
                final long rOff = (long) i * GoldLeafNativeBridge.GL_SPARSE_PATH_RES_BYTES;
                final int st = resSeg.get(INT_LE, rOff);
                final int len = resSeg.get(INT_LE, rOff + 4L);
                if (i % 4 == 3) {
                    assertEquals(GoldLeafNativeBridge.GL_ASTAR_FALLBACK_SPECIAL, st, "Hazard req must return SPECIAL at " + i);
                } else {
                    assertEquals(GoldLeafNativeBridge.GL_ASTAR_OK, st, "Valid req must return OK at " + i);
                    assertTrue(len >= 9 && len <= strideNodes, "Unexpected path len=" + len);
                    final long pBase = (long) i * strideNodes * 3L * 4L;
                    assertEquals(2, outSeg.get(INT_LE, pBase));
                    assertEquals(2, outSeg.get(INT_LE, pBase + 4L));
                    assertEquals(4, outSeg.get(INT_LE, pBase + 8L));
                    final long pLast = pBase + (long) (len - 1) * 12L;
                    assertEquals(10, outSeg.get(INT_LE, pLast));
                    assertEquals(3, outSeg.get(INT_LE, pLast + 4L));
                    assertEquals(4, outSeg.get(INT_LE, pLast + 8L));
                }
            }
        } finally {
            pool.shutdownNow();
            tileBlock.freeNow();
            keysBlock.freeNow();
            descsBlock.freeNow();
            gridBlock.freeNow();
            reqsBlock.freeNow();
            resBlock.freeNow();
            outPoolBlock.freeNow();
        }
    }

    private static double distSq(final LivingEntity a, final LivingEntity b) {
        final double dx = a.getX() - b.getX();
        final double dy = a.getY() - b.getY();
        final double dz = a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static void setNibble(final byte[] tile, final int x, final int y, final int z, final byte flags) {
        final int v = (y << 8) | (z << 4) | x;
        final int idx = v >> 1;
        if ((v & 1) == 0) {
            tile[idx] = (byte) ((tile[idx] & 0xF0) | (flags & 0x0F));
        } else {
            tile[idx] = (byte) ((tile[idx] & 0x0F) | ((flags & 0x0F) << 4));
        }
    }

    private static void insertNibbleDesc(
        final MemorySegment keysSeg,
        final MemorySegment descsSeg,
        final int mask,
        final int sx, final int sy, final int sz,
        final long payloadAddr
    ) {
        final long key = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
        int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & mask;
        while (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
            slot = (slot + 1) & mask;
        }
        keysSeg.set(LONG_LE, (long) slot * 8L, key);
        final long base = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;
        descsSeg.set(LONG_LE, base, payloadAddr);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_NIBBLE_2KIB);
    }

    private static void insertUniformAirDesc(
        final MemorySegment keysSeg,
        final MemorySegment descsSeg,
        final int mask,
        final int sx, final int sy, final int sz
    ) {
        final long key = GoldLeafNativeBridge.packSparseSectionKey(sx, sy, sz);
        int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & mask;
        while (keysSeg.get(LONG_LE, (long) slot * 8L) != GoldLeafNativeBridge.GL_SPARSE_KEY_EMPTY) {
            slot = (slot + 1) & mask;
        }
        keysSeg.set(LONG_LE, (long) slot * 8L, key);
        final long base = (long) slot * GoldLeafNativeBridge.GL_LIVE_SECTION_DESC_BYTES;
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 29L, SectionVoxelTileArena.TILE_MODE_UNIFORM);
        descsSeg.set(ValueLayout.JAVA_BYTE, base + 30L, (byte) 0);
    }
}
