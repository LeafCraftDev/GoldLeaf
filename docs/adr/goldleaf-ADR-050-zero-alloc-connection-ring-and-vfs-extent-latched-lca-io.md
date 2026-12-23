# goldleaf-ADR-050: Zero-Allocation Bounded `Connection` Packet Ring Buffer and VFS Extent-Latched `.lca` Concurrent I/O

- **Status:** Accepted (Implemented: Milestones 1 & 2, Gates 1A & 2A verified)
- **Date:** 2026-12-12
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25), `api/anvil-api` (`LcaRegionFileStorage`, `LcaRegionReader`, `LcaRegionWriter`, Java 17), `anvil-api-ADR-007`, `anvil-api-ADR-008`, `goldleaf-ADR-021`, `goldleaf-ADR-039`, `goldleaf-ADR-043`, `goldleaf-ADR-045`, `docs/dev/POTENTIAL_BUGS.md`, `S-002`, `S-004`, `S-005`.

---

## Context

Two low-level networking and storage hot paths still leave avoidable per-packet allocation churn and a verified concurrent-I/O race open:

1. **`Connection#pendingActions` Per-Packet Object Allocation (`Connection.java`, patch `0042`):**
   - `goldleaf-ADR-039` / patch `0042-Paper-Layer-1-zero-lambda-Connection-hot-loop-allocs.patch` eliminated the capturing lambdas previously allocated inside `Connection#send` (`68.9%` of tick allocations on entity-broadcast benchmarks) by introducing `PacketSendAction extends WrappedConsumer implements Runnable`.
   - However, `Connection` still allocates `new PacketSendAction(packet, listener, flush)` on every queued packet (`this.pendingActions.add(...)`) and every off-event-loop `this.channel.eventLoop().execute(...)` hop. Under `100+` players during chunk streaming (`goldleaf-ADR-045`) or high-density entity tracker waves, steady-state `PacketSendAction` churn still feeds Young-Gen GC unnecessarily.
   - High-throughput OS/JVM I/O queues (LMAX Disruptor, Linux `io_uring` submission ring) eliminate per-message queue-node allocation by using a **bounded power-of-two pre-allocated slot ring** with overflow spill only under extreme bursts.
2. **Verified Concurrent `.lca` Pregen + Readback Race (`docs/dev/POTENTIAL_BUGS.md`: `408` `MoonriseRegionFileIO` Read Failures):**
   - During the `bamboo` Chunky 10k `HEAD` benchmark (`goldleaf-gpu-1x`), GoldLeaf logged **`408` `MoonriseRegionFileIO: Failed to read chunk data ... chunk data will be lost`** errors (not GPU errors), whereas an isolated re-run succeeded with `0` errors at `2,359.3 cps`.
   - Direct source inspection of `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java` (`L1088–1168`, `L2184–2260`) exposes the exact classic OS filesystem **concurrent directory-mutation / compaction vs. `pread` race**:
     - `LcaRegionFileStorage#readChunkCompound` (`L1088–1122`) and four sibling read methods (`readRawChunkFrameWithMetadata` `L1186`, `readRawChunkFrameWithDirectMeta` `L1248`, `readDeferredChunkSlab` `L1311`, `readDirectOffHeapChunkView` `L1378`) obtain `cached = getOpenRegionIfCached(regionX, regionZ)` or `resolveReadHeader(...)` + `FileChannel ch = getOrOpenReadChannel(...)` **completely outside `regionLock(key)`** and lack a read-latch fencing concurrent eviction/compaction.
     - `LcaRegionFileStorage#readRawChunkFrame` (`L1130–1168`) similarly calls `getOpenRegionIfCached` outside `regionLock(key)` and only catches `CorruptRegionEntryException | ClosedChannelException` on the cold read-channel branch (not when `cached` itself is concurrently closed or compacted).
     - Meanwhile, `evictExcessRegions` (`L2184–2193`) -> `closeArchiveQuietlyWithCompaction` (`L2240–2260`) -> `archive.compactIfFragmented(...)`, `getOrOpenReadChannel`'s LRU eviction (`L618`), `invalidateRegionCacheState` (`L2268`), `compactOpenRegions` (`L2318`), and `close()` (`L2356`) compact, rewrite, invalidate, or close `r.<rx>.<rz>.lca` / cached `FileChannel`s while concurrent readers are mid-`pread` on the old `cached` archive or stale `CachedFileHeader` / `FileChannel` offsets!
   - Production OS filesystems (Linux XFS `i_rwsem`, Btrfs CoW extent trees) eliminate this race structurally: readers never race in-place compaction or file-descriptor closure; every `(directory lookup -> pread -> CRC verify)` executes under a **shared reader-writer extent latch (`StampedLock#readLock()`)** while writers/compactors execute **epoch-fenced CoW compaction with atomic directory-root swap under `writeLock()`**.

---

## Decision

GoldLeaf and `api/anvil-api` shall (1) replace the legacy `pendingActions` queue's per-packet `PacketSendAction` allocations with a **zero-allocation bounded per-connection MPSC packet ring buffer** (`Connection#packetRing` / `ConnectionPacketRing`), and (2) harden `LcaRegionFileStorage` / `LcaRegionReader` / `LcaRegionWriter` with **striped per-region `StampedLock` extent-snapshot latching + immutable CoW compaction**, enforcing six normative invariants (`NETVFS-01..06`).

