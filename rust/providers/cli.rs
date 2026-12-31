use crate::model::{
    ModelProgressEvent, ModelProviderType, ModelRequest, ModelResponse, ProgressKind,
};
use regex::Regex;
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

pub const CLAUDE_READONLY_ALLOWED_TOOLS: &str =
    "Read(*),Glob,Grep,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)";
pub const CLAUDE_WORKTREE_WRITE_ALLOWED_TOOLS: &str =
    "Read(*),Glob,Grep,Edit(*),Write(*),MultiEdit,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)";
pub const CLAUDE_SECRET_READ_DENY_RULES: &str =
    "Read(./.env),Read(./.env.*),Read(**/.env),Read(**/.env.*),Read(**/*.pem),Read(**/*.key),Read(**/*id_rsa*),Read(**/*id_ed25519*)";
pub const CLAUDE_DISALLOWED_WRITE_TOOLS: &str =
    "Write,Edit,NotebookEdit,Read(./.env),Read(./.env.*),Read(**/.env),Read(**/.env.*),Read(**/*.pem),Read(**/*.key),Read(**/*id_rsa*),Read(**/*id_ed25519*)";
pub const CLAUDE_SANDBOX_SETTINGS_JSON: &str =
    r#"{"permissions":{"blockReadsOutsideWorkingDirectories":true,"deny":["Read(./.env)","Read(./.env.*)","Read(**/.env)","Read(**/.env.*)","Read(**/*.pem)","Read(**/*.key)","Read(**/*id_rsa*)","Read(**/*id_ed25519*)"]}}"#;

pub const AGY_READONLY_SETTINGS_JSON: &str =
    r#"{"toolPermission":"proceed-in-sandbox","enableTerminalSandbox":true,"artifactReviewPolicy":"always-proceed","allowNonWorkspaceAccess":false,"permissions":{"deny":["write_file(*)","read_file(.env)"]}}"#;
pub const AGY_WORKTREE_WRITE_SETTINGS_JSON: &str =
    r#"{"toolPermission":"proceed-in-sandbox","enableTerminalSandbox":true,"artifactReviewPolicy":"always-proceed"}"#;

pub const MAX_SAFE_AGY_CLI_ARG_CHARS: usize = 24_000;
pub const MIN_WORKSPACE_CLI_TIMEOUT_SECONDS: u64 = 360;
pub const DEFAULT_STARTUP_ACK_TIMEOUT_SECONDS: u64 = 55;
const ACTIVITY_HEARTBEAT_WINDOW_SECONDS: u64 = 240;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CliAuthState {
    NotInstalled,
    SignedIn,
    SignedOut,
    Unknown,
}

#[derive(Debug, Clone)]
pub struct CliAuthStatus {
    pub installed: bool,
    pub resolved_path: String,
    pub state: CliAuthState,
    pub detail: String,
}

#[derive(Debug, Clone)]
pub struct CliCommandResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub timed_out: bool,
    pub cancelled: bool,
    pub launch_error: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ParsedCliOutput {
    pub content: String,
    pub thinking: String,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cached_input_tokens: u64,
    pub error_message: Option<String>,
}

static EXE_CACHE: OnceLock<Mutex<(Instant, HashMap<String, Option<String>>)>> = OnceLock::new();
static HELP_CACHE: OnceLock<Mutex<HashMap<String, String>>> = OnceLock::new();

pub fn invalidate_path_cache() {
    if let Some(lock) = EXE_CACHE.get() {
        if let Ok(mut guard) = lock.lock() {
            guard.1.clear();
        }
    }
}

pub fn canonical_cli_name(executable: &str) -> String {
    let trimmed = executable.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let name = Path::new(trimmed)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(trimmed)
        .to_ascii_lowercase();
    for suffix in [".exe", ".cmd", ".bat", ".sh"] {
        if let Some(stripped) = name.strip_suffix(suffix) {
            return stripped.to_string();
        }
    }
    name
}

pub fn candidate_bin_directories() -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    let mut seen = HashSet::new();
    let mut push_dir = |p: PathBuf| {
        if p.is_dir() && seen.insert(p.clone()) {
            dirs.push(p);
        }
    };

    if let Some(path_os) = std::env::var_os("PATH") {
        for p in std::env::split_paths(&path_os) {
            push_dir(p);
        }
    }

    if let Some(home) = dirs::home_dir() {
        for rel in [
            ".local/bin",
            "bin",
            ".npm-global/bin",
            ".cargo/bin",
            ".bun/bin",
            ".volta/bin",
            ".asdf/shims",
            ".local/share/mise/shims",
            "Library/Application Support/JetBrains/Toolbox/scripts",
        ] {
            push_dir(home.join(rel));
        }
        // Check ~/.nvm/versions/node/*/bin
        let nvm_nodes = home.join(".nvm/versions/node");
        if let Ok(entries) = fs::read_dir(nvm_nodes) {
            let mut versions: Vec<PathBuf> = entries
                .flatten()
                .map(|e| e.path().join("bin"))
                .filter(|p| p.is_dir())
                .collect();
            versions.sort();
            versions.reverse();
            for v in versions {
                push_dir(v);
            }
        }
    }

    for sys in [
        "/opt/homebrew/bin",
        "/usr/local/bin",
        "/opt/antigravity/bin",
        "/usr/bin",
        "/bin",
        "/snap/bin",
    ] {
        push_dir(PathBuf::from(sys));
    }
    dirs
}

pub fn enrich_path_env() -> String {
    let dirs = candidate_bin_directories();
    std::env::join_paths(dirs)
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|_| std::env::var("PATH").unwrap_or_default())
}

pub fn resolve_executable(executable: &str) -> Option<String> {
    let key = executable.trim();
    if key.is_empty() {
        return None;
    }
    let cache = EXE_CACHE.get_or_init(|| Mutex::new((Instant::now(), HashMap::new())));
    if let Ok(mut guard) = cache.lock() {
        if guard.0.elapsed() > Duration::from_secs(30) {
            guard.1.clear();
            guard.0 = Instant::now();
        } else if let Some(cached) = guard.1.get(key) {
            return cached.clone();
        }
    }

    let direct = Path::new(key);
    let resolved = if direct.is_absolute() || key.contains('/') || key.contains('\\') {
        if is_executable_file(direct) {
            Some(direct.to_string_lossy().to_string())
        } else {
            None
        }
    } else {
        find_in_dirs(key, &candidate_bin_directories())
    };

    if let Ok(mut guard) = cache.lock() {
        guard.1.insert(key.to_string(), resolved.clone());
    }
    resolved
}

