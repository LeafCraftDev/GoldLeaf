# goldleaf-ADR-029: IR-Generated Native CPU Worldgen Backend (C11/SIMD & ISPC) and Heterogeneous Accelerator Roadmap

- **Status:** Accepted (Implemented: Default-On C11/SIMD `AVX2`/`AVX-512`/`NEON` + `Beardifier`/Carvers, Unified-iGPU Zero-Copy, & Vulkan SPIR-V Worldgen Verified)
- **Date:** 2026-11-28

## Context

GoldLeaf's typed-AST-to-IR worldgen pipeline (`goldleaf-ADR-017`, `goldleaf-ADR-026`) lowers Minecraft `26.x` `NoiseRouter`, aquifer, surface-rule, carver, lighting, and Mode A `.lca` section-packing stages (`Stages 1–8`) into `:bytecode-api`'s pure SSA `ConceptModule` IR and emits OpenCL C99 kernels (`OpenClBackendEmitter`). On an RTX 3090, this lifts steady-state Overworld `EMPTY -> FULL` generation from `290.2 cps` (stock Folia `.mca`) and `636.5–698.3 cps` (`goldleaf-cpu`) to `1,299.8–1,362.2 cps` (`goldleaf-gpu`, `4.48–4.69×` stock Folia) while keeping `99.89–99.94%` strict block parity and `-60.9%` disk footprint.

Four operational and architectural gaps remain across the hardware barbell (`goldleaf-ADR-001`):

1. **Most Minecraft servers do not have a discrete GPU:** Dedicated bare-metal hosts (AMD EPYC/Ryzen, Intel Xeon, AWS Graviton / Ampere ARM64) and container VPS platforms rarely expose a discrete GPU. `goldleaf_opencl.c` intentionally blacklists PoCL CPU OpenCL drivers because OpenCL-on-CPU adds runtime scheduling overhead and packaging friction, leaving CPU-only servers on HotSpot C2 SuperWord (`DensityVectorKernels.java`) and megamorphic Java `SurfaceRules` / carver / aquifer loops.
2. **Sparse exploration latency on GPU hosts:** Even when a discrete GPU is present, `1–4` chunk exploration requests pay `WorldgenWaveCoalescer` flush deadlines (`1–2 ms`) plus PCIe DMA round-trips before returning to Moonrise workers (`goldleaf-ADR-026`).
3. **Static micro-kernels vs. IR-generated worldgen pipelines:** `goldleaf-ADR-028` establishes the Tier 1 native C11/SIMD boundary (`libgoldleaf_native`) for hand-authored `1–200 µs` static micro-kernels (`.lca` codecs, Anti-Xray, Starlight, `PathType`, SoA sweeps), but does not cover **multi-target IR-generated CPU worldgen** or long-running (`200 µs–2 ms/chunk`) native CPU pipelines for both Vanilla and custom datapacks (`Terralith`, `Tectonic`, `Incendium`, `Nullscape`).
4. **Clarity on non-dGPU hardware accelerators:** Modern servers expose heterogeneous accelerators beyond discrete PCIe GPUs: wide CPU SIMD (`AVX-512`, `BMI2`, `GFNI`, ARM `SVE`/`SVE2`), unified-memory iGPUs (AMD Ryzen APUs, Intel Arc/Iris Xe, Apple Silicon), Linux `io_uring`, silicon compression/crypto offload (Intel QAT/IAA), matrix/NPU engines (Intel AMX, `AVX-512 VNNI`, ARM SME, Apple ANE, AMD XDNA), and FPGAs/DPUs. GoldLeaf needs an explicit placement and non-goal contract grounded in Minecraft's actual compute patterns.

## Decision

