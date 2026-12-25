<div align="center">
  <img src="./docs/assets/GoldLeaf_icon.svg" alt="GoldLeaf Emblem" width="112" height="112">
  <h1>GoldLeaf</h1>
  <p>A multithreaded Minecraft <code>26.3+</code> (Java 25) server built on <a href="https://github.com/PaperMC/Paper">Paper</a> and <a href="https://github.com/PaperMC/Folia">Folia</a> that runs standard Paper and Folia plugins on multiple CPU cores while keeping Paper and Folia gameplay defaults intact.</p>
  <p>
    <a href="https://leafcraft.net/mc/goldleaf/">Website</a> &middot;
    <a href="https://docs.leafcraft.net/goldleaf/">Docs</a> &middot;
    <a href="https://github.com/LeafCraftDev/GoldLeaf/releases">Releases</a> &middot;
    <a href="./docs/OVERVIEW.md">Overview</a> &middot;
    <a href="./docs/COMPATIBILITY.md">Plugin Compatibility</a> &middot;
    <a href="./docs/COMPATIBILITY_MATRIX.md">Tested Plugins</a> &middot;
    <a href="./docs/OPERATORS_GUIDE.md">Operator Guide</a> &middot;
    <a href="./docs/testing/SCORECARD.md">Benchmarks</a> &middot;
    <a href="./docs/plugins/README.md">Plugin API</a> &middot;
    <a href="./docs/BUILDING.md">Building</a> &middot;
    <a href="./docs/ROADMAP.md">Roadmap</a>
  </p>
</div>

---

## Summary

GoldLeaf uses Folia's region-threaded core to spread a Minecraft world across CPU cores while loading standard Bukkit, Paper, and Folia plugins under one server JAR.

- **Runs Paper and Folia plugins together:** Native Folia plugins run directly on region threads; standard Paper and Bukkit plugins run through GoldLeaf's region router by default ([tested plugins](./docs/COMPATIBILITY_MATRIX.md)).
- **Scales on standard 4-8+ core hardware:** Sizes region tick threads from the host core count automatically (stock Folia defaults to 1 tick thread on `<= 8` cores).
- **Leaves existing worlds untouched:** Existing `.mca` worlds are detected and kept in `.mca` format. New worlds use `.lca` (`-53.5%` disk size and `-47.6%` tight-heap RAM vs. stock Folia in benchmarks) and convert back to standard `.mca` via `--goldleaf-migrate`.
- **Keeps vanilla and Paper gameplay defaults:** Ships no bundled gameplay tweak toggles and no default mob, hopper, or redstone throttling, and restores region-safe vanilla commands, command blocks, and datapack `/function` execution that stock Folia disables.
- **Faster world generation and restarts:** Includes native CPU world generation (`463.6 cps` vs. `297.4 cps` on tuned CanvasMC `26.3` in Chunky 10k), warm restart caching (`~2.3 s` vs. `~6.8 s`), and region-aware `/spark` profiling.
- **High-density scaling & optional `goldleaf-net` wire codec (`goldleaf-ADR-061..063`):** Holds `1,200` players at `20.00 TPS` on `8c/16t` (`8 GiB` RAM, `0` Full GCs) and `2,400` healthy / `3,000` sustained players on `24c/48t` (`24 GiB` RAM); with the optional `31 KiB` MIT [`goldleaf-net`](./goldleaf-net/README.md) Fabric/NeoForge client mod (`goldleaf:ent_v4`), entity and waypoint wire traffic drops `3.35x-6.25x` (`3,000` dispersed survival players with `450` flying explorers fit under `780 Mbps` / `1 Gbps` uplink) and predictive per-client QoS reallocates freed budget to faster chunk streaming.

---

## Running GoldLeaf

