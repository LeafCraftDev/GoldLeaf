<div align="center">
  <img src="./docs/assets/GoldLeaf_icon.svg" alt="GoldLeaf Emblem" width="112" height="112">
  <h1>GoldLeaf</h1>
  <p>A multithreaded <a href="https://github.com/PaperMC/Folia">Folia</a> server fork for Minecraft <code>26.3+</code> (Java 25) that runs standard Paper and Folia plugins without changing vanilla gameplay.</p>
  <p>
    <a href="https://github.com/LeafCraftDev/GoldLeaf/releases">Releases</a> &middot;
    <a href="./docs/OVERVIEW.md">Overview</a> &middot;
    <a href="./docs/COMPATIBILITY.md">Plugin Compatibility</a> &middot;
    <a href="./docs/OPERATORS_GUIDE.md">Operator Guide</a> &middot;
    <a href="./docs/testing/SCORECARD.md">Benchmarks</a> &middot;
    <a href="./docs/BUILDING.md">Building</a> &middot;
    <a href="./SECURITY.md">Security</a> &middot;
    <a href="./docs/ROADMAP.md">Roadmap</a>
  </p>
</div>

---

## Capabilities

GoldLeaf modifies server threading, storage, memory residency, and plugin compatibility while keeping Paper and Folia gameplay defaults intact (no bundled gameplay tweak toggles and no default mob or redstone throttling) and targeting public Bukkit, Paper, and Folia APIs.

### Default Subsystems

