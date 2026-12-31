use crate::providers::cli::{enrich_path_env, kill_process_tree, resolve_executable};
use crate::storage::{restrict_owner_only_permissions, SshMountMode, SshMountProfile};
use crate::workspace::{
    ensure_no_symlink_escape, is_ignored_dir_name, is_sensitive_or_binary_path,
    sanitize_relative_path, FileWriteRequest,
};
use flate2::read::GzDecoder;
use std::collections::HashSet;
use std::fs;
use std::io::{Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tar::{Archive, Builder, EntryType, Header};
use uuid::Uuid;

const MAX_DECOMPRESSED_TAR_BYTES: u64 = 56 * 1024 * 1024;
const MAX_RAW_STDOUT_BYTES: usize = 56 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct ActiveSshMount {
    pub profile: SshMountProfile,
    pub local_mount_path: PathBuf,
    pub effective_mode: SshMountMode,
    pub mounted_at_epoch_sec: i64,
    pub files_synced: usize,
    pub status_note: String,
}

#[derive(Debug, Clone)]
pub struct RemoteDirEntry {
    pub name: String,
    pub full_path: String,
    pub is_git_repo: bool,
}

#[derive(Debug, Clone)]
pub struct RemoteBrowseResult {
    pub resolved_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<RemoteDirEntry>,
}

#[derive(Debug, Clone)]
pub struct SshCommandOutput {
    pub exit_code: i32,
    pub stdout: Vec<u8>,
    pub stderr: String,
    pub timed_out: bool,
    pub cancelled: bool,
}

struct AskpassGuard {
    script_path: PathBuf,
}

impl AskpassGuard {
    fn create() -> Result<Self, String> {
        let dir = std::env::temp_dir();
        let path = dir.join(format!("trimodel-askpass-{}.sh", Uuid::new_v4()));
        let script = "#!/bin/sh\nprintf '%s\\n' \"$TRIMODEL_SSH_SECRET\"\n";
        fs::write(&path, script.as_bytes())
            .map_err(|e| format!("Failed creating ephemeral SSH_ASKPASS helper: {e}"))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o700));
        }
        Ok(Self { script_path: path })
    }
}

impl Drop for AskpassGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.script_path);
    }
}

pub fn posix_single_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\"'\"'"))
}

pub fn remote_cd_expr(remote_path: &str) -> String {
    let p = remote_path.trim();
    if p.is_empty() || p == "~" {
        "cd ~".to_string()
    } else if let Some(rest) = p.strip_prefix("~/") {
        format!("cd ~/{}", posix_single_quote(rest))
    } else {
        format!("cd {}", posix_single_quote(p))
    }
}

fn validate_ssh_token(field: &str, val: &str) -> Result<(), String> {
    let t = val.trim();
    if t.is_empty() {
        return Ok(());
    }
    if t.starts_with('-') {
        return Err(format!("Invalid SSH {field}: must not start with '-'"));
    }
    if t.chars().any(|c| c.is_control() || c == '\0') {
        return Err(format!("Invalid SSH {field}: contains control characters"));
    }
    Ok(())
}

pub fn validate_ssh_profile(profile: &SshMountProfile) -> Result<(), String> {
    if profile.host.trim().is_empty() {
        return Err("SSH host is required (e.g. home-devops or 192.168.1.50).".to_string());
    }
    validate_ssh_token("host", &profile.host)?;
    validate_ssh_token("user", &profile.user)?;
    validate_ssh_token("jump host", &profile.jump_host)?;
    validate_ssh_token("identity file", &profile.identity_file)?;
    validate_ssh_token("known_hosts file", &profile.known_hosts_file)?;
    if profile.remote_path.contains('\0') || profile.remote_path.contains('\n') {
        return Err("Remote path contains invalid newline/NUL characters.".to_string());
    }
    Ok(())
}

pub struct SshMountService {
    mounts_base_dir: PathBuf,
    active: Mutex<Option<ActiveSshMount>>,
    ssh_executable_override: Mutex<Option<String>>,
}

impl SshMountService {
    pub fn new(mounts_base_dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(&mounts_base_dir);
        restrict_owner_only_permissions(&mounts_base_dir, true);
        Self {
            mounts_base_dir,
            active: Mutex::new(None),
            ssh_executable_override: Mutex::new(None),
        }
    }

    pub fn set_ssh_executable_override(&self, exe: Option<String>) {
        if let Ok(mut guard) = self.ssh_executable_override.lock() {
            *guard = exe;
        }
    }

    pub fn active_mount(&self) -> Option<ActiveSshMount> {
        self.active.lock().ok().and_then(|g| g.clone())
    }

    pub fn is_mounted_workspace(&self, path: &Path) -> Option<ActiveSshMount> {
        let active = self.active_mount()?;
        let active_canon = fs::canonicalize(&active.local_mount_path)
            .unwrap_or_else(|_| active.local_mount_path.clone());
        let check_canon = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        if check_canon == active_canon || check_canon.starts_with(&active_canon) {
            Some(active)
        } else {
            None
        }
    }

    fn resolve_ssh_binary(&self) -> Result<String, String> {
        if let Ok(guard) = self.ssh_executable_override.lock() {
            if let Some(ref custom) = *guard {
                return Ok(custom.clone());
            }
        }
        resolve_executable("ssh")
            .ok_or_else(|| "OpenSSH client ('ssh') not found on PATH.".to_string())
    }

