# Benchmark & Verification Script Portability Audit

This audit classifies every GoldLeaf benchmark, verification, soak, fuzz, proof, and devstack harness by portability outside the primary development hosts (`bamboo` `Threadripper 7970X` and local `Ryzen 9 3900X`), identifies mechanical blockers, and defines the promotion order for moving multi-engine benchmarks into the standalone containerized kit ([`../../benchmarks/`](../../benchmarks/README.md)).

---

## 1. Portability Tiers

| Portability Tier | Meaning | Count | Representative Scripts |
| :--- | :--- | ---: | :--- |
| **Tier 0: Standalone Portable** | No hardcoded paths or host-specific topology; stdlib Python; runs on Linux/macOS/Windows | **4** | `GoldLeaf/benchmarks/verify_goldleaf.py`, `verify_goldleaf_world_parity.py`, `verify_goldleaf_protocols_and_bots_e2e.py`, `bench_mechanics_repro.py` |
| **Tier 1: Linux-Portable (CLI-Configurable)** | No hardcoded user paths; relies on Linux `/proc` or optional Linux toolchains (`gcc`/`clang`/`jcmd`/`criu`/`sde64`/`qemu-aarch64`) | **5** | `verify_goldleaf_arm64.py`, `verify_goldleaf_avx512.py`, `proof_goldleaf_criu_hibernation.py`, `soak_adr046_gate3b.py`, `bench_paper_vs_folia.py` |
| **Tier 2: Monorepo-Coupled (Relative Paths)** | No hardcoded `/home/leaf26` paths, but depends on sibling monorepo artifacts (`mc_bot_swarm.c`, `Quicksilver`, `LeafFuzz`, `LeafSleuth`, `devstack/`, or shared `scripts/goldleaf_*.py` helpers) | **19** | `bench_adr045_pss_slope.py`, `bench_goldleaf_plugin_stack.py`, `bench_goldleaf_efficiency_and_waf.py`, `bench_goldleaf_6b6t_stress.py`, `bench_goldleaf_suite.py`, `bench_multidim_mob_farms_ab.py`, `bench_plugin_bytecode_fp_fn.py`, `soak_goldleaf_crash_recovery.py`, `devstack/test-paper-compat-{archetype-probes,ecosystem-gauntlet,live-soak}.py` |
| **Tier 3: Host-Locked** | Contains hardcoded `/home/leaf26/...` or `/mnt/...` paths, fixed `Threadripper 7970X` / `Ryzen 3900X` CCD `taskset` CPU masks, or hardwired `bamboo` host assumptions | **32** | `bench_goldleaf_4way.py`, `bench_goldleaf_bounds_and_resweep.py`, `bench_goldleaf_4g_oom_envelope.py`, `bench_goldleaf_mixed_survival.py`, `bench_adr053_experiments.py`, `bench_goldleaf_chunky_10k.py`, `bench_goldleaf_hdd_recall.py`, `bench_goldleaf_night50_ram.py`, `fuzz_folia.py`, `fuzz_plugin_parity.py`, `goldleaf_alpha_verify.py`, `devstack/test-quicksilver-goldleaf-*.sh`, `devstack/test-goldleaf-*.py` |

Total audited scripts: **60** (`4` Tier 0, `5` Tier 1, `19` Tier 2, `32` Tier 3).

Most multi-fork suites (`mixed_survival`, `4g_oom_envelope`, `6b6t_stress`, `plugin_stack`, `efficiency_and_waf`, `multidim_mob_farms_ab`) separate workload execution from host setup and are blocked from external or `GLF-12` runs by the six host-coupling patterns in Section 3.

---

## 2. Audit of the Existing Portable Kit (`GoldLeaf/benchmarks/`)

[`GoldLeaf/benchmarks/verify_goldleaf.py`](../../benchmarks/verify_goldleaf.py) and [`GoldLeaf/benchmarks/Containerfile`](../../benchmarks/Containerfile) use no hardcoded user paths or third-party Python packages and build inside `Containerfile`. All four cross-OS and pipe-draining gaps identified during the initial line-level audit are **RESOLVED** and covered by unit tests in `GoldLeaf/benchmarks/test_verify_goldleaf.py`:

