# Building, Patching & Verifying GoldLeaf

Shared build, [`Paperweight`](DEFINITIONS.md#paperweight) patcher, and mechanical verification guide for human contributors and AI-assisted sessions working in `LeafCraftDev/GoldLeaf`.

## Prerequisites

- **JDK 25** (required; Minecraft `26.3+` unobfuscated baseline, `REQ-GL-ARCH-001`)
- **Python 3.12+** (invariant and patch-audit scripts)
- **Optional (native C11 static analysis):** `clang-tidy` and `libvulkan-dev` (`folia-server/native/*`)
- Always invoke Gradle via the wrapper (`./gradlew` on POSIX, `.\gradlew.bat` on Windows), one command per line.

## Paperweight Patch Workflow

Applied source directories (`paper-api/`, `paper-server/`, `folia-server/src/minecraft/`, `paper-checkstyle/`, `.checkstyle/`) are **gitignored generated trees**. Edits made there are not persisted until rebuilt into `.patch` files.

```bash
# 1. Apply upstream Paper/Folia and GoldLeaf patches
./patch.sh                 # runs: ./gradlew applyAllPatches

# 2. Edit source files inside the applied trees, then rebuild patches
./rb.sh                    # runs rebuildPaperPatches, rebuildPaperServerPatches,
                           # rebuildServerPatches, rebuildMinecraftPatches

# 3. Inspect persisted patch diffs
git status --short
git diff folia-api/ folia-server/
```

Patch constraints:
- GoldLeaf builds directly on `PaperMC/Paper` (`upstreams.paper` / `paperRef` in `gradle.properties`) and maintains its bundled Folia region-threading base patches (`0001-Region-Threading-Base.patch`) directly rather than double-patching overridden Folia rejections or branding (`goldleaf-ADR-001`, `REQ-GL-ARCH-001`). Rebase or cherry-pick relevant upstream `PaperMC/Folia` fixes into those base patches as needed.
- Keep [`Layer 1`](DEFINITIONS.md#layer-1-spi) patches (`0001-Region-Threading-Base.patch`, `Paper-Layer-1-*`, `folia-api`, `io.papermc.paper.*`, `ca.spottedleaf.moonrise.*`) free of `dev.leafcraft.goldleaf.*` imports and `goldleaf.yml` coupling (`REQ-GL-ARCH-002`, [`GL-PATCH-001`](DEFINITIONS.md#gl-patch-rules)).
- Keep `folia-server/build.gradle.kts.patch` in sync whenever adding or removing C11 translation units under `folia-server/native/`.

## Build & Package

```bash
# Full compile + tests + checkstyle
./gradlew build --stacktrace

# Runnable Paperclip server JAR
./gradlew :folia-server:createPaperclipJar
```

## Verification & Mechanical CI Gates

Run checks proportional to the change. Any source edit after a verification run invalidates that run. CI parity lives in [`.github/workflows/build.yml`](../.github/workflows/build.yml).

### 1. Targeted Unit / Parity Tests (Fast Loop)

```bash
# Single test class or pattern (automatically updates the invariant test receipt)
./gradlew :folia-server:test --tests "<TestClassOrPattern>" --console=plain -q

# Python tooling tests (when touching scripts/)
python3 -m unittest discover -s scripts -p "test_*.py" -v
```

### 2. Checkstyle & Patch-Hunk Static Audit

```bash
./gradlew :folia-api:checkstyleMain :folia-server:checkstyleMain patchStaticAudit --console=plain -q
```

[`scripts/patch_static_audit.py`](../scripts/patch_static_audit.py) enforces `GL-PATCH-001..007` on GoldLeaf patch `+` lines:
- **Errors (fail closed):** no `System.out`/`System.err`/`printStackTrace()` (`002`), `InterruptedException` must restore interrupt status or rethrow (`003`), no `Thread.sleep` in `minecraft-patches` (`004`), no empty `catch` blocks (`005`).
- **Warnings / notes:** no `dev.leafcraft.goldleaf` in `Paper-Layer-1-*` (`001`), oversized hunk advisory (`006`), synchronous `Files.*` in `minecraft-patches` (`007`).

### 3. Native C11 Sanitizers & `clang-tidy` (When Touching `folia-server/native/*`)

```bash
./gradlew :folia-server:testGoldLeafNativeSanitizers \
  :folia-server:testGoldLeafWorldgenVanillaSanitizers \
  generateGoldLeafNativeCompileCommands --console=plain -q

clang-tidy -p folia-server/build/native \
  -checks='-*,bugprone-*,cert-*,clang-analyzer-*,-bugprone-casting-through-void,-bugprone-easily-swappable-parameters,-bugprone-multi-level-implicit-pointer-conversion,-bugprone-reserved-identifier,-cert-dcl37-c,-cert-dcl51-cpp,-cert-err33-c,-clang-analyzer-security.insecureAPI.DeprecatedOrUnsafeBufferHandling,-clang-analyzer-optin.performance.Padding' \
  --warnings-as-errors='*' \
  folia-server/native/goldleaf_opencl.c \
  folia-server/native/goldleaf_vulkan.c \
  folia-server/native/goldleaf_native_core.c \
  folia-server/native/goldleaf_compute_ring.c \
  folia-server/native/goldleaf_native_avx2.c \
  folia-server/native/goldleaf_native_avx512.c \
  folia-server/native/goldleaf_worldgen_vanilla.c
```

Native rules: `Linker.Option.critical(true)` only on stateless leaf kernels `<= 50 us`; never pass `-march=native`; preserve bit-exact Java Tier-0 fallback; update the governing ADR on any `folia-server/native/goldleaf_native.h` ABI change (`SURFACE-NATIVE-ABI-H`).

### 4. ADR-to-Requirement Invariant & Regression-Lock Gate

```bash
./gradlew verifyInvariantGate -PverifyTestResults=true -PrequireReceipt=true --console=plain -q
```

[`scripts/check_goldleaf_invariants.py`](../scripts/check_goldleaf_invariants.py) enforces seven fail-closed locks:
1. `docs/adr/` <-> `docs/REQUIREMENTS.md` <-> `docs/TRACEABILITY.md` completeness (wrap exact class/test names in backticks).
2. Implementing symbol and traced test existence.
3. [`docs/INVARIANT_CONTRACTS.json`](INVARIANT_CONTRACTS.json) static predicates (locked defaults, bounds, ABI constants, structural prohibitions such as zero worldgen reflection, zero `new ArrayList<>(seenBy)` in `network/**`, and `<= 35 B` hot-path getters) coupled to governing ADR updates.
4. Protected SPI/ABI surfaces (and any configured `immutable_files` locks in `INVARIANT_CONTRACTS.json`).
5. Anti-test-weakening (no deleted/`@Disabled` traced tests or dropped assertions).
6. Fresh content-hashed JUnit test receipts for affected `ACTIVE` requirements.
7. Canonical [`docs/DEFINITIONS.md`](DEFINITIONS.md) symbol binding, Markdown link/anchor integrity, live code-registry non-drift (`DEF-001`..`DEF-005`), and normative deep-link coverage (`DEF-006`) via [`scripts/check_goldleaf_definitions.py`](../scripts/check_goldleaf_definitions.py).

### 5. Performance & Vanilla Parity Evidence (`Gate 10`)

- New native C11 micro-kernels require warmed post-C2 proof (`>= 2.0x` speedup or `>= 50%` allocation reduction); promoted codec/GPU offloads require `>= 1.15x` (`REQ-GL-COMP-005`).
- Entity/chunk/region default promotions require 3-dimension 6-farm A/B parity and provenance-locked measurements (`REQ-GL-OPS-009`, [`docs/testing/SCORECARD.md`](testing/SCORECARD.md)).

### 6. Pre-Human-Review PR Gate, Diff-Coverage, Diff-PIT & Owner Bypass

Pull requests pass through a 3-stage automated funnel before reaching the human review queue (`label:ready-for-human-review`):

1. **Stage 0 (`pr-intake`, `< 5 s`, before Minecraft build):** [`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py) checks the `.github/PULL_REQUEST_TEMPLATE.md` manifest ([`INTAKE-001`](DEFINITIONS.md#intake-rules), including [`Rule D-012`](DEFINITIONS.md#rule-d-012) empirical runtime evidence and [`Gate 8`](DEFINITIONS.md#gate-8) receipts), requires a test delta for production/patch/native edits (`INTAKE-002`, [`Gate 1`](DEFINITIONS.md#gate-1)), rejects test weakening (`@Disabled`/`@Ignore`/net test deletion, `INTAKE-003`), blocks AI trailers, temporary process shorthand (numbered slice/phase labels or checklist filenames), debug/blocking calls, and unjustified `removeEldestEntry` LRU caches ([`Rule D-011`](DEFINITIONS.md#rule-d-011), `INTAKE-004`), requires issue/`REQ-GL`/`goldleaf-ADR`/`D-005` references on cross-layer/native/large diffs (`INTAKE-005`), and enforces `scripts/check_goldleaf_definitions.py` (`INTAKE-006`) whenever docs or code registries are modified.
2. **Stage 1 (Heavy CI in `.github/workflows/build.yml`):** Runs the full `build`, `canaryTest`, C11 `ASan+UBSan`, `libFuzzer` smoke, `clang-tidy`, `patchStaticAudit`, `verifyInvariantGate`, plus PR-scoped **`scripts/diff_coverage.py --min 0.80`** (`>= 80%` changed-line JaCoCo coverage across direct Java files and `.patch` hunks) and diff-scoped **`:folia-server:pitest -Pmutation`** on modified `dev.leafcraft.goldleaf.*` classes, rolling up into single required status check `ci-ok`.
3. **Stage 2 (Fork-safe `workflow_run` router in `.github/workflows/pr-review-gate.yml`):** Consumes only JSON verdict artifacts (zero untrusted checkout) and applies `ready-for-human-review` only when `ci-ok` passes and no undisclosed honeypot marker fired:
   - Honest AI-assisted PRs passing all gates receive `ai-assisted` + `ready-for-human-review` (routed, not banned).
   - Undisclosed template honeypot hits route to `needs-triage-automated` with a deterministic confirmation prompt rather than a hard ban.
   - Failed runs remove `ready-for-human-review`, add `needs-ci-or-evidence`, and update one checklist comment (`<!-- pr-review-gate -->`).

**Owner & Maintainer Bypasses:**
- **Labels:** `ci-intake-bypass` skips Stage 0 blocking; `ci-heavy-bypass` skips PR diff-coverage and diff-PIT; `maintainer-approved` bypasses both.
- **Owner inline tags:** PRs authored by the repository `OWNER` can include `[skip-intake]` or `[skip-heavy-ci]` in the title or body.
- **GitHub Branch Ruleset:** Require status check `ci-ok` and include **Repository Admin / Owner** in the Ruleset **Bypass list** so nothing ever locks out the owner.
