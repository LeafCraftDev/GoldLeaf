# GoldLeaf Public Beta Adversarial Test Procedures

Executable test procedures for every item (`BT-00` through `BT-25`) in [`BETA_TEST_CHECKLIST.md`](./BETA_TEST_CHECKLIST.md). Each procedure specifies prerequisites, existing automated coverage (where available), numbered execution steps, telemetry commands, and quantitative pass/fail criteria.

> **Command block rule:** Each code block below is one independent command unless a procedure numbers sequential steps to run in order.

---

## Standard Test Topology and Evidence Rules

1. **Control vs. Attack Region Isolation:** Unless a procedure tests region merging (`BT-05`) or border oscillation (`BT-06`), keep the **Control Region** centered at `(0, 100, 0)` (spawn) and place the **Attack Region** at `(4096, 100, 4096)` (distance `>= 4,096` blocks, separated across distinct Folia regions and distinct `.lca` region files). Station at least `1` control player or bot at `(0, 100, 0)` to detect cross-region MSPT leakage.
2. **Artifact Provenance (`S-004`):** Confirm every captured log, Spark profile, heap dump, and `/proc` CSV has a timestamp newer than the tested server JAR and latest `config/goldleaf.yml` edit before diagnosing any failure.
3. **Empirical Root-Cause Standard ([`Rule D-012`](../DEFINITIONS.md#rule-d-012)):** Record observed runtime metrics, stack traces, and log excerpts verbatim; do not classify a failure as resolved until the exact failing `BT-*` procedure passes on a fresh run against the updated JAR.
4. **Script Location Convention:** Paths starting with `benchmarks/` or `scripts/` live inside `GoldLeaf`; paths prefixed with `<monorepo>/scripts/` or `<monorepo>/devstack/` live in the parent LeafCraft monorepo (see [`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md)).

---

## Automation Coverage Matrix

Each procedure is assigned a primary **Testing Track** to distinguish pre-beta automated gates from point-in-time live probes:

- **`Operator Pre-Flight`**: build provenance, offline plugin audit, and telemetry setup before opening the server.
- **`Fuzz (Axis B)`**: randomized state, protocol, or codec mutation with shrinking (`<monorepo>/scripts/goldleaf_alpha_verify.py` Axis B, `scripts/fuzz_folia.py`, `scripts/fuzz_plugin_parity.py`, `folia-server/native/fuzz/` `libFuzzer`, and JVM `canaryTest`).
- **`Soak (Axis C)`**: multi-cycle endurance runs tracking RSS/PSS/FD/VRAM slopes and crash recovery (`<monorepo>/scripts/goldleaf_alpha_verify.py` Axis C, `scripts/soak_goldleaf_crash_recovery.py`, and `<monorepo>/devstack/test-*-soak.py`).
- **`Stress / Probe`**: bounded control-vs-attack A/B isolation, throughput, or policy checks (`5-15 min` windows).

| ID | Phase | Testing Track | Automated Coverage | Status |
| :--- | :--- | :--- | :--- | :--- |
| [`BT-00`](#bt-00) | Operator Pre-Flight | Operator Pre-Flight | `<monorepo>/scripts/goldleaf_release_verify.py` (`telemetry.py` `run_preflight_bt00`), `benchmarks/verify_goldleaf.py verify-artifact`, `--audit-plugins` | Automated |
| [`BT-01`](#bt-01) | Phase 1 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/bench_goldleaf_6b6t_stress.py` (`S2a-S2d`) | Automated |
| [`BT-02`](#bt-02) | Phase 1 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt02_skylight_shaft`) | Automated |
| [`BT-03`](#bt-03) | Phase 1 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt03_starvation_maze`) | Automated |
| [`BT-04`](#bt-04) | Phase 1 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt04_redstone_cascade`) | Automated |
| [`BT-05`](#bt-05) | Phase 1 | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt05_region_merge_split`), `soak_adr046_gate3b.py` | Automated |
| [`BT-06`](#bt-06) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/fuzz_folia.py`, `<monorepo>/devstack/test-goldleaf-chaos-suite.py` | Automated |
| [`BT-07`](#bt-07) | Phase 1 | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `bench_adr045_pss_slope.py`, `soak_goldleaf_crash_recovery.py` (`--stress-workloads palette`) | Automated |
| [`BT-08`](#bt-08) | Phase 1 | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `soak_goldleaf_crash_recovery.py` (`--stress-workloads dormancy`) | Automated |
| [`BT-09`](#bt-09) | Phase 1 | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `soak_goldleaf_crash_recovery.py` (`--stress-workloads fd_thrash`, 32 regions), `bench_goldleaf_efficiency_and_waf.py` | Automated |
| [`BT-10`](#bt-10) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt10_bt24_entropy_and_poison_reload`), `fuzz_lca_codec.c` | Automated |
| [`BT-11`](#bt-11) | Phase 1/2 | Fuzz (Axis B) + Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt11_native_wire_churn`), `soak_direct_lca_streaming.py`, `fuzz_wire_and_antixray.c` | Automated |
| [`BT-12`](#bt-12) | Phase 1 (Opt-In) | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native --enable-gpu-lod` (`pack_region_and_native.py` `run_bt12_gpu_lod_soak`), `bench_goldleaf_chunky_10k.py` | Automated (Opt-In) |
| [`BT-13`](#bt-13) | Phase 1/2 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `bench_goldleaf_6b6t_stress.py` (`S4`), `bench_goldleaf_bot_chunks.py` | Automated |
| [`BT-14`](#bt-14) | Phase 2 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/fuzz_folia.py`, `ServerPacketHardeningAndRegionCacheTest`, `AntiExploitHardeningTest` | Automated |
| [`BT-15`](#bt-15) | Phase 1/2 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`pack_protocol_and_plugins.py` `run_bt15_s2c_chunk_book_ban`), `ServerPacketHardeningAndRegionCacheTest` | Automated |
| [`BT-16`](#bt-16) | Phase 2 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`pack_protocol_and_plugins.py` `run_bt16_expensive_c2s_spam`) | Automated |
| [`BT-17`](#bt-17) | Phase 1/2 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`pack_protocol_and_plugins.py` `run_bt17_broadcast_amplification`) | Automated |
| [`BT-18`](#bt-18) | Phase 2 | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`pack_protocol_and_plugins.py` `run_bt18_connection_churn_and_slowloris`) | Automated |
| [`BT-19`](#bt-19) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/fuzz_folia.py` (`vehicle_portal_race`, `cross_dimension_portal`) | Automated |
| [`BT-20`](#bt-20) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/fuzz_folia.py` (`chunk_unload_border_race`) | Automated |
| [`BT-21`](#bt-21) | Phase 1 | Fuzz (Axis B) + Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`run_bt21_bt22_probe_scenarios`), `fuzz_plugin_parity.py`, `test-paper-compat-live-soak.py` | Automated |
| [`BT-22`](#bt-22) | Phase 1 | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs protocol_plugins` (`run_bt21_bt22_probe_scenarios` + `goldleaf-adversarial-probe`), `bench_goldleaf_plugin_stack.py` | Automated |
| [`BT-23`](#bt-23) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs alpha`, `<monorepo>/scripts/fuzz_folia.py` (`update_suppression_probe`) | Automated |
| [`BT-24`](#bt-24) | Phase 1 | Fuzz (Axis B) | `<monorepo>/scripts/goldleaf_release_verify.py --packs region_native` (`pack_region_and_native.py` `run_bt10_bt24_entropy_and_poison_reload`), `soak_goldleaf_crash_recovery.py` | Automated |
| [`BT-25`](#bt-25) | End-of-Beta | Soak (Axis C) | `<monorepo>/scripts/goldleaf_release_verify.py --profile endurance` (`endurance_runner.py`), `soak_goldleaf_crash_recovery.py`, `benchmarks/verify_goldleaf.py lca-self-test` | Automated |
| [`HIST-01..05`](#hist-01) | Release Gate | Stress + Crash Recovery | `<monorepo>/scripts/goldleaf_release_verify.py --packs history_pitr` (`pack_history_pitr.py` + `goldleaf-adversarial-probe`) | Automated |
| [`BULK-01..02`](#bulk-01) | Release Gate | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs bulk_smp` (`pack_bulk_edit_and_smp.py` + `goldleaf-adversarial-probe`) | Automated |
| [`SMP-01`](#smp-01) | Release Gate | Stress / Probe | `<monorepo>/scripts/goldleaf_release_verify.py --packs bulk_smp` (`pack_bulk_edit_and_smp.py` `run_smp01_glf11_multiregion_commands`) | Automated |
| [`ENDURANCE`](#endurance) | Multi-Day Gate | Soak (24-72 hr) | `<monorepo>/scripts/goldleaf_release_verify.py --profile endurance --duration-hours <24..72>` (`endurance_runner.py`) | Automated |

---

## Section 1: Operator Pre-Flight and Telemetry

<a id="bt-00"></a>
### BT-00: Pre-Flight Setup, Provenance Lock, and Telemetry Capture

- **Phase:** Operator Pre-Flight (mandatory before Phase 1 and again before Phase 2)
- **Governing ADRs:** `goldleaf-ADR-007`, `goldleaf-ADR-014`, `goldleaf-ADR-018`, `goldleaf-ADR-019`
- **Prerequisites:** Linux host with OpenJDK `25`, `jcmd`, `sha256sum`, `tar`, and the target `goldleaf-26.3-paperclip.jar`.

#### Procedure

1. **Create a run directory and record build and host provenance:**
   ```bash
   RUN_DIR="./beta-run-$(date -u +%Y%m%dT%H%M%SZ)"
   mkdir -p "$RUN_DIR/dumps" "$RUN_DIR/telemetry"
   {
     echo "timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
     echo "jar_sha256=$(sha256sum ./goldleaf-26.3-paperclip.jar)"
     echo "kernel=$(uname -a)"
     echo "java=$(java -version 2>&1 | tr '\n' ' ')"
     lscpu | grep -E 'Model name|CPU\(s\)|Thread|Core' || true
     free -h
   } > "$RUN_DIR/provenance.txt"
   ```
2. **Verify release artifact integrity (official release JARs):**
   ```bash
   python3 benchmarks/verify_goldleaf.py verify-artifact \
     --jar ./goldleaf-26.3-paperclip.jar \
     --sha256 ./goldleaf-26.3-paperclip.jar.sha256 \
     --verify-attestation \
     --out-dir "$RUN_DIR/verify-artifact"
   ```
3. **Run offline plugin preflight and archive the report:**
   ```bash
   java -jar ./goldleaf-26.3-paperclip.jar --audit-plugins \
     --dir ./plugins \
     --json "$RUN_DIR/audit-report.json" \
     --markdown "$RUN_DIR/audit-report.md"
   ```
   Confirm exit code `0` and inspect any `WARN` or `HAZARD` entries before deploying plugins.
4. **Enable runtime hazard telemetry in `config/goldleaf.yml`:**
   Add or update:
   ```yaml
   diagnostics:
     runtime-hazard-hooks: true
     runtime-hazard-stall-threshold-ms: 1000
   ```
   Record the config digest:
   ```bash
   sha256sum ./config/goldleaf.yml >> "$RUN_DIR/provenance.txt"
   ```
5. **Launch GoldLeaf with crash, heap-dump, and NMT flags:**
   ```bash
   java -Xms4G -Xmx4G \
     --enable-native-access=ALL-UNNAMED \
     -XX:+HeapDumpOnOutOfMemoryError \
     -XX:HeapDumpPath="$RUN_DIR/dumps/" \
     -XX:ErrorFile="$RUN_DIR/dumps/hs_err_pid%p.log" \
     -XX:NativeMemoryTracking=summary \
     -jar ./goldleaf-26.3-paperclip.jar --nogui
   ```
6. **Confirm hazard monitor activation and Spark readiness:**
   In `logs/latest.log`, verify `[GoldLeaf-Hazard-Status]` reports hooks active and zero `[GoldLeaf-Hazard]` entries occur during a `60 s` idle window. Run from console or operator client:
   ```text
   /spark tps
   /spark health
   /goldleaf hud
   ```
7. **Start background OS-level memory, FD, and disk-I/O telemetry capture** (replace `<PID>` with the server Java PID):
   ```bash
   SERVER_PID="<PID>"
   echo "ts_utc,rss_kb,pss_kb,fd_count,write_bytes" > "$RUN_DIR/telemetry/proc_metrics.csv"
   while kill -0 "$SERVER_PID" 2>/dev/null; do
     TS="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
     RSS="$(awk '/^Rss:/ {print $2}' /proc/$SERVER_PID/smaps_rollup 2>/dev/null || echo 0)"
     PSS="$(awk '/^Pss:/ {print $2}' /proc/$SERVER_PID/smaps_rollup 2>/dev/null || echo 0)"
     FDS="$(ls -1 /proc/$SERVER_PID/fd 2>/dev/null | wc -l)"
     WBYTES="$(awk '/^write_bytes:/ {print $2}' /proc/$SERVER_PID/io 2>/dev/null || echo 0)"
     echo "$TS,$RSS,$PSS,$FDS,$WBYTES" >> "$RUN_DIR/telemetry/proc_metrics.csv"
     sleep 15
   done
   ```
8. **Capture periodic NMT snapshots before and after each test batch:**
   ```bash
   jcmd "$SERVER_PID" VM.native_memory summary > "$RUN_DIR/telemetry/nmt-$(date -u +%H%M%S).txt"
   ```
9. **Take an offline world backup between Phase 1 and Phase 2:**
   Run `/save-off` then `/save-all flush` (or `/stop`), copy `./world` to `$RUN_DIR/world-pre-phase2/`, then run `/save-on`.

#### Pass Criteria
- Provenance file, `--audit-plugins` report, and `proc_metrics.csv` are populated with timestamps newer than the JAR.
- Zero `[GoldLeaf-Hazard]`, `WARN` config errors, or startup exceptions during the `60 s` idle window.

---

## Section 2: Region Threading and Isolation Procedures

<a id="bt-01"></a>
### BT-01: Single-Region Non-Cramming Entity Pile

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-003`, `goldleaf-ADR-038`, `goldleaf-ADR-049`
- **Automated Coverage:** `<monorepo>/scripts/bench_goldleaf_6b6t_stress.py` (`--scenarios s2a,s2b,s2c,s2d`)

#### Automated Run
```bash
python3 scripts/bench_goldleaf_6b6t_stress.py \
  --scenarios s2a,s2b,s2c,s2d \
  --out-dir ./logs/beta-bt01
```

#### Live Server Procedure
1. Station a control player at `(0, 100, 0)` and record baseline `/spark tps` and `proc_metrics.csv` values for `60 s`.
2. At the Attack Region `(4096, 100, 4096)`, build a `3x3` obsidian pit containing a soul-sand bubble column so non-living and projectile entities remain active without entity cramming.
3. Spawn non-cramming entity piles in escalating waves (`500`, `2,000`, `5,000`) across separate trials:
   - Boats (`minecraft:oak_boat`) and chest minecarts (`minecraft:chest_minecart`)
   - Armor stands (`minecraft:armor_stand`)
   - Experience orbs (`minecraft:experience_orb`)
   - Dispenser-fired arrows suspended on a soul-sand bubble column, then released together by toggling a trapdoor
4. Hold each wave for `120 s` while running `/spark profiler start --timeout 60` and recording per-region TPS/MSPT for both `(0, 100, 0)` and `(4096, 100, 4096)`.
5. Clear test entities (`/kill @e[x=4096,y=100,z=4096,distance=..64,type=!player]`) and verify MSPT returns to baseline within `30 s`.

#### Pass Criteria
- Control Region `(0, 100, 0)` remains at `20.0 TPS` with P95 MSPT `<= 45 ms` throughout the attack.
- Zero watchdog stalls (`The server has not responded`), zero `OutOfMemoryError`, and zero `[GoldLeaf-Hazard]` entries.
- Failure severity: **P1** on cross-region MSPT bleed or hazard log; **P0** on crash or OOM.

---

<a id="bt-02"></a>
### BT-02: Skylight Thrashing Rig

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-013`, `goldleaf-ADR-028`, `goldleaf-ADR-045`
- **Automated Coverage:** Manual Runbook

#### Live Server Procedure
1. Station a control player at `(0, 100, 0)` and record baseline `/spark tps`.
2. At `(4096, 100, 4096)`, clear a `32x32` vertical shaft from `Y = -64` to `Y = 318` (24 full vertical chunk sections exposed to sky):
   ```text
   /fill 4080 -64 4080 4111 318 4111 minecraft:air
   ```
3. At `Y = 319`, construct either a `16`-wide two-way slimestone flying machine roof or a `16x16` redstone-clocked array of solid opaque blocks / trapdoors toggling every `2-4` game ticks.
4. Activate the rig for `180 s` while running `/spark profiler start --timeout 60` and monitoring `proc_metrics.csv`.
5. Stop the rig, let light updates settle for `15 s`, and fly down the shaft from `Y = 319` to `Y = -64` inspecting client F3 sky-light values across all `24` vertical sections.

#### Pass Criteria
- Control Region `(0, 100, 0)` maintains `20.0 TPS` with zero MSPT bleed.
- After stopping the rig, open-air sky light reads `15` down to `Y = -64` (and `0` directly underneath solid blocks) with zero stuck dark patches or lighting exceptions in `logs/latest.log`.
- Zero `TICK_STALL` or `WRONG_REGION_ACCESS` hazards.
- Failure severity: **P1** on cross-region bleed, skylight corruption, or hazard; **P0** on crash.

---

<a id="bt-03"></a>
### BT-03: Pathfinder Starvation Pen and `sectionEpoch` POI Invalidation

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-013`, `goldleaf-ADR-014` (`entities.cache-unreachable-villager-pois`), `goldleaf-ADR-038`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_multidim_mob_farms_ab.py` covers vanilla villager/iron-farm parity)

#### Live Server Procedure
1. At `(4096, 100, 4096)`, build an enclosed `24x24` stone maze containing `60` villagers, `20` zombies (named so they do not despawn), and `10` iron golems.
2. Place `60` beds and `60` lecterns/composters behind a `1`-block solid barrier wall so every POI is within search radius (`<= 48` blocks) but completely unreachable.
3. Run the closed-barrier state for `120 s` while capturing `/spark profiler start --timeout 60` and Attack Region MSPT.
4. Break `2` barrier blocks to open a valid walking corridor to the beds and workstations. Measure wall-clock seconds until villagers claim workstations and navigate through the corridor.
5. Re-close the barrier for `60 s`, then open a different detour corridor `12` blocks away and repeat the wake measurement.

#### Pass Criteria
- Attack Region MSPT stays bounded (`<= 45 ms` P95) during the unreachable-POI starvation phase.
- Breaking either the direct barrier or the detour corridor invalidates `entities.cache-unreachable-villager-pois` via `sectionEpoch` change, and villagers begin routing through the opened corridor within `5 s` (zero permanently stuck villagers).
- Zero `WRONG_REGION_ACCESS` or `[GoldLeaf-Hazard]` entries.
- Failure severity: **P2** if villagers remain permanently stuck after barrier removal (vanilla parity regression); **P1** on hazard or cross-region lag.

---

<a id="bt-04"></a>
### BT-04: Redstone and Block-Update Cascade

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-008`, `goldleaf-ADR-014`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_6b6t_stress.py --scenarios s6` and `scripts/bench_multidim_mob_farms_ab.py`)

#### Automated Run
```bash
python3 scripts/bench_goldleaf_6b6t_stress.py --scenarios s6 --out-dir ./logs/beta-bt04
```

#### Live Server Procedure
1. Station a control player at `(0, 100, 0)`.
2. At `(4096, 100, 4096)`, construct and run four simultaneous update-heavy contraptions inside the same region:
   - A `16x16` grid of redstone dust oscillating signal strength from `15 -> 0` on a `4`-tick comparator clock
   - A `16`-wide observer-driven piston and note-block wall
   - A `16`-block-tall terraced water and lava flow pyramid toggling source blocks via dispensers
   - A `64`-chest storage wall swept by `16` hopper minecarts on powered rails
3. Run all four contraptions together for `180 s` while running `/spark profiler start --timeout 60`.
4. Feed `1,000` labeled items through the hopper-minecart sweeper and count total items arriving in output chests to confirm zero silent item loss.

#### Pass Criteria
- Zero `StackOverflowError`, zero silent block-update or item loss (`1,000/1,000` items accounted for), and zero `[GoldLeaf-Hazard]` entries.
- Control Region `(0, 100, 0)` remains at `20.0 TPS`.
- Failure severity: **P0** on item dupe/loss or crash; **P1** on cross-region lag bleed.

---

<a id="bt-05"></a>
### BT-05: Forced Region-Merge Stress and Split Recovery

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-041`, `goldleaf-ADR-046`
- **Automated Coverage:** Partial (`<monorepo>/scripts/soak_adr046_gate3b.py`)

#### Automated Run
```bash
python3 scripts/soak_adr046_gate3b.py --out-dir ./logs/beta-bt05
```

#### Live Server Procedure
1. Create two independent active regions separated by `768` blocks: Rig A at `(4096, 100, 4096)` and Rig B at `(4864, 100, 4096)`, each running a moderate redstone + entity workload (`~15-20 ms` MSPT each). Confirm `/goldleaf hud` or `/spark tps` shows `2` distinct tick regions for Rig A and Rig B.
2. Bridge the gap between Rig A and Rig B by placing players, ender-pearl stasis chambers, or nether-portal chunk loaders at `X = 4352` and `X = 4608` so `ThreadedRegionizer` merges Rig A and Rig B into a single tick region.
3. Hold the merged state for `120 s` while executing active block mutations, piston pushes, and entity spawns in both rigs.
4. Remove the bridging anchors (`X = 4352` and `X = 4608`) and wait `120 s`.
5. Repeat the merge -> hold -> split cycle `5` times.

#### Pass Criteria
- Every merge and split transition completes with zero `TickThread` ownership exceptions (`F-001`..`F-003`), zero deadlocks, and zero `[GoldLeaf-Hazard]` log lines.
- After removing the bridging anchors, Rig A and Rig B split back into `2` independent tick regions and each region returns to independent MSPT accounting.
- Failure severity: **P1** on ownership hazard or failure to re-split; **P0** on deadlock or crash.

---

<a id="bt-06"></a>
### BT-06: Region Split/Merge Border Oscillation

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-041`, `goldleaf-ADR-046`
- **Automated Coverage:** Automated (`<monorepo>/scripts/fuzz_folia.py` and `<monorepo>/devstack/test-goldleaf-chaos-suite.py`)

#### Automated Run
```bash
python3 scripts/fuzz_folia.py --mode differential \
  --baseline-jar /path/to/folia-26.3.jar \
  --candidate-jar ./goldleaf-26.3-paperclip.jar \
  --episodes 5 --actions-per-episode 20 --bots 4 --threads 4 \
  --enable-hazard-hooks --shrink
```

#### Live Server Procedure
1. Locate an active region section boundary (multiples of `256` blocks, e.g., `X = 4096`) and build an oscillating rail track spanning `X = 4064..4128` plus a two-way slimestone flying machine crossing `X = 4096` continuously.
2. Launch `20` chest minecarts (each containing a uniquely named stack of `64` diamonds), `20` snowballs/arrows per second from dispensers, and `2` players riding boats/minecarts back and forth across `X = 4096` while a third player repeatedly moves in and out of merge range (`X = 4352..4608`) every `15 s` to induce boundary churn.
3. Run continuously for `300 s`, then halt the machines and audit exact minecart count and total diamond count (`20 * 64 = 1,280`).

#### Pass Criteria
- Exact entity and item conservation: `20/20` chest minecarts and `1,280/1,280` diamonds present (zero loss, zero duplication).
- Zero deadlocks, zero `TickThread` errors, and zero `[GoldLeaf-Hazard]` entries.
- Failure severity: **P0** on item/entity dupe or loss or deadlock; **P1** on hazard log.

---

## Section 3: GoldLeaf Engine, Native, and `.lca` Storage Procedures

<a id="bt-07"></a>
### BT-07: Off-Heap / PSS vs. JVM Heap Stress (`ZCR` / `QsbrReclaimer`)

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-037`, `goldleaf-ADR-045`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_adr045_pss_slope.py`, `<monorepo>/scripts/soak_goldleaf_crash_recovery.py`)

#### Automated Run
```bash
python3 scripts/bench_adr045_pss_slope.py --out-dir ./logs/beta-bt07
```

#### Live Server Procedure
1. Record baseline `PSS`, `RSS` (`proc_metrics.csv`), and NMT (`jcmd <PID> VM.native_memory summary`).
2. Spread `4-8` players or command-driven builders across `120` distinct chunks in `(4096..4400, 4096..4400)`.
3. Drive sustained unique block-state mutations for `10 min`:
   - Frost Walker II sprints across open ocean/ice sheets
   - TNT dupers / world-eater sweeps carving `10+` chunks
   - In at least `16` separate `16x16x16` chunk sections, place `> 256` distinct block states (mixed slabs, stairs, trapdoors, fences, redstone states, directional logs) to trigger global-palette expansion and off-heap QSBR dirty overlay churn
4. Stop all mutation workloads, disconnect the stress accounts, and wait `5 min` while continuing to record `proc_metrics.csv` and taking a final `jcmd <PID> VM.native_memory summary`.
5. Scan `logs/latest.log` for `[GoldLeaf-QSBR`, `QsbrReclaimer`, `LEAK: ByteBuf`, `ResourceLeakDetector`, and `Direct buffer memory`.

#### Pass Criteria
- Process `PSS` and `RSS` plateau and decline after workload stops (post-idle `5 min` `PSS` slope `<= 5 MiB/hr`; no monotonic native RSS growth while JVM heap remains flat).
- Zero `QsbrReclaimer` stalled-lease warnings, zero `LEAK: ByteBuf` or `DirectBuffer` leak reports, and zero `IllegalReferenceCountException`.
- Failure severity: **P1** on unbounded `PSS`/`RSS` growth or QSBR/ByteBuf leak warning; **P0** on OOM kill.

---

<a id="bt-08"></a>
### BT-08: Thundering-Herd Dormancy Wake-Up

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-038`, `goldleaf-ADR-049`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_6b6t_stress.py --scenarios s2a,s2b`)

#### Live Server Procedure
1. At `(4096, 100, 4096)`, build an enclosed obsidian floor pit (`16x16`) with a single retractable water dispenser on one wall and a breakable glass floor pane supporting resting items.
2. Spawn `10,000` unmergeable shulker-box item entities (or `2,000` confined mobs inside `1x1` cells) and wait `30 s` until `NO_HZ` / `ConfinedMobEpochFolder` dormancy settles and Attack Region MSPT drops to resting baseline (`<= 10 ms`).
3. Record resting MSPT via `/spark tps` and `/goldleaf hud`, then trigger a single-tick `sectionEpoch` wake-up across the entire pit by firing the water dispenser or breaking the supporting floor blocks simultaneously.
4. Record peak MSPT on the wake tick, recovery time back to `<= 25 ms`, and verify all woken items flow with water (and all woken mobs react to player proximity or damage).

#### Pass Criteria
- Server survives the synchronized single-tick wake-up with zero crashes, zero watchdog stalls, and zero `[GoldLeaf-Hazard]` entries.
- Control Region `(0, 100, 0)` stays at `20.0 TPS`.
- Zero entities remain permanently frozen or visually desynced after the `sectionEpoch` mutation.
- Failure severity: **P1** on stuck/desynced entities or cross-region bleed; **P0** on crash or watchdog stall.

---

<a id="bt-09"></a>
### BT-09: `.lca` Region-File and FD-Cache Thrash

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-023`, `goldleaf-ADR-050`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_efficiency_and_waf.py`, `<monorepo>/scripts/bench_goldleaf_smp_autosave_ab.py`)

#### Automated Run
```bash
python3 scripts/bench_goldleaf_efficiency_and_waf.py --out-dir ./logs/beta-bt09
```

#### Live Server Procedure
1. Record baseline open FD count (`ls -1 /proc/$SERVER_PID/fd | wc -l`) and `/proc/$SERVER_PID/io` `write_bytes`.
2. Select `36` distinct `32x32` region files (`r.0.0.lca` through `r.5.5.lca`, spaced `512` blocks apart: `X = i * 512`, `Z = j * 512` for `i, j in 0..5`).
3. Using players or `/forceload` + RCON `/setblock`, cycle across all `36` region files every `10 s`, mutating `1` block per region file and forcing `save-all` every `60 s` for `10 min` (`10` autosave cycles).
4. Monitor `/proc/$SERVER_PID/fd` count, `/proc/$SERVER_PID/io` `write_bytes`, and per-region MSPT across every `save-all` wave.

#### Pass Criteria
- Open FD count stays bounded at the configured `RegionFileStorage` FD cache cap (`goldleaf-ADR-023`) and never grows monotonically across cycles.
- Zero `SYNC_CHUNK_LOAD`, zero `TICK_STALL` (`S-005`), and zero `Too many open files` (`EMFILE`) exceptions.
- Total physical `write_bytes` remains proportional to dirty chunks rather than rewriting full clean regions (`WAF` remains bounded).
- Failure severity: **P1** on unbounded FD growth or autosave tick-thread stall; **P0** on `EMFILE` crash or data loss.

---

<a id="bt-10"></a>
### BT-10: Incompressible High-Entropy Chunk Stress

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-022`
- **Automated Coverage:** Manual Runbook

#### Live Server Procedure
1. At `(4096, 100, 4096)` (covering a `2x2` chunk block), fill `8` vertical sections with a high-entropy checkerboard of `64+` distinct non-repeating block states (alternating glazed terracotta orientations, stairs, slabs, waterlogged leaves, barrels, dispensers).
2. Add `250` legal block entities per chunk (written signs with unique random ASCII/UTF-8 text, decorated pots, patterned banners, lecterns holding valid multi-page books) staying below the `2 MiB` clientbound packet limit.
3. Run `/save-all flush`, record the `.lca` region file size on disk, teleport all players `>= 1,000` blocks away until the chunks unload, and wait `30 s`.
4. Return to `(4096, 100, 4096)` with a vanilla client, inspect block states and block-entity contents, then execute `/stop`, restart, and re-verify.

#### Pass Criteria
- Zero `.lca` encode/decode exceptions, zero corrupt chunk headers, and zero client decode kicks on reload.
- All placed block states and sign/book/banner contents match pre-unload values verbatim after restart.
- Failure severity: **P0** on chunk corruption or reload crash; **P1** on client kick.

---

<a id="bt-11"></a>
### BT-11: Native SIMD and Wire-Pipeline Edge Cases

- **Phase:** Phase 1 / Phase 2
- **Governing ADRs:** `goldleaf-ADR-028`, `goldleaf-ADR-045`, `goldleaf-ADR-050`
- **Automated Coverage:** Partial (`<monorepo>/scripts/soak_direct_lca_streaming.py`, plus source C11 `ASan`/`UBSan` and `libFuzzer` in [`SELF_VERIFICATION.md`](./SELF_VERIFICATION.md))

#### Automated Run (Source Checkout Sanitizers + Live Wire Soak)
```bash
./gradlew :folia-server:testGoldLeafNativeSanitizers :folia-server:testGoldLeafWorldgenVanillaSanitizers --console=plain
```

```bash
python3 scripts/soak_direct_lca_streaming.py --out-dir ./logs/beta-bt11
```

#### Live Server Procedure
1. Build a `4x4`-chunk test zone at `(4096, 100, 4096)` mixing waterlogged stairs/slabs, persistent leaves, sea lanterns, tinted glass, campfires, chests, signs, and armor stands across all vertical sections.
2. Connect `4-10` vanilla clients to `(4096, 100, 4096)`. For `5 min`, have clients repeatedly:
   - Cycle client render distance rapidly (`2 -> 16 -> 6 -> 24 -> 4`) every `5 s`
   - Disconnect and reconnect in rapid loops
   - Open and close double chests, shulker boxes, and villager trade screens continuously while blocks mutate in the same chunk
3. Check `$RUN_DIR/dumps/` for any `hs_err_pid*.log`, inspect `logs/latest.log` for native errors or `ConnectionPacketRing` leaks, and sample `jcmd <PID> VM.native_memory summary`.

#### Pass Criteria
- Zero `SIGSEGV`, `SIGILL`, or `hs_err_pid*.log` crash dumps.
- Zero vanilla client `DecoderException` / packet-parse disconnects.
- Zero `ConnectionPacketRing` or `ByteBuf` leak warnings.
- Failure severity: **P0** on JVM/native crash; **P1** on wire decode kick or buffer leak.

---

<a id="bt-12"></a>
### BT-12: Optional GPU and LOD Soak

- **Phase:** Phase 1 (Execute only when `worldgen.opencl-gpu-enabled: true` or `lod.enabled: true`)
- **Governing ADRs:** `goldleaf-ADR-017`, `goldleaf-ADR-026`, `goldleaf-ADR-032`, `goldleaf-ADR-052`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_chunky_10k.py` for GPU worldgen)

#### Prerequisites
- `config/goldleaf.yml` has `worldgen.opencl-gpu-enabled: true` and/or `lod.enabled: true`.
- GPU telemetry tool available (`nvidia-smi` or `rocm-smi`).

#### Live Server Procedure
1. Start GPU VRAM and utilization logging (`1 s` interval):
   ```bash
   nvidia-smi --query-gpu=timestamp,utilization.gpu,memory.used,memory.total --format=csv -l 1 > "$RUN_DIR/telemetry/gpu_metrics.csv"
   ```
2. Trigger concurrent fresh terrain generation (`4` players flying outward in cardinal directions at `32-48 b/s` or Chunky pre-generation radius `2,500`) while `2-4` clients with `Voxy` or `Distant Horizons` issue rapid `goldleaf:lod_v1` requests across uncached distant rings.
3. Sustain burst load for `10 min`, then stop exploration and observe VRAM release over `5 min`.

#### Pass Criteria
- GPU VRAM usage stays below device ceiling and releases slabs after the burst ends (no monotonic VRAM leak).
- DMA queues apply backpressure without deadlocking tick threads; if GPU queues saturate, CPU fallback completes chunk generation with zero missing terrain features (`S-004`).
- Failure severity: **P0** on GPU/driver hang or native crash; **P1** on unbounded VRAM leak or chunk-gen deadlock.

---

## Section 4: Protocol, Bandwidth, and Anti-Exploit Hardening Procedures

<a id="bt-13"></a>
### BT-13: Coordinated Multi-Account Elytra Flood

- **Phase:** Phase 1 / Phase 2
- **Governing ADRs:** `goldleaf-ADR-012`, `goldleaf-ADR-033`
- **Automated Coverage:** Automated (`<monorepo>/scripts/bench_goldleaf_6b6t_stress.py --scenarios s4` and `<monorepo>/scripts/bench_goldleaf_bot_chunks.py`)

#### Automated Run
```bash
python3 scripts/bench_goldleaf_6b6t_stress.py --scenarios s4 --out-dir ./logs/beta-bt13
```

```bash
python3 scripts/bench_goldleaf_bot_chunks.py --bots 12 --out-dir ./logs/beta-bt13-flight
```

#### Live Server Procedure
1. Confirm `anti-exploit.chunk-gen-backpressure-enabled: true` in `config/goldleaf.yml`.
2. Station `2` control players: Control A playing in a settled region `(0, 100, 0)` and Control B flying along a pre-generated Nether/Overworld highway (`X = 0..8000, Z = 0`, already persisted in `.lca`).
3. Launch `10-30` attacker accounts flying outward into fresh, ungenerated terrain along disjoint radial headings at `30-48 b/s`, alternating between ungenerated outer borders and short pauses to probe the `chunk-gen-saturation-watermark` (`256`) and per-player debt thresholds.
4. Sustain for `5 min` while recording:
   - Control A region TPS/MSPT
   - Control B highway chunk-send latency and chunk-wall/void count
   - Attacker effective generation rate, rubber-banding incidents, and server `PSS`/tenured heap occupancy

#### Pass Criteria
- Control A stays at `20.0 TPS` (`P95 <= 45 ms`), and Control B traverses the pre-generated highway with `0.0%` chunk walls and normal chunk-send latency (no false-positive throttling on disk-backed chunk loads).
- Attackers are paced smoothly down under queue/heap pressure without server OOM, watchdog stalls, or player disconnects/rubber-banding.
- Failure severity: **P2** on false-positive throttling of legitimate control players; **P1** on control-region lag bleed; **P0** on OOM or crash.

---

<a id="bt-14"></a>
### BT-14: Serverbound NBT, Book, and Packet Hardening (Phase 2)

- **Phase:** Phase 2 (Anarchy / Protocol Red-Team)
- **Governing ADRs:** `goldleaf-ADR-012`
- **Automated Coverage:** Partial (JVM unit tests `ServerPacketHardeningAndRegionCacheTest`, `AntiExploitHardeningTest`)

#### Live Server Procedure
1. Confirm `anti-exploit.packet-hardening-enabled: true` in `config/goldleaf.yml`.
2. Station a control player at `(0, 100, 0)` to confirm zero impact on legitimate play.
3. From an authorized red-team test client or headless Protocol `777` harness, send the following malformed/adversarial serverbound frames sequentially:
   - Oversized `ServerboundEditBookPacket` exceeding page count or UTF-8 byte ceiling
   - Deeply nested `CompoundTag` / shulker-inside-shulker / bundle item-component payloads (`depth > 64` and compressed-to-uncompressed NBT zip bombs)
   - Truncated VarInt frame lengths, negative length prefixes, and oversized packet length claims (`> 2 MiB`)
   - High-frequency bursts of invalid `ServerboundCustomPayloadPacket` frames
4. Inspect `logs/latest.log`, `proc_metrics.csv`, and Control Region TPS during and after each vector.

#### Pass Criteria
- Every oversized or malformed serverbound payload is rejected at Netty decode time before game-thread allocation, emitting a rate-limited `WARN` (player UUID, packet type, violated cap) and disconnecting the attacker with `DisconnectionReason.INVALID_PAYLOAD`.
- Zero `OutOfMemoryError`, zero `StackOverflowError`, zero uncaught Netty pipeline exceptions, and zero impact on Control Region TPS.
- Failure severity: **P0** on server crash, OOM, or `StackOverflowError`; **P1** on region-thread stall or unlogged silent discard (`S-004`).

---

<a id="bt-15"></a>
### BT-15: Clientbound Chunk-Ban and Book-Ban Defenses

- **Phase:** Phase 1 / Phase 2
- **Governing ADRs:** `goldleaf-ADR-022`
- **Automated Coverage:** Partial (JVM unit test `ServerPacketHardeningAndRegionCacheTest`)

#### Live Server Procedure
1. Prepare two separate test chunks at `(4096, 100, 4096)` (Chunk A) and `(4608, 100, 4096)` (Chunk B) using operator commands or creative mode:
   - **Chunk A (Multi-BE Chunk Ban):** Place `150-500` heavy block entities (signs, lecterns holding dense multi-page Unicode books, decorated pots, patterned banners) in one chunk so the serialized `ClientboundLevelChunkWithLightPacket` exceeds `2,097,151` bytes while remaining below Paper's `750`-TE count split threshold.
   - **Chunk B (Single-Object / Slot Book Ban):** Place a single legal-on-disk item carrying `> 2 MiB` serialized component/NBT data in four targets: (1) an armor stand equipment slot, (2) an item frame, (3) an item display entity, and (4) slot `0` of a standard chest.
2. Connect an unmodified **vanilla Minecraft `26.3` client** and walk into Chunk A, then walk into Chunk B and open the chest.
3. Verify in `logs/latest.log` that GoldLeaf emits `WARN` logs identifying chunk coordinates `(x, z)`, entity ID, or container/slot coordinates for every triggered fallback.
4. Inspect the server-side chunk and chest data (via `/data get block ...` and `/data get entity ...`) to verify server-side data was not stripped or corrupted.

#### Pass Criteria
- Zero vanilla clients disconnect (`PacketTooLargeException` fallback triggers on `ClientboundLevelChunkWithLightPacket`, `ClientboundBlockEntityDataPacket`, `ClientboundSetEquipmentPacket`, `ClientboundSetEntityDataPacket`, and `ClientboundContainerSetSlotPacket`).
- Every fallback logs a structured `WARN` with coordinates or entity/container identifiers (`S-004`).
- Server-side in-memory and persisted `.lca` world/container data remain unmutated.
- Failure severity: **P1** on vanilla client kick or missing `WARN` log; **P0** on server-side data mutation or crash.

---

<a id="bt-16"></a>
### BT-16: Valid-but-Expensive Serverbound Spam

- **Phase:** Phase 2 (Anarchy / Protocol Red-Team)
- **Governing ADRs:** `goldleaf-ADR-012`, `goldleaf-ADR-050`
- **Automated Coverage:** Manual Runbook

#### Live Server Procedure
1. Station a control player at `(0, 100, 0)` and `4-8` red-team accounts at `(4096, 100, 4096)`.
2. Staying below packet-size and hard-rate disconnect limits, flood valid expensive serverbound handlers for `180 s` each:
   - Rapid recipe-book auto-fill and shift-click crafting packets against full inventories
   - High-rate `CommandSuggestionsPacket` tab-completion queries on deep Brigadier command trees
   - Continuous anvil rename packets, sign/book edit packets, and villager trade selection clicks
3. Capture `/spark profiler start --timeout 60` targeting both Netty I/O threads and the Attack Region tick thread.

#### Pass Criteria
- Netty event loops and Attack Region threads remain responsive with zero watchdog stalls and zero unbounded CPU amplification.
- Control Region `(0, 100, 0)` remains at `20.0 TPS` with normal wire RTT.
- Failure severity: **P1** on Netty stall or cross-region RTT spike; **P0** on crash or OOM.

---

<a id="bt-17"></a>
### BT-17: Outbound Bandwidth Amplification

- **Phase:** Phase 1 / Phase 2
- **Governing ADRs:** `goldleaf-ADR-009`, `goldleaf-ADR-050`, `goldleaf-ADR-051`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_6b6t_stress.py --scenarios s1,s6`)

#### Live Server Procedure
1. Park `15-20` clients inside a `32`-block radius at `(4096, 100, 4096)`.
2. Record baseline network egress (`cat /proc/net/dev` or `sar -n DEV 1`) and `/spark tps`.
3. Trigger synchronized high-fan-out updates for `120 s`:
   - Drop `500` falling sand blocks and ignite `64` primed TNT entities simultaneously
   - Mutate `50` item/text display entities and `64` map item frames every tick
   - Toggle `64` redstone lamps / signs / piston heads in view of all `20` clients
4. Measure outbound bandwidth (`MiB/s`), Attack Region P95/P99 MSPT, wire RTT, and client disconnect count.

#### Pass Criteria
- Tick-coalesced broadcast waves (`goldleaf-ADR-051`) keep egress and tick durations bounded; zero mass client disconnects (`0` unexpected timeouts).
- Zero `ConnectionPacketRing` overflow crashes or `LEAK: ByteBuf` errors.
- Failure severity: **P1** on mass disconnects, `ByteBuf` leak, or cross-region bleed; **P0** on crash.

---

<a id="bt-18"></a>
### BT-18: Connection and Lifecycle Churn

- **Phase:** Phase 2 (Anarchy / Protocol Red-Team)
- **Governing ADRs:** `goldleaf-ADR-016`, `goldleaf-ADR-021`, `goldleaf-ADR-050`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_6b6t_stress.py --scenarios s1`)

#### Live Server Procedure
1. Record baseline open FD count, `PSS`, and `jcmd <PID> GC.class_histogram | grep ServerPlayer`.
2. Execute three lifecycle churn tests in sequence:
   - **Join/Quit Loop:** `20` accounts connecting, moving `5` blocks, and disconnecting every `3 s` for `180 s`.
   - **Simultaneous Mass Disconnect:** Connect `50-400` clients (matching server tier), hold steady for `30 s`, then terminate all TCP sockets simultaneously (`kill -9` on bot harness).
   - **Pre-Auth Slowloris / Handshake Flood:** Open `200` concurrent TCP sockets sending partial Minecraft handshake bytes slowly (`1` byte per `2 s`) while a legitimate control player logs in and plays normally.
3. Wait `60 s` after all churn stops; re-check open FD count, `PSS`, `ServerPlayer` histogram count, and `logs/latest.log`.

#### Pass Criteria
- Zero watchdog stalls during simultaneous mass disconnect.
- `ServerPlayer` instance count returns to active online player count (`0` leaked player sessions); open FD count returns to baseline within `60 s`.
- Zero `SYNC_CHUNK_LOAD` or blocking I/O on tick threads (`S-005`), and zero unhandled closed-channel exceptions (`goldleaf-ADR-021`).
- Failure severity: **P1** on FD/session leak or login starvation; **P0** on watchdog crash or OOM.

---

## Section 5: Dupes, State Corruption, and Plugin Compatibility Procedures

<a id="bt-19"></a>
### BT-19: Cross-Dimension and Vehicle Portal Races

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-011`, `goldleaf-ADR-046`, `S-002`
- **Automated Coverage:** Partial (`<monorepo>/scripts/fuzz_folia.py`)

#### Live Server Procedure
1. Build active Nether and End portals at `(4096, 100, 4096)` with pre-counted inventories (`1` stack of uniquely named diamonds + `1` full shulker box per tester).
2. Repeat `20` trials per race matrix:
   - Ride a boat, chest minecart, saddled horse, and camel through a Nether portal and an End portal
   - Drop valuable items (`Q`) on the exact tick of portal transition
   - Trigger fatal fall/lava damage on the exact tick of portal transition
   - Force-disconnect (`Alt+F4` / TCP reset) during portal transition, then reconnect
3. After all trials, reconcile exact total item counts across player inventories, ground items, vehicles, and destination dimensions; inspect `logs/latest.log` for `[GoldLeaf-Hazard]` or chunk-ticket leaks (`S-002`).

#### Pass Criteria
- Exact item and vehicle conservation (`0` duplicated items/vehicles, `0` vanished inventories).
- Zero stuck players (every reconnected player spawns in valid coordinates and can move normally).
- Zero `TickThread` exceptions or leaked chunk tickets (`S-002`).
- Failure severity: **P0** on any verified item/vehicle dupe or permanent inventory loss; **P1** on stuck player or hazard log.

---

<a id="bt-20"></a>
### BT-20: Chunk-Unload Boundary Races

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-040`, `goldleaf-ADR-045`
- **Automated Coverage:** Manual Runbook

#### Live Server Procedure
1. Identify a chunk and region border (`X = 4096`, `Z = 4096`) where only `1` tester keeps the destination chunk loaded at the edge of simulation/view distance.
2. Load `10` hopper/chest minecarts with `64` uniquely named emeralds each (`640` total), plus a dispenser launching primed TNT and dropped item stacks across `X = 4096`.
3. Launch the minecarts and items toward `X = 4096` while the anchor player teleports away (`X = 3500`) right as the entities cross the border, triggering destination chunk unload mid-transfer.
4. Wait `30 s`, run `/save-all flush`, return to `(4096, 100, 4096)`, and audit exact minecart and emerald counts. Repeat `10` cycles.

#### Pass Criteria
- Exact conservation across all `10` cycles (`10/10` minecarts and `640/640` emeralds; zero duped or vanished containers/items).
- Zero chunk-save or entity-deserialization warnings in `logs/latest.log`.
- Failure severity: **P0** on any dupe, vanishing container, or corrupt chunk.

---

<a id="bt-21"></a>
### BT-21: Cross-Region Paper Plugin Concurrency

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-044`
- **Automated Coverage:** Automated (`<monorepo>/devstack/test-paper-compat-archetype-probes.py`, `test-paper-compat-ecosystem-gauntlet.py`, `test-paper-compat-live-soak.py`, `<monorepo>/scripts/bench_goldleaf_plugin_stack.py`)

#### Automated Runs
```bash
python3 devstack/test-paper-compat-archetype-probes.py
```

```bash
python3 devstack/test-paper-compat-ecosystem-gauntlet.py
```

```bash
python3 scripts/bench_goldleaf_plugin_stack.py --out-dir ./logs/beta-bt21
```

#### Live Server Procedure
1. Confirm every plugin in `./plugins` passed `--audit-plugins` (`BT-00`) with zero `HAZARD` verdicts.
2. Station Player A at `(0, 100, 0)` and Player B at `(4096, 100, 4096)` (two independent Folia regions). Give Player A `$1,000` and Player B `$0` (plus a single high-value item listed on an auction house / shop plugin).
3. On synchronized countdowns (or scripted RCON/client macros firing on the same tick), execute `20` iterations of:
   - Simultaneous `/pay` / bank withdrawal / auction-house purchase targeting the same listing or shared guild bank
   - Simultaneous `/tpa` + `/tpaccept` + `/home` across regions
   - Simultaneous shared `/echest` or backpack GUI item clicks from two regions
   - Simultaneous claim creation/trust edits on overlapping coordinates
4. Audit total economy money supply (`Player A + Player B + bank == $1,000` invariant) and total item count after every iteration.

#### Pass Criteria
- Exact currency and item conservation (`0` dupes across all `20` synchronized cross-region races).
- Zero `ConcurrentModificationException`, zero `TickThread` crashes, zero `COMPAT_DEADLOCK_WOUND`, and zero `[GoldLeaf-Hazard]` entries.
- Failure severity: **P0** on verified currency/item dupe or deadlock; **P2** on plugin compatibility error without corruption.

---

<a id="bt-22"></a>
### BT-22: Cross-Border Protection and Griefing Checks

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-044`, `S-003`
- **Automated Coverage:** Partial (`<monorepo>/scripts/bench_goldleaf_plugin_stack.py` with `WorldGuard`)

#### Live Server Procedure
1. Create a protected claim (`WorldGuard`, `GriefPrevention`, or `Towny`) whose boundary coincides with a Folia region section boundary (`X = 4096`). Ensure an untrusted attacker stands outside the claim (`X = 4092`) while the claim covers `X = 4096..4128`.
2. Attempt every cross-border griefing vector from outside the claim into `X >= 4096`:
   - Sticky/normal piston push and slimestone flying machine entering the claim
   - Bone-mealing dark oak / spruce / azalea saplings adjacent to the border so branches/roots extend across `X = 4096`
   - Dispenser firing water, lava, flint-and-steel, TNT, and arrows across the border
   - Flowing water/lava pouring from `X = 4095` into `X = 4096`
   - Igniting TNT cannons and luring creepers to detonate at `X = 4095`
3. Verify protected blocks inside `X >= 4096` remain unaltered and inspect `logs/latest.log`.

#### Pass Criteria
- Protection plugin blocks `100%` of unauthorized cross-border block/entity mutations identically to single-region Paper behavior (`S-003`).
- Zero `TickThread`, `WRONG_REGION_ACCESS`, or `Cancellable` event-dispatch errors.
- Failure severity: **P1** on protection bypass or thread-ownership hazard.

---

<a id="bt-23"></a>
### BT-23: Update and Stack-Overflow Suppression Attempts

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-014`, `S-004`
- **Automated Coverage:** Manual Runbook

#### Live Server Procedure
1. At `(4096, 100, 4096)`, build known vanilla recursion / update-suppression chains:
   - Long cascading rail / powered-rail and comparator update chain (`2,000+` chained blocks)
   - Deep scaffolding collapse chain triggered adjacent to a chest containing labeled items
   - Calibrated sculk sensor / lectern / trapdoor rapid state-change feedback loop
2. Trigger each chain while simultaneously interacting with an adjacent chest (moving items) and placing/breaking blocks on the same tick.
3. Inspect `logs/latest.log` for `StackOverflowError` or aborted tick exceptions, and verify item counts inside the adjacent chest + player inventory.

#### Pass Criteria
- Zero `StackOverflowError` aborting a region tick mid-transaction.
- Zero half-updated containers, ghost blocks, or duplicated items.
- Failure severity: **P0** on tick-abort dupe or crash; **P1** on unhandled `StackOverflowError`.

---

<a id="bt-24"></a>
### BT-24: Reload-Time Poison Chunk and Clean Restart Integrity

- **Phase:** Phase 1 (Survival / Technical SMP)
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-022`, `goldleaf-ADR-045`
- **Automated Coverage:** Partial (`<monorepo>/scripts/soak_goldleaf_crash_recovery.py`)

#### Live Server Procedure
1. At `(4096, 100, 4096)`, construct legal extreme states that remain valid while loaded in memory:
   - Double chests filled with colored shulker boxes containing bundles, signed books with full UTF-8/glyph pages, and enchanted armor with custom lore/trim
   - `100` legal mixed block entities (signs, banners, pots, chiseled bookshelves, crafters, trial spawners) in one chunk
   - Multi-layer entity passenger stacks (e.g., boat holding mobs / armor stands / minecarts)
2. Record exact checksums/counts of all containers and entities.
3. Move all players `>= 1,000` blocks away until the chunk unloads (`30 s`), run `/save-all flush`, then stop the server with `/stop`.
4. Cold-boot GoldLeaf, log in with a vanilla client, teleport to `(4096, 100, 4096)`, open every chest, and verify every block entity and passenger stack.

#### Pass Criteria
- Clean `/stop` and cold boot complete with zero deserialization errors, zero skipped entities/block entities, and zero region crash loops on chunk reload.
- `100%` of container items, book text, block entities, and passenger stacks match pre-shutdown state verbatim.
- Failure severity: **P0** on reload crash loop, lost data, or corrupt chunk.

---

<a id="bt-25"></a>
### BT-25: Hard `SIGKILL` Crash Recovery and `.lca -> .mca` Round-Trip Verification

- **Phase:** End-of-Beta Qualification Gate
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-014`, `S-002`, `S-004`
- **Automated Coverage:** Automated (`<monorepo>/scripts/soak_goldleaf_crash_recovery.py` and `benchmarks/verify_goldleaf.py lca-self-test`)

#### Automated Runs
```bash
python3 scripts/soak_goldleaf_crash_recovery.py \
  --jar ./goldleaf-26.3-paperclip.jar \
  --out-dir ./logs/beta-bt25
```

```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-paperclip.jar \
  --world ./world-backup \
  --out-dir ./logs/beta-bt25-lca
```

#### Live Beta World End-of-Window Procedure
1. **Stage A (Sentinel placement and mid-autosave `SIGKILL`):**
   - Place a documented set of `10` sentinel chests with known items across `5` distinct regions, run `/save-all flush`, and confirm save completion.
   - Start active block mutations across `20+` chunks, issue `/save-all flush`, and deliver `kill -9 "$SERVER_PID"` `100-500 ms` into the flush.
2. **Stage B (Reboot and sentinel verification):**
   - Boot GoldLeaf on the exact same `./world` directory.
   - Audit `logs/latest.log` for zero `CorruptRegionEntryException`, `Failed to read chunk`, or recovery crashes.
   - Visit all `10` sentinel chests and confirm `100%` of pre-crash saved items and structures survived intact, then run `/stop`.
3. **Stage C (Offline `.lca -> .mca` full-world verification export):**
   Run for the Overworld (and repeat for Nether `DIM-1` and End `DIM1` / MC `26.x` `world/dimensions/minecraft/*`):
   ```bash
   java -jar ./goldleaf-26.3-paperclip.jar --goldleaf-migrate \
     --from lca --to mca \
     --world ./world \
     --output "$RUN_DIR/world-mca-verify" \
     --verify
   ```
4. **Stage D (Optional 1-bit Hamming `(72,64)` `SEC-DED` recovery check on a backup copy):**
   Follow [`SELF_VERIFICATION.md`](./SELF_VERIFICATION.md#2-verify-lca-round-trip-and-1-bit-hamming-7264-sec-ded-recovery) Step 3 against a copy of `./world` (never against the live production directory).

#### Pass Criteria
- Reboot after `SIGKILL` succeeds with zero fatal or corruption log lines and `10/10` pre-crash sentinel chests intact.
- `LcaMigrationCli` exits with `exit=0`, `corrupt=0`, `mismatches=0`, and `verified == converted` across `100%` of chunks in all dimensions.
- Failure severity: **P0** on any corrupt chunk, mismatch, or unbootable world after `SIGKILL`.

---

## Section 6: History/PITR, Cross-Region Bulk Edits, GLF-11 SMP Commands, and Multi-Day Endurance

<a id="hist-01"></a>
<a id="hist-02"></a>
<a id="hist-03"></a>
<a id="hist-04"></a>
<a id="hist-05"></a>
### HIST-01..HIST-05: History, PITR, and Cross-Plane Recovery (`ADR-054`, `ADR-055`, `ADR-058`)

- **Automated Coverage:** `<monorepo>/scripts/goldleaf_release_verify.py --packs history_pitr` + `<monorepo>/devstack/plugins/goldleaf-adversarial-probe/`
- **Procedure:** Build `goldleaf-adversarial-probe.jar` against `folia-api` and execute:
  ```bash
  python3 scripts/goldleaf_release_verify.py \
    --jar ./GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar \
    --profile smoke \
    --packs history_pitr
  ```
  The pack drives all `/goldleaf history` subcommands, `/glprobe history_cycle` (`WorldHistoryService`, `TemporalWorldView`, `CoreProtectCompatView`), `/glprobe history_container_race` (slot swaps concurrent with rollback), `/glprobe history_claim_hook` (`S-003`), `/glprobe history_audit_flood` (`RegionAuditRing` backpressure, `S-005`), an isolated disabled-flag instance (`history.snapshots.enabled: false`, `history.actions.enabled: false`), and mid-checkpoint `SIGKILL` followed by reboot (`GoldLeafCrossPlaneRecoveryService`) and offline `--goldleaf-history verify`.
- **Pass Criteria:** Exact container item conservation (`0` dupes), `skippedClaimBlocks >= 1` on denied claim coordinates, zero tick-thread I/O hazards, and offline `--goldleaf-history` returning `exit=0`, `corrupt=0`.

---

<a id="bulk-01"></a>
<a id="bulk-02"></a>
### BULK-01..BULK-02: Cross-Region Bulk Block Edits and Off-Tick Chunk Reads (`0063`, `Paper 0020..0022`)

- **Automated Coverage:** `<monorepo>/scripts/goldleaf_release_verify.py --packs bulk_smp` + `<monorepo>/devstack/plugins/goldleaf-adversarial-probe/`
- **Procedure:** Run `--packs bulk_smp` to invoke `/glprobe bulk_edit_wave` (multi-region `PaperBulkBlockEditSpi` cuboid fills across hot loaded chunks plus cold unloaded chunks via `ColdLcaDirectBlockEditExecutor` with a denying `ClaimVerifier` and a live Protocol 777 player inside the edited region) and `/glprobe chunk_read_offtick` (`PaperChunkDataReadSpi` `HOT_MEMORY`, `COLD_DISK`, and `HISTORICAL_ARCHIVE` NBT reads).
- **Pass Criteria:** Non-zero applied blocks with `claimDeniedBlocks >= 1`, `sectionsEpochIncremented > 0`, zero client decode kicks, valid non-empty NBT bytes on off-tick reads, and zero `SYNC_CHUNK_LOAD` or `WRONG_REGION_ACCESS` hazards.

---

<a id="smp-01"></a>
### SMP-01: Region-Safe Multi-Region `GLF-11` SMP Commands (`0062`)

- **Automated Coverage:** `<monorepo>/scripts/goldleaf_release_verify.py --packs bulk_smp` (`run_smp01_glf11_multiregion_commands`)
- **Procedure:** Stations `4` Protocol 777 bots in `4` disjoint Folia regions (`(0,100,0)`, `(2048,100,0)`, `(4096,100,4096)`, `(-2048,100,-2048)`) and drives concurrent `/scoreboard`, `/team`, `/bossbar`, `/tag`, `/spectate`, `/save-all`, and End dimension transitions.
- **Pass Criteria:** Exact scoreboard score convergence across all rounds, zero dropped or stuck players, and zero `TickThread` hazards.

---

<a id="endurance"></a>
### ENDURANCE: 24-72 hr Phased Rotating Adversarial Endurance Gate

- **Automated Coverage:** `<monorepo>/scripts/goldleaf_release_verify.py --profile endurance --duration-hours <24..72> --sigkill-interval-hours <N>`
- **Procedure:** Executes rotating adversarial waves (`wave1_region_native`, `wave2_protocol_plugins`, `wave3_history_bulk_smp`) against one persistent server under a continuous `/proc` (`smaps_rollup`, `fd`, `io`, `net/dev`) + `jcmd` (`VM.native_memory`, `GC.class_histogram`) watchdog, interleaving scheduled mid-write `SIGKILL` checkpoints with offline `--goldleaf-migrate --from lca --to mca --verify` and `--goldleaf-history verify` checks.
- **Pass Criteria:** Post-warmup `PSS` slope `<= 5.0 MiB/hr`, bounded FD delta (`<= 64`), zero `ServerPlayer` leaks, and zero `P0`/`P1` findings across all waves and crash checkpoints.
