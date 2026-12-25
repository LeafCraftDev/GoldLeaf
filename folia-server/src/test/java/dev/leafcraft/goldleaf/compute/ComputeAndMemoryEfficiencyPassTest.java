package dev.leafcraft.goldleaf.compute;

import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Codec;
import dev.leafcraft.goldleaf.storage.GhostChunkInvalidationRegistry;
import io.papermc.paper.entity.activation.ActivationRange;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementRequirements;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.advancements.AdvancementTree;
import net.minecraft.advancements.CriterionTriggerInstance;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.resources.Identifier;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Gate 1 deterministic unit tests for the ADR-backed compute and memory efficiency pass:
 * <ul>
 *   <li>Pillar 1: Zero-alloc dual-mode {@link ActivationRange} geometry and predicate parity
 *       ({@code goldleaf-ADR-037} Pillar 2, {@code goldleaf-ADR-039} Pillar 1, {@code S-001}).</li>
 *   <li>Pillar 2: {@link GhostChunkInvalidationRegistry} atomic-counter O(1) idle fast path
 *       ({@code goldleaf-ADR-038}, {@code S-002}, {@code S-005}).</li>
 *   <li>Pillar 3: Shared immutable {@link ServerAdvancementManager} trigger template, copy-on-write
 *       {@link PlayerAdvancements} listener overrides, lazy {@link AdvancementProgress}, and dynamic
 *       advancement-map invalidation ({@code goldleaf-ADR-037} Pillar 3, {@code S-001}, {@code S-002}).</li>
 * </ul>
 *
 * @governedBy goldleaf-ADR-037, goldleaf-ADR-038, goldleaf-ADR-039, goldleaf-ADR-041, goldleaf-ADR-017
 * @trace S-001, S-002, S-004, S-005, F-001
 */
final class ComputeAndMemoryEfficiencyPassTest {

    private static final class DummyInstance implements CriterionTriggerInstance {
        @Override
        public void validate(final net.minecraft.world.level.storage.loot.ValidationContextSource validator) {
        }
    }

    private static final class DummyTrigger implements CriterionTrigger<DummyInstance> {
        @Override
        public Codec<DummyInstance> codec() {
            return com.mojang.serialization.MapCodec.unit(new DummyInstance()).codec();
        }
    }

    @Test
    void activationRangeInflatedIntersectsMatchesVanillaAabbBitForBit() {
        final AABB playerBb = new AABB(10.0, 64.0, -20.0, 10.6, 65.8, -19.4);
        final int rangeXZ = 32;
        final int worldHeight = 384;
        final AABB vanillaInflated = playerBb.inflate(rangeXZ, worldHeight, rangeXZ);

        final AABB[] probes = new AABB[] {
            new AABB(42.5, 64.0, -20.0, 43.0, 65.0, -19.0),     // strictly inside maxX
            new AABB(42.6, 64.0, -20.0, 43.0, 65.0, -19.0),     // touching boundary (must be false)
            new AABB(-22.5, 64.0, -20.0, -22.0, 65.0, -19.0),   // touching minX boundary (must be false)
            new AABB(-22.5, 64.0, -20.0, -21.999, 65.0, -19.0), // strictly inside minX
            new AABB(10.0, 450.0, -20.0, 11.0, 451.0, -19.0),   // outside +worldHeight
            new AABB(10.0, 449.0, -20.0, 11.0, 450.0, -19.0),   // inside +worldHeight
            new AABB(10.0, 64.0, 12.6, 11.0, 65.0, 13.0),       // touching +Z boundary (must be false)
            new AABB(10.0, 64.0, 12.599, 11.0, 65.0, 13.0)      // strictly inside +Z
        };

        for (final AABB entityBb : probes) {
            final boolean expected = vanillaInflated.intersects(entityBb);
            final boolean actual = ActivationRange.goldleaf$intersectsInflated(
                entityBb.minX, entityBb.minY, entityBb.minZ,
                entityBb.maxX, entityBb.maxY, entityBb.maxZ,
                playerBb.minX, playerBb.minY, playerBb.minZ,
                playerBb.maxX, playerBb.maxY, playerBb.maxZ,
                rangeXZ, worldHeight
            );
            assertEquals(expected, actual, "Mismatch for entity AABB " + entityBb);
        }
    }

    @Test
    void activationEntityPredicateFiltersAlreadyActiveAndMarkers() {
        final ActivationRange.ActivationEntityPredicate predicate = new ActivationRange.ActivationEntityPredicate();
        predicate.currentTick = 100L;
        predicate.tickMarkers = false;

        final Entity staleMob = mock(Entity.class);
        staleMob.activatedTick = 99L;
        assertTrue(predicate.test(staleMob));

        final Entity activeMob = mock(Entity.class);
        activeMob.activatedTick = 100L;
        assertFalse(predicate.test(activeMob));

        final net.minecraft.world.entity.Marker marker = mock(net.minecraft.world.entity.Marker.class);
        marker.activatedTick = 0L;
        assertFalse(predicate.test(marker));

        predicate.tickMarkers = true;
        assertTrue(predicate.test(marker));
    }

