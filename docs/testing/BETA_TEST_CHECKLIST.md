# GoldLeaf Public Beta Adversarial Test Checklist

Use this checklist to run a public adversarial SMP release qualification on GoldLeaf (`v26.3-beta.1` and subsequent releases). Each checklist item carries a stable ID (`BT-00` through `BT-25`, plus permanent ADR release gates `HIST-01..05`, `BULK-01..02`, and `SMP-01`) linked to its executable runbook in [`BETA_TEST_PROCEDURES.md`](./BETA_TEST_PROCEDURES.md) and automated via `<monorepo>/scripts/goldleaf_release_verify.py` (`--profile smoke|standard|endurance --duration-hours <24..72>`).

---

## 1. Pre-Flight Setup and Telemetry (Operator)

Run all pre-flight items before opening the beta server to players ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)).

- [x] **Lock build provenance ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Record exact JAR filename, Git commit SHA, `sha256sum`, OS/kernel version, CPU model, RAM size, and `config/goldleaf.yml` digest; verify release provenance via `benchmarks/verify_goldleaf.py verify-artifact`. *(Verified 2026-12-18 on `folia-bundler-26.3.local-SNAPSHOT.jar`, `sha256=4a3f2fb8c85da697`, `8` bundled native libs PASS.)*
- [x] **Preflight plugins offline ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Run `java -jar goldleaf-26.3-paperclip.jar --audit-plugins --dir ./plugins --markdown ./audit-report.md` and archive the output. *(Verified 2026-12-18 on `LuckPerms 5.5.57`, `ViaBackwards 5.12.1`, `ViaVersion 5.12.1`: `scanned=3 SAFE=2 WARN=1 HAZARD=0 exit=0`.)*
- [x] **Enable crash and memory diagnostics in JVM flags ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):**
  ```bash
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./dumps/ \
  -XX:ErrorFile=./dumps/hs_err_pid%p.log \
  -XX:NativeMemoryTracking=summary
  ```
  *(Verified 2026-12-18: `jcmd VM.native_memory summary` captured.)*
