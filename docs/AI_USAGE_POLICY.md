# GoldLeaf AI Usage Policy

Standards for AI-assisted contributions, mechanical verification, review scrutiny, and human ownership in `LeafCraftDev/GoldLeaf`.

## 1. Core Priority: Code Quality and Mechanical Verification

GoldLeaf evaluates every contribution on code quality, regression safety, and reproducible verification. AI-assisted code, tests, and documentation are permitted when they satisfy the same engineering gates required for all changes in the repository:

- **Tests and regression protection ([`Gate 1`](DEFINITIONS.md#gate-1), [`Gate 9`](DEFINITIONS.md#gate-9)):** Production Java, patch, and native C11 changes include reproducing or regression tests. Skipped, disabled, or weakened tests (`@Disabled`, `@Ignore`, net test deletions, or `-x test`) fail intake.
- **Empirical runtime evidence ([`Rule D-012`](DEFINITIONS.md#rule-d-012), [`Gate 8`](DEFINITIONS.md#gate-8)):** Bug fixes, stalls, memory leaks, and performance claims cite fresh runtime receipts (failing and passing JUnit or canary suites, stack traces, profiler or JFR output, kernel `PSS`/`NMT` reports, or sanitizer traces). Static code reading alone is treated as an [`unconfirmed hypothesis`](DEFINITIONS.md#unconfirmed-hypothesis).
- **Safety and architectural boundaries:** Changes preserve prohibitions [`S-001`](DEFINITIONS.md#s-001) through [`S-007`](DEFINITIONS.md#s-007), Folia region-threading rules [`F-001`](DEFINITIONS.md#f-001) through [`F-003`](DEFINITIONS.md#f-003), [`Layer 1 SPI`](DEFINITIONS.md#layer-1-spi) isolation, and [`Rule D-011`](DEFINITIONS.md#rule-d-011) caching discipline.

## 2. Added Scrutiny for AI-Proxied Code and Communication

AI tools optimize narrowly for the active prompt and have limited ability to balance competing repository priorities, such as trading throughput against vanilla parity, Folia region safety, [`Layer 1 SPI`](DEFINITIONS.md#layer-1-spi) boundaries, memory ceilings, or test strictness. AI-proxied issue reports, pull request descriptions, and review replies carry a related risk of missing cross-cutting context, stating static speculation as confirmed root cause, or accepting edits without weighing side effects.

Because of this regression risk, AI-proxied code and communication receive added scrutiny during automated verification and human review:

- Claims, root-cause diagnoses, and benchmark deltas are verified against executable receipts and repository invariants before acceptance.
- Review replies must address the specific priority trade-offs, invariants, and side effects raised by maintainers; proxied responses that bypass or gloss over reviewer concerns stall or close the pull request.

## 3. Verification Pipeline and Human Ownership

GoldLeaf pairs a 3-stage automated verification pipeline with explicit human ownership of the desired change:

- **Stage 0 intake ([`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py)):** Checks the pull request manifest ([`INTAKE-001`](DEFINITIONS.md#intake-rules)), test deltas (`INTAKE-002`), anti-test-weakening (`INTAKE-003`), commit and code hygiene (`INTAKE-004`), cross-layer design references (`INTAKE-005`), and definitions non-drift (`INTAKE-006`).
- **Stage 1 CI verification ([`.github/workflows/build.yml`](../.github/workflows/build.yml)):** Runs `patchStaticAudit`, the 7-lock `verifyInvariantGate`, Checkstyle, JVM unit and canary suites, `>= 80%` changed-line diff coverage (`scripts/diff_coverage.py`), diff-scoped PIT mutation testing, native Clang `ASan`/`UBSan`, `clang-tidy`, `libFuzzer` smoke targets, and [`Gate 10`](DEFINITIONS.md#gate-10) performance and 6-farm vanilla parity checks where applicable (full matrix in [`docs/testing/README.md`](testing/README.md)).
- **Stage 2 review-queue routing ([`.github/workflows/pr-review-gate.yml`](../.github/workflows/pr-review-gate.yml)):** Disclosed AI-assisted pull requests that pass CI receive `ai-assisted` and `ready-for-human-review`. Submissions that trip undisclosed template markers route to `needs-triage-automated` for contributor confirmation.
- **Human ownership and responsibility:** Every pull request has an accountable human contributor who owns the desired behavior, priority trade-offs, and regression impact of the change from submission through review and maintenance.

## 4. Disclosure, Commit Metadata, and Upstream Boundaries

- **Pull request disclosure:** When AI tools assisted with a pull request, check the tooling disclosure box in [`.github/PULL_REQUEST_TEMPLATE.md`](../.github/PULL_REQUEST_TEMPLATE.md) (or include `ai-assisted: true`) to route the submission into the `ai-assisted` verification lane.
- **Commit authorship metadata:** Git author fields and `Co-authored-by` trailers identify the human authors legally accountable for the commit. Tool signatures and bot co-author trailers are rejected by [`scripts/pr_intake_gate.py`](../scripts/pr_intake_gate.py) (`INTAKE-004`).
- **Citations and licensing:** Credit papers, specifications, and upstream prior art in [`docs/REFERENCES.md`](REFERENCES.md) and the governing ADR. Contributions must comply with GPLv3 (server patches) and MIT (`api/anvil-api`).
- **Upstream `PaperMC/*` pull requests:** Changes upstreamed to `PaperMC/Paper`, `PaperMC/Moonrise`, or `PaperMC/Folia` follow each upstream repository's own `CONTRIBUTING.md` and AI disclosure policy ([`docs/UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md)).
