use crate::providers::cli::{enrich_path_env, kill_process_tree, resolve_executable};
use crate::ssh_mount::SshMountService;
use crate::workspace::{
    compute_content_diff, is_ignored_dir_name, is_sensitive_or_binary_path, sanitize_relative_path,
    scan_workspace_tree, ApplyOutcome, FileDiffResult, FileWriteRequest, StudioWorkspaceService,
};
use std::collections::BTreeSet;
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};
use uuid::Uuid;

#[derive(Debug, Clone, Default)]
pub struct GitRepoStatus {
    pub is_git_repo: bool,
    pub repo_root: PathBuf,
    pub current_branch: String,
    pub head_short_sha: String,
    pub is_dirty: bool,
}

#[derive(Debug, Clone)]
pub struct WorktreeInfo {
    pub path: PathBuf,
    pub branch: String,
    pub head_sha: String,
    pub is_main: bool,
    pub is_managed: bool,
    pub is_locked: bool,
}

impl WorktreeInfo {
    pub fn display_label(&self) -> String {
        let name = self
            .path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("workspace");
        let branch_label = if self.branch.is_empty() {
            "detached"
        } else {
            &self.branch
        };
        if self.is_main {
            format!("[MAIN] {name} ({branch_label})")
        } else {
            format!("[WORKTREE] {name} ({branch_label})")
        }
    }
}

pub struct GitWorktreeService {
    managed_base_dir: PathBuf,
}

impl GitWorktreeService {
    pub fn new(managed_base_dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(&managed_base_dir);
        Self { managed_base_dir }
    }

    pub fn managed_base_dir(&self) -> &Path {
        &self.managed_base_dir
    }

    pub fn run_git(cwd: &Path, args: &[&str], timeout_secs: u64) -> Result<String, String> {
        let git_bin = resolve_executable("git")
            .ok_or_else(|| "Git executable ('git') not found on PATH.".to_string())?;

        let backoffs = [0u64, 180, 420];
        let mut last_err = String::new();

        for (attempt, delay_ms) in backoffs.iter().enumerate() {
            if *delay_ms > 0 {
                std::thread::sleep(Duration::from_millis(*delay_ms));
            }
            match run_git_once(&git_bin, cwd, args, timeout_secs) {
                Ok(stdout) => return Ok(stdout),
                Err(err) => {
                    let lower = err.to_ascii_lowercase();
                    let is_lock_contention = lower.contains("index.lock")
                        || (lower.contains("unable to create") && lower.contains(".lock"))
                        || lower.contains("another git process seems to be running");
                    last_err = err;
                    if !is_lock_contention || attempt + 1 == backoffs.len() {
                        break;
                    }
                }
            }
        }
        Err(last_err)
    }

    pub fn inspect_repository(dir: &Path) -> GitRepoStatus {
        if !dir.is_dir() {
            return GitRepoStatus::default();
        }
        let Ok(top) = Self::run_git(dir, &["rev-parse", "--show-toplevel"], 8) else {
            return GitRepoStatus::default();
        };
        let repo_root = PathBuf::from(top.trim());
        let branch = Self::run_git(&repo_root, &["rev-parse", "--abbrev-ref", "HEAD"], 6)
            .unwrap_or_else(|_| "HEAD".to_string())
            .trim()
            .to_string();
        let sha = Self::run_git(&repo_root, &["rev-parse", "--short", "HEAD"], 6)
            .unwrap_or_default()
            .trim()
            .to_string();
        let dirty = Self::run_git(&repo_root, &["status", "--porcelain"], 8)
            .map(|s| !s.trim().is_empty())
            .unwrap_or(false);

        GitRepoStatus {
            is_git_repo: true,
            repo_root,
            current_branch: branch,
            head_short_sha: sha,
            is_dirty: dirty,
        }
    }