    fn build_ssh_args(
        profile: &SshMountProfile,
        has_password: bool,
        bypass_multiplexer: bool,
        legacy_host_key_opt: bool,
    ) -> Vec<String> {
        let mut args = vec![
            "-T".to_string(),
            "-o".to_string(),
            "ConnectTimeout=12".to_string(),
            "-o".to_string(),
            "ServerAliveInterval=10".to_string(),
            "-o".to_string(),
            "ServerAliveCountMax=3".to_string(),
            "-o".to_string(),
            "Compression=yes".to_string(),
        ];

        if bypass_multiplexer {
            args.push("-o".to_string());
            args.push("ControlMaster=no".to_string());
            args.push("-o".to_string());
            args.push("ControlPath=none".to_string());
        }

        if has_password {
            args.push("-o".to_string());
            args.push("BatchMode=no".to_string());
            args.push("-o".to_string());
            args.push("NumberOfPasswordPrompts=1".to_string());
        } else {
            args.push("-o".to_string());
            args.push("BatchMode=yes".to_string());
        }

        let strict_val = if profile.strict_host_key_checking {
            "yes"
        } else if legacy_host_key_opt {
            "no"
        } else {
            "accept-new"
        };
        args.push("-o".to_string());
        args.push(format!("StrictHostKeyChecking={strict_val}"));

        if !profile.known_hosts_file.trim().is_empty() {
            args.push("-o".to_string());
            args.push(format!(
                "UserKnownHostsFile={}",
                profile.known_hosts_file.trim()
            ));
        }

        if profile.port > 0 && profile.port != 22 {
            args.push("-p".to_string());
            args.push(profile.port.to_string());
        }

        if !profile.identity_file.trim().is_empty() {
            args.push("-i".to_string());
            args.push(expand_tilde(profile.identity_file.trim()));
        }

        if !profile.jump_host.trim().is_empty() {
            args.push("-J".to_string());
            args.push(profile.jump_host.trim().to_string());
        }

        args.push("--".to_string());
        args.push(profile.user_at_host());
        args
    }

