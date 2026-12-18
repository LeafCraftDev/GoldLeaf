# goldleaf-ADR-045 — Unified Zero-Copy Chunk Residency, Single-Source Off-Heap Dirty Overlays, and Single-Pass Native Wire Pipeline

**Status:** Accepted (Implemented — Milestones 1–4 Code Complete; Gate 4A Live PSS Slope Qualification Pending)
**Date:** 2026-12-13
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25 FFM, C11/`AVX2`/`AVX-512`/`NEON`, OpenCL `1.2`), `api/anvil-api` (`anvil-api-ADR-007`, `anvil-api-ADR-008`), `ADR-113`, `ADR-115`, `goldleaf-ADR-005`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-019`, `goldleaf-ADR-027`, `goldleaf-ADR-028`, `goldleaf-ADR-030`, `goldleaf-ADR-031`, `goldleaf-ADR-032`, `goldleaf-ADR-037`, `goldleaf-ADR-038`, `goldleaf-ADR-039`, `goldleaf-ADR-040`, `goldleaf-ADR-041`, `S-001..S-007`, `F-001..F-003`.

---

## Context

### 1. Current Zero-Copy Coverage vs. Remaining Copy & Rescan Seams

Through `goldleaf-ADR-030`, `goldleaf-ADR-031`, `goldleaf-ADR-040`, and `goldleaf-ADR-041`, GoldLeaf established `GoldLeafActivePinnedArena.ActiveSlab` as the canonical off-heap residence for `.lca` Mode A section payloads across GPU worldgen DMA activation, disk `.lca` reads/gather-writes (`FileChannel.write(ByteBuffer[])`), and direct C11 mob/pathfinding reads (`GlLiveSectionDesc`). Live benchmarks confirm `-51.9%` to `-59.8%` OS `VmRSS` reduction vs. Stock Folia `26.3` on `vd=16..24` worlds (`goldleaf-ADR-041` §1).

However, tracing a chunk end-to-end from **Point A** (resident `ActiveSlab` slice from worldgen DMA or `.lca` disk read) to **Point B** (Netty outbound socket, C11 voxel compute, GPU Anti-Xray wire emission, or `.lca` autosave flush) reveals **six concrete seams** where data is still reallocated, bounced between off-heap and Java heap, or scanned twice:

1. **Snapshot Capture Churn on Region Tick Threads (`DeferredChunkSectionCodec#captureSections`, `0026` / `0044` patches):**
   - `GoldLeafOffHeapBlockSectionBacking#snapshotCopy()` allocates a new `GoldLeafOffHeapBlockSectionBacking` + `SlabSliceView`, registers a JVM `Cleaner`, and clones `DirtyOverlay.slots` (`new int[]`) per non-uniform section.
   - `LcaNativeChunkDescriptor#createBiomeContainer` allocates a fresh Java-heap `PalettedContainer<Holder<Biome>>` per section solely to emit `1–64` bytes of biome wire data.
2. **Pass-1 Full Voxel Rescan & Cache Thrashing (`DeferredChunkSectionCodec#encodeSections`):**
   - `encodeSections` loops over all 24 sections invoking `snap.serializedSize()` before writing any wire bytes.
   - For dirty off-heap sections, `prepareDirtyWire()` unpacks all `4,096` voxels from `ActiveSlab` into `ThreadLocal<WireScratch>.ordinals` (`int[4096]`), applies `DirtyOverlay`, and hashes all `4,096` entries into `distinctIds`. Because `WireScratch` caches only **one** section (`cachedDirtyOwner`), any chunk containing `>= 2` dirty sections evicts its cache entry before Pass 2 — forcing a **full double-unpack and double-hash** per dirty section.
3. **Heap Wire Allocation + Scalar Pass-2 Java Re-Encode (`DeferredChunkSectionCodec`, `DirectLcaVisualStreamer`, `ClientboundLevelChunkPacketData`):**
   - `encodeSections` allocates `new byte[totalSize]` (`~20–60 KiB` per chunk on the Java heap) and re-walks every section in scalar Java (`readFlatOrdinal` or `materializeOrdinals` into `int[4096]` + scalar `FriendlyByteBuf#writeLong`).
   - `DirectLcaVisualStreamer` encodes into a `32 KiB` heap `Unpooled.buffer` (`DirectEncodeScratch`) and copies out into `new byte[out.readableBytes()]`.
4. **4-Copy Compression Ping-Pong on Cached Compressed Slices (`CompressedWireSliceCache#compressZlib` -> `GoldLeafNativeBridge#deflateCompress`):**
   - On `CompressedWireSliceCache` compressed-slice paths (`QuicksilverChunkRefSender` and explicit pre-compressed fan-out; note vanilla player sends currently pass `compressSlice = false` in `DefaultOffTickChunkPacketController`, and Paper/Folia's Netty `CompressionEncoder` already invokes Velocity's native `VelocityCompressor` direct-to-direct when `compressor != null`): `byte[] raw` (heap) -> `MemorySegment.copy` into `DeflateScratch.srcSeg` (**copy #1**, heap -> off-heap) -> `libdeflate` into `DeflateScratch.dstSeg` -> `MemorySegment.copy` into `new byte[bound]` (**copy #2**, off-heap -> heap) -> `Arrays.copyOf(out, rc)` (**copy #3**, heap -> heap) -> `allocator.directBuffer(rc).writeBytes(compressed)` (**copy #4**, heap -> Netty direct `ByteBuf`).
5. **Dual Dirty Overlay & Mirror Resync (`GoldLeafOffHeapBlockSectionBacking` + `NativeVoxelAuxHolder`):**
   - Sparse edits write to a Java heap `DirtyOverlay` (`int[] slots`, packing `(pos12 + 1) << 19 | stateId19` into all 32 bits, leaving no room for 4-bit `GL_VOXEL_*` flags and truncating state IDs at `STATE_ID_MASK = 0x7FFFF`).
   - Whenever C11 compute pins the section, `NativeVoxelAuxHolder#syncDirtyOverlay` allocates and maintains a **second** off-heap `NativeOffHeapAllocator.NativeBlock` (`dirtyMirrorBlock`, `uint32_t[]` entries of `pos12 | (flags4 << 12) | 0x10000`) by re-running `stateById` and `SectionVoxelTileArena#classifyBlockState` across all dirty slots.
6. **Fragmented Cold Backings, GPU Wire Cold Rejection & Autosave Heap Staging:**
   - Four cold backing types coexist across live chunks and caches: `GoldLeafOffHeapBlockSectionBacking` (`ActiveSlab`), heap `GoldLeafFlatBlockSectionBacking` (`byte[] flatBytes` + heap `int[] dirtyTable`), heap `GoldLeafDirectBlockSectionBacking` (`LcaBlockSection` + heap `int[] dirtyTable` + 19-bit `STATE_ID_MASK = 0x7FFFF`, still materialized by `GoldLeafOffHeapBlockSectionBacking#compactDirtyOffThread()` and `GoldLeafSectionLifecycleManager`), and heap `GoldLeafBlockSectionBacking` / `WaveChunkArena` (`byte[][][] sectionFlatBuffers`).
   - `DefaultOffTickChunkPacketController#isChunkGpuWireEligible` and `#tryBuildGpuWireSections` explicitly reject `GoldLeafOffHeapBlockSectionBacking` (`gpuWireRejectColdCount++`) and only accept heap `GoldLeafFlatBlockSectionBacking` (copying it into `new long[256]`) or hot `PalettedContainer` (`long[]`).
   - `LcaSectionPackKernel.SectionInput` demands a heap `byte[4096] localOrdinals4096`, forcing `ActiveSlab` -> heap `byte[4096]` -> off-heap `DIRECT_BUF_POOL` -> GPU -> `ActiveSlab` round-trips during autosave and compaction.

### 2. Hardware & Protocol Constraints Governing Unification

1. **OS Pinned-Memory Budget (`CL_MEM_ALLOC_HOST_PTR`):**
   - Pinning every live chunk in a `20,000+`-chunk world as non-pageable PCIe DMA memory would starve the OS page allocator on `8–16 GiB` workstations.
   - Therefore, unification shall standardize **one canonical off-heap binary layout** (`ActiveSlab` slice + native `OffHeapDirtyOverlay`) while keeping **pinned (`CL_MEM_ALLOC_HOST_PTR`, capped at `maxPinnedBytes`) vs. unpinned (`NativeOffHeapAllocator.NativeBlock`)** strictly as an allocator tier inside `GoldLeafActivePinnedArena`.
2. **OpenCL `1.2` Persistent-Map Coherency Rule (`goldleaf_opencl.c`):**
   - `nativeAllocPinnedSlab` creates `CL_MEM_ALLOC_HOST_PTR` buffers and keeps them **persistently mapped** (`clEnqueueMapBuffer`) for lock-free CPU readers until slab release.
   - Under OpenCL `1.2` (without SVM), passing a currently mapped `cl_mem` handle directly as a kernel argument on discrete PCIe GPUs is undefined behavior. Consequently, discrete GPUs shall copy eligible `ActiveSlab` slices (both pinned and unpinned tiers) from off-heap `MemorySegment` into a contiguous `DMA_POOL` staging buffer and issue **one batched `clEnqueueWriteBuffer` per wave** (eliminating both per-section driver queue submissions and Java `long[256]` heap copies), reserving direct zero-copy `cl_mem` kernel binding exclusively for unified-memory iGPUs (`nativeDeviceIsUnifiedMemory(0)`) or unmapped compute slabs.
3. **MC `26.3` Wire Framing, `STREAM_CODEC`, & Netty Compression Boundary:**
   - Vanilla MC `26.3` serializes `ClientboundLevelChunkPacketData` via `STREAM_CODEC` (`ByteBufCodecs.byteArray(TWO_MEGABYTES)`) and compresses the full `ClientboundLevelChunkWithLightPacket` in Netty's `CompressionEncoder` (which already delegates direct-to-direct to Velocity's native `VelocityCompressor` `libdeflate` when `compressor != null`, falling back to heap `Deflater` only when `compressor == null`), whereas `CompressedWireSliceCache` caches section wire bytes (and optional pre-compressed `zlib` slices for `QuicksilverChunkRefSender` / multi-viewer fan-out).
   - `ClientboundLevelChunkPacketData` is also visible to Paper Anti-Xray (`ChunkPacketInfo`), `0018` `PacketTooLarge` retries (`withoutBlockEntities()`), `DirectLcaVisualStreamer` (`createFromEncodedSections` / `createFromDirectEncoded`), and third-party packet plugins calling `getReadBuffer()` (which never release the returned `FriendlyByteBuf`); replacing its `byte[]` fast path with a refcounted pooled direct `ByteBuf` requires deterministic `S-002` release and heap-backed `getReadBuffer()` compatibility.
4. **Hot-Mutation Hysteresis & JDK 25 FFM Boundaries:**
   - Dense mutation bursts (WorldEdit, explosions, redstone machinery) remain faster on Mojang's `PalettedContainer` than per-block FFM/JNI transitions. Retaining the existing 4-state hysteresis (`UNIFORM` / `COLD_LCA` / `WARM_SPARSE` on `ActiveSlab` <-> `HOT_MUTABLE` `PalettedContainer`) preserves peak single-section mutation throughput.
   - Under JDK 25 FFM, heap `MemorySegment`s (`MemorySegment.ofArray(long[])`) cannot yield a raw native `.address()` for embedding inside a C struct array, and `Linker.Option.critical(true)` downcalls must remain short (`<= 50 us`) to avoid stalling JVM GC safepoints across Folia regions (`goldleaf-ADR-028`).

---

## Decision

GoldLeaf shall unify live non-uniform, non-`HOT_MUTABLE` chunk residency and outbound chunk wire encoding around **one canonical off-heap residence** (`ActiveSlab` + unified 8-byte `OffHeapDirtyOverlay` reclaimed via **Quiescent-State-Based Reclamation (`QsbrReclaimer`)**) and **one single-pass native C11/SIMD wire & direct `libdeflate` pipeline**, structured as two coupled workstreams (**Workstream B — Unified Off-Heap Residency, QSBR Reclamation & Native Dirty Overlay** and **Workstream A — Single-Pass Native Wire & Direct-Buffer Pipeline**) enforcing eight normative invariants (`ZCR-01..08`) with zero changes to the on-disk `.lca` format (`anvil-api-ADR-008`).

### 1. Normative Specifications & Invariants (`ZCR-01..08`)

1. **`ZCR-01` (Single Canonical Off-Heap Section Layout, Two-Tier Pinning & Backing Disposition):**
   - All live non-uniform, non-`HOT_MUTABLE` block sections (from disk `.lca` loads, CPU worldgen, GPU worldgen, or autosave compaction) shall reside in `GoldLeafOffHeapBlockSectionBacking` backed by `GoldLeafActivePinnedArena.ActiveSlab` (activating disk-loaded slices into the unpinned `ActiveSlab` tier when `slab == null`, while `ChunkWireLease` additionally retains a strong `SlabSliceView` reference as a fail-closed guard for any legacy direct-slice caller).
   - `GoldLeafActivePinnedArena` shall expose identical `address()`, `tryPinForIo()`, and `releaseIoPin()` semantics across both its **pinned PCIe tier** (`CL_MEM_ALLOC_HOST_PTR`, bounded by `maxPinnedBytes`) and its **unpinned host tier** (`NativeOffHeapAllocator.NativeBlock`).
   - Heap-backed `GoldLeafFlatBlockSectionBacking` (`byte[] flatBytes`), `GoldLeafDirectBlockSectionBacking` (heap `LcaBlockSection` + heap `int[] dirtyTable`), and `WaveChunkArena` (`byte[][][] sectionFlatBuffers`) shall be retired from live chunk residency across all writeback, compaction, and serializer call sites (`GoldLeafOffHeapBlockSectionBacking#compactDirtyOffThread()` migrating onto `ActiveSlab` via `OffHeapCompactionResult`, `CompactSectionWritebackApplier`, `CompactSurfaceWritebackApplier`, `CompactVanillaSurfaceWritebackApplier`, `LcaDirectSectionSerializer`, `LcaNetWireEngine`, `GoldLeafSectionLifecycleManager`). `GoldLeafBlockSectionBacking` shall not be installed on live chunks and is retained solely as a cold-cache `ColdSectionBackingSpi` adapter for `LcaChunkResidencyCache` until that cache migrates onto `ActiveSlab`.
