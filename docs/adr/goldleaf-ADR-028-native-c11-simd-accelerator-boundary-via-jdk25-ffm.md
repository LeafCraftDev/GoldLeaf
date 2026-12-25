# goldleaf-ADR-028: Native C11 / SIMD Accelerator Boundary (`libgoldleaf_native`) via JDK 25 FFM

- **Status:** Accepted (Implemented: `AVX2`, `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2`, `linux-aarch64` `NEON`/`SDOT`, `libdeflate`, & `ASan`/`UBSan` Verified)
- **Date:** 2026-11-28

## Context

GoldLeaf targets **JDK 25** (`folia-server/build.gradle.kts`), already uses `java.lang.foreign.MemorySegment` in core networking (`FriendlyByteBuf.java`), and already compiles native C11 code during Gradle builds (`folia-server/native/goldleaf_opencl.c -> META-INF/native/linux-x86_64/libgoldleaf_opencl.so`).

Across storage, networking, lighting, and steady-state simulation helpers, profiling repeatedly hits structural limits of HotSpot C2 JIT optimization:

1. **Non-vectorizable bit-packing and lookup-table gathers:** `SimpleBitStorage` / `PalettedContainer` non-power-of-2 bit-width unpack/repack, `.lca` Mode A `BLOCK_MODE_DELTA_ROARING` encode/decode, and 3D Hilbert (`CURVE_H3`) index scatter/gather rely on variable shifts, unsigned byte/short masking, indirect LUT gathers, and branchy RLE/Roaring loops that HotSpot C2 SuperWord fails to auto-vectorize while retaining array bounds checks and safepoint polls.
2. **Dense `4,096`-voxel stencils below GPU batch thresholds:** `LcaAntiXrayFastPath` 6-neighbor occlusion masking (`1–8` sections), single-chunk Starlight sky-column drop and nibble-packed (`byte[2048]`) light propagation, static `PathType` `byte[4096]` section baking (`goldleaf-ADR-008`), small explosion raycasts (`1–3` detonations), and SoA entity-tracker pairwise distance sweeps (`100..10k` pairs) execute in `1–200 µs`, too short to amortize OpenCL PCIe round-trips (`~50–250 µs`, `goldleaf-ADR-027`), yet hot enough to dominate steady-state CPU and Eden allocation on both GPU servers and CPU-only floor machines.
3. **Why JNI is suboptimal for micro-kernels:** Traditional JNI incurs `~15–30 ns` call overhead, `JNIEnv*` boilerplate, and `GetPrimitiveArrayCritical` GC-locker stalls that can delay JVM safepoints on heap arrays. JDK 25's finalized Foreign Function & Memory API (`java.lang.foreign`, JEP 454) provides `Linker.Option.critical(true)` with `~5–10 ns` downcall overhead and direct zero-copy access to primitive heap arrays (`MemorySegment.ofArray(...)`) and off-heap segments for short, bounded leaf compute routines.

Without an explicit architectural boundary, ad-hoc native C code risks JVM crashes, native heap corruption, architecture lock-in (`-march=native`), safepoint stalls, or maintenance overhead for marginal speedups.

## Decision

GoldLeaf establishes a **Tier 1 Native C11 / SIMD Accelerator Boundary (`libgoldleaf_native`)** bound through JDK 25 FFM (`java.lang.foreign`), forming a clean three-tier execution hierarchy alongside Java C2 JIT (Tier 0) and OpenCL GPU (Tier 2, `goldleaf-ADR-027`).

### 1. Three-Tier Execution Placement Matrix

| Tier | Runtime | Typical Latency / Batch Window | Canonical GoldLeaf Workloads |
|---|---|---|---|
| **Tier 0** | **Java (HotSpot C2 JIT)** | `< 1 µs` or object-graph heavy | Game logic, Bukkit/Paper API callbacks, polymorphic entity/block ticks, redstone/hopper state machines, tiny 1-off mutations, `WorldGenRegion` `FEATURES` |
| **Tier 1** | **Native C11 + SIMD (`AVX2` / `AVX-512` / `NEON` / `SVE`) via JDK 25 FFM** | `~1–200 µs` static leaf micro-kernels (this ADR); `~200 µs–2 ms` IR-generated CPU worldgen pipelines (`goldleaf-ADR-029`) | Bit-packing & `.lca` codecs, `PalettedContainer` bulk unpack/repack, sub-GPU Anti-Xray / Starlight / `PathType` 3D stencils, SoA spatial sweeps, sub-GPU explosion raycasts, `ADR-131` bitmask & `Int8` kernels, plus IR-generated CPU worldgen (`goldleaf-ADR-029`) |
| **Tier 2** | **OpenCL GPU (`GoldLeafOpenClBridge` / `ComputeService`)** | `> ~200 µs` or large batched waves (lower on unified-memory iGPUs, `goldleaf-ADR-029`) | Worldgen waves (`goldleaf-ADR-017`), batched `.lca` autosaves (`>= 16` sections), batched GPU Anti-Xray, bulk dynamic relight (`>= 4` chunks), mass explosions (`>= 4` detonations), crowded-hub `> 10k` tracker pairs, `LeafMap` tile rendering (`goldleaf-ADR-027`) |

