# goldleaf-ADR-NNN — Title

**Status:** Proposed | Accepted | Deprecated | Superseded by `goldleaf-ADR-NNN-title.md`
**Date:** YYYY-MM-DD

## Context

What is the problem or constraint that forced this decision? Include relevant background, prior art, and verified source findings.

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

- Links to relevant source files, upstream patches, benchmarks, or related ADRs.