2. **`ZCR-02` (Single-Source 8-Byte `OffHeapDirtyOverlay` — Zero Mirror Sync, Recycled-Block Hygiene & Full `int32` State IDs):**
   - `GoldLeafOffHeapBlockSectionBacking` shall replace the dual heap `DirtyOverlay` (`int[] slots`) + `NativeVoxelAuxHolder.dirtyMirrorBlock` with a single pooled off-heap `OffHeapDirtyOverlay` allocated via `NativeOffHeapAllocator.SegmentPool`.
   - Every slot shall use one naturally aligned `uint64_t` entry readable identically by Java (`MemorySegment`), C11 compute (`GlLiveSectionDesc`), C11 wire encoding (`GlWireSectionDesc`), lighting, and autosave compaction with zero mirror allocation and zero `classifyBlockState` resync.
   - **Recycled-Block Hygiene (`SegmentPool#acquire` returns unzeroed recycled blocks, `S-001`):** Linear `64 B` (`1..8`-edit) overlays shall skip zeroing completely by resetting active length `count = 0` (marking stale bytes as trash in zero writes; Java and C11 readers scan strictly `[0..count)`). Open-addressed hash overlays (`>= 256 B`, `>= 9` edits) shall zero recycled `NativeBlock`s (`block.segment().fill((byte) 0)`) on spill/rehash strictly before publication (`~4–8 ns` on L1-warm LIFO blocks; 7-bit generation tagging is evaluated as an alternative in §6.0 before locking Milestone 1).
   - The legacy 19-bit `STATE_ID_MASK` (`0x7FFFF`) shall be retired across `GoldLeafOffHeapBlockSectionBacking` (`setByIndex`, `writeVanilla`, `writeCleanWire`, `packLightVoxels`) and the retired `GoldLeafDirectBlockSectionBacking` path in favor of full `int32` `runtime_state_id` handling so registry IDs past 19 bits are never silently truncated.
3. **`ZCR-03` (Quiescent-State-Based Reclamation (`QsbrReclaimer`), Epoch-Gated `frozenEpoch` CoW & `S-002` Zero-UAF Lifecycle):**
   - **Zero-Lock Single-Writer Mutations & Zero-`refCnt` Synchronous Reads (`F-001`, `S-005`):** `OffHeapDirtyOverlay` shall carry **no** per-section `AtomicInteger refCnt`, and `GoldLeafOffHeapBlockSectionBacking` shall retire `synchronized(this)` on `setByIndex`, `getAndSet`, `applyMappedOreBatch`, and lease capture. Live chunk mutations remain single-writer confined to the owning Folia region `TickThread` (enforced by `LevelChunkSection` via `TickThread.ensureTickThread` / `ThreadingDetector`, or a single pre-publication worldgen worker, audited in Milestone 1 so no unguarded off-thread write can corrupt an open-addressed hash table). Naturally aligned 8-byte `uint64_t` slots are written via `VarHandle` (`JAVA_LONG` `setRelease` / `getAcquire`, read by C11 as `_Atomic uint64_t` `memory_order_acquire`) for wait-free, tear-free concurrent visibility: in linear mode (`64 B`), if `pos12` already exists in `[0..count)` and the overlay is unfrozen (`ov.frozenEpoch == 0L || ov.frozenEpoch < cachedSafeEpoch`), `setByIndex` shall overwrite the existing `slots[i]` in place via `JAVA_LONG.setRelease` (avoiding duplicate entries that prematurely spill to a `256 B` hash table on repeated redstone/block toggles; if frozen, it CoW-clones first); for a new `pos12`, the writer writes `slots[count]` (`setRelease`) strictly **before** publishing `ov.count = count + 1` (`setRelease`), and Java/C11 readers load `n = ov.count` (`getAcquire`) before scanning `[0..n)`; hash mode (`>= 256 B`) never deletes (zero tombstones) and publishes only clean zeroed blocks. Table growth (`8 -> 32 -> 64`) shall allocate a fresh `NativeBlock` from `SegmentPool`, populate it, publish `this.dirtyOverlay = next` via **`setVolatile`** (full `StoreLoad` barrier — or `VarHandle.fullFence()` inside `QsbrReclaimer.retire(...)`) strictly **before** sampling `retireEpoch = globalEpoch` (`getVolatile`), and defer reclamation of `old.block` through `QsbrReclaimer.retire(old.block)` — never immediately returning an overlay block to `SegmentPool` while any concurrent reader or queued lease may observe it (`S-002`).
   - **Registered Quiescent States, Re-Entrancy & Ad-Hoc Reader Fallback (`QsbrReclaimer`):** `QsbrReclaimer` shall maintain a monotonic 64-bit `globalEpoch` (`>= 1L`; `0L == EPOCH_OFFLINE`), cache-line-padded per-thread `ReaderSlot`s published in a lock-free copy-on-write `volatile ReaderSlot[]` array (each carrying a plain thread-local `int depth` counter so nested `enterOnline()` / `exitToQuiescent()` frames — e.g., `RegionReadOnlyFanOut#dispatchRange` executing the owner slice on the calling `TickThread`, or nested `TickRegionScheduler` tasks — only publish `EPOCH_OFFLINE` when `depth` returns to `0`), and **shared drainable retire queues** (per-`ReaderSlot` MPSC queue + shared fallback queue for `Cleaner`/ephemeral threads, or striped global `ConcurrentLinkedQueue<RetiredBlock>`) drained with a bounded per-tick budget so *any* reclaiming thread drains blocks retired by `Cleaner`, async workers, or now-idle `TickThread`s without stranding memory:
     - **Folia `TickThread`s (`TickRegionScheduler`):** Enter online (`slot.epoch = globalEpoch`, `setVolatile`) on `runTick()` / `runIntermediateTasks()` entry; in `finally` alongside `TickThreadScratchPool#onTickEnd()` (patch `0033`), invoke **`exitToQuiescent()` strictly before `tryAdvanceEpoch()` / bounded retire draining** (so the calling `TickThread` never pins its own retirement epoch, and parked idle `TickThread`s never stall reclamation).
     - **Borrowed Read-Only Workers (`RegionReadOnlyFanOut`):** Enter online per dispatched `RangeTask` slice (`ParallelMobEngineCoordinator`, `ParallelPathfindingCoordinator`, `SectionVoxelTileArena`, `NaturalSpawner`) and exit to `EPOCH_OFFLINE` in `finally` before returning to the executor queue.
     - **Unregistered / Ad-Hoc Off-Tick Readers (Starlight, Plugins):** Off-tick read entrypoints (`getByIndex`, `maybeHas`, `count`, `packLightVoxels`, `writeVanilla`) check one plain thread-local fast path (`slot.depth > 0`, zero fences/atomics when already online); when offline, first-time callers publish their new `ReaderSlot` into `volatile ReaderSlot[]` (serialized via lock/CAS on the cold registration path so concurrent first-timers never clobber one another) strictly **before** writing `slot.epoch = globalEpoch` (`setVolatile`), prune dead threads via `WeakReference<Thread>`, and wrap the read in a scoped `enterOnline()` / `exitToQuiescent()` `try/finally` bracket.
   - **Cross-Thread Queued Async Leases (`pinAsyncLease()` — One Pin Per Chunk, Zero Allocation):** Because queued `ChunkWireLease`s (`OffTickChunkPacketController`, `GpuChunkWirePipeline.AsyncBatcher`) and `AutosaveLcaPackCoordinator` batches sit in inter-thread queues where no single worker thread remains inside a read-side critical section, capture on the owning region `TickThread` shall acquire **one** chunk-granularity `EpochPinCounter` token via `QsbrReclaimer.pinAsyncLease()` (lock-free `incrementIfPositive` CAS on `currentBucket` providing a full `StoreLoad` barrier, zero per-chunk heap allocation, zero fixed-ring wraparound collisions) **before** reading any section's `dirtyOverlay`, and release it deterministically in `finally` (`releaseAsyncLease(token)`).
   - **Epoch-Gated `frozenEpoch` CoW (Zero Post-Lease CoW Churn):** Each `OffHeapDirtyOverlay` shall carry a single-writer `long frozenEpoch` (`0L` = unfrozen). Every async lease capture (`ChunkWireLease`, `GpuChunkWirePipeline`, `AutosaveLcaPackCoordinator`) shall execute strictly on the owning region `TickThread` (asserted via `TickThread.ensureTickThread`; any off-tick capture path must use an atomic `getAndAccumulate` CAS instead) and stamp `ov.frozenEpoch = Math.max(ov.frozenEpoch, leaseToken.epoch)` (plain release store on the confined region thread, zero lock). On subsequent `setByIndex`, if `ov.frozenEpoch == 0L` or `ov.frozenEpoch < QsbrReclaimer.cachedSafeEpoch()` (one acquire load proving every async lease that ever observed `ov` has already released), the writer clears `ov.frozenEpoch = 0L` and mutates in place with **zero CoW allocation**; only an edit colliding with a genuinely in-flight async lease (`ov.frozenEpoch >= cachedSafeEpoch`) clones `ov` into a fresh `SegmentPool` block, publishes `this.dirtyOverlay = next` via **`setVolatile`** (full `StoreLoad` barrier before sampling `globalEpoch`), and retires `ov.block` via `QsbrReclaimer.retire(ov.block)`.
   - **Serialized Epoch Advancement, Capped `safeEpoch`, `NativeVoxelAuxHolder` Retirement & Deterministic Teardown (`S-002`, `S-004`):** `QsbrReclaimer.tryAdvanceEpoch()` shall gate on `retiredPendingCount > 0` (avoiding `EpochPinCounter` allocation on quiet ticks), serialize concurrent callers via a single non-blocking `AtomicBoolean advancing` CAS (`if (!advancing.compareAndSet(false, true)) return;`), and execute in exact mandatory order: (1) allocate `nextBucket = new EpochPinCounter(E + 1)` (`activePins = 1`) and `activeBuckets.offer(nextBucket)`; (2) publish `globalEpoch = E + 1` (`setVolatile` — strictly first); (3) publish `currentBucket = nextBucket` (`setVolatile` — strictly second); (4) decrement `oldBucket`'s sentinel pin (`oldBucket.activePins.decrementAndGet()`); (5) pop drained head buckets (`head != nextBucket && head.activePins.get() == 0`) and scan `ReaderSlot[]` (`getAcquire`); (6) publish `cachedSafeEpoch = min(minOnlineReaderEpoch, activeBuckets.peek().epoch)`. Because `activeBuckets` always retains `nextBucket` (`activePins >= 1`), `safeEpoch` is strictly capped at `currentBucket.epoch` (`== new globalEpoch`, **never** `globalEpoch + 1`), ensuring blocks retired at `E` reclaim (`E < E + 1`) while leases pinned at `E + 1` remain frozen (`(E + 1) < (E + 1) == false`). Retired `NativeBlock`s return to `SegmentPool#release` (or `freeNow()` when over budget/shutting down) strictly when `retireEpoch < safeEpoch`. Direct `.close()` / `freeNow()` on `NativeVoxelAuxHolder.paletteFlagLut` after publication is **strictly forbidden** — chunk unload, `HOT_MUTABLE` promotion, autosave compaction replacement, `releaseSnapshotLease()`, and the single live-backing `Cleaner` safety net (referencing an indirect mutable holder pointing to the latest `volatile OffHeapDirtyOverlay` and `NativeVoxelAuxHolder` so overlay growth never leaves `Cleaner` pointing at a recycled block) shall detach atomically via `DIRTY_OVERLAY_VH.getAndSet(this, null)` / `AUX_VH.getAndSet(this, null)` (already providing a full fence) and retire both `old.block` and `paletteFlagLut` strictly through `QsbrReclaimer.retire(...)`. A rate-limited watchdog shall log `WARNING` if any `EpochPinCounter` remains pinned past `5_000 ms` (`S-004`), and `drainAllOnShutdown()` / `drainQuiescentForTests()` shall deterministically reclaim all eligible blocks across every shared retire queue and flush `SegmentPool` back to baseline.
4. **`ZCR-04` (Zero-Allocation Region-Thread Lease Capture & Off-Heap Biome Staging):**
   - `DeferredChunkSectionCodec#captureSections` shall replace per-section `snapshotCopy()` + per-lease `Cleaner` + `PalettedContainer<Holder<Biome>>` allocations with a lightweight `ChunkWireLease` holding: (i) an `ActiveSlab` I/O pin (`tryPinForGatherWrite`) plus strong `SlabSliceView` reference (guarding `slab == null` disk slices), (ii) **one** chunk-level `QsbrReclaimer.EpochPinCounter` async lease pin paired with `frozenEpoch`-stamped `OffHeapDirtyOverlay` references (`ov.frozenEpoch = Math.max(ov.frozenEpoch, leaseToken.epoch)`) + immutable `snapshotCount`/`octantMask` (zero per-section `refCnt` RMWs, zero per-lease `Cleaner` registration), (iii) cached native palette runtime IDs (`NativeVoxelAuxHolder`), and (iv) immutable raw biome descriptors directly from `LcaNativeChunkDescriptor` (`Holder<Biome>[]` + `byte[]`) or lightweight biome palette snapshots from materialized `LevelChunkSection`s (avoiding `PalettedContainer#copy()` churn). Right before the single FFM call, the off-tick worker writes compact MC `26.3` biome bytes (`1–64 B`/section) into a reusable per-worker off-heap direct biome scratch slice (`biome_bytes_ptr`).
   - `HOT_MUTABLE` sections shall either (a) capture a `PalettedContainer` snapshot on the region tick thread and copy its `SimpleBitStorage#getRaw()` longs + palette runtime IDs into a reusable per-worker off-heap staging segment before the FFM call (passing off-heap pointers in `GlWireSectionDesc`, never embedding Java heap `long[]` addresses), or (b) encode directly via Java `PalettedContainer#write` into the output buffer without routing through `GlWireSectionDesc` (`F-001`).
