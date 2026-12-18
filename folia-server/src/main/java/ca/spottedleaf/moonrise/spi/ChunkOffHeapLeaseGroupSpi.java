package ca.spottedleaf.moonrise.spi;

import org.jspecify.annotations.Nullable;

/**
 * Chunk-scoped off-heap section lease group SPI anchoring at most one fallback
 * {@link java.lang.ref.Cleaner} per {@code ChunkAccess} instead of per-section cleaners
 * ({@code goldleaf-ADR-053}, {@code REQ-GL-MEM-009}).
 *
 * <p>Owned strongly by {@code ChunkAccess} and transferred atomically from {@code ProtoChunk}
 * to {@code LevelChunk} during chunk upgrade so {@code ProtoChunk} GC never fires premature
 * cleanup while the upgraded {@code LevelChunk} remains live ({@code S-002}).</p>
 *
 * @governedBy goldleaf-ADR-045, goldleaf-ADR-053, goldleaf-ADR-040
 * @trace REQ-GL-MEM-009, S-002, S-004, S-005
 */
public interface ChunkOffHeapLeaseGroupSpi {

    /**
     * Binds or replaces the retirement callback for {@code sectionIndex}; any displaced prior
     * callback is retired immediately via QSBR.
     *
     * @param sectionIndex zero-based section index within the chunk
     * @param retireAction idempotent retirement callback, or {@code null} to clear the slot
     */
    void bindSectionLease(int sectionIndex, @Nullable Runnable retireAction);

    /**
     * Clears {@code sectionIndex} only if it still holds {@code expectedAction}.
     *
     * @param sectionIndex   zero-based section index within the chunk
     * @param expectedAction previously bound retirement callback
     */
    void clearSectionLease(int sectionIndex, @Nullable Runnable expectedAction);

    /**
     * Deterministically retires all live section leases on chunk unload and unlinks the chunk's
     * single fallback {@link java.lang.ref.Cleaner} immediately ({@code S-002}).
     */
    void releaseAllOnUnload();

    /**
     * Returns the number of currently bound non-null section leases in this group.
     *
     * @return count of active section lease slots
     */
    int activeLeaseCount();
}
