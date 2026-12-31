use crate::model::{ContextAttachment, ProposedFileChange};
use crate::storage::restrict_owner_only_permissions;
use similar::TextDiff;
use std::collections::HashSet;
use std::fs;
use std::path::{Component, Path, PathBuf};
use std::sync::Mutex;

const MAX_UNDO_ENTRIES: usize = 30;
const MAX_SNAPSHOT_SINGLE_FILE_BYTES: u64 = 96 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProtectedPathDecision {
    Allowed,
    HardBlocked(String),
    RequiresConfirmation(String),
}

#[derive(Debug, Clone)]
pub struct DirectoryEntry {
    pub name: String,
    pub path: PathBuf,
    pub is_git_repo: bool,
}

#[derive(Debug, Clone)]
pub struct WorkspaceFileEntry {
    pub rel_path: String,
    pub is_dir: bool,
    pub depth: usize,
    pub size_bytes: u64,
}

#[derive(Debug, Clone)]
pub struct FileDiffResult {
    pub file_path: String,
    pub exists_before: bool,
    pub identical: bool,
    pub added_lines: usize,
    pub removed_lines: usize,
    pub unified_diff: String,
}

#[derive(Debug, Clone)]
pub struct FileWriteRequest {
    pub file_path: String,
    pub content: String,
    pub delete: bool,
}

#[derive(Debug, Clone)]
struct FileBackup {
    rel_path: String,
    existed_before: bool,
    previous_bytes: Vec<u8>,
}

#[derive(Debug, Clone)]
struct UndoSnapshot {
    label: String,
    workspace_root: PathBuf,
    backups: Vec<FileBackup>,
}

#[derive(Debug, Clone, Default)]
pub struct ApplyOutcome {
    pub applied_files: Vec<String>,
    pub skipped_identical: Vec<String>,
    pub requires_confirmation: Vec<String>,
    pub blocked_files: Vec<String>,
    pub remote_sync_note: String,
}

#[derive(Debug, Clone)]
pub struct UndoOutcome {
    pub label: String,
    pub restored_files: Vec<String>,
    pub remote_sync_note: String,
}

pub fn sanitize_relative_path(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim().replace('\\', "/");
    let stripped = trimmed
        .trim_start_matches("./")
        .trim_start_matches('/')
        .trim();
    if stripped.is_empty() {
        return Err("Empty relative file path".to_string());
    }
    if stripped.contains('\0') {
        return Err("File path contains NUL byte".to_string());
    }
    if stripped.len() >= 2 && stripped.as_bytes()[1] == b':' {
        return Err(format!("Absolute drive path rejected: {raw}"));
    }
    let mut clean_parts = Vec::new();
    for part in stripped.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." {
            return Err(format!("Parent traversal ('..') rejected in path: {raw}"));
        }
        clean_parts.push(part);
    }
    if clean_parts.is_empty() {
        return Err(format!("Invalid relative file path: {raw}"));
    }
    Ok(clean_parts.join("/"))
}

pub fn validate_workspace_root(dir: &Path) -> Result<PathBuf, String> {
    if dir.as_os_str().is_empty() {
        return Err("Workspace path is empty.".to_string());
    }
    if !dir.exists() {
        return Err(format!("Directory does not exist: {}", dir.display()));
    }
    if !dir.is_dir() {
        return Err(format!("Path is not a directory: {}", dir.display()));
    }
    let canon = fs::canonicalize(dir).unwrap_or_else(|_| dir.to_path_buf());
    let s = canon.to_string_lossy().replace('\\', "/");
    let trimmed = s.trim_end_matches('/');
    if trimmed.is_empty()
        || matches!(
            trimmed,
            "/etc"
                | "/usr"
                | "/bin"
                | "/sbin"
                | "/lib"
                | "/lib64"
                | "/var"
                | "/proc"
                | "/sys"
                | "/dev"
                | "/System"
                | "/Library"
                | "/Applications"
                | "C:"
                | "C:/Windows"
        )
    {
        return Err(format!(
            "Refusing to mount system root '{}' as an editable workspace.",
            canon.display()
        ));
    }
    if let Some(home) = dirs::home_dir() {
        let home_canon = fs::canonicalize(&home).unwrap_or(home);
        for forbidden in [".ssh", ".gnupg", ".aws"] {
            let candidate = home_canon.join(forbidden);
            if canon == candidate || canon.starts_with(&candidate) {
                return Err(format!(
                    "Refusing to open sensitive credential directory '{}' as workspace.",
                    canon.display()
                ));
            }
        }
    }
    Ok(canon)
}

