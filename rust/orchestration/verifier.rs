use crate::providers::cli::{enrich_path_env, kill_process_tree, strip_ansi_and_control};
use std::io::Read;
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

const MAX_CAPTURED_TEST_BYTES: usize = 24 * 1024;

#[derive(Debug, Clone)]
pub struct TestVerificationOutcome {
    pub executed: bool,
    pub passed: bool,
    pub exit_code: i32,
    pub duration_ms: u64,
    pub summary_markdown: String,
}

pub fn run_workspace_verification_command(
    workspace_dir: &Path,
    command_str: &str,
    timeout_secs: u64,
    cancel: &AtomicBool,
) -> TestVerificationOutcome {
    let trimmed = command_str.trim();
    if trimmed.is_empty() || !workspace_dir.is_dir() {
        return TestVerificationOutcome {
            executed: false,
            passed: true,
            exit_code: 0,
            duration_ms: 0,
            summary_markdown: String::new(),
        };
    }

    let start = Instant::now();
    let mut cmd = if cfg!(windows) {
        let mut c = Command::new("cmd");
        c.args(["/C", trimmed]);
        c
    } else {
        let mut c = Command::new("/bin/sh");
        c.args(["-c", trimmed]);
        c
    };

    cmd.current_dir(workspace_dir)
        .env("PATH", enrich_path_env())
        .env("CI", "true")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            return TestVerificationOutcome {
                executed: true,
                passed: false,
                exit_code: -1,
                duration_ms: start.elapsed().as_millis() as u64,
                summary_markdown: format!(
                    "Command `{trimmed}` failed to launch: `{e}`"
                ),
            };
        }
    };

    let out_pipe = child.stdout.take();
    let err_pipe = child.stderr.take();
    let out_t = std::thread::spawn(move || read_bounded(out_pipe, MAX_CAPTURED_TEST_BYTES));
    let err_t = std::thread::spawn(move || read_bounded(err_pipe, MAX_CAPTURED_TEST_BYTES));

    let deadline = Duration::from_secs(timeout_secs.clamp(10, 600));
    let mut timed_out = false;
    let mut cancelled = false;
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
            Ok(None) => {
                if start.elapsed() >= deadline {
                    timed_out = true;
                    kill_process_tree(&mut child);
                    exit_code = -1;
                    break;
                }
                std::thread::sleep(Duration::from_millis(40));
            }
            Err(_) => {
                exit_code = -1;
                break;
            }
        }
    }

    let stdout = strip_ansi_and_control(&out_t.join().unwrap_or_default());
    let stderr = strip_ansi_and_control(&err_t.join().unwrap_or_default());
    let duration_ms = start.elapsed().as_millis() as u64;
    let passed = !cancelled && !timed_out && exit_code == 0;

    let status_badge = if cancelled {
        "CANCELLED"
    } else if timed_out {
        "TIMED OUT"
    } else if passed {
        "PASSED (exit 0)"
    } else {
        "FAILED"
    };

    let mut combined = String::new();
    if !stdout.trim().is_empty() {
        combined.push_str(stdout.trim());
    }
    if !stderr.trim().is_empty() {
        if !combined.is_empty() {
            combined.push_str("\n--- stderr ---\n");
        }
        combined.push_str(stderr.trim());
    }
    if combined.chars().count() > 8_000 {
        let tail: String = combined
            .chars()
            .rev()
            .take(8_000)
            .collect::<Vec<char>>()
            .into_iter()
            .rev()
            .collect();
        combined = format!("...(truncated earlier output)...\n{tail}");
    }

    let summary_markdown = format!(
        "- **Test Command**: `{trimmed}`\n\
         - **Result**: **{status_badge}** (exit `{exit_code}`, {:.1}s)\n\
         ```text\n{}\n```",
        duration_ms as f64 / 1000.0,
        if combined.is_empty() {
            "(no output)"
        } else {
            &combined
        }
    );

    TestVerificationOutcome {
        executed: true,
        passed,
        exit_code,
        duration_ms,
        summary_markdown,
    }
}

fn read_bounded(pipe: Option<impl Read>, max_bytes: usize) -> String {
    let Some(mut r) = pipe else {
        return String::new();
    };
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    while let Ok(n) = r.read(&mut chunk) {
        if n == 0 {
            break;
        }
        if buf.len() < max_bytes {
            let take = (max_bytes - buf.len()).min(n);
            buf.extend_from_slice(&chunk[..take]);
        }
    }
    String::from_utf8_lossy(&buf).to_string()
}
