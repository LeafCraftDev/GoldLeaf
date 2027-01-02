package dev.leafcraft.goldleaf.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.junit.jupiter.api.Test;

/**
 * Gate 1 unit tests for Option A lock-free cross-seam read-only POI and entity snapshots
 * ({@code goldleaf-ADR-061}, {@code S-002}, {@code F-001}).
 */
class CrossSeamSnapshotTest {

    @Test
    void poiRecordFreeTicketsFieldIsVolatileForCrossSeamVisibility() throws Exception {
        final Field freeTickets = PoiRecord.class.getDeclaredField("freeTickets");
        assertTrue(
            Modifier.isVolatile(freeTickets.getModifiers()),
            "PoiRecord#freeTickets must be volatile for lock-free cross-seam occupancy reads"
        );
    }

    @Test
    void poiSectionCopyOnWriteSnapshotUpdatesOnAddRemoveAndClear() throws Exception {
        final PoiSection section = new PoiSection(() -> { });
        final PoiRecord[] initial = section.paper$getReadOnlySnapshot();
        assertEquals(0, initial.length, "Empty PoiSection snapshot must have length 0");

        final Holder<PoiType> holder = Holder.direct(new PoiType(Set.of(), 1, 1));
        final BlockPos posA = new BlockPos(2, 64, 3);
        final BlockPos posB = new BlockPos(5, 65, 7);

        final PoiRecord recA = section.add(posA, holder);
        assertTrue(recA != null);
        final PoiRecord[] afterA = section.paper$getReadOnlySnapshot();
        assertEquals(1, afterA.length);
        assertEquals(posA, afterA[0].getPos());
        assertNotSame(initial, afterA, "Snapshot must be rebuilt copy-on-write on add");

        final PoiRecord recB = section.add(posB, holder);
        assertTrue(recB != null);
        final PoiRecord[] afterB = section.paper$getReadOnlySnapshot();
        assertEquals(2, afterB.length);
        assertEquals(1, afterA.length, "Prior snapshot array must remain immutable for concurrent readers");

        section.remove(posA);
        final PoiRecord[] afterRemoveA = section.paper$getReadOnlySnapshot();
        assertEquals(1, afterRemoveA.length);
        assertEquals(posB, afterRemoveA[0].getPos());

        // Verify clear resets to shared EMPTY_SNAPSHOT (S-002)
        final Method clearMethod = PoiSection.class.getDeclaredMethod("clear");
        clearMethod.setAccessible(true);
        clearMethod.invoke(section);
        final PoiRecord[] afterClear = section.paper$getReadOnlySnapshot();
        assertEquals(0, afterClear.length);
        assertSame(initial, afterClear, "Clear must reset snapshot to shared EMPTY_SNAPSHOT (S-002)");
    }

    @Test
    void chunkEntitySlicesSnapshotFieldAndStatusAreVolatileAndStartEmpty() throws Exception {
        final Field snapshotField = ChunkEntitySlices.class.getDeclaredField("paper$allEntitiesSnapshot");
        assertTrue(
            Modifier.isVolatile(snapshotField.getModifiers()),
            "ChunkEntitySlices#paper$allEntitiesSnapshot must be volatile for lock-free cross-seam reads"
        );
        final Field statusField = ChunkEntitySlices.class.getDeclaredField("status");
        assertTrue(
            Modifier.isVolatile(statusField.getModifiers()),
            "ChunkEntitySlices#status must be volatile for lock-free FullChunkStatus visibility"
        );

        final ChunkEntitySlices slices = new ChunkEntitySlices(null, 0, 0, null, null, -4, 19);
        assertEquals(0, slices.paper$getAllEntitiesSnapshot().length);

        final Method rebuild = ChunkEntitySlices.class.getDeclaredMethod("paper$rebuildAllEntitiesSnapshot");
        rebuild.setAccessible(true);
        final Object initialEmpty = slices.paper$getAllEntitiesSnapshot();
        rebuild.invoke(slices);
        assertSame(
            initialEmpty,
            slices.paper$getAllEntitiesSnapshot(),
            "Empty ChunkEntitySlices must retain shared EMPTY_ENTITY_SNAPSHOT (S-002)"
        );
    }

    @Test
    void entityLookupAndPoiManagerExposeLockFreeReadOnlySnapshotMethods() throws Exception {
        final Method entitySnap = ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup.class
            .getMethod(
                "paper$getReadOnlyEntitiesSnapshot",
                net.minecraft.world.entity.Entity.class,
                net.minecraft.world.phys.AABB.class,
                java.util.List.class,
                java.util.function.Predicate.class
            );
        assertFalse(Modifier.isSynchronized(entitySnap.getModifiers()), "Snapshot scan must be lock-free");

        final Method poiSnap = net.minecraft.world.entity.ai.village.poi.PoiManager.class
            .getMethod("paper$getReadOnlySnapshotIfLoaded", long.class);
        assertFalse(Modifier.isSynchronized(poiSnap.getModifiers()), "POI snapshot lookup must be lock-free");
    }
}