fn find_in_dirs(bin_name: &str, dirs: &[PathBuf]) -> Option<String> {
    let exts: &[&str] = if cfg!(windows) {
        &["", ".exe", ".cmd", ".bat"]
    } else {
        &[""]
    };
    for dir in dirs {
        for ext in exts {
            let candidate = dir.join(format!("{bin_name}{ext}"));
            if is_executable_file(&candidate) {
                return Some(candidate.to_string_lossy().to_string());
            }
        }
    }
    None
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        meta.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

pub fn strip_ansi_and_control(s: &str) -> String {
    if !s.bytes().any(|b| b == 0x1B || (b < 0x20 && b != b'\n' && b != b'\r' && b != b'\t')) {
        return s.to_string();
    }
    static ANSI_RE: OnceLock<Regex> = OnceLock::new();
    let re = ANSI_RE.get_or_init(|| {
        Regex::new(r"\x1B\[[;?\d]*[ -/]*[@-~]|\x1B\][^\x07\x1B]*(?:\x07|\x1B\\)").unwrap()
    });
    let stripped = re.replace_all(s, "");
    stripped
        .chars()
        .filter(|c| !c.is_control() || matches!(*c, '\n' | '\r' | '\t'))
        .collect()
}

pub fn tokenize_args(raw: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut cur = String::new();
    let mut quote: Option<char> = None;
    let mut chars = raw.chars().peekable();
    while let Some(c) = chars.next() {
        if let Some(q) = quote {
            if c == q {
                quote = None;
            } else if c == '\\' && q == '"' {
                if let Some(next) = chars.next() {
                    cur.push(next);
                }
            } else {
                cur.push(c);
            }
        } else if c == '\'' || c == '"' {
            quote = Some(c);
        } else if c.is_whitespace() {
            if !cur.is_empty() {
                tokens.push(std::mem::take(&mut cur));
            }
        } else {
            cur.push(c);
        }
    }
    if !cur.is_empty() {
        tokens.push(cur);
    }
    tokens
}

pub fn normalize_args_for_execution(
    _provider: ModelProviderType,
    executable: &str,
    raw_args: &[String],
    selected_model_id: &str,
    authorized_dirs: &[String],
    allow_direct_edits: bool,
) -> Vec<String> {
    let canonical = canonical_cli_name(executable);
    let concrete_model = !selected_model_id.trim().is_empty()
        && !selected_model_id.trim().eq_ignore_ascii_case("auto")
        && !selected_model_id.trim().starts_with("cli:");
    let clean_dirs: Vec<String> = authorized_dirs
        .iter()
        .map(|d| d.trim().to_string())
        .filter(|d| !d.is_empty())
        .collect();

    if canonical == "claude" {
        let mut args = vec![
            "-p".to_string(),
            "--output-format".to_string(),
            "stream-json".to_string(),
            "--verbose".to_string(),
            "--setting-sources".to_string(),
            "user".to_string(),
            "--settings".to_string(),
            CLAUDE_SANDBOX_SETTINGS_JSON.to_string(),
        ];
        if allow_direct_edits {
            args.push("--allowedTools".to_string());
            args.push(CLAUDE_WORKTREE_WRITE_ALLOWED_TOOLS.to_string());
            args.push("--disallowedTools".to_string());
            args.push(CLAUDE_SECRET_READ_DENY_RULES.to_string());
        } else {
            args.push("--allowedTools".to_string());
            args.push(CLAUDE_READONLY_ALLOWED_TOOLS.to_string());
            args.push("--disallowedTools".to_string());
            args.push(CLAUDE_DISALLOWED_WRITE_TOOLS.to_string());
        }
        if concrete_model {
            args.push("--model".to_string());
            args.push(selected_model_id.trim().to_string());
        }
        for d in &clean_dirs {
            args.push("--add-dir".to_string());
            args.push(d.clone());
        }
        return args;
    }

    if canonical == "codex" {
        let sandbox_mode = if allow_direct_edits {
            "workspace-write"
        } else {
            "read-only"
        };
        let mut args = vec![
            "exec".to_string(),
            "--skip-git-repo-check".to_string(),
            "--sandbox".to_string(),
            sandbox_mode.to_string(),
        ];
        if concrete_model {
            args.push("--model".to_string());
            args.push(selected_model_id.trim().to_string());
        }
        if let Some(first_dir) = clean_dirs.first() {
            args.push("-C".to_string());
            args.push(first_dir.clone());
            for extra in &clean_dirs[1..] {
                args.push("--add-dir".to_string());
                args.push(extra.clone());
            }
        }
        args.push("-".to_string());
        return args;
    }

    if canonical == "agy" {
        let target_mode = if allow_direct_edits { "auto" } else { "plan" };
        let target_settings = if allow_direct_edits {
            AGY_WORKTREE_WRITE_SETTINGS_JSON
        } else {
            AGY_READONLY_SETTINGS_JSON
        };
        let mut args = vec![
            "--output-format".to_string(),
            "stream-json".to_string(),
            "--disable-slash-commands".to_string(),
            "--mode".to_string(),
            target_mode.to_string(),
        ];
        if !allow_direct_edits {
            args.push("--sandbox".to_string());
        }
        args.push("--settings".to_string());
        args.push(target_settings.to_string());
        if concrete_model {
            // Never pass --effort alongside --model on agy (agy slugs already encode effort tier)
            args.push("--model".to_string());
            args.push(selected_model_id.trim().to_string());
        }
        for d in &clean_dirs {
            args.push("--add-dir".to_string());
            args.push(d.clone());
        }
        args.push("-p".to_string());
        args.push("{prompt}".to_string());
        return args;
    }

    raw_args.to_vec()
}

fn get_cached_help_text(resolved_exe: &str) -> String {
    let cache = HELP_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    if let Ok(guard) = cache.lock() {
        if let Some(h) = guard.get(resolved_exe) {
            return h.clone();
        }
    }
    let cancel = AtomicBool::new(false);
    let res = run_utility_command(resolved_exe, &["--help"], 5, &cancel);
    let combined = format!("{}\n{}", res.stdout, res.stderr);
    if let Ok(mut guard) = cache.lock() {
        guard.insert(resolved_exe.to_string(), combined.clone());
    }
    combined
}

fn filter_unsupported_cli_flags(canonical: &str, resolved_exe: &str, args: &mut Vec<String>) {
    if canonical != "claude" && canonical != "agy" {
        return;
    }
    let help = get_cached_help_text(resolved_exe);
    let authoritative = help.contains("--output-format")
        || help.contains("--model")
        || help.contains("Usage:")
        || help.contains("Options:");
    if !authoritative {
        return;
    }
    if canonical == "claude" {
        if help.contains("--include-partial-messages")
            && !args.iter().any(|a| a == "--include-partial-messages")
        {
            if let Some(pos) = args.iter().position(|a| a == "--verbose") {
                args.insert(pos + 1, "--include-partial-messages".to_string());
            }
        }
        if !help.contains("--setting-sources") {
            remove_flag_with_value(args, "--setting-sources");
        }
        if !help.contains("--settings") {
            remove_flag_with_value(args, "--settings");
        }
    } else if canonical == "agy" {
        if !help.contains("--mode") {
            remove_flag_with_value(args, "--mode");
        }
        if !help.contains("--sandbox") {
            args.retain(|a| a != "--sandbox");
        }
        if !help.contains("--settings") {
            remove_flag_with_value(args, "--settings");
        }
    }
}

fn remove_flag_with_value(args: &mut Vec<String>, flag: &str) {
    let mut i = 0;
    while i < args.len() {
        if args[i] == flag {
            args.remove(i);
            if i < args.len() && !args[i].starts_with('-') {
                args.remove(i);
            }
        } else if args[i].starts_with(&format!("{flag}=")) {
            args.remove(i);
        } else {
            i += 1;
        }
    }
}

pub fn prepare_process_args_and_stdin(
    canonical: &str,
    normalized_args: &[String],
    combined_prompt: &str,
) -> (Vec<String>, Option<String>) {
    if canonical == "agy" && combined_prompt.len() > MAX_SAFE_AGY_CLI_ARG_CHARS {
        let mut stream_args = Vec::new();
        let mut i = 0;
        while i < normalized_args.len() {
            let tok = &normalized_args[i];
            if tok == "-p" || tok == "--print" || tok == "--prompt" {
                if i + 1 < normalized_args.len() && normalized_args[i + 1].contains("{prompt}") {
                    i += 2;
                    continue;
                }
                i += 1;
                continue;
            }
            if tok.contains("{prompt}") {
                i += 1;
                continue;
            }
            stream_args.push(tok.clone());
            i += 1;
        }
        if !stream_args.iter().any(|a| a == "--input-format") {
            stream_args.insert(0, "stream-json".to_string());
            stream_args.insert(0, "--input-format".to_string());
        }
        let user_ev = json!({
            "event": "user",
            "message": { "content": combined_prompt }
        });
        return (stream_args, Some(format!("{user_ev}\n")));
    }

    let mut final_args = Vec::with_capacity(normalized_args.len());
    let mut injected = false;
    for tok in normalized_args {
        if tok.contains("{prompt}") {
            final_args.push(tok.replace("{prompt}", combined_prompt));
            injected = true;
        } else {
            final_args.push(tok.clone());
        }
    }
    let stdin_payload = if injected {
        None
    } else {
        Some(combined_prompt.to_string())
    };
    (final_args, stdin_payload)
}

pub fn format_combined_prompt(req: &ModelRequest) -> String {
    let mut out = String::new();
    if !req.shared_cacheable_context.trim().is_empty() {
        out.push_str(req.shared_cacheable_context.trim());
        out.push_str("\n\n");
    }
    if !req.system_prompt.trim().is_empty() {
        out.push_str("## Role & Instructions\n\n");
        out.push_str(req.system_prompt.trim());
        out.push_str("\n\n");
    }
    if !req.history.is_empty() {
        out.push_str("## Prior Conversation Context\n\n");
        for m in &req.history {
            if !m.content.trim().is_empty() {
                out.push_str(&format!("**{}:**\n{}\n\n", m.role.to_uppercase(), m.content.trim()));
            }
        }
    }
    out.push_str(req.user_prompt.trim());
    out
}

pub fn generate_via_cli(
    provider: ModelProviderType,
    executable: &str,
    raw_args_template: &str,
    selected_model_id: &str,
    request: &ModelRequest,
    on_progress: &mut dyn FnMut(ModelProgressEvent),
    cancel: &AtomicBool,
) -> ModelResponse {
    let start = Instant::now();
    let canonical = canonical_cli_name(executable);
    let model_label = if !selected_model_id.trim().is_empty()
        && !selected_model_id.trim().eq_ignore_ascii_case("auto")
    {
        format!("cli:{canonical}/{}", selected_model_id.trim())
    } else {
        format!("cli:{canonical}")
    };

    if cancel.load(Ordering::Relaxed) {
        return ModelResponse::error(provider, &model_label, "Cancelled", 0);
    }

    let Some(resolved_exe) = resolve_executable(executable) else {
        return ModelResponse::error(
            provider,
            &model_label,
            format!(
                "CLI '{}' was not found. Install it with: {}",
                executable,
                provider.cli_install_hint()
            ),
            start.elapsed().as_millis() as u64,
        );
    };

    let valid_dirs: Vec<String> = request
        .authorized_directories
        .iter()
        .filter(|d| Path::new(d.trim()).is_dir())
        .cloned()
        .collect();
    let work_dir = if !request.working_directory.trim().is_empty()
        && Path::new(request.working_directory.trim()).is_dir()
    {
        Some(PathBuf::from(request.working_directory.trim()))
    } else {
        valid_dirs.first().map(PathBuf::from)
    };

    let mut normalized = normalize_args_for_execution(
        provider,
        executable,
        &tokenize_args(raw_args_template),
        selected_model_id,
        &valid_dirs,
        request.allow_direct_workspace_edits,
    );
    filter_unsupported_cli_flags(&canonical, &resolved_exe, &mut normalized);

    let combined_prompt = format_combined_prompt(request);
    let (final_args, stdin_payload) =
        prepare_process_args_and_stdin(&canonical, &normalized, &combined_prompt);

    on_progress(ModelProgressEvent::status(
        ProgressKind::Connected,
        format!(
            "Launching {canonical} CLI{}...",
            if request.allow_direct_workspace_edits {
                " (isolated worktree edit mode)"
            } else {
                ""
            }
        ),
        "",
        0,
    ));

    let mut cmd = Command::new(&resolved_exe);
    cmd.args(&final_args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .env("PATH", enrich_path_env())
        .env("CI", "1")
        .env("TERM", "dumb")
        .env("NO_COLOR", "1")
        .env_remove("CLAUDECODE");
    if let Some(ref wd) = work_dir {
        cmd.current_dir(wd);
    }

    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            return ModelResponse::error(
                provider,
                &model_label,
                format!("Failed to launch CLI '{resolved_exe}': {e}"),
                start.elapsed().as_millis() as u64,
            );
        }
    };

    let payload_len = stdin_payload
        .as_ref()
        .map(String::len)
        .unwrap_or(combined_prompt.len());
    if let Some(mut stdin) = child.stdin.take() {
        if let Some(payload) = stdin_payload {
            let _ = stdin.write_all(payload.as_bytes());
            let _ = stdin.flush();
        }
    }

    let delivered_at = Instant::now();
    on_progress(ModelProgressEvent::status(
        ProgressKind::Delivered,
        format!(
            "Request delivered to {canonical} ({:.1} KB) — checking response heartbeat...",
            payload_len as f64 / 1024.0
        ),
        "",
        0,
    ));

    let stdout_pipe = child.stdout.take().unwrap();
    let stderr_pipe = child.stderr.take().unwrap();

    let stdout_acc = Arc::new(Mutex::new(String::new()));
    let stderr_acc = Arc::new(Mutex::new(String::new()));
    let progress_queue: Arc<Mutex<Vec<ModelProgressEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let last_activity_ms = Arc::new(AtomicU64::new(0));
    let total_chars = Arc::new(AtomicU64::new(0));
    let acknowledged = Arc::new(AtomicBool::new(false));
    let saw_partial_deltas = Arc::new(AtomicBool::new(false));
    let emitted_agy_steps: Arc<Mutex<HashSet<i64>>> = Arc::new(Mutex::new(HashSet::new()));

    let wd_str = work_dir
        .as_ref()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();

    let out_thread = {
        let stdout_acc = Arc::clone(&stdout_acc);
        let pq = Arc::clone(&progress_queue);
        let last_act = Arc::clone(&last_activity_ms);
        let tot = Arc::clone(&total_chars);
        let ack = Arc::clone(&acknowledged);
        let partial = Arc::clone(&saw_partial_deltas);
        let agy_steps = Arc::clone(&emitted_agy_steps);
        let canonical_cl = canonical.clone();
        let wd_cl = wd_str.clone();
        std::thread::spawn(move || {
            let reader = BufReader::new(stdout_pipe);
            for line in reader.lines().map_while(Result::ok) {
                last_act.store(start.elapsed().as_millis() as u64, Ordering::Relaxed);
                let new_tot = tot.fetch_add(line.len() as u64 + 1, Ordering::Relaxed) + line.len() as u64;
                if !ack.swap(true, Ordering::Relaxed) {
                    if let Ok(mut q) = pq.lock() {
                        q.push(ModelProgressEvent::status(
                            ProgressKind::Acknowledged,
                            format!("{canonical_cl} acknowledged request (session active)"),
                            "",
                            new_tot,
                        ));
                    }
                }
                // Skip retaining massive Claude tool_result lines in the final stdout buffer
                let skip_retain = canonical_cl == "claude" && is_claude_noise_ndjson_line(&line);
                if !skip_retain {
                    if let Ok(mut buf) = stdout_acc.lock() {
                        if buf.len() < 4_000_000 {
                            buf.push_str(&line);
                            buf.push('\n');
                        }
                    }
                }
                let mut evs = Vec::new();
                observe_cli_stream_line(
                    &canonical_cl,
                    &line,
                    false,
                    &wd_cl,
                    new_tot,
                    &partial,
                    &agy_steps,
                    &mut |ev| evs.push(ev),
                );
                if !evs.is_empty() {
                    if let Ok(mut q) = pq.lock() {
                        q.extend(evs);
                    }
                }
            }
        })
    };

    let err_thread = {
        let stderr_acc = Arc::clone(&stderr_acc);
        let pq = Arc::clone(&progress_queue);
        let last_act = Arc::clone(&last_activity_ms);
        let tot = Arc::clone(&total_chars);
        let ack = Arc::clone(&acknowledged);
        let partial = Arc::clone(&saw_partial_deltas);
        let agy_steps = Arc::clone(&emitted_agy_steps);
        let canonical_cl = canonical.clone();
        let wd_cl = wd_str;
        std::thread::spawn(move || {
            let reader = BufReader::new(stderr_pipe);
            for line in reader.lines().map_while(Result::ok) {
                last_act.store(start.elapsed().as_millis() as u64, Ordering::Relaxed);
                let cur_tot = tot.load(Ordering::Relaxed);
                if !ack.swap(true, Ordering::Relaxed) {
                    if let Ok(mut q) = pq.lock() {
                        q.push(ModelProgressEvent::status(
                            ProgressKind::Acknowledged,
                            format!("{canonical_cl} acknowledged request (session active)"),
                            "",
                            cur_tot,
                        ));
                    }
                }
                if let Ok(mut buf) = stderr_acc.lock() {
                    if buf.len() < 256_000 {
                        buf.push_str(&line);
                        buf.push('\n');
                    }
                }
                let mut evs = Vec::new();
                observe_cli_stream_line(
                    &canonical_cl,
                    &line,
                    true,
                    &wd_cl,
                    cur_tot,
                    &partial,
                    &agy_steps,
                    &mut |ev| evs.push(ev),
                );
                if !evs.is_empty() {
                    if let Ok(mut q) = pq.lock() {
                        q.extend(evs);
                    }
                }
            }
        })
    };

    let base_timeout_sec = if !valid_dirs.is_empty() {
        request.timeout_seconds.max(MIN_WORKSPACE_CLI_TIMEOUT_SECONDS)
    } else {
        request.timeout_seconds.max(30)
    };
    let hard_ceiling_sec = (base_timeout_sec * 3).max(1200);
    let enforces_ack = matches!(canonical.as_str(), "claude" | "agy" | "codex");
    let startup_ack_sec = base_timeout_sec.min(DEFAULT_STARTUP_ACK_TIMEOUT_SECONDS);

    let exit_status = loop {
        // Drain queued live progress events
        if let Ok(mut q) = progress_queue.lock() {
            for ev in q.drain(..) {
                on_progress(ev);
            }
        }

        if cancel.load(Ordering::Relaxed) {
            kill_process_tree(&mut child);
            return ModelResponse::error(
                provider,
                &model_label,
                "Cancelled",
                start.elapsed().as_millis() as u64,
            );
        }

        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {}
            Err(e) => {
                kill_process_tree(&mut child);
                return ModelResponse::error(
                    provider,
                    &model_label,
                    format!("CLI wait failed: {e}"),
                    start.elapsed().as_millis() as u64,
                );
            }
        }

        if enforces_ack
            && !acknowledged.load(Ordering::Relaxed)
            && delivered_at.elapsed() > Duration::from_secs(startup_ack_sec)
        {
            kill_process_tree(&mut child);
            return ModelResponse::error(
                provider,
                &model_label,
                format!(
                    "CLI '{executable}' startup stalled (no acknowledgment within {startup_ack_sec}s after request delivery)"
                ),
                start.elapsed().as_millis() as u64,
            );
        }

        let elapsed_sec = start.elapsed().as_secs();
        let last_act_sec = last_activity_ms.load(Ordering::Relaxed) / 1000;
        let idle_sec = elapsed_sec.saturating_sub(last_act_sec);
        let past_base = elapsed_sec > base_timeout_sec;
        let recently_active = idle_sec <= ACTIVITY_HEARTBEAT_WINDOW_SECONDS;

        if (past_base && !recently_active) || elapsed_sec > hard_ceiling_sec {
            kill_process_tree(&mut child);
            let _ = out_thread.join();
            let raw_out = stdout_acc
                .lock()
                .map(|s| strip_ansi_and_control(&s))
                .unwrap_or_default();
            let partial = parse_cli_stdout(&canonical, raw_out.trim());
            if partial.content.trim().len() > 160 {
                return ModelResponse::ok(
                    provider,
                    &model_label,
                    format!(
                        "{}\n\n> *[Note: CLI reached time limit after {}s; showing partial output captured so far.]*",
                        partial.content.trim(),
                        elapsed_sec
                    ),
                    partial.thinking,
                    partial.input_tokens,
                    partial.output_tokens,
                    partial.cached_input_tokens,
                    start.elapsed().as_millis() as u64,
                );
            }
            return ModelResponse::error(
                provider,
                &model_label,
                format!("CLI '{executable}' timed out after {elapsed_sec}s"),
                start.elapsed().as_millis() as u64,
            );
        }

        std::thread::sleep(Duration::from_millis(90));
    };

    let _ = out_thread.join();
    let _ = err_thread.join();
    if let Ok(mut q) = progress_queue.lock() {
        for ev in q.drain(..) {
            on_progress(ev);
        }
    }

    let raw_out = stdout_acc
        .lock()
        .map(|s| strip_ansi_and_control(&s))
        .unwrap_or_default();
    let err_text = stderr_acc
        .lock()
        .map(|s| strip_ansi_and_control(&s))
        .unwrap_or_default();
    let parsed = parse_cli_stdout(&canonical, raw_out.trim());
    let output_text = parsed.content.trim();
    let exit_code = exit_status.code().unwrap_or(-1);

    if exit_code != 0 {
        let detail = parsed
            .error_message
            .filter(|m| !m.trim().is_empty())
            .unwrap_or_else(|| {
                extract_cli_error_detail(
                    &canonical,
                    err_text.trim(),
                    if output_text.is_empty() {
                        raw_out.trim()
                    } else {
                        output_text
                    },
                )
            });
        return ModelResponse::error(
            provider,
            &model_label,
            format!(
                "CLI '{}' exited with code {}{}",
                executable,
                exit_code,
                if detail.is_empty() {
                    String::new()
                } else {
                    format!(": {}", truncate_str(&detail, 480))
                }
            ),
            start.elapsed().as_millis() as u64,
        );
    }

    if output_text.is_empty() {
        if let Some(err_msg) = parsed.error_message.filter(|m| !m.trim().is_empty()) {
            return ModelResponse::error(
                provider,
                &model_label,
                format!("CLI '{executable}' failed: {err_msg}"),
                start.elapsed().as_millis() as u64,
            );
        }
        let detail = extract_cli_error_detail(&canonical, err_text.trim(), "");
        return ModelResponse::error(
            provider,
            &model_label,
            format!(
                "CLI '{executable}' produced no output.{}",
                if detail.is_empty() {
                    String::new()
                } else {
                    format!(" {detail}")
                }
            ),
            start.elapsed().as_millis() as u64,
        );
    }

    ModelResponse::ok(
        provider,
        &model_label,
        output_text,
        parsed.thinking,
        parsed.input_tokens,
        parsed.output_tokens,
        parsed.cached_input_tokens,
        start.elapsed().as_millis() as u64,
    )
}