    fn run_ssh_raw(
        &self,
        profile: &SshMountProfile,
        password: &str,
        remote_command: &str,
        stdin_payload: Option<&[u8]>,
        idle_stall_secs: u64,
        hard_ceiling_secs: u64,
        bypass_multiplexer: bool,
        legacy_host_key_opt: bool,
        mut on_progress: Option<&mut dyn FnMut(&str)>,
        cancel: &AtomicBool,
    ) -> Result<SshCommandOutput, String> {
        validate_ssh_profile(profile)?;
        if cancel.load(Ordering::Relaxed) {
            return Ok(SshCommandOutput {
                exit_code: -1,
                stdout: Vec::new(),
                stderr: "Operation cancelled".to_string(),
                timed_out: false,
                cancelled: true,
            });
        }

        let ssh_bin = self.resolve_ssh_binary()?;
        let has_pw = !password.is_empty();
        let askpass = if has_pw {
            Some(AskpassGuard::create()?)
        } else {
            None
        };

        let mut args = Self::build_ssh_args(
            profile,
            has_pw,
            bypass_multiplexer,
            legacy_host_key_opt,
        );
        args.push(remote_command.to_string());

        let mut cmd = Command::new(&ssh_bin);
        cmd.args(&args)
            .env("PATH", enrich_path_env())
            .env("LC_ALL", "C")
            .stdin(if stdin_payload.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        if let Some(ref guard) = askpass {
            cmd.env("SSH_ASKPASS", &guard.script_path)
                .env("SSH_ASKPASS_REQUIRE", "force")
                .env("DISPLAY", "trimodel:0")
                .env("TRIMODEL_SSH_SECRET", password);
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("Failed launching ssh '{}': {e}", ssh_bin))?;

        if let Some(payload) = stdin_payload {
            if let Some(mut child_in) = child.stdin.take() {
                let data = payload.to_vec();
                std::thread::spawn(move || {
                    let _ = child_in.write_all(&data);
                    let _ = child_in.flush();
                });
            }
        }

        let last_activity_ms = Arc::new(AtomicU64::new(0));
        let start = Instant::now();
        let bytes_read = Arc::new(AtomicU64::new(0));

        let stdout_pipe = child.stdout.take();
        let act_out = Arc::clone(&last_activity_ms);
        let bytes_out = Arc::clone(&bytes_read);
        let start_out = start;
        let out_handle = std::thread::spawn(move || {
            let mut buf = Vec::new();
            if let Some(mut r) = stdout_pipe {
                let mut chunk = [0u8; 16 * 1024];
                while let Ok(n) = r.read(&mut chunk) {
                    if n == 0 {
                        break;
                    }
                    act_out.store(start_out.elapsed().as_millis() as u64, Ordering::Relaxed);
                    if buf.len() + n <= MAX_RAW_STDOUT_BYTES {
                        buf.extend_from_slice(&chunk[..n]);
                    }
                    bytes_out.fetch_add(n as u64, Ordering::Relaxed);
                }
            }
            buf
        });

        let stderr_pipe = child.stderr.take();
        let act_err = Arc::clone(&last_activity_ms);
        let start_err = start;
        let err_handle = std::thread::spawn(move || {
            let mut s = String::new();
            if let Some(mut r) = stderr_pipe {
                let mut chunk = [0u8; 4096];
                while let Ok(n) = r.read(&mut chunk) {
                    if n == 0 {
                        break;
                    }
                    act_err.store(start_err.elapsed().as_millis() as u64, Ordering::Relaxed);
                    if s.len() < 32_768 {
                        s.push_str(&String::from_utf8_lossy(&chunk[..n]));
                    }
                }
            }
            s
        });

        let mut timed_out = false;
        let mut cancelled = false;
        let mut last_reported_kb = 0u64;
        let exit_code;

        loop {
            if cancel.load(Ordering::Relaxed) {
                cancelled = true;
                kill_process_tree(&mut child);
                exit_code = -1;
                break;
            }

            match child.try_wait() {
                Ok(Some(status)) => {
                    exit_code = status.code().unwrap_or(-1);
                    break;
                }
                Ok(None) => {}
                Err(_) => {
                    exit_code = -1;
                    break;
                }
            }

            let elapsed_ms = start.elapsed().as_millis() as u64;
            let last_ms = last_activity_ms.load(Ordering::Relaxed);
            let idle_secs = elapsed_ms.saturating_sub(last_ms) / 1000;
            if elapsed_ms / 1000 >= hard_ceiling_secs || idle_secs >= idle_stall_secs {
                timed_out = true;
                kill_process_tree(&mut child);
                exit_code = -1;
                break;
            }

            let cur_bytes = bytes_read.load(Ordering::Relaxed);
            let cur_kb = cur_bytes / 1024;
            if cur_kb >= last_reported_kb + 128 {
                last_reported_kb = cur_kb;
                if let Some(ref mut cb) = on_progress {
                    if cur_bytes >= 1024 * 1024 {
                        cb(&format!(
                            "Streaming remote archive ({:.1} MB received)...",
                            cur_bytes as f64 / (1024.0 * 1024.0)
                        ));
                    } else {
                        cb(&format!("Streaming remote archive ({cur_kb} KB received)..."));
                    }
                }
            }

            std::thread::sleep(Duration::from_millis(45));
        }

        let stdout = out_handle.join().unwrap_or_default();
        let stderr = err_handle.join().unwrap_or_default();

        Ok(SshCommandOutput {
            exit_code,
            stdout,
            stderr,
            timed_out,
            cancelled,
        })
    }

    pub fn run_ssh_with_self_healing(
        &self,
        profile: &SshMountProfile,
        password: &str,
        remote_command: &str,
        stdin_payload: Option<&[u8]>,
        idle_stall_secs: u64,
        hard_ceiling_secs: u64,
        cancel: &AtomicBool,
    ) -> Result<SshCommandOutput, String> {
        let first = self.run_ssh_raw(
            profile,
            password,
            remote_command,
            stdin_payload,
            idle_stall_secs,
            hard_ceiling_secs,
            false,
            false,
            None,
            cancel,
        )?;
        if first.cancelled || (first.exit_code == 0 && !first.timed_out) {
            return Ok(first);
        }

        let err_lower = first.stderr.to_ascii_lowercase();
        if is_permanent_ssh_auth_failure(&err_lower) {
            return Ok(first);
        }

        let legacy_hk = !profile.strict_host_key_checking
            && (err_lower.contains("bad configuration option")
                || err_lower.contains("accept-new")
                || err_lower.contains("stricthostkeychecking"));
        let retry_needed = first.timed_out
            || first.exit_code == 255
            || legacy_hk
            || err_lower.contains("controlsocket")
            || err_lower.contains("mux_client")
            || err_lower.contains("broken pipe")
            || err_lower.contains("connection reset")
            || err_lower.contains("kex_exchange");

        if !retry_needed {
            return Ok(first);
        }

        std::thread::sleep(Duration::from_millis(250));
        self.run_ssh_raw(
            profile,
            password,
            remote_command,
            stdin_payload,
            idle_stall_secs.saturating_add(12),
            hard_ceiling_secs.saturating_add(25),
            true,
            legacy_hk,
            None,
            cancel,
        )
    }

    pub fn test_connection(
        &self,
        profile: &SshMountProfile,
        password: &str,
        cancel: &AtomicBool,
    ) -> Result<String, String> {
        let cd = remote_cd_expr(&profile.remote_path);
        let cmd = format!("{cd} && pwd && uname -sr");
        let out = self.run_ssh_with_self_healing(profile, password, &cmd, None, 15, 30, cancel)?;
        if out.cancelled {
            return Err("SSH test cancelled.".to_string());
        }
        if out.timed_out {
            return Err(format!(
                "SSH connection timed out connecting to {}.",
                profile.user_at_host()
            ));
        }
        if out.exit_code != 0 {
            return Err(format_ssh_error(profile, &out.stderr, out.exit_code));
        }
        let text = String::from_utf8_lossy(&out.stdout);
        let mut lines = text.lines().map(str::trim).filter(|l| !l.is_empty());
        let resolved_pwd = lines.next().unwrap_or(&profile.remote_path);
        let uname = lines.next().unwrap_or("POSIX remote");
        Ok(format!(
            "Connected to {} — {} ({})",
            profile.user_at_host(),
            resolved_pwd,
            uname
        ))
    }

    pub fn browse_remote_directories(
        &self,
        profile: &SshMountProfile,
        password: &str,
        target_path: &str,
        cancel: &AtomicBool,
    ) -> Result<RemoteBrowseResult, String> {
        let path_to_cd = if target_path.trim().is_empty() {
            &profile.remote_path
        } else {
            target_path.trim()
        };
        let cd = remote_cd_expr(path_to_cd);
        let script = format!(
            "{cd} && pwd && for d in */ .github/; do \
             [ -d \"$d\" ] || continue; \
             n=\"${{d%/}}\"; \
             [ \"$n\" = \".\" ] || [ \"$n\" = \"..\" ] && continue; \
             if [ -d \"$n/.git\" ] || [ -f \"$n/.git\" ]; then g=1; else g=0; fi; \
             printf 'DIR\\t%s\\t%s\\n' \"$g\" \"$n\"; \
             done"
        );
        let out =
            self.run_ssh_with_self_healing(profile, password, &script, None, 16, 35, cancel)?;
        if out.cancelled {
            return Err("Remote browse cancelled.".to_string());
        }
        if out.timed_out {
            return Err("Remote folder listing timed out.".to_string());
        }
        if out.exit_code != 0 {
            return Err(format_ssh_error(profile, &out.stderr, out.exit_code));
        }

        let text = String::from_utf8_lossy(&out.stdout);
        let mut lines = text.lines();
        let resolved = lines
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("/")
            .to_string();
        let parent_path = if resolved == "/" {
            None
        } else {
            match resolved.rfind('/') {
                Some(0) => Some("/".to_string()),
                Some(idx) => Some(resolved[..idx].to_string()),
                None => None,
            }
        };

        let mut entries = Vec::new();
        for line in lines {
            if let Some(rest) = line.strip_prefix("DIR\t") {
                let mut parts = rest.splitn(2, '\t');
                let git_flag = parts.next().unwrap_or("0") == "1";
                let Some(name) = parts.next().map(str::trim).filter(|n| !n.is_empty()) else {
                    continue;
                };
                let full_path = if resolved == "/" {
                    format!("/{name}")
                } else {
                    format!("{resolved}/{name}")
                };
                entries.push(RemoteDirEntry {
                    name: name.to_string(),
                    full_path,
                    is_git_repo: git_flag,
                });
            }
        }
        entries.sort_by(|a, b| {
            b.is_git_repo
                .cmp(&a.is_git_repo)
                .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
        });

        Ok(RemoteBrowseResult {
            resolved_path: resolved,
            parent_path,
            entries,
        })
    }

    pub fn mount(
        &self,
        profile: &SshMountProfile,
        password: &str,
        on_progress: &mut dyn FnMut(&str),
        cancel: &AtomicBool,
    ) -> Result<ActiveSshMount, String> {
        validate_ssh_profile(profile)?;
        let _ = self.unmount_current();

        let slug = sanitize_mount_slug(&profile.effective_label());
        let mount_dir = self.mounts_base_dir.join(slug);
        fs::create_dir_all(&mount_dir)
            .map_err(|e| format!("Failed creating local mount directory: {e}"))?;
        restrict_owner_only_permissions(&mount_dir, true);

        let want_sshfs = match profile.mount_mode {
            SshMountMode::SshfsFuse => true,
            SshMountMode::Auto => resolve_executable("sshfs").is_some(),
            SshMountMode::OpensshMirror => false,
        };

        if want_sshfs {
            on_progress("Attempting native SSHFS FUSE mount...");
            match self.try_mount_sshfs(profile, password, &mount_dir) {
                Ok(()) => {
                    let active = ActiveSshMount {
                        profile: profile.clone(),
                        local_mount_path: mount_dir,
                        effective_mode: SshMountMode::SshfsFuse,
                        mounted_at_epoch_sec: chrono::Utc::now().timestamp(),
                        files_synced: 0,
                        status_note: format!("Mounted live via SSHFS ({})", profile.display_spec()),
                    };
                    if let Ok(mut g) = self.active.lock() {
                        *g = Some(active.clone());
                    }
                    return Ok(active);
                }
                Err(e) => {
                    if profile.mount_mode == SshMountMode::SshfsFuse {
                        return Err(e);
                    }
                    on_progress(&format!(
                        "SSHFS unavailable ({e}); self-healing to OpenSSH compressed mirror..."
                    ));
                }
            }
        }

        let (count, strategy_note) =
            self.pull_remote_mirror_into(profile, password, &mount_dir, on_progress, cancel)?;
        let active = ActiveSshMount {
            profile: profile.clone(),
            local_mount_path: mount_dir,
            effective_mode: SshMountMode::OpensshMirror,
            mounted_at_epoch_sec: chrono::Utc::now().timestamp(),
            files_synced: count,
            status_note: format!(
                "Synced {} files from {} ({strategy_note})",
                count,
                profile.display_spec()
            ),
        };
        if let Ok(mut g) = self.active.lock() {
            *g = Some(active.clone());
        }
        Ok(active)
    }

    pub fn sync_from_remote(
        &self,
        password: &str,
        on_progress: &mut dyn FnMut(&str),
        cancel: &AtomicBool,
    ) -> Result<ActiveSshMount, String> {
        let current = self
            .active_mount()
            .ok_or_else(|| "No active SSH remote directory is mounted.".to_string())?;
        if current.effective_mode == SshMountMode::SshfsFuse {
            return Ok(current);
        }
        let (count, strategy_note) = self.pull_remote_mirror_into(
            &current.profile,
            password,
            &current.local_mount_path,
            on_progress,
            cancel,
        )?;
        let updated = ActiveSshMount {
            files_synced: count,
            mounted_at_epoch_sec: chrono::Utc::now().timestamp(),
            status_note: format!(
                "Re-synced {} files from {} ({strategy_note})",
                count,
                current.profile.display_spec()
            ),
            ..current
        };
        if let Ok(mut g) = self.active.lock() {
            *g = Some(updated.clone());
        }
        Ok(updated)
    }

    pub fn unmount_current(&self) -> Result<String, String> {
        let prev = {
            let mut guard = self
                .active
                .lock()
                .map_err(|_| "SSH state lock poisoned".to_string())?;
            guard.take()
        };
        let Some(active) = prev else {
            return Ok("No active SSH mount.".to_string());
        };
        if active.effective_mode == SshMountMode::SshfsFuse {
            force_unmount_fuse_dir(&active.local_mount_path);
        }
        Ok(format!("Unmounted {}", active.profile.display_spec()))
    }

    fn try_mount_sshfs(
        &self,
        profile: &SshMountProfile,
        password: &str,
        mount_dir: &Path,
    ) -> Result<(), String> {
        let sshfs_bin = resolve_executable("sshfs")
            .ok_or_else(|| "sshfs binary is not installed".to_string())?;
        force_unmount_fuse_dir(mount_dir);
        let remote_spec = format!(
            "{}:{}",
            profile.user_at_host(),
            if profile.remote_path.trim().is_empty() {
                "."
            } else {
                profile.remote_path.trim()
            }
        );

        let mut cmd = Command::new(sshfs_bin);
        cmd.arg(&remote_spec)
            .arg(mount_dir)
            .arg("-o")
            .arg("reconnect,ServerAliveInterval=10,ServerAliveCountMax=3,ConnectTimeout=12");
        if profile.port > 0 && profile.port != 22 {
            cmd.arg("-p").arg(profile.port.to_string());
        }
        if !profile.identity_file.trim().is_empty() {
            cmd.arg("-o")
                .arg(format!("IdentityFile={}", expand_tilde(&profile.identity_file)));
        }
        if !profile.jump_host.trim().is_empty() {
            cmd.arg("-o")
                .arg(format!("ProxyJump={}", profile.jump_host.trim()));
        }
        if !password.is_empty() {
            cmd.arg("-o").arg("password_stdin").stdin(Stdio::piped());
        } else {
            cmd.arg("-o").arg("BatchMode=yes").stdin(Stdio::null());
        }
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("Failed launching sshfs: {e}"))?;
        if !password.is_empty() {
            if let Some(mut sin) = child.stdin.take() {
                let _ = writeln!(sin, "{password}");
            }
        }
        let out = child
            .wait_with_output()
            .map_err(|e| format!("sshfs wait failed: {e}"))?;
        if !out.status.success() {
            return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
        }
        Ok(())
    }