| # | Function | Original Finding | Implemented Remediation | Status |
| :--- | :--- | :--- | :--- | :---: |
| **1** | `collect_hardware_profile` | Read CPU model only from Linux `/proc/cpuinfo` `model name` and RAM only from `/proc/meminfo` (missing on ARM64 Linux, macOS, and Windows). | Added fallback chain: `/proc/cpuinfo` (`model name`/`Model`/`Hardware`) -> `LC_ALL=C lscpu` -> `/proc/device-tree/model` on ARM64 Linux; `sysctl` (`machdep.cpu.brand_string`, `hw.memsize`) on macOS; `winreg`/`ctypes` `GlobalMemoryStatusEx` (+ `wmic`/PowerShell fallback) on Windows. | **RESOLVED** |
| **2** | `read_process_pss_rss_mib` | Read memory exclusively from Linux `/proc/<pid>/smaps_rollup` (`(null, null)` on macOS, Windows, and older Linux kernels). | Added fallback chain: `/proc/<pid>/status` (`VmRSS`) and `/proc/<pid>/statm` on Linux, `ps -o rss=` on macOS/POSIX, and `GetProcessMemoryInfo` / `tasklist` on Windows (leaving `pss_mib` as `null` when kernel PSS is unavailable, and reporting `Resting RSS (MiB)` in Markdown). | **RESOLVED** |
| **3** | `_boot_server_once` | Synchronous `for line in proc.stdout:` blocked past `boot_timeout_s` on silent hangs and stopped draining stdout during soak/shutdown (pipe deadlock risk + Windows locale decode failures). | Added daemon stdout-draining thread with bounded `deque` + `threading.Event`, UTF-8 subprocess decoding (`errors="replace"`), early-crash and shutdown-timeout handling, and deterministic FD close. | **RESOLVED** |
| **4** | `cmd_parity_suite` | Unconditionally ran Linux C11 `ASan`/`UBSan` and `libFuzzer` tasks on unsupported OSes/toolchains. | Added `check_native_sanitizer_prerequisites()` (fail-closed by default on non-Linux or missing `clang`/`gcc`) and `--skip-native-sanitizers` (records `SKIPPED` in JSON & Markdown while running JVM/Python parity gates). | **RESOLVED** |

Also note on `benchmarks/Containerfile`: `FROM fedora:42` builds on both `x86_64` and `aarch64`, and does not yet include `gcc` (which will be needed once `mc_bot_swarm.c` is promoted into the containerized benchmark kit).

---

## 3. Taxonomy of Recurring Portability Blockers Across Internal Scripts

Six mechanical patterns account for nearly every non-portable script in `<monorepo>/scripts/` and `<monorepo>/devstack/`:

1. **Hardcoded user/host paths (`/home/leaf26/...`, `/mnt/...`)**
   - *Non-overridable constants (`HARDCODED`):* `bench_goldleaf_4way.py:35` (`BASE = "/home/leaf26/bench-4way"`), `bench_goldleaf_bounds_and_resweep.py:36`, `bench_goldleaf_4g_oom_envelope.py:55`, `bench_goldleaf_mixed_survival.py:72`, `bench_goldleaf_chunky_10k.py:66,72,225` (also pins `/home/leaf26/.jdks/ms-25.0.4.1/bin/java`), `bench_goldleaf_empty_to_full.py:47,850`, `bench_goldleaf_bot_chunks.py:44-45`, `bench_goldleaf_night50_ram.py:44-45`, `bench_goldleaf_smp_autosave_ab.py:42`, `bench_goldleaf_hdd_recall.py:42`, `bench_lca_multiplatform.py:559-560,759-760,971-972` (`/home/leaf26/.jdks/ms-25.0.5.0.2/bin/java`), `fuzz_folia.py:19-71`, `fuzz_plugin_parity.py:54`, `goldleaf_alpha_verify.py:74,77`, `visual_goldleaf_side_by_side.py:7-9,39-40,98`, `devstack/test-cross-machine-bots.py:26`.
   - *Overridable CLI/env defaults (`CLI_DEFAULT`, low-effort fix):* `bench_adr053_experiments.py:1070-1072`, `bench_goldleaf_questions_ab.py:693-701`, `bench_lca_vs_mca_live.py:1055-1060`, and all `6` `devstack/test-quicksilver-goldleaf-*.sh` scripts (`${GOLDLEAF_JAR:-/home/leaf26/...}`).
