# Minimal-Diff & Blast-Radius Discipline Rules

When fixing JetBrains inspections, compiler errors, or failing tests, strictly enforce these boundaries:

## 1. Root-Cause-First Ordering

1. **Type & Contract Definitions First:** Fix broken interfaces, dataclasses/records, generics, or imports before editing call sites — downstream errors frequently vanish automatically once the upstream contract is restored.
2. **Nullability & Optionality:** In Java/Kotlin (`@Nullable` / `@NotNull`, `Optional`) and Python (`Optional[T]`, `T | None`), trace where `null`/`None` originates rather than sprinkling defensive blind `!= null` checks that mask broken invariants.
3. **Resource Lifecycle:** For unclosed stream/connection warnings, wrap in `try-with-resources` (Java), `.use {}` (Kotlin), or `with ...:` context managers (Python).

## 2. Forbidden Shortcut Anti-Patterns

- **Never silence real bugs** with `# type: ignore`, `# noqa`, `@SuppressWarnings("ALL")`, `@Suppress("UNCHECKED_CAST")`, or `@ts-expect-error` unless a third-party library stub is provably inaccurate and documented inline.
- **Never delete or weaken assertions** in existing tests solely to make the test suite turn green.
- **Never reformat untouched methods**, reorder unrelated imports, or rename public symbols when fixing a localized defect.
- **Never add new external packages** to `build.gradle.kts`, `pom.xml`, `pyproject.toml`, or `package.json` when standard library or existing project utilities solve the issue.
