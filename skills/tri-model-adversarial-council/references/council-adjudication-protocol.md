# Blind Council & Dual-Review Adjudication Protocol

## 1. De-Biased Blind Aliasing Rules

Models exhibit measurable brand deference or self-preference when vendor names (`Anthropic Claude`, `OpenAI ChatGPT`, `Google Gemini`) appear in peer prompts. Always enforce blind labels:

- **Parallel Council:** Map Round-1 outputs deterministically to `Proposal A`, `Proposal B`, and `Proposal C`. In Round 3, label Round-2 critiques as `Critique by Author of Proposal A`, etc.
- **Iterative Dual-Review Loop:** Label parallel reviewers as `Peer Reviewer 1 (Correctness & Types)` and `Peer Reviewer 2 (Security & Architecture)`.

## 2. Round-2 Honest Self-Audit Requirement

During Round-2 cross-critique, each council member receives its own Round-1 proposal alongside anonymized peer proposals and MUST:

1. Decompose every distinct peer architectural choice, data structure, error boundary, and complexity claim into a `[VERIFIED]` / `[DISPUTED]` / `[MISSING]` / `[UNPROVEN]` table.
2. Construct at least 2 concrete breaking inputs or concurrency interleavings (`Devil's Advocate`).
3. **Concede own flaws:** If a peer proposal exposes a bug, race condition, or missed boundary in the agent's own Round-1 proposal, explicitly mark its own claim `[DISPUTED]` and adopt the superior mechanism on technical merit.

## 3. Round-3 Chair Adjudication Rules (No Naive Majority Vote)

Two models can share the same misconception while one model identifies a genuine edge case. The Council Chair MUST:

- Adjudicate strictly on **proof, symbol-level evidence, and invariants** — never on a 2-vs-1 headcount.
- Reject "Frankenstein merges" that stitch incompatible abstractions together.
- Produce:
  1. **Topic-by-Topic Adjudication Matrix** (`[ACCEPTED]` vs `[REJECTED]` with concrete proof).
  2. **Final Verified Code** (`### FILE: relative/path`).
  3. **Targeted Adversarial Test Cases** derived from Round-2 critiques.

## 4. Contradiction Guard (Anti-Rubber-Stamp Invariant)

Reviewers occasionally write `VERDICT: APPROVE` out of politeness even after documenting `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]` defects in the body of their review.

- **Hard Rule:** Any review containing `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]` is treated as `VERDICT: REVISE` regardless of the footer verdict line, automatically triggering an engineering refinement pass.
