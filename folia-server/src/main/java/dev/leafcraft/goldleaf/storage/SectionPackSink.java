package dev.leafcraft.goldleaf.storage;

/**
 * Pluggable pack-end sink contract for bidirectional {@code .lca} Mode A section packing
 * ({@code goldleaf-ADR-031} §2.1).
 *
 * <p>Allows GPU ({@link dev.leafcraft.goldleaf.compute.LcaModeAPackKernel}), Tier 1 C11/SIMD,
 * and Tier 0 Java packers to emit validated Mode A payloads directly into a shared
 * {@link GoldLeafActivePinnedArena.ActiveSlab} slice and route that slice to live off-heap RAM,
 * vectored {@code .lca} disk gather-writes, or both in a single pack pass with zero Java heap
 * {@code byte[]} materialization ({@code S-002}, {@code S-004}).</p>
 *
 * @governedBy goldleaf-ADR-031, goldleaf-ADR-030, goldleaf-ADR-027
 * @trace S-001, S-002, S-004, S-005
 */
public enum SectionPackSink {
    /** Bind the packed {@code ActiveSlab} slice to {@link GoldLeafOffHeapModeABlockSectionBacking} (epoch-fenced). */
    ATTACH_RAM,
    /** Hand the packed {@code ActiveSlab} slice with a gather-write pin to {@link LcaDirectSectionSerializer}. */
    FLUSH_DISK,
    /** Single pack pass: bind to live off-heap RAM AND gather-write to {@code .lca} with zero copies. */
    ATTACH_RAM_AND_FLUSH_DISK
}