fn is_claude_noise_ndjson_line(line: &str) -> bool {
    let t = line.trim();
    if !t.starts_with('{') {
        return false;
    }
    if t.contains("\"type\":\"user\"") && t.contains("\"tool_result\"") {
        return true;
    }
    t.contains("\"type\":\"stream_event\"")
        && !t.contains("\"text_delta\"")
        && !t.contains("\"thinking_delta\"")
}

pub fn observe_cli_stream_line(
    canonical: &str,
    raw_line: &str,
    is_stderr: bool,
    work_dir: &str,
    total_chars: u64,
    saw_partial_deltas: &AtomicBool,
    emitted_agy_steps: &Mutex<HashSet<i64>>,
    emit: &mut dyn FnMut(ModelProgressEvent),
) {
    let cleaned = strip_ansi_and_control(raw_line);
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return;
    }

    if !is_stderr && trimmed.starts_with('{') && trimmed.ends_with('}') {
        if canonical == "claude" && is_claude_noise_ndjson_line(trimmed) {
            return;
        }
        if let Ok(obj) = serde_json::from_str::<Value>(trimmed) {
            if canonical == "claude" && obj.get("type").is_some() {
                observe_claude_json_event(&obj, work_dir, total_chars, saw_partial_deltas, emit);
                return;
            }
            if canonical == "agy" && obj.get("event").is_some() {
                observe_agy_json_event(&obj, work_dir, total_chars, emitted_agy_steps, emit);
                return;
            }
        }
    }

    if let Some(rel) = extract_file_header(trimmed, work_dir) {
        emit(ModelProgressEvent::with_delta(
            ProgressKind::EditingFile,
            format!("Generating {rel}"),
            &rel,
            if is_stderr {
                String::new()
            } else {
                format!("{trimmed}\n")
            },
            total_chars,
        ));
        return;
    }

    if is_stderr {
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("thinking") || lower.contains("reasoning") {
            emit(ModelProgressEvent::status(
                ProgressKind::Thinking,
                truncate_str(trimmed, 110),
                "",
                total_chars,
            ));
        } else if lower.starts_with("exec ")
            || lower.starts_with("running ")
            || lower.contains("rg ")
            || lower.contains("grep ")
        {
            emit(ModelProgressEvent::status(
                ProgressKind::Searching,
                truncate_str(trimmed, 110),
                "",
                total_chars,
            ));
        }
    } else {
        emit(ModelProgressEvent::with_delta(
            ProgressKind::WritingOutput,
            "Streaming output...",
            "",
            format!("{raw_line}\n"),
            total_chars,
        ));
    }
}

