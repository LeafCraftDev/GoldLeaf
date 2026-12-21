# Verified Plugin Compatibility Matrix

Empirical compatibility status for tested Minecraft `26.3` plugins on GoldLeaf (`v26.3-beta.1`, OpenJDK 25). Every row is tied to a recorded live gauntlet run, multi-region soak, benchmark run, differential packet fuzz, or offline `--audit-plugins` pass. Plugins not listed below have not yet been tested in CI; run `java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins` before deploying untested JARs.

See [`COMPATIBILITY.md`](COMPATIBILITY.md) for `DEVIATION_*` triage codes, supported replacements, and public `:folia-api` data-access examples (`PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `WorldHistoryService`).

## Status Definitions

| Status | Evidence Standard |
| :--- | :--- |
| `LIVE_150P_STACK` | Enabled and exercised under `150` live vanilla-physics bots at `20.00 TPS` with `0` fatal errors and `0` `GrimAC` false flags ([`SCORECARD.md`](testing/SCORECARD.md) Metric 8). |
| `LIVE_SOAKED` | Enabled and exercised in a multi-region live soak (`4` distant regions, warm `.goldleaf/compat-cache/` reboot, `0` `TickThread` errors, `0` fatal hazards; Axis C `GLF-17`). |
| `LIVE_GAUNTLET` | Enabled (`GREEN` in `/plugins`) and exercised in the manifest-driven multi-region ecosystem gauntlet (`2` live MC `26.3` bots across distant Folia regions, RCON and player commands, `0` `TickThread` errors, `0` `VerifyError` exceptions; backed by [`compat-matrix-results.json`](testing/compat-matrix-results.json)). |
| `LIVE_CONFIG_REQUIRED` | Passes preflight and loads on GoldLeaf `26.3`, then self-disables until external credentials (such as a Discord bot token) are configured. |
| `S2C_FUZZED` | Exercised under Paper-vs-GoldLeaf differential S2C packet fuzzing with `0` GoldLeaf-only exceptions (Axis B `GLF-16`). |
| `PREFLIGHT_PASS` | Audited offline with `--audit-plugins` (`SAFE` or `WARN`, `0` `HAZARD` findings); live staging verification recommended before production. |
| `ADAPTER_SHIPPED` | Supported on `.lca` worlds via a thin `:folia-api` companion JAR attached to GitHub Releases. |
| `BLOCKED_FAIL_CLOSED` | Rejected at load time (`COMPAT_REJECTED_UNSAFE`) to protect `.lca` residency, Netty state, or region safety. |
| `UPSTREAM_MC_26_3_INCOMPAT` | Passes GoldLeaf preflight, but the tested upstream plugin release fails on Minecraft `26.3` NMS or API changes. |

<!-- BEGIN GENERATED COMPATIBILITY MATRIX -->

## Live Gauntlet Provenance

| Field | Recorded Value |
| :--- | :--- |
| **Minecraft Target** | `26.3` |
| **GoldLeaf Bundler** | `folia-bundler-26.3.local-SNAPSHOT.jar` (SHA-256 `49ac7ac59135...`, commit `ea12996052fb`) |
| **JVM** | `openjdk version "25.0.5.1" 2026-11-17` |
| **Generated (UTC)** | `2026-12-20T04:17:03Z` |
| **Gauntlet Profiles** | `6/6` passed (`core-smp, extended-smp-a, extended-smp-b, protocol-p2p, protocol-native, negative-expected-reject`) |
| **Manifest Summary** | `49` live-enabled (`GREEN`), `1` config-gated (`DiscordSRV`), `2` fail-closed rejected, `1` upstream MC `26.3` incompatible |

## Tested Third-Party Plugins (Version-Pinned)

| Plugin | Version | Category | Packet Layer | Preflight Tier | Empirical Status | Notes / Alternative |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **EssentialsX** | `2.22.0` | Core, Permissions & Economy | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `S2C_FUZZED`, `LIVE_GAUNTLET` | Logs upstream 'unsupported server version' banner on MC 26.3; core commands and Vault economy operate normally. |
| **LuckPerms** | `5.5.95` | Core, Permissions & Economy | Bukkit/Paper API | `NATIVE_FOLIA` (`SAFE`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `LIVE_GAUNTLET` | Enabled in `extended-smp-a, extended-smp-b, protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **PlaceholderAPI** | `2.12.3` | Core, Permissions & Economy | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp, extended-smp-a, extended-smp-b, protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **VaultUnlocked** | `2.21.0` | Core, Permissions & Economy | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp, extended-smp-a, extended-smp-b, protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **PacketEvents** | `2.15.1` | Protocol & Cross-Version | PacketEvents Provider | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp, extended-smp-b, protocol-p2p` with `0` `TickThread` errors. |
| **ProtocolLib (dev-build)** | `5.5.0-SNAPSHOT` | Protocol & Cross-Version | ProtocolLib Provider | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Boots GREEN and serves FastLogin and InteractiveChat across live MC 26.3 bots with 0 TickThread/VerifyError; prefer PacketEvents where supported. |
| **ProtocolLib2PacketEvents** | `1.0.6` | Protocol & Cross-Version | PacketEvents | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_GAUNTLET` | Boots GREEN over PacketEvents 2.15.1, but throws upstream ByteBuddy JDK 25 (TemporaryPlayerFactory) and unregistered MC 26.3 packet exceptions under live client traffic. |
| **ViaBackwards** | `5.13.0` | Protocol & Cross-Version | Bukkit/Paper API | `NATIVE_FOLIA` (`SAFE`) | `LIVE_GAUNTLET` | Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **ViaVersion** | `5.13.1-SNAPSHOT` | Protocol & Cross-Version | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp, extended-smp-b` with `0` `TickThread` errors. |
| **GrimAC** | `2.3.75-62963a7` | Anti-Cheat & Security | PacketEvents | `NATIVE_FOLIA` (`WARN`) | `LIVE_150P_STACK`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **Orebfuscator** | `5.6.2` | Anti-Cheat & Security | ProtocolLib (Hard) | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Boots GREEN on ProtocolLib 5.5.0-SNAPSHOT, but throws NPE reading raw chunk packet byte[] on sparse .lca buffers under live bots; use Paper anti-xray or storage.format: mca. |
| **Bolt** | `1.2.37` | Protection, Claims & World Management | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **Chunky** | `1.5.120` | Protection, Claims & World Management | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Read-only .mca check warns on .lca worlds and falls back to World#isChunkGenerated. |
| **CoreProtect CE** | `25.0` | Protection, Claims & World Management | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **GriefPrevention** | `16.18.8` | Protection, Claims & World Management | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`, `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **Multiverse-Core** | `5.8.3-pre` | Protection, Claims & World Management | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **Towny** | `0.103.3.0` | Protection, Claims & World Management | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `S2C_FUZZED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **WorldEdit** | `7.4.7-beta-01` | Protection, Claims & World Management | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **WorldGuard** | `7.0.22` | Protection, Claims & World Management | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_150P_STACK`, `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **AxTrade** | `1.29.0` | Shops, Menus & Trading | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **DeluxeMenus** | `1.14.1-Release` | Shops, Menus & Trading | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **EconomyShopGUI** | `7.4.0` | Shops, Menus & Trading | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **QuickShop-Hikari** | `6.3.0.5` | Shops, Menus & Trading | PacketEvents | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **AuraSkills** | `2.4.0` | Custom Content, Mobs, NPCs & RPG | PacketEvents | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **BetterModel** | `3.9.0-SNAPSHOT-564` | Custom Content, Mobs, NPCs & RPG | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **CraftEngine** | `26.11` | Custom Content, Mobs, NPCs & RPG | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **FancyNpcs** | `2.12.1+383` | Custom Content, Mobs, NPCs & RPG | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `S2C_FUZZED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **LibsDisguises** | `26.12.15` | Custom Content, Mobs, NPCs & RPG | PacketEvents | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **MythicMobs** | `5.14.0` | Custom Content, Mobs, NPCs & RPG | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **ajLeaderboards** | `2.11.0-b339` | Holograms, HUD & Leaderboards | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **DecentHolograms** | `2.10.2` | Holograms, HUD & Leaderboards | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`, `COMPAT_SERVER_REFLECTION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **FancyHolograms** | `3.0.0-SNAPSHOT.95` | Holograms, HUD & Leaderboards | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_OPAQUE_UNSAFE`, `COMPAT_PACKET_DTO_UNSAFE`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **TAB** | `6.2.1` | Holograms, HUD & Leaderboards | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **AuthMeReloaded (Folia)** | `6.0.1` | Auth, Skins, Chat & Analytics | PacketEvents | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b, protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **DiscordSRV** | `1.30.5` | Auth, Skins, Chat & Analytics | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_CONFIG_REQUIRED` | Loads on GoldLeaf 26.3 and self-disables until a Discord bot token is configured. |
| **FastLogin** | `1.12-SNAPSHOT` | Auth, Skins, Chat & Analytics | ProtocolLib (Optional) | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **FreedomChat** | `1.7.10` | Auth, Skins, Chat & Analytics | Bukkit/Paper API | `NATIVE_FOLIA` (`SAFE`) | `LIVE_GAUNTLET` | Enabled in `core-smp` with `0` `TickThread` errors. |
| **InteractiveChat** | `2026.1.4.0` | Auth, Skins, Chat & Analytics | ProtocolLib (Optional) | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `protocol-p2p, protocol-native` with `0` `TickThread` errors. |
| **LibertyBans** | `1.2.0-M1` | Auth, Skins, Chat & Analytics | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **Plan (Player Analytics)** | `5.9-build-3979` | Auth, Skins, Chat & Analytics | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **SkinsRestorer** | `15.12.7` | Auth, Skins, Chat & Analytics | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`, `COMPAT_PACKET_DTO_UNSAFE`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-b` with `0` `TickThread` errors. |
| **BentoBox** | `3.26.0` | Gameplay, Utility & Scripting | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `S2C_FUZZED`, `LIVE_GAUNTLET` | Preflight codes: `DEVIATION_LCA_READ_ONLY_MCA`, `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **ChestSort** | `1.3` | Gameplay, Utility & Scripting | Bukkit/Paper API | `COMPAT_INTAKE_REWRITTEN` (`WARN`) | `LIVE_GAUNTLET` | Enabled in `core-smp` with `0` `TickThread` errors. |
| **GSit** | `3.9.0` | Gameplay, Utility & Scripting | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_SERVER_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **HuskHomes** | `4.11.2` | Gameplay, Utility & Scripting | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `core-smp` with `0` `TickThread` errors. |
| **Simple Voice Chat** | `2.6.28` | Gameplay, Utility & Scripting | Bukkit/Paper API | `NATIVE_FOLIA` (`WARN`) | `S2C_FUZZED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **SimpleTpa** | `8.0` | Gameplay, Utility & Scripting | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_SOAKED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **Skript** | `2.17.2` | Gameplay, Utility & Scripting | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `S2C_FUZZED`, `LIVE_GAUNTLET` | Preflight codes: `COMPAT_OPAQUE_REFLECTION`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`. Enabled in `extended-smp-a` with `0` `TickThread` errors. |
| **BlueMap** | `5.31` | Live Maps | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `ADAPTER_SHIPPED`, `LIVE_GAUNTLET` | Read-only .mca renderer (warns on .lca worlds); pair with BlueMap .lca RegionType addon or storage.format: mca. |
| **Pl3xMap** | `26.3-557` | Live Maps | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `LIVE_GAUNTLET` | Read-only .mca renderer (warns on .lca worlds); use LeafMap or storage.format: mca for disk renders. |
| **Dynmap** | `3.7-beta-8` | Incompatible / Blocked | Bukkit/Paper API | `COMPAT_ESCALATED_WARN` (`WARN`) | `UPSTREAM_MC_26_3_INCOMPAT` | Upstream MC 26.3 NMS helper incompatibility (missing BiomeBase / CraftChunk#getHandle in 3.7-beta-8). |
| **FastAsyncWorldEdit (FAWE)** | `2.16.3` | Incompatible / Blocked | Bukkit/Paper API | `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | `BLOCKED_FAIL_CLOSED` | Blocked at preflight (DEVIATION_SPARSE_LCA_RESIDENCY, DEVIATION_NATIVE_WORLDGEN_PIPELINE, DEVIATION_ZERO_ALLOC_CONNECTION). Use WorldEdit. |
| **squaremap** | `1.3.13.6` | Incompatible / Blocked | Bukkit/Paper API | `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | `BLOCKED_FAIL_CLOSED` | Blocked at preflight (DEVIATION_REGIONIZER_INTERNALS, DEVIATION_LCA_DISK_FORMAT). Use LeafMap, Pl3xMap, or BlueMap. |
| **Iris & NMS worldgen hooks** | N/A | Incompatible / Blocked | NMS Internals | `COMPAT_REJECTED_UNSAFE` | `BLOCKED_FAIL_CLOSED` | `DEVIATION_NATIVE_WORLDGEN_PIPELINE`. Use a Bukkit `ChunkGenerator` or datapack worldgen. |
| **PlasmoVoice** | `2.2.1` | Incompatible / Blocked | Native JNI | `COMPAT_REJECTED_UNSAFE` | `BLOCKED_FAIL_CLOSED` | Triggers `COMPAT_NATIVE_JNI` in static corpus audit. Use Simple Voice Chat (`voicechat`). |
| **Emotecraft** | `3.6.0-b.182` | Incompatible / Blocked | Netty Reflection | `COMPAT_REJECTED_UNSAFE` | `BLOCKED_FAIL_CLOSED` | Triggers `DEVIATION_ZERO_ALLOC_CONNECTION` in static corpus audit. |

## ProtocolLib vs. PacketEvents Empirical Verification

| Stack Profile | Packet Provider | Consumer Plugins Verified | Live MC 26.3 Bots | TickThread / Verify Errors | Live Packet Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `protocol-p2p` | `PacketEvents 2.15.1` + `ProtocolLib2PacketEvents 1.0.6` | `Orebfuscator` (ENABLED_GREEN), `InteractiveChat` (ENABLED_GREEN), `FastLogin` (ENABLED_GREEN) | 2/2 connected (min chunks=228, min packets=2825) | `0` / `0` | Boots `GREEN`, but `ProtocolLib2PacketEvents 1.0.6` throws upstream ByteBuddy JDK 25 (`TemporaryPlayerFactory`) and unregistered MC `26.3` packet errors under live client traffic. |
| `protocol-native` | `ProtocolLib 5.5.0-SNAPSHOT` (dev-build) | `Orebfuscator` (ENABLED_GREEN), `InteractiveChat` (ENABLED_GREEN), `FastLogin` (ENABLED_GREEN) | 2/2 connected (min chunks=243, min packets=2380) | `0` / `0` | `FastLogin`, `InteractiveChat`, and `AuthMe` run with `0` errors across distant-region bots; `Orebfuscator 5.6.2` throws NPE reading raw chunk `byte[]` on sparse `.lca` buffers. |

## Commercial and Proprietary Plugins (Not Redistributed in CI)

GoldLeaf CI does not redistribute paid or license-restricted JARs. Operators who own these plugins can audit and run them locally via `devstack/test-paper-compat-ecosystem-gauntlet.py --commercial-dir /path/to/jars` or `java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins`.

| Plugin | Category | Packet Dependency | Status / Verified Open Alternative |
| :--- | :--- | :--- | :--- |
| **ItemsAdder** | Custom Content, Mobs, NPCs & RPG | ProtocolLib (Legacy) | Commercial (not bundled; test locally via --commercial-dir) |
| **Oraxen** | Custom Content, Mobs, NPCs & RPG | PacketEvents | Commercial (not bundled; test locally via --commercial-dir) |
| **Nexo** | Custom Content, Mobs, NPCs & RPG | PacketEvents | Commercial (not bundled; test locally via --commercial-dir) |
| **Citizens** | Custom Content, Mobs, NPCs & RPG | Bukkit/Paper API | Commercial / CI unavailable (test locally via --commercial-dir; verified alternative: FancyNpcs) |
| **Lands** | Protection, Claims & World Management | Bukkit/Paper API | Commercial (test locally via --commercial-dir; verified alternatives: Towny, GriefPrevention, WorldGuard) |
| **nLogin** | Auth, Skins, Chat & Analytics | ProtocolLib / PacketEvents | Commercial / proprietary (test locally via --commercial-dir; verified alternative: AuthMeReloaded 6.0.1-Folia) |

<!-- END GENERATED COMPATIBILITY MATRIX -->

## First-Party Companion Plugins

First-party companion plugins are tracked separately from third-party compatibility counts.

| Plugin | Role | Status |
| :--- | :--- | :--- |
| **LeafRTP** *(LeafCraft sibling project)* | Random Teleport | Tested alongside the `7` third-party plugins in [`SCORECARD.md`](testing/SCORECARD.md) Metric 8 (`8` plugins + `1` test harness = `9/9`). |
| **`bluemap-lca-addon`** | BlueMap 5 `.lca` `RegionType` bridge | Built in CI (`:bluemap-lca-addon:jar`) against `:folia-api` `PaperChunkDataReadSpi` and attached to GitHub Releases. |

## Retail Static Audit Corpus Summary

In Axis A (`GLF-15` / `GLF-18`, `fp-fn-report.json`), `54` retail plugin JARs (`35` Folia, `11` Bukkit, `8` Paper) were audited offline (`SAFE=14`, `WARN=36`, `HAZARD=4`; rejected JARs: `FastAsyncWorldEdit`, `PlasmoVoice`, `emotecraft`, and internal `LeafFuzz` test harness).

To add a community-verified plugin row, open a GitHub Discussion or Issue attaching `goldleaf-26.3-<build>.jar --audit-plugins --json` output and a staging boot log summary.
