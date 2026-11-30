# Verification Matrix Rubric & Review Template

## Status Tag Definitions

| Tag | Exact Meaning | Evidence Required |
| :--- | :--- | :--- |
| `[VERIFIED]` | Independently re-derived and confirmed against actual source files and caller contracts. | Cite `file:line`, symbol signature, invariant, or test assertion. |
| `[DISPUTED]` | Incorrect, buggy, unsafe, or architecturally unsound. **Blocks `VERDICT: APPROVE`.** | Provide a concrete counter-example, failing input, race sequence, or complexity blow-up. |
| `[MISSING]` | Omitted requirement, unhandled error/boundary path, missing resource cleanup, or missing regression test. | Name the exact unhandled case and where it enters the call graph. |
| `[UNPROVEN]` | Plausible assumption that cannot be confirmed statically from repository files alone. | Specify the exact runtime command, benchmark, or integration test needed to confirm. |

## Severity Definitions

- **`[CRITICAL]`** — Data loss, security vulnerability (injection, auth bypass, secret leak, path traversal), crash/deadlock in reachable path, or broken public contract. **Blocks `VERDICT: APPROVE`.**
- **`[MAJOR]`** — Incorrect edge-case behavior, unhandled exception, race hazard, `O(n^2)` regression on unbounded input, or missing test coverage on critical bug fix. **Blocks `VERDICT: APPROVE`.**
- **`[MINOR]`** — Non-breaking maintainability issue, suboptimal typing, redundant work, or incomplete diagnostic message.
- **`[SUGGESTION]`** — Optional ergonomic or idiomatic improvement that does not affect correctness or safety.

## Canonical Review Report Template

```markdown
## 1. Topic-by-Topic Verification Matrix

| Topic / Component | Status | Independent Technical Evidence |
| :--- | :--- | :--- |
| `AuthService.exchangeToken` (`src/auth.py:42-78`) | [VERIFIED] | Constant-time state check and explicit 15s HTTPS timeout present. |
| `SessionCache.evict` (`src/cache.py:19-31`) | [DISPUTED] | Mutates `self._entries` while iterating when `ttl <= 0`, raising `RuntimeError`. |

## 2. Devil's Advocate Adversarial Traces

1. **Trace 1 — Concurrent Expiry Boundary (`ttl = 0`, 2 worker threads):**
   - Step 1: Thread A enters `SessionCache.evict()` at `src/cache.py:22`...
2. **Trace 2 — Empty / Malformed Payload (`payload = b""`):**
   - Step 1: `parse_header()` slices `payload[0:4]`...

## 3. Concrete Defects & Remediation

- **[MAJOR]** `src/cache.py:24` (`SessionCache.evict`): Snapshot keys (`list(self._entries.items())`) or guard under `self._lock` before deleting expired keys.

VERDICT: REVISE
```
