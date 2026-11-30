# Three-Lens Forensic Audit & Chief Adjudicator Checklist

## Lens A: Functional Correctness, Type Contracts & State Invariants

- Off-by-one indexing, empty-collection / `None` / `null` / `NaN` dereferences, signed/unsigned truncation.
- Broken class or database invariants when an exception occurs mid-mutation (partial state updates).
- Incorrect timezone, character encoding, floating-point precision, or pagination cursor handling.
- Silent error swallowing (`except Exception: pass` / empty `catch`) that masks data corruption.

## Lens B: OWASP Security, Auth & Secret Boundaries

- **Command & Code Injection:** `shell=True`, string-concatenated CLI args, `eval`/`exec`, template injection.
- **Path Traversal & Zip-Slip:** Unresolved `..`, symlinks, absolute path overrides in archive extraction or file uploads.
- **SQL / NoSQL / XSS / SSRF:** Non-parameterized queries, unescaped HTML rendering, outbound requests to user-supplied URLs allowing loopback/metadata access (`169.254.169.254`, `127.0.0.1`) or non-HTTPS downgrade.
- **Auth, OAuth & Session Safety:** Missing OAuth `state` CSRF validation, missing PKCE `S256`, token persistence in plaintext config/logs, permissive CORS with credentials.
- **Secret Hygiene:** Hardcoded keys, credentials passed in URL query parameters instead of headers, or echoed in error traces.

## Lens C: Concurrency, Reliability & Algorithmic Complexity

- **Concurrency & TOCTOU:** Check-then-act races on shared maps/files, unsynchronized lazy initialization, lock-ordering deadlocks, thread/task cancellation leaks.
- **Resource & Timeout Safety:** Outbound HTTP/RPC/subprocess calls without explicit timeouts, unclosed streams/sockets/transactions on error paths, non-idempotent retries.
- **Complexity / DoS:** Catastrophic regex backtracking (`ReDoS`), unbounded in-memory buffering of external payloads, `O(n^2)` nested scans or N+1 query loops.

## Chief Audit Adjudicator Rules

1. Cross-check every finding from Independent Auditors A, B, and C against the actual code before reporting.
2. Mark false positives `[DISPUTED]` in the **Auditor Cross-Verification Table** with exact code evidence (for example, citing an upstream sanitizer or immutable copy the auditor missed).
3. Rank only verified defects (`[CRITICAL]`, `[HIGH]`, `[MEDIUM]`, `[LOW]`) with `file:line`, concrete exploit/trigger input, impact, and minimal remediation code.
