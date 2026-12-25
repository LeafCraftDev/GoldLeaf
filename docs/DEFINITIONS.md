# GoldLeaf Canonical Definitions & Symbol Table

Single source of truth for operational work classes, defect severities, release-track gating, safety/threading/process rules, overloaded-term disambiguation, domain terminology, and code-bound diagnostic registries in **GoldLeaf** (`LeafCraftDev/GoldLeaf`, Folia `26.3+` / JDK 25, including `Quicksilver`, `:GoldLeaf:storage-daemon`, and multi-machine sharding; Linear team `GLF`).

Normative requirements live in [`REQUIREMENTS.md`](REQUIREMENTS.md), traceability in [`TRACEABILITY.md`](TRACEABILITY.md), locked static predicates in [`INVARIANT_CONTRACTS.json`](INVARIANT_CONTRACTS.json), build/verification commands in [`BUILDING.md`](BUILDING.md), release milestones in [`ROADMAP.md`](ROADMAP.md), and provenance-locked benchmarks in [`testing/SCORECARD.md`](testing/SCORECARD.md).

---

## Non-Drift Policy & Deep-Linking Contract

Every defined entry below uses a stable `####` heading so any document can deep-link directly to `DEFINITIONS.md#<slug>` (the documentation analogue of `@governedBy` / `@trace` symbol binding). [`scripts/check_goldleaf_definitions.py`](../scripts/check_goldleaf_definitions.py) (enforced fail-closed as **Lock 7** in [`scripts/check_goldleaf_invariants.py`](../scripts/check_goldleaf_invariants.py) and **Stage 0** `INTAKE-006` in [`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py)) mechanically checks six invariants:

| Check | Enforcement | What It Mechanically Verifies |
| :--- | :--- | :--- |
| **`DEF-001`** | Fail-closed (`ERROR`, all `.md`) | Every relative file link and `#anchor` link across all GoldLeaf Markdown files resolves on disk to an existing file and GitHub-slugged heading; parent-monorepo relative path escapes are rejected. |
| **`DEF-002`** | Fail-closed (`ERROR`, all `.md`) | Every `Verified symbols:` entry exists verbatim in its declared Java, C11, or Python backing file; `GOLDLEAF_NATIVE_ABI_VERSION` matches `folia-server/native/goldleaf_native.h`; no GoldLeaf `.md` file cites a stale/invented `DEVIATION_*`, `GL_ERR_*`, `GL-PATCH-*`, `INTAKE-*`, or `SHARD_*` identifier. |
| **`DEF-003`** | Fail-closed (`ERROR`, all `.md`) | Every `goldleaf-ADR-NNN` and `REQ-GL-*` reference exists in `docs/adr/` and `docs/REQUIREMENTS.md`; external monorepo IDs in `Governed by:` are explicitly tagged `external:`. |
| **`DEF-004`** | Fail-closed (`ERROR`) | Every exported constant in live code registries (`GL_OK`/`GL_ERR_*`, `GL-PATCH-*`, `INTAKE-*`, `DEVIATION_*`, core `COMPAT_*`, `SHARD_*`) is documented in `DEFINITIONS.md`. |
| **`DEF-005`** | Fail-closed (`ERROR`) | Zero duplicate `####` anchor slugs and zero colliding unqualified `Aliases:` entries without explicit `Disambiguates:` scope. |
| **`DEF-006`** | Fail-closed on top-level normative docs (`README.md`, `docs/BUILDING.md`, `docs/OPERATORS_GUIDE.md`, `docs/REQUIREMENTS.md`, `docs/ROADMAP.md`, `docs/testing/README.md`); advisory (`WARN`) on historical ADRs (`001`–`053`) | First prose occurrence of curated defined terms links directly to `DEFINITIONS.md#<slug>`. |

---

## Quick Index

| Bucket | Scope | Sections |
| :--- | :--- | :--- |
| **Bucket 1: Operational Governance, Rules & Gates** | Work classes, anti-inflation guardrails, verification states, `GLF` severities, Alpha/Beta/GA release gating, requirement tiers, `S-001`–`S-007`, `F-001`–`F-003`, `Rule D-*`, `Gate 1`–`10`, external monorepo provenance | [§1.1](#11-work-classes) – [§1.10](#110-external-monorepo--sibling-product-provenance) |
| **Bucket 2: Overloaded Term Disambiguation** | Scoped definitions separating colliding numbered/lettered taxonomies (`Tier`, `P0`–`P4`/`P-01..P-16`, `S-00x`/`S1`–`S6`/`S_compute`, `Layer`, `Gate`, `Pillar`, `Mode`, `Ring`/`Track`/`Stage`/`Axis`/`Regime`) | [§2](#2-overloaded--interwoven-term-disambiguation) |
| **Bucket 3: Technical Terms & Code Registries** | Architecture/threading, `.lca`/memory residency, plugin compatibility, compute/entities/networking, `LSHD` v1 sharding, and mechanically bound code registries (`GL-PATCH-*`, `INTAKE-*`, `GL_ERR_*`, `DEVIATION_*`, `COMPAT_*`, `SHARD_*`) | [§3.1](#31-architecture--threading) – [§3.6](#36-code-bound-diagnostic--abi-registries) |

---

## 1. Operational Governance, Rules & Gates

### 1.1 Work Classes

Classify every finding, checklist item, and open task into exactly one work class. Never reuse the word "blocker" for routine release chores, unexecuted checks, or deferred Post-GA tracks.

| Work Class | Stops merge or release? | Canonical Anchor |
| :--- | :--- | :--- |
| **PR Blocker** | Stops **PR merge** only | [`#pr-blocker`](#pr-blocker) |
| **Release Blocker** | Stops **cutting the target release** unless waived | [`#release-blocker`](#release-blocker) |
| **Release Task** | Part of release checklist; **never** a blocker | [`#release-task`](#release-task) |
| **Pending Verification** | Must run before tagging; blocks only if it **fails** | [`#pending-verification`](#pending-verification) |
| **Tracked Debt** | **No**; track in Linear (`GLF-<n>`) or caveat | [`#tracked-debt`](#tracked-debt) |
| **Advisory** | **Never** blocks a PR or release | [`#advisory`](#advisory) |

#### PR Blocker

- **Kind:** `work-class` | **Domain:** `governance`
- **Aliases:** `PR-Blocker`
- **Governed by:** `REQ-GL-ARCH-002`, `REQ-GL-ARCH-003`
- **Definition:** A verified defect on *changed lines* violating repository engineering rules ([`S-001`](#s-001)–[`S-007`](#s-007), [`F-001`](#f-001)–[`F-003`](#f-003), [`Layer 1 SPI`](#layer-1-spi)/[`Layer 2 Engine`](#layer-2-engine) boundaries, [`INVARIANT_CONTRACTS.json`](INVARIANT_CONTRACTS.json) locks, Checkstyle, C11 sanitizers, or failing tests), backed by `file:line` evidence and a binary clearing condition. Stops **PR merge** only.

#### Release Blocker

- **Kind:** `work-class` | **Domain:** `governance`
- **Aliases:** `Release-Blocker`
- **Governed by:** `REQ-GL-PARITY-001`, `REQ-GL-PARITY-004`, `REQ-GL-OPS-009`
- **Definition:** A verified defect or failing mandatory gate that violates the target release track's ship criteria ([§1.4](#14-release-track-gating-matrix)) and has no maintainer-approved [`Waiver`](#waiver). Stops **cutting the target release** unless waived by the maintainer. Must satisfy the three-part blocker test in [`Anti-Inflation Guardrails`](#anti-inflation-guardrails).

#### Release Task

- **Kind:** `work-class` | **Domain:** `governance`
- **Aliases:** `Release Task (Chore)`, `Release Chore`
- **Definition:** Predictable, bounded, non-defect work required to build, document, package, attest, or announce a release (for example: version bumps, changelog/runbook polish, bundle packaging, tag/CI release workflow execution, or refreshing scorecard metadata after a verified run). Part of the release checklist; **never** a blocker.

#### Pending Verification

- **Kind:** `work-class` | **Domain:** `governance`
- **Governed by:** `REQ-GL-OPS-009`
- **Definition:** A mandatory check, test suite, C11 sanitizer pass, or benchmark that has **not been executed yet** on the candidate build (distinct from a check that ran and failed). Must be executed before tagging; becomes a [`Release Blocker`](#release-blocker) only if it **fails**.

#### Tracked Debt

- **Kind:** `work-class` | **Domain:** `governance`
- **Aliases:** `Tracked Debt / Deferred`, `Deferred`
- **Definition:** A real bug, documented hardware/stress ceiling, or missing capability whose impact is bounded, documented, or scheduled to a later release track or Post-GA phase (for example: Post-GA tracks `GLF-7`–`GLF-14`, external hardware matrix `GLF-12`, upstream PR stewardship `GLF-6`, or formally bounded single-region ceilings `S3`/`S2c 50k`). Does **not** block the current release; track in Linear (`GLF-<n>`) or document in [`ROADMAP.md`](ROADMAP.md) / [`testing/SCORECARD.md`](testing/SCORECARD.md).

#### Advisory

- **Kind:** `work-class` | **Domain:** `governance`
- **Aliases:** `Advisory / Nit`, `Nit`
- **Definition:** Style, naming, speculative risk without a reproducer, or optional cleanup. **Never** blocks a PR or a release.

#### Anti-Inflation Guardrails

- **Kind:** `policy` | **Domain:** `governance`
- **Definition:** Five mandatory rules preventing blocker inflation:
  1. **No chore inflation:** Version bumps, changelog/runbook edits, packaging, tagging, and scorecard metadata refreshes shall be labeled [`Release Task`](#release-task), never blockers.
  2. **Three-part blocker test:** Before labeling any item a [`Release Blocker`](#release-blocker), state (a) the violated invariant, requirement (`REQ-GL-*`), or verified failure mode (`file:line` or command receipt), (b) the exact release track it gates ([`GoldLeaf Alpha`](#goldleaf-alpha) / [`GoldLeaf Beta`](#goldleaf-beta) / [`GoldLeaf GA`](#goldleaf-ga)), and (c) the binary clearing condition. If any part is missing, downgrade to [`Release Task`](#release-task), [`Pending Verification`](#pending-verification), [`Tracked Debt`](#tracked-debt), or [`Advisory`](#advisory).
  3. **Unrun != Broken:** A mandatory gate, sanitizer run, or benchmark not yet executed on the candidate build shall be reported as [`Pending Verification`](#pending-verification), not as a blocker or failure.
  4. **Track isolation:** Issues assigned to a later Linear project (`Backlog`, Post-GA tracks `GLF-7`–`GLF-14`) shall not be cited as blockers for the current release unless promoted by the maintainer.
  5. **Severity != Blocker:** A [`Medium`](#medium), [`Low`](#low), or [`Cosmetic`](#cosmetic) issue is not a [`Release Blocker`](#release-blocker) unless the target release track's gating definition ([§1.4](#14-release-track-gating-matrix)) includes it.

---

### 1.2 Verification & Defect States

#### Verified

- **Kind:** `state` | **Domain:** `verification`
- **Governed by:** `REQ-GL-OPS-009`
- **Definition:** Confirmed by fresh, reproducible command, test, sanitizer, or benchmark receipts whose artifact timestamps are newer than the compiled `.jar`/`.so` and latest source edits ([`Rule D-005`](#rule-d-005) `.4` & [`Gate 8`](#gate-8)). Any subsequent code edit invalidates prior receipts.

#### Regression

- **Kind:** `state` | **Domain:** `verification`
- **Governed by:** `REQ-GL-OPS-009`, `REQ-GL-PARITY-001`
- **Definition:** A verified loss of previously working correctness, vanilla/farm parity, plugin compatibility, safety invariant, or measured throughput/latency/RAM relative to the prior tag or [`testing/SCORECARD.md`](testing/SCORECARD.md) baseline.

#### Flake

- **Kind:** `state` | **Domain:** `verification`
- **Definition:** A non-deterministic test or benchmark failure that passes and fails on the same commit without code changes. Track as a defect with reproduction logs; never silence with `@Disabled`, weakened assertions, or skip flags ([`Gate 9`](#gate-9)).

#### Waiver

- **Kind:** `state` | **Domain:** `governance`
- **Definition:** An explicit, maintainer-recorded decision to ship a specific release despite an open [`Release Blocker`](#release-blocker), stating the scope, operator caveat/mitigation, and follow-up Linear issue (`GLF-<n>`). Agents shall not self-issue waivers.

#### Unconfirmed Hypothesis

- **Kind:** `state` | **Domain:** `verification`
- **Aliases:** `Hypothesis (Unconfirmed)`
- **Definition:** A candidate explanation for a failure, stall, leak, or bottleneck inferred from static code reading (`file:line`) or unexecuted reasoning without fresh runtime verification ([`Rule D-012`](#rule-d-012)). Label it as an unconfirmed hypothesis; never report it as `"confirmed"` or use it to justify speculative production edits.

#### Confirmed Root Cause

- **Kind:** `state` | **Domain:** `verification`
- **Governed by:** `REQ-GL-OPS-009`
- **Definition:** A defect or bottleneck cause proven by fresh, provenance-verified runtime evidence (a reproducing failing test, benchmark run, JFR/profiler capture, stack trace, heap/NMT/`smaps_rollup` report, sanitizer trace, or timestamp-verified live log) directly linking the observed failure mode to the code path ([`Rule D-005`](#rule-d-005) `.4`, [`Rule D-012`](#rule-d-012) & [`Gate 8`](#gate-8)).

---

### 1.3 Defect Severities (`GLF` Linear Priority Alignment)

Severity measures impact independent of whether an item blocks a specific release track and maps 1:1 to Linear priority in team `GLF`.

#### Critical

- **Kind:** `severity` | **Domain:** `triage`
- **Aliases:** `Urgent (1)`
- **Governed by:** `REQ-GL-STOR-001`, `REQ-GL-OPS-009`
- **Definition:** Linear Priority `Urgent` (`1`). World or chunk `.lca`/`.mca` corruption; crash, JVM segfault, or OOM in default configuration; `ASan`/`UBSan`/off-heap use-after-free or buffer overflow; [`S-002`](#s-002)/[`S-005`](#s-005)/[`F-001`](#f-001) violation on live tick/region paths; boot failure or JAR provenance drift (`REQ-GL-OPS-009`).

#### High

- **Kind:** `severity` | **Domain:** `triage`
- **Aliases:** `High (2)`
- **Governed by:** `REQ-GL-PARITY-001`, `REQ-GL-PARITY-004`, `REQ-GL-ARCH-001`, `REQ-GL-ARCH-002`
- **Definition:** Linear Priority `High` (`2`). Default-on vanilla or 3-dimension technical-farm parity break (`REQ-GL-PARITY-001`/`004`); `GrimAC` false-flag or 8-plugin stack regression; severe TPS/MSPT or RAM regression against [`testing/SCORECARD.md`](testing/SCORECARD.md) baselines; `SIGKILL` recovery failure; broken [`Layer 1 SPI`](#layer-1-spi)/[`Layer 2 Engine`](#layer-2-engine) fork boundary (`REQ-GL-ARCH-001`..`002`).

#### Medium

- **Kind:** `severity` | **Domain:** `triage`
- **Aliases:** `Medium (3)`
- **Definition:** Linear Priority `Medium` (`3`). Edge-case plugin compatibility gap with a clean workaround; opt-in (`goldleaf.yml`) feature bug; bounded stress-ceiling gap already documented (e.g., `S2c 50k`); non-default configuration issue.

#### Low

- **Kind:** `severity` | **Domain:** `triage`
- **Aliases:** `Low (4)`
- **Definition:** Linear Priority `Low` (`4`). Minor diagnostic/log noise, upstream `PaperMC/*` PR stewardship (`GLF-6`, [`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md)), non-gating hardware matrix gap (`GLF-12`), internal patch hygiene (`GLF-10`), or test-harness cleanup.

#### Cosmetic

- **Kind:** `severity` | **Domain:** `triage`
- **Aliases:** `No priority (0)`
- **Definition:** Linear Priority `No priority` (`0`). Typos, formatting, documentation polish, or non-functional log wording.

---

### 1.4 Release-Track Gating Matrix

Only verified defects or failing mandatory checks listed in each track's definition qualify as [`Release Blocker`](#release-blocker) items for that track.

| Release Track | Blocks cutting the release | Explicitly NOT a Release Blocker |
| :--- | :--- | :--- |
| **[`GoldLeaf Alpha`](#goldleaf-alpha)** (`v26.3-alpha.*`) | Open [`Critical`](#critical) bugs; failing [`ACTIVE`](#active) invariant/bytecode self-audit (`REQ-GL-ARCH-003`); JAR provenance drift (`REQ-GL-OPS-009`). | [`High`](#high)/[`Medium`](#medium)/[`Low`](#low) tuning, incomplete [`PARTIAL`](#partial)/[`PLANNED`](#planned) ADRs, external hardware coverage, [`Release Task`](#release-task)s. |
| **[`GoldLeaf Beta`](#goldleaf-beta)** (`v26.3-beta.*`) | Open [`Critical`](#critical) or [`High`](#high) bugs; unjustified default-on vanilla/farm parity deviations (`REQ-GL-PARITY-001`/`004`); C11 sanitizer or leak-oracle failures; failing [`SCORECARD.md`](testing/SCORECARD.md) CI gate. | [`Medium`](#medium)/[`Low`](#low) backlog, Post-GA tracks (`GLF-7`–`GLF-14`), external hardware matrix (`GLF-12`), upstream PRs (`GLF-6`), [`Release Task`](#release-task)s. |
| **[`GoldLeaf GA`](#goldleaf-ga)** (`v26.3.0`) | Open [`Critical`](#critical) or [`High`](#high) bugs; unwaived [`Medium`](#medium) default-config regressions; failed community beta soak; unverified SLSA/SBOM attestations; failing [`SCORECARD.md`](testing/SCORECARD.md) gate. | [`Low`](#low)/[`Cosmetic`](#cosmetic) items, documented single-region ceilings (`S3`/`S2c 50k`), Post-GA tracks A/B/C, [`Release Task`](#release-task)s. |

#### GoldLeaf Alpha

- **Kind:** `release-track` | **Domain:** `release`
- **Aliases:** `v26.3-alpha`
- **Governed by:** `REQ-GL-ARCH-003`, `REQ-GL-OPS-009`
- **Definition:** Early single-host qualification track (`v26.3-alpha.*`). Gated by zero open [`Critical`](#critical) bugs, passing [`ACTIVE`](#active) invariant/bytecode self-audits, and verified JAR provenance (`REQ-GL-OPS-009`).

#### GoldLeaf Beta

- **Kind:** `release-track` | **Domain:** `release`
- **Aliases:** `v26.3-beta`
- **Governed by:** `REQ-GL-PARITY-001`, `REQ-GL-PARITY-004`, `REQ-GL-OPS-009`
- **Definition:** Pre-production public testing track (`v26.3-beta.*`). Gated by zero open [`Critical`](#critical) or [`High`](#high) bugs, zero unjustified default-on vanilla/farm parity deviations, passing C11 `ASan`/`UBSan` and leak-oracle checks, and `PASS` on the [`testing/SCORECARD.md`](testing/SCORECARD.md) CI release gate.

#### GoldLeaf GA

- **Kind:** `release-track` | **Domain:** `release`
- **Aliases:** `v26.3.0`
- **Governed by:** `REQ-GL-PARITY-001`, `REQ-GL-PARITY-004`, `REQ-GL-OPS-009`
- **Definition:** General Availability production track (`v26.3.0`). Requires all [`GoldLeaf Beta`](#goldleaf-beta) criteria plus zero unwaived [`Medium`](#medium) default-config regressions, clean community beta soak, verified live SLSA/SBOM supply-chain attestations, and physical hardware validation (`GLF-12`).

---

### 1.5 Requirement Lifecycle Tiers

#### ACTIVE

- **Kind:** `lifecycle-tier` | **Domain:** `requirements`
- **Governed by:** `REQ-GL-ARCH-003`
- **Definition:** Requirement status in [`REQUIREMENTS.md`](REQUIREMENTS.md) and [`TRACEABILITY.md`](TRACEABILITY.md) indicating the governing ADR is Accepted/Implemented; all implementing files, static predicates in [`INVARIANT_CONTRACTS.json`](INVARIANT_CONTRACTS.json), and automated tests shall exist and pass fresh verification on any diff touching that axis.

#### PARTIAL

- **Kind:** `lifecycle-tier` | **Domain:** `requirements`
- **Definition:** Requirement status indicating the governing ADR is partially implemented or rebase-gated (`goldleaf-ADR-025`, `goldleaf-ADR-032`, `goldleaf-ADR-045`, `goldleaf-ADR-053`); implemented symbols and tests are enforced mechanically while pending sub-targets remain explicitly scoped.

#### PLANNED

- **Kind:** `lifecycle-tier` | **Domain:** `requirements`
- **Definition:** Requirement status indicating the governing ADR is Proposed/Deferred (`goldleaf-ADR-008`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-046`, `goldleaf-ADR-047`, `goldleaf-ADR-048`); locks the target invariant contract before implementation and escalates to [`ACTIVE`](#active) upon ADR acceptance.

---

### 1.6 Safety Prohibitions (`S-001`–`S-007`)

Normative repo-wide safety prohibitions originating in the parent RTP monorepo (`external: docs/dev/RULES.md`) and enforced across GoldLeaf Java, Paperweight patches, C11 natives, and Python tooling.

#### S-001

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-ENT-002`, `REQ-GL-ENT-003`, `REQ-GL-ENT-006`, `REQ-GL-ENT-007`, `REQ-GL-NET-001`
- **Definition:** **No unsafe entity placement or teleport/physics destinations.** Entity movement, teleportation, pathfinding fast paths, and parallel mob physics shall preserve vanilla collision, floor/hazard validation, and safe placement without bypassing vanilla checks.

#### S-002

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-MEM-003`, `REQ-GL-MEM-006`, `REQ-GL-MEM-008`, `REQ-GL-NET-007`, `REQ-GL-NET-008`
- **Definition:** **No leaked chunk tickets, off-heap memory, buffers, GPU handles, or file descriptors.** Every acquired chunk ticket, off-heap `MemorySegment` slab/pin, `QsbrReclaimer` lease, Netty `ByteBuf`, `cl_mem`/`cl_event`, `Arena`, or `FileChannel`/FD shall be released on all normal, cancellation, error, and shutdown paths (with zero double-release).

#### S-003

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-COMPAT-003`
- **Definition:** **No protected-claim, region-guard, or synchronous `Cancellable` event bypass.** Protection hooks and synchronous `Cancellable` Bukkit/Paper events shall execute before mutating world/entity state and shall never be silently deferred or skipped.

#### S-004

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-ARCH-003`, `REQ-GL-COMP-004`, `REQ-GL-STOR-001`, `REQ-GL-OPS-009`
- **Definition:** **Fail closed; never silently swallow exceptions, I/O faults, corrupt data, or negative native error codes.** Empty `catch` blocks, silent `return` on error, swallowed `InterruptedException`, ignored negative `GL_ERR_*` codes, and debug `System.out`/`printStackTrace()` in production patches are prohibited.

#### S-005

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-ARCH-003`, `REQ-GL-SCHED-001`, `REQ-GL-STOR-004`, `REQ-GL-STOR-009`
- **Definition:** **Zero blocking chunk, disk, database, network, or GPU waits on tick/region threads.** Never call synchronous chunk loads, `Files.*` disk I/O, `Thread.sleep()`, `Future#get()`, or blocking `clFinish` on Minecraft/Folia tick threads.

#### S-006

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-ARCH-004`
- **Definition:** **Fail closed on premature startup or post-freeze API calls.** Premature initialization calls or post-freeze registry mutations (such as registering a [`RegionLocal`](#regionlocal) slot after bootstrap freeze) shall throw `IllegalStateException` rather than throwing `NullPointerException` or silently no-oping.

#### S-007

- **Kind:** `prohibition` | **Domain:** `safety`
- **Governed by:** `REQ-GL-MEM-009`
- **Definition:** **Structured operator logging and configurable failure/busy messages.** User-facing operational/command failure states and runtime diagnostics shall use structured logging (`SLF4J` / Paper logger) and configurable/non-hardcoded messaging rather than ad-hoc console prints.

---

### 1.7 Folia Region-Threading Rules (`F-001`–`F-003`)

Normative Folia region-threading rules (`external: docs/dev/RULES.md`) paired with [`REGION_LOGIC.md`](../REGION_LOGIC.md).

#### F-001

- **Kind:** `rule` | **Domain:** `threading`
- **Governed by:** `REQ-GL-SCHED-001`, `REQ-GL-COMPAT-003`, `REQ-GL-OPS-001`
- **Definition:** **Strict region ownership before world/entity mutation.** Any read/write of region-owned world, chunk, block-entity, or entity state shall verify current-thread ownership (`TickThread#ensureTickThread` / `Bukkit#isOwnedByCurrentRegion`) and confine single-producer ring/slab state to its owning region thread.

#### F-002

- **Kind:** `rule` | **Domain:** `threading`
- **Governed by:** `REQ-GL-SCHED-001`, `REQ-GL-SCHED-005`, `REQ-GL-SCHED-006`
- **Definition:** **Bounded regional work and loop budgets.** Regional task drains (`MidTickReadDrain <= 250–500 us`, `runTasks <= 500 us`), eviction slices, and per-tick queues shall be bounded per tick so no single regional queue or burst starves tick pacing or triggers watchdog stalls.

#### F-003

- **Kind:** `rule` | **Domain:** `threading`
- **Governed by:** `REQ-GL-SCHED-006`, `REQ-GL-COMPAT-003`, `REQ-GL-OPS-005`
- **Definition:** **Isolate non-region-safe hooks and cross-region transitions.** Non-region-safe callbacks, plugin hooks, read-only fan-out workers, and cross-region intents shall never mutate remote-region state directly; route mutations through region schedulers, [`Engine-Managed Locality`](#engine-managed-locality) inboxes, or fail-closed isolation.

---

### 1.8 Engineering & Process Rules (`Rule D-*`)

Engineering governance rules shared with the parent RTP monorepo (`external: docs/dev/RULES.md`) and enforced by [`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py) and [`scripts/check_goldleaf_definitions.py`](../scripts/check_goldleaf_definitions.py).

#### Rule D-002

- **Kind:** `rule` | **Domain:** `documentation`
- **Aliases:** `D-002`
- **Definition:** **Normative requirement authoring style.** Requirements in [`REQUIREMENTS.md`](REQUIREMENTS.md) shall use RFC-style `shall` / `shall not` statements describing absolute steady-state invariants with zero temporal framing (`"now"`, `"previously"`, `"recently"`).

#### Rule D-005

- **Kind:** `rule` | **Domain:** `governance`
- **Aliases:** `D-005`, `D-005.1`, `D-005.2`, `D-005.3`, `D-005.4`
- **Definition:** **Hard stop-gates for questions, multi-file architecture proposals, failure discipline, and artifact provenance:**
  - `D-005.1`: Questions and concerns are read-only: verify verbatim source and reply without speculative edits or reverts.
  - `D-005.2`: Before editing `> 1` production class (excluding its paired test), crossing a Layer 1/Layer 2/module/C11-ABI boundary, modifying a `.patch`, or changing any signature, default, or bound, obtain explicit approval on a 4-part proposal (affected files/modules, before/after structure, governing ADR/REQ invariants & evidence of relevancy, risks/trade-offs).
  - `D-005.3`: On test, sanitizer, or benchmark failure, inspect the test fixture and verbatim source first; never speculatively edit unrequested production code or weaken tests.
  - `D-005.4`: Verify every log, profile, or benchmark timestamp is newer than the tested `.jar`/`.so` and latest source edits before diagnosing.

#### Rule D-010

- **Kind:** `rule` | **Domain:** `documentation`
- **Aliases:** `D-010`
- **Governed by:** `external:ADR-115`
- **Definition:** **Governance traceability metadata.** Tier 1/2 classes and normative docs cite governing ADRs and requirements (`@governedBy` / `@trace` in code, exact backticked symbols in [`TRACEABILITY.md`](TRACEABILITY.md) and `DEFINITIONS.md`).

#### Rule D-011

- **Kind:** `rule` | **Domain:** `memory`
- **Aliases:** `D-011`
- **Governed by:** `REQ-GL-MEM-009`
- **Verified symbols:** `scripts/pr_intake_gate.py#_LRU_OVERRIDE_RE`
- **Definition:** **No LRU or fixed-size caches without proven revisitation locality.** Prohibits adding LRU/bounded caches (including `LinkedHashMap#removeEldestEntry`) in front of scattered, random, or high-cardinality lookups (mob/chunk/voxel sweeps). Eliminate the lookup structurally (direct stamps, spatial grids, streaming) or justify working-set cardinality and revisitation probability in a [`Rule D-005`](#rule-d-005) proposal.

#### Rule D-012

- **Kind:** `rule` | **Domain:** `verification`
- **Aliases:** `D-012`
- **Verified symbols:** `scripts/pr_intake_gate.py#_CONFIRMED_ROOT_CAUSE_RE`
- **Definition:** **Empirical root-cause diagnosis.** Static source code reading produces an [`Unconfirmed Hypothesis`](#unconfirmed-hypothesis), never a [`Confirmed Root Cause`](#confirmed-root-cause). Bug-fix and performance root-cause claims require fresh, provenance-verified runtime evidence (reproducing failing test, benchmark, JFR/profiler, stack trace, heap/NMT/`smaps_rollup` report, sanitizer trace, or live log).

---

### 1.9 Global Verification Gates (`Gate 1`–`Gate 10`)

Normative engineering verification gates (`external: docs/dev/VERIFICATION_GATES.md`) enforced across GoldLeaf PRs, Gradle tasks, and release qualification. Distinct from per-ADR milestone gates ([`ADR Milestone Gates`](#adr-milestone-gates)).

#### Gate 1

- **Kind:** `gate` | **Domain:** `verification`
- **Verified symbols:** `scripts/pr_intake_gate.py#INTAKE-002`
- **Definition:** **Reproduce with a failing test first (TDD).** Production code, patch, or native changes require an accompanying unit, canary, sanitizer, or Python test delta proving the defect before the fix and verifying the fix afterward.

#### Gate 2

- **Kind:** `gate` | **Domain:** `verification`
- **Definition:** **Mechanical checks over prose.** Prefer deterministic static audits, invariant locks (`check_goldleaf_invariants.py`, `check_goldleaf_definitions.py`, `patch_static_audit.py`), sanitizers, and assertions over human checklist prose.

#### Gate 3

- **Kind:** `gate` | **Domain:** `verification`
- **Definition:** **Handle all errors and return values (`S-004`).** Every I/O operation, native FFM return status (`GL_ERR_*`), async future, and parse boundary shall handle and surface failure paths.

#### Gate 4

- **Kind:** `gate` | **Domain:** `verification`
- **Definition:** **Independent diff review.** Every non-trivial change undergoes independent review (automated intake/invariant gates plus human/diff audit) verifying scope discipline, safety invariants, and zero unintended side effects.

#### Gate 5

- **Kind:** `gate` | **Domain:** `verification`
- **Definition:** **Resource lifecycle & leak verification (`S-002`).** Verify deterministic cleanup of off-heap arenas, chunk tickets, `ByteBuf`s, GPU buffers, and FDs across normal, error, and shutdown paths.

#### Gate 8

- **Kind:** `gate` | **Domain:** `verification`
- **Governed by:** `REQ-GL-OPS-009`
- **Verified symbols:** `scripts/pr_intake_gate.py#INTAKE-001`
- **Definition:** **Command receipts & provenance freshness.** Never claim `"fixed"`, `"passes"`, `"no regression"`, or `"confirmed root cause"` without exact command receipts executed against the current unmodified tree; any edit invalidates prior receipts.

#### Gate 9

- **Kind:** `gate` | **Domain:** `verification`
- **Verified symbols:** `scripts/check_goldleaf_invariants.py#GL-INV-015`, `scripts/pr_intake_gate.py#INTAKE-003`
- **Definition:** **Anti-test-weakening guard.** Prohibits adding `@Disabled`/`@Ignore`/skip annotations, deleting traced `@Test` methods, weakening assertions, or adding `-x test`/`-DskipTests` to CI without an approved governing ADR update.

#### Gate 10

- **Kind:** `gate` | **Domain:** `verification`
- **Governed by:** `REQ-GL-ARCH-003`, `REQ-GL-COMP-005`
- **Definition:** **Warmed post-C2 speedup & allocation admission gate.** New static C11 micro-kernels require warmed post-C2 proof of `>= 2.0x` speedup or `>= 50%` heap allocation cut (`>= 1.15x` for promoted codec/GPU offloads); sub-bar kernels remain disabled and recorded in [`testing/SCORECARD.md`](testing/SCORECARD.md).

---

### 1.10 External Monorepo & Sibling-Product Provenance

#### External Monorepo Provenance

- **Kind:** `provenance` | **Domain:** `architecture`
- **Aliases:** `Quicksilver`, `LeafFuzz`, `LeafAnvil`, `LeafSleuth`, `LeafRTP`, `api/anvil-api`, `api/bytecode-api`, `api/predict-api`, `:GoldLeaf:storage-daemon`
- **Governed by:** `goldleaf-ADR-001`, `goldleaf-ADR-034`, `goldleaf-ADR-043`, `external:ADR-115`, `external:ADR-131`, `external:quicksilver-ADR-001`, `external:anvil-api-ADR-003`
- **Definition:** `LeafCraftDev/GoldLeaf` is a standalone repository that consumes published SDK artifacts and interoperates with sibling repositories from the parent LeafCraft/RTP workspace. Identifiers prefixed with `external:` live outside `GoldLeaf`:
  - **Consumed standalone SDKs (Java 17+, zero Folia imports):** `api/anvil-api` (`:anvil-api`, MIT `.lca`/`.mca` codec & `anvil-api-ADR-001`..`008`), `api/bytecode-api` (`:bytecode-api`, static plugin compatibility & SSA IR lowering), `api/predict-api` (closed-loop AIMD pacing).
  - **Sibling products & daemons:** `Quicksilver` (low-latency multi-shard Minecraft proxy, `quicksilver-ADR-001`), `:GoldLeaf:storage-daemon` (planned always-on host storage/WAL daemon, `goldleaf-ADR-043`), `LeafFuzz` (differential fuzzing suite, `leaffuzz-ADR-001`), `LeafAnvil` (offline region/storage tooling, `leafanvil-ADR-*`), `LeafSleuth` (server diagnostic/governance consumer, `REQ-SLEUTH-GOV-*`), and `LeafRTP` (random-teleport plugin tested in the 9-plugin Paper compatibility stack).
  - **Parent monorepo governance IDs:** `ADR-115` (package DAG & traceability hypergraph), `ADR-131` & `REQ-MOBAI-001`..`005` (Mob AI proof contract), `docs/dev/RULES.md`, `docs/dev/VERIFICATION_GATES.md`, and `docs/dev/POTENTIAL_BUGS.md` (retired legacy tracker superseded by Linear team `GLF`).

---

## 2. Overloaded & Interwoven Term Disambiguation

Several short numbered or lettered labels are reused across unrelated GoldLeaf subsystems. Always qualify these terms or link directly to the scoped anchor below:

| Bare Term | Disambiguated Meanings & Canonical Anchors |
| :--- | :--- |
| **`Tier 0`–`4`, `Tier S/M/L`** | [`Compute Tier`](#compute-tier) (Java C2 / C11 SIMD / GPU) · [`Read-Latency Tier`](#read-latency-tier) (`Tier 0`–`4` chunk router) · [`Residency Tier`](#residency-tier) (`Tier-2` Ghost View-Ring) · [`Hibernation Wake Tier`](#hibernation-wake-tier) (CRIU / AOT) · [`Benchmark Portability Tier`](#benchmark-portability-tier) (`Tier 0`–`3`) · [`Upstream PR Size Tier`](#upstream-pr-size-tier) (`Tier S/M/L`) |
| **`P0`–`P4`, `P-01..P-16`** | [`GPU Priority Lanes`](#gpu-priority-lanes) (`P0`–`P3`) · [`Mob AI Proof Tiers`](#mob-ai-proof-tiers) (`P1`–`P4`) · [`Upstream PR IDs`](#upstream-pr-ids) (`P-01..P-16` Paper, `F-01..F-17` Folia; distinct from [`F-001`](#f-001)–[`F-003`](#f-003)) |
| **`S-00x` vs `S1`–`S6` vs `S_compute`/`S_storage`** | [`S-001`](#s-001)–[`S-007`](#s-007) (safety prohibitions) · [`Stress Scenarios S1-S6`](#stress-scenarios-s1-s6) (adversarial stress suite) · [`Shard State Planes`](#shard-state-planes) (`S_compute` / `S_storage`) |
| **`Layer 1`/`2` vs `Layers 0`–`6`** | [`Layer 1 SPI`](#layer-1-spi) & [`Layer 2 Engine`](#layer-2-engine) (fork boundary) · [`Verification Pyramid`](#verification-pyramid) (`Layers 0`–`6` in `docs/testing/README.md`) |
| **`Gate N` vs `Gate NA/NB`** | [`Gate 1`](#gate-1)–[`Gate 10`](#gate-10) (global verification gates) · [`ADR Milestone Gates`](#adr-milestone-gates) (`Gate 1A`–`4A`, `Gate 3B`) |
| **`Pillar 1`–`7` vs `Pillar 1`–`4`** | [`Barbell Pillars`](#barbell-pillars) (`1` Floor, `2` Ceiling, `3` Chaos/Fuzz, `4` Parity in `SCORECARD.md`) vs. `OVERVIEW.md` engine subsystems (`5.1`–`5.7`) |
| **`Mode A`/`B` vs `Mode 1`/`2`** | [`LCA Mode A`](#lca-mode-a) (`0-LZ` native disk layout vs. rejected `Mode B`) · [`Anti-Xray Modes`](#anti-xray-modes) (Paper Anti-Xray `Mode 1` / `Mode 2`) |
| **`Ring`, `Track`, `Stage`, `Axis`, `Regime`** | [`Ring Track Stage Axis Regime Scopes`](#ring-track-stage-axis-regime-scopes) |

#### Compute Tier

- **Kind:** `disambiguation` | **Domain:** `compute`
- **Disambiguates:** `Tier 0`, `Tier 1`, `Tier 2`
- **Governed by:** `goldleaf-ADR-027`, `goldleaf-ADR-028`, `REQ-GL-COMP-001`
- **Definition:** Three-level execution fallback hierarchy governed by `GoldLeafWorkloadArbiter`: **Tier 0** = pure Java C2 reference implementation (always bit-exact fallback), **Tier 1** = native C11/SIMD (`AVX2`/`AVX-512`/`NEON`) via JDK 25 FFM, **Tier 2** = OpenCL/Vulkan GPU offload (and experimental INT8 NPU dispatch).

#### Read-Latency Tier

- **Kind:** `disambiguation` | **Domain:** `storage`
- **Disambiguates:** `Tier 0`, `Tier 1`, `Tier 2`, `Tier 3`, `Tier 4`
- **Governed by:** `goldleaf-ADR-002`, `REQ-GL-SCHED-002`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/TieredChunkReadRouter.java#TieredChunkReadRouter`
- **Definition:** Five-tier chunk read routing in `TieredChunkReadRouter`: **Tier 0** clean immutable `baseFrame`, **Tier 1** tick-end frozen `(baseFrame, frozenOverlay)` snapshot, **Tier 2** region interrupt hop, **Tier 3** off-thread cold `.lca` disk view without region activation, **Tier 4** non-blocking remote `LSHD` read.

#### Residency Tier

- **Kind:** `disambiguation` | **Domain:** `memory`
- **Disambiguates:** `Tier-2`
- **Governed by:** `goldleaf-ADR-038`, `goldleaf-ADR-040`, `REQ-GL-MEM-003`, `REQ-GL-MEM-004`
- **Definition:** Chunk memory residency classification separating active hydrated/off-heap simulation chunks from the outer **Tier-2 [`Ghost View-Ring`](#ghost-view-ring)** (digest-only server record while the client still holds the chunk).

#### Hibernation Wake Tier

- **Kind:** `disambiguation` | **Domain:** `sharding`
- **Disambiguates:** `Tier 0`, `Tier 1`
- **Governed by:** `goldleaf-ADR-042`, `REQ-GL-SHARD-007`
- **Definition:** Planned elastic compute-shard wake strategies: **Tier 0** compressed CRIU checkpoint/restore (`~398.6 ms` wake, `0.0 MiB` idle JVM) with automatic fallback to **Tier 1** Leyden `-XX:AOTCache` warm restart after clean `/stop` (`~2.3 s`).

#### Benchmark Portability Tier

- **Kind:** `disambiguation` | **Domain:** `verification`
- **Disambiguates:** `Tier 0`, `Tier 1`, `Tier 2`, `Tier 3`
- **Definition:** Script portability grades (`Tier 0` portable containerized through `Tier 3` dev-host-locked) defined in [`testing/BENCHMARK_PORTABILITY_AUDIT.md`](testing/BENCHMARK_PORTABILITY_AUDIT.md) for tracking `GLF-12` third-party reproducibility.

#### Upstream PR Size Tier

- **Kind:** `disambiguation` | **Domain:** `upstream`
- **Disambiguates:** `Tier S`, `Tier M`, `Tier L`
- **Definition:** Upstream `PaperMC/*` PR scoping sizes (`Tier S` small bugfix, `Tier M` focused module win, `Tier L` architectural SPI seam) tracked in [`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md).

#### GPU Priority Lanes

- **Kind:** `disambiguation` | **Domain:** `compute`
- **Disambiguates:** `P0`, `P1`, `P2`, `P3`
- **Governed by:** `goldleaf-ADR-027`, `REQ-GL-COMP-001`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java#P0_CRITICAL_BURST`, `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java#P1_WORLDGEN`, `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java#P2_STEADY_STATE_IO_NET`, `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java#P3_PACED_ECOSYSTEM`
- **Definition:** Strict admission-preemption priority ordering in `GoldLeafWorkloadArbiter`: `P0_CRITICAL_BURST > P1_WORLDGEN > P2_STEADY_STATE_IO_NET > P3_PACED_ECOSYSTEM`.

#### Mob AI Proof Tiers

- **Kind:** `disambiguation` | **Domain:** `parity`
- **Disambiguates:** `P1`, `P2`, `P3`, `P4`
- **Governed by:** `goldleaf-ADR-008`, `REQ-GL-PARITY-005`, `external:ADR-131`, `external:REQ-MOBAI-001`
- **Definition:** Four-stage proof contract required before any deferred Mob AI optimization may leave opt-in status: **P1** lockstep shadow-tick (`>= 10,000` ticks, `>= 3` seeds, bit-exact), **P2** `>= 24,000`-tick technical-farm suite, **P3** purity + 1-bit fault-injection kill, **P4** post-warmup differential MSPT/allocation telemetry.

#### Upstream PR IDs

- **Kind:** `disambiguation` | **Domain:** `upstream`
- **Disambiguates:** `P-01..P-16`, `F-01..F-17`
- **Definition:** Candidate upstream pull-request tracking numbers in [`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md): `P-01`–`P-16` target `PaperMC/Paper` or `Moonrise`, and `F-01`–`F-17` target `PaperMC/Folia` (two-digit `F-01` PR IDs are distinct from three-digit [`F-001`](#f-001)–[`F-003`](#f-003) Folia threading rules).

#### Stress Scenarios S1-S6

- **Kind:** `disambiguation` | **Domain:** `verification`
- **Disambiguates:** `S1`, `S2a`, `S2b`, `S2c`, `S2d`, `S3`, `S4`, `S5a`, `S5b`, `S6`
- **Definition:** Adversarial hotspot and anarchy stress benchmarks in `scripts/bench_goldleaf_6b6t_stress.py` and [`testing/SCORECARD.md`](testing/SCORECARD.md): `S1` moving/churning spawn (`200p`/`400p`), `S2a`–`S2d` entity/dupe storms (`10k`–`225k` shulkers/items/vehicles/mobs), `S3` peak composite (`400p + 50k` mixed entities), `S4` spawn + elytra worldgen flyers (`600p`), `S5a`/`S5b` single-hotspot multi-shard split (`Quicksilver`), `S6` live PvP + TNT + redstone + hoppers (`250p`). Distinct from [`S-001`](#s-001)–[`S-007`](#s-007) safety prohibitions.

#### Shard State Planes

- **Kind:** `disambiguation` | **Domain:** `sharding`
- **Disambiguates:** `S_compute`, `S_storage`
- **Governed by:** `goldleaf-ADR-042`, `goldleaf-ADR-043`, `REQ-GL-SHARD-007`, `REQ-GL-SHARD-008`
- **Definition:** Decoupled elastic cluster planes separating compute-JVM lifecycle (`S_compute`: `ACTIVE | DRAINING | HIBERNATED | SUSPECT`) from always-on host storage/replication ownership (`S_storage` via `:GoldLeaf:storage-daemon`) so sleeping compute nodes trigger `0 B` of RAID/EC remapping.

#### Layer 1 SPI

- **Kind:** `disambiguation` | **Domain:** `architecture`
- **Aliases:** `Layer 1`, `Layer-1`
- **Disambiguates:** `Layer 1`
- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-002`
- **Definition:** Minimal, upstream-mergeable hook and SPI seam layer inside `folia-api`, `io.papermc.paper.*`, `ca.spottedleaf.moonrise.*`, and `Paper-Layer-1-*` patches. Must remain free of `dev.leafcraft.goldleaf.*` imports, GoldLeaf branding, and `goldleaf.yml` coupling (`GL-PATCH-001`).

#### Layer 2 Engine

- **Kind:** `disambiguation` | **Domain:** `architecture`
- **Aliases:** `Layer 2`, `Layer-2`
- **Disambiguates:** `Layer 2`
- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-002`
- **Definition:** GoldLeaf-owned implementation engines under `dev.leafcraft.goldleaf.*`, `config/goldleaf.yml`, and `folia-server/native/*` C11/SIMD/OpenCL/Vulkan kernels that plug exclusively into [`Layer 1 SPI`](#layer-1-spi) seams.

#### Verification Pyramid

- **Kind:** `disambiguation` | **Domain:** `verification`
- **Disambiguates:** `Layers 0-6`, `Layer 0`, `Layer 1`, `Layer 2`, `Layer 3`, `Layer 4`, `Layer 5`, `Layer 6`
- **Definition:** Seven-layer defense-in-depth verification model documented in [`testing/README.md`](testing/README.md): Layer `0` Supply-Chain/Provenance, Layer `1` Static Hygiene & Invariant Locks, Layer `2` JVM Unit/Parity/Canary Suites, Layer `3` Native C11 Sanitizers/Fuzzing, Layer `4` Bytecode & Differential Fuzzing, Layer `5` Live Soak/Crash Recovery, Layer `6` Provenance-Locked Multi-Fork Benchmarks. Distinct from [`Layer 1 SPI`](#layer-1-spi)/[`Layer 2 Engine`](#layer-2-engine) fork boundaries.

#### ADR Milestone Gates

- **Kind:** `disambiguation` | **Domain:** `verification`
- **Disambiguates:** `Gate 1A`, `Gate 2A`, `Gate 3A`, `Gate 4A`, `Gate 3B`
- **Governed by:** `goldleaf-ADR-044`, `goldleaf-ADR-045`, `goldleaf-ADR-046`
- **Definition:** Per-ADR qualification checkpoints defined inside individual design specs (e.g., `goldleaf-ADR-044` `Gate 1A`–`4A`, `goldleaf-ADR-045` `Gate 4A`, `goldleaf-ADR-046` `Gate 3B`). Distinct from global engineering [`Gate 1`](#gate-1)–[`Gate 10`](#gate-10).

#### Barbell Pillars

- **Kind:** `disambiguation` | **Domain:** `verification`
- **Disambiguates:** `Pillar 1`, `Pillar 2`, `Pillar 3`, `Pillar 4`
- **Definition:** Four verification pillars of [`testing/SCORECARD.md`](testing/SCORECARD.md) (**Pillar 1** Floor / tight-heap efficiency, **Pillar 2** Ceiling / horizontal scale, **Pillar 3** Chaos / Fuzz / SIGKILL durability, **Pillar 4** Vanilla & Plugin Parity). Distinct from the 7 engine subsystems in [`OVERVIEW.md`](OVERVIEW.md).

#### LCA Mode A

- **Kind:** `disambiguation` | **Domain:** `storage`
- **Disambiguates:** `Mode A`, `Mode B`
- **Governed by:** `goldleaf-ADR-005`, `goldleaf-ADR-030`, `REQ-GL-STOR-001`, `REQ-GL-WG-006`
- **Definition:** Native `0-LZ` `.lca` v3 section layout (**Mode A**: direct [`DELTA_ROARING`](#delta_roaring) / [`FLAT_BITPACK`](#flat_bitpack) without outer compression) used across live disk writes, off-heap active memory, and GPU Stage 8 DMA. **Mode B** refers to legacy/outer-compressed archival layouts rejected on live writes (`reserved bit 28 == 0`, `superblock flag bit 3 == 0`).

#### Anti-Xray Modes

- **Kind:** `disambiguation` | **Domain:** `networking`
- **Disambiguates:** `Mode 1`, `Mode 2`
- **Governed by:** `REQ-GL-NET-002`, `REQ-GL-NET-007`
- **Verified symbols:** `folia-server/native/goldleaf_native.h#GL_WIRE_AX_MODE1`, `folia-server/native/goldleaf_native.h#GL_WIRE_AX_MODE2`
- **Definition:** Paper Anti-Xray obfuscation engines preserved byte-for-byte in GoldLeaf's C11/Java direct chunk wire encoder: **Mode 1** replaces hidden ore blocks with a single replacement block; **Mode 2** replaces opaque blocks with rotating replacement block IDs.

#### Ring Track Stage Axis Regime Scopes

- **Kind:** `disambiguation` | **Domain:** `architecture`
- **Disambiguates:** `Ring`, `Track`, `Stage`, `Axis`, `Regime`
- **Definition:** Quick scope map for five overloaded structural nouns:
  - **Ring:** [`Ghost View-Ring`](#ghost-view-ring) (outer visual residency), [`NativeComputeRing`](#nativecomputering) (off-heap C11 SQ/CQ), [`ConnectionPacketRing`](#connectionpacketring) (per-connection packet ring), and `Ring 1`/`Ring 2` (`0x1C` crowd kinematics priority rings in `goldleaf-ADR-036`).
  - **Track:** Post-GA [`ROADMAP.md`](ROADMAP.md) Tracks `A`/`B`/`C` (Sharding, MC `26.4`, Commands/Datapacks), `goldleaf-ADR-041` Tracks `1`/`2`/`3` (parallel mob engine tracks), and `goldleaf-ADR-053` Tracks `A`–`F` (static-memory envelope tracks).
  - **Stage:** PR CI Funnel Stages `0`–`2` ([`BUILDING.md`](BUILDING.md) §6) vs. VRAM worldgen pipeline `Stages 1–8` (`TERRAIN_FILL` through `PACK_SECTIONS_U8`, `REQ-GL-WG-006`).
  - **Axis:** Alpha/Pre-Beta 4-Axis qualification sweeps (`Axis A` bytecode/static, `Axis B` differential fuzz, `Axis C` soak/SIGKILL, `Axis D` single-JAR provenance).
  - **Regime:** Mob AI complexity classes `Regime 1`–`3` in `goldleaf-ADR-008` (Regime 3 `Int8` policies are prohibited for natural survival/farm species).

---

## 3. GoldLeaf Technical Terms & Code-Bound Registries

### 3.1 Architecture & Threading

#### Barbell Performance Model

- **Kind:** `concept` | **Domain:** `architecture`
- **Governed by:** `goldleaf-ADR-003`, `goldleaf-ADR-037`, `goldleaf-ADR-038`
- **Definition:** GoldLeaf's dual-end optimization target: maximize both the **Floor** (small `4–8` core workstations, tight `-Xmx1G`–`4G` heaps, low idle RAM, spinning/NVMe SSD longevity) and the **Ceiling** (high-core single-node saturation and multi-node horizontal sharding) without sacrificing vanilla parity.

#### Paperweight

- **Kind:** `concept` | **Domain:** `architecture`
- **Aliases:** `Paperclip`
- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-001`
- **Definition:** PaperMC's Gradle binary-diff patching toolchain used by GoldLeaf to maintain `.patch` sets directly over upstream `PaperMC/Paper` (`paperRef`, including GoldLeaf's directly-maintained Folia region-threading base) without redistributing Mojang server JARs (`./patch.sh` applies patches into gitignored trees; `./rb.sh` rebuilds patches). **Paperclip** is the runnable self-patching server bundler JAR (`createPaperclipJar`).

#### RegionLocal

- **Kind:** `concept` | **Domain:** `threading`
- **Aliases:** `RegionLocal<T>`, `RegionTickPhaseSpi`
- **Governed by:** `goldleaf-ADR-046`, `REQ-GL-ARCH-004`
- **Verified symbols:** `folia-server/src/main/java/io/papermc/paper/threadedregions/spi/RegionLocal.java#RegionLocal`, `folia-server/src/main/java/io/papermc/paper/threadedregions/spi/RegionTickPhaseSpi.java#RegionTickPhaseSpi`
- **Definition:** Bootstrap-frozen dense `percpu`-style array slot registry (`Object[] paper$extensions`) storing region-owned subsystem state with `< 1 ns` JIT lookup and explicit merge/split/reset/destroy lifecycle hooks (paired with priority-ordered `RegionTickPhaseSpi`). Throws `IllegalStateException` on post-freeze registration ([`S-006`](#s-006)).

#### Simulation-Only Regionizer

- **Kind:** `concept` | **Domain:** `threading`
- **Governed by:** `goldleaf-ADR-039`, `goldleaf-ADR-046`, `REQ-GL-SCHED-006`, `REQ-GL-SCHED-007`
- **Definition:** Folia `ThreadedRegionizer` admission policy that registers only simulation chunks (ticket level `<= 32`), their 1-chunk neighbor halo, and non-visual Level `33` tickets, deferring unloaded Level `34–44` stubs and excluding pure visual view-ring chunks so wide view distances (`vd=16/24/32`) do not falsely merge disjoint simulation regions.

#### Empty-Halo Splitting

- **Kind:** `concept` | **Domain:** `threading`
- **Aliases:** `GoldLeafContextualRegionSplitPolicy`
- **Governed by:** `goldleaf-ADR-039`, `REQ-GL-SCHED-006`
- **Definition:** Overload-triggered regional split heuristic (`threading.contextual-region-splitting-enabled = true`, enter `35.0 ms`, cooldown `20 s`) that splits independent simulation islands across empty sections beyond `emptySectionCreateRadius` when an idle worker exists, preserving full Folia halo safety.

#### Phase-Split Read-Only Fan-Out

- **Kind:** `concept` | **Domain:** `threading`
- **Aliases:** `RegionReadOnlyFanOut`
- **Governed by:** `goldleaf-ADR-039`, `goldleaf-ADR-041`, `REQ-GL-SCHED-006`
- **Definition:** Overload-gated intra-region worker parallelism (`enter 35.0 ms / exit 25.0 ms`) that computes read-only queries (spawner candidate checks, parallel mob pre-passes) across worker threads and commits all mutations serially on the owning region thread ([`F-001`](#f-001), [`F-003`](#f-003)).

#### AIMD

- **Kind:** `concept` | **Domain:** `threading`
- **Aliases:** `RegionChunkPacer`
- **Governed by:** `goldleaf-ADR-033`, `REQ-GL-SCHED-005`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/RegionChunkPacer.java#RegionChunkPacer`
- **Definition:** Additive-Increase / Multiplicative-Decrease closed-loop congestion controller (`RegionChunkPacer`, powered by `api/predict-api`) that paces per-region chunk promotions against an MSPT target (`38.0 ms` default, `0.75` decrease factor) with no throttle or allocation below target.

#### bamboo

- **Kind:** `concept` | **Domain:** `verification`
- **Definition:** GoldLeaf's reference high-core benchmark host (`AMD Ryzen Threadripper 7970X`, 64 threads, `125 GiB` RAM, `RTX 3090`), paired with the local workstation dev host (`AMD Ryzen 9 3900X`, 24 threads, `62.7 GiB` RAM, `RTX 3090`) in [`ROADMAP.md`](ROADMAP.md) and [`testing/SCORECARD.md`](testing/SCORECARD.md).

#### Protocol 777 and 778

- **Kind:** `concept` | **Domain:** `networking`
- **Aliases:** `Protocol 777`, `Protocol 778`
- **Governed by:** `goldleaf-ADR-001`, `goldleaf-ADR-025`, `REQ-GL-ARCH-001`
- **Definition:** Minecraft network protocol versions targeted by GoldLeaf: **Protocol `777`** = Minecraft `26.3` active baseline; **Protocol `778`** = Minecraft `26.4` forward-port target (`goldleaf-ADR-025`).

---

### 3.2 Storage & Memory Residency

#### LCA-ICD-3.0

- **Kind:** `concept` | **Domain:** `storage`
- **Aliases:** `.lca`, `LCA`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-STOR-001`, `REQ-GL-STOR-002`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaRegionStorageProvider.java#LcaRegionStorageProvider`, `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaMigrationCli.java#LcaMigrationCli`
- **Definition:** Leaf Chunk Archive v3 (`formatVersion = 0x0003`), GoldLeaf's MIT-licensed, zero-copy mmap-friendly region storage format (`api/anvil-api`) unifying disk, off-heap active memory, GPU DMA, and wire streaming with inline [`Hamming SEC-DED`](#hamming-sec-ded) bit-rot ECC and lossless `.mca <-> .lca` conversion (`--goldleaf-migrate`).

#### 0-LZ

- **Kind:** `concept` | **Domain:** `storage`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-STOR-001`
- **Definition:** Uncompressed outer profile enforced on authoritative `.lca` v3 disk writes (`reserved bit 28 == 0`, `superblock flag bit 3 == 0`) for direct zero-copy mmap activation and random section reads without decompression staging buffers.

#### LCD2

- **Kind:** `concept` | **Domain:** `networking`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-STOR-001`
- **Definition:** Wire-only delta-compressed chunk transport encoding permitted solely on network streams and prohibited as a persistent `.lca` v3 on-disk format.

#### LCA_NET_V1

- **Kind:** `concept` | **Domain:** `networking`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-NET-003`
- **Definition:** Opt-in negotiated zero-copy `.lca` chunk streaming wire protocol (`network.lca-net-v1-enabled = true`, `network.require-lca-client = false`) allowing compatible clients/proxies to receive native v3 sections while unmodified vanilla clients coexist and Paper Anti-Xray remains enforced.

#### DELTA_ROARING

- **Kind:** `concept` | **Domain:** `storage`
- **Governed by:** `goldleaf-ADR-005`, `goldleaf-ADR-030`, `goldleaf-ADR-045`, `REQ-GL-STOR-003`
- **Verified symbols:** `folia-server/native/goldleaf_native.h#GL_TILE_MODE_LIVE_DELTA_ROARING`, `folia-server/native/goldleaf_native.h#GL_WIRE_SEC_DELTA_ROARING`
- **Definition:** Sparse majority-palette + minority roaring-container section encoding used in `.lca` v3 (`0-LZ` [`LCA Mode A`](#lca-mode-a)) and readable directly off-heap in C11/Java without expanding a 4,096-voxel dense array.

#### FLAT_BITPACK

- **Kind:** `concept` | **Domain:** `storage`
- **Governed by:** `goldleaf-ADR-005`, `goldleaf-ADR-045`, `REQ-GL-STOR-003`
- **Verified symbols:** `folia-server/native/goldleaf_native.h#GL_TILE_MODE_LIVE_FLAT_BITPACK`, `folia-server/native/goldleaf_native.h#GL_WIRE_SEC_FLAT_BITPACK`
- **Definition:** Fixed-width (`1`, `2`, `4`, or `8` bits-per-entry) dense off-heap section encoding inside [`ActiveSlab`](#activeslab) slices, supporting direct SIMD lookup and single-pass C11 MC `26.3` wire encoding (`gl_lca_encode_chunk_sections_direct`).

#### Hamming SEC-DED

- **Kind:** `concept` | **Domain:** `storage`
- **Aliases:** `SEC-DED`, `Hamming (72,64)`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-STOR-001`
- **Definition:** Single-Error-Correcting, Double-Error-Detecting `(72,64)` error-correcting code embedded inline in `.lca` v3 pointer directory entries to correct 1-bit disk or memory flips and fail closed on 2-bit corruption ([`S-004`](#s-004)).

#### CBIT T1-T8

- **Kind:** `concept` | **Domain:** `storage`
- **Aliases:** `CBIT`
- **Governed by:** `goldleaf-ADR-005`, `goldleaf-ADR-025`, `REQ-GL-STOR-001`
- **Definition:** Eight fail-closed `.lca` v3 format/codec integrity trap tests (`T1`–`T8`) verifying rejection of malformed headers, out-of-range markers, invalid flags, corrupt pointers, and truncated payloads.

#### L_inf Zero Parity

- **Kind:** `concept` | **Domain:** `storage`
- **Aliases:** `L_inf = 0`
- **Governed by:** `goldleaf-ADR-005`, `REQ-GL-STOR-001`
- **Definition:** Zero maximum-error (`L_infinity = 0`) bit-exact lossless fidelity requirement across `.mca <-> .lca` storage and tick semantics for blocks, biomes, light, `redstoneGameTime`, block entities, entities, structures, and PDC.

#### ActiveSlab

- **Kind:** `concept` | **Domain:** `memory`
- **Aliases:** `GoldLeafActivePinnedArena`
- **Governed by:** `goldleaf-ADR-031`, `goldleaf-ADR-045`, `REQ-GL-STOR-006`, `REQ-GL-MEM-006`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java#ActiveSlab`, `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java#DEFAULT_MAX_PINNED_BYTES`
- **Definition:** Unified off-heap pinned slab arena (`DEFAULT_MAX_PINNED_BYTES = 512 MiB`) backing live non-uniform, non-[`HOT_MUTABLE`](#hot_mutable) chunk sections for zero-copy reads, ordered `writev` disk saves, and single-pass C11 wire encoding, reclaimed lock-free via [`QSBR`](#qsbr).

#### HOT_MUTABLE

- **Kind:** `concept` | **Domain:** `memory`
- **Governed by:** `goldleaf-ADR-045`, `REQ-GL-MEM-006`, `REQ-GL-NET-007`
- **Definition:** Section residency state for heavily mutated chunks promoted to standard Java heap `SimpleBitStorage` arrays; wire encoding stages off-heap copies (`GL_WIRE_SEC_HOT_LONGS`) and never passes raw Java heap pointers into C11.

#### OffHeapDirtyOverlay

- **Kind:** `concept` | **Domain:** `memory`
- **Governed by:** `goldleaf-ADR-045`, `REQ-GL-MEM-006`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapBlockSectionBacking.java#OffHeapDirtyOverlay`, `folia-server/native/goldleaf_native.h#GL_DIRTY64_POS_SHIFT`
- **Definition:** Unified pooled 8-byte-per-entry (`uint64_t`, `GL_DIRTY64_*`) off-heap delta overlay capturing sparse block/light edits on top of an immutable [`ActiveSlab`](#activeslab) slice (linear scan `1..8` entries, Fibonacci power-of-two hash `>= 9` entries, full 32-bit runtime state ID).

#### QSBR

- **Kind:** `concept` | **Domain:** `memory`
- **Aliases:** `QsbrReclaimer`, `EpochPinCounter`
- **Governed by:** `goldleaf-ADR-045`, `REQ-GL-MEM-006`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/QsbrReclaimer.java#QsbrReclaimer`, `folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/QsbrReclaimer.java#EpochPinCounter`
- **Definition:** Quiescent-State-Based Reclamation (`QsbrReclaimer`) freeing retired off-heap [`ActiveSlab`](#activeslab) and [`OffHeapDirtyOverlay`](#offheapdirtyoverlay) memory lock-free once all active reader epochs pass `cachedSafeEpoch`, enforced by a fail-closed `5,000 ms` stalled-lease watchdog (`firstPinNanos`/`sealedNanos`) with zero UAF/ABA ([`S-002`](#s-002)).

#### Ghost View-Ring

- **Kind:** `concept` | **Domain:** `memory`
- **Aliases:** `GhostViewRingTracker`, `R_evict`
- **Governed by:** `goldleaf-ADR-038`, `goldleaf-ADR-047`, `REQ-GL-MEM-004`, `REQ-GL-MEM-007`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GhostViewRingTracker.java#GhostViewRingTracker`, `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/PlayerWorkingSetStateMachine.java#PlayerWorkingSetStateMachine`
- **Definition:** Outer visual-ring memory residency optimization (`storage.ghost-view-ring-enabled = true`) that evicts clean, already-sent server chunks beyond eviction radius `R_evict` while retaining a compact digest so the client keeps rendering them without chunk-forget packets or redundant resends on re-entry (adaptive refault-distance margin in `goldleaf-ADR-047`).

#### SectionFolio

- **Kind:** `concept` | **Domain:** `memory`
- **Governed by:** `goldleaf-ADR-048`, `REQ-GL-ARCH-005`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SectionFolio.java#SectionFolio`
- **Definition:** Canonical per-section metadata record owned by `ChunkAccess` unifying slab/overlay bindings, uniform state, [`sectionEpoch`](#sectionepoch), and block/fluid counts with zero duplicate shadow counters.

#### sectionEpoch

- **Kind:** `concept` | **Domain:** `parity`
- **Governed by:** `goldleaf-ADR-013`, `REQ-GL-PARITY-003`
- **Definition:** Single shared monotonic primitive `int` counter on `LevelChunkSection` incremented on every `setBlockState`, used to invalidate hopper caches, villager POI reachability caches, off-tick chunk wire encodes, VRAM section caches, and entity sleep waitqueues with exact lossless consistency.

#### Stillness SLO

- **Kind:** `concept` | **Domain:** `memory`
- **Governed by:** `goldleaf-ADR-053`, `REQ-GL-MEM-009`
- **Definition:** Zero-Full-GC static-memory operational service-level objective (`fullGcCount == 0`, `toSpaceExhausted == 0`, `zgcAllocationStalls == 0`, max GC STW pause `<= 2 ms` ZGC or `<= 25 ms` tight-heap G1 Tuned) paired with proactive containment and dual-axis scale-out before OOM.

#### pureTickMspt and gcIncludedMspt

- **Kind:** `concept` | **Domain:** `verification`
- **Aliases:** `pureTickMspt`, `gcIncludedMspt`
- **Governed by:** `goldleaf-ADR-053`, `REQ-GL-MEM-009`
- **Definition:** Separated tick-duration telemetry metrics: `pureTickMspt` isolates engine tick execution time excluding JVM GC pauses, while `gcIncludedMspt` includes GC pause time so heap/GC pressure cannot be misattributed to algorithmic tick regression.

#### PSS RSS NMT VmHWM

- **Kind:** `concept` | **Domain:** `verification`
- **Aliases:** `PSS`, `RSS`, `NMT`, `VmHWM`
- **Governed by:** `goldleaf-ADR-019`, `goldleaf-ADR-037`, `REQ-GL-OPS-009`
- **Definition:** Process memory measurement hierarchy used in GoldLeaf scorecards: **PSS** (Proportional Set Size from `/proc/<pid>/smaps_rollup`, canonical whole-process-tree metric including off-heap/native/proxy), **RSS** (Resident Set Size), **NMT** (JVM Native Memory Tracking for off-heap leak diagnosis), and **VmHWM** (Linux peak resident high-water mark).

#### WAF

- **Kind:** `concept` | **Domain:** `storage`
- **Aliases:** `Write Amplification Factor`
- **Governed by:** `goldleaf-ADR-005`, `goldleaf-ADR-043`
- **Definition:** Write Amplification Factor: ratio of actual physical bytes written to NVMe/SSD media (measured via Linux block/NVMe telemetry) to logical chunk-payload bytes updated by the server (`0.734x`–`0.801x` measured on `.lca` 10-min NVMe runs; target `<= 1.2x` on `GWAL`).

---

### 3.3 Plugin Compatibility (`goldleaf-ADR-044`)

#### Engine-Managed Locality

- **Kind:** `concept` | **Domain:** `compat`
- **Aliases:** `EngineManagedLocalityRouter`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-003`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/EngineManagedLocalityRouter.java#EngineManagedLocalityRouter`
- **Definition:** Lock-free Paper-on-Folia compatibility router (active by default with no `goldleaf.yml` keys) dispatching plugin calls across four classes: (1) snapshot-safe reads lock-free via [`GlobalStatusPlane`](#globalstatusplane), (2) same-region calls inline, (3) cross-region fire-and-forget mutations via immediate region inbox with causal ordering, and (4) transactional/returning/cancellable calls on the owner thread, async API, or [`CompatEscrowSpi`](#compatescrowspi).

#### GlobalStatusPlane

- **Kind:** `concept` | **Domain:** `compat`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-002`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/GlobalStatusPlane.java#GlobalStatusPlane`
- **Definition:** Lock-free single-writer RCU snapshot plane publishing per-UUID `EntityStatusView`, immutable player roster, and `ServerMetricsSnapshot` via `VarHandle#setRelease`/`getAcquire` (`<= 1`-tick staleness, zero locks, zero cold-miss nulls) to satisfy Class-1 cross-region plugin reads without blocking ([`S-005`](#s-005)).

#### Configuration-Then-Completion

- **Kind:** `concept` | **Domain:** `compat`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-005`
- **Definition:** Non-blocking cross-region plugin workflow pattern capturing immutable `CompatOperationConfig` intent on the calling thread and completing the mutation asynchronously on the owning region inter-tick (never inside `MidTickReadDrain`).

#### CompatEscrowSpi

- **Kind:** `concept` | **Domain:** `compat`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-005`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/CompatEscrowSpi.java#CompatEscrowSpi`
- **Definition:** Crash-safe in-place reservation SPI for multi-region transactional plugin workflows (such as cross-region inventory/economy transfers) that aborts before NBT save on crash or cancellation without holding cross-region locks.

#### Wound-Wait

- **Kind:** `concept` | **Domain:** `compat`
- **Aliases:** `CompatWaitForGraph`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-006`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/CompatWaitForGraph.java#CompatWaitForGraph`
- **Definition:** Lock-free single-writer off-tick deadlock breaker (`CompatWaitForGraph`, `O(V+E)`, hard cap `MAX_WFG_NODES = 64`) that resolves cross-region escrow wait cycles in older-first total order `(lamportTs, originNodeId, chainId)`, wounding younger transactions (`COMPAT_DEADLOCK_WOUND`, up to `MAX_WOUND_RETRIES = 2`).

---

### 3.4 Compute, Entities & Networking

#### EntityComputeSlab K1-K4

- **Kind:** `concept` | **Domain:** `compute`
- **Aliases:** `EntityComputeSlab`, `K1`, `K2`, `K3a`, `K3b`, `K4`, `Model S`, `Model D`
- **Governed by:** `goldleaf-ADR-035`, `REQ-GL-ENT-002`, `REQ-GL-ENT-003`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntityComputeSlab.java#EntityComputeSlab`
- **Definition:** Opt-in per-region double-buffered page-aligned off-heap entity DMA slab (`entities.gpu-acceleration = false` default) offloading stateless exact kernels **K1** (spatial neighbor/push), **K2** (cramming/collision checks), and **K3a** (tracker distance/delta pre-evaluation; **K3b** `ChunkMap.newTrackerTick` stays on CPU), plus opt-in **K4** quantized INT8 MLP pathfinding (`Model S` `4.6 KB` / `Model D` `28.7 KB`) with automatic exact vanilla `A*` fallback.

#### NO_HZ

- **Kind:** `concept` | **Domain:** `compute`
- **Aliases:** `TicklessEntityScheduler`, `HashedEntityTimerWheel`
- **Governed by:** `goldleaf-ADR-049`, `REQ-GL-ENT-007`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/TicklessEntityScheduler.java#TicklessEntityScheduler`
- **Definition:** Tickless `O(active)` entity dormancy scheduling (`TicklessEntityScheduler` + `HashedEntityTimerWheel` + `SectionEpochWaitQueue`) removing quiescent entities from `entityTickList` while preserving exact vanilla wakeup deadlines, daylight/despawn hazards, and 0-tick wake on block/player/damage/plugin events.

#### TTSP

- **Kind:** `concept` | **Domain:** `compute`
- **Aliases:** `Time-To-Safepoint`
- **Governed by:** `goldleaf-ADR-028`, `goldleaf-ADR-029`, `REQ-GL-COMP-003`, `REQ-GL-WG-005`
- **Definition:** Time-To-Safepoint: latency for JVM threads to reach a GC/diagnostic safepoint. GoldLeaf restricts `Linker.Option.critical(true)` FFM calls to stateless leaf kernels `<= 50 us` so native C11/SIMD/GPU work executes in `_thread_in_native` with zero TTSP stall.

#### NativeComputeRing

- **Kind:** `concept` | **Domain:** `compute`
- **Aliases:** `GlComputeSqe`, `GlComputeCqe`, `SQE`, `CQE`
- **Governed by:** `goldleaf-ADR-049`, `REQ-GL-COMP-007`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/compute/NativeComputeRing.java#NativeComputeRing`, `folia-server/native/goldleaf_native.h#GlComputeSqe`, `folia-server/native/goldleaf_native.h#GlComputeCqe`, `folia-server/native/goldleaf_native.h#gl_compute_ring_submit`
- **Definition:** Unified `io_uring`-style off-heap Submission/Completion Queue ring (`sizeof(GlComputeSqe) == 64`, `sizeof(GlComputeCqe) == 16`, opcodes `0x01`–`0x05`, ABI `3u`) consolidating region/worker native compute behind one non-critical `gl_compute_ring_submit` FFM doorbell per phase with [`QSBR`](#qsbr) pinning and per-CQE Java fallback.

#### ConnectionPacketRing

- **Kind:** `concept` | **Domain:** `networking`
- **Governed by:** `goldleaf-ADR-050`, `REQ-GL-NET-008`
- **Verified symbols:** `folia-server/src/main/java/io/papermc/paper/network/ConnectionPacketRing.java#ConnectionPacketRing`
- **Definition:** Bounded power-of-two per-connection packet ring buffer (`network.connection-packet-ring-size = 256`) eliminating steady-state `PacketSendAction` allocations while preserving strict FIFO, task barriers (`MC-308621`), atomic `extraPackets` batches, and deterministic [`S-002`](#s-002) `ByteBuf` cleanup on disconnect.

---

### 3.5 Multi-Node Sharding (`LSHD` v1 & `Quicksilver`)

#### LSHD v1

- **Kind:** `concept` | **Domain:** `sharding`
- **Aliases:** `LSHD`, `0x4C534844`
- **Governed by:** `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `REQ-GL-SHARD-004`
- **Definition:** Leaf Sharding Daemon binary wire protocol v1 (magic `0x4C534844`, version `1`, `CRC32C`, constant-time 16-byte `HMAC-SHA256`, replay-fenced `frameSeq`). Compact opcode map: `0x10` bulk delta, `0x13` failover, `0x14`–`0x16` player handoff & state snapshot, `0x19`–`0x1A` cold blob/storage sync, `0x1C` 24-byte crowd kinematics, `0x1D` cluster TLV heartbeat, `0x1E` crowd offload, `0x1F` active-active proxy gossip, `0x20` live region transfer, `0x21` cold erasure-coded blob, `0x22` offline playerdata replication, `0x23` global clock/weather sync, `0x25` elastic autoscale directive, `0x26` storage-daemon heartbeat.

#### startConfigCount

- **Kind:** `concept` | **Domain:** `sharding`
- **Aliases:** `startConfigCount=0`
- **Governed by:** `goldleaf-ADR-036`, `REQ-GL-SHARD-005`
- **Definition:** Protocol invariant verifying zero `ClientboundStartConfigurationPacket` re-entries (`startConfigCount == 0`) during cross-shard `Quicksilver` handoffs: players cross server boundaries in place without loading screens or chunk-forget wipes.

#### RYOW

- **Kind:** `concept` | **Domain:** `sharding`
- **Aliases:** `Read-Your-Own-Writes`
- **Governed by:** `goldleaf-ADR-034`, `REQ-GL-SHARD-002`
- **Definition:** Read-Your-Own-Writes consistency guarantee across cross-shard player handoffs and disconnect-save suppression so a player moving between shards never observes stale inventory, position, or chunk mutations.

#### ODCT

- **Kind:** `concept` | **Domain:** `sharding`
- **Governed by:** `goldleaf-ADR-036`, `REQ-GL-SHARD-005`
- **Definition:** Outbound Delta Coalescing Table (`4,096` slots) coalescing bulk `0x10` cross-shard block/entity updates over `1`–`2` ticks under crowd offload (`0x1E`) to cap inter-shard wire bandwidth.

#### E-HRW

- **Kind:** `concept` | **Domain:** `sharding`
- **Aliases:** `Exponentially-Weighted Rendezvous Hashing`
- **Governed by:** `goldleaf-ADR-036`, `REQ-GL-SHARD-003`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardPlacementPolicy.java#ShardPlacementPolicy`
- **Definition:** Exponentially-Weighted Rendezvous Hashing (`-w_s / ln(u)`) used by `ShardPlacementPolicy` to place interior `RF = 2` backup replicas across heterogeneous-weight shards with minimal remapping on membership changes.

#### RF 2 Replication

- **Kind:** `concept` | **Domain:** `sharding`
- **Aliases:** `RF = 2`, `Overlap-as-Replica`, `Offload-as-Replica`, `Declustered RAID-1`
- **Governed by:** `goldleaf-ADR-036`, `REQ-GL-SHARD-003`
- **Definition:** Replication Factor 2 (`SPATIAL_DECLUSTERED_RAID1`) redundancy model counting border halo peers (**Overlap-as-Replica**) and crowd-offload peers (**Offload-as-Replica**) as zero-extra-copy hot replicas, while reserving Reed-Solomon erasure coding (`0x21`) for cold archives.

#### Pre-Warm Atomic Cutover

- **Kind:** `concept` | **Domain:** `sharding`
- **Governed by:** `goldleaf-ADR-036`, `REQ-GL-SHARD-004`
- **Definition:** Four-phase `0x20` live region transfer state machine (`PRE_WARM -> QUIESCE -> EPOCH_CUTOVER -> HANDOFF_DRAIN`, `<= 256`-event quiesce buffer) that aborts before epoch increment on timeout/peer loss with zero lost mutations or duplicate ticks.

#### GWAL

- **Kind:** `concept` | **Domain:** `sharding`
- **Governed by:** `goldleaf-ADR-043`, `REQ-GL-SHARD-008`
- **Definition:** GoldLeaf Write-Ahead Log (`GWAL` magic + `CRC32C`, unpreallocated `64 MiB`-rotating single-segment sequential chunk-delta WAL, `<= 256 MiB`) owned by `:GoldLeaf:storage-daemon` to hold SSD [`WAF`](#waf) near `1.07x` with atomic torn-tail truncation on reboot.

---

### 3.6 Code-Bound Diagnostic & ABI Registries

Every identifier in this section is mechanically verified against live code by `DEF-002` and `DEF-004`. Adding, renaming, or removing a constant in code without updating this section fails the invariant gate.

#### GL-PATCH Rules

- **Kind:** `registry` | **Domain:** `verification`
- **Aliases:** `GL-PATCH-001`, `GL-PATCH-002`, `GL-PATCH-003`, `GL-PATCH-004`, `GL-PATCH-005`, `GL-PATCH-006`, `GL-PATCH-007`
- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-002`, `REQ-GL-ARCH-003`
- **Verified symbols:** `scripts/patch_static_audit.py#GL-PATCH-001`, `scripts/patch_static_audit.py#GL-PATCH-002`, `scripts/patch_static_audit.py#GL-PATCH-003`, `scripts/patch_static_audit.py#GL-PATCH-004`, `scripts/patch_static_audit.py#GL-PATCH-005`, `scripts/patch_static_audit.py#GL-PATCH-006`, `scripts/patch_static_audit.py#GL-PATCH-007`
- **Definition:** Patch-hunk static audit rules enforced on GoldLeaf `+` lines by [`scripts/patch_static_audit.py`](../scripts/patch_static_audit.py):
  - `GL-PATCH-001` (`warning`): No `dev.leafcraft.goldleaf` references in `Paper-Layer-1-*` patches.
  - `GL-PATCH-002` (`error`): No `System.out`/`System.err`/`printStackTrace()` in patch hunks ([`S-004`](#s-004)).
  - `GL-PATCH-003` (`error`): Catching `InterruptedException` must restore interrupt status or rethrow ([`S-004`](#s-004)).
  - `GL-PATCH-004` (`error`): No `Thread.sleep()` in `minecraft-patches` ([`S-005`](#s-005)).
  - `GL-PATCH-005` (`error`): No empty `catch` blocks without explicit `ignored` rationale ([`S-004`](#s-004)).
  - `GL-PATCH-006` (`note`): Oversized patch hunk (`> 120` added lines) advisory.
  - `GL-PATCH-007` (`warning`): Synchronous `java.nio.file.Files` read/write in `minecraft-patches` ([`S-005`](#s-005)).

#### INTAKE Rules

- **Kind:** `registry` | **Domain:** `verification`
- **Aliases:** `INTAKE-001`, `INTAKE-002`, `INTAKE-003`, `INTAKE-004`, `INTAKE-005`, `INTAKE-006`
- **Governed by:** `REQ-GL-ARCH-003`
- **Verified symbols:** `scripts/pr_intake_gate.py#INTAKE-001`, `scripts/pr_intake_gate.py#INTAKE-002`, `scripts/pr_intake_gate.py#INTAKE-003`, `scripts/pr_intake_gate.py#INTAKE-004`, `scripts/pr_intake_gate.py#INTAKE-005`, `scripts/pr_intake_gate.py#INTAKE-006`
- **Definition:** Stage 0 deterministic PR intake gate codes enforced by [`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py):
  - `INTAKE-001`: Structured PR manifest, [`Gate 8`](#gate-8) verification receipts, and [`Rule D-012`](#rule-d-012) empirical runtime evidence for bug/perf/root-cause claims.
  - `INTAKE-002`: Production/patch/native diffs require a test delta ([`Gate 1`](#gate-1)).
  - `INTAKE-003`: Zero test weakening (`@Disabled`/`@Ignore`/net test deletion/CI test skips, [`Gate 9`](#gate-9)).
  - `INTAKE-004`: Zero AI attribution trailers, process shorthand (`Slice`/`Phase`/`CHECKLIST-*`), debug/blocking calls, or unjustified `removeEldestEntry` LRU overrides ([`Rule D-011`](#rule-d-011)).
  - `INTAKE-005`: Cross-layer, native ABI, or large (`>= 8` prod files) diffs must link an issue, `REQ-GL-*`, `goldleaf-ADR-*`, or [`Rule D-005`](#rule-d-005) reference.
  - `INTAKE-006`: Markdown, definitions, and code-registry diffs must pass `scripts/check_goldleaf_definitions.py` (`DEF-001`–`DEF-006`, zero link/symbol/registry drift).

#### Native C11 ABI and Error Codes

- **Kind:** `registry` | **Domain:** `compute`
- **Aliases:** `GOLDLEAF_NATIVE_ABI_VERSION`, `GL_OK`, `GL_ERR_NULL`, `GL_ERR_INVALID_ARG`, `GL_ERR_BOUNDS`, `GL_ERR_OUTPUT_TOO_SMALL`, `GL_ERR_UNAVAILABLE`, `GL_ERR_CORRUPT`
- **Governed by:** `goldleaf-ADR-028`, `goldleaf-ADR-049`, `REQ-GL-COMP-004`
- **Verified symbols:** `folia-server/native/goldleaf_native.h#GOLDLEAF_NATIVE_ABI_VERSION`, `folia-server/native/goldleaf_native.h#GL_OK`, `folia-server/native/goldleaf_native.h#GL_ERR_NULL`, `folia-server/native/goldleaf_native.h#GL_ERR_INVALID_ARG`, `folia-server/native/goldleaf_native.h#GL_ERR_BOUNDS`, `folia-server/native/goldleaf_native.h#GL_ERR_OUTPUT_TOO_SMALL`, `folia-server/native/goldleaf_native.h#GL_ERR_UNAVAILABLE`, `folia-server/native/goldleaf_native.h#GL_ERR_CORRUPT`
- **Definition:** Frozen C11 FFM ABI contract in [`folia-server/native/goldleaf_native.h`](../folia-server/native/goldleaf_native.h) (`GOLDLEAF_NATIVE_ABI_VERSION = 5u`):
  - `GL_OK` (`0`): Success.
  - `GL_ERR_NULL` (`-1`): Null pointer argument.
  - `GL_ERR_INVALID_ARG` (`-2`): Invalid parameter, ABI mismatch, or unsupported mode/opcode.
  - `GL_ERR_BOUNDS` (`-3`): Input/slice index or length out of bounds.
  - `GL_ERR_OUTPUT_TOO_SMALL` (`-4`): Destination buffer capacity insufficient.
  - `GL_ERR_UNAVAILABLE` (`-5`): Hardware ISA, native library, or accelerator backend unavailable.
  - `GL_ERR_CORRUPT` (`-6`): Malformed or corrupt binary payload/frame.

#### DEVIATION Codes

- **Kind:** `registry` | **Domain:** `compat`
- **Aliases:** `DEVIATION_SPARSE_LCA_RESIDENCY`, `DEVIATION_LCA_DISK_FORMAT`, `DEVIATION_LCA_READ_ONLY_MCA`, `DEVIATION_ZERO_ALLOC_CONNECTION`, `DEVIATION_REGIONIZER_INTERNALS`, `DEVIATION_ENTITY_AI_BITMASK`, `DEVIATION_NATIVE_WORLDGEN_PIPELINE`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-007`
- **Verified symbols:** `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_SPARSE_LCA_RESIDENCY`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_LCA_DISK_FORMAT`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_LCA_READ_ONLY_MCA`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_ZERO_ALLOC_CONNECTION`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_REGIONIZER_INTERNALS`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_ENTITY_AI_BITMASK`, `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_NATIVE_WORLDGEN_PIPELINE`
- **Definition:** Deterministic `CompatStaticAnalysisReport.DeviationCode` identifiers emitted by `--audit-plugins` and load-time preflight when a plugin bypasses public Bukkit/Paper contracts:
  - `DEVIATION_SPARSE_LCA_RESIDENCY` (`HAZARD` / hard reject): Direct `PalettedContainer`/`sections` array surgery (e.g., `FAWE`). Use standard `WorldEdit` + `PaperBulkBlockEditSpi`.
  - `DEVIATION_LCA_DISK_FORMAT` (`HAZARD` / hard reject): Raw `.mca` disk writing or NMS `RegionFileStorage` access. Use Bukkit/Paper async chunk APIs, `PaperChunkDataReadSpi`, or `api/anvil-api`.
  - `DEVIATION_LCA_READ_ONLY_MCA` (`WARN` / non-fatal): Read-only `region/*.mca` disk access on `.lca` worlds (e.g., Chunky, BlueMap, Pl3xMap). Use `PaperChunkDataReadSpi`, `bluemap-lca-addon`, or `storage.format: mca`.
  - `DEVIATION_ZERO_ALLOC_CONNECTION` (`HAZARD` / hard reject): `ByteBuddy`/reflective `Connection#pendingActions` surgery. Use Folia-native `PacketEvents`.
  - `DEVIATION_REGIONIZER_INTERNALS` (`HAZARD` / hard reject): Moonrise / `ThreadedRegionizer` internal reflection. Use public Bukkit async world/chunk APIs.
  - `DEVIATION_NATIVE_WORLDGEN_PIPELINE` (`HAZARD` / hard reject): NMS `NoiseChunk`/`ChunkStatus` worldgen reflection (e.g., `Iris`). Use Bukkit `ChunkGenerator`/`BiomeProvider` or datapacks.
  - `DEVIATION_ENTITY_AI_BITMASK` (`WARN` / non-fatal): Custom `Brain#memories` reflection; auto-disables the AI bitmask gate (`autoDisableAiBitmaskGate = true`) for compatibility.

#### COMPAT Codes

- **Kind:** `registry` | **Domain:** `compat`
- **Aliases:** `NATIVE_FOLIA`, `COMPAT_AUTO_BRIDGED`, `COMPAT_INTAKE_REWRITTEN`, `COMPAT_ESCALATED_WARN`, `COMPAT_REJECTED_UNSAFE`, `COMPAT_UNLIFTABLE_SYNC_CONTINUATION`, `COMPAT_DEADLOCK_WOUND`, `COMPAT_BLOCKING_CALL`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-004`, `REQ-GL-COMPAT-005`, `REQ-GL-COMPAT-006`
- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/BytecodeFoliaPreflightProvider.java#COMPAT_AUTO_BRIDGED`, `folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/BytecodeFoliaPreflightProvider.java#COMPAT_INTAKE_REWRITTEN`, `folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/BytecodeFoliaPreflightProvider.java#COMPAT_ESCALATED_WARN`, `folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/BytecodeFoliaPreflightProvider.java#COMPAT_REJECTED_UNSAFE`, `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/intake/BoundedTailContinuationLifter.java#COMPAT_UNLIFTABLE_SYNC_CONTINUATION`, `folia-server/src/main/java/dev/leafcraft/goldleaf/compat/CompatWaitForGraph.java#COMPAT_DEADLOCK_WOUND`, `folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/TickHazardMonitor.java#COMPAT_BLOCKING_CALL`
- **Definition:** Five-tier plugin classification (`CompatTier`: `NATIVE_FOLIA`, `COMPAT_AUTO_BRIDGED`, `COMPAT_INTAKE_REWRITTEN`, `COMPAT_ESCALATED_WARN`, `COMPAT_REJECTED_UNSAFE`) plus runtime/intake diagnostic codes (`COMPAT_UNLIFTABLE_SYNC_CONTINUATION` for non-liftable sync tails, `COMPAT_DEADLOCK_WOUND` for [`Wound-Wait`](#wound-wait) cycle breaks, and `COMPAT_BLOCKING_CALL` for `TickHazardMonitor` blocking detections).

#### SHARD Compatibility Codes

- **Kind:** `registry` | **Domain:** `sharding`
- **Aliases:** `SHARD_READY`, `SHARD_WARN_LOCAL_HEAP`, `SHARD_UNSUPPORTED_LOCAL_CLOSURE`
- **Governed by:** `goldleaf-ADR-044`, `REQ-GL-COMPAT-007`
- **Verified symbols:** `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#SHARD_READY`
- **Definition:** Additive multi-machine sharding plugin classifications (`CompatStaticAnalysisReport.ClusterCompatibility`, emitted by `--audit-plugins --sharded`):
  - `SHARD_READY`: Safe for multi-node `GoldLeaf + Quicksilver` deployments via sealed `TypedLocalityIntent` forwarding.
  - `SHARD_WARN_LOCAL_HEAP`: Holds mutable local-JVM heap state that may diverge across shards without external/shared backing.
  - `SHARD_UNSUPPORTED_LOCAL_CLOSURE`: Captures non-serializable local closures or cross-node state incompatible with distributed shard execution.