    pub fn list_worktrees(&self, repo_dir: &Path) -> Result<Vec<WorktreeInfo>, String> {
        let status = Self::inspect_repository(repo_dir);
        if !status.is_git_repo {
            return Ok(Vec::new());
        }
        let raw = Self::run_git(&status.repo_root, &["worktree", "list", "--porcelain"], 10)?;
        let managed_canon = fs::canonicalize(&self.managed_base_dir)
            .unwrap_or_else(|_| self.managed_base_dir.clone());

        let mut list = Vec::new();
        let mut cur_path: Option<PathBuf> = None;
        let mut cur_head = String::new();
        let mut cur_branch = String::new();
        let mut cur_locked = false;

        let flush = |path_opt: Option<PathBuf>,
                     head: &str,
                     branch: &str,
                     locked: bool,
                     out: &mut Vec<WorktreeInfo>| {
            if let Some(p) = path_opt {
                if !p.exists() {
                    return;
                }
                let p_canon = fs::canonicalize(&p).unwrap_or_else(|_| p.clone());
                let is_main = out.is_empty();
                let is_managed = !is_main && p_canon.starts_with(&managed_canon);
                out.push(WorktreeInfo {
                    path: p_canon,
                    branch: branch.strip_prefix("refs/heads/").unwrap_or(branch).to_string(),
                    head_sha: head.chars().take(8).collect(),
                    is_main,
                    is_managed,
                    is_locked: locked,
                });
            }
        };

        for line in raw.lines() {
            let trimmed = line.trim();
            if trimmed.is_empty() {
                flush(
                    cur_path.take(),
                    &cur_head,
                    &cur_branch,
                    cur_locked,
                    &mut list,
                );
                cur_head.clear();
                cur_branch.clear();
                cur_locked = false;
                continue;
            }
            if let Some(rest) = trimmed.strip_prefix("worktree ") {
                cur_path = Some(PathBuf::from(rest.trim()));
            } else if let Some(rest) = trimmed.strip_prefix("HEAD ") {
                cur_head = rest.trim().to_string();
            } else if let Some(rest) = trimmed.strip_prefix("branch ") {
                cur_branch = rest.trim().to_string();
            } else if trimmed == "detached" && cur_branch.is_empty() {
                cur_branch = "detached".to_string();
            } else if trimmed.starts_with("locked") {
                cur_locked = true;
            }
        }
        flush(
            cur_path.take(),
            &cur_head,
            &cur_branch,
            cur_locked,
            &mut list,
        );
        Ok(list)
    }

    pub fn create_worktree(
        &self,
        repo_dir: &Path,
        task_name: &str,
        base_ref: Option<&str>,
    ) -> Result<WorktreeInfo, String> {
        let status = Self::inspect_repository(repo_dir);
        if !status.is_git_repo {
            return Err(format!(
                "'{}' is not inside a Git repository. Initialize Git (`git init && git commit`) to create isolated worktrees.",
                repo_dir.display()
            ));
        }

        let slug = sanitize_branch_slug(task_name);
        let short_id = &Uuid::new_v4().to_string()[..6];
        let repo_name = status
            .repo_root
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("repo");
        let wt_dir = self
            .managed_base_dir
            .join(format!("{repo_name}-{slug}-{short_id}"));
        let branch_name = format!("tri/{slug}-{short_id}");
        let base = base_ref
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("HEAD");

        let wt_str = wt_dir.to_string_lossy().to_string();
        let add_res = Self::run_git(
            &status.repo_root,
            &["worktree", "add", "-b", &branch_name, &wt_str, base],
            25,
        );
        if let Err(first_err) = add_res {
            // Self-heal stale orphaned worktree registrations and retry once
            let _ = Self::run_git(&status.repo_root, &["worktree", "prune"], 10);
            Self::run_git(
                &status.repo_root,
                &["worktree", "add", "-b", &branch_name, &wt_str, base],
                25,
            )
            .map_err(|e| format!("Failed creating Git worktree ({first_err}): {e}"))?;
        }

        let canon_wt = fs::canonicalize(&wt_dir).unwrap_or(wt_dir);
        let sha = Self::run_git(&canon_wt, &["rev-parse", "--short", "HEAD"], 6)
            .unwrap_or_default()
            .trim()
            .to_string();

        Ok(WorktreeInfo {
            path: canon_wt,
            branch: branch_name,
            head_sha: sha,
            is_main: false,
            is_managed: true,
            is_locked: false,
        })
    }

    pub fn remove_worktree(&self, repo_dir: &Path, worktree_path: &Path) -> Result<String, String> {
        let status = Self::inspect_repository(repo_dir);
        if !status.is_git_repo {
            return Err("Not a Git repository.".to_string());
        }
        let main_canon =
            fs::canonicalize(&status.repo_root).unwrap_or_else(|_| status.repo_root.clone());
        let target_canon =
            fs::canonicalize(worktree_path).unwrap_or_else(|_| worktree_path.to_path_buf());
        if main_canon == target_canon {
            return Err("Refusing to remove the primary Git checkout.".to_string());
        }

        let wt_str = target_canon.to_string_lossy().to_string();
        if Self::run_git(
            &status.repo_root,
            &["worktree", "remove", "--force", &wt_str],
            20,
        )
        .is_err()
        {
            // Self-heal locked or orphaned worktree
            let _ = Self::run_git(&status.repo_root, &["worktree", "unlock", &wt_str], 8);
            if Self::run_git(
                &status.repo_root,
                &["worktree", "remove", "--force", "--force", &wt_str],
                20,
            )
            .is_err()
            {
                let managed_canon = fs::canonicalize(&self.managed_base_dir)
                    .unwrap_or_else(|_| self.managed_base_dir.clone());
                if target_canon.starts_with(&managed_canon) && target_canon.exists() {
                    let _ = fs::remove_dir_all(&target_canon);
                }
                let _ = Self::run_git(&status.repo_root, &["worktree", "prune"], 10);
            }
        }
        let _ = Self::run_git(&status.repo_root, &["worktree", "prune"], 10);
        Ok(format!("Removed worktree {}", target_canon.display()))
    }