    /// 3-Strategy Progressive Self-Healing Remote Mirror Sync:
    /// Strategy 1: Python 3 git-aware / pruned compressed tar.gz stream.
    /// Strategy 2: POSIX pruned `find` + `tar` + `gzip -1` with `ControlMaster=no` (never `tar -cf - .`).
    /// Strategy 3: Shallow `-maxdepth 4` source-only recovery sync.
    fn pull_remote_mirror_into(
        &self,
        profile: &SshMountProfile,
        password: &str,
        dest_dir: &Path,
        on_progress: &mut dyn FnMut(&str),
        cancel: &AtomicBool,
    ) -> Result<(usize, &'static str), String> {
        let cd = remote_cd_expr(&profile.remote_path);

        // Strategy 1: Fast Python 3 git-aware / pruned tar.gz stream
        on_progress(&format!(
            "Connecting to {} & streaming compressed workspace (Strategy 1: smart git/Python sync)...",
            profile.display_spec()
        ));
        let py_script = build_remote_python_tar_gz_command(&cd);
        let s1 = self.run_ssh_raw(
            profile,
            password,
            &py_script,
            None,
            25,
            150,
            false,
            false,
            Some(on_progress),
            cancel,
        )?;
        if s1.cancelled {
            return Err("SSH mount cancelled by user.".to_string());
        }
        if is_permanent_ssh_auth_failure(&s1.stderr.to_ascii_lowercase()) {
            return Err(format_ssh_error(profile, &s1.stderr, s1.exit_code));
        }
        if !s1.timed_out && s1.exit_code == 0 && !s1.stdout.is_empty() {
            on_progress("Extracting & verifying remote workspace files...");
            if let Ok(count) = extract_safe_tar_bytes(&s1.stdout, dest_dir) {
                return Ok((count, "smart compressed sync"));
            }
        }

        // Strategy 2: Self-healed POSIX pruned find + tar + gzip -1 with ControlMaster=no
        on_progress(
            "Self-healing SSH sync (Strategy 2: bypassing SSH mux + POSIX pruned tar.gz)...",
        );
        let posix_pruned = build_remote_posix_pruned_tar_command(&cd, None);
        let s2 = self.run_ssh_raw(
            profile,
            password,
            &posix_pruned,
            None,
            35,
            180,
            true,
            !profile.strict_host_key_checking,
            Some(on_progress),
            cancel,
        )?;
        if s2.cancelled {
            return Err("SSH mount cancelled by user.".to_string());
        }
        // GNU tar exit code 1 means "some file changed while reading" — safe if valid tar bytes arrived
        if !s2.timed_out && (s2.exit_code == 0 || s2.exit_code == 1) && !s2.stdout.is_empty() {
            on_progress("Extracting self-healed POSIX archive...");
            if let Ok(count) = extract_safe_tar_bytes(&s2.stdout, dest_dir) {
                return Ok((count, "self-healed POSIX sync"));
            }
        }

        // Strategy 3: Shallow maxdepth 4 source recovery for massive monorepos / NAS mounts
        on_progress(
            "Self-healing SSH sync (Strategy 3: shallow maxdepth-4 source recovery)...",
        );
        let shallow_cmd = build_remote_posix_pruned_tar_command(&cd, Some(4));
        let s3 = self.run_ssh_raw(
            profile,
            password,
            &shallow_cmd,
            None,
            40,
            180,
            true,
            !profile.strict_host_key_checking,
            Some(on_progress),
            cancel,
        )?;
        if s3.cancelled {
            return Err("SSH mount cancelled by user.".to_string());
        }
        if !s3.timed_out && (s3.exit_code == 0 || s3.exit_code == 1) && !s3.stdout.is_empty() {
            if let Ok(count) = extract_safe_tar_bytes(&s3.stdout, dest_dir) {
                return Ok((count, "shallow depth-4 recovery sync"));
            }
        }

        let last_err = if !s2.stderr.trim().is_empty() {
            &s2.stderr
        } else if !s1.stderr.trim().is_empty() {
            &s1.stderr
        } else {
            &s3.stderr
        };
        if s1.timed_out || s2.timed_out || s3.timed_out {
            Err(format!(
                "Remote SSH sync timed out across all 3 self-healing strategies for {}. Tip: mount a specific project subdirectory instead of a home root.",
                profile.display_spec()
            ))
        } else {
            Err(format_ssh_error(profile, last_err, s3.exit_code))
        }
    }