fn observe_claude_json_event(
    obj: &Value,
    work_dir: &str,
    total_chars: u64,
    saw_partial_deltas: &AtomicBool,
    emit: &mut dyn FnMut(ModelProgressEvent),
) {
    let ev_type = obj.get("type").and_then(Value::as_str).unwrap_or("");
    match ev_type {
        "system" => {
            let model = obj.get("model").and_then(Value::as_str).unwrap_or("");
            let msg = if model.is_empty() {
                "Claude session initialized".to_string()
            } else {
                format!("Claude session initialized ({model})")
            };
            emit(ModelProgressEvent::status(ProgressKind::Connected, msg, "", total_chars));
        }
        "assistant" => {
            let Some(arr) = obj
                .get("message")
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            else {
                return;
            };
            for block in arr {
                let btype = block.get("type").and_then(Value::as_str).unwrap_or("");
                if btype == "thinking" {
                    let thought = block.get("thinking").and_then(Value::as_str).unwrap_or("");
                    let already = saw_partial_deltas.load(Ordering::Relaxed);
                    emit(ModelProgressEvent::with_delta(
                        ProgressKind::Thinking,
                        if thought.trim().is_empty() {
                            "Thinking...".to_string()
                        } else {
                            truncate_str(thought.lines().next().unwrap_or("Thinking..."), 110)
                        },
                        "",
                        if thought.trim().is_empty() || already {
                            String::new()
                        } else {
                            format!("[Thinking] {}\n", truncate_str(&thought.replace('\n', " "), 220))
                        },
                        total_chars,
                    ));
                } else if btype == "tool_use" {
                    let name = block.get("name").and_then(Value::as_str).unwrap_or("tool");
                    let input = block.get("input");
                    let raw_path = input
                        .and_then(|i| {
                            i.get("file_path")
                                .or_else(|| i.get("notebook_path"))
                                .or_else(|| i.get("path"))
                        })
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    let rel = relativize_progress_path(raw_path, work_dir);
                    let lower = name.to_ascii_lowercase();
                    if lower == "read" || lower == "notebookread" {
                        let label = if rel.is_empty() {
                            "Reading workspace file...".to_string()
                        } else {
                            format!("Reading {rel}")
                        };
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::ReadingFile,
                            &label,
                            &rel,
                            format!("-> {label}\n"),
                            total_chars,
                        ));
                    } else if matches!(lower.as_str(), "edit" | "multiedit" | "write" | "notebookedit") {
                        let label = if rel.is_empty() {
                            "Editing workspace file...".to_string()
                        } else {
                            format!("Editing {rel}")
                        };
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::EditingFile,
                            &label,
                            &rel,
                            format!("-> {label}\n"),
                            total_chars,
                        ));
                    } else if lower == "bash" {
                        let cmd = input
                            .and_then(|i| i.get("command"))
                            .and_then(Value::as_str)
                            .unwrap_or("shell command");
                        let label = format!("Running: {}", truncate_str(cmd, 72));
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::Searching,
                            &label,
                            "",
                            format!("-> {label}\n"),
                            total_chars,
                        ));
                    } else {
                        let pat = input
                            .and_then(|i| i.get("pattern"))
                            .and_then(Value::as_str)
                            .unwrap_or(&rel);
                        let label = if pat.is_empty() {
                            format!("Searching ({name})")
                        } else {
                            format!("Searching ({name}: {})", truncate_str(pat, 60))
                        };
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::Searching,
                            &label,
                            "",
                            format!("-> {label}\n"),
                            total_chars,
                        ));
                    }
                } else if btype == "text" {
                    let text = block.get("text").and_then(Value::as_str).unwrap_or("");
                    if !text.trim().is_empty() {
                        let already = saw_partial_deltas.load(Ordering::Relaxed);
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::WritingOutput,
                            "Writing response...",
                            "",
                            if already {
                                String::new()
                            } else {
                                format!("{}\n", text.trim_end())
                            },
                            total_chars,
                        ));
                    }
                }
            }
        }
        "stream_event" => {
            if let Some(delta) = obj
                .get("event")
                .and_then(|e| e.get("delta"))
            {
                let dtype = delta.get("type").and_then(Value::as_str).unwrap_or("");
                if dtype == "text_delta" {
                    let chunk = delta.get("text").and_then(Value::as_str).unwrap_or("");
                    if !chunk.is_empty() {
                        saw_partial_deltas.store(true, Ordering::Relaxed);
                        emit(ModelProgressEvent::with_delta(
                            ProgressKind::WritingOutput,
                            "Streaming output...",
                            "",
                            chunk,
                            total_chars,
                        ));
                    }
                } else if dtype == "thinking_delta" {
                    saw_partial_deltas.store(true, Ordering::Relaxed);
                    emit(ModelProgressEvent::status(
                        ProgressKind::Thinking,
                        "Thinking...",
                        "",
                        total_chars,
                    ));
                }
            }
        }
        _ => {}
    }
}

