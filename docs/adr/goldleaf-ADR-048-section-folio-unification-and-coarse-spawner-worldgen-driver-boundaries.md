# goldleaf-ADR-048 — `SectionFolio` Representation Unification and Coarse `NaturalSpawner` / `ChunkStatusTasks` Driver Boundaries

**Status:** Proposed
**Date:** 2026-12-12
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25), `goldleaf-ADR-001`, `goldleaf-ADR-004`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-019`, `goldleaf-ADR-024`, `goldleaf-ADR-025`, `goldleaf-ADR-029`, `goldleaf-ADR-040`, `goldleaf-ADR-041`, `goldleaf-ADR-045`, `ADR-115`, `S-001`, `S-002`, `S-004`, `S-005`, `F-001`.

---

## Context

Two structural patch-stack bottlenecks dominate GoldLeaf's chunk-representation overhead and its upcoming `Minecraft 26.4` forward-port rebase surface (`goldleaf-ADR-025`):

1. **Three-Level Chunk/Section Wrapper Duality & Header Bloat (`26` GoldLeaf patches, `+1,657 / -120` lines):**
   - Across `ChunkAccess.java` (`4` patches: `0022`, `0034`, `0044`, `0046`; `+355/-17`, `10` added fields), `LevelChunkSection.java` (`7` patches: `0012`, `0022`, `0025`, `0026`, `0038`, `0044`, `0046`; `+698/-27`, `16` added fields), `PalettedContainer.java` (`7` patches: `0012`, `0022`, `0028`, `0034`, `0035`, `0044`, `0046`; `+262/-35`), and `LevelChunk.java` (`8` GoldLeaf patches on top of Folia `0001`/`0007`), GoldLeaf currently spreads section state across **three overlapping wrapper layers**:
     - `ChunkAccess#paper$sparseDescriptor` (`LcaNativeChunkDescriptor`),
     - `LevelChunkSection#paper$directBacking` / `paper$uniformState` / `paper$lazyFactory` / `paper$lazyLevel` / `paper$lazyPos` / `paper$lazySectionY` / `states`, and
     - `PalettedContainer#paper$coldBacking` (`ColdSectionBackingSpi`).
   - On top of that duality, optional per-section and per-chunk sidecars (`goldleaf$pathTypeCache`, `goldleaf$lightOpacityHint`, `goldleaf$vramPrecomputedLight`, `goldleaf$waveSlotId`, `goldleaf$generatedFresh`, `goldleaf$postGenModified`, `goldleaf$gpuFeaturesApplied`) are stored inline in every `LevelChunkSection` / `ChunkAccess` object header even when unused (`90%+` of cold/underground sections never allocate a `ChunkEpochPathTypeCache` or `PrecomputedChunkLight`).
   - While `goldleaf-ADR-045` unifies the **off-heap binary layout** (`ActiveSlab` + 8-byte `OffHeapDirtyOverlay` + `QsbrReclaimer`), the Java-side wrapper triad and inline sidecar fields remain fragmented. Linux 5.16+ solved the identical multi-layer wrapper problem (`struct page` vs. compound head vs. tail pages) by introducing **`struct folio`** (Matthew Wilcox) as one canonical descriptor backed by an **`xarray` sidecar table** on `address_space` for sparse auxiliary metadata.