### 1. Normative Specifications & Invariants (`NETVFS-01..06`)

1. **`NETVFS-01` (Zero-Allocation Bounded Per-Connection MPSC Packet Ring with Protocol Barriers & `isReady()` Stalling (`Connection.java`)):**
   - Each `Connection` shall own a compact power-of-two pre-allocated MPSC ring buffer (`DEFAULT_RING_CAPACITY = 256` slots; configurable via `network.connection-packet-ring-size`) storing parallel flat arrays (`Object[] payloads` holding `Packet<?>`, `Consumer<Connection>`, or `Runnable`; `ChannelFutureListener[] listeners`; `byte[] flags` encoding entry kind `KIND_PACKET | KIND_CONSUMER_BARRIER | KIND_TASK_BARRIER` plus `FLUSH` / `DIRECT_RELEASE`) with cache-line-padded `producerIndex` / `consumerIndex` counters (LMAX Disruptor / JCTools MPSC pattern).
   - **Protocol-Barrier FIFO Fidelity (`MC-308621`):** Non-packet `pendingActions` entries (`runOnceConnected(Consumer<Connection>)`, `flushChannel()`, `scheduleNettyTask`, and `sendPacketAndScheduleNettyTask` compression/encryption/protocol-state barriers) shall occupy slots in the **same** FIFO ring sequence as packets so protocol-state transitions can never reorder past queued packets.
   - **Atomic `extraPackets` Batches & `packet.isReady()` Head-of-Line Stalling:** Multi-packet `extraPackets` sends shall enqueue atomically without cross-thread interleaving (attaching `listener` and `flush` to the final packet, matching patch `0042` / vanilla `Connection`), and the Netty drain loop shall **peek** the head slot before advancing `consumerIndex` and stall immediately when `!packet.isReady()` (preserving Paper Anti-Xray readiness semantics).
   - Steady-state single-packet sends from Folia region `TickThread`s and off-tick chunk encoders (`goldleaf-ADR-045`) shall claim a ring slot via lock-free CAS, populate `listeners[idx]` and `flags[idx]` **before** publishing `payloads[idx]` via `VarHandle#setRelease` (or per-slot Vyukov/JCTools publication sequence numbers) so out-of-order multi-producer completion never exposes half-written slots, with **zero heap object allocation** (eliminating `new PacketSendAction(...)` on the hot path).
   - Only when the ring is completely full under extreme burst (e.g., login chunk storm > `256` unsent entries) shall producers spill into the fallback overflow queue without blocking any tick thread (`S-005`) and preserving strict **per-connection FIFO ordering** (`MC-308621`): once any producer spills into overflow, subsequent producers shall remain fenced onto the overflow queue until the consumer drains the ring and empties overflow (preventing a later producer from grabbing a newly freed ring slot ahead of an earlier overflowed packet), and atomic `extraPackets` batches shall never split across the ring/overflow boundary.
2. **`NETVFS-02` (Deterministic `ByteBuf` Ownership & Disconnect Drain on Ring Slots (`S-002`, `goldleaf-ADR-021`)):**
   - When the Netty event loop drains a slot, it shall null out `payloads[idx]` and `listeners[idx]` immediately after write/flush so the ring never retains stale packet/player references across GC cycles.
   - On channel close or disconnect (`Connection#handleDisconnection`, `goldleaf-ADR-021`), the ring drain shall iterate all unconsumed slots (ring + overflow), invoke deterministic `ByteBuf` release on any `ClientboundLevelChunkPacketData` direct buffer (`goldleaf-ADR-045` `ZCR-06`) and closed-channel fallback guards without invoking blocked listeners (`S-002`, `S-004`).