pub fn is_ignored_dir_name(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    if lower.starts_with(".venv") || lower.starts_with("venv") {
        return true;
    }
    matches!(
        lower.as_str(),
        ".git"
            | ".hg"
            | ".svn"
            | "node_modules"
            | "target"
            | "build"
            | "dist"
            | "out"
            | ".gradle"
            | ".idea"
            | "env"
            | "__pycache__"
            | ".pytest_cache"
            | ".mypy_cache"
            | ".ruff_cache"
            | ".tox"
            | ".terraform"
            | ".next"
            | ".nuxt"
            | "coverage"
            | "vendor"
            | "pods"
            | "deriveddata"
    )
}

pub fn is_allowed_env_template(file_name_lower: &str) -> bool {
    matches!(
        file_name_lower,
        ".env.example" | ".env.sample" | ".env.template" | ".env.dist"
    )
}

pub fn is_sensitive_secret_path(rel_path: &str) -> bool {
    let norm = rel_path.replace('\\', "/");
    let lower = norm.to_ascii_lowercase();
    for seg in lower.split('/') {
        if seg == ".ssh" || seg == ".gnupg" || seg == ".aws" {
            return true;
        }
    }
    let file_name = lower.rsplit('/').next().unwrap_or(&lower);
    if (file_name == ".env" || file_name.starts_with(".env.")) && !is_allowed_env_template(file_name)
    {
        return true;
    }
    if matches!(
        file_name,
        "secrets.json"
            | ".netrc"
            | ".npmrc"
            | ".pypirc"
            | "credentials.json"
            | "service-account.json"
            | "id_rsa"
            | "id_ed25519"
            | "id_ecdsa"
            | "id_dsa"
    ) {
        return true;
    }
    if file_name.contains("id_rsa") || file_name.contains("id_ed25519") {
        return true;
    }
    for ext in [".pem", ".key", ".p12", ".pfx", ".jks", ".keystore"] {
        if file_name.ends_with(ext) {
            return true;
        }
    }
    false
}

pub fn is_binary_extension(rel_path: &str) -> bool {
    let lower = rel_path.to_ascii_lowercase();
    for ext in [
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico", ".icns", ".pdf", ".zip", ".tar",
        ".gz", ".tgz", ".bz2", ".xz", ".7z", ".rar", ".jar", ".war", ".class", ".so", ".dylib",
        ".dll", ".exe", ".bin", ".o", ".a", ".wasm", ".pyc", ".pyo", ".pyd", ".sqlite",
        ".sqlite3", ".db", ".mp3", ".mp4", ".mov", ".avi", ".mkv", ".wav", ".ogg", ".woff",
        ".woff2", ".ttf", ".otf", ".eot", ".DS_Store", ".ds_store",
    ] {
        if lower.ends_with(ext) {
            return true;
        }
    }
    false
}

pub fn is_sensitive_or_binary_path(rel_path: &str) -> bool {
    is_sensitive_secret_path(rel_path) || is_binary_extension(rel_path)
}

pub fn classify_target_write_path(rel_path: &str) -> ProtectedPathDecision {
    let Ok(clean) = sanitize_relative_path(rel_path) else {
        return ProtectedPathDecision::HardBlocked(format!("Invalid relative path: {rel_path}"));
    };
    let lower = clean.to_ascii_lowercase();
    if lower == ".git" || lower.starts_with(".git/") {
        return ProtectedPathDecision::HardBlocked(format!(
            "Refusing to modify Git internal path '{clean}'"
        ));
    }
    if is_sensitive_secret_path(&clean) {
        return ProtectedPathDecision::HardBlocked(format!(
            "Refusing to write secret/credential file '{clean}'"
        ));
    }
    if lower == ".mcp.json"
        || lower == ".gitmodules"
        || lower.starts_with(".github/workflows/")
        || lower.starts_with(".github/actions/")
        || lower == ".claude"
        || lower.starts_with(".claude/")
        || lower == ".idea"
        || lower.starts_with(".idea/")
        || lower == ".vscode/tasks.json"
        || lower == ".vscode/launch.json"
    {
        return ProtectedPathDecision::RequiresConfirmation(clean);
    }
    ProtectedPathDecision::Allowed
}