2. **Fine-Grained Interception Inside `NaturalSpawner` and `45` Worldgen/Biome/Starlight Classes (`~3,800+` added lines — Largest `26.4+` Rebase Hazard):**
   - **`NaturalSpawner.java` (`5` GoldLeaf patches: `0031`, `0037`, `0042`, `0045`, `0046`; `+1,031 / -132` lines):** GoldLeaf's single largest patched Mojang class. The entire 3-phase BSP parallel proposal engine (`goldleaf-ADR-041`) and lookup-hint/biome-cache fast paths (`0037`, `0042`) are interleaved directly inside Mojang's `NaturalSpawner.java`.
   - **Worldgen (`0015`, `0022`, `0023`, `0025`, `0046`; `45` upstream files, `+2,764` added lines):** Fine-grained hooks are patched into `35+` individual Mojang internal classes (`PerlinNoise`, `SmearedPerlinNoise`, `GradientNoise`, `NoiseStack`, `Climate`, `MultiNoiseBiomeSource`, `Aquifer`, `Beardifier`, `MaterialSystem`, `MaterialRuleContext`, `BiomeCondition`, `NotCondition`, `YCondition`, `ConditionRule`, `SequenceRule`, `OreFeature`, `AbstractOreFeature`, `GeodeFeature`, `MonsterRoomFeature`, `SculkPatchFeature`, `TreeFeature`, `PlacementContext`, `FeaturePlacer`, `BiomeFilter`, `UniformHeight`, `Xoroshiro*`, `WorldgenRandom`).
   - When `Minecraft 26.4` shifts to per-block biomes (`goldleaf-ADR-025`) and refactors Mojang's noise/feature internals, maintaining fine-grained patches across `35+` internal Mojang classes creates an enormous rebase tax. Early graphics drivers hooked every fixed-function call; modern OS/GPU drivers (Vulkan command buffers, Linux `struct sched_class`) compile the declarative pipeline *once* at init and intercept strictly at **coarse submission boundaries**, leaving the stock implementation completely unmodified as the pure fallback driver.

---

## Decision