    /// Compares all changed/new/deleted source files in `worktree_path` against `main_root`.
    pub fn collect_worktree_changes(
        &self,
        main_root: &Path,
        worktree_path: &Path,
    ) -> Result<Vec<(FileWriteRequest, FileDiffResult)>, String> {
        let main_canon = fs::canonicalize(main_root).unwrap_or_else(|_| main_root.to_path_buf());
        let wt_canon =
            fs::canonicalize(worktree_path).unwrap_or_else(|_| worktree_path.to_path_buf());
        if main_canon == wt_canon {
            return Ok(Vec::new());
        }

        let mut candidate_rels = BTreeSet::new();
        // Ask Git in the worktree for modified/added/deleted/untracked paths
        if let Ok(status_out) = Self::run_git(&wt_canon, &["status", "--porcelain", "-uall"], 12) {
            for line in status_out.lines() {
                if line.len() < 4 {
                    continue;
                }
                let raw_path = line[3..].trim();
                let target_part = raw_path.rsplit(" -> ").next().unwrap_or(raw_path).trim_matches('"');
                if let Ok(clean) = sanitize_relative_path(target_part) {
                    candidate_rels.insert(clean);
                }
            }
        }
        // Also include commits made inside the worktree branch relative to main HEAD
        if let Ok(main_head) = Self::run_git(&main_canon, &["rev-parse", "HEAD"], 8) {
            if let Ok(diff_names) = Self::run_git(
                &wt_canon,
                &["diff", "--name-only", main_head.trim()],
                12,
            ) {
                for line in diff_names.lines() {
                    if let Ok(clean) = sanitize_relative_path(line) {
                        candidate_rels.insert(clean);
                    }
                }
            }
        }

        // Fallback directory scan if neither returned anything
        if candidate_rels.is_empty() {
            for entry in scan_workspace_tree(&wt_canon, 2000) {
                if !entry.is_dir {
                    candidate_rels.insert(entry.rel_path);
                }
            }
        }

        let mut results = Vec::new();
        for rel in candidate_rels {
            if rel.split('/').any(is_ignored_dir_name) || is_sensitive_or_binary_path(&rel) {
                continue;
            }
            let main_file = main_canon.join(&rel);
            let wt_file = wt_canon.join(&rel);

            let main_text = if main_file.is_file() {
                fs::read_to_string(&main_file).ok()
            } else {
                None
            };

            if wt_file.is_file() {
                let Ok(wt_text) = fs::read_to_string(&wt_file) else {
                    continue;
                };
                let diff = compute_content_diff(&rel, main_text.as_deref(), &wt_text);
                if !diff.identical {
                    results.push((
                        FileWriteRequest {
                            file_path: rel,
                            content: wt_text,
                            delete: false,
                        },
                        diff,
                    ));
                }
            } else if let Some(old_text) = main_text {
                let diff = compute_content_diff(&rel, Some(&old_text), "");
                results.push((
                    FileWriteRequest {
                        file_path: rel,
                        content: String::new(),
                        delete: true,
                    },
                    diff,
                ));
            }
        }

        Ok(results)
    }

    pub fn apply_worktree_to_main(
        &self,
        main_root: &Path,
        worktree_path: &Path,
        ws_service: &StudioWorkspaceService,
        ssh_service: Option<&SshMountService>,
        allow_protected: bool,
    ) -> Result<ApplyOutcome, String> {
        let pairs = self.collect_worktree_changes(main_root, worktree_path)?;
        if pairs.is_empty() {
            return Ok(ApplyOutcome::default());
        }
        let reqs: Vec<FileWriteRequest> = pairs.into_iter().map(|(r, _)| r).collect();
        let label = format!(
            "Apply worktree '{}'",
            worktree_path
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or("worktree")
        );
        let hook_fn = |root: &Path, synced: &[FileWriteRequest]| -> Result<String, String> {
            if let Some(ssh) = ssh_service {
                ssh.push_changes_to_remote_if_mirrored(root, synced)
            } else {
                Ok(String::new())
            }
        };
        ws_service.apply_write_requests(main_root, &reqs, allow_protected, &label, Some(&hook_fn))
    }