pub fn ensure_no_symlink_escape(workspace_root: &Path, rel_path: &str) -> Result<PathBuf, String> {
    let clean = sanitize_relative_path(rel_path)?;
    let root_meta = fs::symlink_metadata(workspace_root)
        .map_err(|e| format!("Workspace root inaccessible: {e}"))?;
    if root_meta.file_type().is_symlink() {
        return Err(format!(
            "Workspace root '{}' is a symbolic link; refusing write.",
            workspace_root.display()
        ));
    }

    let mut cur = workspace_root.to_path_buf();
    for comp in Path::new(&clean).components() {
        let Component::Normal(seg) = comp else {
            return Err(format!("Disallowed path segment in '{clean}'"));
        };
        cur.push(seg);
        if let Ok(meta) = fs::symlink_metadata(&cur) {
            if meta.file_type().is_symlink() {
                return Err(format!(
                    "Refusing to traverse or overwrite symbolic link '{}'",
                    cur.display()
                ));
            }
        }
    }
    Ok(cur)
}

pub fn browse_local_directories(
    dir: &Path,
) -> Result<(PathBuf, Option<PathBuf>, Vec<DirectoryEntry>), String> {
    let target = if dir.as_os_str().is_empty() || !dir.is_dir() {
        dirs::home_dir().unwrap_or_else(|| PathBuf::from("."))
    } else {
        dir.to_path_buf()
    };
    let canon = fs::canonicalize(&target).unwrap_or(target);
    let parent = canon.parent().map(Path::to_path_buf);

    let read_dir =
        fs::read_dir(&canon).map_err(|e| format!("Cannot list '{}': {e}", canon.display()))?;
    let mut entries = Vec::new();
    for item in read_dir.flatten() {
        let path = item.path();
        let Ok(ft) = item.file_type() else {
            continue;
        };
        if !ft.is_dir() {
            continue;
        }
        let name = item.file_name().to_string_lossy().to_string();
        if name.starts_with('.') && name != ".github" {
            continue;
        }
        let is_git_repo = path.join(".git").exists();
        entries.push(DirectoryEntry {
            name,
            path,
            is_git_repo,
        });
    }
    entries.sort_by(|a, b| {
        b.is_git_repo
            .cmp(&a.is_git_repo)
            .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
    });
    Ok((canon, parent, entries))
}

pub fn scan_workspace_tree(root: &Path, max_entries: usize) -> Vec<WorkspaceFileEntry> {
    if !root.is_dir() || max_entries == 0 {
        return Vec::new();
    }
    let mut out = Vec::new();
    scan_dir_recursive(root, root, 0, max_entries, &mut out);
    out
}

fn scan_dir_recursive(
    root: &Path,
    current: &Path,
    depth: usize,
    max_entries: usize,
    out: &mut Vec<WorkspaceFileEntry>,
) {
    if depth > 7 || out.len() >= max_entries {
        return;
    }
    let Ok(rd) = fs::read_dir(current) else {
        return;
    };
    let mut dirs = Vec::new();
    let mut files = Vec::new();
    for entry in rd.flatten() {
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        let name = entry.file_name().to_string_lossy().to_string();
        if name == ".DS_Store" {
            continue;
        }
        let path = entry.path();
        let Ok(rel) = path.strip_prefix(root) else {
            continue;
        };
        let rel_str = rel.to_string_lossy().replace('\\', "/");
        if meta.is_dir() {
            if is_ignored_dir_name(&name) {
                continue;
            }
            dirs.push((name, path, rel_str));
        } else if meta.is_file() {
            if is_sensitive_secret_path(&rel_str) {
                continue;
            }
            files.push((name, rel_str, meta.len()));
        }
    }
    dirs.sort_by(|a, b| a.0.to_ascii_lowercase().cmp(&b.0.to_ascii_lowercase()));
    files.sort_by(|a, b| a.0.to_ascii_lowercase().cmp(&b.0.to_ascii_lowercase()));

    for (_, dir_path, rel_str) in dirs {
        if out.len() >= max_entries {
            return;
        }
        out.push(WorkspaceFileEntry {
            rel_path: rel_str,
            is_dir: true,
            depth,
            size_bytes: 0,
        });
        scan_dir_recursive(root, &dir_path, depth + 1, max_entries, out);
    }
    for (_, rel_str, size_bytes) in files {
        if out.len() >= max_entries {
            return;
        }
        out.push(WorkspaceFileEntry {
            rel_path: rel_str,
            is_dir: false,
            depth,
            size_bytes,
        });
    }
}

