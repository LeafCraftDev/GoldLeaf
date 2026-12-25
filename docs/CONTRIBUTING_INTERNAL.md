# Internal Contributor Tooling and Governance Notes

Internal workflow reference for maintainers operating GoldLeaf inside the parent monorepo environment. Operator and public contributor build instructions live in [`BUILDING.md`](BUILDING.md) and [`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md).

## 1. Automated PR Intake Gate (`scripts/pr_intake_gate.py`)

Stage 0 in [`.github/workflows/build.yml`](../.github/workflows/build.yml) runs `scripts/pr_intake_gate.py` before compiling Minecraft:
- Checks `.github/PULL_REQUEST_TEMPLATE.md` manifest (`INTAKE-001`, empirical evidence under [`Rule D-012`](DEFINITIONS.md#rule-d-012), and [`Gate 8`](DEFINITIONS.md#gate-8) command receipts).
- Requires test deltas for production/patch/native edits (`INTAKE-002`, [`Gate 1`](DEFINITIONS.md#gate-1)) and rejects test weakening (`INTAKE-003`, [`Gate 9`](DEFINITIONS.md#gate-9)).
- Rejects AI commit trailers, process shorthand, blocking calls, and unjustified `removeEldestEntry` LRU caches ([`Rule D-011`](DEFINITIONS.md#rule-d-011), `INTAKE-004`).
- Enforces ADR/requirement traceability (`INTAKE-005`) and `scripts/check_goldleaf_definitions.py` (`INTAKE-006`).
- Fork-safe `workflow_run` routing (`.github/workflows/pr-review-gate.yml`) labels passing PRs `ready-for-human-review` (plus `ai-assisted` when AI assistance is disclosed) and routes undisclosed template marker hits to `needs-triage-automated`.

## 2. Optional Static-Analysis Helpers for Upstream PRs

Maintainers extracting candidates from [`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md) inside the parent monorepo workspace can run local AST diff, ownership-lattice scan, and impact checks prior to opening a human-written PR:

```bash
python3 scripts/repo_ast.py --workspace <upstream-checkout> diff main...HEAD
python3 scripts/repo_ast.py --workspace <upstream-checkout> scan main...HEAD --profile strict --check
python3 scripts/repo_ast.py --workspace <upstream-checkout> impact <TargetClass>
```

## 3. Issue Tracking and Dev Lab Hosts

- Active engineering milestones and hardware validation backlog (`GLF-1`..`GLF-18`) are tracked in Linear team `GLF`.
- Historical multi-engine lab captures referenced in [`ROADMAP.md`](ROADMAP.md) were recorded on local dev hosts (`Ryzen 9 3900X` 24t / `62.7 GiB` RAM and `bamboo` `Threadripper 7970X` 64t / `125 GiB` RAM, both with `RTX 3090`). Portable third-party reproduction belongs in [`../benchmarks/README.md`](../benchmarks/README.md).