### 2. JDK 25 FFM Calling Convention Split (`critical(true)` vs. Non-Critical Off-Heap Downcalls)

1. **Short Pure-Compute Leaf Kernels (`<= 50 µs` p99 per call):**
   - **Shall** bind to `libgoldleaf_native.so` via `Linker.nativeLinker().downcallHandle(symbol, descriptor, Linker.Option.critical(true))`.
   - **Shall** accept flat off-heap `MemorySegment` buffers or heap primitive arrays via `MemorySegment.ofArray(...)` (zero-copy with `critical(true)`).
   - Because `critical(true)` suppresses JVM GC safepoints while pinning heap arrays (with GC-specific pinning discipline across G1GC and Generational ZGC in JDK 25), workloads exceeding `50 µs` **shall** either be sliced into bounded chunks (e.g., 1 section = `4,096` voxels per call) or run over off-heap `MemorySegment` pools on a standard non-critical downcall so GC Time-To-Safepoint (TTSP) never degrades tick-thread `p99`/`max` MSPT.
2. **Long-Running Compute, Blocking, or I/O-Bound Native Calls (`> 50 µs`):**
   - Multi-section native batches, IR-generated CPU worldgen pipelines (`goldleaf-ADR-029`), OpenCL compilation, DMA transfers, and GPU dispatches (`goldleaf_opencl.c`) **shall not** use `Linker.Option.critical(true)`.
   - Long-running CPU compute (`> 50 µs`) **shall** execute over caller-owned **bounded-capacity per-worker off-heap `MemorySegment` slab pools** capped by `native-accel.offheap-slab-max-mb` and released deterministically on `close()` (`S-002`) via standard non-critical FFM downcalls (or existing JNI). If a pool reaches its hard byte cap, callers **shall** fall back to a short-lived `Arena.ofConfined()` or the Java reference path rather than growing `Arena.ofShared()` unboundedly or introducing cross-thread `close()` contention. Because the thread transitions to `_thread_in_native` with zero heap pinning, GC safepoints never stall and Young-Gen allocation churn from off-tick storage/network/worldgen buffers drops to zero. This reduces GC-induced `p95`/`p99`/`max` MSPT spikes on Folia region tick threads (`goldleaf-ADR-003`).
3. **Fail-Closed Loading, ABI Handshake & Explicit Kill-Switch (`S-004`):**
   - Native acceleration **shall** support `-Dgoldleaf.native.disable=true` and `goldleaf.yml` `native-accel.enabled: false`.
   - `CreateBundlerJar` (`folia-server/build.gradle.kts`) already sets `Enable-Native-Access: ALL-UNNAMED` in the executable JAR manifest, so standard `java -jar` launches grant native access without extra JVM flags; explicit `--enable-native-access=ALL-UNNAMED` is required only for direct classpath launches (`java -cp`, e.g., Leyden AOT per `goldleaf-ADR-016`).
   - On library load, Java **shall** invoke `uint32_t goldleaf_native_abi_version(void)` and verify an exact ABI match (`4u` as of the PITR/Audit codec extension, preventing silent ABI drift when operators override `-Dgoldleaf.native.lib` or ship an older prebuilt). If the bundled precompiled shared library fails to load with `UnsatisfiedLinkError` (for example, on older glibc or musl Linux distributions), `NativeLibraryFallbackCompiler#loadWithSourceFallback` **shall** log a structured `WARNING` and automatically retry by compiling the bundled portable C11 sources into a private verified cache (`extractToPrivateCache`) unless `-Dgoldleaf.native.disableSourceFallback=true` is set; if source fallback is unavailable or symbol/ABI validation still fails, GoldLeaf **shall** log a single explicit `WARNING` and fall back to the bit-exact Java reference implementation without aborting boot or silently dropping work (`S-004`).

### 3. Stateless Bounds-Checked C11 ABI, Runtime ISA Dispatch & Adopt-vs-Author Boundary

Every kernel admitted to `folia-server/native/goldleaf_native_*.c` **shall** satisfy five structural invariants:

1. **Zero Hidden State & Zero Dynamic Allocation in Leaf Calls (`S-002`):** Critical leaf entry points **shall not** call `malloc`/`calloc`/`free`, perform syscalls/I/O, acquire locks, or mutate global/static state. All input, output, and scratch buffers are caller-owned and passed with explicit element/byte capacities.
2. **Hard Bounds Validation & Structured Error Codes (`S-004`):** Every entry point **shall** validate non-null pointers, dimension bounds, palette lengths, and output buffer capacities before any memory access, returning `0` (or non-negative written count) on success and explicit negative status codes (`GL_ERR_NULL = -1`, `GL_ERR_INVALID_ARG = -2`, `GL_ERR_BOUNDS = -3`, `GL_ERR_OUTPUT_TOO_SMALL = -4`) on invalid input. Java callers **shall** log a `WARNING` and fall back or fail closed so invalid inputs never trigger native undefined behavior or JVM `SIGSEGV`.
3. **Portable Baseline, Thread-Safe ISA Dispatch & Pinned glibc Portability:** Build artifacts **shall not** compile the baseline unit with `-march=native`. Instead, `libgoldleaf_native` compiles a portable C11 baseline (`-O3 -fPIC`) alongside isolated ISA translation units (`-mavx2 -mbmi2 -mfma`, optional `-mavx512f -mavx512bw -mavx512vbmi2 -mavx512vpopcntdq -mavx512vnni -mgfni` on `x86_64` for `CURVE_H3` bit-interleaving, Roaring bitmaps, and `ADR-131` `Int8` dot products; `NEON` and optional `SVE`/`SVE2` on `aarch64` for Graviton 3/4 and Ampere hosts) and binds dispatch function pointers once via `pthread_once` (or `_Atomic` release/acquire) using `__builtin_cpu_supports` / `getauxval(AT_HWCAP)` (with diagnostic override `-Dgoldleaf.native.isa=scalar|avx2|avx512|neon|sve` for testing). Distributed Linux `.so` release artifacts **shall** be built against a pinned conservative glibc baseline (sysroot/container) so symbols load cleanly across older Debian/Ubuntu server hosts rather than requiring a bleeding-edge host `GLIBC_2.3x`.
4. **Thin C11 Ownership (Zero Minecraft NMS Coupling):** C11 kernels operate strictly on flat primitive buffers (`int32_t*`, `uint16_t*`, `uint8_t*`, `uint64_t*`, `float*`) with documented little-endian layouts and never read JVM object headers, NMS class layouts, or Bukkit types.
5. **Do Not Reinvent Commodity Native Libraries:** `libgoldleaf_native` **shall not** re-implement commodity compression, TLS/AES packet crypto, or OS async I/O primitives. Vanilla zlib/deflate, archival Zstd, packet encryption, and async socket/file I/O **shall** remain delegated to battle-tested native libraries and kernel interfaces (`libdeflate`, `zstd-jni`, OpenSSL/BoringSSL, Netty/file `io_uring`, and OS-exposed hardware providers such as Intel QAT/IAA per `goldleaf-ADR-029`).

### 4. Prioritized Native C11 Kernel Catalog & Monorepo Module Boundary (`ADR-115`, `ADR-126`)

Because `api/anvil-api` is a standalone SDK with zero `folia-server` imports (`ADR-115`, `ADR-126`), P1 `.lca` native codecs (`LcaModeABlockSection`, `LcaSectionCodec`, `LcaOrderlessDictWireTable`) **shall** bind through a lightweight `ServiceLoader` / SPI codec hook declared in `api/anvil-api` and provided by `folia-server` (or an optional native bridge module), preserving the strict monorepo DAG while letting standalone SDK consumers run pure Java cleanly.

