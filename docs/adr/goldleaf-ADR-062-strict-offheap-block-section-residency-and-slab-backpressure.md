# goldleaf-ADR-062: Strict Off-Heap Block-Section Residency, 2 MiB Slab Evacuation, and Closed-Loop Slab Backpressure

- **Status:** Accepted (Implemented and Live-Verified)
- **Date:** 2026-12-22
- **Supersedes / Amends:** Extends `goldleaf-ADR-045` (`GoldLeafActivePinnedArena` and `GoldLeafOffHeapBlockSectionBacking`), `goldleaf-ADR-040` (direct `.lca` residency), `goldleaf-ADR-033` (`RegionChunkPacer`), and `goldleaf-ADR-053` (static memory envelope and G1 heap/slab split).

---

## 1. Context and Empirical Evidence

Live `8c/8G` mixed-survival benchmarks on `bamboo` (`vd=12`, `sd=8`, `15%` flying explorers, `15%/min` churn) revealed three coupled residency defects that caused heap growth and Full GCs even when `.lca` off-heap storage was active:

1. **Silent Java-Heap `PalettedContainer<BlockState>` Promotion:** `jcmd GC.class_histogram` at `300p` in `M2-GC2` showed `315,949` (`30.7%`) materialized Java `PalettedContainer<BlockState>` instances and `335 MiB` of Java `long[]` backing arrays (`~71.3 KiB` live heap per `NewChunkHolder`). Deserialization fallbacks, chunk-generation copies, and fallback NBT serialization silently promoted off-heap sections back into Java heap.
2. **ActiveSlab Ceiling Deadlock and Fragmentation:** With `16 MiB` CPU slabs and a strict slab budget, sparse retired slabs holding a small fraction of live sections could saturate the byte budget (`liveOffHeapBytes >= maxBudgetBytes`) and prevent `GoldLeafActivePinnedArena#evacuateSparseSlabs` from checking out a target evacuation slab, locking the arena at ceiling.
3. **Unbounded Pending Generation Against Off-Heap Slab Ceiling:** Under `400p` dispersed exploration, `RegionChunkPacer` and `AdaptiveChunkGenBackpressure` gated on JVM tenured occupancy but allowed pending chunk generations and chunk loads to overshoot the off-heap slab budget before unload drains reclaimed retired chunks.

---

## 2. Architectural Decisions

### 2.1 Fail-Closed Java Block-Section Heap Tripwire (`0080`, `S-004`)

- Add `storage.disallow-java-block-section-heap` (and JVM override `-Dgoldleaf.storage.disallowJavaBlockSectionHeap=true`) exposed through `SectionLifecycleSpi#assertJavaBlockSectionHeapAllowed(String op)` in Layer 1 (`SectionLifecycleSpi.java`, `LevelChunkSection.java`, `PalettedContainer.java`).
- When active, any attempt to allocate a `4096`-entry Java `PalettedContainer<BlockState>` or promote a direct-backed `LevelChunkSection` to Java heap (`LevelChunkSection#<init>`, `paper$materializeStates`, `PalettedContainer#createOrReuseData`, `paper$installLinear4Bit`, `copy(SimpleBitStorage)`, `paper$promoteColdBackingToMutable`) throws `IllegalStateException` immediately. `64`-entry biome `PalettedContainer` instances remain allowed.
- All four `.lca` deserializers in `LcaDirectSectionSerializer` construct direct-backed lazy sections (`states == null`) unconditionally when strict `.lca` residency is active, rather than conditioning off-heap residency on the tripwire flag.
- `LcaDirectSectionSerializer#trySerializeDirect` (`encodeBlockStatesNbtDirect`) and `extractSectionRegionVoxels` serialize non-materialized direct-backed and uniform sections straight from `paper$getUniformStateFast()`, `paper$getColdBackingDirect()`, and `LevelChunkSection#getBlockState(x, y, z)` into vanilla `block_states` NBT (`palette` + `SimpleBitStorage` `data`) without calling `LevelChunkSection#getStates()`.

### 2.2 2 MiB CPU Residency Slabs and Deadlock-Free Evacuation (`S-002`)

- Size CPU residency slabs to `2 MiB` (`targetSlabBytesForDevice`, keeping GPU slabs sized for device DMA alignment) so partial retirement frees memory at `8x` finer granularity.
- Allow `GoldLeafActivePinnedArena#evacuateSparseSlabs` a bounded single-slab emergency checkout (`1` slab above budget during compaction) when sparse retired slabs exist at budget ceiling, wire reclaim-hook evacuation triggers, run periodic maintenance (`2 s` / `2048` operations) at `slabDefragOccupancyThreshold = 0.50`, and expose global slab occupancy via `SectionLifecycleSpi#offHeapSlabOccupancyRatio`.
- Reuse free bump space in existing open writer slabs even when `liveOffHeapBytes >= budget` instead of spilling to heap.