GoldLeaf shall (1) unify Java-side chunk section representation on a Linux `struct folio`-style **`SectionFolio`** descriptor + sparse **`ChunkSidecarTable`** (complementing `goldleaf-ADR-045`'s off-heap `ActiveSlab` + `QsbrReclaimer`), and (2) replace fine-grained Mojang class patches in `NaturalSpawner` and worldgen with **coarse Layer 1 driver boundaries** (`NaturalSpawnerSpi` and the 6-entrypoint `ChunkStatusTasks` + `StarLightInterface` driver seam), enforcing seven normative invariants (`FOLIO-01..07`).

### 1. Normative Specifications & Invariants (`FOLIO-01..07`)

1. **`FOLIO-01` (Single Canonical Per-Section Descriptor — `SectionFolio`):**
   - `ChunkAccess` shall own one canonical per-section descriptor array (`SectionFolio[]` / slot view backed by `LcaNativeChunkDescriptor` + `GoldLeafOffHeapBlockSectionBacking` from `goldleaf-ADR-045`) that serves as the **sole source of truth** for:
     - `ActiveSlab` slice & `OffHeapDirtyOverlay` (`ZCR-01..03`),
     - uniform-section `BlockState` (`uniformState`),
     - `sectionEpoch` (`int`),
     - `nonEmptyBlockCount` / `tickingBlockCount` / `tickingFluidCount` / `specialCollidingBlockCount` (`short[4]` or packed `long`), and
     - compact inline `byte flags` (packing `lightOpacityHint` (2 bits), `residencyTier` (2 bits), `hasSidecar` (1 bit)).
   - Duplicate backing/uniform/lazy fields across `LevelChunkSection` (`paper$directBacking`, `paper$uniformState`, `paper$lazyFactory`, `paper$lazyLevel`, `paper$lazyPos`, `paper$lazySectionY`) and `PalettedContainer` (`paper$coldBacking`) shall be retired for live chunks. `LevelChunkSection#recalcBlockCounts()`, `setBlockState`, and `ChunkSerializer` shall read and write `nonEmptyBlockCount`, `tickingBlockCount`, `tickingFluidCount`, and `specialCollidingBlockCount` directly through `SectionFolio` with no shadow `short` count fields left on `LevelChunkSection` that can drift out of sync.
2. **`FOLIO-02` (1:1 Persistent Lightweight `LevelChunkSection` Wrapper & Cold-Delegating `states` Compatibility):**
   - To preserve object-reference identity for Mojang, Starlight, Moonrise, and plugin callers that cache `LevelChunkSection` instances or read `LevelChunkSection#states` directly, `ChunkAccess#getSection(i)` shall retain a **1:1 persistent lightweight `LevelChunkSection` wrapper** bound to its `SectionFolio` slot (rather than allocating transient view objects per call), and `LevelChunkSection#states` shall retain a thin cold-delegating `PalettedContainer` shell (hydrating a mutable `PalettedContainer` backing *only* upon explicit `HOT_MUTABLE` promotion per `goldleaf-ADR-045` `ZCR-01`).
   - All hot engine reads (`getBlockState`, collision, fluid, lighting, wire encode, C11 `GlLiveSectionDesc`) shall read `SectionFolio` directly without synchronizing duplicated state across three wrapper layers.
3. **`FOLIO-03` (Sparse `ChunkSidecarTable` (`xarray`-Style Out-of-Header Metadata)):**
   - Optional, sparsely populated per-chunk and per-section auxiliary structures (`ChunkEpochPathTypeCache`, `PrecomputedChunkLight`, `waveSlotId`, worldgen provenance flags `generatedFresh`/`postGenModified`/`gpuFeaturesApplied`) shall be removed from `LevelChunkSection` and `ChunkAccess` object headers and stored in a compact lazily allocated `ChunkSidecarTable` (single nullable reference on `ChunkAccess`, dense small array indexed by `(sectionIdx, sidecarKind)` allocated only when a section actually attaches auxiliary metadata).
   - Cold chunks with zero auxiliary caches pay **1 reference (`4 B` compressed OOP)** per chunk instead of `~20–24 B`/section (`~480–576 B` per `24`-section chunk) for the 7 inline sidecar fields alone—and when combined with retiring duplicate backing/lazy fields in `FOLIO-01` (`~48–64 B`/section), reclaim **`~1.6–2.1 KiB`/chunk** of per-chunk header bloat (measured directly via JOL in `Gate 2A`).
4. **`FOLIO-04` (Coarse `NaturalSpawnerSpi` Driver Boundary):**
   - `NaturalSpawner.java` and `ServerChunkCache.java` shall retain **only** a thin Layer 1 `NaturalSpawnerSpi` delegate (`~15–25` lines total at `ServerChunkCache#tickSpawningChunks` / `NaturalSpawner#spawnForChunk`), exposing immutable region-local snapshot inputs (`spawnState`, eligible chunk slice, `MobCategory` caps, `RegionReadFanOutSpi`).
   - All `~1,031` lines of Phase 1/2/3 BSP parallel spawn proposal logic, chunk-hint lookups, and biome caches (`0031`, `0037`, `0042`, `0045`, `0046`) shall live entirely in Layer 2 (`dev.leafcraft.goldleaf.spawner`), verified against unmodified vanilla `NaturalSpawner` by deterministic differential parity tests (`goldleaf-ADR-019`, `goldleaf-ADR-041`).
   - When disabled or on an unsupported custom `ChunkGenerator` / mixin hook, Layer 1 falls through directly to unmodified vanilla `NaturalSpawner` with zero behavior divergence (`S-001`, `S-004`).
5. **`FOLIO-05` (Coarse 5-Stage `ChunkStatusTasks` + `StarLightInterface` Worldgen Driver Boundary — 6 Entrypoints):**
   - Worldgen acceleration (`goldleaf-ADR-017`, `0024`, `0026`, `0029`) shall intercept Mojang's worldgen pipeline strictly at **six coarse submission boundaries** (the 5 `ChunkStatusTasks` terrain stages plus lighting handoff):
     1. `ChunkStatusTasks#generateBiomes` (`BIOMES`),
     2. `ChunkStatusTasks#generateNoise` (`NOISE`),
     3. `ChunkStatusTasks#generateSurface` (`SURFACE`),
     4. `ChunkStatusTasks#generateCarvers` (`CARVERS`),
     5. `ChunkStatusTasks#generateFeatures` (`FEATURES`), and
     6. `StarLightInterface` / `ChunkLightTask` (VRAM/native precomputed light handoff).
   - At dimension initialization (`RandomState` / `NoiseBasedChunkGenerator` creation), GoldLeaf's Typed-AST-to-IR compiler (`DensityFunctionIrLowerer`, `ADR-017`/`024`/`029`) inspects the dimension's declarative `Holder` / `Codec` / `RegistryAccess` definitions (using public getters or minimal side-effect-free read-only accessor methods where Mojang fields are `private`) and compiles either a native C11/SIMD or OpenCL/Vulkan stage driver—or marks that stage `FALLBACK_VANILLA`.
6. **`FOLIO-06` (Zero Evaluation / Control-Flow Patches in Internal Mojang Noise/Material/Feature Classes):**
   - Fine-grained evaluation and control-flow hooks inside internal Mojang worldgen classes (`PerlinNoise`, `SmearedPerlinNoise`, `GradientNoise`, `NoiseStack`, `Climate`, `Aquifer`, `MaterialSystem`, `MaterialRuleContext`, `*Condition`, `*Rule`, `OreFeature`, `AbstractOreFeature`, `GeodeFeature`, `MonsterRoomFeature`, `SculkPatchFeature`, `TreeFeature`, `PlacementContext`, `FeaturePlacer`, `BiomeFilter`, `UniformHeight`) shall be systematically retired in favor of Layer 2 compiled stage drivers + unmodified vanilla fallback.
   - Where Mojang lacks public getters on `private` declarative fields (e.g., `PerlinNoise#noiseLevels`/`amplitudes`, `NormalNoise#first`/`second`, `XoroshiroRandomSource` seeds, `SurfaceRules` condition sources), Layer 1 may retain **strictly read-only, zero-logic getter/accessor methods** (avoiding fragile reflection on `26.4+`) while forbidding any execution-path interception or behavioral mutation inside those classes.
   - Any datapack construct or custom feature not covered by the compiled IR falls back cleanly **per-feature** (inside Layer 2's `FEATURES` driver, iterating the biome's `PlacedFeature` list to run compiled C11/GPU fast paths for supported vanilla feature types while delegating unsupported custom features directly to unmodified `PlacedFeature#placeWithBiomeCheck`, avoiding an all-or-nothing whole-stage fallback cliff) or per-stage to unmodified vanilla Mojang code (`goldleaf-ADR-024`, `S-004`), guaranteeing `100%` parity with zero silent corruption.
7. **`FOLIO-07` (Forward-Port Isolation for `Minecraft 26.4+` Per-Block Biomes):**
   - Both `SectionFolio` and the 6-entrypoint `ChunkStatusTasks` + `StarLightInterface` driver boundary shall abstract biome storage behind a version-neutral `SectionBiomeView` interface (`4x4x4` quart in `26.3`, `16x16x16` per-block in `26.4`, `goldleaf-ADR-025`), ensuring the `26.4` rebase touches only the thin Layer 1 adapter rather than `~45` scattered worldgen and section patches.

---

### 2. System Architecture

```text
1. SectionFolio Unification (Java Wrapper Layer <-> ADR-045 Off-Heap Slab)
---------------------------------------------------------------------------
ChunkAccess (1 nullable ChunkSidecarTable + SectionFolio[] slots)
   +-- SectionFolio[i]  <-- SOLE source of truth
   |     +-- ActiveSlab slice + OffHeapDirtyOverlay (ADR-045 + QsbrReclaimer)
   |     +-- uniformState / sectionEpoch / blockCounts / packed flags
   |     +-- 1:1 persistent LevelChunkSection + cold-delegating states shell
   +-- ChunkSidecarTable (lazily allocated xarray-style sparse sidecars)
         +-- ChunkEpochPathTypeCache | PrecomputedChunkLight | waveSlotId | genFlags

2. Coarse Driver Boundaries (Replacing ~45 Internal Mojang Patches)
---------------------------------------------------------------------------
ServerChunkCache#tickSpawningChunks         ChunkStatusTasks (5 stages) + StarLightInterface
        |                                                |
        v (~15-line Layer 1 delegate)                    v (6 coarse entrypoints)
  NaturalSpawnerSpi (L1)                     PaperWorldgenSpi (L1 Coarse Stage Driver)
        |                                                |
   +----+--------------------+                      +----+--------------------------+
   | Supported               | Fallback             | Compiled IR Supported         | Unsupported Datapack
   v                         v                      v                               v
GoldLeafParallelSpawner   Unmodified Vanilla   C11 SIMD / OpenCL / Vulkan     Unmodified Vanilla
(L2: 3-phase BSP,         NaturalSpawner.java  Stage Driver (L2, ADR-017/029) Mojang Noise/Features
 ADR-041, 0 L1 sprawl)                         (0 patches in Perlin/Ore/Tree) (100% parity fallback)
```

---

### 3. Affected Classes & Module Scope

All modifications remain strictly inside `:GoldLeaf:folia-server`:

- **Layer 1 SPIs (`ca.spottedleaf.moonrise.spi`, `io.papermc.paper.spi`):** New `SectionFolioSpi`, `NaturalSpawnerSpi`; streamline `PaperWorldgenSpi` around the 5 `ChunkStatusTasks` stage methods + `StarLightInterface`.
- **Layer 1 Patches (`GoldLeaf/folia-server/minecraft-patches/features/`):**
  - Consolidate `ChunkAccess.java`, `LevelChunkSection.java`, `PalettedContainer.java`, `LevelChunk.java` (`0012`, `0022`, `0025`, `0026`, `0028`, `0034`, `0035`, `0038`, `0044`, `0046`) around `SectionFolio` + `ChunkSidecarTable`.
  - Shrink `NaturalSpawner.java` (`0031`, `0037`, `0042`, `0045`, `0046`) from `+1,031` lines down to a `~15`-line `NaturalSpawnerSpi` delegate.
  - Retire fine-grained patches across `~35` Mojang internal worldgen classes in `0015`, `0022`, and `0046` once each stage's Layer 2 compiled driver achieves full parity.
- **Layer 2 (`dev.leafcraft.goldleaf.storage`, `spawner`, `worldgen`):** `SectionFolio`, `ChunkSidecarTable`, new `dev.leafcraft.goldleaf.spawner.GoldLeafParallelSpawner`, and stage-level `ChunkStatusTasks` driver adapters in `dev.leafcraft.goldleaf.worldgen`.

---

### 4. Staged Delivery & Mandatory Verification Gates

1. **Milestone 1 — `NaturalSpawnerSpi` Extraction (`FOLIO-04`, Immediate Highest Rebase Win):**
   - Extract the `~1,031` lines of BSP proposal and chunk-hint logic from `NaturalSpawner.java` into Layer 2 `dev.leafcraft.goldleaf.spawner.GoldLeafParallelSpawner` behind `NaturalSpawnerSpi`.
   - **Gate 1A:** `NaturalSpawnerDifferentialParityTest` running identical seeded worlds and entity distributions through unmodified vanilla `NaturalSpawner` vs. `GoldLeafParallelSpawner`, asserting bit-exact spawn positions, mob-cap accounting, and zero `NaturalSpawner.java` regression (`goldleaf-ADR-019`, `goldleaf-ADR-041`).
2. **Milestone 2 — `SectionFolio` & `ChunkSidecarTable` (`FOLIO-01`, `FOLIO-02`, `FOLIO-03`, `FOLIO-07`, Sequencing After `ADR-045` Milestone 1):**
   - Introduce `SectionFolio` (backed by `ADR-045`'s `ActiveSlab` + `OffHeapDirtyOverlay` + `QsbrReclaimer`) and `ChunkSidecarTable`; collapse duplicate backing fields in `LevelChunkSection` and `PalettedContainer`.
   - **Gate 2A:** `SectionFolioViewParityTest` verifying legacy `getSection(i)` / `getStates()` / `setBlockState()` / `HOT_MUTABLE` promotion parity, `ChunkSidecarTable` lazy allocation (`0` sidecar allocations on cold chunks), and measurable per-chunk Java heap header reduction via JOL / `smaps_rollup` (`SCORECARD.md` Metric 4).
3. **Milestone 3 — 5-Stage `ChunkStatusTasks` + `StarLightInterface` Driver Boundary & Worldgen Patch Retirement (`FOLIO-05`, `FOLIO-06`, `FOLIO-07`):**
   - Consolidate compiled C11/OpenCL/Vulkan worldgen interception onto `ChunkStatusTasks` (`BIOMES`, `NOISE`, `SURFACE`, `CARVERS`, `FEATURES`) + `StarLightInterface`, replacing internal Mojang field-access patches with clean metadata inspection (or minimal package-private read accessors) and removing fine-grained hooks from `PerlinNoise`, `Aquifer`, `MaterialSystem`, `OreFeature`, `GeodeFeature`, `TreeFeature`, etc.
   - **Gate 3A:** `WorldgenStageDriverParityTest` verifying bit-exact chunk generation across vanilla Overworld/Nether/End + custom datapack dimensions (`goldleaf-ADR-024`), automatic `FALLBACK_VANILLA` on unsupported custom features (`S-004`), and non-regression of `Chunky` 10k CPU/GPU throughput (`>=` current baseline).

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep Fine-Grained Hooks in Mojang Worldgen Classes (`0015`/`0022`/`0046`)** | Every Mojang worldgen refactor (starting immediately with `26.4` per-block biomes in `goldleaf-ADR-025`) breaks dozens of patch hunks across `35+` files, turning routine upstream syncs into multi-day manual merges. |
| **Keep `LevelChunkSection` + `PalettedContainer` Wrapper Fields Alongside `LcaNativeChunkDescriptor`** | Preserves 3-layer state synchronization complexity (`paper$sparseDescriptor` vs. `paper$directBacking` vs. `paper$coldBacking`) and wastes `~1.6–2.1 KiB`/chunk on duplicated backing/lazy fields and null sidecar fields for cold sections. |
| **Bypass Vanilla `NaturalSpawner` With Bytecode Mixins Instead of a Layer 1 SPI** | GoldLeaf owns its Layer 1 patch stack (`goldleaf-ADR-001`); a `~15`-line typed Java `NaturalSpawnerSpi` is cleaner, statically verified by `javac`, and avoids mixin fragility while still achieving near-zero patch churn. |

---

## Consequences

- **Positive:**
  - Removes `~3,800+` lines of fine-grained feature logic from Mojang patches (`NaturalSpawner.java` + `~35` worldgen classes), drastically reducing `Minecraft 26.4+` rebase cost (`goldleaf-ADR-025`).
  - Eliminates 3-layer section-wrapper duplication and shrinks cold-chunk Java heap footprint via `SectionFolio` + lazy `ChunkSidecarTable`.
  - Makes differential parity testing (`GoldLeaf` vs. unmodified vanilla `NaturalSpawner` and vanilla `ChunkStatusTasks`) trivial because both drivers coexist cleanly behind coarse SPIs.
- **Negative / Trade-offs:**
  - Retiring fine-grained feature-level patches (e.g., `OreFeature`, `GeodeFeature`, `TreeFeature`) requires either full Layer 2 stage-driver coverage for those features or accepting unmodified vanilla execution for partially accelerated `FEATURES` chunks until the Layer 2 feature batcher covers them.
  - Extracting read-only AST metadata from Mojang's private `DensityFunction` / `SurfaceRules` / `PlacedFeature` implementations without patching their evaluation methods requires clean `Codec` / `Registry` inspection or minimal accessor records.

---

## References

- Related ADRs:
  - `GoldLeaf/docs/adr/goldleaf-ADR-004-worldgen-patching-boundary-and-gpu-offload-spi.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-024-datapack-worldgen-ast-coverage-and-parity-contract.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-025-minecraft-26-4-forward-port-architecture.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md`
- Verified Source Seams & Patches:
  - `GoldLeaf/folia-server/minecraft-patches/features/0012-*`, `0015-*`, `0022-*`, `0023-*`, `0025-*`, `0034-*`, `0035-*`, `0037-*`, `0038-*`, `0042-*`, `0044-*`, `0045-*`, `0046-*`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaNativeChunkDescriptor.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/DensityFunctionIrLowerer.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/PaperWorldgenSpi.java`
- Foundational OS, Systems & Compute Specifications:
  - M. Wilcox, Linux Kernel `struct folio` (`include/linux/mm_types.h`, Linux `5.16+`) and [XArray (`lib/xarray.c`)](https://docs.kernel.org/core-api/xarray.html) sparse sidecar metadata.
  - Linux Kernel `struct sched_class` coarse scheduling driver boundary; Khronos Group, [The Vulkan Specification](https://www.khronos.org/registry/vulkan/specs/1.2-extensions/html/chap2.html) (coarse command-buffer submission vs. legacy immediate-mode interception) and [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html).
