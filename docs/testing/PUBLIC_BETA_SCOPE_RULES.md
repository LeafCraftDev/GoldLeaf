# GoldLeaf Public Beta Scope Rules

This document defines participant scope, testing phases, out-of-scope boundaries, severity tiers, and bug report evidence requirements for the GoldLeaf public adversarial beta (`v26.3-beta.1` and subsequent beta windows). Operators link this file when announcing the beta server to satisfy [`BT-00`](./BETA_TEST_PROCEDURES.md#bt-00) (`Publish scope rules`).

---

## Testing Phases

Public beta testing is split into two sequential phases separated by an offline world backup (`/save-off`, `/save-all flush`, copy `./world`, `/save-on`).

### Phase 1: Survival and Technical SMP (Vanilla Clients)

- **Allowed clients:** Unmodified Minecraft `26.3` clients and standard client-side performance or technical display mods (Sodium, Lithium, Iris, MiniHUD, Litematica, Carpet/Servux HUD, Jade, Distant Horizons, Voxy).
- **Allowed server-side stress:**
  - Single-region non-cramming entity piles (boats, minecarts, armor stands, XP orbs, falling blocks, bubble-column arrows; [`BT-01`](./BETA_TEST_PROCEDURES.md#bt-01)).
  - Skylight thrashing roofs, villager pathfinder mazes, redstone and hopper-minecart cascades, and flying machines ([`BT-02`](./BETA_TEST_PROCEDURES.md#bt-02)..[`BT-04`](./BETA_TEST_PROCEDURES.md#bt-04)).
  - Region merge anchors, cross-region border contraptions, and cross-dimension vehicle/portal transitions ([`BT-05`](./BETA_TEST_PROCEDURES.md#bt-05), [`BT-06`](./BETA_TEST_PROCEDURES.md#bt-06), [`BT-19`](./BETA_TEST_PROCEDURES.md#bt-19), [`BT-20`](./BETA_TEST_PROCEDURES.md#bt-20)).
  - High-entropy legal chunks, dense legal block entities, nested shulker/bundle/book inventories, and update-suppression contraptions ([`BT-07`](./BETA_TEST_PROCEDURES.md#bt-07)..[`BT-11`](./BETA_TEST_PROCEDURES.md#bt-11), [`BT-23`](./BETA_TEST_PROCEDURES.md#bt-23), [`BT-24`](./BETA_TEST_PROCEDURES.md#bt-24)).
  - Concurrent cross-region Paper plugin transactions and cross-border claim tests ([`BT-21`](./BETA_TEST_PROCEDURES.md#bt-21), [`BT-22`](./BETA_TEST_PROCEDURES.md#bt-22)).
  - Coordinated elytra exploration and terrain generation ([`BT-13`](./BETA_TEST_PROCEDURES.md#bt-13)).
- **Disallowed during Phase 1:** Packet fuzzers, modified exploit clients, headless bot swarms, and automated reconnect floods (held for Phase 2 so vanilla SMP gameplay telemetry stays unpolluted).

### Phase 2: Anarchy and Protocol Red-Team (Modified Clients and Bots)

- **Gate before opening Phase 2:** Operator records a pre-Phase-2 offline `./world` snapshot and announces Phase 2 opening on the beta channel.
- **Allowed activities:**
  - Modified clients, custom protocol scripts, and automated bot swarms against the designated beta server port.
  - Malformed frames, oversized serverbound book/NBT/custom-payload packets (`goldleaf-ADR-012`; [`BT-14`](./BETA_TEST_PROCEDURES.md#bt-14)).
  - Legal and boundary-case clientbound chunk-ban / book-ban constructs (`goldleaf-ADR-022`; [`BT-15`](./BETA_TEST_PROCEDURES.md#bt-15)).
  - Serverbound recipe-book, tab-completion, anvil, sign, and container spam ([`BT-16`](./BETA_TEST_PROCEDURES.md#bt-16)), outbound broadcast amplification ([`BT-17`](./BETA_TEST_PROCEDURES.md#bt-17)), and TCP join/quit or slowloris churn ([`BT-18`](./BETA_TEST_PROCEDURES.md#bt-18)).
  - Multi-account chunk-generation backpressure probes ([`BT-13`](./BETA_TEST_PROCEDURES.md#bt-13)) and cross-region dupe attempts ([`BT-19`](./BETA_TEST_PROCEDURES.md#bt-19)..[`BT-23`](./BETA_TEST_PROCEDURES.md#bt-23)).

---

## Scope Boundaries

Testing applies strictly to the announced GoldLeaf Minecraft server process and its game protocol port (`TCP`). The following actions remain outside the beta program:

- **External L3/L4 volumetric network DDoS:** UDP/TCP reflection, SYN floods, bandwidth saturation against the host VPS, upstream ISP, or proxy network interfaces. Volumetric attacks measure host firewall capacity rather than GoldLeaf server behavior.
- **Host, OS, and third-party infrastructure targeting:** Attacks against SSH, RCON, web panels, Discord bots, Mojang authentication servers, or other players' IP addresses and accounts.
- **Social engineering and credential theft:** Phishing, account hijacking, or operator impersonation.
- **Harassment and illegal content:** Abuse in public chat, signs, books, or Discord channels outside reproducible technical payloads.

---

## Severity Classification and Bounty Targets

Findings map directly to Section 7 of [`BETA_TEST_CHECKLIST.md`](./BETA_TEST_CHECKLIST.md#7-failure-classification-and-required-evidence):

| Severity | Qualifying Failure Condition | Reporting Channel |
| :--- | :--- | :--- |
| **P0 (Critical)** | JVM crash (`hs_err_pid*.log`), native `SIGSEGV`/`SIGILL`, Linux OOM kill while JVM heap stays below `-Xmx`, silent chunk or `.lca` world corruption across restart, or verified item/currency duplication | Private report via [`SECURITY.md`](../../SECURITY.md) (do not broadcast active crash or dupe exploits in public chat before triage) |
| **P1 (High)** | Unbounded process `PSS`/`RSS` or FD growth at steady state, `[GoldLeaf-Hazard]` / `TickThread` / `QsbrReclaimer` violation, vanilla client disconnect from chunk-ban or book-ban (`goldleaf-ADR-022`), or cross-region lag bleed degrading unrelated regions below `20.0 TPS` | GitHub issue or private beta triage channel |
| **P2 (Medium)** | Single-region MSPT spike disproportionate to stock Folia, false-positive `goldleaf-ADR-012` throttling on legitimate players, or Paper plugin (`goldleaf-ADR-044`) compatibility error | GitHub issue with plugin name and version |

---

## Required Evidence for Bug Reports

Include the following fields so operators can correlate client actions with server telemetry (`proc_metrics.csv`, NMT snapshots, and `logs/latest.log`):

1. **UTC timestamp** of the incident (to the minute) and phase (`Phase 1` or `Phase 2`).
2. **World, dimension, and block coordinates** (`X, Y, Z`) where the construct or exploit ran.
3. **Client version and mod/tool list** (exact Minecraft version, client mods, or custom packet payload structure for Phase 2).
4. **Minimal reproduction steps** (ordered actions, schematic/command list, or packet hex dump) and observed vs. expected behavior.
5. **Client-side artifacts** (disconnect message text, client crash log, or screenshot/F3 overlay when relevant).