5. **`ZCR-05` (Single-Pass C11/SIMD Chunk Wire Encoder — Zero Pass-1 Rescan):**
   - `libgoldleaf_native` shall expose `gl_lca_encode_chunk_sections_direct` encoding an entire chunk (arbitrary `section_count`, supporting custom datapack world heights up to `128` sections / `2048` blocks without a hardcoded 32-section cap) in **one standard (non-`Linker.Option.critical(true)`) FFM downcall** (preventing GC safepoint stalls across Folia regions, `goldleaf-ADR-028`) and **one sequential pass** straight from pinned `ActiveSlab` + `OffHeapDirtyOverlay` memory into a reusable per-worker off-heap output scratch segment (`NativeOffHeapAllocator`), followed by a single exact-sized copy (`< 1 us`) into a pooled direct Netty `ByteBuf` (eliminating Pass-1 `serializedSize()` rescans, Java `WireScratch` `int[4096]` unpacks, and `4x–8x` direct-pool over-allocation bloat).
   - Clean single-entry sections (`pal_len == 1`, `antixray_mode == 0`, `dirty_entries == NULL`) across all non-`UNIFORM` modes shall collapse to Mojang's `SingleValuePalette` (`bits = 0`, `VarInt(palette[0])`, zero longs — matching `GoldLeafOffHeapBlockSectionBacking#writeCleanWireWithPresets`, `S-001`). Clean `4`-bit `FLAT_BITPACK` sections (`pal_len` in `2..16`) and clean `8`-bit `FLAT_BITPACK` sections with `pal_len` in `129..256` (`wireBits == 8`) shall stream directly via SIMD `bswap64` (`AVX2` `vpshufb` / `AVX-512` / `NEON` `vrev64`) with zero intermediate voxel unpack (with activation-time ordinal-bound validation or SIMD range-check ensuring `ord < pal_len`, `S-001`, `S-004`); clean `1`/`2`-bit `FLAT_BITPACK` sections (`pal_len >= 2`: `2` for 1-bit, `2..4` for 2-bit) shall SIMD-spread `1->4` / `2->4` + `bswap64` directly; non-power-of-two `flatBits` (`3, 5..7, 9..12`), other `8`-bit `FLAT_BITPACK` (`pal_len` in `2..128`), `DELTA_ROARING`, dirty sections, and Anti-Xray Mode `1`/`2` sections shall unpack into stack-resident L1 scratch (`8 KiB` `uint16_t[4096]` or `16 KiB` `uint32_t[4096]`), apply `dirty_entries`, optionally execute C11 Anti-Xray Mode `1`/`2` (using `octree_mask64` and optional 6-face `ax_border_halo_ptr` parity) in L1, and emit big-endian MC `26.3` paletted longs (non-standard `flatBits` may alternatively fail closed to Java Tier-0).
   - `DirectLcaVisualStreamer` shall route `.lca` disk `OffHeapSectionSlice` descriptors through the exact same single-pass C11 encoder into exact-sized pooled direct Netty `ByteBuf`s (eliminating `DirectEncodeScratch`'s `32 KiB` heap `Unpooled.buffer` and `new byte[]` copy).
   - Bit-for-bit MC `26.3` wire parity against vanilla `PalettedContainer#write` shall hold across uniform, `1/2/4/8`-bit (and non-power-of-two) `FLAT_BITPACK`, all four `DELTA_ROARING` curves, dirty overlays, global-palette (`> 256` distinct states, `15`-bit) overflow, and Anti-Xray Mode `1`/`2` (`S-001`).
6. **`ZCR-06` (Direct-to-Direct Native `libdeflate` & Pooled Direct `ClientboundLevelChunkPacketData`):**
   - `libgoldleaf_native` shall expose direct `MemorySegment`-to-`MemorySegment` compression/decompression (`GoldLeafNativeBridge#deflateCompressDirect` / `deflateDecompressDirect` over `gl_deflate_compress` / `gl_deflate_decompress`), eliminating the 4-copy heap <-> `DeflateScratch` <-> `byte[]` <-> `ByteBuf` bounce in `CompressedWireSliceCache` and `QuicksilverChunkRefSender`. In Netty `CompressionEncoder`, direct `libdeflate` shall replace only the `compressor == null` JDK `Deflater` fallback (Paper/Folia already runs Velocity's native direct-to-direct `VelocityCompressor` when `compressor != null`; replacing `VelocityCompressor` is out of scope unless `Gate 10` proves `>= 1.15x` speedup).
   - `ClientboundLevelChunkPacketData` (`0026`, `0018`, `0044` patches) shall replace its `STREAM_CODEC` `ByteBufCodecs.byteArray(TWO_MEGABYTES)` field binding with a custom `StreamCodec` supporting a refcounted `volatile @Nullable ByteBuf directBuffer` fast path (preserving the `TWO_MEGABYTES` limit, `0018` `withoutBlockEntities()` retry safety, and `createFromEncodedSections` / `createFromDirectEncoded` factories) alongside lazy heap `byte[]` materialization for legacy `getReadBuffer()` / plugin accessors, with deterministic `S-002` release on Netty write completion, channel close, packet discard, and multi-viewer `retainedSlice()` fan-out from `CompressedWireSliceCache` (guarded by an `AtomicBoolean` + leak-detection counter asserted `== 0` in tests).
7. **`ZCR-07` (OpenCL `1.2`-Compliant Batched GPU Wire & Off-Heap Autosave Unification):**
   - `DefaultOffTickChunkPacketController#isChunkGpuWireEligible`, `#tryBuildGpuWireSections`, and `GpuChunkWirePipeline` shall accept clean `FLAT_BITPACK` `GoldLeafOffHeapBlockSectionBacking` slices directly (driving `gpuWireRejectColdCount` to `0` for eligible clean `FLAT_BITPACK` off-heap sections, while `DELTA_ROARING` and dirty sections default to single-pass C11 SIMD `ZCR-05`). On discrete PCIe GPUs, eligible `ActiveSlab` slices (pinned or unpinned tier) shall copy off-heap into a contiguous `DMA_POOL` staging buffer for **one batched `clEnqueueWriteBuffer` per wave** (eliminating `new long[256]` heap copies and per-section queue submissions, and never passing a persistently mapped `cl_mem` as a discrete-GPU kernel argument), reserving zero-copy `cl_mem` kernel binding strictly for unified-memory iGPUs (`nativeDeviceIsUnifiedMemory(0)`). Clean wire encoding (`MODE_CLEAN_WIRE`) shall default to single-pass C11 SIMD (`ZCR-05`), reserving `GpuChunkWirePipeline` for heavy Anti-Xray Mode `1`/`2` batches.
   - `LcaSectionPackKernel` and `AutosaveLcaPackCoordinator` shall accept pinned `ActiveSlab` slices + `OffHeapDirtyOverlay` directly without materializing heap `byte[4096] localOrdinals4096` snapshots.
8. **`ZCR-08` (Mandatory ABI Version Bump `1u -> 2u`, `S-004` Fallback & Rollback Switch):**
   - `goldleaf_native.h` shall **mandatorily** bump `GOLDLEAF_NATIVE_ABI_VERSION` from `1u` to `2u` in Milestone 1 (when `GlLiveSectionDesc` transitions `dirty_entries` from `const uint32_t*` to `const uint64_t*`), ensuring any mismatched `.so`/`.dll` fails closed once at `WARNING` to the Java Tier-0 fallback rather than misinterpreting 8-byte dirty slots as 4-byte integers across `gl_sample_live_desc_batch`, `gl_voxel_astar_walk`, `gl_parallel_mob_step_range`, `gl_parallel_kinematic_step_range`, `gl_sparse_voxel_astar_walk_range`, and `gl_entity_slab_eval_k1k2k3_range` (`EntityComputeSlab`, `S-004`). `GoldLeafNativeBridge` shall additionally fail closed to Java Tier-0 on any non-`GL_OK` error code (`GL_ERR_BOUNDS`, `GL_ERR_OUTPUT_TOO_SMALL`, `GL_ERR_CORRUPT`).
   - Direct `ByteBuf` ownership inside `ClientboundLevelChunkPacketData` shall be guarded by `network.direct-chunk-wire-buffers` in `GoldLeafConfig.Network` (proposed default `false` during initial audit and `SCORECARD.md` A/B qualification, promoted to `true` after live `PSS` + leak-free flight verification) so operators with third-party plugins reflecting on `private byte[] buffer` retain an instant zero-code isolation switch.

---

### 2. End-to-End Architecture

```text
BEFORE (6+ copies, heap bounces, and double scans):
  ActiveSlab (off-heap)
    --[snapshotCopy + Cleaner + clone DirtyOverlay + new PalettedContainer<Biome>]-->
  SectionEncodeSnapshot[24] (heap)
    --[Pass 1: serializedSize() -> unpack 4096 + hash]-->
    --[new byte[totalSize] + Pass 2: unpack 4096 + hash + Java scalar pack]-->
  byte[] buffer (heap)
    --[copy#1 heap->off-heap -> libdeflate -> copy#2 off-heap->heap -> copy#3 Arrays.copyOf -> copy#4 heap->direct]-->
  Netty Direct ByteBuf -> Socket
  (Parallel copies: NativeVoxelAuxHolder.dirtyMirrorBlock; gpuWireRejectColdCount; autosave byte[4096].)

AFTER (1 canonical residence, 0 heap bounces, 1 pass):
  ActiveSlab (pinned CL_MEM_ALLOC_HOST_PTR tier OR unpinned NativeBlock tier — identical byte layout)
    + OffHeapDirtyOverlay (single 8B-entry pooled NativeBlock: pos12+1 | voxelFlags4 | lightHint8 | condOpaque1 | stateId32)
    + NativeVoxelAuxHolder (paletteFlags[256] + compact paletteRuntimeIds[pal_len] + GlDeltaRoaringAuxHeader)
        |
        +---> Java getBlockState / setBlockState  (lock-free QSBR reads; single-writer region-thread mutation, frozenEpoch CoW only while lease in flight)
        +---> C11 Mob / Pathfinding / Voxel Arena (GlLiveSectionDesc ABI v2 reads ActiveSlab + OffHeapDirtyOverlay under QSBR; 0 mirror sync)
        +---> Disk .lca Save / Autosave           (FileChannel.writev directly from ActiveSlab; off-heap repack under QsbrReclaimer async pin -> ActiveSlab)
        +---> GPU Anti-Xray Wire (discrete PCIe)  (ActiveSlab -> contiguous DMA_POOL -> 1 batched clEnqueueWriteBuffer / wave)
        +---> Single-Pass C11 Wire (1 non-critical FFM call / chunk):
                ChunkWireLease (ActiveSlab io-pin + SlabSliceView ref + 1 QsbrReclaimer async epoch pin + frozenEpoch stamp + staged off-heap biomes)
                  --[gl_lca_encode_chunk_sections_direct (AVX2 / AVX-512 / NEON / Scalar) -> worker off-heap scratch]-->
                Exact-Sized Pooled Direct ByteBuf (MC 26.3 wire bytes; clean 4-bit & 8-bit[129..256] FLAT_BITPACK = pure SIMD bswap64)
                  |
                  +--> ClientboundLevelChunkPacketData.directBuffer (custom STREAM_CODEC direct->direct write + S-002 release)
                  +--> CompressedWireSliceCache / Quicksilver (retainedSlice() + direct-to-direct gl_deflate_compress)
                  +--> Netty CompressionEncoder (VelocityCompressor direct->direct; gl_deflate_compress fallback if compressor==null)
```

---

### 3. Binary Layouts & C11 Native ABI

#### 3.1 Unified `OffHeapDirtyOverlay` Entry (`uint64_t`, 8 Bytes Naturally Aligned)

```c
/* Single source of truth for Java reads/writes, C11 voxel compute (GlLiveSectionDesc),
 * C11 single-pass wire encoding (GlWireSectionDesc), lighting, and autosave compaction.
 *
 * Bit layout (little-endian uint64_t):
 *   [63..48] = pos12 + 1        (0 == empty slot; 1..4096 == valid YZX index + 1)
 *   [47..44] = voxel_flags4     (GL_VOXEL_SOLID_FULL | FLUID | HAZARD_SPECIAL | NON_EMPTY_COL)
 *   [43..36] = light_hint8      ((emission4 << 4) | opacity4 — matches packLightVoxels bit-for-bit)
 *   [35]     = cond_opaque1     (1 if starlight$isConditionallyFullOpaque(); forces packLightVoxels fallback)
 *   [34..32] = reserved3        (must be 0)
 *   [31..0]  = runtime_state_id (full signed int32 Block.BLOCK_STATE_REGISTRY ID; retires 19-bit STATE_ID_MASK)
 */
#define GL_DIRTY64_POS_SHIFT         48u
#define GL_DIRTY64_FLAGS_SHIFT       44u
#define GL_DIRTY64_LIGHT_SHIFT       36u
#define GL_DIRTY64_COND_OPAQUE_BIT   (1ULL << 35)
#define GL_DIRTY64_STATE_MASK        0xFFFFFFFFULL
```

- **Sizing, Pooling & Recycled-Block Hygiene (`SegmentPool`):** `8`-slot linear mode occupies `64 B` (one CPU cache line); `32`-slot open-addressed hash table occupies `256 B`, allocated and recycled via `NativeOffHeapAllocator.SegmentPool`. Total memory is smaller than today's combined Java `DirtyOverlay` (`int[8]` + object header + array header) plus `dirtyMirrorBlock` (`64 B` minimum) while eliminating mirror synchronization completely. Because `SegmentPool#acquire` returns unzeroed recycled blocks on pool hits, linear `64 B` blocks skip zeroing completely (resetting `count = 0` marks stale slots as trash in zero writes), whereas `>= 256 B` hash blocks are zeroed on spill/rehash strictly before publication (`~4–8 ns` on L1-warm LIFO blocks; 7-bit generation tagging is compared quantitatively in §6.0 before locking Milestone 1).
- **Normative Linear Ordering & Open-Addressing Hash Contract (Java <-> C11):** When `dirty_is_linear == 1`, the writer shall store `slots[count]` (`setRelease`) strictly before incrementing `ov.count = count + 1` (`setRelease`), and Java/C11 readers shall load `n = ov.count` (`getAcquire`) before scanning `[0..n)`. When `dirty_is_linear == 0`, `dirty_slot_cap` shall be a power of two (`>= 32`), empty slots shall be `0ULL` (no deletes / no tombstones), and both Java and C11 shall probe starting at `slot = ((pos12 * 0x9E3779B9u) >> 20) & (dirty_slot_cap - 1u)` with linear probing `slot = (slot + 1u) & (dirty_slot_cap - 1u)` (bounded by `dirty_slot_cap` probes).
- **Unification with `GlLiveSectionDesc` (`goldleaf_native.h`, ABI v2):** `sizeof(GlLiveSectionDesc)` remains exactly `32` bytes (`_Static_assert(sizeof(GlLiveSectionDesc) == 32)`): offset `16` `dirty_entries` transitions from `const uint32_t*` to `const uint64_t*`, offset `24` `dirty_count` is repurposed as `uint16_t dirty_slot_cap` (active count when linear; power-of-two capacity when hash), and offset `31` `reserved` becomes `uint8_t dirty_is_linear` (`1` = linear, `0` = hash). Because this alters binary layout for `gl_sample_live_desc_batch`, `gl_voxel_astar_walk`, `gl_parallel_mob_step_range`, `gl_parallel_kinematic_step_range`, `gl_sparse_voxel_astar_walk_range`, and `gl_entity_slab_eval_k1k2k3_range` (`EntityComputeSlab`), `GOLDLEAF_NATIVE_ABI_VERSION` shall mandatorily bump `1u -> 2u` (`ZCR-08`).

#### 3.1.1 `QsbrReclaimer` Epoch Protocol, Memory-Ordering Invariant & Thread Matrix

`QsbrReclaimer` (`dev.leafcraft.goldleaf.nativeaccel.QsbrReclaimer`) unifies synchronous thread-scoped QSBR with cross-thread queued async lease pinning using three minimal primitives:

- **Padded `ReaderSlot`** (one per participating thread, explicitly 64-byte padded to avoid false sharing, published into a lock-free copy-on-write `volatile ReaderSlot[]` array serialized via lock/CAS on cold first-registration strictly **before** setting `slot.epoch = globalEpoch` `setVolatile`): holds `volatile long epoch` (`0L == EPOCH_OFFLINE`, `>= 1L` == online at observed `globalEpoch`), a plain thread-local `int depth` counter for re-entrant nesting (`RegionReadOnlyFanOut#dispatchRange` owner slice on the calling `TickThread`, nested `TickRegionScheduler` tasks — publishing `EPOCH_OFFLINE` only when `depth` returns to `0`), and a `WeakReference<Thread>` so dead ad-hoc threads are pruned automatically during `tryAdvanceEpoch()`.
- **Collision-Free `EpochPinCounter` Queue** (`volatile EpochPinCounter currentBucket` + FIFO `ConcurrentLinkedQueue<EpochPinCounter> activeBuckets`): each `EpochPinCounter` carries `final long epoch`, `final long pinnedSinceNanos`, and `final AtomicInteger activePins` (initialized to `1` for the reclaimer's own "current" sentinel pin; rotated by releasing that `1` strictly after publishing the next `globalEpoch` and `currentBucket`). `pinAsyncLease()` performs an allocation-free `incrementIfPositive` CAS on `currentBucket.activePins` (retrying once on rotation), and `tryAdvanceEpoch()` pops drained head buckets (`head != nextBucket && head.activePins.get() == 0`), yielding `minActiveAsyncBucketEpoch = activeBuckets.peek().epoch` in `O(1)` time (always `<= currentBucket.epoch`, never empty, zero ring-buffer wraparound risk).
- **Shared Drainable Retire Queues:** Retired `NativeBlock`s (`OffHeapDirtyOverlay` blocks and `NativeVoxelAuxHolder.paletteFlagLut` blocks — never directly `.close()`d or `freeNow()`d after publication) are enqueued into a shared drainable structure (per-`ReaderSlot` MPSC queue + shared fallback queue for `Cleaner`/ephemeral threads, or striped global `ConcurrentLinkedQueue<RetiredBlock>`) so *any* reclaiming thread (or `drainQuiescentForTests()`) reclaims blocks retired by `Cleaner`, async workers, or now-idle `TickThread`s without stranding off-heap memory.

**Dekker / `StoreLoad` Zero-UAF & `frozenEpoch` Immutability Proof (`S-002`):**
1. **Writer** publishes `this.dirtyOverlay = next` via **`setVolatile`** (`Store1` with full `StoreLoad` fence — or `VarHandle.fullFence()` inside `QsbrReclaimer.retire(...)`; unload/detach via `DIRTY_OVERLAY_VH.getAndSet(this, null)` already provides a full fence) strictly **before** reading `retireEpoch = globalEpoch` (`getVolatile`, `E`) and enqueuing `old.block`.
2. **Reclaimer** (`tryAdvanceEpoch()`, invoked strictly **after** `exitToQuiescent()` when `retiredPendingCount > 0`, serialized by a single non-blocking `AtomicBoolean advancing` CAS) executes in exact order:
   1. Allocate `nextBucket = new EpochPinCounter(E + 1)` (`activePins = 1`) and `activeBuckets.offer(nextBucket)`.
   2. Publish `globalEpoch = E + 1` (`Store2`, `setVolatile` — **strictly first** so no concurrent `pinAsyncLease()` can observe `bucket(E + 1)` while a writer still stamps `retireEpoch = E`).
   3. Publish `currentBucket = nextBucket` (`setVolatile` — **strictly second**).
   4. Release the sentinel pin on `oldBucket` (`oldBucket.activePins.decrementAndGet()`).
   5. Pop drained head buckets (`head != nextBucket && head.activePins.get() == 0`) and scan every registered `ReaderSlot.epoch` (`Load2`, `getAcquire`).
   6. Publish `cachedSafeEpoch = min(minOnlineReaderEpoch, activeBuckets.peek().epoch)` (`<= E + 1`, **never** `E + 2`).
3. **Reader / Async Lease Capture** publishes its `ReaderSlot` (if first-time) and writes `slot.epoch = globalEpoch` (`setVolatile` = `StoreLoad` fence) or completes `pinAsyncLease()` (`incrementIfPositive` CAS = `StoreLoad` fence) **before** loading `this.dirtyOverlay` (`LoadA`, `getAcquire`).
4. By `StoreLoad` duality:
   - **Zero-UAF:** Either `Load2` observes the reader/lease at epoch `<= E` (so `safeEpoch <= E` and `retireEpoch (E) < safeEpoch` is **false** — `old.block` stays alive and unrecycled in `SegmentPool`), or `LoadA` observes `Store1` (`next`) and never dereferences `old.block`.
   - **`frozenEpoch` Snapshot Immutability:** Because `safeEpoch` is strictly bounded above by `currentBucket.epoch` (`== new globalEpoch`), any async lease pinned at epoch `L` stamps `ov.frozenEpoch >= L` and satisfies `L < safeEpoch == false` until `bucket(L)` drains after `releaseAsyncLease(token)` — guaranteeing no in-place mutation can ever race an unreleased async lease.

| Thread Class | Quiescent / Pin Boundary | Steady-State Per-Read Cost |
|---|---|---|
| Folia `TickThread` (`TickRegionScheduler`) | `enterOnline()` (`depth++`) on `runTick()` / `runIntermediateTasks()`; `exitToQuiescent()` (`--depth == 0`) strictly **before** `tryAdvanceEpoch()` + bounded shared retire drain in `finally` alongside `TickThreadScratchPool#onTickEnd()` | **0 fences, 0 atomics** inside tick |
| `RegionReadOnlyFanOut` workers (`ParallelMobEngineCoordinator`, `ParallelPathfindingCoordinator`, `SectionVoxelTileArena`, `NaturalSpawner`) | `enterOnline()` (`depth++`) before `RegionReadFanOutSpi.RangeTask#accept`; `exitToQuiescent()` (`--depth`) in `finally` before returning to pool (nested owner slice on `TickThread` stays online via `depth`) | **0 fences, 0 atomics** inside fan-out slice |
| Queued Async Pipelines (`OffTickChunkPacketController`, `GpuChunkWirePipeline.AsyncBatcher`, `AutosaveLcaPackCoordinator`) | **1** `pinAsyncLease()` per chunk on region-thread capture + `ov.frozenEpoch` release store; `releaseAsyncLease(token)` in worker `finally` | **1 CAS / chunk** (0 per-section `refCnt`, 0 heap allocs) |
| Starlight & Unregistered Plugin Threads (`getByIndex`, `packLightVoxels`, `maybeHas`, `count`) | Plain thread-local `slot.depth > 0` check; cold registration publishes `ReaderSlot` into `ReaderSlot[]` before `setVolatile` `slot.epoch = globalEpoch`; scoped `enterOnline()` / `exitToQuiescent()` fallback only if offline (`WeakReference<Thread>` pruning on thread exit) | **1 plain TLS load** when online; 1 fence if ad-hoc offline |

#### 3.2 `NativeVoxelAuxHolder` Compact Layout (Cached Runtime State IDs)

`NativeVoxelAuxHolder` shall store `int32_t palette_runtime_ids[pal_len]` compacted strictly to `pal_len * 4 B` (`16–64 B` typical; never a fixed `1,024 B` 256-entry array, avoiding `~240 MiB` of off-heap RSS overhead across `20,000` chunks) inside its existing single `paletteFlagLut` `NativeBlock`:
- **`FLAT_BITPACK`:** `palette_flags[256]` at byte offset `0..255`, followed immediately by `int32_t palette_runtime_ids[pal_len]` at byte offset `256` (4-byte aligned, total `256 + pal_len * 4` bytes).
- **`DELTA_ROARING`:** `GlDeltaRoaringAuxHeader` (`272 B`, unchanged `_Static_assert(sizeof == 272)`) at byte offset `0..271`, `uint32_t diff_entries[diff_container_count]` at byte offset `272`, followed immediately by `int32_t palette_runtime_ids[pal_len]` at byte offset `272 + diff_container_count * 4` (4-byte aligned, exposed via `paletteFlagLut.address() + paletteIdsByteOffset`).

This eliminates repeated `IdMap#getId(BlockState)` lookups on off-tick wire workers with zero extra off-heap allocations and zero break to existing `GlDeltaRoaringAuxHeader` offsets. **Wire-Only RSS Trade-Off (Modeling Fork #2, §6.0):** Because `NativeVoxelAuxHolder` is currently instantiated lazily only when C11 voxel compute pins a section (`tryPinForNativeRead`), eagerly instantiating it on first wire encode adds `~320 B`/section (`~64 MiB` across `20,000` loaded chunks) for outer visual-only sections that never run C11 mob compute; §6.0 evaluates whether wire workers should instead stage `pal_len * 4 B` (`16–64 B`) into per-worker off-heap scratch whenever `nativeVoxelAux == null` (retaining `0 B` persistent RSS on wire-only sections).

#### 3.3 Single-Pass Chunk Wire Encoder (`goldleaf_native.h`)

```c
#define GL_WIRE_SEC_UNIFORM          0u
#define GL_WIRE_SEC_FLAT_BITPACK     1u
#define GL_WIRE_SEC_DELTA_ROARING    2u
#define GL_WIRE_SEC_HOT_LONGS        3u  /* Off-heap staged SimpleBitStorage longs; never a Java heap pointer */

#define GL_WIRE_AX_NONE              0u
#define GL_WIRE_AX_MODE1             1u
#define GL_WIRE_AX_MODE2             2u

#define GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE  (1u << 0)
#define GL_WIRE_AX_FLAG_USE_BORDER_HALO_192     (1u << 1)

/* Naturally aligned descending-size layout (0 implicit padding, 2 x 64 B cache lines). */
typedef struct {
    const uint8_t*  payload_ptr;        /* [0]   ActiveSlab slice (FLAT/DR) or off-heap staged longs (HOT_LONGS); NULL if UNIFORM */
    const int32_t*  palette_ids;        /* [8]   Cached native runtime state IDs (len == pal_len); NULL if UNIFORM/GLOBAL */
    const void*     dr_aux_ptr;         /* [16]  GlDeltaRoaringAuxHeader* (DELTA_ROARING only) */
    const uint64_t* dirty_entries;      /* [24]  OffHeapDirtyOverlay* (NULL if clean) */
    const uint8_t*  biome_bytes_ptr;    /* [32]  Per-worker off-heap staged MC 26.3 biome container bytes */
    const uint8_t*  ax_hidden_ore_mask; /* [40]  Optional Anti-Xray hidden-ore bitmask */
    const uint8_t*  ax_opaque_mask;     /* [48]  Optional Anti-Xray opaque bitmask */
    const int32_t*  ax_repl_ids;        /* [56]  Replacement state ID(s) for Mode 1 (len 1) or Mode 2 (len ax_repl_len) */
    uint64_t        octree_mask64;      /* [64]  H3 64-octant occupancy mask (Anti-Xray Mode 1/2 skip mask) */
    const uint64_t* ax_border_halo_ptr; /* [72]  Optional 6-face neighbor opacity halo (192 B = 24 x uint64_t; NULL if unused) */
    uint32_t        payload_len;        /* [80]  Byte length of payload_ptr */
    uint32_t        dirty_slot_cap;     /* [84]  Active count (linear) or power-of-2 capacity (hash) */
    int32_t         uniform_state_id;   /* [88]  Global BlockState ID when mode == GL_WIRE_SEC_UNIFORM */
    int32_t         ax_hidden_mask_len; /* [92]  Length of ax_hidden_ore_mask */
    int32_t         ax_opaque_mask_len; /* [96]  Length of ax_opaque_mask */
    int32_t         ax_repl_len;        /* [100] Length of ax_repl_ids */
    uint32_t        global_bits;        /* [104] Global palette bits-per-entry (e.g., 15) */
    uint32_t        ax_flags;           /* [108] GL_WIRE_AX_FLAG_* */
    uint16_t        non_empty_count;    /* [112] Vanilla section nonEmptyBlockCount */
    uint16_t        fluid_count;        /* [114] Vanilla section fluidCount */
    uint16_t        pal_len;            /* [116] Palette entry count (<= 256 for indirect; 0 for global) */
    uint16_t        biome_len;          /* [118] Byte length of biome_bytes_ptr */
    uint8_t         mode;               /* [120] GL_WIRE_SEC_* */
    uint8_t         bits_or_curve;      /* [121] FLAT/HOT: bits-per-entry (1..12,globalBits); DR: curve_id (0..3) */
    uint8_t         dirty_is_linear;    /* [122] 1 = linear scan [0..dirty_slot_cap), 0 = hash scan [0..dirty_slot_cap) */
    uint8_t         antixray_mode;      /* [123] GL_WIRE_AX_* */
    uint8_t         reserved[4];        /* [124] Explicit zero padding to 128 B */
} GlWireSectionDesc;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L && defined(UINTPTR_MAX) && UINTPTR_MAX == UINT64_MAX
_Static_assert(sizeof(GlWireSectionDesc) == 128, "GlWireSectionDesc must be 128 bytes on 64-bit targets (goldleaf-ADR-028)");
#endif

/* Bound as a STANDARD (non-critical) FFM downcall in GoldLeafNativeBridge to prevent JVM GC safepoint stalls. */
GL_EXPORT int32_t gl_lca_encode_chunk_sections_direct(
    const GlWireSectionDesc* sections,
    int32_t                  section_count,
    uint8_t*                 out_buf,
    uint32_t                 out_cap,
    uint32_t*                out_written
);
```

- **FFM Binding & Off-Heap Staging (`HOT_LONGS` + Biomes):**
  - `gl_lca_encode_chunk_sections_direct` shall be bound as a **standard (non-`Linker.Option.critical(true)`)** FFM downcall (~5–10 ns amortized per chunk) so multi-dirty + Anti-Xray chunk encodes cannot stall JVM GC safepoints across Folia regions (`goldleaf-ADR-028`).
  - Because JDK 25 FFM forbids `.address()` on heap `MemorySegment`s, `HOT_MUTABLE` sections passing through `GL_WIRE_SEC_HOT_LONGS` copy their `SimpleBitStorage#getRaw()` longs and palette runtime IDs into a reusable per-worker off-heap staging buffer (`NativeOffHeapAllocator`) before the single FFM call (alternatively, `HOT_MUTABLE` sections may encode directly via Java `PalettedContainer#write`). Biome container bytes (`1–64 B`/section) are similarly written into a reusable per-worker off-heap direct biome scratch slice (`biome_bytes_ptr`) right before the FFM call.
- **Output Buffer Strategy (Single-Pass Scratch -> Exact-Sized Pooled Direct `ByteBuf`):**
  - Each worker thread retains a reusable off-heap direct output scratch segment (`256 KiB` initial via `NativeOffHeapAllocator`, dynamically resized for `> 32`-section custom datapack worlds up to `128` sections). After `gl_lca_encode_chunk_sections_direct` returns `out_written`, the worker allocates an **exact-sized** pooled direct Netty `ByteBuf` (`allocator.directBuffer(outWritten)`) and performs one native `MemorySegment.copy` (`< 1 us`). This avoids Pass-1 rescans while preventing `4x–8x` Netty direct-pool RSS bloat in `CompressedWireSliceCache` and slow-client queues.
  - If `gl_lca_encode_chunk_sections_direct` returns `GL_ERR_OUTPUT_TOO_SMALL`, the worker resizes its reusable scratch once to the exact worst-case bound (`section_count * 8192 + biomeTotal`) and retries; any second error or `GL_ERR_CORRUPT` fails closed to Java Tier-0 (`S-004`).
- **Fast Paths & Anti-Xray Parity Inside `gl_lca_encode_chunk_sections_direct`:**
  1. `UNIFORM` (`mode == 0`) or clean single-entry section (`pal_len == 1`, `antixray_mode == 0`, `dirty_entries == NULL` across any non-`UNIFORM` mode): writes `non_empty_count`, `fluid_count`, `0` bits-per-entry (`SingleValuePalette`), `VarInt(uniform_state_id or palette_ids[0])`, zero longs, `biome_bytes` (`~10 B`, `< 15 ns`, matching `GoldLeafOffHeapBlockSectionBacking#writeCleanWireWithPresets`, `S-001`).
  2. Clean `4`-bit `FLAT_BITPACK` (`pal_len` in `2..16`, `antixray_mode == 0`, `dirty_entries == NULL`) and clean `8`-bit `FLAT_BITPACK` with `pal_len` in `129..256` (`wireBits == 8`, `antixray_mode == 0`, `dirty_entries == NULL`): writes header + `VarInt` palette, then streams little-endian `uint64_t` words (`256` words for 4-bit; `512` words for 8-bit) from `ActiveSlab` through `AVX2` `vpshufb` / `AVX-512` / `NEON` `vrev64` `bswap64` directly into `out_buf` (**zero unpack**, `~80–140 ns/section`). Ordinals are guaranteed `< pal_len` via activation-time validation or SIMD max-ordinal clamp (`S-001`, `S-004`).
  3. Clean `1`/`2`-bit `FLAT_BITPACK` (`pal_len >= 2`: `2` for 1-bit, `2..4` for 2-bit; `antixray_mode == 0`, `dirty_entries == NULL`): SIMD bit-spreads `1->4` / `2->4` nibbles + `bswap64` directly into `out_buf` (**zero `int[4096]` unpack**).
  4. Other `8`-bit `FLAT_BITPACK` (`pal_len` in `2..128`), non-power-of-two `flatBits` (`3, 5..7, 9..12`, or fail closed to Java Tier-0), `DELTA_ROARING`, `HOT_LONGS`, dirty sections, or Anti-Xray Mode `1`/`2`: unpacks into stack L1 scratch (`8 KiB` / `16 KiB`), merges `dirty_entries`, executes in-L1 Anti-Xray Mode `1`/`2` using `octree_mask64` and `ax_border_halo_ptr` (matching Paper 6-face neighbor opacity when `GL_WIRE_AX_FLAG_USE_BORDER_HALO_192` is set, or `GL_WIRE_AX_FLAG_ASSUME_BOUNDARY_OPAQUE` otherwise), deduplicates indirect palette (`<= 256`, collapsing to `SingleValuePalette` if distinct count `== 1`) or falls back to global `global_bits` palette, and SIMD-packs big-endian MC `26.3` longs into `out_buf`.

#### 3.4 Direct-to-Direct `libdeflate` Entry Points (`goldleaf_native.h` & `GoldLeafNativeBridge`)

`gl_deflate_compress` and `gl_deflate_decompress` already accept raw `const uint8_t* src` and `uint8_t* dst` pointers in C11 (`goldleaf_native.h` lines `504–518`). `GoldLeafNativeBridge` shall expose zero-copy `MemorySegment` overloads (`deflateCompressDirect(MemorySegment src, int srcLen, MemorySegment dst, int dstCap, int level)` and `deflateDecompressDirect(...)`) that pass Netty direct `ByteBuf#memoryAddress()` / `MemorySegment.ofAddress(...)` directly to `libdeflate` — eliminating all four intermediate heap/scratch copies in `CompressedWireSliceCache` and `QuicksilverChunkRefSender`, and replacing the JDK heap `Deflater` fallback in `CompressionEncoder` when `compressor == null`.

---

### 4. `ClientboundLevelChunkPacketData` Direct `ByteBuf` Lifecycle & Plugin Compatibility (`S-002`)

1. **Ownership Contract & `STREAM_CODEC` (`0026`, `0018`, `0044` Patches):**
   - `ClientboundLevelChunkPacketData` gains `private volatile @Nullable ByteBuf directBuffer` and `private final AtomicBoolean directReleased = new AtomicBoolean(false)` alongside existing `private volatile byte @Nullable [] buffer`.
   - `completeDeferredDirectBuffer(ByteBuf directSlice)` and direct factories (`createFromEncodedSections`, `createFromDirectEncoded` used by `DirectLcaVisualStreamer`) store a caller-owned retained direct `ByteBuf` (`refCnt >= 1`) and mark the packet ready.
   - MC `26.3`'s `ClientboundLevelChunkPacketData.STREAM_CODEC` (currently `StreamCodec.composite(..., ByteBufCodecs.byteArray(TWO_MEGABYTES), p -> p.buffer, ...)`) shall be replaced with a custom `StreamCodec<RegistryFriendlyByteBuf, ClientboundLevelChunkPacketData>` that enforces the exact `TWO_MEGABYTES` wire limit and performs direct-to-direct `output.writeVarInt(len)` + `output.writeBytes(direct, direct.readerIndex(), len)` when `directBuffer != null`.
   - **`0018` `PacketTooLarge` Retry (`withoutBlockEntities()`) & `PacketEncoder`-Scoped Release (`S-002`):** `STREAM_CODEC` encoding copies `directBuffer` into Netty's outbound frame buffer (`output.writeBytes(...)`) and shall **not** release `directBuffer` until `PacketEncoder` completes cleanly without throwing `PacketTooLarge`, so that if `PacketTooLarge` triggers `withoutBlockEntities()`, the replacement packet can safely `retain()` / transfer `directBuffer` ownership without use-after-free or `IllegalReferenceCountException`. Once `PacketEncoder` finishes encoding successfully, `directBuffer` is never read by Netty again and shall be released immediately via `releaseDirectBuffer()` rather than remaining pinned until TCP socket flush completes (avoiding doubled direct-memory residency under slow-client backpressure). Queued unsent packets are deterministically released on `Connection` queue purge on channel close/disconnect (`0024` / `0042` / `0046`), packet drop handlers, and `DefaultOffTickChunkPacketController` deferred-packet snapshot release. An `AtomicBoolean` prevents double-release; an optional debug/test `Cleaner` leak-counter increments on any GC-reclaimed unreleased direct buffer and is asserted `== 0` in Gate 3A tests.
   - **Multi-Viewer Fan-Out (`CompressedWireSliceCache`):** `CacheEntry` stores a pooled direct `ByteBuf` for uncompressed section wire bytes alongside its pooled direct `ByteBuf compressedZlib`, issuing `retainedSlice()` to each viewer with zero `byte[]` copies.
2. **Legacy Plugin Compatibility (`getReadBuffer()` Zero-Leak Contract):**
   - Because vanilla and third-party plugin callers of `getReadBuffer()` expect a heap-backed `FriendlyByteBuf` (`Unpooled.wrappedBuffer(this.buffer)`) and **never call `.release()`**, `getReadBuffer()` shall delegate to `materializeHeapBufferIfNeeded()` and return `Unpooled.wrappedBuffer(this.buffer)` (never returning an unreleased `directBuffer.retainedSlice()`). `materializeHeapBufferIfNeeded()` lazily copies `directBuffer` into `this.buffer` once while keeping `directBuffer` lifecycle intact.
   - Operators running plugins that reflect directly on `private byte[] buffer` can keep `network.direct-chunk-wire-buffers: false` to stay on the single-pass C11 encoder -> `byte[]` path (which still retains all `Workstream B` and single-pass C11 wins with zero reflection risk).

---

### 5. Affected Classes & Module Scope

All production modifications remain strictly within `:GoldLeaf:folia-server` (zero changes to `api/anvil-api` on-disk `.lca` format):

- **Native C11 (`GoldLeaf/folia-server/native/`):** `goldleaf_native.h` (ABI `1u -> 2u`, `GlLiveSectionDesc`, `GlWireSectionDesc`), `goldleaf_native_core.c`, `goldleaf_native_avx2.c`, `goldleaf_native_avx512.c`, `goldleaf_native_neon.c`, native `ASan`/`UBSan`/`LSan` test suite (`GoldLeaf/folia-server/native/goldleaf_native_test.c`).
- **Workstream B — Unified Storage, QSBR Reclamation, Worldgen & Native Compute (`dev.leafcraft.goldleaf.nativeaccel`, `storage`, `threading`, `worldgen`, `compute`, `minecraft-patches/features/`):** `QsbrReclaimer`, `NativeOffHeapAllocator`, `GoldLeafOffHeapBlockSectionBacking`, `GoldLeafActivePinnedArena`, `LcaNativeChunkDescriptor`, `GoldLeafSectionLifecycleManager`, `LcaDirectSectionSerializer`, `CompactSectionWritebackApplier`, `CompactSurfaceWritebackApplier`, `CompactVanillaSurfaceWritebackApplier`, `RegionReadOnlyFanOut`, `SectionVoxelTileArena`, `ParallelMobEngineCoordinator`, `ParallelPathfindingCoordinator`, `EntityComputeSlab`, `AutosaveLcaPackCoordinator`, `LcaSectionPackKernel`; Layer 1 patch `0033` (`TickRegionScheduler` `enterOnline()` / `exitToQuiescent()` hook alongside `TickThreadScratchPool#onTickEnd()`); retire live-chunk use of `GoldLeafFlatBlockSectionBacking`, `GoldLeafDirectBlockSectionBacking`, and `WaveChunkArena` (restricting `GoldLeafBlockSectionBacking` to cold-cache SPI only).
- **Workstream A — Native Bridge, Network & Layer 1 Patches (`dev.leafcraft.goldleaf.nativeaccel`, `network`, `config`, `minecraft-patches/features/`):** `GoldLeafNativeBridge`, `DeferredChunkSectionCodec`, `DefaultOffTickChunkPacketController`, `CompressedWireSliceCache`, `DirectLcaVisualStreamer`, `LcaNetWireEngine`, `QuicksilverChunkRefSender`, `GpuChunkWirePipeline`, `GoldLeafConfig`; Layer 1 patches `0018` (`withoutBlockEntities`), `0024` / `0042` / `0046` (`Connection` / `CompressionEncoder` fallback / release hooks), `0026` (`ClientboundLevelChunkPacketData` custom `STREAM_CODEC` & deferred direct buffer), and `0044` (`SectionEncodeSnapshot` / `DirectLcaVisualStreamer`).

---

### 6. Pre-Implementation Modeling Gate, Staged Delivery & `SCORECARD.md` Measurement

#### 6.0 Pre-Implementation Formal & Quantitative Modeling Gate (Before `Proposed -> Accepted`)

Before starting Milestone 1 implementation, lock the protocol and two remaining design forks with explicit models:

1. **Formal Concurrency Model (TLA+ / Promela / JCStress) — 5 Mandatory Properties:**
   - **No-UAF (`S-002`):** No retired `NativeBlock` returns to `SegmentPool` while any `ReaderSlot` or `EpochPinCounter` that observed its pointer before `Store1` remains active.
   - **`frozenEpoch` Snapshot Immutability:** No in-place mutation occurs on an `OffHeapDirtyOverlay` while any `ChunkWireLease` holding its `EpochPinCounter` is unreleased (enforcing `safeEpoch <= currentBucket.epoch`).
   - **Weak-Memory (`StoreLoad`) Duality:** Model buffered stores across Writer (`Store1 -> LoadG`), Reclaimer (`offer(nextBucket) -> globalEpoch -> currentBucket -> sentinel release -> scan`), and Reader (`slot.epoch -> LoadA`) under TSO and ARM64 semantics.
   - **Re-Entrancy & Ad-Hoc Registration:** Verify concurrent cold `ReaderSlot` publication into `volatile ReaderSlot[]` racing `tryAdvanceEpoch()`, plus nested `enterOnline()` / `exitToQuiescent()` (`depth` tracking).
   - **Liveness / Bounded Garbage:** Under bounded async lease duration, parked `TickThread`s, and `Cleaner`/ephemeral-thread retirements, verify retired queue depth converges to `0`.
2. **Resolved Quantitative Design Forks (Locked Before Milestone 1):**
   - **Fork 1 — Hash-Overlay Recycle Hygiene (Resolved -> Hybrid Zeroing):** Use **hybrid zeroing** (`count = 0` for unzeroed `64 B` linear overlays; `~4–8 ns` `block.segment().fill((byte) 0)` only on rare `8 -> 32` hash spill/rehash). Reject 7-bit generation tagging (ASID) to avoid bloating `GlLiveSectionDesc` / `GlWireSectionDesc` and taxing every hot Java/C11 hash probe.
   - **Fork 2 — Wire-Only `NativeVoxelAuxHolder` RSS (Resolved -> Per-Worker Scratch Staging):** Copy `pal_len * 4 B` (`16–64 B`) into per-worker off-heap scratch whenever `nativeVoxelAux == null` (`0 B` persistent off-heap RSS on visual-only sections that never run C11 mob compute), preserving the `SCORECARD.md` Metric 4 `MiB / player` slope instead of eagerly allocating `~64 MiB` across `20,000` chunks.

#### 6.1 Staged Delivery Milestones & Verification Gates

1. **Milestone 1 — Workstream B: `QsbrReclaimer`, Single-Source `OffHeapDirtyOverlay`, `GlLiveSectionDesc` ABI v2 Unification & Live Backing Retirement (`ZCR-01`, `ZCR-02`, `ZCR-03`, `ZCR-08`):**
   - Implement `QsbrReclaimer` (padded `ReaderSlot` registry with serialized cold-path publication, `int depth` re-entrancy & weak-ref dead-thread pruning, allocation-free `EpochPinCounter` async lease queue, serialized `tryAdvanceEpoch()` with mandatory `globalEpoch -> currentBucket` order and `safeEpoch <= currentBucket.epoch` cap, shared drainable retire queues gated by `retiredPendingCount > 0`, `5_000 ms` stalled-lease watchdog, and `TickRegionScheduler` `exitToQuiescent()`-before-advance / `RegionReadOnlyFanOut` quiescent-state hooks); bump `GOLDLEAF_NATIVE_ABI_VERSION` (`1u -> 2u`); audit `LevelChunkSection` single-writer confinement (`F-001`); replace dual heap `DirtyOverlay` + `NativeVoxelAuxHolder.dirtyMirrorBlock` with 8-byte pooled `OffHeapDirtyOverlay` (`SegmentPool` with recycled-block hygiene + lock-free single-writer mutations + epoch-gated `frozenEpoch` CoW + strict QSBR retirement for both `OffHeapDirtyOverlay` and `NativeVoxelAuxHolder.paletteFlagLut` + indirect-holder `Cleaner` safety net); retire 19-bit `STATE_ID_MASK`; extend `NativeVoxelAuxHolder` with compact `pal_len * 4 B` `palette_runtime_ids` (or per-worker wire staging per Fork 2); update `GlLiveSectionDesc` and all C11 callers (`ParallelMobEngineCoordinator`, `ParallelPathfindingCoordinator`, `SectionVoxelTileArena`, `EntityComputeSlab` / `gl_entity_slab_eval_k1k2k3_range`); and migrate `GoldLeafOffHeapBlockSectionBacking#compactDirtyOffThread()`, `CompactSectionWritebackApplier`, `CompactSurfaceWritebackApplier`, `CompactVanillaSurfaceWritebackApplier`, `LcaDirectSectionSerializer`, `LcaNetWireEngine`, and `GoldLeafSectionLifecycleManager` onto `ActiveSlab`-backed `GoldLeafOffHeapBlockSectionBacking` (retiring `GoldLeafFlatBlockSectionBacking`, `GoldLeafDirectBlockSectionBacking`, and `WaveChunkArena` from live chunks).
   - **Gate 1A:** JUnit 5 concurrency & reclamation tests (`QsbrReclaimerTest`, `OffHeapDirtyOverlayQsbrTest`, `ActiveSlabUnifiedResidencyTest`) + native `ASan`/`UBSan`/`LSan` test suite (`goldleaf_native_test.c`) verifying: (i) zero UAF/ABA/data races under concurrent region-thread mutations, table growth (`8 -> 32 -> 64`), multi-worker synchronous QSBR reads, nested `enterOnline()` / `exitToQuiescent()`, concurrent cold ad-hoc reader registration, and delayed cross-thread queued async leases (`EpochPinCounter`); (ii) parked/offline `TickThread`s, exited ad-hoc threads, and `Cleaner`/idle-thread retirements never stall epoch advancement or strand retired blocks; (iii) `frozenEpoch < cachedSafeEpoch` restores in-place mutability with zero unnecessary post-lease CoW copies while active async leases pinned at `currentBucket.epoch` observe exact point-in-time snapshots; (iv) recycled `SegmentPool` blocks never leak phantom dirty overrides across linear or hash overlays (`S-001`); (v) exact `NativeOffHeapAllocator.liveAllocatedBytes()` return to baseline on unload, `HOT_MUTABLE` promotion, compaction, GC (including post-growth indirect `Cleaner`), and shutdown (`S-002`); (vi) bit-exact `gl_sample_live_desc_batch` and `gl_entity_slab_eval_k1k2k3_range` parity across linear and Fibonacci-hashed dirty overlays + `> 19`-bit state IDs; and (vii) fail-closed ABI v1 mismatch rejection (`S-004`).
2. **Milestone 2 — Workstream A Core: Single-Pass C11 Wire Encoder & Direct `libdeflate` (`ZCR-04`, `ZCR-05`, `ZCR-06`, `ZCR-08`):**
   - Implement `gl_lca_encode_chunk_sections_direct` (`scalar` + `AVX2` + `AVX-512` + `NEON`, non-`critical(true)` FFM binding, dynamic `section_count` up to `128`, exact-sized copy from reusable off-heap worker scratch to pooled direct `ByteBuf`) and `GoldLeafNativeBridge#deflateCompressDirect` / `deflateDecompressDirect`; introduce zero-allocation `ChunkWireLease` (with strong `SlabSliceView` ref and per-worker off-heap biome / `HOT_LONGS` staging) in `DeferredChunkSectionCodec`; route `DirectLcaVisualStreamer`, `CompressedWireSliceCache`, and `QuicksilverChunkRefSender` through the single-pass native encoder and direct `libdeflate`.
   - **Gate 2A:** Differential bit-exact wire parity suite (`NativeChunkWireParityTest`) comparing `gl_lca_encode_chunk_sections_direct` byte-for-byte against vanilla `LevelChunkSection#write` + `PalettedContainer#write` across uniform, single-entry (`pal_len == 1` -> `SingleValuePalette` `bits = 0` on `FLAT_BITPACK` and `DELTA_ROARING`), `1/2/4/8`-bit and non-power-of-two `FLAT_BITPACK`, all 4 `DELTA_ROARING` curves, dirty linear/hash overlays, `> 256`-state global-palette overflow, `> 32`-section worlds, biomes, and Anti-Xray Mode `1`/`2` with 6-face border halo (`S-001`), plus `ASan`/`UBSan`/`LSan`, fail-closed `GL_ERR_*` fallback tests (`S-004`), and stratified `Gate 10` microbenchmark (`>= 1.15x` throughput speedup vs. current 2-pass Java encoder across clean `4`-bit `FLAT_BITPACK`, clean `8`-bit `FLAT_BITPACK`, clean `DELTA_ROARING`, multi-dirty-section chunks, and mixed `HOT_MUTABLE` chunks).
3. **Milestone 3 — Layer 1 `ClientboundLevelChunkPacketData` Custom `STREAM_CODEC` Direct `ByteBuf` & Fallback Compression (`ZCR-06`, `ZCR-08`):**
   - Update patches `0026`, `0018`, `0024`/`0042`/`0046`, and `0044` with `ClientboundLevelChunkPacketData` custom `STREAM_CODEC`, refcounted `volatile @Nullable ByteBuf directBuffer`, `0018` `withoutBlockEntities()` ownership transfer, deterministic `S-002` release hooks (write completion, channel close mid-flight, packet drop, multi-viewer `CompressedWireSliceCache` fan-out), heap-backed `getReadBuffer()` compatibility, `CompressionEncoder` `compressor == null` direct `libdeflate` fallback, and `network.direct-chunk-wire-buffers` toggle.
   - **Gate 3A:** Netty `EmbeddedChannel` + disconnect-storm + `0018` `PacketTooLarge` (`withoutBlockEntities()`) retry + `DirectLcaVisualStreamer` mid-stream disconnect + `LeafFuzz` (`quit_lt1s`, `chunk_border_thrash`) leak suite asserting `directBufferLeakCount == 0` and Netty `PooledByteBufAllocator` active direct memory returns to baseline (`S-002`), plus legacy `getReadBuffer()` (without caller `.release()`) plugin-compat parity.
4. **Milestone 4 — OpenCL `1.2` Batched GPU Wire & Off-Heap Autosave Unification + `SCORECARD.md` Slope Proof (`ZCR-07`):**
   - Update `DefaultOffTickChunkPacketController#isChunkGpuWireEligible` / `#tryBuildGpuWireSections` and `GpuChunkWirePipeline` (driving `gpuWireRejectColdCount == 0` for eligible clean `FLAT_BITPACK` off-heap sections via off-heap `ActiveSlab` -> contiguous `DMA_POOL` -> 1 batched `clEnqueueWriteBuffer` per wave on discrete GPUs / zero-copy on unified iGPUs) and `LcaSectionPackKernel` / `AutosaveLcaPackCoordinator` (eliminating `byte[4096]` heap snapshots).
   - **Gate 4A:** Wire automated `vd=10/16/24` `/proc/<pid>/smaps_rollup` **`PSS` marginal `MiB / player` slope** fields into the `m6-scorecard-v1` schema alongside existing resting `PSS` measurements (`0 -> N` spread-out players, identical world seed), run flight streaming GC allocation-rate (`MiB/s`) and chunk-send throughput (`chunks/s`) A/B vs. pre-`ADR-045` baseline and Stock Folia, promote `SCORECARD.md` Metric 4 from `PARTIAL` to `PASS`, and qualify `network.direct-chunk-wire-buffers` for default-on promotion.

---

## Invariants & Prohibitions

- **GOAL-GL-045-1 (Unified Off-Heap `ActiveSlab` Residency & `QsbrReclaimer`):** All live non-uniform, non-`HOT_MUTABLE` sections unify on `GoldLeafOffHeapBlockSectionBacking` + `ActiveSlab` with 8-byte `uint64_t` `OffHeapDirtyOverlay` reclaimed lock-free via `QsbrReclaimer` (`enterOnline`, `exitToQuiescent`, `pinAsyncLease`, `releaseAsyncLease`, `tryAdvanceEpoch`) and Layer 1 `TickThreadQuiescentSpi` (`0054`).
- **GOAL-GL-045-2 (Single-Pass Native Wire Pipeline & Direct `ByteBuf` Lifecycle):** `DeferredChunkSectionCodec`, `DirectLcaVisualStreamer`, and `CompressedWireSliceCache` route through zero-allocation `ChunkWireLease`, single-pass non-critical FFM `gl_lca_encode_chunk_sections_direct`, and direct `libdeflate`, with `network.direct-chunk-wire-buffers = true` (`0056`, opt-out `false` for reflection-based plugins) guarded against `S-002` leaks.
- **GOAL-GL-045-3 (Mandatory ABI Contract & Batched GPU/Autosave Off-Heap Paths):** `GOLDLEAF_NATIVE_ABI_VERSION` stays synchronized across `goldleaf_native.h` and `GoldLeafNativeBridge` (`1u -> 2u` under `ADR-045`, subsequently `2u -> 3u` under `goldleaf-ADR-049` `TICKLESS-07` for `NativeComputeRing`); `AutosaveLcaPackCoordinator` and `LcaSectionPackKernel` consume pinned off-heap slabs directly.
- **PROHIBIT-GL-045-1 (No Reintroduction of Retired Duplicate Mode A Backings or Packers):** Never reintroduce retired `GoldLeafOffHeapModeABlockSectionBacking`, `GoldLeafModeABlockSectionBacking`, `LcaModeAPackKernel`, or `AutosaveLcaModeAPackCoordinator` classes into `:GoldLeaf:folia-server` production sources. [forbid-symbol: GoldLeafOffHeapModeABlockSectionBacking in GoldLeaf/folia-server/src/main/java/**] [forbid-symbol: GoldLeafModeABlockSectionBacking in GoldLeaf/folia-server/src/main/java/**] [forbid-symbol: LcaModeAPackKernel in GoldLeaf/folia-server/src/main/java/**] [forbid-symbol: AutosaveLcaModeAPackCoordinator in GoldLeaf/folia-server/src/main/java/**]
- **PROHIBIT-GL-045-2 (No 19-Bit `STATE_ID_MASK` Truncation in Unified Off-Heap Backing):** `GoldLeafOffHeapBlockSectionBacking` shall store full signed `int32` runtime state IDs in `OffHeapDirtyOverlay` and never reintroduce the 19-bit `STATE_ID_MASK` constant on live dirty-overlay lookups. [forbid-symbol: STATE_ID_MASK in GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapBlockSectionBacking.java]

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/**"
  - "GoldLeaf/folia-server/native/**"
  - "GoldLeaf/folia-server/minecraft-patches/features/**"
require:
  - symbol: "QsbrReclaimer#enterOnline() -> void"
  - symbol: "QsbrReclaimer#exitToQuiescent() -> void"
  - symbol: "QsbrReclaimer#pinAsyncLease"
  - symbol: "QsbrReclaimer#releaseAsyncLease"
  - symbol: "QsbrReclaimer#tryAdvanceEpoch() -> void"
  - symbol: "ChunkWireLease#release() -> void"
  - symbol: "ChunkWireLease#unwindAll"
  - symbol: "GoldLeafOffHeapBlockSectionBacking#tryActivateFromOffHeap"
  - symbol: "GoldLeafOffHeapBlockSectionBacking#fromDiskOffHeapSlice"
  - symbol: "GoldLeaf/folia-server/native/goldleaf_native.h#GOLDLEAF_NATIVE_ABI_VERSION"
  - symbol: "GoldLeaf/folia-server/native/goldleaf_native.h#gl_lca_encode_chunk_sections_direct"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0051-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#TickThreadQuiescentSpi"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0051-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#directBuffer"
  - test_binding:
      goal: "GOAL-GL-045-1"
      tests: ["QsbrReclaimerTest", "OffHeapDirtyOverlayQsbrTest", "ActiveSlabUnifiedResidencyTest", "NativeChunkWireParityTest", "DirectChunkWireLifecycleTest"]
forbid:
  - call:
      in: "GoldLeaf/folia-server/src/main/java/**"
      target: "*#GoldLeafOffHeapModeABlockSectionBacking"
  - call:
      in: "GoldLeaf/folia-server/src/main/java/**"
      target: "*#GoldLeafModeABlockSectionBacking"
  - call:
      in: "GoldLeaf/folia-server/src/main/java/**"
      target: "*#LcaModeAPackKernel"
  - call:
      in: "GoldLeaf/folia-server/src/main/java/**"
      target: "*#AutosaveLcaModeAPackCoordinator"
  - call:
      in: "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapBlockSectionBacking.java"
      target: "*#STATE_ID_MASK"
```

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Pinning All Live Chunk `ActiveSlab`s in `CL_MEM_ALLOC_HOST_PTR`** | Non-pageable PCIe pinned memory is OS-constrained (`DEFAULT_MAX_PINNED_BYTES = 512 MiB`); pinning a `20,000+`-chunk world would starve the host OS kernel. Keeping one identical off-heap binary layout across pinned (`CL_MEM_ALLOC_HOST_PTR`) and unpinned (`NativeOffHeapAllocator.NativeBlock`) slab tiers delivers full zero-copy unification without OS memory exhaustion. |
| **Passing Persistently Mapped `ActiveSlab` `cl_mem` Handles Directly to Discrete-GPU OpenCL `1.2` Kernels** | Violates the OpenCL `1.2` memory coherency contract while `clEnqueueMapBuffer` remains active for CPU readers, risking silent stale reads or driver faults on discrete PCIe GPUs. Copying eligible `ActiveSlab` slices into a contiguous `DMA_POOL` buffer for one batched `clEnqueueWriteBuffer` per wave (and direct `cl_mem` only on unified iGPUs) stays spec-compliant and avoids both per-section queue submissions and Java `long[256]` copies. |
| **`synchronized(this)` + Per-Section `AtomicInteger refCnt` on `OffHeapDirtyOverlay`** | With biased locking removed in JDK 25, every uncontended `synchronized(this)` still pays an atomic CAS on `setByIndex()`, chunk sends pay up to `24` monitor entries + `48` `refCnt` atomic RMWs per chunk, and per-section reference counting still fails to protect unpinned concurrent readers (`getByIndex`, `packLightVoxels`, Starlight) during table growth without an epoch barrier. Hybrid QSBR (`QsbrReclaimer`) eliminates both tick-thread locks and per-section `refCnt` cache-line bouncing while covering every reader class uniformly. |
| **Pure Thread-Only QSBR Without Chunk-Level Async Epoch Pinning (`EpochPinCounter`)** | `ChunkWireLease`, `GpuChunkWirePipeline.AsyncBatcher`, and `AutosaveLcaPackCoordinator` enqueue leases across threads; if all worker threads pass quiescent states before dequeuing a queued lease, pure thread-only QSBR would prematurely recycle the retired `NativeBlock` into `SegmentPool` (`S-002` UAF). Pairing thread QSBR with one allocation-free chunk-level `EpochPinCounter` pin closes cross-thread queued lease UAF while preserving zero-lock, zero-`refCnt` reads. |
| **Keeping 32-Bit `DirtyOverlay` Entries and Computing `GL_VOXEL_*` Flags On-Demand in C11** | Requires shipping a `~30,000+`-entry global `BlockState -> flags4` LUT into every C11 kernel and fails whenever Minecraft's block-state registry grows past `19` bits (`524,288` states). An 8-byte `uint64_t` entry (`64 B` for 8 slots) is naturally aligned, future-proofs `runtime_state_id` to `int32`, and carries `voxel_flags4`, `light_hint8`, and `cond_opaque1` inline. |
| **Retaining 2-Pass `serializedSize()` + `writeTo()` Inside C11** | Forces two full voxel walks on every dirty or `DELTA_ROARING` section solely to size a heap `byte[]`. Single-pass encoding into a reusable off-heap worker scratch segment followed by an exact-sized copy into a pooled direct `ByteBuf` eliminates Pass 1 completely, halves memory bandwidth on dirty chunks, and avoids `4x–8x` direct-pool over-allocation bloat. |
| **Merging Starlight Light Nibbles (`LcaNativeChunkDescriptor.lightHolder`) Into `16 MiB` Voxel `ActiveSlab`s** | Light layers have different mutation and lifetime patterns than cold voxel slabs; co-locating them risks pinning otherwise-evictable voxel slabs and increasing slab defragmentation churn. Keeping `lightHolder` off-heap in its own allocation class (or a future dedicated light slab pool) avoids lifetime coupling. |
| **Moving `HOT_MUTABLE` Sections Off-Heap** | High-frequency single-block mutation bursts (WorldEdit, explosions, redstone) incur higher per-write overhead across off-heap/FFM boundaries than Mojang's `PalettedContainer`. Preserving the 4-state hysteresis boundary keeps peak mutation latency unchanged. |

---

## Consequences

- **Positive:**
  - Collapses four fragmented cold section representations (`GoldLeafOffHeapBlockSectionBacking`, `GoldLeafFlatBlockSectionBacking`, `GoldLeafDirectBlockSectionBacking`, `WaveChunkArena`) and two synchronized dirty overlays (`DirtyOverlay` + `dirtyMirrorBlock`) into **one canonical off-heap residence** shared identically by Java gameplay, C11 voxel/mob compute, disk `.lca` I/O, GPU wire DMA, and single-pass C11 wire encoding.
  - Eliminates `synchronized(this)` monitor overhead on `setByIndex()` / `getAndSet()` / `applyMappedOreBatch()` and eliminates per-section `AtomicInteger refCnt` cache-line bouncing via `QsbrReclaimer`, providing uniform `S-002` zero-UAF / zero-ABA protection across synchronous off-tick readers (Starlight, `RegionReadOnlyFanOut`, plugins) and cross-thread queued leases (`ChunkWireLease`, GPU wire, autosave) while `frozenEpoch < cachedSafeEpoch` avoids stale post-lease CoW copies.
  - Eliminates per-chunk `snapshotCopy()` + `Cleaner` registrations, per-section `PalettedContainer<Holder<Biome>>` allocations, Pass-1 `serializedSize()` double-unpacks, per-chunk `byte[]` wire allocations, and the 4-copy `libdeflate` heap ping-pong — directly cutting Young-Gen GC allocation rate (`MiB/s`) and per-chunk CPU encode latency during player flight and login bursts.
  - Eliminates `gpuWireRejectColdCount` for off-heap sections and removes `byte[4096]` heap staging copies during `.lca` autosave compaction.
  - Delivers the controlled `/proc/<pid>/smaps_rollup` `PSS` marginal `MiB / player` slope proof required to promote `SCORECARD.md` Metric 4 from `PARTIAL` to `PASS`.
- **Negative / Trade-offs:**
  - Increases native C11 code surface (`gl_lca_encode_chunk_sections_direct` across `scalar`, `AVX2`, `AVX-512`, and `NEON`) and mandates an ABI version bump (`1u -> 2u`) plus strict `ASan`/`UBSan`/`LSan` and MC `26.3` differential wire parity CI gates whenever section wire encoding changes (`goldleaf-ADR-028`).
  - Introduces explicit Netty `ByteBuf` refcount ownership and custom `STREAM_CODEC` handling inside `ClientboundLevelChunkPacketData` (`0026` / `0018` patches), which demands disciplined `S-002` disconnect/cancellation/`PacketTooLarge` testing and an opt-in rollback flag (`network.direct-chunk-wire-buffers`) to protect against third-party plugins reflecting on `private byte[] buffer`.
  - QSBR defers returning retired `64–256 B` overlay blocks to `SegmentPool` until one grace period (plus any active async lease window, typically `< 1 ms`) elapses, requiring disciplined `enterOnline()` / `exitToQuiescent()` bracketing on registered pools (so parked workers never stall reclamation), bounded per-tick retire draining, and the `5_000 ms` stalled-lease watchdog (`S-004`). Region-thread edits colliding within the narrow `< 1 ms` window of an in-flight async lease (`ov.frozenEpoch >= cachedSafeEpoch`) still perform one small `SegmentPool`-backed CoW clone.

---

## References

- Related ADRs:
  - `api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-mode-a-io-gather-write-and-prioritized-dictionaries.md`
  - `api/anvil-api/docs/adr/anvil-api-ADR-008-single-authoritative-on-disk-lca-format.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-046-region-local-extension-slots-tick-phase-bus-and-simulation-only-regionizer.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-047-two-axis-player-working-set-pager-and-refault-distance-ghost-policy.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-048-section-folio-unification-and-coarse-spawner-worldgen-driver-boundaries.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-049-tickless-entity-scheduling-and-unified-io-uring-native-compute-ring.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md`
- Verified Source Seams & Benchmarks:
  - `GoldLeaf/folia-server/native/goldleaf_native.h` (`GOLDLEAF_NATIVE_ABI_VERSION`, `GlLiveSectionDesc`, `GlDeltaRoaringAuxHeader`, `gl_deflate_compress`)
  - `GoldLeaf/folia-server/native/goldleaf_native_test.c`
  - `GoldLeaf/folia-server/native/goldleaf_opencl.c` (`nativeAllocPinnedSlab`, `nativeDeviceIsUnifiedMemory`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapBlockSectionBacking.java` (`DirtyOverlay`, `NativeVoxelAuxHolder`, `tryPinForGatherWrite`, `packLightVoxels`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafFlatBlockSectionBacking.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafDirectBlockSectionBacking.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafBlockSectionBacking.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/WaveChunkArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaNativeChunkDescriptor.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafSectionLifecycleManager.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaDirectSectionSerializer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/AutosaveLcaPackCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/CompactSectionWritebackApplier.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/CompactSurfaceWritebackApplier.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/CompactVanillaSurfaceWritebackApplier.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/NativeOffHeapAllocator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/GoldLeafNativeBridge.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DeferredChunkSectionCodec.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DefaultOffTickChunkPacketController.java` (`isChunkGpuWireEligible`, `tryBuildGpuWireSections`, `gpuWireRejectColdCount`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/CompressedWireSliceCache.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DirectLcaVisualStreamer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/LcaNetWireEngine.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/QuicksilverChunkRefSender.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GpuChunkWirePipeline.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/LcaSectionPackKernel.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/ParallelMobEngineCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/ParallelPathfindingCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/SectionVoxelTileArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntityComputeSlab.java` (`gl_entity_slab_eval_k1k2k3_range`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/threading/RegionReadOnlyFanOut.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/threadedregions/spi/TickThreadScratchPool.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java` (`GoldLeafConfig.Network`)
  - `GoldLeaf/folia-server/minecraft-patches/features/0018-Chunk-and-entity-packet-too-large-fallbacks.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0024-GoldLeaf-region-threading-networking-NBT-and-telemet.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0026-GoldLeaf-off-tick-chunk-packet-encoding-mass-explosi.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0033-Paper-Layer-1-TickThread-scratch-pools-lazy-entity-c.patch` (`TickRegionScheduler` `onTickEnd()` quiescent seam)
  - `GoldLeaf/folia-server/minecraft-patches/features/0042-Paper-Layer-1-zero-lambda-Connection-hot-loop-allocs.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0044-GoldLeaf-Sparse-LcaNativeChunk-residency-direct-LCA-.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0046-GoldLeaf-Milestones-3-6-worldgen-tight-heap-backpres.patch`
  - `GoldLeaf/docs/testing/SCORECARD.md` (Metric 4 — Resting `PSS` & Marginal `MiB / player`)
- Foundational Systems Literature & External Libraries:
  - T. E. Hart, P. E. McKenney, A. D. Brown, & J. Walpole, *"Performance of Memory Reclamation for Lockless Synchronization,"* *Journal of Parallel and Distributed Computing (JPDC)*, 67(12):1270–1285, 2007, [DOI: 10.1016/j.jpdc.2007.04.010](https://doi.org/10.1016/j.jpdc.2007.04.010) (QSBR & EBR reclamation bounds).
  - P. E. McKenney & J. D. Slingwine, *"Read-Copy Update: Using Execution History to Solve Concurrency Problems,"* *Parallel and Distributed Computing and Systems (PDCS)*, pp. 509–518, Oct. 1998 ([Linux Kernel RCU Bibliography](https://www.kernel.org/doc/Documentation/RCU/RTFP.txt)).
  - E. Biggers, [`ebiggers/libdeflate`](https://github.com/ebiggers/libdeflate) (MIT; runtime-loaded native whole-buffer DEFLATE/zlib compression).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).

---

## Amendment — Bounded Off-Tick QSBR Reclamation Under Background Worldgen Bursts (2026-12-13)

- **Empirical Trigger (`bamboo` Chunky 10k NMT + `/proc/<pid>/smaps` + `2× GC.run` histogram):** Under `goldleaf-gpu` pregen (`~2,200 cps`), GPU terrain writeback activates generated sections directly as `GoldLeafOffHeapBlockSectionBacking` (`ZCR-01`), causing `FEATURES` block writes on Moonrise chunk workers to resize `OffHeapDirtyOverlay` and retire `NativeOffHeapAllocator.NativeBlock`s at `~100,000 blocks/s`. Because `TickThreadQuiescentSpi#exitToQuiescentAndReclaim()` bounded draining to `DEFAULT_DRAIN_BUDGET = 64` blocks/tick (`1,280 blocks/s` for 1 region), `973,921` of `1,003,810` live `NativeBlock`s (`97.0%`) accumulated in `QsbrReclaimer$RetiredBlock` queues within `10 s` (driving `VmHWM` to `16,864 MiB` vs `4,828 MiB` on `goldleaf-cpu-avx2` despite identical `~4.85 GiB` JVM NMT and only `34` live `ActiveSlab`s) and starved `DIRTY_OVERLAY_POOL` into fresh `calloc()` syscalls.
- **Architectural Refinement (`QsbrReclaimer`, `GoldLeafSectionLifecycleManager`, `ZCR-03`, `S-002`, `S-005`):**
  1. Preserve `TickThread` `DEFAULT_DRAIN_BUDGET = 64` so region-tick tail latency stays flat (`S-005`).
  2. In `QsbrReclaimer#retire`, when `RETIRED_PENDING_COUNT >= 256` on an offline background worker (`slot == null || slot.depth <= 0`), opportunistically drain up to `64` strictly eligible (`head.retireEpoch < cachedSafeEpoch()`) blocks from the worker's queue (or `SHARED_FALLBACK_RETIRE_QUEUE`) directly back into `SegmentPool`; if the queue head is still at `>= cachedSafeEpoch()` and `pending >= 512`, trigger a `1 ms` CAS-rate-limited `tryAdvanceEpoch()`.
  3. Drain the calling thread's own `ReaderSlot.retireQueue` first inside `QsbrReclaimer#drainRetired` for cache locality, and invoke `QsbrReclaimer.tryAdvanceAndDrain(8192)` inside `GoldLeafSectionLifecycleManager#runArenaMaintenancePass` immediately prior to `NativeOffHeapAllocator.maybeTrimNativeHeap(...)`.
  4. Verified by `QsbrReclaimerTest#testHighVolumeBackgroundRetirementsStayBoundedWithoutTickThreadAndHonorAsyncLease` and live `bamboo` Chunky 10k RSS parity between CPU and GPU offload.

---

## Amendment — Unified CPU `MODE_RAW_U8` & GPU `ActiveSlab` Chunk Writeback (`GOAL-GL-045-1`, 2026-12-13)

- **Architectural Gap:** GPU terrain writeback (`MODE_DELTA_ROARING` / `MODE_PACKED_4BIT`) activated generated sections directly as `GoldLeafOffHeapBlockSectionBacking` slices inside `GoldLeafActivePinnedArena.ActiveSlab`, while `NativeCpuTerrainAccelerator` (`MODE_RAW_U8`) still allocated `new long[256]` per section and hydrated heap `PalettedContainer`s via `paper$installBulk4BitSection`. Additionally, `GoldLeafOffHeapBlockSectionBacking#fromOffHeapFlatBufferToActiveSlab` checked `octreeOccupancyMask64 >= 0L`, falsely treating full 64-bit masks with bit 63 set as absent and rescanning all 4,096 voxels.
- **Decision (`CompactVanillaSurfaceWritebackApplier`, `GoldLeafOffHeapBlockSectionBacking`, `ZCR-01`, `S-001`, `S-002`, `S-004`):**
  1. Reuse `long[256]` and a `2 KiB` little-endian direct `ByteBuffer` in `CompactVanillaSurfaceWritebackApplier.ApplyScratch` and compute the exact 3D Octree-Hilbert `octreeOccupancyMask64` (`GoldLeafOffHeapBlockSectionBacking#octant6ForYzx`) inline during the single `MODE_RAW_U8` voxel pass.
  2. When `storage.lca-native-section-backing` is enabled and `localPalSize` fits `2..16` states, pack to the minimal `1/2/3/4`-bit flat representation (`512..2,048 B`), activate directly into an unpinned (`deviceIndex = -1`) `GoldLeafActivePinnedArena.ActiveSlab` via the explicit `hasOctreeOccupancyMask` overload of `fromOffHeapFlatBufferToActiveSlab`, and install via `paper$installBulkColdBacking`, failing closed to `paper$installBulk4BitSection` when disabled (`.mca`) or over off-heap budget (`S-004`).
  3. Verified by `ZeroCopyGpuDmaActivationTest#unifiedCpuRawU8WritebackActivatesTightFlatActiveSlabAcrossAllBitWidthsAndFailsClosed` and live `bamboo` Chunky 10k CPU vs. GPU RSS/throughput parity runs.

---

## Amendment — Global CAS Off-Heap Hard Ceiling & Zero-Overshoot Fail-Closed Consumers (2026-12-13)

- **Architectural Gap:** `NativeOffHeapAllocator#LIVE_ALLOCATED_BYTES` was telemetry-only and `GoldLeafActivePinnedArena#acquireFreshSlab` treated `storage.max-offheap-slab-mb` as a soft cap, permitting concurrent GPU waves (`IrOpenClTerrainAccelerator`), autosave packing (`AutosaveLcaPackCoordinator`), `GoldLeafOffHeapBlockSectionBacking` (`fromDiskOffHeapSlice`, `DIRTY_OVERLAY_POOL`, `shouldPromoteToHotMutable`), and `LcaNativeChunkDescriptor` light allocations to exceed configured off-heap bounds under sustained pressure.
- **Decision (`NativeOffHeapAllocator`, `GoldLeafActivePinnedArena`, `GoldLeafOffHeapBlockSectionBacking`, `LcaNativeChunkDescriptor`, `AutosaveLcaPackCoordinator`, `IrOpenClTerrainAccelerator`, `S-002`, `S-004`):**
  1. Unify all live `NativeBlock` allocations and external OpenCL-pinned `ActiveSlab`s under one atomic CAS ledger (`RESERVED_OFFHEAP_BYTES`) with idempotent `AutoCloseable` `ExternalReservation` tokens and strict two-phase `try/finally` rollback on pinned JNI failure (zero double-counting, zero leak on GC via `SLAB_CLEANER`).
  2. Route all budgeted slab checkouts through `GoldLeafActivePinnedArena#tryCheckoutWriterSlab` (reclaiming via rate-limited, non-reentrant `QsbrReclaimer` + `trimPooledSlabs` + `DIRTY_OVERLAY_POOL.trimIdleBytes` hooks before returning `null`), spill `OffHeapDirtyOverlay` to heap `MemorySegment.ofArray` and return `true` from `shouldPromoteToHotMutable()` under saturation even when `strictActiveLcaEnabled == true`, and fall back cleanly to heap light arrays / `OFFHEAP_BUDGET_EXHAUSTED` / CPU worldgen waves on `null`.
  3. Verified by `NativeOffHeapAllocatorAndGcFixesTest` (16-thread zero-overshoot stress + reclaim-hook re-entrancy) and `ActiveSlabUnifiedResidencyTest`.

---

## Amendment — GPU/CPU Memory-Model Parity Under Global CAS Saturation & VRAM Direct Activation (2026-12-14)

- **Empirical Trigger (`bamboo` matched-`-Xmx6848m` `N=80` mixed survival JFR + `GC.class_histogram`):** Under sustained `80p` mixed survival (`~9,700` chunks), `goldleaf-gpu` consumed `-39.8%` less CPU (`5.97c` vs `9.92c`) yet retained `+532 MiB` more live Java heap (`+327 MiB` `long[]`) than `goldleaf-cpu` due to four memory-model divergences: (1) `VramChunkTierCache` hits returned `DirectLcaLoadPayload`, which `LcaDirectSectionSerializer#tryActivateDirectProtoChunk` rejected (`heapStagingCopies=3,397`, `recalcCalls=15,633` vs CPU `0 / 0`); (2) once `LcaNativeChunkDescriptor` light blocks + `ActiveSlab`s saturated the Global CAS Off-Heap Budget, `GoldLeafOffHeapBlockSectionBacking#shouldPromoteToHotMutable()` returned `true` at `dirty == 1` (`30×–100×` heap amplification into `PalettedContainer`s while freeing `0` bytes of retired `16 MiB` slabs); (3) GPU `MODE_PACKED_4BIT` skipped `ActiveSlab` whenever `surfRemaining > 0 || oceanRemaining > 0`; and (4) `GoldLeafActivePinnedArena#tryCheckoutWriterSlab` prematurely retired `16 MiB` GPU slabs with up to `5.9 MiB` free on 64-chunk waves.
- **Decision (`LcaDirectSectionSerializer`, `GoldLeafOffHeapBlockSectionBacking`, `GoldLeafActivePinnedArena`, `CompactVanillaSurfaceWritebackApplier`, `S-001`, `S-002`, `S-004`):**
  1. Unify `LcaDirectSectionSerializer#tryActivateDirectProtoChunk` across both SSD (`DirectOffHeapLcaLoadPayload`) and VRAM (`DirectLcaLoadPayload`) via `GoldLeafOffHeapBlockSectionBacking#fromOffHeapSectionSliceToActiveSlab` (preserving `paletteVoxelCounts` and `containerOffsets` for O(K) cold construction) inside a `try/finally` `committed` lease guard so partial mid-chunk failures deterministically release all acquired `ActiveSlab` leases (`S-002`).
  2. Keep over-budget heap-spilled `OffHeapDirtyOverlay`s (`64–256 B`, `0 B` off-heap) cold in `shouldPromoteToHotMutable()` until `dirty >= effectiveThreshold` (`hotPromoteDirtyThreshold` if `> 0`, else `INITIAL_HASH_CAP = 32`) or `ov.slotCap >= 256` (`2 KiB` break-even with a 4-bit `PalettedContainer`).
  3. Allow GPU `MODE_PACKED_4BIT` to activate directly into `ActiveSlab` even when `surfRemaining > 0 || oceanRemaining > 0` by scanning pending heightmaps directly from `voxelsBuf` at `flatBits` (`1/2/3/4`-bit, zero `long[256]` allocation), and retain up to `2` partially filled writer slabs (`>= 256 KiB` free) atomically per device inside `GoldLeafActivePinnedArena#pollEligibleWriterSlab`.
  4. Verified by `ActiveSlabUnifiedResidencyTest`, `ZeroCopyGpuDmaActivationTest`, and live `bamboo` matched-`-Xmx` `N=80` + `4G`/`8G` mixed-survival benchmarks.