### 2.3 Closed-Loop Off-Heap Slab Backpressure and `8G+` G1 Split (`0081`)

- **Pressure-Scaled Unload Drain (`0081`):** Scale `ChunkHolderManager` chunk unload drain rate upward as `SectionLifecycleSpi#offHeapSlabOccupancyRatio()` rises, reclaiming unused off-heap sections ahead of saturation.
- **In-Flight Pending-Gen Burst Cap and Gen/Load Runways:** Add three deterministic off-heap curves on `RegionChunkPacer` wired into `AdaptiveChunkGenBackpressure#evaluate` and `#evaluateLoadCap`:
  - `computeOffHeapMaxPendingGen(occ)`: unbounded below `0.65`, capped at `256` in `[0.65, 0.75)`, linearly tapered `256 -> 64` across `[0.75, 0.85)`, and `0` at `>= 0.85`.
  - `computeOffHeapSlabGenScale(occ)`: tapers chunk generation linearly across `[0.75, 0.85]`.
  - `computeOffHeapSlabLoadScale(occ)`: tapers `loadQueue` admissions linearly across `[0.82, 0.90]`.
- **Rebalanced `8G+` G1 Budget (`scripts/goldleaf_ram_budget.py`):** Within the same total server RAM envelope (`8,192 MiB`), allocate `1,280 MiB` off-heap slab (`-Xmx5312m` CPU / `-Xmx4928m` GPU) for `8G` G1 profiles and `1,536 MiB` for `> 8G` G1 profiles.

---

## 3. Verification and Empirical Results

- **Unit & Invariant Gates (`GoldLeafOffHeapResidencyTestSuite`):**
  - `JavaBlockSectionHeapTripwireTest`: verifies all 6 heap-promotion throw paths, biome container exemption, writer-slab reuse at budget ceiling, bounded 1-slab sparse evacuation without deadlock, off-heap pending-gen / gen / load backpressure curves, and `encodeBlockStatesNbtDirect` 4,096-voxel vanilla codec parity under `disallowJavaBlockSectionHeap=true`.
  - `ActiveSlabUnifiedResidencyTest`, `StorageMemoryEnvelopeTest`, `RegionChunkPacerTest`, `AdaptiveChunkGenBackpressureCoverageTest`, `patchStaticAudit`, and `:folia-server:checkstyleMain`.
- **Live `bamboo` Verification (`8c/8G`, `vd=12`, `sd=8`, `15%` explorers, `15%/min` churn, `-Dgoldleaf.storage.disallowJavaBlockSectionHeap=true`):**
  - `300p` `GC.class_histogram`: `0` (`0.000%`) Java `PalettedContainer<BlockState>` across `915,864-940,944` sections (down from `315,949` / `30.7%`), Java `long[]` `[J]` reduced `-54%..-63%` (`335 -> 125-154 MiB`), live heap `2,291-2,439 MiB` (`52.8-57.2 KiB / NewChunkHolder`, down `-20%..-26%`).
  - `smp-dispersed` (`dynamic-sim=false`, `-Xmx5312m + 1280m`): `400p` healthy (`19.50 TPS`, `47.4 ms`, `4.57c` CPU, Peak `VmHWM=7,588.1 MiB`, `old=54.2%`, `0` Full GCs, `0` violations, `0` saturation).

---

## 4. Consequences and Trade-offs

- **Positive:** Prevents silent Java-heap regressions in block-section storage, eliminates ceiling evacuation deadlocks, and keeps `400p` mixed survival at `0` Full GCs inside an `8 GiB` total RAM budget.
- **Negative / Trade-offs:** Strict tripwire mode fails loudly (`IllegalStateException`) if any unpatched code path or third-party mod attempts to materialize a block-state `PalettedContainer`; operators running non-off-heap-aware worldgen mods keep `storage.disallow-java-block-section-heap: false` (default).

---

## References

- Related ADRs: [`goldleaf-ADR-033`](goldleaf-ADR-033-per-region-predict-api-chunk-pacing-and-simultaneity-damping.md), [`goldleaf-ADR-040`](goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md), [`goldleaf-ADR-045`](goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md), [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md).
- Verified Source Seams & Patches:
  - `folia-server/minecraft-patches/features/0080-Paper-Layer-1-strict-off-heap-block-section-tripwire.patch`
  - `folia-server/minecraft-patches/features/0081-Paper-Layer-1-pressure-scaled-chunk-unload-drain.patch`
  - `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java`
  - `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaDirectSectionSerializer.java`
  - `folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/RegionChunkPacer.java`
  - `folia-server/src/main/java/dev/leafcraft/goldleaf/security/AdaptiveChunkGenBackpressure.java`
  - `scripts/goldleaf_ram_budget.py`