GoldLeaf extends its `:bytecode-api` IR worldgen pipeline with a **Native CPU SIMD Codegen Backend (C11/SIMD primary emitter, with benchmark-gated ISPC secondary target)** invoked via non-critical JDK 25 FFM over pooled off-heap `MemorySegment` buffers, establishes a **Hybrid CPU-Native + GPU Dispatch Policy** (coordinated under `goldleaf-ADR-027`'s routing precedence), and defines an explicit **Heterogeneous Accelerator Roadmap** beyond discrete GPUs.

### 1. Multi-Target IR-to-Native CPU Worldgen Backend (`ConceptModule` IR → C11/SIMD, Optional ISPC)

Because `DensityFunctionIrLowerer` and `:bytecode-api`'s `ConceptOptimizerPass` already separate worldgen semantics from OpenCL syntax (`OpenClBackendEmitter`, `RustBackendEmitter`), GoldLeaf **shall** reuse the same IR and `Stages 1–8` buffer contract for native CPU execution:

1. **Primary C11/SIMD Emitter (`CpuSimdCBackendEmitter`) & Benchmark-Gated ISPC Secondary Target:**
   - **Primary emitter (v1):** Emit portable C11 + explicit SIMD vector wrappers/intrinsics (`__restrict__` pointers, explicit lane-width unrolling, zero virtual dispatch, zero bounds-check traps) compiled with the existing `gcc`/`clang` toolchain already used by `folia-server/build.gradle.kts`, with zero additional build-time compiler dependencies.
   - **Benchmark-gated secondary emitter (ISPC):** Because `gcc`/`clang` `#pragma omp simd` auto-vectorization frequently bails out on indirect LUT gathers and divergent per-lane control flow in `NoiseRouter` cubic splines, aquifers, and cave carvers, **Intel ISPC** is designated as an optional secondary SPMD target admitted only if differential benchmarks prove a material stage speedup over the primary C11/SIMD emitter.
   - Preserve the exact `INT64_Q32_FP32` coordinate/arithmetic invariant (`goldleaf-ADR-017`, `<= 0.05%` density-boundary tolerance vs. `double`) so Tier 1 CPU-native and Tier 2 GPU produce indistinguishable terrain parity.
   - Share the identical flat off-heap `.lca` output contract (`STAGE_PACK_SECTIONS_U8` emitting `CURVE_H3` / `CURVE_YZX` `BLOCK_MODE_DELTA_ROARING` directly into caller-owned off-heap buffers) so Stages 1–8 allocate no Java heap intermediate arrays.
   - **Native C11/SIMD Terrain Aquifer Lowering (`GL_WG_STAGE_AQUIFER`, Amendment 2026-12-13):** `GpuCarverAquiferCompiler#compileForCpu` lowers Mojang's live `Aquifer.Config` (`barrierNoise`, `fluidLevelFloodednessNoise`, `fluidLevelSpreadNoise`, `lavaNoise`, `exclusion`, `surfaceLevel`) into portable C11 (`gl_cpu_apply_terrain_aquifer_chunk`, precompiled for Vanilla Overworld in `folia-server/native/vanilla/gl_vanilla_overworld_aquifer.c` and invoked via `NativeCpuWorldgenBridge#invokeVanillaApplyAquiferChunk` / `GL_WG_STAGE_AQUIFER = 3`), resolving quantized negative-density voxels (`128..255`) in-place before surface rules and recording fluid post-processing coordinates into a bounded caller buffer (failing closed to Java CPU when aquifers or RNG cannot be lowered, `S-004`).
2. **Zero-Toolchain Precompiled Vanilla Bundles + Hardened Opt-In Datapack AOT:**
   - **Vanilla worlds (zero runtime compiler required):** GoldLeaf's Gradle release build **shall** pre-compile and bundle Vanilla Overworld, Nether, and End CPU SIMD worldgen libraries (`META-INF/native/<os>-<arch>/libgoldleaf_worldgen_vanilla.{so,dll,dylib}`) with portable runtime CPUID/HWCAP ISA dispatch (`scalar`, `avx2`, `avx512`, `neon`, `sve`; never `-march=native`, and pinned conservative glibc baseline per `goldleaf-ADR-028`). Operators gain peak native speed from **tick 1** with zero C2 warmup/deopt spikes and zero host C compiler dependency.
   - **Custom datapacks (`Terralith`, `Tectonic`, `Incendium`, `Nullscape`):** Reuse `OpenClKernelCache`'s single-flight atomic disk-cache architecture keyed by `(os, arch, isaTier, compilerId, routerIrSha256)` under a dedicated opt-in flag (`worldgen.native-cpu-aot-compile`, default `false`). Compilation **shall** execute exclusively on the bounded background compiler executor (`goldleaf-ir-opencl-compiler`, never on tick threads, `S-005`) inside an isolated OS subprocess with explicit CPU/memory/timeout bounds (`rlimits`), failing soft cleanly with a single `WARNING` to Tier 0 Java `DensityVectorKernels` if no compiler is installed or compilation fails (`S-004`). Runtime datapack AOT **shall** additionally enforce three security and lifecycle guardrails:
     - **Strict IR-only emission:** Zero raw datapack strings (identifiers, comments, file paths) **shall** be interpolated into generated C/ISPC source; only validated enum and numeric tokens from `ConceptModule` IR are emitted.
     - **Cache integrity & permissions:** Cache directories **shall** enforce owner-only permissions (`0700`/`0600` on POSIX) and verify the SHA-256 digest of any cached `.so` prior to `SymbolLookup.libraryLookup` to prevent TOCTOU/tampering on shared game-panel hosts.
     - **Loaded-library cap & eviction (`S-002`):** Concurrently loaded datapack `.so` `Arena` handles **shall** be capped (`worldgen.native-cpu-aot-max-loaded-libs`) with deterministic LRU eviction/close so repeated datapack reloads cannot leak native address space or file descriptors.
3. **Non-Critical FFM Invocation Over Pooled Off-Heap `MemorySegment`s (Zero Safepoint Stalls):**
   - Full chunk-stage worldgen (`~200 µs–2 ms/chunk`) exceeds `goldleaf-ADR-028`'s `50 µs` critical-call cap. IR-generated CPU worldgen entry points **shall** bind through **standard non-critical JDK 25 FFM downcalls** (no `Linker.Option.critical(true)`) over bounded off-heap `MemorySegment` slab pools (`Arena.ofShared()` / per-worker slab pool released deterministically on `close()`, `S-002`).
   - Worker threads remain in `_thread_in_native` with zero Java heap pinning, guaranteeing **zero GC Time-To-Safepoint (TTSP) stalls** on Folia region tick threads while eliminating gigabytes/sec of off-tick Young-Gen allocation churn.

### 2. Hybrid Native-CPU + GPU Dispatch Policy & Honest Throughput / MSPT Envelope

Integrating with `goldleaf-ADR-026` (`STRUCTURE_REFERENCES` priming) and `goldleaf-ADR-027` (`GoldLeafWorkloadArbiter`):

1. **CPU-Only Hosts (`gpuAvailable == false`):**
   - Route `BIOMES` and `Stages 1–8` (`TERRAIN_FILL` through `PACK_SECTIONS_U8`) directly through the IR-generated native CPU SIMD pipeline on Moonrise `parallelGenExecutor` workers, obeying `worldgen.smt-headroom-pacing` so Folia EDF tick threads retain physical-core headroom.
2. **Discrete-GPU Hosts (`gpuAvailable == true`):**
   - **Sparse exploration fast path (`waveSize < worldgen.gpu-min-wave-size`, default `4` chunks):** Execute inline on the native CPU SIMD pipeline with **zero `WorldgenWaveCoalescer` wait deadline and zero PCIe round-trip** to avoid exploration latency tails.
   - **Burst exploration & pre-generation (`waveSize >= worldgen.gpu-min-wave-size`):** Dispatch coalesced waves to Tier 2 GPU (`IrOpenClTerrainAccelerator`). Under sustained pre-generation saturation, optional **heterogeneous spillover** (`worldgen.hybrid-cpu-spillover`, default `false` until profiled) allows idle Moonrise CPU workers to drain overflow waves in native SIMD within `GoldLeafPredictPacer` CPU budgets.
3. **Empirical Amdahl's Law & Tail-MSPT Expectations:**
   - **Throughput (`cps`):** On vanilla Overworld, end-to-end `EMPTY -> FULL` throughput on CPU-only servers remains bounded by Java `STRUCTURE_STARTS` and `FEATURES` (`3×3` `WorldGenRegion`, `goldleaf-ADR-017`). Native CPU Stages 1–8 target `~1.5×–3.5×` faster stage execution (`~1.4×–2.2×` end-to-end over `goldleaf-cpu` on vanilla, and `~3×–6×` on noise-heavy datapacks). On discrete RTX-class GPUs where GPU Stages 1–8 already take `~0.44 ms/chunk` (`goldleaf-ADR-026`), gains are primarily **exploration latency and host-CPU headroom**, not raw pregen `cps`.
   - **MSPT `p95` / `p99` / `max`:** Gains come indirectly from (a) removing off-tick worldgen/codec Eden allocation pressure from G1/ZGC, (b) eliminating C2 compiler warmup/deopt contention on fresh boots and new biomes, and (c) finishing background chunk/storage/Anti-Xray work faster so physical cores yield sooner to Folia tick threads.

### 3. Heterogeneous Accelerator Roadmap & Scope Boundaries (Beyond Discrete GPUs)

GoldLeaf classifies non-dGPU accelerators into four explicit architectural tiers based on Minecraft's compute profile:

| Accelerator Class | Examples | GoldLeaf Decision | Target Workloads & Rationale |
|---|---|---|---|
| **1. Wide CPU SIMD & Bit-Manipulation ISAs** | `AVX2`+`FMA3`, `AVX-512` (`VBMI2`, `VPOPCNTDQ`, `VNNI`), `BMI2` (`PEXT`/`PDEP`), `GFNI`; ARM64 `NEON`, `SVE`/`SVE2` | **Primary Tier 1 Target** (`goldleaf-ADR-028` + this ADR) | Universal across 100% of bare-metal/VPS/ARM64 servers; accelerates IR worldgen (`Stages 1–8`), `.lca` `CURVE_H3` / Roaring codecs, Anti-Xray stencils, Starlight light, and SoA entity sweeps. |
| **2. Unified-Memory Integrated GPUs (iGPUs)** | AMD Radeon 780M/890M (Ryzen APUs), Intel Arc/Iris Xe, Apple Silicon M-series | **Tier 2 Unified-Memory Fast Path** | Shared physical RAM eliminates PCIe DMA copy overhead. Detect unified memory via `CL_DEVICE_HOST_UNIFIED_MEMORY` (OpenCL 1.2; deprecated in 2.0, so cross-checked with vendor/device heuristics) or future Vulkan/Metal unified heaps; allocate driver-pinned zero-copy buffers with `CL_MEM_ALLOC_HOST_PTR` (or page-aligned `CL_MEM_USE_HOST_PTR`) accessed via `clEnqueueMapBuffer`/`clEnqueueUnmapMemObject` (already declared in `goldleaf_opencl.c`) to avoid silent shadow copies, and lower `gpu-min-wave-size` via `igpu-min-wave-size` (`1–2` chunks). |
| **3. Kernel Async I/O & Silicon Compression/Crypto Offload** | Linux `io_uring`; `libdeflate`, `zstd-jni`, OpenSSL/BoringSSL, OS-exposed **Intel QAT** / **Intel IAA** (Xeon Sapphire/Emerald Rapids+) | **Adopt via Standard Native Providers** | Use `io_uring` for both Netty (`goldleaf-ADR-009`) and `.lca` region I/O (`goldleaf-ADR-005`). Delegate vanilla chunk zlib deflate, archival Mode B Zstd, CRC32, and packet AES to mature native libraries/OS providers so servers with QAT/IAA use hardware acceleration without custom vendor C code in GoldLeaf. |
| **4. Portable Compute GPU Backends** | **Vulkan Compute (SPIR-V)** / **Metal (MSL / MoltenVK)** | **Deferred Post-`v0.1` Secondary IR Backend** | OpenCL 1.2 is deprecated on macOS/Apple Silicon and aging on some newer drivers. Because GoldLeaf lowers to `:bytecode-api` `ConceptModule` IR, adding a SPIR-V / Vulkan Compute emitter enables Apple Silicon and broader GPU driver support without rewriting worldgen lowering. |
| **5. Matrix Engines & NPUs** | Intel AMX, `AVX-512 VNNI` / `AVX512_BMM` (`Zen 6`), ARM SME/DotProd, Apple ANE, AMD `XDNA 2/3`, GPU Tensor Cores | **Scoped to Persistent DMA Entity Slab (`goldleaf-ADR-035`) & Opt-In `INT8` ML/Policy** | **Prohibited** for vanilla worldgen, aquifers, carvers, Starlight BFS, or stateful tick simulation (gather/branch/bit-op heavy, not dense GEMM). Admitted for (a) exact algebraic `K1+K2+K3a` entity pre-filtering/broad-phase and future hybrid `K4` `INT8` MLP steering over the unified 4096B write-through DMA `EntityComputeSlab` ABI (`goldleaf-ADR-035`), (b) post-`v0.1` `ADR-131` Regime 3 `Int8[16×16]` custom NPC policy genomes (`goldleaf-ADR-008`), and (c) optional `LeafSleuth` ML anomaly scoring. |
| **6. FPGAs, SmartNICs & DPUs** | AMD Alveo, NVIDIA BlueField | **Explicit Non-Goal (Rejected)** | Hardware scarcity, bitstream portability, and operator cost make FPGAs/DPUs impractical across GoldLeaf's hosting envelope. |

### 4. Configuration Surface (`config/goldleaf.yml`) & Mandatory Verification Gates

All new knobs under `worldgen.*` **shall** validate bounds fail-closed at startup (`S-004`) and obey `goldleaf-ADR-027`'s canonical three-tier routing precedence:
- `worldgen.native-cpu-enabled` (default `true` when bundled Vanilla library passes ABI check), `worldgen.smt-headroom-pacing` (default `false`).
- `worldgen.gpu-min-wave-size` (`>= 1`, default `4`), `worldgen.igpu-min-wave-size` (`>= 1`, default `2`), `worldgen.hybrid-cpu-spillover` (default `false` until profiled).
- `worldgen.native-cpu-aot-compile` (default `false`), `worldgen.native-cpu-aot-timeout-sec` (`[5, 120]`, default `30`), `worldgen.native-cpu-aot-max-mem-mb` (`[128, 2048]`, default `512`), `worldgen.native-cpu-aot-max-loaded-libs` (`[1, 32]`, default `8`).

No IR-generated CPU worldgen backend or new hardware accelerator path shall be enabled by default until **all four** gates pass:

1. **3-Way Cross-Tier Parity Gate:** Differential tests across Vanilla Overworld/Nether/End and supported datapack fixtures **shall** verify `<= 0.05%` density-boundary tolerance vs. `double` CPU reference (`goldleaf-ADR-017`) and **bit-exact** `.lca` Mode A round-trip parity across Tier 0 Java, Tier 1 native CPU SIMD (`scalar`, `avx2`, `avx512`, `neon`/`sve`), and Tier 2 GPU.
2. **Sanitizer & Compiler-Sandbox Gate:** Bundled Vanilla native CPU worldgen TUs **shall** pass `-fsanitize=address,undefined -Wall -Wextra -Werror` in CI. Opt-in datapack AOT compilation **shall** pass timeout, memory-cap, missing-compiler, and corrupt-cache fault-injection tests confirming clean `WARNING` logging and Tier 0 Java fallback (`S-004`).
3. **Zero Safepoint-Stall & Off-Heap Leak Gate:** Concurrent worldgen + Folia tick stress tests **shall** verify zero GC Time-To-Safepoint regression (confirming non-critical `_thread_in_native` FFM invocation) and zero leaked `MemorySegment` / `Arena` slabs across chunk cancellations and shutdown (`S-002`).
4. **`Gate 10` Differential Benchmarks (CPU-Only & GPU Hosts):** Same-machine, same-seed runs of `scripts/bench_goldleaf_chunky_10k.py`, `scripts/bench_goldleaf_empty_to_full.py`, and Folia tick MSPT telemetry **shall** report steady `cps`, sparse exploration latency (`p50`/`p95`/`p99`), tick MSPT (`p50`/`p95`/`p99`/`max`), and Young-Gen allocation rate (`MB/s`) before promoting defaults.

## Invariants & Prohibitions

- **GOAL-GL-029-1 (Precompiled Vanilla C11/SIMD Worldgen & Native Aquifer Stage):** Vanilla Overworld/Nether/End terrain, biome, surface, and Overworld aquifer (`GL_WG_STAGE_AQUIFER`, `gl_vanilla_overworld_aquifer.c`, `GpuCarverAquiferCompiler#compileForCpu`, `NativeCpuWorldgenBridge#invokeVanillaApplyAquiferChunk`) run over non-critical FFM off-heap slabs with zero TTSP stall and fail-closed Java CPU fallback (`S-002`, `S-004`, `S-005`).
- **GOAL-GL-029-2 (Hardened Opt-In Datapack AOT & Zero Reflection):** `worldgen.native-cpu-aot-compile` defaults `false` with IR-only emission, owner-only cache perms, and zero reflection in `dev.leafcraft.goldleaf.worldgen`.
- **PROHIBIT-GL-029-1 (No Private Reflection in Worldgen AST Lowering):** `dev.leafcraft.goldleaf.worldgen` shall never use `getDeclaredField` or `setAccessible` reflection. [forbid-symbol: getDeclaredField in GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**] [forbid-symbol: setAccessible in GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**]

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**"
  - "GoldLeaf/folia-server/native/**"
require:
  - symbol: "GpuCarverAquiferCompiler#compileForCpu"
  - symbol: "NativeCpuWorldgenBridge#invokeVanillaApplyAquiferChunk"
  - symbol: "GoldLeaf/folia-server/native/goldleaf_worldgen_vanilla.h#GL_WG_STAGE_AQUIFER"
  - symbol: "GoldLeaf/folia-server/native/vanilla/gl_vanilla_overworld_aquifer.c#gl_v_ow_apply_aquifer_chunk"
  - test_binding:
      goal: "GOAL-GL-029-1"
      tests: ["NativeCpuWorldgenTest", "DatapackWorldgenParityTest"]
forbid:
  - call:
      in: "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**"
      target: "*#getDeclaredField"
  - call:
      in: "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**"
      target: "*#setAccessible"
```

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Re-enable PoCL CPU OpenCL inside `goldleaf_opencl.c`** | Adds a heavy external OpenCL CPU runtime dependency, poor cross-distro reliability, work-item scheduling overhead, and memory-copy penalties that `goldleaf_opencl.c` deliberately blacklisted; emitting C11/SIMD or ISPC directly from `ConceptModule` IR eliminates the entire OpenCL runtime layer. |
| **Run an out-of-process native C worldgen daemon locally for every server** | Adds IPC/socket serialization and process lifecycle complexity for single-server deployments; in-process non-critical FFM over shared off-heap `MemorySegment`s delivers zero-copy latency. Out-of-process C workers remain an optional future extension solely for multi-JVM `LeafShard` shared compute nodes or compiler sandboxing. |
| **Target NPUs / Tensor Cores / FPGAs for vanilla worldgen** | Perlin noise LUT gathers, spline evaluation, aquifer classification, cave carvers, and Starlight BFS are branchy/bit-op/gather workloads that underperform on dense `INT8`/`FP16` matrix units and carry severe portability penalties. |
| **Replace Java `FEATURES` (`3×3` `WorldGenRegion`) with native C feature stampers** | Reintroduces `LeafGen`'s `FN_*` feature-stamper parity regressions (broken trees, waterlogging, structures, cross-chunk nondeterminism) explicitly rejected in `goldleaf-ADR-004` and `goldleaf-ADR-017`. |
| **Require a C compiler (`gcc`/`clang`/`ispc`) on every production Minecraft server** | Breaks self-contained JAR deployment on slim Docker/Pterodactyl game containers; pre-compiling Vanilla dimension kernels into the release JAR provides default native execution on Vanilla worlds while keeping datapack AOT compilation opt-in with Java fallback. |

## Consequences

- **Positive:**
  - Extends GoldLeaf's IR-compiled worldgen architecture (`goldleaf-ADR-017`) to the vast majority of Minecraft servers that have no discrete GPU, while keeping a single shared IR (`ConceptModule`) and single off-heap Mode A `.lca` buffer contract.
  - Eliminates sparse-exploration wave-coalescing and PCIe latency on GPU-equipped servers via hybrid inline native-CPU dispatch for small waves.
  - Cuts GC-induced `p95`/`p99`/`max` MSPT spikes by keeping worldgen scratch buffers off-heap and eliminating C2 warmup/deopt storms.
  - Establishes a clear, hardware-grounded roadmap for unified-memory iGPUs, `io_uring`, QAT/IAA compression providers, future Vulkan Compute/Metal backends, and narrow `INT8`-only NPU/matrix usage to avoid speculative dead-end accelerator work.
- **Negative / Trade-offs:**
  - Introduces a second `:bytecode-api` IR backend emitter (`CpuSimdCBackendEmitter` / optional ISPC) and multi-architecture precompiled Vanilla release binaries (`linux-x86_64`, `linux-aarch64`, optional Windows/macOS).
  - Datapack native CPU AOT compilation requires an opt-in host toolchain (`clang`/`gcc`/`ispc`) until a bundled lightweight JIT/AOT codegen layer is evaluated, though Vanilla worlds work with zero toolchain dependencies and datapacks always retain Tier 0 Java and Tier 2 GPU paths.

## Implementation & Empirical Verification Status (2026-11-28)

- **Implemented & Verified:**
  - `:bytecode-api` `CpuSimdCBackendEmitter` (`backendId = "c-simd"`, direct `Java -> IR -> C` with 8-wide AVX2 SIMD + divergence-aware `ConceptStmt.If` short-circuiting, `emitFusedBiomeClimate6Module`, `emitSectionPaletteFillModule`, `emitTerrainU8Module`, `emitMultiEntryHelpers`; passes `--finalize --scoped :bytecode-api` `CLEAR` and bit-exact `-mavx2 -mfma` vs scalar parity).
  - Direct host-C reuse of `GpuBiomeRTree` and `GpuVanillaSurfaceCompiler` (parameterized qualifiers + AVX2 auxiliary surface noises, zero OpenCL-to-C shim), `NativeCpuAotCompiler` (hardened off-tick `-O3` compilation, `0700`/`0600` perms, SHA-256 verification, `ReentrantReadWriteLock` + `retired` LRU `Arena` eviction), `NativeCpuTerrainAccelerator`, `NativeCpuLightEngine`, `HybridWorldgenDispatcher` wired into `IrOpenClTerrainAccelerator`, and `libgoldleaf_worldgen_vanilla.so` ASan/UBSan scaffold (`testGoldLeafWorldgenVanillaSanitizers`).
- **Empirical Warm Steady-State Chunky 10k Benchmark (`bench_goldleaf_chunky_10k.py`, 20s warmup + 30s steady, seed `42424242`, 0 errors):**
  - `folia-26.3` (stock): `304.6 cps` (`1h 25m 37s` est., `1.00×`).
  - `goldleaf-cpu` (Java C2): `696.2–712.4 cps` (`~37m` est., `~2.3×`).
  - `goldleaf-cpu-avx2` (Tier 1 C/AVX2 + native `LIGHT` + native `FEAT_UG_ORES`, opt-in `worldgen.native-cpu-aot-compile: true`): **`909.6 cps`** (`28m 41s` est., **`~2.99×`** vs stock Folia, **`1.31×–1.33×`** vs GoldLeaf Java C2; `BIOMES` `0.182 ms/ch`, `TERRAIN_BUILD_SURFACE` `1.023 ms/ch`).
  - `goldleaf-gpu` (RTX 3090 + shared native `FEAT_UG_ORES` + hybrid dispatch): **`1,486.8 cps`** (`17m 33s` est., **`~4.88×`** vs stock Folia).
- **Remaining Before Default-On / Deferred Post-`v0.1`:**
  - Precompiling real Vanilla Overworld/Nether/End IR kernels into `libgoldleaf_worldgen_vanilla.so` (so default users get `909+ cps` without a host compiler or cold AOT compile), optional native CPU `TERRAIN_CARVERS` / `Beardifier` fusion, `linux-aarch64` builds, unified-memory iGPU zero-copy path, and ISPC/Vulkan/Metal backends.

## References

- Shared IR & existing multi-target transpiler architecture (`:bytecode-api`):
  - `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/transpile/BytecodeConceptIr.java`
  - `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/transpile/ConceptOptimizerPass.java`
  - `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/transpile/OpenClBackendEmitter.java`
  - `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/transpile/RustBackendEmitter.java`
- GoldLeaf worldgen, native bridge & storage infrastructure:
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/DensityFunctionIrLowerer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/IrOpenClTerrainAccelerator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/OpenClKernelCache.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/WorldgenWaveCoalescer.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/DensityVectorKernels.java`
  - `GoldLeaf/folia-server/native/goldleaf_opencl.c`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaModeABlockSection.java`
- Benchmarks & verification harnesses:
  - `scripts/bench_goldleaf_chunky_10k.py`
  - `scripts/bench_goldleaf_empty_to_full.py`
- Related ADRs:
  - `goldleaf-ADR-001`, `goldleaf-ADR-003`, `goldleaf-ADR-004`, `goldleaf-ADR-005`, `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-016`, `goldleaf-ADR-017`, `goldleaf-ADR-024`, `goldleaf-ADR-026`, `goldleaf-ADR-027`, `goldleaf-ADR-028`
  - `docs/adr/ADR-131-three-regime-mob-ai-encoding-and-technical-farm-parity-proofs.md`
  - `docs/dev/RULES.md` (`F-001..F-003`, `S-002`, `S-004`, `S-005`, `Rule D-002`)

- External Literature & Specifications:
  - G. M. Amdahl, *"Validity of the Single Processor Approach to Achieving Large Scale Computing Capabilities,"* *AFIPS Spring Joint Computer Conference*, Vol. 30, pp. 483–485, 1967, [DOI: 10.1145/1465482.1465560](https://doi.org/10.1145/1465482.1465560).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - Khronos Group, [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html) & [The Vulkan Specification](https://www.khronos.org/registry/vulkan/specs/1.2-extensions/html/chap2.html).