3. **`NETVFS-03` (Striped Per-Region `StampedLock` Extent-Snapshot Latch in `LcaRegionFileStorage` (`api/anvil-api`)):**
   - `LcaRegionFileStorage` shall replace its raw `Object[] regionLockStripes` (`256` stripes) across all read, write, invalidation, eviction, compaction, and close paths with `StampedLock[] regionReadWriteLocks` (`256` stripes, one per region stripe key):
     - **Parallel Shared-Lock Disk/Archive Readers (`readChunkCompound`, `readRawChunkFrame`, `readRawChunkFrameWithMetadata`, `readRawChunkFrameWithDirectMeta`, `readDeferredChunkSlab`, `readDirectOffHeapChunkView`, `readChunkNbtBytes`):** Acquire a **shared read lock (`readLock()`)** across `(archive/header lookup -> offset resolve -> pread -> CRC-32C check)` and release via `unlockRead(stamp)` in `finally`. `tryOptimisticRead()` shall **never** be used across `FileChannel` `pread` or `LcaLiveArchive` access because optimistic reads do not block `writeLock()` and still allow concurrent `FileChannel#close()` to throw `ClosedChannelException` mid-read; `readLock()` keeps parallel readers completely non-blocking with respect to each other (~`5–10 ns` vs. NVMe `pread`) while fencing writers, evictors, and compactors.
     - **Pure In-Memory Non-Blocking Probe (`tryCheckPresenceNonBlocking`):** Uses `tryOptimisticRead()` / `tryReadLock()` only against in-memory metadata (never dereferencing a closable `FileChannel` without a held read lock) and returns `PresenceState.UNKNOWN_COLD_REGION` if a write lock is actively held (`S-005`).
     - **Non-Reentrant Read-Ahead, `autoMigrateLegacy` & Read-Channel LRU Discipline (Zero Self-Deadlock / AB-BA Deadlock):**
       - Internal read-path helpers (`getOrPromoteReadAheadRegionBytes`, `getOrPromoteReadAheadDirectBuffer`, `resolveReadHeader`) execute while the caller already holds `readLock(key)` and shall **never** acquire `writeLock(key)` or nested `synchronized` locks on the same stripe; read-ahead map population uses lock-free `ConcurrentHashMap#putIfAbsent` under the held `readLock(key)`.
       - When a read method falls through to `autoMigrateLegacy` (`getOrOpenRegion(regionX, regionZ, false)`), it shall **release `readLock(key)` first** before opening/migrating the region under `writeLock(key)`, then re-acquire `readLock(key)` to read from the opened archive.
       - Inside `getOrOpenReadChannel`, the read-channel LRU trim loop executes while the caller holds `readLock(key)` and shall **never** call blocking `writeLock(eldestKey)` (which would self-deadlock when `stripe(eldestKey) == stripe(key)` or AB-BA deadlock across two concurrent readers); instead it skips `stripe(eldestKey) == stripe(key)` and uses non-blocking `tryWriteLock()` on other stripes before closing evicted `FileChannel`s (leaving busy stripes for a subsequent trim).
     - **Exclusive Writers, Evictors, Invalidators, Flushers & Compactors (`writeChunk*`, `removeChunk`, `evictExcessRegions`, `closeArchiveQuietlyWithCompaction`, `invalidateRegionCacheState`, `flushRegion`, `flush`, `closeRegion`, `compactOpenRegions`, `close()`):** Acquire the stripe's **exclusive write lock (`writeLock()`)** *outside* `LcaLiveArchive`'s synchronized monitor (fixed lock hierarchy `StampedLock -> LcaLiveArchive`, never inverted) *before* mutating the live archive's header table, flushing, swapping a compacted `.lca` file via atomic rename, invalidating `LcaRegionReader`'s `CachedFileHeader`, or closing any cached read `FileChannel` / `LcaLiveArchive` (including closing `readChannelCache` entries per-key under `writeLock(key)` inside `close()`).
   - No `LcaLiveArchive` or cached read `FileChannel` shall ever be closed or compacted while any reader holds a `StampedLock` `readLock()` stamp on that stripe (`S-002`, `S-004`).
4. **`NETVFS-04` (Write-Epoch-Fenced CoW Extent Compaction, Pre-Rename FD Closure & Atomic Swap in `LcaRegionWriter`):**
   - `LcaRegionWriter.LcaLiveArchive#compactIfFragmented` shall never truncate or overwrite chunk extents in place while the target `.lca` file is visible to readers, and shall **never** overwrite concurrent `writeChunk*` commits (`S-004`):
     - Each open region tracks a monotonic `long writeGeneration` incremented under `writeLock()` on every `writeChunk*`.
     - Compaction either executes inside `writeLock()` (on eviction/close where no further writes can race) **or** snapshots `(writeGeneration = G)` under `readLock()`, writes the compacted image to a sibling temp file (`r.<rx>.<rz>.lca.compact.tmp`), calls `FileChannel#force(true)` (when durable sync is enabled), and then acquires `writeLock()` to verify `currentWriteGeneration == G` before swapping; if any `writeChunk*` committed while compaction ran (`currentWriteGeneration != G`), compaction aborts/deletes `.compact.tmp` (or replays the delta under `writeLock()`) and never silently drops a concurrent write (`S-004`).
     - **Cross-Platform Pre-Rename FD Closure (Windows `AccessDeniedException` & Linux Unlinked-Inode Safety):** Inside `writeLock()` and **before** `Files#move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`, `LcaRegionFileStorage` / `LcaRegionWriter.LcaLiveArchive` shall close both `LcaRegionWriter.LcaLiveArchive#channel` (if open) and any cached read `FileChannel` for `(rx, rz)`, invalidate `LcaRegionReader`'s `CachedFileHeader`, execute the atomic `Files#move`, and (for live regions remaining open, e.g., `compactOpenRegions`) reopen `LcaRegionWriter.LcaLiveArchive#channel` on the newly swapped inode before releasing `writeLock()`.
   - If compaction fails mid-write (disk full, I/O fault), the original `r.<rx>.<rz>.lca` remains intact and the partial `.compact.tmp` is deleted and logged at `WARNING` (`S-004`).
5. **`NETVFS-05` (Fail-Closed CRC Validation & Zero Silent Chunk Loss (`S-004`)):**
   - Because `StampedLock#readLock()` eliminates concurrent compaction/close races structurally, any `CorruptRegionEntryException` observed *inside* a held `readLock()` represents genuine on-disk corruption rather than a benign race; `LcaRegionFileStorage` and `LcaRegionStorageProvider` shall never silently mask real corruption or silently discard valid freshly generated chunks (`S-004`).
   - `api/anvil-api` stays Java 17 compatible with zero platform/Folia imports (`ADR-115`, `ADR-126`).