fn observe_agy_json_event(
    obj: &Value,
    work_dir: &str,
    total_chars: u64,
    emitted_steps: &Mutex<HashSet<i64>>,
    emit: &mut dyn FnMut(ModelProgressEvent),
) {
    let event = obj.get("event").and_then(Value::as_str).unwrap_or("");
    if event == "init" {
        let model = obj
            .get("init")
            .and_then(|i| i.get("model"))
            .and_then(Value::as_str)
            .unwrap_or("");
        let msg = if model.is_empty() {
            "Antigravity session active".to_string()
        } else {
            format!("Antigravity session active ({model})")
        };
        emit(ModelProgressEvent::status(ProgressKind::Connected, msg, "", total_chars));
        return;
    }

    if event != "step_update" {
        return;
    }
    let Some(su) = obj.get("step_update") else {
        return;
    };
    let step_type = su
        .get("step_type")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_ascii_lowercase();
    if step_type == "user_input" || step_type == "checkpoint" {
        return;
    }

    let state = su
        .get("state")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_ascii_uppercase();
    let step_idx = su.get("step_index").and_then(Value::as_i64).unwrap_or(-1);
    let delta = su
        .get("text_delta")
        .or_else(|| su.get("text"))
        .or_else(|| su.get("thought"))
        .and_then(Value::as_str)
        .unwrap_or("");

    if matches!(step_type.as_str(), "thought" | "thinking" | "reasoning") {
        let summary = if delta.trim().is_empty() {
            "Thinking...".to_string()
        } else {
            truncate_str(delta.lines().next().unwrap_or("Thinking..."), 110)
        };
        emit(ModelProgressEvent::status(ProgressKind::Thinking, summary, "", total_chars));
    } else if step_type == "tool" || step_type == "tool_call" {
        let tool_info = su.get("tool_info");
        let params = tool_info
            .and_then(|ti| ti.get("parameters"))
            .or_else(|| su.get("parameters"));

        let tool_name = su
            .get("tool_name")
            .or_else(|| tool_info.and_then(|ti| ti.get("name")))
            .or_else(|| su.get("title"))
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("workspace tool");

        let raw_path = first_non_empty(&[
            su.get("file_path").and_then(Value::as_str),
            su.get("path").and_then(Value::as_str),
            tool_info.and_then(|t| t.get("file_path")).and_then(Value::as_str),
            tool_info.and_then(|t| t.get("path")).and_then(Value::as_str),
            params.and_then(|p| p.get("AbsolutePath")).and_then(Value::as_str),
            params.and_then(|p| p.get("file_path")).and_then(Value::as_str),
            params.and_then(|p| p.get("path")).and_then(Value::as_str),
            params.and_then(|p| p.get("TargetFile")).and_then(Value::as_str),
            params.and_then(|p| p.get("FilePath")).and_then(Value::as_str),
            params.and_then(|p| p.get("DirectoryPath")).and_then(Value::as_str),
            params.and_then(|p| p.get("SearchPath")).and_then(Value::as_str),
        ]);
        let rel = relativize_progress_path(raw_path, work_dir);
        let cmd_line = first_non_empty(&[
            params.and_then(|p| p.get("CommandLine")).and_then(Value::as_str),
            params.and_then(|p| p.get("command")).and_then(Value::as_str),
            params.and_then(|p| p.get("cmd")).and_then(Value::as_str),
        ]);
        let query_pat = first_non_empty(&[
            params.and_then(|p| p.get("Query")).and_then(Value::as_str),
            params.and_then(|p| p.get("query")).and_then(Value::as_str),
            params.and_then(|p| p.get("Pattern")).and_then(Value::as_str),
            params.and_then(|p| p.get("pattern")).and_then(Value::as_str),
        ]);

        let lower = tool_name.to_ascii_lowercase();
        let (kind, msg) = if lower.contains("edit") || lower.contains("write") || lower.contains("replace") {
            (
                ProgressKind::EditingFile,
                if rel.is_empty() {
                    format!("Editing file ({tool_name})")
                } else {
                    format!("Editing {rel}")
                },
            )
        } else if lower.contains("read") || lower.contains("view") {
            (
                ProgressKind::ReadingFile,
                if rel.is_empty() {
                    format!("Reading file ({tool_name})")
                } else {
                    format!("Reading {rel}")
                },
            )
        } else if lower.contains("command") || lower == "bash" {
            (
                ProgressKind::Searching,
                if cmd_line.is_empty() {
                    tool_name.to_string()
                } else {
                    format!("Running: {}", truncate_str(&cmd_line.replace('\n', " "), 72))
                },
            )
        } else if !query_pat.is_empty() {
            (
                ProgressKind::Searching,
                format!(
                    "Searching ({tool_name}: {}{})",
                    truncate_str(query_pat, 50),
                    if rel.is_empty() {
                        String::new()
                    } else {
                        format!(" in {rel}")
                    }
                ),
            )
        } else {
            (
                ProgressKind::Searching,
                if rel.is_empty() {
                    tool_name.to_string()
                } else {
                    format!("{tool_name} {rel}")
                },
            )
        };

        let has_detail = !rel.is_empty() || !cmd_line.is_empty() || !query_pat.is_empty();
        let short_msg = truncate_str(&msg, 110);
        if state == "ACTIVE" && !has_detail {
            // Update live status badge immediately without spamming bare `-> read_file` before DONE delivers parameters
            emit(ModelProgressEvent::status(kind, short_msg, &rel, total_chars));
        } else {
            let should_log = step_idx < 0
                || emitted_steps
                    .lock()
                    .map(|mut set| set.insert(step_idx))
                    .unwrap_or(true);
            if should_log {
                emit(ModelProgressEvent::with_delta(
                    kind,
                    short_msg,
                    &rel,
                    format!("-> {msg}\n"),
                    total_chars,
                ));
            } else {
                emit(ModelProgressEvent::status(kind, short_msg, &rel, total_chars));
            }
        }
    } else if !delta.is_empty() {
        let found_file = extract_file_header(delta, work_dir).unwrap_or_default();
        emit(ModelProgressEvent::with_delta(
            ProgressKind::WritingOutput,
            if found_file.is_empty() {
                "Streaming response...".to_string()
            } else {
                format!("Generating {found_file}")
            },
            &found_file,
            delta,
            total_chars,
        ));
    }
}