pub fn collect_directory_snapshot(
    root: &Path,
    max_files: usize,
    max_total_chars: usize,
) -> (Vec<ContextAttachment>, String) {
    if !root.is_dir() {
        return (
            Vec::new(),
            format!("Directory '{}' is not accessible.", root.display()),
        );
    }
    let tree = scan_workspace_tree(root, max_files.saturating_mul(5).max(300));
    let mut attachments = Vec::new();
    let mut total_chars = 0usize;
    let mut skipped_large_or_bin = 0usize;

    for entry in tree {
        if entry.is_dir {
            continue;
        }
        if attachments.len() >= max_files || total_chars >= max_total_chars {
            break;
        }
        if is_sensitive_or_binary_path(&entry.rel_path)
            || entry.size_bytes > MAX_SNAPSHOT_SINGLE_FILE_BYTES
        {
            skipped_large_or_bin += 1;
            continue;
        }
        let full_path = root.join(&entry.rel_path);
        let Ok(bytes) = fs::read(&full_path) else {
            continue;
        };
        if bytes.contains(&0) {
            skipped_large_or_bin += 1;
            continue;
        }
        let Ok(mut text) = String::from_utf8(bytes) else {
            skipped_large_or_bin += 1;
            continue;
        };
        let remaining = max_total_chars.saturating_sub(total_chars);
        if text.len() > remaining {
            text = text.chars().take(remaining).collect();
        }
        total_chars += text.len();
        attachments.push(ContextAttachment::from_file(
            entry.rel_path,
            &full_path,
            text,
        ));
    }

    let summary = format!(
        "Attached {} workspace files ({:.1} KB, {} binary/large files skipped)",
        attachments.len(),
        total_chars as f64 / 1024.0,
        skipped_large_or_bin
    );
    (attachments, summary)
}

pub fn compute_content_diff(rel_path: &str, before: Option<&str>, after: &str) -> FileDiffResult {
    let before_text = before.unwrap_or("");
    let exists_before = before.is_some();
    let norm_before = normalize_newlines(before_text);
    let norm_after = normalize_newlines(after);

    if exists_before && norm_before == norm_after {
        return FileDiffResult {
            file_path: rel_path.to_string(),
            exists_before: true,
            identical: true,
            added_lines: 0,
            removed_lines: 0,
            unified_diff: format!("--- a/{rel_path}\n+++ b/{rel_path}\n(No content changes)\n"),
        };
    }

    let diff = TextDiff::from_lines(&norm_before, &norm_after);
    let mut added = 0usize;
    let mut removed = 0usize;
    for change in diff.iter_all_changes() {
        match change.tag() {
            similar::ChangeTag::Insert => added += 1,
            similar::ChangeTag::Delete => removed += 1,
            similar::ChangeTag::Equal => {}
        }
    }

    let header_old = if exists_before {
        format!("a/{rel_path}")
    } else {
        "/dev/null".to_string()
    };
    let header_new = format!("b/{rel_path}");
    let unified = diff
        .unified_diff()
        .context_radius(3)
        .header(&header_old, &header_new)
        .to_string();

    FileDiffResult {
        file_path: rel_path.to_string(),
        exists_before,
        identical: false,
        added_lines: added,
        removed_lines: removed,
        unified_diff: unified,
    }
}

pub fn preview_workspace_diff(
    workspace_root: &Path,
    change: &ProposedFileChange,
) -> Result<FileDiffResult, String> {
    let clean = sanitize_relative_path(&change.file_path)?;
    let target = ensure_no_symlink_escape(workspace_root, &clean)?;
    let before = if target.is_file() {
        Some(
            fs::read_to_string(&target)
                .map_err(|e| format!("Failed reading existing '{clean}': {e}"))?,
        )
    } else {
        None
    };
    Ok(compute_content_diff(&clean, before.as_deref(), &change.code))
}