6. **`NETVFS-06` (No Tick-Thread Blocking (`S-005`)):**
   - All blocking `LcaRegionFileStorage` `StampedLock` acquisitions execute only on Moonrise/GoldLeaf async region-I/O worker threads (`RegionFileIOThread` / `DirectLcaVisualStreamer` / `AutosaveLcaPackCoordinator`), never on Folia `TickThread`s (`S-005`). `tryCheckPresenceNonBlocking` uses non-blocking `tryOptimisticRead()` / `tryReadLock()` on in-memory metadata only and returns `PresenceState.UNKNOWN_COLD_REGION` if a write lock is actively held, preserving non-blocking tick-thread callers.

---

### 2. System Architecture

```text
1. Zero-Allocation Per-Connection MPSC Packet Ring (Connection.java)
--------------------------------------------------------------------
Folia TickThreads / Off-Tick Chunk Encoders (ADR-045)
   |  Lock-free MPSC slot claim (0 PacketSendAction allocs)
   v
+-----------------------------------------------------------------------+
| ConnectionPacketRing (256 slots: Object[] payload, Listener[], flags[]) |
|   payload: Packet<?> | Consumer<Connection> | Runnable (MC-308621)    |
|   producerIndex (padded) ---> [ slot 0 ... slot 255 ]                 |
|   consumerIndex (padded) <--- Netty EventLoop peek-isReady() drain    |
|   (Overflow MPSC queue ONLY if ring full; strict FIFO preserved)      |
+-----------------------------------------------------------------------+
   |  Batch write + single channel.flush(); null slots; S-002 release on close
   v
Netty Pipeline (Direct ByteBuf chunk wire slices, ADR-045)

2. VFS Extent-Latched .lca Concurrent I/O (api/anvil-api LcaRegionFileStorage)
--------------------------------------------------------------------
Parallel Async Readers (Chunky readback / DirectLcaVisualStreamer / LoadTask)
   |  stripeLock = regionReadWriteLocks[stripe(rx, rz)]
   |  stamp = stripeLock.readLock()   [tryOptimisticRead ONLY for in-mem presence]
   |    1. Resolve LcaLiveArchive or CachedFileHeader + FileChannel
   |    2. Positional pread(offset, len) + CRC-32C verify
   |    3. stripeLock.unlockRead(stamp) in finally
   v  (Concurrent readers run in full parallel — 0 contention with each other!)

Concurrent Writer / Evictor / Compactor (Autosave / Chunky Pregen / Eviction)
   |  1. Snapshot writeGen=G; build .lca.compact.tmp + force(true)
   |  2. wstamp = stripeLock.writeLock()
   |       - Verify writeGen == G (abort/retry if concurrent writeChunk* ran)
   |       - Close LcaLiveArchive#channel + cached read FileChannel
   |       - Invalidate CachedFileHeader
   |       - Atomic Files.move(tmp -> r.X.Z.lca, ATOMIC_MOVE, REPLACE_EXISTING)
   |       - Reopen LcaLiveArchive#channel on new inode if region stays open
   |     stripeLock.unlockWrite(wstamp)
   v  (ZERO torn reads, ZERO ClosedChannelException, ZERO lost writes/chunks)
```

---

### 3. Affected Classes & Module Scope

This ADR spans two modules cleanly along `ADR-115` / `ADR-126` boundaries (standalone SDK `api/anvil-api` first, then `:GoldLeaf:folia-server`):

- **Standalone SDK (`api/anvil-api`, Java 17, zero platform imports):**
  - `io.github.dailystruggle.anvil.LcaRegionFileStorage` (replace `Object[] regionLockStripes` with `StampedLock[] regionReadWriteLocks`; latch all read methods `readChunkCompound`, `readRawChunkFrame`, `readRawChunkFrameWithMetadata`, `readRawChunkFrameWithDirectMeta`, `readDeferredChunkSlab`, `readDirectOffHeapChunkView`, `readChunkNbtBytes`, and in-memory `tryCheckPresenceNonBlocking`; convert read-ahead promotion helpers `getOrPromoteReadAheadRegionBytes` / `getOrPromoteReadAheadDirectBuffer` / `resolveReadHeader` to safe non-reentrant lock conversion; latch all write/evict/invalidate/compact/close paths `writeChunk*`, `evictExcessRegions`, `closeArchiveQuietlyWithCompaction`, `getOrOpenReadChannel` LRU eviction, `invalidateRegionCacheState`, `compactOpenRegions`, `close()`).
  - `io.github.dailystruggle.anvil.LcaRegionWriter` (`LcaRegionWriter.LcaLiveArchive#compactIfFragmented` atomic `.compact.tmp` swap + fail-closed cleanup).
  - `io.github.dailystruggle.anvil.LcaRegionReader` (cache-invalidation hook invoked under `writeLock()`).