    pub fn push_changes_to_remote_if_mirrored(
        &self,
        workspace_root: &Path,
        requests: &[FileWriteRequest],
    ) -> Result<String, String> {
        if requests.is_empty() {
            return Ok(String::new());
        }
        let Some(active) = self.is_mounted_workspace(workspace_root) else {
            return Ok(String::new());
        };
        if active.effective_mode != SshMountMode::OpensshMirror {
            return Ok("Live SSHFS mount updated directly.".to_string());
        }

        let mount_canon = fs::canonicalize(&active.local_mount_path)
            .unwrap_or_else(|_| active.local_mount_path.clone());
        let ws_canon =
            fs::canonicalize(workspace_root).unwrap_or_else(|_| workspace_root.to_path_buf());
        let sub_prefix = ws_canon
            .strip_prefix(&mount_canon)
            .ok()
            .map(|p| p.to_string_lossy().replace('\\', "/"))
            .unwrap_or_default();

        let qualify = |rel: &str| -> Result<String, String> {
            let clean = sanitize_relative_path(rel)?;
            if sub_prefix.trim().is_empty() {
                Ok(clean)
            } else {
                sanitize_relative_path(&format!("{}/{}", sub_prefix.trim_matches('/'), clean))
            }
        };

        let mut tar_bytes = Vec::new();
        let mut write_count = 0usize;
        let mut delete_paths = Vec::new();

        {
            let mut builder = Builder::new(&mut tar_bytes);
            let now_mtime = chrono::Utc::now().timestamp().max(0) as u64;
            for req in requests {
                let remote_rel = qualify(&req.file_path)?;
                if req.delete {
                    delete_paths.push(remote_rel);
                } else {
                    let data = req.content.as_bytes();
                    let mut header = Header::new_ustar();
                    header.set_size(data.len() as u64);
                    header.set_mode(0o644);
                    header.set_mtime(now_mtime);
                    header.set_cksum();
                    builder
                        .append_data(&mut header, &remote_rel, Cursor::new(data))
                        .map_err(|e| format!("Failed building remote sync tar entry: {e}"))?;
                    write_count += 1;
                }
            }
            builder
                .finish()
                .map_err(|e| format!("Failed finalizing remote sync tar: {e}"))?;
        }

        let cd = remote_cd_expr(&active.profile.remote_path);
        let mut remote_parts = vec![cd];
        if !delete_paths.is_empty() {
            let quoted: Vec<String> = delete_paths.iter().map(|p| posix_single_quote(p)).collect();
            remote_parts.push(format!("rm -f -- {}", quoted.join(" ")));
        }
        if write_count > 0 {
            remote_parts.push("tar -xf -".to_string());
        }
        let remote_cmd = remote_parts.join(" && ");
        let payload = if write_count > 0 {
            Some(tar_bytes.as_slice())
        } else {
            None
        };

        let cancel = AtomicBool::new(false);
        let out = self.run_ssh_with_self_healing(
            &active.profile,
            "",
            &remote_cmd,
            payload,
            25,
            90,
            &cancel,
        )?;

        if out.exit_code == 0 && !out.timed_out {
            return Ok(format!(
                "Mirrored {} file update(s) to {}",
                requests.len(),
                active.profile.display_spec()
            ));
        }

        // Self-healing per-file atomic write fallback if remote tar failed
        for req in requests {
            let remote_rel = qualify(&req.file_path)?;
            let q_rel = posix_single_quote(&remote_rel);
            let single_cmd = if req.delete {
                format!(
                    "{} && rm -f -- {q_rel}",
                    remote_cd_expr(&active.profile.remote_path)
                )
            } else {
                let parent = Path::new(&remote_rel)
                    .parent()
                    .map(|p| p.to_string_lossy().replace('\\', "/"))
                    .unwrap_or_default();
                let mkdir_part = if parent.is_empty() {
                    String::new()
                } else {
                    format!("mkdir -p -- {} && ", posix_single_quote(&parent))
                };
                format!(
                    "{} && {mkdir_part}tmp=\"{remote_rel}.tri_tmp_$$\" && cat > \"$tmp\" && mv \"$tmp\" {q_rel}",
                    remote_cd_expr(&active.profile.remote_path)
                )
            };
            let step_payload = if req.delete {
                None
            } else {
                Some(req.content.as_bytes())
            };
            let step_out = self.run_ssh_with_self_healing(
                &active.profile,
                "",
                &single_cmd,
                step_payload,
                20,
                60,
                &cancel,
            )?;
            if step_out.exit_code != 0 || step_out.timed_out {
                return Err(format!(
                    "Remote SSH write-through failed for '{}': {}",
                    remote_rel,
                    step_out.stderr.trim()
                ));
            }
        }

        Ok(format!(
            "Mirrored {} file update(s) to {} (self-healed atomic write)",
            requests.len(),
            active.profile.display_spec()
        ))
    }
}

