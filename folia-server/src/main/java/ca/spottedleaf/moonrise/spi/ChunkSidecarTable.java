package ca.spottedleaf.moonrise.spi;

import io.papermc.paper.spi.PaperWorldgenSpi;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import org.jspecify.annotations.Nullable;

/**
 * Lazily allocated {@code xarray}-style sparse per-chunk and per-section auxiliary sidecar table
 * ({@code goldleaf-ADR-048} {@code FOLIO-03}).
 *
 * <p>Replaces eagerly allocated fields on {@code ChunkAccess} ({@code generatedFresh},
 * {@code postGenModified}, {@code gpuFeaturesApplied}, {@code vramPrecomputedLight}, and eager
 * {@code new AtomicInteger(-1)} {@code waveSlotId}) plus optional per-section caches so cold chunks
 * with zero auxiliary metadata pay only one null compressed-OOP reference ({@code 4 B}) and zero
 * sidecar heap allocations ({@code S-002}, {@code S-005}).</p>
 *
 * @governedBy goldleaf-ADR-048, goldleaf-ADR-045, goldleaf-ADR-001
 * @trace S-002, S-004, S-005
 */
public final class ChunkSidecarTable {

    public static final int FLAG_GENERATED_FRESH = 1 << 0;
    public static final int FLAG_POST_GEN_MODIFIED = 1 << 1;
    public static final int FLAG_GPU_FEATURES_APPLIED = 1 << 2;

    private static final AtomicIntegerFieldUpdater<ChunkSidecarTable> FLAGS_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(ChunkSidecarTable.class, "flags");
    private static final AtomicIntegerFieldUpdater<ChunkSidecarTable> WAVE_SLOT_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(ChunkSidecarTable.class, "waveSlotId");
    private static final AtomicReferenceFieldUpdater<ChunkSidecarTable, Object[]> SECTION_SLOTS_UPDATER =
        AtomicReferenceFieldUpdater.newUpdater(ChunkSidecarTable.class, Object[].class, "sectionSidecars");

    private volatile int flags;
    private volatile int waveSlotId = -1;
    private volatile PaperWorldgenSpi.@Nullable PrecomputedChunkLight vramPrecomputedLight;
    private volatile @Nullable Object[] sectionSidecars;

    public boolean isGeneratedFresh() {
        return (this.flags & FLAG_GENERATED_FRESH) != 0;
    }

    public void markGeneratedFresh() {
        int prev;
        int next;
        do {
            prev = this.flags;
            next = (prev | FLAG_GENERATED_FRESH) & ~FLAG_POST_GEN_MODIFIED;
        } while (!FLAGS_UPDATER.compareAndSet(this, prev, next));
    }

    public boolean isPostGenModified() {
        return (this.flags & FLAG_POST_GEN_MODIFIED) != 0;
    }

    public void markPostGenModified() {
        int prev;
        do {
            prev = this.flags;
            if ((prev & FLAG_POST_GEN_MODIFIED) != 0) {
                return;
            }
        } while (!FLAGS_UPDATER.compareAndSet(this, prev, prev | FLAG_POST_GEN_MODIFIED));
    }

    public boolean isGpuFeaturesApplied() {
        return (this.flags & FLAG_GPU_FEATURES_APPLIED) != 0;
    }

    public void markGpuFeaturesApplied() {
        int prev;
        do {
            prev = this.flags;
            if ((prev & FLAG_GPU_FEATURES_APPLIED) != 0) {
                return;
            }
        } while (!FLAGS_UPDATER.compareAndSet(this, prev, prev | FLAG_GPU_FEATURES_APPLIED));
    }

    public int waveSlotId() {
        return this.waveSlotId;
    }

    public void setWaveSlotId(final int slotId) {
        WAVE_SLOT_UPDATER.set(this, slotId);
    }

    public int takeWaveSlotId() {
        return WAVE_SLOT_UPDATER.getAndSet(this, -1);
    }

    public PaperWorldgenSpi.@Nullable PrecomputedChunkLight vramPrecomputedLight() {
        return this.vramPrecomputedLight;
    }

    public void setVramPrecomputedLight(final PaperWorldgenSpi.@Nullable PrecomputedChunkLight light) {
        this.vramPrecomputedLight = light;
    }

    public PaperWorldgenSpi.@Nullable PrecomputedChunkLight consumeVramPrecomputedLight() {
        final PaperWorldgenSpi.PrecomputedChunkLight light = this.vramPrecomputedLight;
        if (light != null) {
            this.vramPrecomputedLight = null;
        }
        return light;
    }

    public @Nullable Object getSectionSidecar(final int sectionIdx) {
        final Object[] arr = this.sectionSidecars;
        if (arr == null || sectionIdx < 0 || sectionIdx >= arr.length) {
            return null;
        }
        return arr[sectionIdx];
    }

    public void setSectionSidecar(final int sectionCount, final int sectionIdx, final @Nullable Object sidecar) {
        if (sectionIdx < 0 || sectionIdx >= sectionCount) {
            return;
        }
        Object[] arr = this.sectionSidecars;
        if (arr == null) {
            if (sidecar == null) {
                return;
            }
            final Object[] created = new Object[sectionCount];
            if (SECTION_SLOTS_UPDATER.compareAndSet(this, null, created)) {
                arr = created;
            } else {
                arr = this.sectionSidecars;
            }
        }
        if (arr != null && sectionIdx < arr.length) {
            arr[sectionIdx] = sidecar;
        }
    }

    public int allocatedSectionSidecarCount() {
        final Object[] arr = this.sectionSidecars;
        if (arr == null) {
            return 0;
        }
        int count = 0;
        for (final Object o : arr) {
            if (o != null) {
                count++;
            }
        }
        return count;
    }
}