    pub fn commit_and_push_branch(
        &self,
        repo_or_worktree: &Path,
        commit_message: &str,
        push_to_origin: bool,
        allow_push_to_main: bool,
    ) -> Result<String, String> {
        let status = Self::inspect_repository(repo_or_worktree);
        if !status.is_git_repo {
            return Err("Target folder is not a Git repository.".to_string());
        }
        let msg = commit_message.trim();
        if msg.is_empty() {
            return Err("Commit message is required.".to_string());
        }
        let branch = status.current_branch.trim();
        if push_to_origin
            && !allow_push_to_main
            && matches!(branch, "main" | "master" | "HEAD" | "")
        {
            return Err(format!(
                "Direct push to '{branch}' is blocked by safety guard. Switch to or create a feature worktree branch (e.g. `tri/...`) before pushing."
            ));
        }

        Self::run_git(&status.repo_root, &["add", "-A"], 15)?;
        let staged = Self::run_git(&status.repo_root, &["status", "--porcelain"], 10)?;
        if staged.trim().is_empty() {
            if !push_to_origin {
                return Ok("Working tree is already clean — nothing new to commit.".to_string());
            }
        } else {
            Self::run_git(&status.repo_root, &["commit", "-m", msg], 25)?;
        }

        let new_sha = Self::run_git(&status.repo_root, &["rev-parse", "--short", "HEAD"], 8)
            .unwrap_or_default()
            .trim()
            .to_string();

        if push_to_origin {
            Self::run_git(
                &status.repo_root,
                &["push", "-u", "origin", branch],
                60,
            )?;
            Ok(format!(
                "Committed ({new_sha}) and pushed branch '{branch}' to origin."
            ))
        } else {
            Ok(format!("Committed changes ({new_sha}) on branch '{branch}'."))
        }
    }
}

fn sanitize_branch_slug(raw: &str) -> String {
    let mut out = String::new();
    for c in raw.chars() {
        if c.is_ascii_alphanumeric() {
            out.push(c.to_ascii_lowercase());
        } else if (c == '-' || c == '_' || c.is_whitespace()) && !out.ends_with('-') {
            out.push('-');
        }
    }
    let trimmed = out.trim_matches('-');
    if trimmed.is_empty() {
        "task".to_string()
    } else {
        trimmed.chars().take(28).collect()
    }
}

fn run_git_once(
    git_bin: &str,
    cwd: &Path,
    args: &[&str],
    timeout_secs: u64,
) -> Result<String, String> {
    let mut child = Command::new(git_bin)
        .args(args)
        .current_dir(cwd)
        .env("PATH", enrich_path_env())
        .env("GIT_TERMINAL_PROMPT", "0")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("Failed spawning git: {e}"))?;

    let mut out_pipe = child.stdout.take();
    let mut err_pipe = child.stderr.take();

    let out_t = std::thread::spawn(move || {
        let mut s = String::new();
        if let Some(ref mut r) = out_pipe {
            let _ = r.read_to_string(&mut s);
        }
        s
    });
    let err_t = std::thread::spawn(move || {
        let mut s = String::new();
        if let Some(ref mut r) = err_pipe {
            let _ = r.read_to_string(&mut s);
        }
        s
    });

    let start = Instant::now();
    let deadline = Duration::from_secs(timeout_secs.max(3));
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let stdout = out_t.join().unwrap_or_default();
                let stderr = err_t.join().unwrap_or_default();
                if status.success() {
                    return Ok(stdout);
                }
                let detail = if !stderr.trim().is_empty() {
                    stderr.trim().to_string()
                } else {
                    stdout.trim().to_string()
                };
                return Err(format!(
                    "git {} failed: {}",
                    args.first().copied().unwrap_or(""),
                    detail
                ));
            }
            Ok(None) => {
                if start.elapsed() >= deadline {
                    kill_process_tree(&mut child);
                    let _ = out_t.join();
                    let _ = err_t.join();
                    return Err(format!(
                        "git {} timed out after {}s",
                        args.first().copied().unwrap_or(""),
                        timeout_secs
                    ));
                }
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(e) => return Err(format!("git wait error: {e}")),
        }
    }
}