fn normalize_newlines(s: &str) -> String {
    let mut out = s.replace("\r\n", "\n");
    if !out.is_empty() && !out.ends_with('\n') {
        out.push('\n');
    }
    out
}

pub struct StudioWorkspaceService {
    undo_stack: Mutex<Vec<UndoSnapshot>>,
}

impl Default for StudioWorkspaceService {
    fn default() -> Self {
        Self::new()
    }
}

impl StudioWorkspaceService {
    pub fn new() -> Self {
        Self {
            undo_stack: Mutex::new(Vec::new()),
        }
    }

    pub fn undo_depth(&self) -> usize {
        self.undo_stack.lock().map(|s| s.len()).unwrap_or(0)
    }

    pub fn latest_undo_label(&self) -> Option<String> {
        self.undo_stack
            .lock()
            .ok()
            .and_then(|s| s.last().map(|u| u.label.clone()))
    }

    pub fn apply_proposed_changes(
        &self,
        workspace_root: &Path,
        changes: &[ProposedFileChange],
        allow_protected: bool,
        label: &str,
        remote_hook: Option<&dyn Fn(&Path, &[FileWriteRequest]) -> Result<String, String>>,
    ) -> Result<ApplyOutcome, String> {
        let requests: Vec<FileWriteRequest> = changes
            .iter()
            .filter(|c| c.has_target_file())
            .map(|c| FileWriteRequest {
                file_path: c.file_path.clone(),
                content: c.code.clone(),
                delete: false,
            })
            .collect();
        self.apply_write_requests(workspace_root, &requests, allow_protected, label, remote_hook)
    }

    pub fn apply_write_requests(
        &self,
        workspace_root: &Path,
        requests: &[FileWriteRequest],
        allow_protected: bool,
        label: &str,
        remote_hook: Option<&dyn Fn(&Path, &[FileWriteRequest]) -> Result<String, String>>,
    ) -> Result<ApplyOutcome, String> {
        let canon_root = validate_workspace_root(workspace_root)?;
        let mut outcome = ApplyOutcome::default();
        let mut backups = Vec::new();
        let mut synced_requests = Vec::new();
        let mut seen_paths = HashSet::new();

        // Pre-check for protected paths so we don't partially apply before asking confirmation
        for req in requests {
            let clean = match sanitize_relative_path(&req.file_path) {
                Ok(c) => c,
                Err(err) => {
                    outcome.blocked_files.push(format!("{}: {err}", req.file_path));
                    continue;
                }
            };
            match classify_target_write_path(&clean) {
                ProtectedPathDecision::HardBlocked(reason) => {
                    outcome.blocked_files.push(reason);
                }
                ProtectedPathDecision::RequiresConfirmation(path) if !allow_protected => {
                    outcome.requires_confirmation.push(path);
                }
                _ => {}
            }
        }

        if !outcome.requires_confirmation.is_empty() {
            return Ok(outcome);
        }

        for req in requests {
            let Ok(clean) = sanitize_relative_path(&req.file_path) else {
                continue;
            };
            if matches!(
                classify_target_write_path(&clean),
                ProtectedPathDecision::HardBlocked(_)
            ) {
                continue;
            }
            if !seen_paths.insert(clean.clone()) {
                continue;
            }
            let target = ensure_no_symlink_escape(&canon_root, &clean)?;

            let existed_before = target.is_file();
            let previous_bytes = if existed_before {
                fs::read(&target)
                    .map_err(|e| format!("Failed reading backup of '{clean}': {e}"))?
            } else {
                Vec::new()
            };

            if req.delete {
                if !existed_before {
                    outcome.skipped_identical.push(clean);
                    continue;
                }
                fs::remove_file(&target)
                    .map_err(|e| format!("Failed deleting '{clean}': {e}"))?;
                backups.push(FileBackup {
                    rel_path: clean.clone(),
                    existed_before: true,
                    previous_bytes,
                });
                outcome.applied_files.push(format!("DELETE {clean}"));
                synced_requests.push(FileWriteRequest {
                    file_path: clean,
                    content: String::new(),
                    delete: true,
                });
                continue;
            }

            let new_bytes = req.content.as_bytes();
            if existed_before && previous_bytes == new_bytes {
                outcome.skipped_identical.push(clean);
                continue;
            }

            if let Some(parent) = target.parent() {
                fs::create_dir_all(parent)
                    .map_err(|e| format!("Failed creating parent dir for '{clean}': {e}"))?;
            }
            atomic_write_workspace_file(&target, new_bytes)
                .map_err(|e| format!("Failed writing '{clean}': {e}"))?;

            backups.push(FileBackup {
                rel_path: clean.clone(),
                existed_before,
                previous_bytes,
            });
            outcome.applied_files.push(clean.clone());
            synced_requests.push(FileWriteRequest {
                file_path: clean,
                content: req.content.clone(),
                delete: false,
            });
        }

        if !backups.is_empty() {
            if let Ok(mut stack) = self.undo_stack.lock() {
                stack.push(UndoSnapshot {
                    label: label.to_string(),
                    workspace_root: canon_root.clone(),
                    backups,
                });
                if stack.len() > MAX_UNDO_ENTRIES {
                    let drain = stack.len() - MAX_UNDO_ENTRIES;
                    stack.drain(0..drain);
                }
            }
        }

        if !synced_requests.is_empty() {
            if let Some(hook) = remote_hook {
                outcome.remote_sync_note = hook(&canon_root, &synced_requests)?;
            }
        }

        Ok(outcome)
    }