fn first_non_empty<'a>(candidates: &[Option<&'a str>]) -> &'a str {
    for c in candidates.iter().flatten() {
        let t = c.trim();
        if !t.is_empty() {
            return t;
        }
    }
    ""
}

fn extract_file_header(text: &str, work_dir: &str) -> Option<String> {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"###\s*FILE:\s*([^\r\n`]+)").unwrap());
    re.captures(text)
        .and_then(|c| c.get(1))
        .map(|m| relativize_progress_path(m.as_str().trim(), work_dir))
        .filter(|s| !s.is_empty())
}

pub fn relativize_progress_path(raw_path: &str, work_dir: &str) -> String {
    let mut p = raw_path.trim();
    if p.is_empty() {
        return String::new();
    }
    if let Some(stripped) = p.strip_prefix("file://") {
        p = stripped;
    } else if let Some(stripped) = p.strip_prefix("devbox://") {
        p = stripped;
    }
    let normalized = p.replace('\\', "/");
    let mut rel = normalized.as_str();
    if !work_dir.trim().is_empty() {
        let wd = work_dir.trim().replace('\\', "/");
        let wd_clean = wd.trim_end_matches('/');
        if !wd_clean.is_empty() {
            if let Some(after) = rel.strip_prefix(&format!("{wd_clean}/")) {
                rel = after;
            }
        }
    }
    while let Some(after) = rel.strip_prefix("./") {
        rel = after;
    }
    rel.to_string()
}

pub fn parse_cli_stdout(canonical: &str, raw_stdout: &str) -> ParsedCliOutput {
    if raw_stdout.is_empty() {
        return ParsedCliOutput {
            content: String::new(),
            thinking: String::new(),
            input_tokens: 0,
            output_tokens: 0,
            cached_input_tokens: 0,
            error_message: None,
        };
    }

    if canonical == "claude" {
        return parse_claude_ndjson(raw_stdout);
    }
    if canonical == "agy" {
        return parse_agy_ndjson(raw_stdout);
    }

    ParsedCliOutput {
        content: raw_stdout.to_string(),
        thinking: String::new(),
        input_tokens: 0,
        output_tokens: 0,
        cached_input_tokens: 0,
        error_message: None,
    }
}