fn build_remote_python_tar_gz_command(cd_expr: &str) -> String {
    let py = r#"import os, subprocess, sys, tarfile
SKIP_DIRS = {'.git','.hg','.svn','node_modules','target','build','dist','out','.gradle','.idea','env','__pycache__','.pytest_cache','.mypy_cache','.ruff_cache','.tox','.terraform','.next','.nuxt','coverage','vendor','pods','deriveddata'}
BIN_EXT = ('.png','.jpg','.jpeg','.gif','.webp','.ico','.icns','.pdf','.zip','.tar','.gz','.tgz','.bz2','.xz','.7z','.jar','.war','.class','.so','.dylib','.dll','.exe','.bin','.o','.a','.wasm','.pyc','.sqlite','.sqlite3','.db','.mp3','.mp4','.mov','.woff','.woff2','.ttf')
MAX_FILES = 6000
MAX_SINGLE = 524288
MAX_TOTAL = 28 * 1024 * 1024
def skip_dir(d):
    dl = d.lower()
    return dl in SKIP_DIRS or dl.startswith('.venv') or dl.startswith('venv')
def skip_file(rel):
    rl = rel.lower().replace('\\','/')
    parts = rl.split('/')
    if any(skip_dir(p) for p in parts[:-1]):
        return True
    fn = parts[-1]
    if (fn == '.env' or fn.startswith('.env.')) and fn not in ('.env.example','.env.sample','.env.template','.env.dist'):
        return True
    if fn in ('secrets.json','.netrc','.npmrc','.pypirc','id_rsa','id_ed25519') or fn.endswith(('.pem','.key','.p12','.pfx','.jks')):
        return True
    return rl.endswith(BIN_EXT)
candidates = None
if os.path.exists('.git'):
    try:
        out = subprocess.check_output(['git','ls-files','-co','--exclude-standard','-z'], stderr=subprocess.DEVNULL, timeout=8)
        candidates = [p.decode('utf-8','surrogateescape') for p in out.split(b'\0') if p]
    except Exception:
        candidates = None
files = []
total = 0
if candidates is not None:
    for rel in candidates:
        if len(files) >= MAX_FILES or total >= MAX_TOTAL:
            break
        if skip_file(rel) or os.path.islink(rel) or not os.path.isfile(rel):
            continue
        try:
            sz = os.path.getsize(rel)
        except OSError:
            continue
        if sz <= MAX_SINGLE and total + sz <= MAX_TOTAL:
            files.append(rel)
            total += sz
else:
    for root, dirs, fnames in os.walk('.', topdown=True, followlinks=False):
        dirs[:] = sorted([d for d in dirs if not skip_dir(d) and not os.path.islink(os.path.join(root, d))])
        for fn in sorted(fnames):
            if len(files) >= MAX_FILES or total >= MAX_TOTAL:
                break
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, '.')
            if skip_file(rel) or os.path.islink(full) or not os.path.isfile(full):
                continue
            try:
                sz = os.path.getsize(full)
            except OSError:
                continue
            if sz <= MAX_SINGLE and total + sz <= MAX_TOTAL:
                files.append(rel)
                total += sz
