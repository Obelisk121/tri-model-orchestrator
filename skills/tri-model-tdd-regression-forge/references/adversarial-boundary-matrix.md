# Adversarial Specification & Boundary Test Matrix

Before writing production code, construct test cases across every applicable row of this matrix:

| Category | Concrete Inputs to Test | Required Assertion Target |
| :--- | :--- | :--- |
| **1. Nominal Happy Path** | Representative valid inputs across distinct modes/roles | Exact return payload, persisted state, and invariants |
| **2. Empty / Zero / Null** | `None`/`null`, `""`, whitespace `"   "`, `[]`, `{}`, `0` | Deterministic default or explicit typed error (never `NullPointerException` / `AttributeError`) |
| **3. Off-by-One Boundaries** | `min - 1`, `min`, `max`, `max + 1`, single-item & exact-page-size collections | Exact inclusive/exclusive boundary behavior |
| **4. Malformed & Adversarial Strings** | UTF-8 multibyte/emoji, embedded newlines/null bytes, `../` path traversal, SQL/HTML metacharacters | Safe rejection, escaping, or path normalization |
| **5. Upstream Failure & Timeout** | HTTP `401`/`429`/`500`, malformed JSON, subprocess non-zero exit, timeout expiry | Clean exception/error object, zero resource/lock leak, state rolled back cleanly |
| **6. Idempotency & Concurrency** | Duplicate calls with same key, out-of-order callbacks, parallel worker access | No duplicate mutations, lost updates, or `RuntimeError` during iteration |
