# GoldLeaf -> Paper / Folia Upstream Candidates

Standalone, vanilla-faithful bugfixes, hardening improvements, and pure-Java performance changes developed in GoldLeaf (`Layer 1`, `goldleaf-ADR-001`) approved for upstreaming to **PaperMC/Paper**, **PaperMC/Moonrise**, and **PaperMC/Folia**.

Active upstream scope: **Wave 1 (Bugfixes & Hardening)** and **Wave 2 (Pure-Java, Vanilla-Exact Performance)**. Every candidate passes local patch-hygiene and JUnit verification before submission (internal monorepo static-analysis commands live in [`CONTRIBUTING_INTERNAL.md`](CONTRIBUTING_INTERNAL.md)), while the **public PR description is kept to the minimum length needed to convey the diff** using context-dependent templates (`Tier S` / `Tier M` / `Tier L`). Wave 3 RFCs are tracked as deferred reference items below, and GoldLeaf-specific engines remain out of scope for upstreaming.

---

## 1. Upstream AI Policy & Human-Ownership Rules (`PaperMC/Paper`, `Moonrise`, `Folia`)

`PaperMC/Paper`'s `CONTRIBUTING.md` and `AGENTS.md` permit AI-assisted development while closing AI-proxied submissions. Every upstream PR from this tracker **shall** follow these rules:

- **Full human ownership:** Only submit code you personally understand, have reviewed line by line, and have verified. Maintainers close PRs when the contributor cannot explain or defend the change during review.
- **Plain AI disclosure:** Do not conceal or misrepresent meaningful AI involvement. Include one concise, matter-of-fact sentence in the PR body stating how AI assisted (e.g., extracting code or drafting tests) and confirming you personally reviewed and tested the diff. *(This disclosure applies to upstream `PaperMC/*` PR bodies and does not override this monorepo's separate commit-trailer rules.)*
- **Human-written communication only:** Write all PR descriptions, issue posts, comments, and review replies yourself in your own words. Never paste agent-generated prose or use an AI tool as a proxy for reviewer conversation.
- **No autonomous submissions & paced cadence:** Never let an agent open PRs or post comments on GitHub. Start with 1–2 small Wave 1 fixes (`P-01`, `P-02` for Paper; `F-13` for Folia) to establish review rapport before submitting Wave 2 or complex Folia PRs, and split large multi-concern diffs (`P-08`, `P-09`, `F-14`) into single-concern PRs.
- **Minimum description length:** Match description weight to diff risk. Do not pad a 20-line fix with multi-section templates, Mermaid dumps, or tool output. When the diff is self-explanatory, submit the diff and regression test without extra prose.

---

## 2. Local Pre-Flight Verification vs. Selective PR Attachments

Separate **local mechanical verification** (always run before pushing; see [`CONTRIBUTING_INTERNAL.md`](CONTRIBUTING_INTERNAL.md) for optional static-analysis helpers) from **public PR attachments** (included only when they save the reviewer time on non-obvious lock/CAS/blast-radius invariants).

### 2.1 Local Pre-Flight Gate (Run Locally on Every Candidate)
```bash
# Patch hygiene (0 errors, 0 dev.leafcraft.goldleaf or goldleaf$ leaks)
python3 scripts/patch_static_audit.py --fail-on-error
```

### 2.2 Context-Dependent PR Tier Matrix (Minimize PR Body Length)

| PR Tier | When to Use | Target PR Length | What to Include in PR Body | What Stays Local |
|---|---|---|---|---|
| **`S` (Minimal)** | Single-concern `<= ~90L` bugfix, thread-safe static cache, or trivial fast-path (`P-01`, `P-04`, `P-10`, `F-02`, `F-13`, `F-15`, `F-17`). | **3–6 lines** | Problem, fix, JUnit/compile receipt, 1-line AI disclosure (if used). | All `corpus-atlas` diagrams, scans, and `impact` outputs. |
| **`M` (Focused)** | `50–250L` hardening, resource lifecycle, or single-class concurrency/perf (`P-02`, `P-03`, `P-05`, `P-06`, `P-07`, `P-11`, `P-13`, `P-14`, `P-15`, `F-03`, `F-04`, `F-12`, `F-14`, `F-16`). | **8–14 lines** (+ at most 1 `<details>`) | Problem, approach & semantics guarantee, test/parity/perf receipt, AI disclosure. Attach **one** collapsed diagram/table *only* if a lock/CAS or invalidation invariant is non-obvious from the diff. | Raw SARIF, verbose scan logs, `atlas-map.html`. |
| **`L` (Multi-File / Concurrency / Moonrise)** | `> 250L`, cross-package, regionizer/scheduler CAS, or viewer/spatial-index changes (`P-08`, `P-09`, `P-12`, `P-16`, `F-05`, `F-06`, `F-07`). | **15–22 lines** (+ collapsed proofs) | Concise scope & invariant bullets, test/stress receipt, compact benchmark provenance table (JDK/CPU/flags + before/after), collapsed AST/lock-matrix Mermaid (or `.svg`), optional `atlas-map.html` link, AI disclosure. | Full raw scan dumps and intermediate artifacts. |

### 2.3 Local Verification Proof Bar by Category

| PR Category | Required Local Test Evidence | Required Local Mechanical Proofs | Hygiene Gate |
|---|---|---|---|
| **Bugfix & Hardening** (`P-01`..`P-06`, `P-14`, `F-07`, `F-12`..`F-16`) | Ported JUnit 5 regression test failing *before* the patch and passing *after*. | `repo_ast.py diff` + `scan --profile s00x --check` (`CLEAR`, zero swallowed errors `S-004`, zero tick-thread blocking `S-005`). | `patch_static_audit.py --fail-on-error` (`0` errors, `0` `dev.leafcraft.goldleaf` refs). |
| **Concurrency / Lock-Free / Regionizer** (`P-02`, `F-04`, `F-05`, `F-06`, `F-13`, `F-16`) | Multi-thread / CAS linearization or stress JUnit test proving FIFO order, zero lost wakeups, or race-free stub promotion. | Shared-State Lock Matrix (`diff`) + `scan --profile concurrency --check` (`CLEAR`, RacerD ownership lattice + `DISCHARGED` chains). | Zero `Thread.sleep` on tick paths (`GL-PATCH-004`), restored `InterruptedException` flags (`GL-PATCH-003`). |
| **Vanilla-Exact Performance** (`P-07`..`P-13`, `P-15`, `P-16`, `F-02`, `F-03`, `F-17`) | Equivalence/parity JUnit test (`Shapes.EPSILON = 1.0e-7`, ray monotonicity, `InventoryMoveItemEvent`, 3-dim mob-farm parity, POI tie-break parity) + reproducible before/after numbers (`goldleaf-ADR-019`). | `repo_ast.py diff` + `scan --profile strict --check` (`CLEAR`) + `repo_ast.py impact` 1–2 hop blast radius. | Zero `goldleaf$` symbol leaks; zero unrelated formatting churn. |

---

## 3. `PaperMC/Paper` & `Moonrise` Candidates

### Wave 1: Bugfixes & Hardening (Ship First)

| ID | Tier | Target Repo | Candidate | GoldLeaf Source / Patch | GoldLeaf Refs | Existing Test & Benchmark Evidence | Local Pre-Flight & PR Attachment | Decouple & PR Notes | Status |
|---|---|---|---|---|---|---|---|---|---|
| `P-01` | `S` | `Paper` | Closed-channel guard in `PacketSendListener#exceptionallySend` (`goldleaf-ADR-021`) | `folia-server/minecraft-patches/features/0016-Guard-PacketSendListener-on-closed-channels.patch` (`22L`) | `0` | `ServerPacketHardeningAndRegionCacheTest` | Local `diff` + `scan --profile s00x`; **PR: text + closed-channel test only (no diagram).** | Ready as-is; ideal first Paper PR. Strip `// GoldLeaf` comments. Prevents warning spam and redundant fallback-packet allocation on dead channels. | Ready |
| `P-02` | `M` | `Paper` | Avoid blocking `channel.close()` on Netty `io_uring` / event-loop threads (`Connection.java`) | `folia-server/minecraft-patches/features/0019-Avoid-blocking-close-on-io_uring-event-loop-in-Conne.patch` (`35L`) | `0` | `ConnectionIoUringDisconnectTest` | Local `scan --profile concurrency`; **PR: short explanation + event-loop test** (optional collapsed `volatile disconnectionDetails` lock-matrix Mermaid). | Ready as-is; ideal second Paper PR. Skips `awaitUninterruptibly()` when already on the channel event loop. | Ready |
| `P-03` | `M` | `Paper` | Chunk-ban & book-ban `packetTooLarge` fallbacks across 6 packets (`goldleaf-ADR-022`) | `folia-server/minecraft-patches/features/0017-Chunk-and-entity-packet-too-large-fallbacks.patch` (`234L`) | `0` | `ServerPacketHardeningAndRegionCacheTest`, `DirectChunkWireLifecycleTest` | Local `diff` + `impact` + `scan --profile security`; **PR: 6-bullet packet fallback list + oversized-packet unit tests.** | Ready as-is; extends Paper's `hasLargePacketFallback()` / `packetTooLarge()` contract on 6 packet types. | Ready |
| `P-04` | `S` | `Paper` | Configurable `io_uring` `ringSize`/`cqSize` & `IORING_SETUP_CQSIZE` kernel fallback (`EventLoopGroupHolder.java`; `goldleaf-ADR-051`) | `EventLoopGroupHolder.java` hunk (`71L`) in `folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch` | `0` in hunk | `ConnectionIoUringDisconnectTest`, `Stage5WiringTest` | Local `diff` + `scan --profile s00x`; **PR: short config/fallback note + old-kernel fallback test (no diagram).** | Extract `createIoUringIoHandlerFactory()` / `resolvePositiveIntProperty()` only; omit GoldLeaf's `isIoUringOptedIn()` epoll-default change. | Minor extract |
| `P-05` | `M` | `Paper` | Configurable `RegionFileStorage` FD cache cap & idle `.mca` eviction (`goldleaf-ADR-023`) | `folia-server/minecraft-patches/features/0018-Configurable-RegionFileStorage-FD-cache-and-idle-evi.patch` (`153L`) | `14` | `ServerPacketHardeningAndRegionCacheTest` | Local `diff` + `scan --profile s00x` (`S-002` close proof); **PR: concise eviction/shrink note + idle-eviction & cap-shrink tests.** | Swap `GoldLeafConfig` / `goldleaf.*` property lookups to Paper `GlobalConfiguration` and rename `goldleaf$` fields; keep idle timestamps and `while` shrink loop. | Config rebind |
| `P-06` | `M` | `Paper` | Separate untrusted serverbound packet NBT quota (`NbtAccounter.java`, `FriendlyByteBuf.java`; `goldleaf-ADR-012`) | `folia-server/minecraft-patches/features/0013-Paper-Layer-1-network-io_uring-protocol-diagnostics-.patch` | `0` in hunk | `AntiExploitHardeningTest` | Local `impact` on `NbtAccounter` + `scan --profile security`; **PR: 1-line caller-isolation summary (disk saves untouched) + decode vs. save tests.** | Extract `NbtAccounter` and `FriendlyByteBuf` hunks so decode-time hardening stays isolated from disk-save quotas. | Minor extract |
| `P-14` | `M` | `Paper` | Deterministic daemon shutdown for RCON, Query, and bStats Metrics threads (`goldleaf-ADR-016`) | `folia-server/minecraft-patches/features/0054-GoldLeaf-daemon-RCON-Query-threads-and-pre-audit-sub.patch` (`161L`) + `folia-server/paper-patches/features/0018-GoldLeaf-daemon-bStats-Metrics-thread-and-shutdown-h.patch` (`73L`) | `0` | `ShutdownDrainLingeringThreadTest` | Local `diff` + `scan --profile s00x` (`S-002` socket/executor teardown); **PR: daemon thread + non-blocking socket close summary + shutdown test (split RCON/Query vs. bStats into 2 small PRs).** | Extract `GenericThread`, `QueryThreadGs4#stopNonBlocking`, `RconClient#stopNonBlocking`, `RconThread` (`CopyOnWriteArrayList` + socket close), and `Metrics.PaperMetrics#stopMetrics`; omit `PaperDiagnosticsSpi` audit hook. | Minor extract |
| `P-17` | `M` | `Paper` | Guard tick-thread synchronous chunk loads across entity movement, redstone/signal lookups, structure queries, and frontier block/fluid updates | `folia-server/minecraft-patches/features/0073-Paper-Layer-1-avoid-tick-thread-sync-chunk-loads-in-.patch` (`399L`) + `Entity#getBlockJumpFactor`/`getBlockSpeedFactor` hunk (`27L`) in `minecraft/0078` | `0` | `scripts/fuzz_folia.py` (`syncChunkLoads=0`, `20x20` differential vs. `folia-26.3-30`) + 15m 8-bot `16 blk/s` frontier soak (`SYNC_CHUNK_LOAD` `28 -> 0` across `66,681` generated chunks) | Local `diff` + `scan --profile s00x` (`S-005`); **PR: site list, `WorldGenRegion` `instanceof Level` invariant, and before/after `SYNC_CHUNK_LOAD` receipt.** | Ready as-is; all `BlockGetter`/`LevelReader` sites (`SignalGetter`, `Block`, `RedstoneWireBlock`, `StairBlock`, `FlowingFluid`, `SugarCaneBlock`, `CoralBlock`) gate `getBlockStateIfLoaded`/`getFluidIfLoaded` behind `level instanceof Level` because `WorldGenRegion#getChunkIfLoadedImmediately` requests `ChunkStatus.FULL` and throws during feature generation. Live `SugarCaneBlock#canSurvive` and `CoralBlock#scanForWater` return `true` on unloaded neighbors so chunk-border blocks defer instead of breaking or desiccating. | Ready |

### Wave 2: Pure-Java, Vanilla-Exact Performance

| ID | Tier | Target Repo | Candidate | GoldLeaf Source / Patch | GoldLeaf Refs | Existing Test & Benchmark Evidence | Local Pre-Flight & PR Attachment | Decouple & PR Notes | Status |
|---|---|---|---|---|---|---|---|---|---|
| `P-07` | `M` | `Paper` | `JigsawBoxOctree` for `JigsawPlacement` (`Shapes.EPSILON`-exact `AABB` octree) | `folia-server/src/main/java/io/papermc/paper/spi/JigsawBoxOctree.java` + `JigsawPlacement.java` hunk in `minecraft/0014` | `0` | `AmdahlWorldgenTracksTest` | Local `diff` + `scan --profile strict`; **PR: `1.0e-7` (`Shapes.EPSILON`) equivalence proof + compact before/after timing line.** | Extract standalone `JigsawBoxOctree` + `JigsawPlacement` diff with randomized epsilon-parity tests. | Minor extract |
| `P-08` | `L` | `Paper` | `NaturalSpawner` chunk-hinted Voronoi biome/structure lookups & inner-loop hoisting | `folia-server/minecraft-patches/features/0036-Paper-Layer-1-NaturalSpawner-lookup-chunk-hint-biome.patch` (`1245L`) | `0` | `NaturalSpawnerLookupParityTest`, `scripts/bench_multidim_mob_farms_ab.py` | Local `scan --profile strict` + `viz`; **PR (per split): seeded bit-exact parity + 3-dim mob-farm A/B table + collapsed AST/impact delta.** | Pure Java, zero GoldLeaf refs; split into (a) `BiomeManager`/`ChunkGenerator` chunk-hinted lookup and (b) `NaturalSpawner` loop hoisting. | Split & ship |
| `P-09` | `L` | `Paper` | `LazyUuidSet` & `TickThreadScratchPool` (`LivingEntity`, `PathFinder`, `NodeEvaluator`, entity push lists; `goldleaf-ADR-037`) | `paper/0012` (`25L`) + `minecraft/0032` (`1428L`) + `LazyUuidSet.java` + `TickThreadScratchPool.java` | `1` | `LazyEntityCollectionsTest`, `TickThreadScratchPoolTest`, `scripts/bench_entity_mspt_ab.py` | Local `scan --profile concurrency` + `viz`; **PR: split `LazyUuidSet` vs. scratch pools; collapsed thread-confinement diagram + re-entrancy test + alloc-rate table.** | Strip the single `dev.leafcraft.goldleaf` reference in `0032`; consider splitting `LazyUuidSet` into a tiny opener PR. | Minor clean |
| `P-10` | `S` | `Paper` | Non-allocating `CraftPlayer` inverted-visibility fast-path (`hasInvertedVisibility` / `canSeeByUuid`) | `folia-server/paper-patches/features/0015-GoldLeaf-fast-inverted-visibility-check-on-CraftPlay.patch` (`27L`) | `2` (`goldleaf$`) | `TrackerChunkViewerCacheTest` | Local `diff` + `impact` on `canSee`; **PR: 3-line summary + empty/inverted/per-UUID override tests (no diagram).** | Rename `goldleaf$` helper prefix to Paper naming convention. (Folia's `ConcurrentHashMap` `O(1)` empty fast-path companion is tracked separately under `F-17`.) | Trivial clean |
| `P-11` | `M` | `Moonrise` / `Paper` | Elliptical velocity + facing-direction player chunk prioritization (`goldleaf-ADR-020`) | `folia-server/src/main/java/ca/spottedleaf/moonrise/spi/PlayerChunkPrioritySpi.java` + `RegionizedPlayerChunkLoader.java` hunk in `minecraft/0013` | `0` | `PlayerChunkPrioritySpiTest`, `scripts/bench_goldleaf_bot_chunks.py` | Local `diff` + `scan --profile strict`; **PR: ray-monotonicity / inner-ring property test + elytra chunk-delivery p95 delta.** | Pure Java comparator preserving ray monotonicity and `areNeighboursGenerated` readiness without shrinking view distance. | Minor extract |
| `P-12` | `L` | `Moonrise` / `Paper` | Allocation-free `seenBy` + `TrackerChunkViewerCache` + `VersionedSeenBySet` + per-chunk `isChunkTracked` bitset on `NearbyPlayers.TrackedChunk` (`goldleaf-ADR-009`, `goldleaf-ADR-051`) | `TrackerChunkViewerCache.java` + `minecraft/0013`, `0050`, `0051`, `0052` | `goldleaf$` renames + `PaperRegionLocals` | `TrackerChunkViewerCacheTest`, `EntityTrackerScalingTest`, `BroadcastPacketEncoderTest` | Local `scan --profile concurrency` + `viz`; **PR: collapsed version-epoch invalidation AST diff + viewer parity tests + optional `atlas-map.html` link.** | Rename `goldleaf$` fields/methods to Paper/Moonrise conventions, replace `PaperRegionLocals` lookup with a direct field, and omit `GhostViewRingTracker` hooks in `0050`–`0052`. | Medium decouple |
| `P-13` | `M` | `Paper` | Vanilla-exact `HopperExactCache` (`goldleaf-ADR-013`) | `folia-server/src/main/java/io/papermc/paper/spi/HopperExactCache.java` + `HopperBlockEntity.java` hunks in `minecraft/0013`, `0050` | `0` | `HopperExactCacheTest` | Local `diff` + `scan --profile strict`; **PR: concise invalidation-key list (`changeCount`, `WeakReference`, `sectionEpoch`) + exhaustive `InventoryMoveItemEvent` parity tests.** | Optional / defer until Wave 1 and `P-07`..`P-10` land; Paper scrutinizes hopper event edge cases closely. | Optional |
| `P-15` | `M` | `Moonrise` / `Paper` | Fused single-pass union-box removal in `NearbyPlayers#removePlayer` (fixes mass-disconnect watchdog stalls) | `NearbyPlayers.java` hunk (`75L`) in `folia-server/minecraft-patches/features/0052-GoldLeaf-Layer-1-SPIs-pager-folio-seams-mass-disconn.patch` | `1` (`goldleaf$` call) | `NearbyPlayersMassDisconnectTest` | Local `diff` + `scan --profile s00x` (`S-002`); **PR: single-pass union-box summary + mass-disconnect parity/perf test.** | Replaces 6 per-`NearbyMapType` `TrackedPlayer#remove()` passes (`6x` `byChunk.get()` per chunk) with one union bounding-box pass and bitmask dispatch. Drop `chunk.goldleaf$clearViewerDeltas()` if `P-12` is not merged. | Minor extract |
| `P-16` | `L` | `Moonrise` / `Paper` | `RegionPoiSpatialIndex` primitive chunk-bucket POI index (`goldleaf-ADR-008`, `goldleaf-ADR-035`) | `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/RegionPoiSpatialIndex.java` + `PoiManager.java` (`0045`) + `RegionizedWorldData.java` (`0045`, `0050`) | Package rename + slot bind | `RegionPoiSpatialIndexTest` | Local `scan --profile strict` + `viz`; **PR: exact `(distSqr, chunkZ, chunkX, sectionY)` tie-break differential parity proof + villager POI scan delta.** | Zero GoldLeaf runtime deps; repackage into `ca.spottedleaf.moonrise.*` / `io.papermc.paper.*`, bind directly to `ServerLevel` (or `RegionizedWorldData` on Folia) instead of `GoldLeafRegionLocals`, and preserve fail-closed fallback to `PoiAccess`. | Medium decouple |

---

## 4. `PaperMC/Folia` Candidates

> **Retired starter (`F-01` dropped):** `folia-server/paper-patches/features/0011-Fix-deprecated-PluginDescriptionFile-usage-in-FoliaG.patch` was removed from Wave 1 because it only fixes `FoliaGlobalRegionScheduler#executeImmediate`, which is introduced by GoldLeaf's own `paper/0009` (deferred Wave 3 RFC `F-08`), not upstream Folia (`paper/0001-Region-Threading-Base.patch` has zero `getDescription()` calls). `paper/0011` is now folded under `F-08`, and `F-13` replaces it as the clean Wave 1 Folia starter PR.

### Wave 1: Folia Bugfixes & Hardening (Ship First)

| ID | Tier | Target Repo | Candidate | GoldLeaf Source / Patch | GoldLeaf Refs | Existing Test & Benchmark Evidence | Local Pre-Flight & PR Attachment | Decouple & PR Notes | Status |
|---|---|---|---|---|---|---|---|---|---|
| `F-13` | `S` | `Folia` | Thread-safe static caches in `MobGoalHelper.GENERIC_TYPE_CACHE` and `CraftSoundGroup.SOUND_GROUPS` | `folia-server/paper-patches/features/0017-GoldLeaf-thread-safe-static-caches-in-MobGoalHelper-.patch` (`49L`) | `0` | Needs standalone multi-thread `computeIfAbsent` JUnit test | Local `diff` + `scan --profile concurrency`; **PR: 3-line race summary + concurrent cache JUnit test (no diagram).** | Ideal first Folia PR. Replaces non-thread-safe `HashMap` static caches mutated concurrently by region threads with `ConcurrentHashMap`; strip `// GoldLeaf` comments only. | Ready (add JUnit) |
| `F-12` | `M` | `Folia` | Cross-region movement rollback (`Entity#setPosRaw`), null-safe `RegionizedWorldData$1#split`, `tickConnections` stale-snapshot & off-region disconnect rescheduling, and `handlePunch` raytrace region guard | `Entity.java` & `RegionizedWorldData.java` (`resolveSplitTarget`) hunks in `minecraft/0051` + `RegionizedWorldData.java` (`tickConnections`) & `ServerGamePacketListenerImpl.java` (`handlePunch`) hunks in `minecraft/0052` | `0` in hunks (`1` field omit) | `CrossRegionFlightAndDisconnectSafetyTest`, `scripts/bench_goldleaf_mixed_survival.py` | Local `diff` + `scan --profile s00x` (`F-001`, `S-002`, `S-004`); **PR: 4-bullet root-cause list + JUnit regression test (split into 1–2 small PRs if preferred).** | Fixes 4 upstream Folia `0001` bugs: `setPosRaw` mutating `chunkPosition` before `onMove()` throws, `tickConnections` checking `!isConnected()` before `contains(conn)`, unguarded `regionToData.get` in `split()`, and unguarded cross-region `CraftWorld#rayTrace` in `handlePunch`. Omit `goldleaf$owningWorldData` if not upstreamed. | Minor extract |
| `F-14` | `M` | `Folia` | Region thread-ownership (`F-001`) guards for AI goals, packet handlers, NBT/structure access, and `ServerLevel#getWatchdogStats` | `folia-server/minecraft-patches/features/0053-GoldLeaf-Folia-region-thread-ownership-guards-for-AI.patch` (`223L`) + `ServerLevel.java` & `ServerGamePacketListenerImpl.java` hunks (`44L`) in `minecraft/0060` | `0` in extracted hunks | Needs targeted off-region packet/AI/watchdog-stats JUnit tests | Local `diff` + `scan --profile s00x` (`F-001`); **PR: split into 2 small PRs (packet/command guards vs. AI/watchdog-stats) + off-region JUnit tests.** | Guards `BlockPredicate`, `BlockInput`, `BlockDataSource`, `ServerGamePacketListenerImpl` (command/structure/test/jigsaw/tag-query/sign/pick-item packets), `OwnerHurtByTargetGoal`, `Dolphin`, `StructureTemplate`, and avoids off-region `getCurrentWorldData()` NPE in `getWatchdogStats`. Drop `TELEPORT_FLAG_SILENT_HALO_TRANSFER` check in `ServerPlayer#placeSingleSync` and omit `0060`'s GoldLeaf `AcquirePoi` hunk. | Minor extract (add JUnit) |
| `F-15` | `S` | `Folia` | Null-safe `LevelTicks#split` orphaned-container guard & `merge` map clear | `LevelTicks.java` hunk (`89L`) in `folia-server/minecraft-patches/features/0052-GoldLeaf-Layer-1-SPIs-pager-folio-seams-mass-disconn.patch` | `0` | `LevelTicksSplitSafetyTest` | Local `diff` + `scan --profile s00x` (`S-002`, `S-004`); **PR: concise split-orphan summary + `LevelTicksSplitSafetyTest` (no diagram).** | Prevents NPE during region splits when an orphaned `LevelChunkTicks` container maps to a missing `regionToData` section (logs warning with sample coordinates, clears `onTickAdded`, skips entry) and clears source maps in `merge()`. | Minor extract |
| `F-16` | `M` | `Folia` | Region-safe, zero-allocation flush suspension (`ServerCommonPacketListenerImpl`, `MinecraftServer#tickChildren`, `Connection#send`; `goldleaf-ADR-050`) | `folia-server/minecraft-patches/features/0055-GoldLeaf-zero-allocation-region-thread-flush-suspens.patch` (`152L`) | `0` (`1` shard check omit) | `ConnectionPacketRingTest` (add standalone `ServerCommonPacketListenerImpl` flush-deferral test) | Local `diff` + `scan --profile concurrency`; **PR: collapsed `suspendingThread` / `deferredFlushPending` race-free re-check + multi-region flush test.** | Fixes `suspendFlushing()` where `!this.server.isSameThread()` did not apply on Folia region threads; switches to `suspendingThread == currentThread`, race-free `deferredFlushPending` re-check, `try/finally` resume, and thread-local `SUSPENDED_FLUSH_SCRATCH`. Omit `!player.isShardReplica` and align `Connection#send` overload to upstream Folia. | Minor extract |

### Wave 2: Concurrency, Scaling & Performance

| ID | Tier | Target Repo | Candidate | GoldLeaf Source / Patch | GoldLeaf Refs | Existing Test & Benchmark Evidence | Local Pre-Flight & PR Attachment | Decouple & PR Notes | Status |
|---|---|---|---|---|---|---|---|---|---|
| `F-02` | `S` | `Folia` | Workstation `4–8` core default tick-thread curve in `TickRegions#getTickThreads` (`goldleaf-ADR-003`) | `TickRegions.java` hunk in `folia-server/minecraft-patches/features/0012-Paper-Layer-1-LeafShard-region-fencing-migration-and.patch` | `0` | `TickThreadAutoTunerTest`, `scripts/bench_paper_vs_folia.py` | Local `diff`; **PR: compact core-count table (`1..64` + explicit override invariance) + 4–8 core throughput delta (no diagram).** | Extract `getTickThreads` curve only (no shard hooks); zero behavior change when `threaded-regions.threads > 0`. | Minor extract |
| `F-03` | `M` | `Folia` | Deferred `RegionizedWorldData` allocation on ephemeral `0 <-> 1` region creation (`goldleaf-ADR-003`) | `TickRegions#onRegionCreate` hunk in `minecraft/0012` | `0` | `RegionShellPoolTest`, `ContextualRegionSplitTest`, `scripts/bench_paper_vs_folia.py` | Local `impact` on `getData()`/`onRegionCreate()` + `scan --profile concurrency`; **PR: activation-path guarantee + ephemeral churn GC-pause delta.** | Extract standalone from `0012`; confirm every activation path materializes `RegionizedWorldData` before first tick. | Minor extract |
| `F-04` | `M` | `Folia` | Zero-lambda FIFO-safe uncontended `Connection` send fast-path (`AtomicBoolean` CAS) | `Connection.java` hunk in `folia-server/minecraft-patches/features/0041-Paper-Layer-1-zero-lambda-Connection-hot-loop-allocs.patch` | `0` | `ConnectionZeroLambdaAndAllocTest` | Local `scan --profile concurrency`; **PR: collapsed `flushingQueue` CAS / `pendingActions` Mermaid lock matrix + multi-producer FIFO stress test.** | Extract `Connection.java` hunk only; restores lock-free direct send where stock Folia disabled Paper's immediate send. | Minor extract |
| `F-05` | `L` | `Folia` | `0 -> 1` `WakeupCoalescer` & bounded short-slice `runTasks()` preemption (`goldleaf-ADR-002`) | `folia-server/minecraft-patches/features/0015-Paper-Layer-1-sub-tick-short-slice-preemption-and-mi.patch` (`324L`) | `0` | `SubTickInterruptSchedulerTest`, `MidTickReadDrainTest`, `RegionizedChunkTaskDrainBudgetTest` | Local `scan --profile concurrency` + `viz`; **PR: collapsed clear-before-drain / re-arm Mermaid + concurrent burst & p99 tail-latency results + optional `atlas-map.html`.** | Strip any GoldLeaf-specific comments; eliminates futex storms and bounds `p99` inter-tick starvation. | Ready |
| `F-06` | `L` | `Folia` | Level `34..44` unloaded regionizer stub deferral with CAS promotion (`goldleaf-ADR-039`) | `ChunkHolderManager.java` & `NewChunkHolder.java` hunks in `minecraft/0041` + `minecraft/0042` (`70L`) | `0` | `RegionizerStubDeferralAndFanOutTest` | Local `scan --profile concurrency` + `viz`; **PR: collapsed `paper$ensureInRegioniser` CAS lock matrix + concurrent direct-ticket/load/save promotion test + optional `atlas-map.html`.** | Extract `ChunkHolderManager` + `NewChunkHolder` hunks together with unit test proving direct-ticket promotion safety. | Minor extract |
| `F-07` | `L` | `Folia` | Enriched lock-free `FoliaWatchdogThread` region diagnostics (`goldleaf-ADR-011`) | `FoliaWatchdogThread.java` hunk in `minecraft/0013` + `WatchdogDiagnosticsRegistry` / `WatchdogContextContributor` | Low | `WatchdogAndErgonomicsTest` | Local `scan --profile concurrency` + `viz`; **PR: lock-free dump-path guarantee + fault-isolation test + optional `atlas-map.html`.** | Extract into `io.papermc.paper.*` without `GoldLeafConfig` dependency; emphasize lock-free, fault-isolated dumps. | Low–Medium |
| `F-17` | `S` | `Folia` | `O(1)` empty fast-path (`FastEmptyConcurrentMap`) on Folia's `CraftPlayer#invertedVisibilityEntities` | `folia-server/paper-patches/features/0016-GoldLeaf-O-1-empty-fast-path-on-CraftPlayer-inverted.patch` (`87L`) | `1` (`goldleaf$`) | Needs lightweight concurrent `put`/`remove`/`clear`/`isEmpty` JUnit test | Local `diff` + `scan --profile concurrency`; **PR: 3-line summary + concurrent empty-flag JUnit test (no diagram).** | Folia-specific companion to `P-10`: upstream Folia uses `ConcurrentHashMap` for `invertedVisibilityEntities`, whose `isEmpty()`/`containsKey()` hits `sumCount()` on the tracker hot path. Omit `goldleaf$canSeeByUuid` hunk if `P-10` is not yet merged. | Trivial clean |

---

## 5. Context-Dependent Upstream PR Templates (Write in Your Own Words)

Pick the smallest template matching the candidate's `Tier` (`S`, `M`, or `L`). **Write every sentence yourself**, delete any line that repeats what is already obvious from the git diff, and omit the AI disclosure line only if no AI tools were meaningfully involved.

### 5.1 Tier `S`: Minimal Bugfix / Cleanup (Target: 3–6 lines)
````markdown
<1–2 sentences in your own words: what breaks today and what this patch changes.>

**Testing:** `./gradlew :<module>:test --tests "<TestClass>"` (failed before patch, passes after).

*AI disclosure: AI tools assisted with extracting the patch and drafting the unit test; I reviewed every line and ran the verification above.*
````

### 5.2 Tier `M`: Focused Hardening / Single-Class Concurrency or Performance (Target: 8–14 lines)
````markdown
<2–3 sentences in your own words: concrete problem, fix/invariant, and why vanilla/API semantics are unchanged.>

**Verification:**
- `./gradlew :<module>:test --tests "<TestClass>"` — <pass summary; equivalence bound or stress iterations>
- <Optional 1-line before/after benchmark or caller-isolation result>

<!-- Optional: include ONLY if a lock/CAS matrix or invalidation graph saves review time -->
<details>
<summary>Shared-State / AST Diff (`corpus-atlas`)</summary>

```mermaid
<!-- paste minimal output from `python3 scripts/repo_ast.py diff main...HEAD` -->
```

</details>

*AI disclosure: AI tools assisted with drafting code/tests; I designed/verified the invariants, reviewed the full diff, and ran all tests locally.*
````

### 5.3 Tier `L`: Multi-File / Regionizer / Moonrise Performance (Target: 15–22 lines + collapsed proofs)
````markdown
### Problem & Approach
- <1–2 concise bullets stating the bottleneck or concurrency bug and the exact invariant preserved>
- <Scope boundary: e.g., zero API/vanilla behavior changes, split from larger refactor>

### Verification & Benchmarks
- **Tests:** `./gradlew :<module>:test --tests "<TestClass>"` — <parity / multi-thread CAS stress summary>
- **Benchmark** *(JDK `<ver>`, `<CPU>`, `<flags>`)*: `<metric>` `<baseline>` -> `<patched>` (`n=<samples>`)

<details>
<summary>AST / Lock Matrix & Consequence Summary (`corpus-atlas`)</summary>

- `repo_ast.py scan --profile <prof> --check`: `CLEAR` (`new_findings=0`, `discharged=<n>`)
- `repo_ast.py impact`: `<N>` direct callers, `<M>` 2-hop dependents, `0` new cycles
- Interactive diff map (`atlas-map.html`, optional): `<artifact link>`

```mermaid
<!-- paste output from `python3 scripts/repo_ast.py diff main...HEAD` -->
```

</details>

*AI disclosure: AI tools assisted with patch extraction, test scaffolding, and static verification; I personally reviewed every hunk, verified the concurrency/parity invariants, and ran all tests and benchmarks.*
````

---

## 6. Deferred Wave 3 RFCs (Not in Initial Push)

Open as concise, human-written upstream RFC issues only after Wave 1–2 PRs establish review rapport (attach an optional `corpus-atlas viz` `atlas-map.html` Architecture Delta Card or `impact` caller count when cross-module scope needs discussion):
- `F-08`: Immediate inter-tick execution on `EntityScheduler` & `GlobalRegionScheduler` + `AsyncReadRouter` (`folia-api/0005`, `paper/0010`, `paper/0012` deprecation cleanup, `paper/0024` mid-teleport starvation guard, `goldleaf-ADR-002`; tests: `AsyncReadRouterTest`, `TieredChunkReadRouterAdr002Test`).
- `F-09`: Contextual Empty-Halo Seam Split & phase-split read-only `NaturalSpawner` fan-out (`minecraft/0045`, `goldleaf-ADR-041`; tests: `ContextualRegionSplitTest`, `ParallelNaturalSpawnerProposalTest`).
- `F-10`: Missing region-safe Bukkit API completions (`CraftScoreboard`, `CraftServer#createWorld`/`unloadWorld`, off-region `getTPS`, intra-region `CraftPlayer#teleport0` extracted from `paper/0016` without the compat SPI; tests: `ConcurrentCraftScoreboardTest`, `WorldLifecycleRegionSafetyTest`, `GlobalStatusPlaneTest`, `IntraRegionTeleportFastPathTest`).
- `F-11`: Per-player chunk-gen backpressure (`RegionizedPlayerChunkLoader` in `minecraft/0014`, `goldleaf-ADR-012`; tests: `RegionChunkPacerTest`).
- `F-18`: `RegionLocal<T>` extension slots & `RegionTickPhaseSpi` lifecycle bus (`goldleaf-ADR-046`; `io.papermc.paper.threadedregions.spi.RegionLocal*`, `RegionTickPhaseSpi`, `minecraft/0051`–`0053`; tests: `RegionLocalLifecycleTest`, `RegionTickPhaseBusTest`).
- `F-19`: Built-in region-aware Spark profiler enablement (`minecraft/0057` `70L` + `paper/0025` `45L` + `io.papermc.paper.spark.RegionizedSparkPlugin`; tests: `RegionizedSparkTest`, `RegionizedSparkTestSuite`).

---

## 7. Explicitly Excluded (Keep in GoldLeaf)

Do not propagate upstream:
- **Native `.lca` storage, direct-section residency, non-hydrating streaming, Ghost View-Ring, off-heap lease groups, and QSBR off-heap overlays** (`minecraft/0012,0025,0028,0034,0035,0040,0044,0048,0049,0059,0060,0062`, plus `.lca`/Ghost/pager hunks in `0051`–`0053`).
- **Native C11/SIMD and OpenCL/Vulkan GPU worldgen / steady-state compute offload, tickless entity dormancy, and collision-capping slabs** (`minecraft/0022,0023,0027,0029,0036,0038,0041,0046,0058`, `folia-server/native/*`, plus tickless/slab hunks in `0051`–`0053`).
- **Multi-node `LSHD` / `Quicksilver` sharding and cross-seam halo fencing** (`0013` shard hooks, `paper/0014` halo fence, `minecraft/0030–0032,0047`).
- **Test-and-report preflight & load-time Paper-plugin compatibility engine** (`paper/0008` preflight wiring, `paper/0016,0021–0023`, `goldleaf-ADR-007`, `goldleaf-ADR-018`, `goldleaf-ADR-044`).
- **GoldLeaf branding, CLI entry points, default tuning, dynamic sim-distance, secure-seed, chat-signing disable, and technical client protocols** (`paper/0007,0009,0011,0015`; `minecraft/0021,0024,0039,0050`).