- **Server (`:GoldLeaf:folia-server`, JDK 25):**
  - Layer 1 patch `0061-Paper-Layer-1-ADR-050-zero-alloc-ConnectionPacketRing.patch` (stacking cleanly on `0042`/`0052`/`0056`; `net.minecraft.network.Connection`: integrate `ConnectionPacketRing`, coalesced zero-alloc event-loop drain, and deterministic `S-002` disconnect drain).
  - New Layer 1 `io.papermc.paper.network.ConnectionPacketRing` + `io.papermc.paper.spi.PaperNetworkSpi#connectionPacketRingSize`.
  - `dev.leafcraft.goldleaf.config.GoldLeafConfig.Network#connectionPacketRingSize` (`network.connection-packet-ring-size`, power-of-two in `[16, 4096]`, default `256`), `NetworkBootstrapRegistrar` wiring, and `GoldLeafReflectionIntake` (`packetRing` protection).
  - `dev.leafcraft.goldleaf.storage.LcaRegionStorageProvider` (propagate fail-closed read diagnostics cleanly).

---

### 4. Staged Delivery & Mandatory Verification Gates

1. **Milestone 1: `LcaRegionFileStorage` `StampedLock` Extent Latch & CoW Compaction (`NETVFS-03..06`, Closes `POTENTIAL_BUGS.md` Chunky Readback Race):**
   - Implement `StampedLock[]` striped extent-snapshot latching across all read/write/evict/compact paths in `LcaRegionFileStorage` and atomic `.compact.tmp` replacement in `LcaRegionWriter`.
   - **Gate 1A (`:anvil-api`):** Write `LcaConcurrentPregenReadbackTest` first (Gate 1 failing reproduction test) hammering a small set of `.lca` regions with `8` concurrent writer/evictor/compactor threads and `8` concurrent readers covering `readChunkCompound`, `readRawChunkFrame`, `readRawChunkFrameWithMetadata`, `readRawChunkFrameWithDirectMeta`, `readDeferredChunkSlab`, `readDirectOffHeapChunkView`, and `tryCheckPresenceNonBlocking` (`50,000+` ops with aggressive `compactFragmentationThreshold`, read-ahead promotion enabled, and tiny FD cache cap to force continuous eviction + compaction). Verify it reproduces `ClosedChannelException` / `CorruptRegionEntryException` before the fix and passes with **`0` read failures, `0` deadlocks, and `0` lost writes/chunks** after the fix (`S-002`, `S-004`).
   - Delete the resolved `2026-12-12` `MoonriseRegionFileIO` Chunky pregen race entry from `docs/dev/POTENTIAL_BUGS.md` upon live verification (per `POTENTIAL_BUGS.md` hygiene policy).
2. **Milestone 2: Zero-Allocation `ConnectionPacketRing` (`NETVFS-01`, `NETVFS-02`):**
   - Implement `ConnectionPacketRing` and wire it into `Connection.java` (patch `0042`), preserving strict FIFO ordering across packets, `Consumer<Connection>`/`Runnable` protocol barriers (`MC-308621`), atomic `extraPackets` batches, `!packet.isReady()` head-of-line stalling, and deterministic `S-002` direct-`ByteBuf` release on disconnect.
   - **Gate 2A (`:GoldLeaf:folia-server`):** `ConnectionPacketRingTest` verifying: (i) multi-producer concurrent FIFO ordering across wraparound, burst overflow, `extraPackets` batches, and interleaved compression/encryption/protocol-state barriers (`100,000+` entries), (ii) `!packet.isReady()` head-of-line stalling (Paper Anti-Xray parity), (iii) `0` steady-state object allocations per packet send via allocation-counter check, (iv) deterministic release of all queued `ClientboundLevelChunkPacketData` direct `ByteBuf`s on mid-burst disconnect (`S-002`, `goldleaf-ADR-021`, `goldleaf-ADR-045`), and (v) JMH / live broadcast allocation-rate reduction vs. `PacketSendAction`.

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep `try { read } catch (CorruptRegionEntryException | ClosedChannelException)` Retry Hacks in `LcaRegionFileStorage`** | Does not protect `readChunkCompound`, masks genuine on-disk corruption as a transient race (`S-004`), still allows a reader to observe torn bytes if an extent is compacted mid-read before CRC fails, and generates exception-allocation storms under high Chunky pregen concurrency. |
| **Use Exclusive `synchronized (regionLock(key))` Around Every `.lca` Read** | Serializes parallel chunk readers on the same `32x32`-chunk region (hurting multi-player login and `DirectLcaVisualStreamer` read throughput on NVMe). `StampedLock` shared `readLock()` for disk/archive reads + optimistic reads for in-memory presence probes keep readers fully parallel while fencing writers/compactors. |
| **Use an Unbounded MPSC Ring (`MpscUnboundedArrayQueue`) Without Fixed Pre-Allocated Value Slots in `Connection`** | Still requires allocating a `PacketSendAction` wrapper object per queued packet because Java queues store single object references. A parallel-array slot ring (`Object[] payloads`, `Listener[]`, `flags[]`) eliminates the wrapper allocation completely while still encoding protocol barriers in FIFO order. |

---

## Consequences

- **Positive:**
  - Structurally closes the open `POTENTIAL_BUGS.md` `408`-error `MoonriseRegionFileIO` concurrent Chunky pregen readback race while keeping parallel NVMe `.lca` readers concurrent (`StampedLock#readLock()`) and in-memory presence checks lock-free (`tryOptimisticRead()`).
  - Eliminates steady-state per-packet `PacketSendAction` GC allocation in `Connection.java`, composing cleanly with `goldleaf-ADR-045`'s zero-copy direct `ByteBuf` chunk wire pipeline.
  - Protects `.lca` archives from partial-write corruption during unexpected JVM crashes or disk-full faults via atomic `.compact.tmp` replacement (`S-004`).