with tarfile.open(fileobj=sys.stdout.buffer, mode='w|gz', compresslevel=3) as tf:
    for rel in files:
        try:
            tf.add(rel, arcname=rel, recursive=False)
        except Exception:
            pass
"#;
    format!(
        "{cd_expr} && command -v python3 >/dev/null 2>&1 && python3 -c {}",
        posix_single_quote(py)
    )
}

fn build_remote_posix_pruned_tar_command(cd_expr: &str, max_depth: Option<u32>) -> String {
    let depth_arg = max_depth
        .map(|d| format!("-maxdepth {d} "))
        .unwrap_or_default();
    format!(
        "{cd_expr} && (find . {depth_arg}\\( \
         -name .git -o -name .hg -o -name .svn -o -name node_modules -o -name target \
         -o -name build -o -name dist -o -name out -o -name .gradle -o -name .idea \
         -o -name '.venv*' -o -name 'venv*' -o -name __pycache__ -o -name .pytest_cache \
         -o -name .mypy_cache -o -name .ruff_cache -o -name .tox -o -name .terraform \
         -o -name .next -o -name .nuxt -o -name coverage -o -name vendor \
         \\) -prune -o -type f -size -512k \
         ! -name '.env' ! -name '.env.*' ! -name '*.pem' ! -name '*.key' ! -name '*.pyc' \
         ! -name '*.jar' ! -name '*.zip' ! -name '*.tar' ! -name '*.gz' ! -name '*.png' \
         ! -name '*.jpg' ! -name '*.pdf' ! -name '*.so' ! -name '*.dylib' ! -name '*.sqlite*' \
         -print | head -n 6000 | tar -cf - -T - 2>/dev/null | (gzip -1 2>/dev/null || cat))"
    )
}