    pub fn undo_last(
        &self,
        remote_hook: Option<&dyn Fn(&Path, &[FileWriteRequest]) -> Result<String, String>>,
    ) -> Result<UndoOutcome, String> {
        let snapshot = {
            let mut stack = self
                .undo_stack
                .lock()
                .map_err(|_| "Undo stack lock poisoned".to_string())?;
            stack
                .pop()
                .ok_or_else(|| "Nothing to undo in workspace history.".to_string())?
        };

        let mut restored_files = Vec::new();
        let mut remote_requests = Vec::new();

        for backup in snapshot.backups.iter().rev() {
            let target = ensure_no_symlink_escape(&snapshot.workspace_root, &backup.rel_path)?;
            if backup.existed_before {
                if let Some(parent) = target.parent() {
                    fs::create_dir_all(parent)
                        .map_err(|e| format!("Undo mkdir failed for '{}': {e}", backup.rel_path))?;
                }
                atomic_write_workspace_file(&target, &backup.previous_bytes)
                    .map_err(|e| format!("Undo write failed for '{}': {e}", backup.rel_path))?;
                restored_files.push(backup.rel_path.clone());
                remote_requests.push(FileWriteRequest {
                    file_path: backup.rel_path.clone(),
                    content: String::from_utf8_lossy(&backup.previous_bytes).to_string(),
                    delete: false,
                });
            } else {
                if target.is_file() {
                    let _ = fs::remove_file(&target);
                }
                restored_files.push(format!("REMOVED {}", backup.rel_path));
                remote_requests.push(FileWriteRequest {
                    file_path: backup.rel_path.clone(),
                    content: String::new(),
                    delete: true,
                });
            }
        }

        let mut remote_sync_note = String::new();
        if !remote_requests.is_empty() {
            if let Some(hook) = remote_hook {
                remote_sync_note = hook(&snapshot.workspace_root, &remote_requests)?;
            }
        }

        Ok(UndoOutcome {
            label: snapshot.label,
            restored_files,
            remote_sync_note,
        })
    }
}

fn atomic_write_workspace_file(target: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let existing_perms = fs::metadata(target).ok().map(|m| m.permissions());
    let file_name = target
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("file");
    let tmp_name = format!(".{file_name}.tri_tmp_{}", std::process::id());
    let tmp_path = target.with_file_name(tmp_name);
    fs::write(&tmp_path, bytes)?;
    if let Some(perms) = existing_perms {
        let _ = fs::set_permissions(&tmp_path, perms);
    } else {
        let _ = restrict_owner_only_permissions;
    }
    fs::rename(&tmp_path, target)?;
    Ok(())
}