- **Negative / Trade-offs:**
  - Each active `Connection` pre-allocates its `256`-slot ring arrays (`~2.5 KiB` per player, `~250 KiB` for `100` players, which is bounded and small compared to Netty channel buffers).
  - `StampedLock` is non-reentrant; `LcaRegionFileStorage` helper methods called under an active stripe write lock must follow strict `*Locked` internal naming discipline to prevent accidental self-deadlock (enforced by unit tests and `Gate 1A`).

---

## Amendment (2026-12-22): Non-Blocking FIFO Protocol Switches and Bounded EventLoop Ring Drain (`0083`)

Live `bamboo` profiling (`probeA_single200_dynsim.jfr`, `probeB_latest.log`) during `400p-1000p` survival runs exposed two coupled stalls on `Connection.java` and `ConnectionPacketRing.java`:

1. **EventLoop Drain Starvation:** `Connection#paper$runEventLoopDrain()` and `ConnectionPacketRing#drainReady(DrainConsumer)` previously looped without an item cap (`639` JFR samples; `~20,000` packets / `10 s` per dense-settlement player), monopolizing shared Netty `Epoll` EventLoop threads and starving sibling channels, reads, and login tasks.
2. **Blocking `GlobalRegion` Protocol Switches (`S-005`):** `Connection#setupOutboundProtocol` and `#setupInboundProtocol` invoked `syncAfterConfigurationChange(channel.writeAndFlush(configMessage))` -> `future.syncUninterruptibly()`, parking `Folia Region Scheduler` threads running `GlobalRegion` (`ServerLoginPacketListenerImpl#handleLoginAcknowledgement`, `ServerConfigurationPacketListenerImpl#handleConfigurationFinished`) for `5.09-5.96 s` and triggering `UNRESPONSIVE_FREEZE` at `400p` `smp-single` (`vd=8`, `sd=4`).

**Decisions (`0083`, strictly Layer 1, zero `dev.leafcraft.goldleaf.*` imports):**
- Add `ConnectionPacketRing#drainReady(DrainConsumer, int maxItems)` (rejecting `maxItems < 1` per `S-004`; 1-arg `drainReady` delegates to `Integer.MAX_VALUE`). In `Connection#paper$runEventLoopDrain()` and `processQueue()`, drain at most `EVENT_LOOP_DRAIN_BUDGET = 256` entries per turn, flush the pending batch, and if `canWritePackets()` remains true, re-enqueue the pre-allocated `paper$drainRingTask` at the tail of `channel.eventLoop()` (`!set` contention returns `false` to prevent re-entrant loop spins on `EmbeddedChannel`).
- Replace `syncAfterConfigurationChange` in `setupInboundProtocol` and `setupOutboundProtocol` with `paper$applyProtocolConfig(Object)`: execute inline when already on `channel.eventLoop().inEventLoop()` with either `paper$flushingOwnerThread == Thread.currentThread()` or `packetRing.isEmpty()` (preserving `ServerHandshakePacketListenerImpl` and `initiateServerboundConnection`), and otherwise enqueue `() -> paper$writeProtocolConfigOnEventLoop(configMessage)` via `scheduleNettyTask` (`KIND_TASK_BARRIER` in `ConnectionPacketRing`). This preserves strict FIFO ordering after prior packets (including `ClientboundStartConfigurationPacket`) and before subsequent sends (`startConfiguration`, `ClientboundLoginPacket`), handles `ClosedChannelException` at `INFO` and unexpected failures with `ERROR` log + `disconnect` (`S-004`), and removes all blocking `syncUninterruptibly()` waits from Folia tick threads (`S-005`).

**Verification:** `ConnectionPacketRingTest#boundedDrainReadyYieldsAcrossRingAndOverflowInStrictFifo`, `ConnectionPacketRingTestSuite`, and live `bamboo` re-run (`m2gc3i_single_vd8_sd4.md`: `500p` healthy at `19.93 TPS` / `30.8 ms`, `0` GlobalRegion watchdog stalls, `0` errors across `500p` single and `1,000p` dispersed).

---

## Amendment (2026-12-22): Netty EventLoop Auto-Tuning, Batched Overflow Drain, and Single-Shot Keepalive Timeout (`0085`)

Live `bamboo` `CCD0` (`8c/16t`) profiling at `300p-1000p` revealed three remaining wire-delivery bottlenecks:

1. **Hardcoded `4`-Thread Netty EventLoop Saturation:** `SpigotConfig.nettyThreads` defaulted to `4` regardless of host core count, saturating all `4` `Netty Epoll IO` threads at `~900k pkt/s` and causing `3,250 ms` p50 RTT at `300p` `smp-single` and premature bot drops above `571` active players in `smp-dispersed`.
2. **Per-Packet `overflowLock` Acquisition in `ConnectionPacketRing#drainReady`:** Draining spilled packets acquired `synchronized (this.overflowLock)` once per packet (`91` leaf JFR samples, `#2` server hotspot under `>256` pkt/tick bursts).
3. **Repeated Keepalive Timeout Disconnect Spam:** `ServerCommonPacketListenerImpl#keepConnectionAlive` re-fired `LOGGER.info(... keepalive timeout)` and `disconnect()` on every tick while `ClientboundDisconnectPacket` sat behind a saturated channel backlog (`154,222` duplicate log lines in `smp-dispersed`).