- **Multi-core region threading on 4-8+ core hosts:** Sizes Folia region tick threads from host core count when `threaded-regions.threads <= 0` (stock Folia defaults to 1 tick thread on `<= 8` cores).
- **Paper and Folia plugin compatibility:** Plugins declaring `folia-supported: true` bypass intake; standard Bukkit and Paper plugins load through GoldLeaf's region-routing and cached bytecode intake layer ([`goldleaf-ADR-044`](./docs/adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)), active by default with no `goldleaf.yml` keys. Plugins that access private Minecraft internals or read `.mca` files directly fail closed at load time (see [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md)).
- **Native `.lca` world storage:** New worlds default to `.lca` (`-53.5%` disk on the 4,096-chunk benchmark, `-47.6%` tight-heap RSS vs. stock Folia) with inline Hamming `(72,64)` [`SEC-DED`](docs/DEFINITIONS.md#hamming-sec-ded) 1-bit error recovery. Existing `.mca` worlds are detected and left unmodified; `--goldleaf-migrate` converts `.lca` worlds back to `.mca` with chunk-by-chunk SHA-256 verification.
- **Accelerated world generation and restarts:** Precompiled native CPU SIMD code accelerates vanilla-exact world generation (`~3.5x` vs. Paper/Folia), and Project Leyden AOT cuts warm restarts from `~6.8 s` to `~2.3 s`.
- **Region-aware Spark profiling:** `/spark profiler`, `/spark tps`, and `/spark health` are active by default.

### Optional Subsystems (disabled by default in `config/goldleaf.yml`)

- **GPU acceleration:** OpenCL / Vulkan worldgen and packet offload on GPU-equipped hosts (bypassed on CPU-only hosts).
- **Technical SMP responders:** Region-safe protocol responders for `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap`, and `/bot` fake players.
- **Server hibernation:** Suspend idle servers to `0 MiB` RAM and wake on player join via CRIU.

### Companion Projects

- **`Quicksilver`:** Distribute one continuous world across multiple servers with stay-in-play player transfers ([`startConfigCount=0`](docs/DEFINITIONS.md#startconfigcount)).
- **`goldleaf-lod-client`:** Fabric client mod for 256-chunk distant terrain in Voxy and Distant Horizons.
- **`api/anvil-api`:** Standalone MIT-licensed tool and library for reading and converting `.lca` / `.mca` worlds.

---

## Cross-Fork Comparison

| Server | Threading | Plugins | Storage | Worldgen / Scale | Trade-offs |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Paper** | Single thread | Bukkit / Paper | `.mca` | Java CPU, 1 server | One heavy area lags the whole server |
| **Purpur / LeafMC** | Single thread | Bukkit / Paper | `.mca` / forks | Java CPU, 1 server | Ships gameplay toggles & lag-hiding throttling |
| **Stock Folia** | Multi-thread (needs `16+` cores) | Folia-native only | `.mca` | Java CPU, 1 server | Breaks Paper plugins; `<= 8` cores uses 1 thread |
| **Rust rewrites** *(Pumpkin, FerrumC)* | Multi-thread | None (no Bukkit/Paper) | Custom | Native CPU, 1 server | Partial vanilla/redstone/anti-cheat parity; `< 0.3 s` boot |
| **GoldLeaf** | Multi-thread (`4+` cores) | Folia + Paper | `.lca` (`.mca` untouched) | Native CPU + optional GPU & multi-server | MC `26.3+` / Java 25 only; blocks unsafe NMS plugins; open alpha |

Deep dive, hardware tiers, and benchmarks: [`docs/OVERVIEW.md`](./docs/OVERVIEW.md) · [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md) · [`docs/testing/SCORECARD.md`](./docs/testing/SCORECARD.md).

---

## Repository Layout

| Path | Contents |
| :--- | :--- |
| `folia-api/`, `folia-server/` | [`Paperweight`](docs/DEFINITIONS.md#paperweight) patch sets (`minecraft-patches/`, `paper-patches/`) and JDK 25 server sources |
| `folia-server/native/` | C11 SIMD (`AVX2`/`AVX-512`/`NEON`), OpenCL/Vulkan kernels, and `fuzz/` libFuzzer harnesses |
| `benchmarks/` | Containerized verification suite, `.lca` self-test, and cross-fork benchmark kit |
| `goldleaf-lod-client/` | Fabric client mod for 256-chunk Voxy & Distant Horizons `.lca` LOD streaming |
| `packaging/` | `Containerfile`, CRIU / Leyden AOT wake-on-join setup, and `oss-fuzz/` templates |
| `docs/` | `OVERVIEW.md`, `COMPATIBILITY.md`, `OPERATORS_GUIDE.md`, `BUILDING.md`, `ROADMAP.md`, `REQUIREMENTS.md`, `testing/` (`SCORECARD.md`, methodology, suites), `adr/` (`001`-`053`) |

---

## Usage & Build

Download the JDK 25 Paperclip JAR from [Releases](https://github.com/LeafCraftDev/GoldLeaf/releases). Each block below is an independent task; run only what is needed (for supply-chain, `.lca` round-trip, and benchmark verification procedures, see [`docs/testing/`](./docs/testing/README.md)).

### Run the Server

Existing `.mca` worlds are auto-detected and left untouched (`auto-migrate-mca: false`):

```bash
java -Xms4G -Xmx4G -jar goldleaf-26.3-paperclip.jar --nogui
```

### Offline Plugin Audit (Optional)

Scan a `plugins/` folder before booting the server without starting the world (see [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md) for what plugins work and [`docs/OPERATORS_GUIDE.md`](./docs/OPERATORS_GUIDE.md#2-offline-plugin-audit-runbook---audit-plugins) for all CLI flags):

```bash
java -jar goldleaf-26.3-paperclip.jar --audit-plugins ./plugins
```

### Export `.lca` Back to Vanilla `.mca` (Optional)

Losslessly convert an `.lca` world back to vanilla `.mca` with chunk-by-chunk `--verify`:

```bash
java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate --from lca --to mca --world ./world --output ./world-mca --verify
```

### Build from Source

Requires OpenJDK 25 (details in [`docs/BUILDING.md`](./docs/BUILDING.md)). Run both commands in order:

```bash
./gradlew applyAllPatches
./gradlew :folia-server:createPaperclipJar
```

**Target support (Open Alpha):** Primary verified target is single-host **Linux `x86_64` on JDK 25** (keep world backups). `linux-aarch64` (QEMU-verified), `windows-x86_64` (CPU/worldgen `.dll`s), macOS, GPU offload, and multi-node sharding (`sharding.enabled: false`) are experimental.

---

## Documentation

| Doc | Contents |
| :--- | :--- |
| [`docs/OVERVIEW.md`](./docs/OVERVIEW.md) | Full overview, hardware tiers, comparison matrix, and `config/goldleaf.yml` |
| [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md) | Plugin compatibility guide, `--audit-plugins` results, replacements, and `DEVIATION_*` codes |
| [`docs/OPERATORS_GUIDE.md`](./docs/OPERATORS_GUIDE.md) | Operator runbooks: `config/goldleaf.yml` key reference, `--audit-plugins`, `--goldleaf-migrate`, rollback & release verification |
| [`docs/testing/SCORECARD.md`](./docs/testing/SCORECARD.md) | Benchmarks: `1->16` core scaling, `9/9` Paper+`GrimAC`, `6/6` farms, SSD [`WAF`](docs/DEFINITIONS.md#waf), `Quicksilver` |
| [`docs/DEFINITIONS.md`](./docs/DEFINITIONS.md) | Canonical definitions: work classes, rules/gates, disambiguated taxonomies, domain terms & code-bound diagnostic registries |
| [`docs/testing/`](./docs/testing/README.md) · [`SECURITY.md`](./SECURITY.md) | Testing standards, benchmark/parity methodology, CI/fuzz suites, third-party self-verification, VDP |
| [`goldleaf-ADR-044`](./docs/adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md) | Lock-free Paper-on-Folia plugin intake, completed Bukkit APIs, fail-closed rules |
| [`docs/adr/README.md`](./docs/adr/README.md) · [`REGION_LOGIC.md`](./REGION_LOGIC.md) | ADRs `001`-`053` & Folia region scheduler |
| [`docs/REQUIREMENTS.md`](./docs/REQUIREMENTS.md) · [`docs/TRACEABILITY.md`](./docs/TRACEABILITY.md) | Formal requirements & verification traceability |
| [`docs/BUILDING.md`](./docs/BUILDING.md) · [`docs/ROADMAP.md`](./docs/ROADMAP.md) | Patch/native build workflow & alpha exit criteria |
| [`goldleaf-lod-client/README.md`](./goldleaf-lod-client/README.md) · [`packaging/README.md`](./packaging/README.md) | Voxy/DH `.lca` LOD client & CRIU/AOT containers |

---

## Upstream & Licensing

Upstream: [**PaperMC/Folia**](https://github.com/PaperMC/Folia), [**PaperMC/Paper**](https://github.com/PaperMC/Paper), [**Tuinity/Moonrise**](https://github.com/Tuinity/Moonrise), plus third-party libraries in [`docs/REFERENCES.md`](./docs/REFERENCES.md).

- **Server patches & patcher:** **GPLv3** ([`PATCHES-LICENSE`](./PATCHES-LICENSE); never redistributes Mojang's JAR).
- **`.lca` spec & `.lca <-> .mca` CLI:** **MIT** (`api/anvil-api`).