fn parse_claude_ndjson(raw: &str) -> ParsedCliOutput {
    let mut saw_json = false;
    let mut result_text = String::new();
    let mut assistant_text = String::new();
    let mut delta_text = String::new();
    let mut thinking = String::new();
    let mut in_toks = 0u64;
    let mut out_toks = 0u64;
    let mut cached_toks = 0u64;
    let mut err_msg: Option<String> = None;

    for line in raw.lines() {
        let t = line.trim();
        if !t.starts_with('{') || !t.ends_with('}') {
            continue;
        }
        let Ok(obj) = serde_json::from_str::<Value>(t) else {
            continue;
        };
        let Some(ev_type) = obj.get("type").and_then(Value::as_str) else {
            continue;
        };
        saw_json = true;
        match ev_type {
            "assistant" => {
                if let Some(arr) = obj
                    .get("message")
                    .and_then(|m| m.get("content"))
                    .and_then(Value::as_array)
                {
                    for b in arr {
                        let bt = b.get("type").and_then(Value::as_str).unwrap_or("");
                        if bt == "text" {
                            if let Some(txt) = b.get("text").and_then(Value::as_str) {
                                if !assistant_text.is_empty() && !assistant_text.ends_with('\n') {
                                    assistant_text.push('\n');
                                }
                                assistant_text.push_str(txt);
                            }
                        } else if bt == "thinking" {
                            if let Some(th) = b.get("thinking").and_then(Value::as_str) {
                                if !thinking.is_empty() {
                                    thinking.push('\n');
                                }
                                thinking.push_str(th);
                            }
                        }
                    }
                }
            }
            "stream_event" => {
                if let Some(delta) = obj.get("event").and_then(|e| e.get("delta")) {
                    if delta.get("type").and_then(Value::as_str) == Some("text_delta") {
                        if let Some(txt) = delta.get("text").and_then(Value::as_str) {
                            delta_text.push_str(txt);
                        }
                    }
                }
            }
            "result" => {
                let is_err = obj.get("is_error").and_then(Value::as_bool).unwrap_or(false);
                let r = obj.get("result").and_then(Value::as_str).unwrap_or("");
                if is_err {
                    err_msg = Some(r.to_string());
                } else if !r.trim().is_empty() {
                    result_text = r.to_string();
                }
                if let Some(u) = obj.get("usage") {
                    let direct = u.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
                    let create = u
                        .get("cache_creation_input_tokens")
                        .and_then(Value::as_u64)
                        .unwrap_or(0);
                    let read = u
                        .get("cache_read_input_tokens")
                        .and_then(Value::as_u64)
                        .unwrap_or(0);
                    in_toks = direct + create + read;
                    cached_toks = read;
                    out_toks = u.get("output_tokens").and_then(Value::as_u64).unwrap_or(0);
                }
            }
            _ => {}
        }
    }

    if !saw_json {
        return ParsedCliOutput {
            content: raw.to_string(),
            thinking: String::new(),
            input_tokens: 0,
            output_tokens: 0,
            cached_input_tokens: 0,
            error_message: None,
        };
    }

    let chosen = if !result_text.trim().is_empty() {
        result_text
    } else if !assistant_text.trim().is_empty() {
        assistant_text
    } else {
        delta_text
    };

    ParsedCliOutput {
        content: chosen,
        thinking,
        input_tokens: in_toks,
        output_tokens: out_toks,
        cached_input_tokens: cached_toks,
        error_message: err_msg,
    }
}

fn parse_agy_ndjson(raw: &str) -> ParsedCliOutput {
    let mut saw_agy = false;
    let mut response_steps: BTreeMap<i64, String> = BTreeMap::new();
    let mut thought_steps: BTreeMap<i64, String> = BTreeMap::new();
    let mut active_seen: HashSet<i64> = HashSet::new();
    let mut result_text = String::new();
    let mut err_msg: Option<String> = None;
    let mut in_toks = 0u64;
    let mut out_toks = 0u64;
    let mut cached_toks = 0u64;

    for line in raw.lines() {
        let t = line.trim();
        if !t.starts_with('{') || !t.ends_with('}') {
            continue;
        }
        let Ok(obj) = serde_json::from_str::<Value>(t) else {
            continue;
        };
        if let Some(ev) = obj.get("event").and_then(Value::as_str) {
            saw_agy = true;
            if ev == "step_update" {
                if let Some(su) = obj.get("step_update") {
                    let step_type = su
                        .get("step_type")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    let state = su
                        .get("state")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_ascii_uppercase();
                    let idx = su.get("step_index").and_then(Value::as_i64).unwrap_or(0);
                    let delta = su
                        .get("text_delta")
                        .or_else(|| su.get("text"))
                        .or_else(|| su.get("thought"))
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    if matches!(step_type.as_str(), "thought" | "thinking" | "reasoning") {
                        if !delta.is_empty() {
                            let entry = thought_steps.entry(idx).or_default();
                            if state == "ACTIVE" || !active_seen.contains(&idx) {
                                entry.push_str(delta);
                            }
                            if state == "ACTIVE" {
                                active_seen.insert(idx);
                            }
                        }
                    } else if !matches!(
                        step_type.as_str(),
                        "tool" | "tool_call" | "tool_result" | "user_input" | "checkpoint"
                    ) && !delta.is_empty()
                    {
                        let entry = response_steps.entry(idx).or_default();
                        if state == "ACTIVE" || !active_seen.contains(&idx) {
                            entry.push_str(delta);
                        }
                        if state == "ACTIVE" {
                            active_seen.insert(idx);
                        }
                    }
                    if let Some(u) = su.get("usage") {
                        in_toks = in_toks.max(u.get("input_tokens").and_then(Value::as_u64).unwrap_or(0));
                        out_toks = out_toks.max(u.get("output_tokens").and_then(Value::as_u64).unwrap_or(0));
                        cached_toks = cached_toks
                            .max(u.get("cache_read_tokens").and_then(Value::as_u64).unwrap_or(0));
                    }
                }
            } else if ev == "result" {
                if let Some(res) = obj.get("result") {
                    let status = res.get("status").and_then(Value::as_str).unwrap_or("");
                    if let Some(r) = res.get("response").and_then(Value::as_str) {
                        if !r.trim().is_empty() {
                            result_text = r.to_string();
                        }
                    }
                    if status.eq_ignore_ascii_case("ERROR") {
                        err_msg = res
                            .get("error")
                            .and_then(Value::as_str)
                            .map(str::to_string);
                    }
                    if let Some(u) = res.get("usage") {
                        let cached = u.get("cache_read_tokens").and_then(Value::as_u64).unwrap_or(0);
                        let direct = u.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
                        in_toks = direct + cached;
                        cached_toks = cached;
                        out_toks = u.get("output_tokens").and_then(Value::as_u64).unwrap_or(out_toks);
                    }
                }
            }
        } else if obj.get("status").is_some() || obj.get("response").is_some() {
            // Single-line --output-format json envelope
            saw_agy = true;
            if let Some(r) = obj.get("response").and_then(Value::as_str) {
                result_text = r.to_string();
            }
            if obj.get("status").and_then(Value::as_str) == Some("ERROR") {
                err_msg = obj.get("error").and_then(Value::as_str).map(str::to_string);
            }
        }
    }

    if !saw_agy {
        return ParsedCliOutput {
            content: raw.to_string(),
            thinking: String::new(),
            input_tokens: 0,
            output_tokens: 0,
            cached_input_tokens: 0,
            error_message: None,
        };
    }

    let content = if !result_text.trim().is_empty() {
        result_text
    } else {
        response_steps.into_values().collect::<Vec<_>>().join("")
    };
    let thinking = thought_steps.into_values().collect::<Vec<_>>().join("\n");

    ParsedCliOutput {
        content,
        thinking,
        input_tokens: in_toks,
        output_tokens: out_toks,
        cached_input_tokens: cached_toks,
        error_message: err_msg,
    }
}

pub fn extract_cli_error_detail(canonical: &str, stderr: &str, stdout: &str) -> String {
    let combined = format!("{stderr}\n{stdout}");
    if canonical == "codex" {
        for line in combined.lines().rev() {
            let t = line.trim();
            if t.starts_with("ERROR:") || t.contains("not available") || t.contains("unauthorized") {
                return t.to_string();
            }
        }
    }
    let meaningful: Vec<&str> = combined
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with("Warning:"))
        .collect();
    meaningful.join(" | ")
}