**Decisions (`0085`, Layer 1 SPI + Layer 2 auto-tuner):**
- Add `PaperNetworkSpi#resolveNettyEventLoopThreads(int)` (Layer 1) wired to `TickThreadAutoTuner#resolveNettyThreads` (Layer 2) via `NetworkBootstrapRegistrar`: preserve any explicit non-default `spigot.yml` `netty-threads` (`!= 4`), and scale the default `4`/unset value to `clamp(logicalCores / 2, 4, 16)` when `autoTuneWorkstation=true` (`8` on `16t` `CCD0`, `16` on `32t-64t` workstations). Pass the resolved thread count directly to `EventLoopGroupHolder`'s `MultiThreadIoEventLoopGroup` constructor so sizing does not depend on static-initializer ordering.
- Add a pre-allocated `64`-entry batch buffer (`OVERFLOW_DRAIN_BATCH_SIZE = 64`) in `ConnectionPacketRing#drainReady(DrainConsumer, int)` that transfers up to `min(64, remaining)` entries per `synchronized (this.overflowLock)` acquisition, returns unconsumed tail slots to the front of `overflow` when `!packet.isReady()` stalls mid-batch, and nulls all scratch references in `finally` (`S-002`).
- Guard `ServerCommonPacketListenerImpl#keepConnectionAlive` with a single-shot `paper$keepAliveTimedOut` flag and bypass `ClientboundDisconnectPacket` queuing on `DisconnectionReason.TIMEOUT` in `disconnect0`.

**Verification:** `patchStaticAudit` PASS (`2245` hunks), `:folia-server:checkstyleMain` PASS, `ConnectionPacketRingTestSuite` PASS (`49` test classes), `critique_diff` `CLEAR`, and live `bamboo` `CCD0` re-run (`m2gc3k_dispersed_vd8_sd4.json`, `m2gc3k_single_vd8_sd4.json`: `300p` `smp-single` RTT p50 `3,250 -> 0.5 ms`, peak wire throughput `+70%` to `1.59M pkt/s`, active dispersed players `571 -> 938`, keepalive log lines `154,222 -> 221`, `ConnectionPacketRing.drainReady` eliminated from top-12 JFR hotspots).

---

## Amendment (2026-12-22): `1024`-Slot Default Packet Ring and Non-Blocking Tick-Thread Disconnect (`0086`)

Live `bamboo` `CCD0` (`8c/8G`) survival runs at `1000p-1600p` dispersed and `500p-700p` single exposed two remaining `Connection` / `ConnectionPacketRing` bottlenecks:

1. **`256`-Slot Ring Spill Under Dense Survival Bursts:** `GoldLeafConfig.Network#connectionPacketRingSize` defaulted to `256` slots, overflowing every tick into `synchronized (overflowLock)` `ArrayDeque.addLast` (`87` JFR samples in `1200p` dispersed, `61` in `700p` single).
2. **Blocking `closeFuture.awaitUninterruptibly()` on Folia `TickThread`s (`S-005`):** During a mass keepalive timeout cohort at `1000p` dispersed, `Connection#disconnect(DisconnectionDetails)` parked `Folia Region Scheduler Thread #3` in `DefaultChannelPromise#awaitUninterruptibly` waiting on saturated Netty EventLoop threads (`5.97s-15.97s` watchdog stalls), cascading into further timeouts.

**Decisions (`0086`, `GoldLeafConfig`):**
- Raise default `network.connection-packet-ring-size` from `256` to `1024` (power-of-two in `[16, 4096]`, updating `docs/INVARIANT_CONTRACTS.json` `CFG-NET-PACKET-RING-SIZE` from `256` to `1024` while keeping `ConnectionPacketRing.DEFAULT_RING_CAPACITY = 256` for raw SPI defaults).
- Skip `closeFuture.awaitUninterruptibly()` inside `Connection#disconnect(DisconnectionDetails)` when `this.channel.isRegistered()` and the caller is on `channel.eventLoop().inEventLoop()` or `TickThread.isTickThread()` (`S-005`), firing `channel.close()` asynchronously while preserving synchronous `awaitUninterruptibly()` for non-tick shutdown callers.

**Verification:** `ConnectionPacketRingTest`, `:patchStaticAudit` PASS (`2269` hunks), `critique_diff` `CLEAR`, and live `bamboo` `CCD0` re-run (`m2gc3l3_dispersed_vd8_sd4.json`, `m2gc3l3_single_vd8_sd4.json`: `ArrayDeque.addLast` dropped `87 -> 4` dispersed and `61 -> 1` single, `0` watchdogs, `0` timeouts, `0` Full GCs across `400..1600p` dispersed and `300..700p` single).

---

## Amendment (2026-12-22): Per-Channel `PooledByteBufAllocator` SPI and `O(N_region)` `PlayerList` Scaling (`0088`)

Live `bamboo` `24c/48t` (`0-23,32-55`, `12` settlements, `24 GiB`, `1,200p-4,200p`) JFR profiling (`jfr_24c_3000p.jfr`, `11,361` samples) exposed multi-CCD Netty allocator contention and world-global `O(N_world)` scans in `PlayerList`:

1. **Netty `4.2.16` `AdaptiveByteBufAllocator` Cross-CCD Contention:** Accepted channels in `ServerConnectionListener` inherited Netty 4.2's `AdaptiveByteBufAllocator`, whose shared magazines contended on `StampedLock` and `MpmcAtomicArrayQueue` across `16` Epoll I/O threads spanning `3` CCDs (`1,900` / `11,361` samples = `16.7%` of total 24-core server CPU).
2. **`O(N_world)` Scans in `PlayerList#broadcast` and `PlayerList#saveAll`:** `PlayerList#broadcast` iterated all `3,000` global players on every local sound/event and invoked `CraftPlayer#canSee` (`UUID.equals`) before checking `dimension` or distance (`129` JFR samples). `PlayerList#saveAll(int)` scanned all `3,000` global players calling `TickThread#isTickThreadFor` on every region tick (`19` samples).

**Decisions (`0088`, `PaperNetworkSpi`, `NetworkBootstrapRegistrar`, `GoldLeafConfig`):**
- Add `PaperNetworkSpi#channelAllocator()` (Layer 1) wired to `GoldLeafConfig.Network#nettyPooledAllocator` (default `true`, ignored when `-Dio.netty.allocator.type` is explicitly set) so `ServerConnectionListener#startTcpServerListener` configures `ChannelOption.ALLOCATOR` to `PooledByteBufAllocator.DEFAULT` (per-thread `PoolThreadCache`).
- Reorder `PlayerList#broadcast` to evaluate `player != except`, `dimension`, and `distSq < rangeSq` before `canSee`, and use `ServerLevel#moonrise$getNearbyPlayers().getPlayersByChunk(cx, cz, mapType)` (`GENERAL_REALLY_SMALL` `<= 32b`, `GENERAL_SMALL` `<= 144b`, `GENERAL` `<= 512b`) when called on the chunk's owning tick thread (`F-001`, preserving cross-border players within range regardless of client view distance).
- Iterate `currentRegion.getData().world.getCurrentWorldData().getLocalPlayers()` inside `PlayerList#saveAll(int)` when called from a Folia region tick (`currentRegion != null`).

**Verification:** `:patchStaticAudit` PASS (`2294` hunks, `0` errors, `0` warnings), `:folia-server:checkstyleMain` PASS, `CrossPlayWireGuardTestSuite` + `ConnectionPacketRingTestSuite` + `GoldLeafThreadingTestSuite` PASS (`68` test classes), `critique_diff` `CLEAR`, and live `bamboo` `24c/48t` re-run (`m2gc3n_24c_12s_vd8_sd4.json`, `jfr_24c_3000p.jfr`): `AdaptivePoolingAllocator` dropped `1,900 -> 0` samples (replaced by `PooledByteBufAllocator` at `361` samples = `3.3%`, `-13.4%` total CPU), `PlayerList.saveAll` dropped `19 -> 0`, `2,400p` CPU dropped `18.40c -> 15.67c` (`-14.8%`) at `19.80 TPS`, `3,000p` CPU dropped `24.63c -> 22.75c` with `11/12` regions at `19.53-19.87 TPS`, and `4,195/4,200` players survived with `0` errors and `0` Full GCs.

---

## References

- Related ADRs & Bug Tracker:
  - `docs/dev/POTENTIAL_BUGS.md` (`2026-12-12`: `408` `MoonriseRegionFileIO` concurrent read failures during Chunky 10k pregen)
  - `api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-mode-a-io-gather-write-and-prioritized-dictionaries.md`
  - `api/anvil-api/docs/adr/anvil-api-ADR-008-single-authoritative-on-disk-lca-format.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-021-closed-channel-packet-fallback-guard.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md`
- Verified Source Seams & Patches:
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java` (`L193–213`, `L1088–1168`, `L2184–2260`)
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionReader.java`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaRegionStorageProvider.java`
  - `GoldLeaf/folia-server/minecraft-patches/features/0020-Avoid-blocking-close-on-io_uring-event-loop-in-Conne.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0042-Paper-Layer-1-zero-lambda-Connection-hot-loop-allocs.patch` (`Connection.java` `PacketSendAction`)
- Foundational OS, Systems Literature & Specifications:
  - M. Thompson, D. Farley, M. Barker, P. Gee, & A. Stewart, *"LMAX Disruptor: High Performance Alternative to Bounded Queues for Exchanging Data Between Concurrent Threads,"* technical paper, May 2011 ([LMAX Disruptor Technical Paper](https://lmax-exchange.github.io/disruptor/disruptor.html)) (pre-allocated slot ring buffers).
  - J. Axboe, *"Efficient IO with `io_uring`,"* 2019 ([kernel.dk/io_uring.pdf](https://kernel.dk/io_uring.pdf)); [`netty/netty`](https://github.com/netty/netty) event-loop transport.
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Trans. Communications*, 41(6):883–892, 1993, [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) (CRC-32C framing, [RFC 3385](https://www.rfc-editor.org/info/rfc3385) / [RFC 3720](https://www.rfc-editor.org/info/rfc3720)).
  - Linux XFS (`i_rwsem` extent latching) and Btrfs Copy-on-Write extent trees with atomic root swap; D. Lea, `java.util.concurrent.locks.StampedLock` (optimistic reader-writer latching).