Requires **Java 25** (OpenJDK 25) and Minecraft **`26.3+`**. Download `goldleaf-26.3-<build>.jar` from [Releases](https://github.com/LeafCraftDev/GoldLeaf/releases) and start the server:

```bash
java -Xms4G -Xmx4G --enable-native-access=ALL-UNNAMED -jar goldleaf-26.3-<build>.jar --nogui
```

Container images (`ghcr.io/leafcraftdev/goldleaf:26.3`) and Pterodactyl/Pelican eggs (`packaging/egg-goldleaf.json`) are documented in [`packaging/README.md`](./packaging/README.md).

### Optional Pre-Launch Tools

- **Check plugins before booting:** Scan a `plugins/` folder offline without starting the server or writing world files:
  ```bash
  java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins
  ```
- **Export an `.lca` world back to vanilla `.mca`:** Convert with chunk-by-chunk SHA-256 verification (or set `storage.format: mca` in `config/goldleaf.yml` to create new worlds in `.mca`):
  ```bash
  java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate --from lca --to mca --world ./world --output ./world-mca --verify
  ```

---

## Server Comparison

| Server | Threading | Plugins | World Storage | Worldgen & Scale | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Paper** | Single thread | Bukkit / Paper | `.mca` | Java CPU, 1 server | One heavy area slows the entire server |
| **Purpur / LeafMC** | Single thread | Bukkit / Paper | `.mca` / opt-in `.linear` | Java CPU, 1 server | Bundles gameplay toggles and throttling options |
| **Stock Folia** | Multi-thread (`16+` cores) | Folia-native only | `.mca` | Java CPU, 1 server | Rejects Paper plugins; `<= 8` cores uses 1 thread |
| **CanvasMC (`26.3`)** | Multi-thread | Folia / Canvas-native | `.mca` | Java CPU, 1 server | Rejects non-Folia Paper plugins |
| **Rust servers** *(Pumpkin, FerrumC)* | Multi-thread | None (no Bukkit/Paper) | Custom | Native CPU, 1 server | Partial vanilla/redstone/anti-cheat parity; low idle RAM |
| **GoldLeaf (`v26.3-beta.1`)** | Multi-thread (`4+` cores) | Folia + Paper | `.lca` (`.mca` untouched) | Native CPU + optional GPU & multi-server | MC `26.3+` / Java 25; blocks unsafe NMS plugins; beta track |

Full hardware tiers and benchmark methodology: [`docs/OVERVIEW.md`](./docs/OVERVIEW.md) · [`docs/testing/SCORECARD.md`](./docs/testing/SCORECARD.md).

---

## Compatibility & Current Limits

- **Blocked internal-access plugins:** Plugins that mutate private Minecraft internals via `Unsafe`/NMS reflection or write directly to `region/*.mca` fail closed at load time to protect world and region state. Use standard `WorldEdit` instead of `FAWE`, Folia-native `PacketEvents` instead of legacy `ProtocolLib`, Bukkit `ChunkGenerator` or datapacks instead of `Iris`, and `BlueMap 5` with `bluemap-lca-addon` (or `LeafMap`/`Pl3xMap`) instead of `squaremap`. See [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md) and [`docs/COMPATIBILITY_MATRIX.md`](./docs/COMPATIBILITY_MATRIX.md).
- **Platform support (`v26.3-beta.1`):** Runs on OpenJDK 25 with Linux `x86_64` as the primary verified target, plus tested `linux-aarch64`, `windows-x86_64`, and OpenCL/Vulkan GPU offload support (broader physical hardware validation is tracked in `GLF-12`). Multi-node sharding (`sharding.enabled: false`) is experimental. Keep world backups during beta.

---

## Built-In History, Optional Subsystems & Companion Projects

- **Built-in world history & rollback:** 4D point-in-time snapshots (`.lcp`) are always active as part of GoldLeaf's storage layer, and causal action rollback (`/goldleaf history`) is enabled by default (`history.actions.enabled: true` in `config/goldleaf.yml`; retention and caps live in `config/goldleaf-history.yml`, see [`docs/OPERATORS_GUIDE.md`](./docs/OPERATORS_GUIDE.md)).

Optional subsystems below are disabled by default in `config/goldleaf.yml` (see [`docs/OPERATORS_GUIDE.md`](./docs/OPERATORS_GUIDE.md)):

- **GPU offload:** OpenCL and Vulkan worldgen and packet offload on GPU-equipped hosts.
- **Technical SMP client protocols:** Region-safe responders for `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap`, and `/bot` fake players.
- **Idle hibernation:** Suspend idle servers and wake on player join ([`packaging/README.md`](./packaging/README.md)).
- **Companion projects:** `Quicksilver` (Velocity fork for multi-node world sharding, AES-NI encryption, and pooled Mojang auth), `goldleaf-net` (MIT universal Fabric and NeoForge client mod for `goldleaf:ent_v4` zero-decompression entity/waypoint waves, `goldleaf-ADR-063`), `goldleaf-lod-client` (Fabric `26.3` client mod for Voxy and Distant Horizons), `bluemap-lca-addon` (BlueMap 5 addon), and `api/anvil-api` (MIT-licensed Java 17 `.lca`/`.mca` library).

---

## Verification, Fallback Flags & Building

- **Release verification:** Official releases build native C11 libraries in public GitHub Actions CI with SLSA provenance and CycloneDX SBOMs (`gh attestation verify goldleaf-26.3-<build>.jar -R LeafCraftDev/GoldLeaf`; details in [`SECURITY.md`](./SECURITY.md)).
- **Fallback flags:** Pass `-Dgoldleaf.native.disable=true` to run pure Java without native libraries, or `-Dgoldleaf.locality.strict=true` to enforce stock-Folia thread checks on staging.
- **Build from source** (OpenJDK 25; details in [`docs/BUILDING.md`](./docs/BUILDING.md)):
  ```bash
  ./gradlew applyAllPatches
  ./gradlew :folia-server:createPaperclipJar
  ```

---

## Documentation

| Doc | Contents |
| :--- | :--- |
| [`docs/OVERVIEW.md`](./docs/OVERVIEW.md) | Engine architecture, hardware tiers, and cross-fork comparison |
| [`docs/COMPATIBILITY.md`](./docs/COMPATIBILITY.md) | Plugin compatibility rules, alternatives, public data-access APIs, and `DEVIATION_*` codes |
| [`docs/COMPATIBILITY_MATRIX.md`](./docs/COMPATIBILITY_MATRIX.md) | Version-pinned plugin test results |
| [`docs/OPERATORS_GUIDE.md`](./docs/OPERATORS_GUIDE.md) | `config/goldleaf.yml` reference, `--audit-plugins`, `--goldleaf-migrate`, and `/goldleaf history` |
| [`docs/testing/SCORECARD.md`](./docs/testing/SCORECARD.md) | Reproducible benchmarks, CanvasMC head-to-head, scaling curves, and parity gates |
| [`docs/plugins/README.md`](./docs/plugins/README.md) | Plugin developer APIs (`PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `WorldHistoryService`) |
| [`docs/PLUGIN_SECURITY_CATALOG.md`](./docs/PLUGIN_SECURITY_CATALOG.md) | Opt-in `--audit-plugins --security` CWE and backdoor checks |
| [`docs/BUILDING.md`](./docs/BUILDING.md) · [`docs/ROADMAP.md`](./docs/ROADMAP.md) | Source build workflow and release exit criteria |
| [`docs/SUPPORT_POLICY.md`](./docs/SUPPORT_POLICY.md) · [`docs/AI_USAGE_POLICY.md`](./docs/AI_USAGE_POLICY.md) · [`SECURITY.md`](./SECURITY.md) | Version lifecycle, `26.4` rebase plan, AI contribution policy, and vulnerability reporting |
| [`docs/adr/README.md`](./docs/adr/README.md) · [`docs/DEFINITIONS.md`](./docs/DEFINITIONS.md) | Architecture Decision Records (`001`-`063`) and canonical definitions |
| [`packaging/README.md`](./packaging/README.md) · [`goldleaf-net/README.md`](./goldleaf-net/README.md) · [`goldleaf-lod-client/README.md`](./goldleaf-lod-client/README.md) | OCI containers, Pterodactyl/Pelican egg, hibernation, `goldleaf-net` wire client, and Fabric LOD client |

---

## Upstream & Licensing

Built on [**PaperMC/Paper**](https://github.com/PaperMC/Paper), [**PaperMC/Folia**](https://github.com/PaperMC/Folia), and [**Tuinity/Moonrise**](https://github.com/Tuinity/Moonrise) (third-party credits in [`docs/REFERENCES.md`](./docs/REFERENCES.md)).

- **Server patches & patcher:** **GPLv3** ([`PATCHES-LICENSE`](./PATCHES-LICENSE); does not redistribute Mojang's JAR).
- **`.lca` spec & library:** **MIT** (`api/anvil-api`, `io.github.leafcraftdev:anvil-api`).
- **Disambiguation:** `LeafCraftDev/GoldLeaf` is an independent Folia/Paper fork and is not affiliated with `Winds-Studio/Leaf` (`LeafMC`), `LeavesMC`, or the `GoldenLeaf` / `LeafCraft` public Minecraft servers.
- **Issues & feedback:** Report bugs or plugin regressions via [GitHub Issues](https://github.com/LeafCraftDev/GoldLeaf/issues) or [GitHub Discussions](https://github.com/LeafCraftDev/GoldLeaf/discussions).
