# GoldLeaf Support Policy and Version Lifecycle

Release lifecycle, Minecraft rebase targets, storage portability commitments, and security support boundaries for `LeafCraftDev/GoldLeaf`.

## 1. Release Channels

| Channel | Tag Pattern | Support Posture |
| :--- | :--- | :--- |
| **Beta (`v26.3-beta.*`)** | `v26.3-b<build>` / `latest-26.3` | Active public testing track for Minecraft `26.3` on OpenJDK `25`. Primary tested target is Linux `x86_64`. Maintain offline backups before upgrading. |
| **General Availability (`v26.3.0+`)** | `v26.3.<patch>` | Production track after community beta soak, multi-hardware validation (`GLF-12`), and Wave 1 upstream PR submissions (`GLF-6`). |
| **Unsupported Versions** | `< 26.3`, Java `< 25` | Outside target scope. No backports to legacy obfuscated Minecraft versions. |

## 2. Minecraft Major Update (`26.4+`) Rebase Policy

- **Upstream dependency:** GoldLeaf builds directly against `PaperMC/Paper` (`paperRef`) while maintaining its bundled Folia region-threading base patches (`goldleaf-ADR-001`). Rebase work starts once upstream `Paper` and `Folia` publish working branches for the new Minecraft release.
- **Architectural preparation:** Layer 1 SPI boundaries (`goldleaf-ADR-047`, `goldleaf-ADR-048`) and storage codec support (`api/anvil-api` `26.4` per-block biomes under `goldleaf-ADR-025`) isolate Mojang churn to coarse seams so forward-ports track upstream releases without rewrites.
- **Target cadence:** Publish first preview builds within 14-30 days after stable upstream `Paper` and `Folia` `26.4` branches land, gated on passing unit, native sanitizer, and `6/6` technical farm parity suites.

## 3. World Data Continuity (`.lca` Exit Guarantee)

- **MIT-licensed specification and library:** `LCA-ICD-3.0` and `api/anvil-api` (`io.github.leafcraftdev:anvil-api`) are licensed under MIT and have no dependency on GoldLeaf, Paper, Folia, or Mojang server classes.
- **Built-in reversible export:** Every `goldleaf-26.3-<build>.jar` release ships `--goldleaf-migrate --from lca --to mca --verify` for lossless chunk-by-chunk export back to vanilla `.mca`.
- **Non-destructive `.mca` default:** Booting GoldLeaf against existing `.mca` worlds leaves `.mca` region files unmodified (`storage.auto-migrate-mca: false`).

## 4. Security Fixes and Vulnerability Disclosure

Security scope, SLSA/SBOM release verification commands, and response targets (72-hour acknowledgement, 7-day triage, 14-day Critical/High patch target) are governed by [`SECURITY.md`](../SECURITY.md).