pub fn run_utility_command(
    resolved_exe: &str,
    args: &[&str],
    timeout_seconds: u64,
    cancel: &AtomicBool,
) -> CliCommandResult {
    let mut cmd = Command::new(resolved_exe);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .env("PATH", enrich_path_env())
        .env("CI", "1")
        .env("NO_COLOR", "1")
        .env_remove("CLAUDECODE");

    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            return CliCommandResult {
                exit_code: -1,
                stdout: String::new(),
                stderr: String::new(),
                timed_out: false,
                cancelled: false,
                launch_error: Some(e.to_string()),
            };
        }
    };

    let out_pipe = child.stdout.take().unwrap();
    let err_pipe = child.stderr.take().unwrap();
    let out_handle = std::thread::spawn(move || {
        let mut s = String::new();
        let _ = std::io::Read::read_to_string(&mut BufReader::new(out_pipe), &mut s);
        s
    });
    let err_handle = std::thread::spawn(move || {
        let mut s = String::new();
        let _ = std::io::Read::read_to_string(&mut BufReader::new(err_pipe), &mut s);
        s
    });

    let deadline = Instant::now() + Duration::from_secs(timeout_seconds.max(2));
    loop {
        if cancel.load(Ordering::Relaxed) {
            kill_process_tree(&mut child);
            return CliCommandResult {
                exit_code: -1,
                stdout: String::new(),
                stderr: String::new(),
                timed_out: false,
                cancelled: true,
                launch_error: None,
            };
        }
        if let Ok(Some(status)) = child.try_wait() {
            let stdout = out_handle.join().unwrap_or_default();
            let stderr = err_handle.join().unwrap_or_default();
            return CliCommandResult {
                exit_code: status.code().unwrap_or(-1),
                stdout,
                stderr,
                timed_out: false,
                cancelled: false,
                launch_error: None,
            };
        }
        if Instant::now() > deadline {
            kill_process_tree(&mut child);
            return CliCommandResult {
                exit_code: -1,
                stdout: String::new(),
                stderr: format!("Timed out after {timeout_seconds}s"),
                timed_out: true,
                cancelled: false,
                launch_error: None,
            };
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

pub fn check_cli_auth_status(provider: ModelProviderType, executable: &str) -> CliAuthStatus {
    let bin = if executable.trim().is_empty() {
        provider.default_cli_executable()
    } else {
        executable.trim()
    };
    let mut resolved = resolve_executable(bin);
    if let Some(ref p) = resolved {
        if !is_executable_file(Path::new(p)) {
            invalidate_path_cache();
            resolved = resolve_executable(bin);
        }
    }
    let Some(resolved_path) = resolved else {
        return CliAuthStatus {
            installed: false,
            resolved_path: String::new(),
            state: CliAuthState::NotInstalled,
            detail: format!("{bin} CLI not installed"),
        };
    };

    let canonical = canonical_cli_name(bin);
    let cancel = AtomicBool::new(false);
    let probe = |args: &[&str], first_to: u64, retry_to: u64| -> CliCommandResult {
        let first = run_utility_command(&resolved_path, args, first_to, &cancel);
        if !first.timed_out && first.launch_error.is_none() {
            return first;
        }
        invalidate_path_cache();
        std::thread::sleep(Duration::from_millis(180));
        let refreshed = resolve_executable(bin).unwrap_or_else(|| resolved_path.clone());
        run_utility_command(&refreshed, args, retry_to, &cancel)
    };

    if canonical == "claude" {
        let res = probe(&["auth", "status", "--json"], 6, 12);
        let cleaned = strip_ansi_and_control(&res.stdout);
        if let (Some(s), Some(e)) = (cleaned.find('{'), cleaned.rfind('}')) {
            if e > s {
                if let Ok(obj) = serde_json::from_str::<Value>(&cleaned[s..=e]) {
                    if obj.get("loggedIn").and_then(Value::as_bool) == Some(true) {
                        let email = obj.get("email").and_then(Value::as_str).unwrap_or("");
                        let detail = if !email.is_empty() {
                            format!("claude CLI signed in ({email})")
                        } else {
                            "claude CLI signed in".to_string()
                        };
                        return CliAuthStatus {
                            installed: true,
                            resolved_path,
                            state: CliAuthState::SignedIn,
                            detail,
                        };
                    }
                    return CliAuthStatus {
                        installed: true,
                        resolved_path,
                        state: CliAuthState::SignedOut,
                        detail: "claude CLI installed — sign in required".to_string(),
                    };
                }
            }
        }
        return CliAuthStatus {
            installed: true,
            resolved_path,
            state: CliAuthState::Unknown,
            detail: "claude CLI ready".to_string(),
        };
    }

    if canonical == "codex" {
        let res = probe(&["login", "status"], 6, 12);
        let combined = strip_ansi_and_control(&format!("{}\n{}", res.stdout, res.stderr));
        let lower = combined.to_ascii_lowercase();
        if res.exit_code == 0 && lower.contains("logged in") && !lower.contains("not logged in") {
            return CliAuthStatus {
                installed: true,
                resolved_path,
                state: CliAuthState::SignedIn,
                detail: format!(
                    "codex CLI — {}",
                    combined.lines().next().unwrap_or("signed in").trim()
                ),
            };
        }
        if res.exit_code != 0 || lower.contains("not logged in") {
            return CliAuthStatus {
                installed: true,
                resolved_path,
                state: CliAuthState::SignedOut,
                detail: "codex CLI installed — sign in required".to_string(),
            };
        }
        return CliAuthStatus {
            installed: true,
            resolved_path,
            state: CliAuthState::Unknown,
            detail: "codex CLI ready".to_string(),
        };
    }

    if canonical == "agy" {
        let res = probe(&["models"], 10, 16);
        if res.exit_code == 0 && !res.stdout.trim().is_empty() {
            return CliAuthStatus {
                installed: true,
                resolved_path,
                state: CliAuthState::SignedIn,
                detail: "Antigravity (agy) CLI signed in".to_string(),
            };
        }
        let lower = format!("{} {}", res.stderr, res.stdout).to_ascii_lowercase();
        if lower.contains("auth") || lower.contains("login") || lower.contains("sign in") {
            return CliAuthStatus {
                installed: true,
                resolved_path,
                state: CliAuthState::SignedOut,
                detail: "Antigravity (agy) installed — sign in required".to_string(),
            };
        }
        return CliAuthStatus {
            installed: true,
            resolved_path,
            state: CliAuthState::Unknown,
            detail: "Antigravity (agy) CLI ready".to_string(),
        };
    }

    CliAuthStatus {
        installed: true,
        resolved_path,
        state: CliAuthState::Unknown,
        detail: format!("{bin} CLI ready"),
    }
}

pub fn launch_cli_browser_login(provider: ModelProviderType, executable: &str) -> Result<String, String> {
    let bin = if executable.trim().is_empty() {
        provider.default_cli_executable()
    } else {
        executable.trim()
    };
    let Some(resolved) = resolve_executable(bin) else {
        return Err(format!(
            "CLI '{bin}' is not installed. {}",
            provider.cli_install_hint()
        ));
    };
    let canonical = canonical_cli_name(bin);
    let args: &[&str] = match canonical.as_str() {
        "claude" => &["auth", "login"],
        "codex" => &["login"],
        _ => {
            return Ok(
                "Run 'agy' once in Terminal and choose 'Continue with Google' to sign in.".to_string(),
            );
        }
    };
    Command::new(&resolved)
        .args(args)
        .env("PATH", enrich_path_env())
        .spawn()
        .map_err(|e| format!("Failed to launch '{bin}' login: {e}"))?;
    Ok(format!(
        "Launched '{bin}' browser sign-in. Complete login in your browser, then click Refresh."
    ))
}

pub fn kill_process_tree(child: &mut Child) {
    let pid = child.id();
    #[cfg(unix)]
    {
        let _ = Command::new("pkill")
            .args(["-KILL", "-P", &pid.to_string()])
            .status();
    }
    let _ = child.kill();
    let _ = child.wait();
}

fn truncate_str(s: &str, max_chars: usize) -> String {
    if s.chars().count() <= max_chars {
        s.to_string()
    } else {
        let mut out: String = s.chars().take(max_chars.saturating_sub(3)).collect();
        out.push_str("...");
        out
    }
}