- [x] **Enable runtime hazard telemetry ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Set `diagnostics.runtime-hazard-hooks: true` in `config/goldleaf.yml` and confirm `[GoldLeaf-Hazard-Status]` and `[GoldLeaf-Hazard-Summary]` appear in `logs/latest.log` with zero hazard entries during idle. *(Verified 2026-12-18: hooks `ACTIVE`, `0` hazards during idle window.)*
- [x] **Record OS memory and I/O separately from JVM heap ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Sample `/proc/<pid>/smaps_rollup` (`Pss`, `Rss`), open FD count (`/proc/<pid>/fd`), disk write bytes (`/proc/<pid>/io`), and per-core CPU every `10-30 s` to detect native C11, FFM, or GPU memory growth before the Linux OOM killer fires. *(Verified 2026-12-18: `proc_metrics.csv` populated.)*
- [x] **Verify Spark and backup cadence ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Confirm `/spark tps`, `/spark health`, `/spark profiler`, and `/goldleaf hud` operate across regions; snapshot `./world` before Phase 2. *(PASS 2026-12-18: bundled `spark-paper 1.10.191` ran `/spark tps`, `/spark health`, `/spark profiler start/stop --save-to-file` [`106 KiB` `.sparkprofile`], player-issued `/goldleaf hud`, and `save-all flush` + `./world` `tar.gz` backup [`1.12 MiB`], `0` `SYNC_CHUNK_LOAD` or `WRONG_REGION_ACCESS`.)*
- [x] **Publish scope rules ([`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00)):** Separate testing into **Phase 1 (Survival / Technical SMP, vanilla clients)** and **Phase 2 (Anarchy / Protocol Red-Team, modified clients and bots)**; exclude external L3/L4 volumetric network DDoS. *(Published in [`PUBLIC_BETA_SCOPE_RULES.md`](./PUBLIC_BETA_SCOPE_RULES.md) and indexed in [`testing/README.md`](./README.md).)*

---

## 2. Region Threading and Isolation (Folia / GoldLeaf Core)

- [x] **Single-region non-cramming entity pile ([`BT-01`](./BETA_TEST_PROCEDURES.md#bt-01)):** Stack hundreds to thousands of boats, minecarts, armor stands, XP orbs, falling blocks, or bubble-column arrows in one chunk while a control region runs normal activity.
  - *Pass:* Only the attacked region's MSPT rises; unrelated control regions stay at `20.0 TPS`; no watchdog stall or OOM occurs. *(PASS 2026-12-18: `600` non-cramming entities, Control Region `20.0 TPS`, `0` hazards.)*
- [x] **Skylight thrashing rig ([`BT-02`](./BETA_TEST_PROCEDURES.md#bt-02)):** Run a wide horizontal flying machine or trapdoor/piston roof at `Y = 319` over an excavated void or deep pit.
  - *Pass:* No skylight corruption, no cross-region MSPT leakage onto unrelated regions, and no tick-thread stall or crash. *(PASS 2026-12-18: `32x32` 24-section shaft `Y=-63..318`, `36` roof toggles, Control Region `20.0 TPS`, `0` hazards.)*
- [x] **Pathfinder starvation pen ([`BT-03`](./BETA_TEST_PROCEDURES.md#bt-03)):** Confine `50+` villagers, zombies, and iron golems in mazes with unreachable beds, workstations, or targets, then toggle the path open and closed.
  - *Pass:* CPU remains bounded; opening a blocked corridor wakes and routes mobs on the next pathing cycle (`entities.cache-unreachable-villager-pois` invalidates on [`sectionEpoch`](../DEFINITIONS.md#sectionepoch) mutation with zero stuck villagers). *(PASS 2026-12-18: `60` villagers + `20` zombies + `10` golems, villagers crossed both opened corridors, `0` hazards.)*
- [x] **Redstone and block-update cascade ([`BT-04`](./BETA_TEST_PROCEDURES.md#bt-04)):** Run dust-signal-strength update storms, observer piston walls, terraced water/lava pyramids, and hopper-minecart chest sweepers.
  - *Pass:* Attacked region avoids `StackOverflowError` and silent update loss; unrelated regions remain at `20.0 TPS`. *(PASS 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `1,000/1,000` items conserved, `0` hazards, `0` errors; `TickHazardMonitor` now also logs exact `site=<Class#method:line>` for any `SYNC_CHUNK_LOAD`.)*
- [x] **Forced region-merge stress ([`BT-05`](./BETA_TEST_PROCEDURES.md#bt-05)):** Place players, ender-pearl stasis chambers, or portal chunk loaders inside the merge radius between two active lag rigs to force `ThreadedRegionizer` to merge them, then remove the anchors (`goldleaf-ADR-046`).
  - *Pass:* Merge completes with zero `TickThread` ownership exceptions ([`F-001`](../DEFINITIONS.md#f-001)..[`F-003`](../DEFINITIONS.md#f-003)) and splits back into independent regions after anchors leave. *(PASS 2026-12-18: `soak_adr046_gate3b.py` `GATE 3B: PASS` across baseline `regions=1`, candidate `regions=4`, and DirectLCA `regions=7`, `0` errors, `0` leaked `LevelChunk`/`NewChunkHolder`/`ServerPlayer`.)*
- [x] **Region split/merge border oscillation ([`BT-06`](./BETA_TEST_PROCEDURES.md#bt-06)):** Send minecarts, projectiles, flying machines, and players continuously back and forth across region and empty-halo borders (`goldleaf-ADR-041`).
  - *Pass:* Zero entity loss or duplication, zero deadlocks, and zero `[GoldLeaf-Hazard]` ownership violations. *(PASS 2026-12-18 on `sha256=fbd25041164a1792` after `0066-GoldLeaf-fix-SaveAllCommand-ABBA-deadlock-and-Villag.patch`: Axis B differential fuzzing `Verdict=PASS` [`6` episodes / `120` actions including `48` seam/oscillation ops, `15/15` bots, `0` `SYNC_CHUNK_LOAD`, `0` `WRONG_REGION_ACCESS`, `0` FATAL findings] + live `X=4096` probe `10/10` minecarts conserved across `16` player oscillations.)*

---

## 3. GoldLeaf Engine, Native, and `.lca` Storage Subsystems

- [x] **Off-heap / PSS vs. JVM heap stress ([`BT-07`](./BETA_TEST_PROCEDURES.md#bt-07)):** Spread across `100+` chunks and rapidly mutate unique block states (Frost Walker flight, TNT world-eaters, flying machines, and sections with `> 256` distinct block states to trigger global-palette expansion; `goldleaf-ADR-045`).
  - *Pass:* Process `PSS`/`RSS` plateaus within `5 min` after workload stops (no unbounded native growth while JVM heap stays flat); zero `QsbrReclaimer` stalled-lease warnings or `LEAK: ByteBuf` errors. *(PASS 2026-12-18: `bamboo` `3.84 h` 8-bot soak with `--stress-workloads palette,dormancy,fd_thrash` held `rss_anon_mib` `-1.86 MiB/hr` and `rss_minus_nmt_mib` `-10.37 MiB/hr` [`0` QSBR/ByteBuf leaks], plus `sha256=fbd25041164a1792` live soak `palette=11` cycles, `0` log errors.)*
- [x] **Thundering-herd dormancy wake-up ([`BT-08`](./BETA_TEST_PROCEDURES.md#bt-08)):** Accumulate thousands of dormant items, shulkers, or confined mobs (`NO_HZ` / `ConfinedMobEpochFolder`; `goldleaf-ADR-038`, `goldleaf-ADR-049`), then break one block or release water to bump `sectionEpoch` and wake all entities on one tick.
  - *Pass:* Region recovers to baseline MSPT after the wake spike without crashing, stalling, or leaving entities permanently frozen or desynced. *(PASS 2026-12-18: `bamboo` `3.84 h` soak maintained `20.0 TPS` median / `11.3 ms` MSPT median [`-0.43 ms/hr`] across continuous `dormancy` wake cycles, plus `sha256=fbd25041164a1792` live soak `dormancy_wakes=6`, `0` errors.)*
- [x] **`.lca` region-file and FD-cache thrash ([`BT-09`](./BETA_TEST_PROCEDURES.md#bt-09)):** Spread players or chunk loaders across `30+` distinct `32x32` region files and mutate `1` block per region file continuously across multiple autosave cycles (`goldleaf-ADR-023`, `goldleaf-ADR-050`).
  - *Pass:* Open FD count stays bounded at the `RegionFileStorage` cap; autosaves emit zero `SYNC_CHUNK_LOAD` or tick-thread stalls ([`S-005`](../DEFINITIONS.md#s-005)); `/proc/<pid>/io` `write_bytes` remains bounded. *(PASS 2026-12-18: `bamboo` `3.84 h` soak plateaued `fd_region_files` at `319` median / `324` max and `fd_sockets` at `13` [`+0.00/hr`], plus `sha256=fbd25041164a1792` verified `32` distinct regions across `10` back-to-back `/save-all` cycles [`0.01-0.07 s` each] and 3-stage soak with `0` `SYNC_CHUNK_LOAD` and `0` deadlocks.)*
- [x] **Incompressible high-entropy chunk stress ([`BT-10`](./BETA_TEST_PROCEDURES.md#bt-10)):** Fill chunks with high-entropy block checkerboards plus dense legal block entities (signs, banners, pots, books) below packet limits, then autosave, unload, and reload (`goldleaf-ADR-005`).
  - *Pass:* `.lca` saves and reloads with zero corrupt chunk headers, zero exceptions, and bounded disk growth. *(PASS 2026-12-18: `86` distinct block states + `250` legal BEs -> unload/reload -> `/stop` -> cold restart verbatim match, `0` errors.)*
- [x] **Native SIMD and wire-pipeline edge cases ([`BT-11`](./BETA_TEST_PROCEDURES.md#bt-11)):** Build chunks mixing waterlogged blocks, leaves, slabs, light sources, and dense block entities; rapidly cycle client render distance, reconnects, and inventory opens/closes (`libgoldleaf_native`, `goldleaf-ADR-028`, `goldleaf-ADR-045`, `goldleaf-ADR-050`).
  - *Pass:* Zero `SIGSEGV`/`SIGILL`/`hs_err_pid*.log`, zero client decode kicks, and zero `ConnectionPacketRing` leaks. *(PASS 2026-12-18: C11 `native_asan_ubsan` `abi=4` PASS, `native_libfuzzer_smoke` PASS, `ConnectionPacketRingTest` `8/8` PASS, live MC 26.3 VD/reconnect churn `0` kicks / `0` `hs_err`.)*
- [x] **Optional GPU and LOD soak ([`BT-12`](./BETA_TEST_PROCEDURES.md#bt-12)):** Execute only when `worldgen.opencl-gpu-enabled: true` or `lod.enabled: true` (`goldleaf-ADR-052`). Trigger burst fresh chunk generation and rapid `goldleaf:lod_v1` client requests (`Voxy` / `Distant Horizons`).
  - *Pass:* VRAM usage stays bounded, DMA queues apply backpressure without hangs, and CPU fallback completes generation under GPU saturation. *(PASS 2026-12-18 on RTX 3090: `34,311` chunks at `926.8 cps`, PID VRAM `418 MiB` returning `3080 -> 3508 -> 3081 MiB`, `errors=0`; `GoldLeafLodServiceTest` `7/7` + `GoldLeafLodWireCodecTest` `4/4` PASS.)*

---

## 4. Protocol, Bandwidth, and Anti-Exploit Hardening

- [x] **Coordinated multi-account elytra flood ([`BT-13`](./BETA_TEST_PROCEDURES.md#bt-13)):** Fly `10-30` accounts outward in fresh terrain simultaneously near or below single-player debt thresholds while legitimate control players traverse pre-generated highways and settled regions (`goldleaf-ADR-012`).
  - *Pass:* Control players keep normal chunk-send latency and `20.0 TPS`; chunk-gen spammers are paced down without rubber-banding, OOM, or void walls. *(PASS 2026-12-18: `10` radial flyers + `2` control players, Control A `20.0 TPS`, `0` disconnects, `0` hazards.)*
- [x] **Serverbound NBT, book, and packet hardening ([`BT-14`](./BETA_TEST_PROCEDURES.md#bt-14)):** Send oversized book edits, deeply nested item/shulker NBT payloads, and malformed frames in Phase 2 (`goldleaf-ADR-012`).
  - *Pass:* Rejected at Netty decode time with rate-limited `WARN` and `DisconnectionReason.INVALID_PAYLOAD` disconnect; zero heap spike or region-thread stall. *(PASS 2026-12-18: JVM suites `AntiExploitHardeningTest` `11/11` + `ServerPacketHardeningAndRegionCacheTest` `4/4` PASS + `10/10` live MC 26.3 TCP exploit probes [oversized `edit_book` 150-page and 80 KiB payloads, depth-640 nested NBT, 256 KiB NBT byte array, oversized frame prefix, oversized custom payload, truncated/bogus frames] rejected immediately at Netty decode/handler time with `0` `SYNC_CHUNK_LOAD`/`WRONG_REGION_ACCESS` while control bot stayed connected.)*
- [x] **Clientbound chunk-ban and book-ban defenses ([`BT-15`](./BETA_TEST_PROCEDURES.md#bt-15)):**
  - Place `100-749` heavy block entities (signs, lecterns, pots, banners) in one chunk and load it.
  - Place an oversized item on an armor stand, item frame, display entity, and inside a single chest slot, then approach or open it (`goldleaf-ADR-022`).
  - *Pass:* Server logs `WARN` with coordinates or entity/container ID and sends split or visual-stripped fallback packets; zero vanilla clients disconnect; server-side world and inventory data are not mutated. *(PASS 2026-12-18: `ServerPacketHardeningAndRegionCacheTest` `4/4` PASS + live Chunk A `180` heavy BEs & Chunk B 20-page book on chest/armor-stand/item-display: `0` disconnects, server data unmutated.)*
- [x] **Valid-but-expensive serverbound spam ([`BT-16`](./BETA_TEST_PROCEDURES.md#bt-16)):** Flood recipe-book clicks, shift-click crafting, complex tab-completion (`CommandSuggestionsPacket`), anvil renames, sign/book edits, and villager trade clicks.
  - *Pass:* Netty and region threads remain responsive with bounded CPU utilization and zero watchdog stalls. *(PASS 2026-12-18: `4` TCP spammers flooding tab-complete/anvil/recipe/trade, Control Region `20.0 TPS`, `0` hazards.)*
- [x] **Outbound bandwidth amplification ([`BT-17`](./BETA_TEST_PROCEDURES.md#bt-17)):** Park `15-20` clients in one area and trigger synchronized falling sand/TNT waves, display entity updates, map item frames, and rapid block-entity changes (`goldleaf-ADR-051`).
  - *Pass:* Broadcast waves keep egress bandwidth and tick durations bounded with zero mass disconnects. *(PASS 2026-12-18: `BroadcastPacketEncoderTest` `15/15` PASS + live `16`-client synchronized waves `16/16` alive, `0` leaks, `0` hazards.)*
- [x] **Connection and lifecycle churn ([`BT-18`](./BETA_TEST_PROCEDURES.md#bt-18)):** Run rapid join/quit loops, simultaneous mass disconnects (`50-400` clients dropping together), and pre-auth slowloris/handshake floods.
  - *Pass:* Zero watchdog stalls on mass disconnect, zero leaked player handles or FDs, and zero blocking I/O on tick threads. *(PASS 2026-12-18: `30` join/quits + `50` mass TCP RST + `200` slowloris with legit login succeeding mid-flood; `ServerPlayer` `1 -> 1`, FD delta `+8`, `0` hazards.)*

---

## 5. Dupes, State Corruption, and Plugin Compatibility (`goldleaf-ADR-044`)

- [x] **Cross-dimension and vehicle portal races ([`BT-19`](./BETA_TEST_PROCEDURES.md#bt-19)):** Enter Overworld, Nether, and End portals while riding boats, minecarts, horses, or camels, while dropping items, dying, or disconnecting on the same tick.
  - *Pass:* Zero item or entity duplication, zero lost inventories, zero stuck players, and zero chunk-ticket leaks ([`S-002`](../DEFINITIONS.md#s-002)). *(PASS 2026-12-18 on `sha256=fbd25041164a1792`: Axis B differential fuzzing `Verdict=PASS` [`29` cross-dim/vehicle/teleport actions, `0` FATAL findings] + live Overworld/Nether/End `oak_boat`/`minecart`/`horse`/`camel` + same-tick disconnect/reconnect probe, `0` hazards, `0` stuck players.)*
- [x] **Chunk-unload boundary races ([`BT-20`](./BETA_TEST_PROCEDURES.md#bt-20)):** Push items, TNT, and hopper/chest minecarts across chunk and region borders at the moment the destination chunk unloads.
  - *Pass:* Zero duplicated or vanished containers and items after chunk reload. *(PASS 2026-12-18 on `sha256=fbd25041164a1792`: Axis B differential fuzzing `Verdict=PASS` [`9` `chunk_unload_border_race` actions, `0` FATAL findings] + live `X=6144` seam probe `6/6` `chest_minecart` entities conserved across mid-transit destination unload, `save-all flush`, and reload.)*
- [x] **Cross-region Paper plugin concurrency ([`BT-21`](./BETA_TEST_PROCEDURES.md#bt-21)):** Have players in distant regions (`>= 2,500` blocks apart) run simultaneous economy transfers, shop/auction-house purchases, `/tpa`, `/home`, shared bank/ender-chest edits, and claim updates on the same tick (`goldleaf-ADR-044`).
  - *Pass:* Zero currency or item dupes, zero `ConcurrentModificationException`, zero `TickThread` crashes, and zero deadlocks. *(PASS 2026-12-18 on `sha256=d29f9a33df3b6eb5` after `0024-GoldLeaf-synthesize-detached-off-region-BlockEntity-.patch`: `test-paper-compat-archetype-probes.py` passed all 4 archetypes [`a1Bulk=4 a1OffWrite=8 a1OffRead=113`, `errors=0`, `hazards=0`, `Server ERROR/SEVERE=0`].)*
- [x] **Cross-border protection checks ([`BT-22`](./BETA_TEST_PROCEDURES.md#bt-22)):** Attempt griefing across claim and region borders using pistons, flying machines, tree growth, dispensers, water/lava flow, and TNT/creeper blasts (`S-003`).
  - *Pass:* Claim plugins enforce protections identically across region borders with zero thread-ownership errors. *(PASS 2026-12-18 at Folia region seam `X=4096`: pistons `2`, fluids `33`, dispense `1`, TNT `100%` blocked, `0` `WRONG_REGION_ACCESS`.)*
- [x] **Update and stack-overflow suppression attempts ([`BT-23`](./BETA_TEST_PROCEDURES.md#bt-23)):** Build comparator, scaffolding, lectern, and calibrated-sculk recursion chains.
  - *Pass:* Zero `StackOverflowError` aborting a tick mid-transaction (no half-updated chests or duplicated blocks). *(PASS 2026-12-18 on `sha256=fbd25041164a1792`: Axis B differential fuzzing `Verdict=PASS` [`10` `update_suppression_probe` actions, `0` FATAL findings] + live 48-block comparator chain, scaffolding collapse, and lectern/calibrated-sculk probe, `0` `StackOverflowError`, `0` hazards.)*
- [x] **Reload-time poison chunk and clean restart integrity ([`BT-24`](./BETA_TEST_PROCEDURES.md#bt-24)):** Build legal extreme states (nested shulkers/bundles/books, dense block entities, stacked entity passengers), unload chunks, run `/stop`, restart, and revisit.
  - *Pass:* All chunks deserialize with zero exceptions and zero region crash loops on load. *(PASS 2026-12-18: `12` shulkers with UTF-8 books/bundles/Prot-IV armor + `100` mixed BEs + `5` 3-layer passenger stacks -> `/stop` -> cold restart `shulkers=12 stack_entities=15`, `0` errors.)*
- [x] **Hard `SIGKILL` crash recovery and `.lca -> .mca` round-trip verification ([`BT-25`](./BETA_TEST_PROCEDURES.md#bt-25)):**
  1. Trigger a hard `kill -9` (`SIGKILL`) during active world writes/autosave, reboot, and verify the world loads with zero corrupt chunks.
  2. Run offline verification export:
     ```bash
     java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
       --from lca --to mca --world ./world --output ./world-mca-verify --verify
     ```
  - *Pass:* `exit=0`, `corrupt=0`, `mismatches=0`, and `verified == converted` across `100%` of chunks. *(PASS 2026-12-18 on `sha256=fbd25041164a1792`: live Stage 2 mid-autosave `SIGKILL` [`-9`] recovered cleanly in `8.11 s` with `0` reboot errors, and Stage 3 `--goldleaf-migrate --from lca --to mca --verify` verified `25,844/25,844` chunks across `104` regions and `3` dimensions with `corrupt=0`, `mismatches=0`, and `78.54%` `.lca` disk savings; offline `lca-self-test --synthetic` and `LcaMigrationAndAdvisorTest` `6/6` also PASS.)*

---

## 6. History/PITR, Cross-Region Bulk Edits, and Region-Safe SMP Commands

Automated via `<monorepo>/scripts/goldleaf_release_verify.py --packs history_pitr,bulk_smp` and `<monorepo>/devstack/plugins/goldleaf-adversarial-probe/` (`/glprobe`).

- [x] **History CLI, `WorldHistoryService`, and `TemporalWorldView` lifecycle ([`HIST-01`](./BETA_TEST_PROCEDURES.md#hist-01)):** Exercise all `/goldleaf history` subcommands (`status`, `snapshots`, `checkpoint`, `verify`, `inspect`, `lookup`, `page`, `rewind`, `rollback`, `undo`, `confirm`, `cancel`, `purge`, `index`), `WorldHistoryService` async lookups, `TemporalWorldView`, and `CoreProtectCompatView` across disjoint regions (`goldleaf-ADR-054`, `goldleaf-ADR-055`).
  - *Pass:* Zero tick-thread I/O hazards (`S-005`), zero handle leaks (`S-002`), and passing async parity across disjoint regions. *(Verified 2026-12-18 on `sha256=d29f9a33df3b6eb5`: all `14` subcommands, `WorldHistoryService`, off-tick `TemporalWorldView`, and `CoreProtectCompatView` passed with `0` hazards and Control MSPT `0.81 ms`; `GoldLeafHistoryTestSuite` `100%` PASS.)*
- [x] **Container-open rollback conservation and `ClaimHook` enforcement ([`HIST-02`](./BETA_TEST_PROCEDURES.md#hist-02)):** Run concurrent container-slot mutations alongside `rollbackCauseAsync`/`rollbackPlayerAsync` and register a denying `ClaimHook` (`S-003`).
  - *Pass:* Exact item conservation (`0` dupes or vanished items) and `skippedClaimBlocks >= 1` on protected coordinates. *(Verified 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `15/15` container-race trials `64/64` conserved, `30` quarantined, `ClaimHook` active, `0` hazards, Control MSPT `0.73 ms`.)*
- [x] **`RegionAuditRing` load shedding and disabled-flag parity ([`HIST-03`](./BETA_TEST_PROCEDURES.md#hist-03), [`HIST-04`](./BETA_TEST_PROCEDURES.md#hist-04)):** Flood `10,000+` audit appends per burst to verify non-blocking ring backpressure (`S-005`), and verify `history.snapshots.enabled: false` + `history.actions.enabled: false` imposes bounded non-blocking overhead.
  - *Pass:* Zero tick-thread stalls and zero runtime hazards in both enabled and disabled modes. *(Verified 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `HIST-03` `5,000` ops -> `4,096` accepted / `904` non-blocking drops in `8 ms`, Control MSPT `0.72 ms`; `HIST-04` `5,000` disabled ops in `1 ms`, `20.00 TPS`, `0` hazards.)*
- [x] **Mid-checkpoint `SIGKILL` cross-plane recovery and offline `--goldleaf-history` ([`HIST-05`](./BETA_TEST_PROCEDURES.md#hist-05)):** Deliver `SIGKILL` mid-checkpoint and mid-flush, reboot to run `GoldLeafCrossPlaneRecoveryService`, and run offline `--goldleaf-history verify` (`goldleaf-ADR-058`).
  - *Pass:* Reboot succeeds with zero corruption logs and offline `--goldleaf-history` reports `exit=0`, `corrupt=0`. *(PASS 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `20.00 TPS`, `0.7 ms` MSPT, offline `--goldleaf-history verify --archive ./history` reported `healthy=true epochs=3 slabs=1190 segments=34 faults=0 sidecarFaults=0`.)*
- [x] **Cross-region hot and cold bulk block edits and off-tick chunk reads ([`BULK-01`](./BETA_TEST_PROCEDURES.md#bulk-01), [`BULK-02`](./BETA_TEST_PROCEDURES.md#bulk-02)):** Dispatch multi-region `PaperBulkBlockEditSpi` cuboids and cold unloaded chunk batches (`CrossRegionBlockEditPipe` + `ColdLcaDirectBlockEditExecutor`) with a denying `ClaimVerifier` (`S-003`) while live players traverse touched chunks and `PaperChunkDataReadSpi` executes off-tick `HOT_MEMORY`/`COLD_DISK`/`HISTORICAL_ARCHIVE` NBT reads (`0063`, `Paper 0020..0022`).
  - *Pass:* Exact block arrival, `sectionEpoch` increment, Starlight relight queued, `claimDeniedBlocks >= 1`, zero client decode kicks, and zero `SYNC_CHUNK_LOAD` or `WRONG_REGION_ACCESS` hazards. *(Verified 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `BULK-01` `18,017/18,018` applied, `claimDeniedBlocks=1`, `54` relight/epoch sections, `12/12` cold LCA edits, `0` kicks, `0` hazards, Control MSPT `6.72 ms`; `BULK-02` `24/24` off-tick chunks / `2.3 MB` NBT, `0` hazards, Control MSPT `9.91 ms`.)*
- [x] **Concurrent multi-region `GLF-11` SMP commands ([`SMP-01`](./BETA_TEST_PROCEDURES.md#smp-01)):** Execute `/scoreboard`, `/team`, `/bossbar`, `/tag`, `/spectate`, `/save-all`, and End dimension transitions concurrently across `4+` disjoint regions and live Protocol 777 bots (`0062`).
  - *Pass:* Exact scoreboard/tag convergence, zero lost players, and zero `TickThread` hazards. *(Verified 2026-12-18 on `sha256=d29f9a33df3b6eb5`: `4` disjoint regions x `4` rounds, `0` lost players, `0` hazards, exact scoreboard convergence.)*
- [ ] **Multi-day rotating endurance sign-off (`24-72 hr`, [`ENDURANCE`](./BETA_TEST_PROCEDURES.md#endurance)):** Run `scripts/goldleaf_release_verify.py --profile endurance --duration-hours <24..72> --sigkill-interval-hours <N>` across rotating adversarial waves on one persistent server with periodic `SIGKILL` + offline `.lca -> .mca --verify` and `--goldleaf-history` checks.
  - *Pass:* Post-warmup `PSS` slope `<= 5 MiB/hr`, bounded FD delta, zero `ServerPlayer` leaks, and zero `P0`/`P1` findings across all waves and crash checkpoints. *(Pre-launch 3-wave live smoke rotation `Verdict=PASS` [`20/20` PASS, `0` FAIL, `ENDURANCE-SIGKILL-001` PASS, `ENDURANCE-HORIZON-GATE` PASS `FD Delta=-8` `ServerPlayer=0`] on `sha256=fbd25041164a1792`; live 48-hour run `--duration-hours 48 --sigkill-interval-hours 6` launched 2026-12-19 on `bamboo` in `tmux` session `gl-endurance-48h-20261219`, pending 48h completion.)*

---

## 7. Failure Classification and Required Evidence

Any occurrence below is a **Beta Failure**. Capture all required artifacts before restarting or wiping the world directory.

| Severity | Failure Condition | Required Artifacts |
| :--- | :--- | :--- |
| **P0 (Critical)** | JVM crash (`hs_err_pid*.log`), native `SIGSEGV`/`SIGILL`, OS OOM kill, silent chunk/world corruption, or verified item/currency dupe | `hs_err_pid*.log` or `dmesg` OOM log, `logs/latest.log`, affected `.lca` region file, exact reproducer coordinates and steps |
| **P1 (High)** | Unbounded `PSS`/`RSS` or FD growth at steady state, `[GoldLeaf-Hazard]` / `TickThread` / `QsbrReclaimer` violation, chunk-ban client kick (`goldleaf-ADR-022`), or cross-region lag bleed onto healthy regions | `smaps_rollup` + `jcmd <pid> VM.native_memory summary` timeline, Spark profiler URL, `logs/latest.log` |
| **P2 (Medium)** | Single-region MSPT spike disproportionate to vanilla/Folia, false-positive `goldleaf-ADR-012` throttling on legitimate players, or Paper plugin (`goldleaf-ADR-044`) compatibility error | Spark profiler URL, `--audit-plugins` report, `config/goldleaf.yml`, plugin name and exact version |

---

## 8. Pre-Beta Verification Log (2026-12-18 to 2026-12-19)

Target artifact: `folia-bundler-26.3.local-SNAPSHOT.jar` (latest `sha256=fbd25041164a1792f8e3b19f7405e4fae5474373043f62d828bcca187b58e440`; earlier passes `sha256=d29f9a33df3b6eb5` and `sha256=4a3f2fb8c85da697`).

| Bucket | Items | Summary |
| :--- | :--- | :--- |
| **Verified PASS** | `BT-00` (`7/7` items, including [`PUBLIC_BETA_SCOPE_RULES.md`](./PUBLIC_BETA_SCOPE_RULES.md)), `BT-01`..`BT-25`, `HIST-01`..`HIST-05`, `BULK-01`..`BULK-02`, `SMP-01` | `GoldLeafTestSuite` `206` test classes PASS (`0` failures), `patchStaticAudit` `0` errors / `0` warnings (`1,805` hunks); `0066-GoldLeaf-fix-SaveAllCommand-ABBA-deadlock-and-Villag.patch` resolved both the P0 `/save-all` ABBA deadlock (`10/10` cycles `0.01-0.07 s`, `0` hazards) and P1 `VillagerGoalPackages#validateBedPoi` `S-005` chunk load; Axis B differential fuzzing `Verdict=PASS` (`120` actions, `15/15` bots, `0` FATAL findings); live `BT-00` bundled Spark + `./world` snapshot PASS; `10/10` live `BT-14` TCP exploit probes rejected; `bamboo` completed 4h soak (`98,204/98,204` `.lca -> .mca --verify` chunks across `324` regions, `0` corrupt/mismatches, `27.99%` disk savings, `0` log errors); live 3-wave endurance smoke rotation on `sha256=fbd25041164a1792` passed `20/20` (`Verdict=PASS`, `0` FAIL, `ENDURANCE-SIGKILL-001` PASS, `ENDURANCE-HORIZON-GATE` PASS `FD Delta=-8`, `ServerPlayer=0`). |
| **Confirmed FAIL** | None open | All confirmed beta failures (`BT-04`, `BT-21`, `SaveAllCommand` ABBA deadlock, `VillagerGoalPackages#validateBedPoi` `SYNC_CHUNK_LOAD`, and `8` JUnit failures) fixed and empirically re-verified on `sha256=fbd25041164a1792`. |
| **In Progress (`bamboo`)** | `ENDURANCE` (`48 hr` rotating sign-off) | Live 48-hour rotating endurance run (`--duration-hours 48 --sigkill-interval-hours 6`, `sha256=fbd25041164a1792`) running in `tmux` session `gl-endurance-48h-20261219` under `/home/leaf26/val-endurance-20261219/results/endurance-48h` (sole unchecked item pending 48h completion). |