pub fn extract_safe_tar_bytes(raw: &[u8], dest_dir: &Path) -> Result<usize, String> {
    if raw.is_empty() {
        return Err("Remote archive stream was empty.".to_string());
    }
    fs::create_dir_all(dest_dir)
        .map_err(|e| format!("Failed creating mirror destination: {e}"))?;

    let tar_bytes: Vec<u8> = if raw.len() >= 2 && raw[0] == 0x1F && raw[1] == 0x8B {
        let decoder = GzDecoder::new(Cursor::new(raw));
        let mut out = Vec::new();
        decoder
            .take(MAX_DECOMPRESSED_TAR_BYTES + 1)
            .read_to_end(&mut out)
            .map_err(|e| format!("Failed decompressing gzip archive: {e}"))?;
        if out.len() as u64 > MAX_DECOMPRESSED_TAR_BYTES {
            return Err("Remote archive exceeded 56 MB decompressed safety limit.".to_string());
        }
        out
    } else {
        if raw.len() as u64 > MAX_DECOMPRESSED_TAR_BYTES {
            return Err("Remote archive exceeded 56 MB safety limit.".to_string());
        }
        raw.to_vec()
    };

    let mut archive = Archive::new(Cursor::new(tar_bytes));
    let entries = archive
        .entries()
        .map_err(|e| format!("Invalid tar stream: {e}"))?;

    let mut extracted_set = HashSet::new();
    let mut count = 0usize;

    for entry_res in entries {
        let mut entry = entry_res.map_err(|e| format!("Corrupt tar entry: {e}"))?;
        let entry_type = entry.header().entry_type();
        if !matches!(entry_type, EntryType::Regular | EntryType::Continuous) {
            // Skip directories, symlinks, hardlinks, FIFOs, devices
            continue;
        }
        if entry.size() > 2 * 1024 * 1024 {
            continue;
        }
        let raw_path = entry
            .path()
            .map_err(|e| format!("Invalid tar path encoding: {e}"))?
            .to_string_lossy()
            .to_string();
        let Ok(clean_rel) = sanitize_relative_path(&raw_path) else {
            continue;
        };
        if clean_rel.split('/').any(is_ignored_dir_name) || is_sensitive_or_binary_path(&clean_rel)
        {
            continue;
        }
        let Ok(target_path) = ensure_no_symlink_escape(dest_dir, &clean_rel) else {
            continue;
        };
        if let Some(parent) = target_path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let mut content = Vec::with_capacity(entry.size() as usize);
        if entry
            .by_ref()
            .take(2 * 1024 * 1024)
            .read_to_end(&mut content)
            .is_err()
        {
            continue;
        }
        if fs::write(&target_path, &content).is_ok() {
            extracted_set.insert(clean_rel);
            count += 1;
        }
    }

    prune_stale_mirror_files(dest_dir, dest_dir, &extracted_set);
    Ok(count)
}

fn prune_stale_mirror_files(root: &Path, current: &Path, keep: &HashSet<String>) {
    let Ok(rd) = fs::read_dir(current) else {
        return;
    };
    for item in rd.flatten() {
        let name = item.file_name().to_string_lossy().to_string();
        if name == ".git" {
            continue;
        }
        let path = item.path();
        let Ok(ft) = item.file_type() else {
            continue;
        };
        if ft.is_symlink() {
            let _ = fs::remove_file(&path);
            continue;
        }
        if ft.is_dir() {
            prune_stale_mirror_files(root, &path, keep);
            let _ = fs::remove_dir(&path); // Removes only if empty
        } else if ft.is_file() {
            if let Ok(rel) = path.strip_prefix(root) {
                let rel_str = rel.to_string_lossy().replace('\\', "/");
                if !keep.contains(&rel_str) {
                    let _ = fs::remove_file(&path);
                }
            }
        }
    }
}

fn force_unmount_fuse_dir(dir: &Path) {
    if !dir.exists() {
        return;
    }
    if cfg!(target_os = "macos") {
        let _ = Command::new("umount").arg(dir).output();
        let _ = Command::new("diskutil")
            .args(["unmount", "force"])
            .arg(dir)
            .output();
    } else {
        let _ = Command::new("fusermount").args(["-u", "-z"]).arg(dir).output();
        let _ = Command::new("umount").arg("-l").arg(dir).output();
    }
}

fn sanitize_mount_slug(label: &str) -> String {
    let mut slug = String::new();
    for c in label.chars() {
        if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
            slug.push(c.to_ascii_lowercase());
        } else if !slug.ends_with('-') {
            slug.push('-');
        }
    }
    let trimmed = slug.trim_matches('-');
    if trimmed.is_empty() {
        "remote-ssh".to_string()
    } else {
        trimmed.chars().take(48).collect()
    }
}

fn expand_tilde(path: &str) -> String {
    if path == "~" {
        return dirs::home_dir()
            .unwrap_or_else(|| PathBuf::from("~"))
            .to_string_lossy()
            .to_string();
    }
    if let Some(rest) = path.strip_prefix("~/") {
        if let Some(home) = dirs::home_dir() {
            return home.join(rest).to_string_lossy().to_string();
        }
    }
    path.to_string()
}

fn is_permanent_ssh_auth_failure(stderr_lower: &str) -> bool {
    stderr_lower.contains("permission denied")
        || stderr_lower.contains("remote host identification has changed")
        || stderr_lower.contains("host key verification failed")
}

fn format_ssh_error(profile: &SshMountProfile, stderr: &str, code: i32) -> String {
    let trimmed = stderr.trim();
    if trimmed.is_empty() {
        format!(
            "SSH command failed on {} (exit code {code}). Check host, SSH key/password, and remote path '{}'.",
            profile.user_at_host(),
            profile.remote_path
        )
    } else {
        format!("SSH error ({}): {}", profile.user_at_host(), trimmed)
    }
}