    @Test
    void ghostRegistryAtomicFastPathTracksLifecycleAndConcurrencyCleanly() throws Exception {
        final GhostChunkInvalidationRegistry registry = new GhostChunkInvalidationRegistry();

        assertFalse(registry.hasAnyInvalidated(1L));
        assertFalse(registry.isInvalidated(1L, 100L));
        assertFalse(registry.isChunkTracked(100L));
        assertEquals(0, registry.viewerCountForChunk(100L));
        assertEquals(0, registry.onChunkMutated(100L));

        registry.registerGhost(1L, 100L);
        registry.registerGhost(2L, 100L);
        registry.registerGhost(2L, 200L);
        assertTrue(registry.isChunkTracked(100L));
        assertEquals(2, registry.viewerCountForChunk(100L));
        assertFalse(registry.hasAnyInvalidated(1L));

        assertEquals(2, registry.onChunkMutated(100L));
        assertTrue(registry.hasAnyInvalidated(1L));
        assertTrue(registry.hasAnyInvalidated(2L));
        assertTrue(registry.isInvalidated(1L, 100L));

        assertTrue(registry.unregisterGhostAndPollInvalidated(1L, 100L));
        assertFalse(registry.hasAnyInvalidated(1L));
        assertEquals(1, registry.viewerCountForChunk(100L));

        assertEquals(2, registry.unregisterViewer(2L));
        assertFalse(registry.hasAnyInvalidated(2L));
        assertFalse(registry.isChunkTracked(100L));
        assertFalse(registry.isChunkTracked(200L));
        assertEquals(0, registry.trackedViewerCount());
        assertEquals(0, registry.trackedChunkCount());

        // Multi-threaded register/mutate/unregister stress verifies atomic counters return to zero (S-002).
        final int threads = 4;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger errors = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                final long viewerId = 1000L + t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 250; i++) {
                            final long chunkKey = i % 16;
                            registry.registerGhost(viewerId, chunkKey);
                            registry.onChunkMutated(chunkKey);
                            registry.hasAnyInvalidated(viewerId);
                            registry.unregisterGhost(viewerId, chunkKey);
                        }
                    } catch (final Throwable ex) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, errors.get());
        assertEquals(0, registry.trackedViewerCount());
        assertEquals(0, registry.trackedChunkCount());
        assertFalse(registry.hasAnyInvalidated(1000L));
        assertEquals(0, registry.onChunkMutated(0L));

        registry.registerGhost(7L, 77L);
        registry.clear();
        assertFalse(registry.isChunkTracked(77L));
        assertFalse(registry.hasAnyInvalidated(7L));
    }

    @Test
    void playerAdvancementsSharesImmutableTemplateAndCopiesOnWritePerTrigger(@TempDir final Path tempDir) throws Exception {
        final DummyTrigger triggerA = new DummyTrigger();
        final DummyTrigger triggerB = new DummyTrigger();
        final DummyInstance instA1 = new DummyInstance();
        final DummyInstance instA2 = new DummyInstance();
        final DummyInstance instB1 = new DummyInstance();

        final Identifier id1 = Identifier.fromNamespaceAndPath("goldleaf", "adv_one");
        final Identifier id2 = Identifier.fromNamespaceAndPath("goldleaf", "adv_two");

        final Advancement adv1 = new Advancement(
            Optional.empty(),
            Optional.empty(),
            AdvancementRewards.EMPTY,
            Map.of(
                "c1", new Criterion<>(triggerA, instA1),
                "c2", new Criterion<>(triggerA, instA2)
            ),
            AdvancementRequirements.allOf(List.of("c1", "c2")),
            false
        );
        final Advancement adv2 = new Advancement(
            Optional.empty(),
            Optional.empty(),
            AdvancementRewards.EMPTY,
            Map.of("only_b", new Criterion<>(triggerB, instB1)),
            AdvancementRequirements.allOf(List.of("only_b")),
            false
        );
        final AdvancementHolder holder1 = new AdvancementHolder(id1, adv1);
        final AdvancementHolder holder2 = new AdvancementHolder(id2, adv2);

        final ServerAdvancementManager manager = mock(ServerAdvancementManager.class, Mockito.CALLS_REAL_METHODS);
        manager.advancements = Map.of(id1, holder1, id2, holder2);
        final AdvancementTree tree = new AdvancementTree();
        tree.addAll(manager.advancements.values());
        when(manager.tree()).thenReturn(tree);

        final DataFixer dataFixer = mock(DataFixer.class);
        final PlayerList playerList = mock(PlayerList.class);
        final ServerPlayer player1 = mock(ServerPlayer.class);
        final ServerPlayer player2 = mock(ServerPlayer.class);

        final PlayerAdvancements pa1 = new PlayerAdvancements(dataFixer, playerList, manager, tempDir.resolve("p1.json"), player1);
        final PlayerAdvancements pa2 = new PlayerAdvancements(dataFixer, playerList, manager, tempDir.resolve("p2.json"), player2);

        // Both players share the exact immutable template maps (zero per-player TriggerInstanceKey duplication).
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> mapA1 = pa1.getTriggerMapForType(triggerA);
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> mapA2 = pa2.getTriggerMapForType(triggerA);
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> mapB1 = pa1.getTriggerMapForType(triggerB);
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> mapB2 = pa2.getTriggerMapForType(triggerB);
        assertNotNull(mapA1);
        assertNotNull(mapB1);
        assertSame(mapA1, mapA2, "Untouched players must share identical TriggerA map instance");
        assertSame(mapB1, mapB2, "Untouched players must share identical TriggerB map instance");
        assertEquals(2, mapA1.size());
        assertEquals(1, mapB1.size());

        // Lazy progress: unstarted advancements must not materialize AdvancementProgress objects until accessed.
        final var progressField = PlayerAdvancements.class.getDeclaredField("progress");
        progressField.setAccessible(true);
        assertEquals(0, ((Map<?, ?>) progressField.get(pa1)).size(), "Fresh player progress map must remain empty");

        // Copy-on-write on partial removal: removing c1 from pa1 leaves pa2 and TriggerB untouched.
        final Method removeListener = PlayerAdvancements.class.getDeclaredMethod(
            "removeListener", CriterionTrigger.class, PlayerAdvancements.TriggerInstanceKey.class
        );
        removeListener.setAccessible(true);
        final Method addListener = PlayerAdvancements.class.getDeclaredMethod(
            "addListener", Criterion.class, PlayerAdvancements.TriggerInstanceKey.class
        );
        addListener.setAccessible(true);

        final PlayerAdvancements.TriggerInstanceKey keyA1 = new PlayerAdvancements.TriggerInstanceKey(holder1, "c1");
        final PlayerAdvancements.TriggerInstanceKey keyB1 = new PlayerAdvancements.TriggerInstanceKey(holder2, "only_b");
        removeListener.invoke(pa1, triggerA, keyA1);

        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> pa1AfterRemoveA = pa1.getTriggerMapForType(triggerA);
        assertNotNull(pa1AfterRemoveA);
        assertNotSame(mapA2, pa1AfterRemoveA);
        assertEquals(1, pa1AfterRemoveA.size());
        assertFalse(pa1AfterRemoveA.containsKey(keyA1));
        assertEquals(2, pa2.getTriggerMapForType(triggerA).size(), "Shared template and pa2 must remain immutable");
        assertSame(mapB2, pa1.getTriggerMapForType(triggerB), "Untouched TriggerB must stay shared");

        // Removing the sole listener on triggerB must install EMPTY_TRIGGER_MAP sentinel (returning null, never unmasking shared).
        removeListener.invoke(pa1, triggerB, keyB1);
        assertNull(pa1.getTriggerMapForType(triggerB), "Drained trigger must return null, not unmask shared template");
        assertEquals(1, pa2.getTriggerMapForType(triggerB).size());

        // Re-adding (e.g., on revoke) restores the listener cleanly from EMPTY_TRIGGER_MAP.
        addListener.invoke(pa1, new Criterion<>(triggerB, instB1), keyB1);
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> pa1RestoredB = pa1.getTriggerMapForType(triggerB);
        assertNotNull(pa1RestoredB);
        assertTrue(pa1RestoredB.containsKey(keyB1));

        // Lazy getOrStartProgress materializes on demand; no-op revoke on unstarted holder2 does not allocate.
        assertFalse(pa2.revoke(holder2, "only_b"));
        assertEquals(0, ((Map<?, ?>) progressField.get(pa2)).size());
        final AdvancementProgress materialized = pa2.getOrStartProgress(holder1);
        assertNotNull(materialized);
        assertEquals(1, ((Map<?, ?>) progressField.get(pa2)).size());

        // Dynamic manager.advancements replacement (CraftMagicNumbers.loadAdvancements parity) rebuilds template.
        final Identifier id3 = Identifier.fromNamespaceAndPath("goldleaf", "adv_dynamic");
        final DummyInstance instB2 = new DummyInstance();
        final AdvancementHolder holder3 = new AdvancementHolder(
            id3,
            new Advancement(
                Optional.empty(),
                Optional.empty(),
                AdvancementRewards.EMPTY,
                Map.of("dyn", new Criterion<>(triggerB, instB2)),
                AdvancementRequirements.allOf(List.of("dyn")),
                false
            )
        );
        manager.advancements = Map.of(id1, holder1, id2, holder2, id3, holder3);
        pa1.reload(manager);
        final Map<PlayerAdvancements.TriggerInstanceKey, DummyInstance> reloadedB = pa1.getTriggerMapForType(triggerB);
        assertNotNull(reloadedB);
        assertEquals(2, reloadedB.size());

        pa1.clearTriggers();
        assertNull(pa1.getTriggerMapForType(triggerA));
        assertNull(pa1.getTriggerMapForType(triggerB));
    }
}