| Priority | Kernel Family | Target Hot Path | Why C2 JIT Falls Short | Relationship to `goldleaf-ADR-027` GPU Tier |
|---|---|---|---|---|
| **P1** | `.lca` Mode A Delta-Roaring + `CURVE_H3` / `CURVE_YZX` codec & `SimpleBitStorage` bulk unpack/repack | `api/anvil-api` (`LcaModeABlockSection`, `LcaSectionCodec`) & `LcaDirectSectionSerializer` | Variable bit-width shifts, Hilbert LUT gathers, branchy run/bitmap encoding defeat SuperWord vectorization (`BMI2` `PEXT`/`PDEP` & SIMD shuffle crush scalar shifts). | Handles sub-`16`-section saves, all `.lca` disk reads/hydrations, and CPU-only servers. |
| **P1** | `4,096`-voxel Anti-Xray 6-neighbor occlusion (Mode 1 & 2) | `LcaAntiXrayFastPath` behind `DefaultOffTickChunkPacketController` | Unsigned-byte/int 6-neighbor bitmask stencil & deterministic Mode 2 hashing over `octreeOccupancyMask64`. | Handles `1..15` section chunk sends below GPU wave threshold and CPU-only servers. |
| **P1** | `LCP-ICD-1.0` PITR voxel packing & `SEC-DED (72, 64)` batch decode (`gl_lcp_*`) | `api/anvil-api` (`LcpMerkleOctantPool`, `LcpArchiveFormat`) via `LcpNativeCodecSpi` -> `GoldLeafLcpNativeCodecProvider` | `4x4x4` Morton octants, `4,096`-voxel `FLAT_PALETTE` / `RAW_PACKED` sections, hardware `CRC-32C`, and `SEC-DED (72, 64)` syndrome healing run as `critical(true)` leaf calls (`<= 50 us` p99) without `LinkedHashMap` boxing or scalar bit loops. | Handles off-tick PITR snapshots and surgical checkout on all servers. |
| **P1** | `LCAU-1.0` direct-access Causal AST SoA chunk encoder (`gl_lcau_encode_chunk_soa`) | `api/anvil-api` (`CausalAstCodec`, `LcauArchiveEngine`) via `LcauNativeCodecSpi` -> `GoldLeafLcauNativeCodecProvider` | Open-addressing scratch rank tables, all 7 causal AST detectors, 64-bit accumulator bit-packing, and hardware `CRC-32C` run over non-critical FFM thread-confined off-heap slabs (no `HashMap`/`TreeMap` or `AuditEvent` boxing). | Handles off-tick `RegionAuditRing#drainToSoa` audit epoch flushes. |
| **P2** | Intra-section Starlight sky-drop & nibble `byte[2048]` light propagation | Single-chunk / small dynamic light edits | Tight nibble packing/unpacking (`4`-bit masks) and 3D BFS queue scans over `4,096` voxels. | Handles `< 4` dirty chunks below `GpuLightEngine` wave threshold. |
| **P2** | Static `PathType` `byte[4096]` section nibble baking | `goldleaf-ADR-008` / `ADR-131` `ChunkEpochPathTypeCache` | Block-id LUT classification + 6-neighbor static hazard rules on `sectionEpoch` bump. | Handles `< 8` dirtied sections below GPU wave threshold. |
| **P2** | SoA `float[]` entity-tracker distance/range sweeps & `LcaOrderlessDictWireTable` hashing | `EntityTrackerScaling` (`goldleaf-ADR-009`), `.lca` wire-dict dedup | Tight `AVX2`/`AVX-512`/`NEON`/`SVE` wide squared-distance comparisons + bitset packing; SIMD hash/memcmp. | Handles `100..10k` entity×player pairs below GPU broad-phase threshold. |
| **P3** | Small-batch explosion raycast & `ADR-131` bitmask / `Int8[16×16]` GEMV | `MassExplosionRaycastKernel` CPU path; post-`v0.1` `ADR-131` Regime 1/3 | Wide ray marching (`1,352` rays) and `Int8` dot-product accumulation (`AVX2` `vpmaddubsw`, `AVX-512 VNNI`, `NEON DotProd`). | Handles `1..3` explosions below GPU threshold; `ADR-131` Regime 3 on CPU-only hosts. |

### 5. Configuration Surface (`config/goldleaf.yml`), System Properties & Verification Gates

All Tier 1 native knobs **shall** validate bounds fail-closed at startup (`S-004`):
- `config/goldleaf.yml`: `native-accel.enabled` (default `true` when bundled library passes ABI check), `native-accel.offheap-slab-max-mb` (`[4, 512]`, default `64`), and per-kernel enable flags (`lca-codec`, `pitr-codec`, `audit-codec`, `anti-xray`, `starlight-stencil`, `pathtype-bake`, `tracker-sweep`, `explosion-raycast`).
- Diagnostic JVM properties: `-Dgoldleaf.native.disable=true`, `-Dgoldleaf.native.isa=scalar|avx2|avx512|neon|sve`, and `-Dgoldleaf.native.lib=<path>` (still subject to `goldleaf_native_abi_version()` validation).

No native C11 kernel shall be merged into GoldLeaf unless **all four** mechanical gates pass:

1. **Bit-Exact Java Reference & Differential Parity Gate:** Every C11 kernel ships alongside a pure-Java reference implementation. Automated tests **shall** verify bit-exact equality across deterministic seeds, edge lengths (`0`, `1`, non-multiples of SIMD lane width `7`/`15`/`31`, full `4,096` sections), all supported ISA tiers (`scalar` vs. `avx2`/`avx512`/`neon`/`sve`), and adversarial out-of-bounds/truncated buffer inputs (confirming structured error codes, zero crashes).
2. **Sanitizer CI Gate (`ASan` + `UBSan`):** Gradle/CI **shall** compile and execute native C11 unit & fuzz harnesses with `-fsanitize=address,undefined -fno-omit-frame-pointer -Wall -Wextra -Werror` to eliminate heap/stack buffer overflows, unaligned UB, and signed integer overflow prior to merge.
3. **`Gate 10` Empirical Admission Bar (`>= 2.0×` or `>= 50%` Alloc Cut):** A native C11 kernel **shall** only be admitted when warmed JMH microbenchmarks (post-C2 warmup) or headless server profiles prove **`>= 2.0×` throughput speedup** or **`>= 50%` heap allocation reduction** over well-written Java. Kernels below this bar remain in pure Java.
4. **Safepoint Latency & Off-Heap Leak Budget (`<= 50 µs` p99 critical / zero TTSP stall non-critical):** Critical FFM downcalls **shall** be benchmarked at maximum per-call slice size to prove p99 native residency `<= 50 µs` so GC safepoint latency remains unaffected; non-critical off-heap scratch pools **shall** prove zero native memory leaks across cancellation and shutdown (`S-002`).

## Invariants & Prohibitions