2. **Hardcoded CPU topology & Threadripper/Ryzen CCD `taskset` masks (`CPU_PIN`)**
   - Scripts assume `64`-thread `Threadripper 7970X` SMT pairs (`0-3,32-35`, `0-7,32-39`, `8-23,40-55`, `0-23,32-55`) or `24`-thread `Ryzen 9 3900X` pairs (`0-2,12-14`, `8-9,20-21`, `16-23`). On a `4`-core VPS or `8`-core ARM64 box, `taskset -c 0-7,32-39` exits immediately with `Invalid argument`.
   - *Fix:* Auto-discover CPU topology from `/sys/devices/system/cpu/` (or `os.cpu_count()`) and apply `taskset` only when requested or when the requested mask fits within online CPUs.
3. **Unconditional Linux kernel instrumentation (`LINUX_ONLY`)**
   - Direct reads of `/proc/<pid>/smaps_rollup`, `/proc/<pid>/stat`, `/proc/<pid>/io`, `/proc/diskstats`, plus `taskset`, `strace`, `LD_PRELOAD` syscall shims, and `criu`.
   - *Fix:* Retain Linux kernel counters for Linux and containerized runs (documenting Linux as required for `PSS`, `WAF`, and `CRIU`), while guarding optional probes with `sys.platform == "linux"` and `shutil.which(...)`.
4. **Implicit monorepo sibling dependencies (`MONOREPO_DEP`)**
   - Harnesses reach across sibling trees for `scripts/mc_bot_swarm.c`, `scripts/goldleaf_ram_budget.py`, `scripts/goldleaf_gc_telemetry.py`, `Quicksilver` JARs, `LeafFuzz` JARs, `devstack/clients/*.js` (Node/Mineflayer), or helper plugins cached outside Git.
   - *Fix:* Vendor/co-locate `mc_bot_swarm.c` + shared budget/GC helpers inside `GoldLeaf/benchmarks/` (compiled on build in `Containerfile`), and accept all external JARs (`--target paper=...`, `--quicksilver-jar`, `--plugins-dir`) via CLI flags.
5. **Fixed `/tmp/<name>` working directories (`FIXED_TMP`)**
   - Scripts like `bench_adr053_experiments.py`, `bench_goldleaf_6b6t_stress.py`, `bench_goldleaf_mixed_survival.py`, and several `devstack/` tests default to shared `/tmp/...` paths, risking cross-run collisions and non-POSIX path failures.
   - *Fix:* Use `tempfile.TemporaryDirectory(prefix=...)` or a `--work-dir` flag.
6. **External toolchains & hardware assumptions (`EXT_BIN`, `HOST_SPECIFIC`)**
   - Optional tools (`gcc`, `clang`, `node`/`npm`, `jcmd`, `strace`, `perf`, `nvidia-smi`, `criu`, `qemu-aarch64`, `sde64`, `ssh`) should be preflight-checked at startup so missing binaries report actionable errors before the benchmark runs, and GPU arms (`opencl-gpu-enabled: true`) must remain opt-in flags so CPU-only hosts (`GLF-12` VPS/ARM64) run without GPU hardware.

---

## 4. Complete Script-by-Script Portability Matrix

Blocker codes: `PATH` = hardcoded `/home` or `/mnt` path (`[C]` constant vs. `[D]` CLI/env default), `HOST` = named host/hardware (`bamboo`, `3900X`, `7970X`, `RTX 3090`), `PIN` = fixed `taskset` CPU mask, `MONO` = monorepo sibling dependency, `LNX` = Linux `/proc`/`taskset`/`strace`/`criu`, `BIN` = external toolchain, `TMP` = fixed `/tmp` path.

### 4.1 Standalone & Core GoldLeaf Benchmarks

