# Security Policy

## Security Architecture & Guarantees

**Tri-Model AI Orchestrator** (both the JetBrains IDE plugin and the standalone **Tri-Model AI Studio** desktop application) is designed with strict security boundaries suitable for professional IDE workflows and JetBrains Marketplace security review:

1. **Secure Credential Isolation, HTTPS-Only Transport & Browser OAuth 2.0 (PKCE)**
   - **JetBrains IDE Plugin:** API keys and optional OAuth client secrets are stored strictly in **JetBrains PasswordSafe** (`SecretStorageService.java`) and are never serialized to `tri-model-orchestrator.xml` or project files.
   - **Standalone Desktop App (`Tri-Model AI Studio`):** API keys are stored in the native **OS Keychain** (macOS Keychain via `security`, Linux Secret Service via `secret-tool`, or Windows Credential Manager `PasswordVault`), migrating and deleting any legacy `~/.tri-model-orchestrator/secrets.json` file automatically; an owner-only (`0600`) local file fallback is used only on headless systems without a keyring daemon.
   - **No Redirect Header Leaks & HTTPS Enforcement:** `HttpTransport.java` disables HTTP redirects (`HttpClient.Redirect.NEVER`) so provider credentials (`x-api-key`, `x-goog-api-key`, `Authorization`) are never forwarded across redirects, and refuses non-HTTPS endpoints except on loopback (`localhost`, `127.0.0.1`, `[::1]`).
   - **Browser OAuth 2.0 + PKCE (S256):** `OAuthPkceService.java` binds its temporary callback listener strictly to `127.0.0.1`, verifies CSRF `state` in constant time (`MessageDigest.isEqual`), defaults temporary sessions to RAM-only, and never inspects browser cookies or local browser profile databases.
   - Zero telemetry, zero hidden network calls, and zero third-party analytics bundles.

2. **Safe File System Operations & Protected Configuration Paths**
   - `CodeChangeExtractor.sanitizePath()`, `CodeApplyService.applyFileChanges()`, and `StudioWorkspaceService.applyChanges()` normalize paths, reject `..` traversal, null bytes, symbolic links, `.git/` metadata, `.env*` secrets, and private keys, and refuse unclosed/truncated code fences.
   - Edits targeting sensitive project configuration or execution folders (`.claude/`, `.codex/`, `.gemini/`, `.agents/`, `.mcp.json`, `.idea/`, `.vscode/`, `.github/workflows/`) are blocked from auto-apply and require separate developer review/confirmation.
   - In the JetBrains IDE plugin, edits are reviewed in the **Code Changes** tab / **Diff Viewer** and applied inside `WriteCommandAction` (reversible via `Cmd/Ctrl+Z`). In the standalone desktop app, approved Coder edits support isolated Git worktrees and multi-batch 1-click Undo.

3. **Hardened Local CLI Execution & Untrusted Repository Isolation**
   - `CliModelClient` invokes binaries directly via `ProcessBuilder` with an explicit argument array — never via `sh -c` or `cmd /c` shell interpolation.
   - `claude -p` runs with `--setting-sources user` (blocking untrusted repository `.claude/` hooks and `.mcp.json` servers from executing code on open/audit), `blockReadsOutsideWorkingDirectories: true`, workspace-scoped `Read(*)`, and explicit `.env`/key deny rules.
   - `agy -p` enforces `--mode plan` on all read-only planning, review, council, and audit stages, and `codex exec` runs inside `-s read-only` unless executing an approved edit inside an isolated Git worktree.

4. **Local `--web` Mode Loopback & DNS-Rebinding Hardening**
   - When optional `--web` mode is started (`TriModelStudioServer.java`), the server binds to loopback, validates that `Host` and `Origin` headers are strictly `localhost` / `127.0.0.1` / `[::1]`, requires the per-session launch URL token (`?token=...`) before issuing session access, and disallows modifying `cliExecutable` or `cliArgs` over HTTP.

5. **HTML Rendering Safety**
   - `MarkdownHtmlRenderer` and `DesktopMarkdownRenderer` HTML-escape all model output before rendering in Swing `JEditorPane`.

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `1.6.x` | Yes |
| `1.5.x` | Security fixes via upgrade to `1.6.x` |
| `1.4.x` | Security fixes via upgrade to `1.6.x` |
| `1.3.x` | Security fixes via upgrade to `1.6.x` |
| `1.2.x` | Security fixes via upgrade to `1.6.x` |
| `1.1.x` | Security fixes via upgrade to `1.6.x` |
| `1.0.x` | Security fixes via upgrade to `1.6.x` |

## Reporting a Vulnerability

Please **do not** open public GitHub issues for security vulnerabilities.

Instead, report security issues privately by emailing **oabaiadze@gmail.com** with:
- A description of the vulnerability and potential impact
- Steps to reproduce or a proof of concept
- Affected plugin and PyCharm/IDE version

We aim to acknowledge reports within 72 hours and coordinate a fix and release promptly.
