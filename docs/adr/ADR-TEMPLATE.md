# goldleaf-ADR-NNN: Title

- **Status:** Proposed | Accepted | Deprecated | Superseded by `goldleaf-ADR-NNN-title.md`
- **Date:** YYYY-MM-DD

## Context

What is the problem or constraint that forced this decision? Include concrete **evidence of relevancy** (reproducing failing tests per TDD, profiler/benchmark data, or verified source/spec defects), relevant background, and prior art, rather than buzzwords or ungrounded claims.

## Decision

What was decided? State it clearly and directly.

## Invariants & Requirements

Record every regression axis introduced or modified by this ADR, cast into `REQ-GL-<AXIS>-NNN` rows in [`docs/REQUIREMENTS.md`](../REQUIREMENTS.md) and [`docs/TRACEABILITY.md`](../TRACEABILITY.md), and add any locked defaults, ABI constants, or structural prohibitions to [`docs/INVARIANT_CONTRACTS.json`](../INVARIANT_CONTRACTS.json).

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-<AXIS>-NNN` | Concise unambiguous invariant statement | Exact default / cap / opcode | `` `ExampleInvariantTest` `` |

## Alternatives Considered

| Alternative | Why Rejected |
|-------------|--------------|
| Option A | Reason |
| Option B | Reason |

## Consequences

- **Positive:** What does this decision enable or improve?
- **Negative / Trade-offs:** What does this decision cost or constrain?

## References

- Primary external citations (research papers, industry white papers, vendor guides, specs/RFCs, upstream OSS with author/org, year, and DOI/arXiv/URL/commit) plus internal source files, reproducing tests, benchmarks, and related ADRs.