| Script | Tier | Blockers | Key External / Sibling Deps | Promotion Effort |
| :--- | :---: | :--- | :--- | :---: |
| `GoldLeaf/benchmarks/verify_goldleaf.py` | **0** | None (cross-OS §2 gaps resolved) | `java`, optional `gh` / Linux `clang`+`gcc` for native sanitizers | **Ready (Tier 0)** |
| `scripts/verify_goldleaf_world_parity.py` | **0** | None | None (stdlib only) | **Trivial** |
| `scripts/verify_goldleaf_protocols_and_bots_e2e.py` | **0** | None | `java` | **Trivial** |
| `scripts/bench_mechanics_repro.py` | **0** | None | `java` | **Trivial** |
| `scripts/bench_paper_vs_folia.py` | **1** | `LNX`, `PIN` (dynamic), `BIN`, `TMP` | `java`, `jcmd` | **Low** |
| `scripts/verify_goldleaf_arm64.py` | **1** | `BIN`, `TMP` | `aarch64-linux-gnu-gcc`, `qemu-aarch64` | **Low** |
| `scripts/verify_goldleaf_avx512.py` | **1** | `BIN` | `gcc`/`clang`, Intel `sde64` | **Low** |
| `scripts/proof_goldleaf_criu_hibernation.py` | **1** | `LNX`, `BIN`, `TMP` | `criu`, `pasta`, Linux user namespaces | **Low (Linux-only)** |
| `scripts/soak_adr046_gate3b.py` | **1** | `LNX`, `BIN` | `java`, `jcmd`, `node` | **Medium** |
| `scripts/bench_adr045_pss_slope.py` | **2** | `LNX`, `MONO` | `LeafFuzz` JAR | **Low** |
| `scripts/bench_goldleaf_plugin_stack.py` | **2** | `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `Quicksilver`, plugin JARs | **Medium** |
| `scripts/bench_goldleaf_efficiency_and_waf.py` | **2** | `HOST`, `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `gcc`, `strace`/shim | **Medium** |
| `scripts/bench_goldleaf_6b6t_stress.py` | **2** | `HOST`, `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `gcc`, `Quicksilver`, `jcmd` | **Medium** |
| `scripts/bench_goldleaf_suite.py` | **2** | `BIN`, `MONO`, `TMP` | `goldleaf_ram_budget.py`, `jcmd`, `node` | **Low-Medium** |
| `scripts/bench_multidim_mob_farms_ab.py` | **2** | `HOST`, `MONO` | `devstack/` bot client | **Medium** |
| `scripts/bench_plugin_bytecode_fp_fn.py` | **2** | `MONO`, `TMP` | Local plugin corpus / `devstack/` | **Low-Medium** |
| `scripts/soak_goldleaf_crash_recovery.py` | **2** | `LNX`, `BIN`, `MONO` | `jcmd`, `node`, `devstack/` | **Medium** |
| `scripts/soak_direct_lca_streaming.py` | **2** | `BIN`, `MONO`, `TMP` | `jcmd`, `node`, `devstack/` | **Medium** |
| `scripts/bench_milestone6_scorecard.py` | **2** | `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `Quicksilver`, `LeafFuzz`, `devstack/`, `nvidia-smi` | **High (orchestrator)** |
| `scripts/bench_milestone6_report.py` | **2** | `HOST`, `LNX`, `MONO` | Scorecard stage JSON inputs | **Low** |
| `scripts/bench_entity_dma_compute.py` + `.c` | **2** | `HOST`, `LNX`, `BIN`, `MONO` | `gcc`, OpenCL headers | **Low** |
| `scripts/bench_entity_mspt_ab.py` | **2** | `MONO` | `devstack/` | **Low** |
| `scripts/bench_leafsleuth_goldleaf_ab.py` | **2** | `HOST`, `MONO` | `LeafSleuth` JAR | **Low** |
| `scripts/bench_goldleaf_mixed_survival.py` | **3** | `PATH[C]`, `HOST`, `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `gcc`, `goldleaf_{ram_budget,gc_telemetry}.py` | **Medium (Priority)** |
| `scripts/bench_goldleaf_4g_oom_envelope.py` | **3** | `PATH[C]`, `HOST`, `LNX`, `PIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `goldleaf_{ram_budget,gc_telemetry}.py` | **Medium (Priority)** |
| `scripts/bench_goldleaf_4way.py` | **3** | `PATH[C]`, `HOST`, `LNX`, `PIN`, `MONO` | `goldleaf_{ram_budget,gc_telemetry}.py`, 4 engine binaries | **Medium** |
| `scripts/bench_goldleaf_bounds_and_resweep.py` | **3** | `PATH[C]`, `HOST`, `LNX`, `PIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `goldleaf_{ram_budget,gc_telemetry}.py` | **Medium** |
| `scripts/bench_adr053_experiments.py` | **3** | `PATH[D]`, `HOST`, `LNX`, `PIN`, `BIN`, `MONO`, `TMP` | `mc_bot_swarm.c`, `jcmd`, `goldleaf_*` | **Medium** |
| `scripts/bench_goldleaf_questions_ab.py` | **3** | `PATH[D]`, `HOST`, `PIN` | Sub-benchmarks (`chunky_10k`, `multidim_mob_farms_ab`) | **Low** |
| `scripts/bench_goldleaf_chunky_10k.py` | **3** | `PATH[C]` (+JDK), `LNX`, `BIN`, `MONO`, `TMP` | `Chunky` JAR, `jcmd`, `nvidia-smi` | **Medium** |
| `scripts/bench_goldleaf_empty_to_full.py` | **3** | `PATH[C]`, `LNX`, `BIN` | `nvidia-smi`, target server JARs | **Low** |
| `scripts/bench_goldleaf_bot_chunks.py` | **3** | `PATH[C]`, `LNX`, `BIN`, `MONO` | `node`, `jcmd`, `devstack/`, helper plugins | **Medium** |
| `scripts/bench_goldleaf_night50_ram.py` | **3** | `PATH[C]`, `LNX`, `BIN`, `MONO` | `node`, `jcmd`, `devstack/`, helper plugins | **Medium** |
| `scripts/bench_goldleaf_hdd_recall.py` | **3** | `PATH[C/D]`, `LNX`, `BIN`, `MONO` | Target HDD mount, `node`, `jcmd`, `devstack/` | **Low-Medium** |
| `scripts/bench_goldleaf_smp_autosave_ab.py` | **3** | `PATH[C]`, `LNX`, `BIN`, `MONO` | `node`, `devstack/`, helper plugins | **Medium** |
| `scripts/bench_lca_multiplatform.py` | **3** | `PATH[C]` (+JDK), `HOST`, `LNX`, `PIN`, `BIN`, `MONO` | `LeafAnvil`, `node`, `jcmd`, `perf` | **High** |
| `scripts/bench_lca_vs_mca_live.py` | **3** | `PATH[D]`, `LNX`, `PIN`, `BIN`, `MONO` | `LeafAnvil`, `node`, `jcmd` | **Medium** |
| `scripts/bench_leakcheck.py` | **3** | `PATH[C]`, `HOST` | Target server directory | **Low** |
| `scripts/fuzz_folia.py` | **3** | `PATH[C]`, `LNX`, `PIN`, `BIN`, `MONO` | `jcmd`, `devstack/`, Folia + GoldLeaf JARs | **Medium** |
| `scripts/fuzz_plugin_parity.py` | **3** | `PATH[C]`, `BIN`, `TMP` | Paper + GoldLeaf JARs, plugin JARs, `node` | **Low-Medium** |
| `scripts/goldleaf_alpha_verify.py` | **3** | `PATH[C]`, `BIN`, `MONO`, `TMP` | Paper/Folia/GoldLeaf/Quicksilver JARs, sub-harnesses | **Medium** |
| `scripts/visual_goldleaf_side_by_side.py` | **3** | `PATH[C]` (`/mnt/nvme*`), `HOST`, `LNX`, `PIN` | Dual NVMe mounts, `7970X` CCDs, GPU | **Low (internal demo)** |

### 4.2 Devstack Compatibility & Multi-Node Cluster Harnesses

| Script | Tier | Blockers | Key External / Sibling Deps | Promotion Effort |
| :--- | :---: | :--- | :--- | :---: |
| `devstack/test-paper-compat-ecosystem-gauntlet.py` | **2** | `TMP` | Retail plugin JAR cache, `java` | **Low** |
| `devstack/test-paper-compat-archetype-probes.py` | **2** | `MONO`, `TMP` | `javac`, `devstack/` `Mc777Bot` | **Low** |
| `devstack/test-paper-compat-live-soak.py` | **2** | `LNX`, `BIN`, `MONO`, `TMP` | `jcmd`, retail plugin JARs, `devstack/` | **Medium** |
| `devstack/test-paper-compat-acceptance.sh` | **2** | `MONO` | `devstack/` compose/scripts | **Low** |
| `devstack/test-quicksilver-goldleaf-43214-stress.sh` | **2** | `BIN`, `MONO`, `TMP` | `Quicksilver`, `node`, `devstack/` | **Medium** |
| `devstack/test-quicksilver-goldleaf-{two-node,data-e2e,visibility-e2e,failover-e2e,rolling-upgrade-e2e,adr036-e2e}.sh` | **3** | `PATH[D]` (env-overridable), `BIN`, `MONO` | `Quicksilver`, `node`, `devstack/` | **Low** (already support env overrides; just replace `/home/leaf26/...` fallback with repo-relative discovery) |
| `devstack/test-goldleaf-{chaos-suite,inventory-survival-e2e,perception-symmetry,seam-return-and-fov-e2e,soak}.py` | **3** | `HOST`, `MONO` (+`BIN`/`TMP` on soak/inventory) | `Quicksilver`, `devstack/`, optional `ssh`/`jcmd` | **Medium** |
| `devstack/test-quicksilver-server-switch-regression.py` | **3** | `HOST`, `MONO` | `Quicksilver` | **Low** |
| `devstack/test-cross-machine-bots.py` | **3** | `PATH[C]`, `HOST`, `BIN`, `MONO`, `TMP` | Two-host `ssh` (`fedora` + `bamboo`), `Quicksilver` | **Medium (multi-host)** |

---

## 5. Prioritized Promotion Roadmap into `GoldLeaf/benchmarks/`

Promotion order for independent third-party runs, `GLF-12` hardware submissions (4-8 core VPS, Hetzner Ryzen, Ampere ARM64, Raspberry Pi 5), and multi-fork comparisons (`Paper`, `Purpur`, `LeafMC`, `Folia`, `Pumpkin`, `GoldLeaf`):

1. **Harden `GoldLeaf/benchmarks/Containerfile` (`DONE`):**
   - `verify_goldleaf.py` §2 portability/pipe-draining gaps are resolved; `gcc`, `zlib-ng-compat-devel`, vendored `mc_bot_swarm.c`, `goldleaf_ram_budget.py`, and `goldleaf_gc_telemetry.py` are now promoted into `GoldLeaf/benchmarks/` with precompiled `mc_bot_swarm` inside `benchmarks/Containerfile`.
2. **Add a Shared Portable Topology & Target Resolver (`benchmarks/bench_common.py` + `bench_multi_fork.py`, `DONE`):**
   - Shipped `benchmarks/bench_common.py` and `benchmarks/bench_multi_fork.py` with `--target <engine>=<path>`, dynamic CPU topology discovery (`/sys/devices/system/cpu/online` + `os.cpu_count()`), `tempfile.TemporaryDirectory` workdirs, automatic `java` resolution, multi-run median/min/max aggregation, and `goldleaf-ADR-019` SHA-256 provenance stamping.
3. **Promote Five Multi-Fork Suites into `GoldLeaf/benchmarks/`:**
   - **`mixed-survival`** (from `bench_goldleaf_mixed_survival.py`): persona-driven survival bots + settlements + farms + periodic `save-all` under `--ram-limit 4G|8G`.
   - **`oom-envelope`** (from `bench_goldleaf_4g_oom_envelope.py`): 4 GiB OS-RAM OOM comparison giving baselines equal-or-higher `-Xmx`.
   - **`farm-parity`** (from `bench_multidim_mob_farms_ab.py`): default-config 3-dimension 6-farm vanilla parity gate.
   - **`plugin-stack`** (from `bench_goldleaf_plugin_stack.py` + `devstack/test-paper-compat-archetype-probes.py`): default-active Paper compatibility + anti-cheat (`GrimAC`) false-flag gate.
   - **`efficiency-waf`** (from `bench_goldleaf_efficiency_and_waf.py` + `soak_goldleaf_crash_recovery.py`): `players/core`, NVMe `WAF`, and mid-autosave `SIGKILL` recovery for hosting providers and `GLF-12` submissions.
4. **Decouple Devstack & Alpha Verification Defaults:**
   - Replace `/home/leaf26/...` defaults in `goldleaf_alpha_verify.py`, `fuzz_folia.py`, `fuzz_plugin_parity.py`, and `devstack/test-quicksilver-goldleaf-*.sh` with repo-root relative discovery (`pathlib.Path(__file__).resolve().parents[1]`) + environment overrides (`GOLDLEAF_JAR`, `PAPER_JAR`, `FOLIA_JAR`, `QUICKSILVER_JAR`).