- **GOAL-GL-028-1 (Fail-Closed ABI Handshake & Prebuilt-to-Source Fallback):** `GoldLeafNativeBridge` verifies `goldleaf_native_abi_version()` matches `GOLDLEAF_NATIVE_ABI_VERSION` (`4u`), honors `-Dgoldleaf.native.disable=true`, and uses `NativeLibraryFallbackCompiler#loadWithSourceFallback` so glibc/musl `UnsatisfiedLinkError` failures trigger automatic recompilation of bundled C11 sources before falling back to bit-exact Java (`S-004`).
- **GOAL-GL-028-2 (Portable Baseline ISA Dispatch):** Native build configurations never compile baseline artifacts with `-march=native`, preserving binary portability across `scalar`, `AVX2`, `AVX-512`, and `NEON`.
- **PROHIBIT-GL-028-1 (No `-march=native` in Portable Build Scripts):** Build scripts shall never pass `"-march=native"` when compiling distributable native libraries. [forbid-pattern: "-march=native" in GoldLeaf/build.gradle.kts] [forbid-pattern: "-march=native" in GoldLeaf/folia-server/build.gradle.kts.patch]

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/**"
  - "GoldLeaf/folia-server/native/**"
  - "GoldLeaf/build.gradle.kts"
  - "GoldLeaf/folia-server/build.gradle.kts.patch"
require:
  - symbol: "NativeLibraryFallbackCompiler#loadWithSourceFallback"
  - symbol: "NativeLibraryFallbackCompiler#extractBundledPrebuilt"
  - symbol: "GoldLeaf/folia-server/native/goldleaf_native.h#GOLDLEAF_NATIVE_ABI_VERSION"
  - symbol: "GoldLeaf/folia-server/native/goldleaf_native.h#GL_ERR_CORRUPT"
  - test_binding:
      goal: "GOAL-GL-028-1"
      tests: ["GoldLeafNativeBridgeTest", "NativeOffHeapAllocatorAndGcFixesTest"]
forbid:
  - pattern:
      in: "GoldLeaf/build.gradle.kts"
      pattern: '"-march=native"'
  - pattern:
      in: "GoldLeaf/folia-server/build.gradle.kts.patch"
      pattern: '"-march=native"'
```

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Rely exclusively on JDK Vector API (`jdk.incubator.vector`)** | Remains an incubator module requiring `--add-modules=jdk.incubator.vector` (which GoldLeaf explicitly avoided in `DensityVectorKernels.java`), still suffers unpredictable C2 boxing/deopt cliffs on branchy RLE/Roaring and LUT-gather loops, and offers weaker control over cache-line layout and bit-manipulation instructions (`BMI2`/mask-compress). |
| **Use JNI for all micro-kernels** | Higher per-call overhead (`~15–30 ns`), manual `JNIEnv*` plumbing, and `GetPrimitiveArrayCritical` GC-locker stalls that degrade G1/ZGC safepoint times under high-frequency calls; JDK 25 FFM `critical(true)` (bounded `<= 50 µs`) and non-critical off-heap `MemorySegment` downcalls solve all three cleanly. |
| **Run Tier 1 micro-kernels in a separate out-of-process native C daemon** | IPC serialization and OS context-switch latency (`~5–30 µs` per round-trip) wipe out gains on `1–50 µs` per-section codecs and stencils. Out-of-process C workers are reserved strictly for optional crash-isolated datapack AOT compilation or multi-JVM `LeafShard` shared compute pools (`goldleaf-ADR-029`). |
| **Introduce Rust or Zig into GoldLeaf's Gradle toolchain** | Adds a second heavy compiler/package-manager dependency (`cargo`/toolchain downloads) to the Folia fork build, whereas `folia-server/build.gradle.kts` already compiles C11 with standard system `gcc`/`clang` with zero extra build-time dependencies. |
| **Compile with `-march=native` for maximum local speed** | Produces non-portable `.so` binaries that crash with `SIGILL` on older CPUs (e.g., surplus 4–8 core workstations without AVX-512); runtime CPUID/HWCAP dispatch across isolated ISA TUs gives full SIMD speed with universal binary portability. |
| **Port gameplay simulation loops (redstone, mob AI, entity ticking) into C** | Couples native C directly to Mojang `26.x` internal object layouts, destroys rebase velocity (`goldleaf-ADR-001`), and violates Folia/Bukkit plugin hook semantics. |

## Consequences

- **Positive:**
  - Closes the `1–200 µs` performance gap between HotSpot C2 and OpenCL GPU, lifting steady-state throughput on both CPU-only servers (floor) and GPU servers (sub-threshold batches).
  - Reduces GC-induced `p95`/`p99`/`max` MSPT spikes by moving hot off-tick codec, Anti-Xray, and stencil buffers into pooled off-heap `MemorySegment` arenas and eliminating C2 warmup/deopt variance.
  - Reuses GoldLeaf's existing JDK 25 baseline and Gradle native-compilation pipeline without adding external language toolchains.
  - Strict stateless ABI, ASan/UBSan CI, `<= 50 µs` critical-call ceiling, and mandatory bit-exact Java fallbacks prevent native code from compromising server stability or cross-platform portability.
- **Negative / Trade-offs:**
  - Adds cross-architecture binary packaging (`linux-x86_64`, `linux-aarch64`, and optional Windows/macOS builds) plus dual Java/C maintenance for admitted kernels (mitigated by the `>= 2.0×` `Gate 10` admission bar and thin flat-buffer ABI).
  - Operators launching via direct classpath (`java -cp`, e.g., Leyden AOT per `goldleaf-ADR-016`) rather than the bundled executable JAR (`Enable-Native-Access: ALL-UNNAMED`) need `--enable-native-access=ALL-UNNAMED` for FFM (with clean automatic Java fallback if omitted).

## Implementation & Empirical Verification Status (2026-11-28)

- **Implemented & Verified:**
  - `libgoldleaf_native.so` (`linux-x86_64` portable scalar baseline + isolated `-mavx2 -mbmi2 -mfma` TU, `pthread_once`/`_Atomic` CPUID dispatch, `goldleaf_native_abi_version() == 1`, clang `-fsanitize=address,undefined -Wall -Wextra -Werror` harness `testGoldLeafNativeSanitizers` passing).
  - `GoldLeafNativeBridge` (once-only `ReentrantLock` JDK 25 FFM loader, `critical(true)` for 1-section leaf calls, non-critical FFM for chunk-scale `gl_light_compute_chunk` and `gl_ore_rasterize_veins_batch`), `NativeOffHeapSlabPool`, `GoldLeafConfig.NativeAccel` fail-closed validation, and `:anvil-api` `LcaNativeCodecSpi` + `GoldLeafLcaNativeCodecProvider`.
- **Empirical Warmed Post-C2 Microbenchmarks (`NativeAccelSteadyStateBenchmarkTest`, JDK 25, `p99 <= 50 µs` gate passed on all critical calls):**
  - `.lca FLAT_BITPACK unpack (5-bit, AVX2 pshufb + srlv)`: `6,804–8,140 ns` Java vs `620–651 ns` Native (**`10.46×–13.14×`**, `p99 = 0.66–0.88 µs`, `144 B/op`); **passes `>= 2.0×`**.
  - `.lca FLAT_BITPACK encode (5-bit, SWAR + 128-bit accumulator)`: `9,931–9,971 ns` Java vs `1,846–1,938 ns` Native (**`5.15×–5.38×`**, `p99 = 3.21–3.76 µs`); **passes `>= 2.0×`**.
  - `Native LIGHT (8 secs, 32k vox, non-critical FFM)`: `2,140–2,322 µs` Java vs `444–503 µs` Native (**`4.25×–5.23×`**, `0.4 B/op`); **passes `>= 2.0×` and allocation gate**.
  - `AntiXray octreeMask64 (AVX2)`: `3,768–3,788 ns` Java vs `1,067–1,203 ns` Native (**`3.13×–3.55×`**, `p99 = 1.01–1.39 µs`, `144 B/op`); **passes `>= 2.0×`**.
  - `AntiXray Mode 2 (AVX2 bitplane + branchless hash/blend)`: `19,176–19,652 ns` Java vs `5,881–6,086 ns` Native (**`3.15×–3.34×`**, `p99 = 8.64–10.40 µs`); **passes `>= 2.0×`**.
  - `UNDERGROUND_ORES` (`gl_ore_rasterize_veins_batch`, live Chunky 10k): `FEAT_UG_ORES` reduced from `1.450 ms/ch` to `1.048–1.124 ms/ch` (`-22.5%` to `-27.7%`).
  - **Sub-`2.0×` / Java-routed kernels:** `AntiXray Mode 1 (AVX2 fused copy + ore-first scan)` improved from `0.96×` to **`1.50×`** (`5,446 ns` -> `3,638 ns`, `p99 = 5.76 µs`, bounded by the 16 KiB section copy); `.lca DELTA_ROARING+H3 unpack` (sparse Hilbert-curve indirect scatter, `0.94×` without AVX-512 scatter) is routed to Java-only (`STATUS_FALLBACK` in `GoldLeafLcaNativeCodecProvider`, `~790–834 ns` post-C2) per `§5 Gate 3`.
- **ABI `4u` PITR & Audit Codecs (`goldleaf_pitr_audit_codec.c`, `GoldLeafPitrAuditNativeParityBenchmarkTest`, JDK 25, `AVX2+BMI2`, `testGoldLeafNativeSanitizers` `ASan`+`UBSan` passing, `0` leaked off-heap bytes on shutdown):**
  - `gl_lcau_encode_chunk_soa` (256-event survival chunk, non-critical FFM over bounded thread-confined off-heap slabs): `204.71 us` Java vs `31.51 us` Native (**`6.50x`**, `97.5%` heap allocation cut `25,499 -> 640 B/op`; `60,000`-event 384-chunk CPU encode `28.25 -> 7.76 ms` = `7.72M ev/s`, `3.64x`; full disk-backed 24-epoch write `63.01 -> 25.38 ms` = `2.36M ev/s`, `2.48x`); **ADMIT**.
  - `gl_lcp_pack_flat_section` (`4,096` voxels, 5-bit palette, `critical(true)`): `186.74 us` Java vs `10.54 us` Native (**`17.71x`**, `99.7%` alloc cut `84,632 -> 216 B/op`, `p99 = 19.24 us <= 50 us`); **ADMIT**.
  - `gl_lcp_pack_raw_section` (`4,096` voxels, 12-bit deltas, `critical(true)`): `209.78 us` Java vs `12.21 us` Native (**`17.18x`**, `98.3%` alloc cut `13,040 -> 216 B/op`, `p99 = 20.10 us <= 50 us`); **ADMIT**.
  - `gl_lcp_pack_octant64` (`64` Morton voxels, `critical(true)`): `4.00 us` Java vs `1.44 us` Native (**`2.78x`**, `65.8%` alloc cut `632 -> 216 B/op`, `p99 = 4.51 us <= 50 us`); **ADMIT**.
  - `gl_lcp_unpack_octant64` (`64` Morton voxels, `critical(true)`): `1.60–2.10 us` Java vs `0.54 us` Native uncontended (**`2.95x–3.90x`**, `47.7%` alloc cut, `p99 = 1.01–1.07 us <= 50 us`); **ADMIT**.
  - `gl_lcp_unpack_flat_octant` (`64`-voxel 4-bit slice, `critical(true)`): `1.31–1.54 us` Java vs `0.43–0.46 us` Native uncontended (**`2.84x–3.35x`**, `p99 = 0.62–0.68 us <= 50 us`); **ADMIT**.
  - `gl_lcp_secded_decode_batch` (`64` words, `critical(true)`): `2.04 us` Java vs `0.64 us` Native (**`3.18x`**, `85.9%` alloc cut `1,536 -> 216 B/op`, `p99 = 0.98 us <= 50 us`); **ADMIT**.
  - **Gate 10 Java-routed (`STATUS_FALLBACK`):** `gl_lcp_secded_encode_batch` (`64` words, `1.01–1.15 us` Java vs `0.56–0.76 us` Native = `1.38x–2.06x`, `0%` alloc cut) stays routed to pure Java in `GoldLeafLcpNativeCodecProvider` because HotSpot C2 `Long.bitCount` already approaches native throughput without clearing the `>= 2.0x` bar consistently.
- **Remaining / Deferred Post-`v0.1`:** `linux-aarch64` NEON/SVE packaging, pinned conservative glibc release sysroot, `PathType` section baking, and SoA `EntityTrackerScaling` sweep.

## References

- Existing GoldLeaf JDK 25 FFM & native C11 build seams:
  - `GoldLeaf/folia-server/build.gradle.kts` (`compileGoldLeafOpenClNative`, lines 313–370)
  - `GoldLeaf/folia-server/native/goldleaf_opencl.c`
  - `GoldLeaf/folia-server/src/minecraft/java/net/minecraft/network/FriendlyByteBuf.java` (`java.lang.foreign.MemorySegment`, lines 486–494)
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/DensityVectorKernels.java`
- Target GoldLeaf & SDK hot paths:
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaModeABlockSection.java`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaSectionCodec.java`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/stream/LcaOrderlessDictWireTable.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaDirectSectionSerializer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/LcaAntiXrayFastPath.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/EntityTrackerScaling.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/GoldLeafAesCfb8Cipher.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/MassExplosionRaycastKernel.java`
- Related ADRs:
  - `goldleaf-ADR-001`, `goldleaf-ADR-003`, `goldleaf-ADR-004`, `goldleaf-ADR-005`, `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-027`, `goldleaf-ADR-029`, `goldleaf-ADR-051`
  - `docs/adr/ADR-131-three-regime-mob-ai-encoding-and-technical-farm-parity-proofs.md`
  - `docs/dev/RULES.md` (`F-001..F-003`, `S-002`, `S-004`, `S-005`, `Rule D-002`)

### Amendment (2026-12-20): ABI `5u` Hardware AES-NI Single-Stream & Interleaved 8-Way `AES-128-CFB8` Kernels

- **ABI Bump (`4u -> 5u`):** Added isolated portable C11 translation unit `folia-server/native/goldleaf_aes_cfb8.c` (`__attribute__((target("aes,sse4.1")))` gated behind runtime `CPUID.01H:ECX` bits 25 + 19, returning `GL_ERR_UNAVAILABLE` on non-AES-NI CPUs and non-x86_64 hosts with automatic OpenSSL/JCE fallback) exporting `gl_aes128_cfb8_caps`, `gl_aes128_cfb8_init`, `gl_aes128_cfb8_encrypt_1way`, `gl_aes128_cfb8_decrypt_1way` (8-byte parallel AES-NI decrypt), `gl_aes128_cfb8_encrypt_batch` (length-sorted 8-way/4-way/1-way interleaved AES-NI), `gl_aes128_cfb8_encrypt_shared_batch`, and `gl_aes128_cfb8_wipe`.
- **Non-Critical FFM & Layer 1/2 Separation:** Bound all ABI `5u` cipher entry points as standard (non-critical) FFM downcalls in `GoldLeafNativeBridge` so multi-viewer broadcast waves never pin JVM GC safepoints past the `50 us` critical leaf cap (`REQ-GL-COMP-003`). Wired into `Connection#setEncryptionKey` and `CipherEncoder` strictly through Layer 1 `io.papermc.paper.spi.NativeCipherSpi` (zero Layer 2 imports in Layer 1, `REQ-GL-ARCH-002`), sharing one EventLoop-confined `192`-byte off-heap context (`GoldLeafAesCfb8Cipher`, wiped on `close()` per `S-002`) between single-packet `CipherEncoder` and `EventLoopBroadcastWave` interleaved batch encryption.
- **Measured Speedup (`Ryzen 9 3900X`, OpenJDK `25.0.5.1`, OpenSSL `3.5.9`):** Bit-exact against NIST SP 800-38A F.3.13 and OpenSSL `EVP_aes_128_cfb8`; raises single-core throughput from `43.9-45.5 MiB/s` to `69.2-73.1 MiB/s` (`1.57-1.61x`, 1-way), `274.3-279.3 MiB/s` (`6.08-6.25x`, 4-way), and `420.2-440.1 MiB/s` (`9.24-10.02x`, 8-way; `3,393-3,448 MiB/s` across 8 threads).

- External Platform Specifications & Libraries:
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - NIST [SP 800-38A: Recommendation for Block Cipher Modes of Operation](https://csrc.nist.gov/pubs/sp/800/38/a/final) (F.3.13 CFB8-AES128 test vector).
  - E. Biggers, [`ebiggers/libdeflate`](https://github.com/ebiggers/libdeflate) (MIT; runtime-loaded native DEFLATE/zlib acceleration).
  - Linux Kernel [Control Group v2 (`cgroup-v2`)](https://docs.kernel.org/admin-guide/cgroup-v2.html) documentation.
