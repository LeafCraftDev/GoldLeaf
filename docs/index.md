---
title: GoldLeaf - Multithreaded Minecraft 26.3+ Server (Folia + Paper Plugins)
description: GoldLeaf is a multithreaded Minecraft 26.3+ (Java 25) server built on Paper and Folia that runs standard Paper and Folia plugins together across CPU cores with native .lca world storage and accelerated worldgen.
---

# GoldLeaf Documentation

**GoldLeaf** is an open-source, multithreaded Minecraft **`26.3+` (Java 25)** server built on [Paper](https://github.com/PaperMC/Paper) and [Folia](https://github.com/PaperMC/Folia). It spreads a Minecraft world across CPU cores using Folia region threading while running standard Paper, Bukkit, and Folia plugins under one server JAR and keeping upstream Paper and Folia gameplay defaults unchanged.

[Download Releases](https://github.com/LeafCraftDev/GoldLeaf/releases) &middot; [GoldLeaf Landing Page](https://leafcraft.net/mc/goldleaf/) &middot; [Engine Overview](OVERVIEW.md) &middot; [Plugin Compatibility](COMPATIBILITY.md) &middot; [49 Tested Plugins](COMPATIBILITY_MATRIX.md) &middot; [Benchmarks](testing/SCORECARD.md)

---

## Summary

- **Runs Paper and Folia plugins together:** Folia-native plugins (`folia-supported: true`) execute directly on region threads; standard Paper and Bukkit plugins route through GoldLeaf's region compatibility engine by default (`49` live-tested plugins including `EssentialsX`, `WorldGuard`, `WorldEdit`, `CoreProtect`, `LuckPerms`, `GrimAC`, `VaultUnlocked`, `PacketEvents`, `ViaVersion`, `Towny`, `GriefPrevention`, `Chunky`, `Multiverse-Core`, and `QuickShop-Hikari` in the [Verified Plugin Matrix](COMPATIBILITY_MATRIX.md)).
- **Auto-sized region threading for 4-8+ core servers:** Sizes region tick threads from host CPU cores when `threaded-regions.threads <= 0` (stock Folia collapses hosts with `<= 8` cores to 1 tick thread).
- **Native `.lca` world storage with non-destructive `.mca` support:** Existing `.mca` worlds are detected and left unmodified (`auto-migrate-mca: false`). New worlds default to `.lca` (`-53.5%` region disk size and `-47.6%` tight-heap RAM vs. stock Folia in benchmarks) with lossless `--goldleaf-migrate` export back to vanilla `.mca`.
- **Vanilla and Paper gameplay parity by default:** Ships no bundled gameplay tweak toggles and no default mob, hopper, or redstone throttling (`6/6` 3-dimension technical farms verified).
- **Accelerated worldgen, warm restarts, and built-in history:** Bundles native CPU SIMD worldgen (`463.6 cps` vs. `297.4 cps` on tuned CanvasMC `26.3` in Chunky 10k) plus opt-in OpenCL/Vulkan GPU offload, JDK 25 Leyden AOT warm restarts (`~2.3 s`), region-aware `/spark`, and native 4D snapshots and causal rollback (`/goldleaf history` with opt-in `CoreProtectAPI` v10 compatibility).

---

## Quick Start (Java 25 / Minecraft 26.3+)

1. **Audit your existing `plugins/` folder offline** (no server boot and no world file writes):
   ```bash
   java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins
   ```
2. **Start GoldLeaf on OpenJDK 25:**
   ```bash
   java -Xms4G -Xmx4G --enable-native-access=ALL-UNNAMED -jar goldleaf-26.3-<build>.jar --nogui
   ```
3. **Export an `.lca` world back to vanilla `.mca`** (with chunk-by-chunk SHA-256 verification):
   ```bash
   java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate --from lca --to mca --world ./world --output ./world-mca --verify
   ```

Container images (`ghcr.io/leafcraftdev/goldleaf:26.3`), Pterodactyl/Pelican eggs, and wake-on-join hibernation are documented in [packaging/README.md](../packaging/README.md).

---

## Comparison with Paper, Purpur, LeafMC, Folia, and CanvasMC

| Server | Threading | Plugin Compatibility | World Storage | Worldgen & Scale | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Paper** | Single thread | Bukkit / Paper | `.mca` | Java CPU, 1 server | One heavy region slows global TPS |
| **Purpur / LeafMC** | Single thread | Bukkit / Paper | `.mca` / opt-in `.linear` | Java CPU, 1 server | Bundles gameplay toggles and throttling options |
| **Stock Folia** | Multi-thread (`16+` cores) | Folia-native only | `.mca` | Java CPU, 1 server | Rejects Paper plugins; `<= 8` cores defaults to 1 thread |
| **CanvasMC (`26.3`)** | Multi-thread | Folia / Canvas-native | `.mca` | Java CPU, 1 server | Rejects non-Folia Paper plugins |
| **Rust servers** *(Pumpkin, FerrumC)* | Multi-thread | None (no Bukkit/Paper) | Custom | Native CPU, 1 server | Partial vanilla/redstone/anti-cheat parity; low idle RAM |
| **GoldLeaf (`v26.3-beta.1`)** | Multi-thread (`4+` cores) | Folia + Paper (`49` verified) | `.lca` (`.mca` untouched) | Native CPU + opt-in GPU & multi-server | MC `26.3+` / Java 25; blocks `Unsafe`/NMS/raw-`.mca` plugins; beta track |

See [Engine Overview](OVERVIEW.md) for the full feature matrix, Fabric performance-mod comparison (`Lithium`, `FerriteCore`, `C2ME`, `VMP`, `Krypton`, `Sodium`), and hardware tiers.

---

## Documentation Guide

| Guide | What It Covers |
| :--- | :--- |
| [Engine Overview](OVERVIEW.md) | Subsystem architecture, hardware scaling tiers, Paper/Purpur/LeafMC/Folia/CanvasMC comparison, and `config/goldleaf.yml` sections |
| [Operator Runbook](OPERATORS_GUIDE.md) | Complete 27-key `config/goldleaf.yml` table, `--audit-plugins`, `--goldleaf-migrate`, `/goldleaf history`, and release verification |
| [Plugin Compatibility](COMPATIBILITY.md) | Paper-on-Folia compatibility rules, blocked `Unsafe`/NMS/raw-`.mca` boundaries, alternatives (`WorldEdit`, `PacketEvents`, `BlueMap 5`), Geyser/ViaVersion cross-play on Quicksilver, `DEVIATION_*` codes, and `WorldHistoryService` |
| [Verified Plugin Matrix](COMPATIBILITY_MATRIX.md) | Version-pinned live gauntlet, multi-region soak, and `GrimAC` stack results for tested plugins |
| [Barbell Scorecard](testing/SCORECARD.md) | Reproducible benchmarks, CanvasMC head-to-head, `1 -> 16` core scaling, NVMe write amplification, and farm parity gates |
| [Plugin Developer APIs](plugins/README.md) | `PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `WorldHistoryService`, `api/anvil-api`, telemetry, compute, and sharding SPIs |
| [Security Catalog](PLUGIN_SECURITY_CATALOG.md) | Opt-in `--audit-plugins --security` static CWE and backdoor detection rules |
| [Building & Patching](BUILDING.md) | Building GoldLeaf from source on OpenJDK 25 and working with Paperweight patches |
| [Support Policy](SUPPORT_POLICY.md) & [Roadmap](ROADMAP.md) | Version lifecycle, Minecraft `26.4` rebase plan, and beta-to-GA milestones |

---

## Licensing & Disambiguation

- **Server patches & patcher:** GPLv3 ([PATCHES-LICENSE](../PATCHES-LICENSE); does not redistribute Mojang's server JAR), built on [PaperMC/Paper](https://github.com/PaperMC/Paper), [PaperMC/Folia](https://github.com/PaperMC/Folia), and [Tuinity/Moonrise](https://github.com/Tuinity/Moonrise).
- **`.lca` format & converter:** MIT (`api/anvil-api`, `io.github.leafcraftdev:anvil-api`).
- **Disambiguation:** `LeafCraftDev/GoldLeaf` is an independent Folia/Paper server fork and is not affiliated with `Winds-Studio/Leaf` (`LeafMC`), `LeavesMC`, or the `GoldenLeaf` / `LeafCraft` public Minecraft servers.
