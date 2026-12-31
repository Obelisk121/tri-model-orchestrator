pub mod git_worktree;
pub mod gui;
pub mod http_transport;
pub mod icon;
pub mod model;
pub mod oauth;
pub mod orchestration;
pub mod providers;
pub mod ssh_mount;
pub mod storage;
pub mod workspace;

#[cfg(test)]
mod tests {
    use crate::git_worktree::GitWorktreeService;
    use crate::http_transport::is_secure_or_loopback_endpoint;
    use crate::icon::{export_icon_png, generate_app_icon_rgba};
    use crate::model::{
        ModelProgressEvent, ModelProviderType, ModelRequest, ModelResponse, OrchestrationMode,
        ProposedFileChange, RoleAssignment,
    };
    use crate::orchestration::prompts::build_shared_context_prefix;
    use crate::orchestration::{
        classify_failure, extract_code_changes, parse_review_verdict,
        run_workspace_verification_command, ApprovalDecision, FailureClass, OrchestrationCallbacks,
        OrchestrationEngine, OrchestrationRunConfig, StageFlightController,
    };
    use crate::providers::cli::{
        normalize_args_for_execution, tokenize_args, AGY_READONLY_SETTINGS_JSON,
    };
    use crate::providers::ModelClient;
    use crate::ssh_mount::{extract_safe_tar_bytes, SshMountService};
    use crate::storage::{
        SessionHistoryStore, SshMountMode, SshMountProfile, StudioConfigStore, StudioState,
    };
    use crate::workspace::{
        classify_target_write_path, compute_content_diff, is_sensitive_or_binary_path,
        sanitize_relative_path, validate_workspace_root, FileWriteRequest, ProtectedPathDecision,
        StudioWorkspaceService,
    };
    use flate2::write::GzEncoder;
    use flate2::Compression;
    use std::collections::BTreeMap;
    use std::fs;
    use std::io::Cursor;
    use std::path::PathBuf;
    use std::process::Command;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::sync::Arc;
    use tar::{Builder, Header};
    use uuid::Uuid;

    fn temp_test_dir(prefix: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("trimodel-rs-{prefix}-{}", Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    struct MockClient {
        provider: ModelProviderType,
        model: String,
        handler: Box<dyn Fn(&ModelRequest, usize) -> ModelResponse + Send + Sync>,
        calls: AtomicUsize,
    }

    impl MockClient {
        fn new(
            provider: ModelProviderType,
            model: &str,
            handler: impl Fn(&ModelRequest, usize) -> ModelResponse + Send + Sync + 'static,
        ) -> Arc<dyn ModelClient> {
            Arc::new(Self {
                provider,
                model: model.to_string(),
                handler: Box::new(handler),
                calls: AtomicUsize::new(0),
            })
        }
    }

    impl ModelClient for MockClient {
        fn provider_type(&self) -> ModelProviderType {
            self.provider
        }

        fn model_id(&self) -> String {
            self.model.clone()
        }

        fn is_cli_client(&self) -> bool {
            self.model.starts_with("cli:")
        }

        fn generate(
            &self,
            request: &ModelRequest,
            _on_progress: &mut dyn FnMut(ModelProgressEvent),
            _cancel: &AtomicBool,
        ) -> ModelResponse {
            let idx = self.calls.fetch_add(1, Ordering::SeqCst);
            (self.handler)(request, idx)
        }
    }

    #[test]
    fn legacy_java_studio_config_and_history_json_deserialize_cleanly() {
        let dir = temp_test_dir("json-compat");
        let cfg_path = dir.join("studio-config.json");
        let legacy_json = r#"{
          "schemaVersion": 1,
          "autoDetectedOnce": true,
          "darkTheme": true,
          "claude": {
            "enabled": true,
            "connectionMode": "LOCAL_CLI",
            "modelId": "claude-sonnet-5-6",
            "cliExecutable": "claude"
          },
          "chatgpt": {
            "enabled": true,
            "connectionMode": "LOCAL_CLI",
            "modelId": "gpt-6.2-sol",
            "cliExecutable": "codex"
          },
          "gemini": {
            "enabled": true,
            "connectionMode": "LOCAL_CLI",
            "modelId": "auto",
            "cliExecutable": "gemini"
          },
          "defaultMode": "DEEP_ANALYSIS",
          "architectRole": "GEMINI",
          "coderRole": "CLAUDE",
          "reviewerRole": "CHATGPT",
          "synthesizerRole": "CLAUDE",
          "sshProfiles": [
            {
              "id": "ssh-waypost",
              "label": "waypost-home",
              "host": "home-devops",
              "user": "otari",
              "port": 22,
              "remotePath": "/opt/repo/waypost",
              "mountMode": "AUTO"
            }
          ]
        }"#;
        fs::write(&cfg_path, legacy_json).unwrap();

        let store = StudioConfigStore::new(cfg_path, None);
        assert_eq!(store.state.default_mode, OrchestrationMode::DeepAnalysis);
        assert_eq!(store.state.gemini.cli_executable, "agy"); // Legacy `gemini` upgraded to `agy`
        assert_eq!(store.state.ssh_profiles.len(), 1);
        assert_eq!(store.state.ssh_profiles[0].label, "waypost-home");
        assert_eq!(store.state.ssh_profiles[0].user_at_host(), "otari@home-devops");

        // Round-trip StudioState serialization
        let serialized = serde_json::to_string(&StudioState::default()).unwrap();
        let reparsed: StudioState = serde_json::from_str(&serialized).unwrap();
        assert_eq!(reparsed.architect_role, ModelProviderType::Gemini);

        // Session history persistence & checkpointing
        let mut hist = SessionHistoryStore::new(dir.join("chat-sessions.json"), "/tmp/proj");
        let tid = hist.begin_turn("Audit security", OrchestrationMode::DeepAnalysis, "/tmp/proj");
        assert!(!tid.is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cli_hardening_enforces_user_setting_sources_and_agy_plan_sandbox() {
        let claude_args = normalize_args_for_execution(
            ModelProviderType::Claude,
            "claude",
            &tokenize_args("-p --output-format stream-json --verbose"),
            "auto",
            &["/tmp/proj".to_string()],
            false,
        );
        assert!(claude_args.windows(2).any(|w| w == ["--setting-sources", "user"]));
        assert!(claude_args.iter().any(|a| a.contains("blockReadsOutsideWorkingDirectories")));

        let agy_args = normalize_args_for_execution(
            ModelProviderType::Gemini,
            "agy",
            &tokenize_args("--output-format stream-json -p {prompt}"),
            "auto",
            &["/tmp/proj".to_string()],
            false,
        );
        assert!(agy_args.windows(2).any(|w| w == ["--mode", "plan"]));
        assert!(agy_args.iter().any(|a| a == "--sandbox"));
        assert!(agy_args
            .windows(2)
            .any(|w| w[0] == "--settings" && w[1] == AGY_READONLY_SETTINGS_JSON));
    }

    #[test]
    fn code_extractor_supports_nested_markdown_fences_and_rejects_truncated_blocks() {
        let md = "\
### FILE: docs/GUIDE.md
````markdown
# Guide

Example code:
```rust
fn main() {}
```
Done!
````

### FILE: src/cut_off.rs
```rust
pub fn broken() {
";
        let report = extract_code_changes(md);
        assert_eq!(report.changes.len(), 1);
        assert_eq!(report.changes[0].file_path, "docs/GUIDE.md");
        assert!(report.changes[0].code.contains("fn main() {}"));
        assert!(report.changes[0].code.contains("Done!"));
        assert_eq!(report.unclosed_files, vec!["src/cut_off.rs".to_string()]);
    }

    #[test]
    fn verdict_parser_handles_json_negated_phrases_and_missing_verdicts() {
        let negated = "All checks passed with no [CRITICAL] issues and 0 [HIGH] defects.\nVERDICT: APPROVE";
        let v1 = parse_review_verdict(negated);
        assert!(v1.approved);
        assert!(v1.explicit_verdict);

        let missing = "Looks mostly fine to me, nice job.";
        let v2 = parse_review_verdict(missing);
        assert!(!v2.approved, "Missing explicit verdict must NOT count as approval");

        let json_revise = "Review summary:\n```json\n{\"verdict\":\"APPROVE\",\"findings\":[{\"severity\":\"CRITICAL\",\"file\":\"a.rs\",\"summary\":\"RCE\"}]}\n```";
        let v3 = parse_review_verdict(json_revise);
        assert!(!v3.approved, "CRITICAL JSON finding must block approval");
        assert_eq!(v3.blocking_findings, 1);
    }

    #[test]
    fn workspace_guards_diff_apply_and_undo_work_atomically() {
        assert!(sanitize_relative_path("../etc/passwd").is_err());
        assert!(validate_workspace_root(std::path::Path::new("/")).is_err());
        assert!(is_sensitive_or_binary_path(".env.production"));
        assert!(!is_sensitive_or_binary_path(".env.example"));
        assert!(matches!(
            classify_target_write_path(".git/config"),
            ProtectedPathDecision::HardBlocked(_)
        ));
        assert!(matches!(
            classify_target_write_path(".github/workflows/ci.yml"),
            ProtectedPathDecision::RequiresConfirmation(_)
        ));
        assert!(is_secure_or_loopback_endpoint("https://api.anthropic.com/v1/messages"));
        assert!(is_secure_or_loopback_endpoint("http://127.0.0.1:11434/v1"));
        assert!(!is_secure_or_loopback_endpoint("http://evil.example.com/v1"));

        let ws = temp_test_dir("ws-apply");
        fs::write(ws.join("lib.rs"), "pub fn old() -> i32 { 1 }\n").unwrap();

        let diff = compute_content_diff(
            "lib.rs",
            Some("pub fn old() -> i32 { 1 }\n"),
            "pub fn old() -> i32 { 2 }\n",
        );
        assert_eq!(diff.added_lines, 1);
        assert_eq!(diff.removed_lines, 1);

        let svc = StudioWorkspaceService::new();
        // Protected path requires confirmation first
        let prot_out = svc
            .apply_proposed_changes(
                &ws,
                &[ProposedFileChange {
                    file_path: ".mcp.json".to_string(),
                    language: "json".to_string(),
                    code: "{}".to_string(),
                    description: String::new(),
                }],
                false,
                "test",
                None,
            )
            .unwrap();
        assert_eq!(prot_out.requires_confirmation, vec![".mcp.json".to_string()]);
        assert!(!ws.join(".mcp.json").exists());

        // Normal file apply + 1-click Undo
        let out = svc
            .apply_proposed_changes(
                &ws,
                &[
                    ProposedFileChange {
                        file_path: "lib.rs".to_string(),
                        language: "rust".to_string(),
                        code: "pub fn updated() -> i32 { 42 }\n".to_string(),
                        description: String::new(),
                    },
                    ProposedFileChange {
                        file_path: "new_mod.rs".to_string(),
                        language: "rust".to_string(),
                        code: "pub const X: usize = 7;\n".to_string(),
                        description: String::new(),
                    },
                ],
                false,
                "update",
                None,
            )
            .unwrap();
        assert_eq!(out.applied_files.len(), 2);
        assert!(ws.join("new_mod.rs").exists());

        let undo = svc.undo_last(None).unwrap();
        assert_eq!(undo.restored_files.len(), 2);
        assert!(!ws.join("new_mod.rs").exists());
        assert_eq!(
            fs::read_to_string(ws.join("lib.rs")).unwrap(),
            "pub fn old() -> i32 { 1 }\n"
        );
        let _ = fs::remove_dir_all(&ws);
    }

    #[test]
    fn supervisor_recovers_from_headless_permission_error_and_prevents_coder_self_review() {
        let err_resp = ModelResponse::error(
            ModelProviderType::Gemini,
            "cli:agy",
            "Tool execution denied: command waiting for approval in headless mode",
            120,
        );
        assert_eq!(classify_failure(&err_resp), FailureClass::HeadlessPermissionBlock);

        // Build orchestration engine where Gemini fails attempt 1 with headless permission error and succeeds on self-healed attempt 2
        let flight = Arc::new(StageFlightController::new());
        let engine = OrchestrationEngine::new(Arc::clone(&flight));

        let mut clients: BTreeMap<ModelProviderType, Arc<dyn ModelClient>> = BTreeMap::new();
        clients.insert(
            ModelProviderType::Gemini,
            MockClient::new(ModelProviderType::Gemini, "cli:agy", |req, call_idx| {
                if call_idx == 0 {
                    ModelResponse::error(
                        ModelProviderType::Gemini,
                        "cli:agy",
                        "Tool execution denied: command aborted",
                        50,
                    )
                } else if call_idx == 1 {
                    assert!(
                        req.system_prompt.contains("CRITICAL HEADLESS SANDBOX RECOVERY"),
                        "Self-healed retry must inject anti-shell recovery prompt"
                    );
                    ModelResponse::ok(
                        ModelProviderType::Gemini,
                        "cli:agy",
                        "Blueprint ready.",
                        "",
                        100,
                        60,
                        0,
                        90,
                    )
                } else {
                    ModelResponse::ok(
                        ModelProviderType::Gemini,
                        "cli:agy",
                        "Independent review passed with no [CRITICAL] issues.\nVERDICT: APPROVE",
                        "",
                        110,
                        55,
                        0,
                        85,
                    )
                }
            }),
        );
        clients.insert(
            ModelProviderType::Claude,
            MockClient::new(ModelProviderType::Claude, "claude-sonnet-5-6", |_req, _idx| {
                ModelResponse::ok(
                    ModelProviderType::Claude,
                    "claude-sonnet-5-6",
                    "### FILE: src/app.rs\n```rust\npub fn ok() -> bool { true }\n```\n",
                    "",
                    150,
                    120,
                    80,
                    140,
                )
            }),
        );
        // Reviewer ChatGPT fails permanently -> supervisor must fall back to Gemini (NOT Claude, because Claude was the Coder!)
        clients.insert(
            ModelProviderType::Chatgpt,
            MockClient::new(ModelProviderType::Chatgpt, "gpt-6.2-sol", |_req, _idx| {
                ModelResponse::error(
                    ModelProviderType::Chatgpt,
                    "gpt-6.2-sol",
                    "HTTP 401 invalid api key",
                    20,
                )
            }),
        );

        let cfg = OrchestrationRunConfig {
            mode: OrchestrationMode::Pipeline,
            roles: RoleAssignment {
                architect: ModelProviderType::Gemini,
                coder: ModelProviderType::Claude,
                reviewer: ModelProviderType::Chatgpt,
                synthesizer: ModelProviderType::Claude,
            },
            ..OrchestrationRunConfig::default()
        };

        let noop_start = |_s: &_| {};
        let noop_prog = |_id: &str, _p: ModelProviderType, _ev: &ModelProgressEvent| {};
        let noop_done = |_s: &_| {};
        let cb = OrchestrationCallbacks {
            on_stage_started: &noop_start,
            on_stage_progress: &noop_prog,
            on_stage_completed: &noop_done,
            approval_gate: Some(&|_s| ApprovalDecision::Approve {
                coder_note: String::new(),
            }),
        };

        let res = engine.execute(
            "Implement feature",
            &[],
            &[],
            &cfg,
            &clients,
            &cb,
            &AtomicBool::new(false),
        );
        assert!(res.success);
        assert_eq!(res.stages.len(), 4);
        assert_eq!(
            res.stages[2].provider,
            ModelProviderType::Gemini,
            "Reviewer failover must pick independent Gemini, never Coder Claude!"
        );
        assert_eq!(res.proposed_changes.len(), 1);
        assert_eq!(res.proposed_changes[0].file_path, "src/app.rs");
    }

    #[test]
    fn ssh_mount_self_heals_strategy1_failure_to_strategy2_and_batches_write_through() {
        let base = temp_test_dir("ssh-selfheal");
        let remote_origin = base.join("remote_repo");
        fs::create_dir_all(remote_origin.join("src")).unwrap();
        fs::create_dir_all(remote_origin.join(".venv_huge")).unwrap();
        fs::write(remote_origin.join("src/main.rs"), "fn main() {}\n").unwrap();
        fs::write(remote_origin.join(".env"), "SECRET=123\n").unwrap();
        fs::write(remote_origin.join(".venv_huge/blob.pyc"), vec![0u8; 1024]).unwrap();

        // Build a mock ssh executable script that:
        // - simulates Strategy 1 failing (exit 127)
        // - executes Strategy 2 (with ControlMaster=no) against `remote_origin`!
        // - executes remote `tar -xf -` write-through against `remote_origin`!
        let fake_ssh = base.join("fake-ssh.sh");
        let script = format!(
            "#!/bin/sh\n\
             LAST_ARG=\"\"\n\
             SAW_NO_MUX=0\n\
             for a in \"$@\"; do\n\
               case \"$a\" in\n\
                 ControlMaster=no) SAW_NO_MUX=1 ;;\n\
               esac\n\
               LAST_ARG=\"$a\"\n\
             done\n\
             case \"$LAST_ARG\" in\n\
               *python3*) exit 127 ;;\n\
               *\"tar -xf -\"*)\n\
                 cd '{}' && eval \"${{LAST_ARG#*&& }}\"\n\
                 exit $?\n\
                 ;;\n\
               *find*)\n\
                 if [ \"$SAW_NO_MUX\" != \"1\" ]; then exit 255; fi\n\
                 cd '{}' && (find . -name '.venv*' -prune -o -type f ! -name '.env' -print | tar -cf - -T - | gzip -1)\n\
                 exit 0\n\
                 ;;\n\
             esac\n\
             cd '{}' && pwd && uname -sr\n",
            remote_origin.display(),
            remote_origin.display(),
            remote_origin.display()
        );
        fs::write(&fake_ssh, script).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&fake_ssh, fs::Permissions::from_mode(0o755)).unwrap();
        }

        let svc = SshMountService::new(base.join("mounts"));
        svc.set_ssh_executable_override(Some(fake_ssh.to_string_lossy().to_string()));

        let profile = SshMountProfile {
            id: "ssh-1".to_string(),
            label: "waypost-test".to_string(),
            host: "home-devops".to_string(),
            user: "otari".to_string(),
            port: 22,
            remote_path: remote_origin.to_string_lossy().to_string(),
            mount_mode: SshMountMode::OpensshMirror,
            ..SshMountProfile::default()
        };

        let cancel = AtomicBool::new(false);
        let mut progress_msgs = Vec::new();
        let mounted = svc
            .mount(
                &profile,
                "",
                &mut |m| progress_msgs.push(m.to_string()),
                &cancel,
            )
            .unwrap();
        assert_eq!(mounted.files_synced, 1);
        assert!(mounted.local_mount_path.join("src/main.rs").is_file());
        assert!(!mounted.local_mount_path.join(".env").exists());
        assert!(!mounted.local_mount_path.join(".venv_huge").exists());

        // Verify batched write-through updates `remote_origin`!
        let sync_note = svc
            .push_changes_to_remote_if_mirrored(
                &mounted.local_mount_path,
                &[FileWriteRequest {
                    file_path: "src/main.rs".to_string(),
                    content: "fn main() { println!(\"synced\"); }\n".to_string(),
                    delete: false,
                }],
            )
            .unwrap();
        assert!(sync_note.contains("Mirrored 1 file"));
        assert!(
            fs::read_to_string(remote_origin.join("src/main.rs"))
                .unwrap()
                .contains("synced")
        );

        // Also test direct gzip tar safe extractor against traversal entries
        let mut raw_gz = Vec::new();
        {
            let enc = GzEncoder::new(&mut raw_gz, Compression::fast());
            let mut builder = Builder::new(enc);
            let data = b"hello safe\n";
            let mut hdr = Header::new_ustar();
            hdr.set_size(data.len() as u64);
            hdr.set_mode(0o644);
            hdr.set_cksum();
            builder
                .append_data(&mut hdr, "pkg/mod.rs", Cursor::new(&data[..]))
                .unwrap();
            let enc = builder.into_inner().unwrap();
            enc.finish().unwrap();
        }
        let ext_dir = base.join("ext");
        let n = extract_safe_tar_bytes(&raw_gz, &ext_dir).unwrap();
        assert_eq!(n, 1);
        assert_eq!(
            fs::read_to_string(ext_dir.join("pkg/mod.rs")).unwrap(),
            "hello safe\n"
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn git_worktree_lifecycle_diff_apply_and_main_push_guard() {
        let base = temp_test_dir("git-wt");
        let repo = base.join("repo");
        fs::create_dir_all(&repo).unwrap();

        assert!(Command::new("git").args(["init", "-b", "main"]).current_dir(&repo).status().unwrap().success());
        assert!(Command::new("git").args(["config", "user.email", "test@example.com"]).current_dir(&repo).status().unwrap().success());
        assert!(Command::new("git").args(["config", "user.name", "Tester"]).current_dir(&repo).status().unwrap().success());
        fs::write(repo.join("app.rs"), "pub fn v() -> u32 { 1 }\n").unwrap();
        assert!(Command::new("git").args(["add", "."]).current_dir(&repo).status().unwrap().success());
        assert!(Command::new("git").args(["commit", "-m", "init"]).current_dir(&repo).status().unwrap().success());

        let wt_svc = GitWorktreeService::new(base.join("worktrees"));
        // Direct push to `main` must be blocked by safety guard
        let blocked = wt_svc.commit_and_push_branch(&repo, "msg", true, false);
        assert!(blocked.is_err());

        let wt = wt_svc.create_worktree(&repo, "rust-port", None).unwrap();
        assert!(wt.branch.starts_with("tri/rust-port-"));
        fs::write(wt.path.join("app.rs"), "pub fn v() -> u32 { 2 }\n").unwrap();

        let ws_svc = StudioWorkspaceService::new();
        let applied = wt_svc
            .apply_worktree_to_main(&repo, &wt.path, &ws_svc, None, false)
            .unwrap();
        assert_eq!(applied.applied_files, vec!["app.rs".to_string()]);
        assert_eq!(
            fs::read_to_string(repo.join("app.rs")).unwrap(),
            "pub fn v() -> u32 { 2 }\n"
        );

        // Undo restores main checkout cleanly
        ws_svc.undo_last(None).unwrap();
        assert_eq!(
            fs::read_to_string(repo.join("app.rs")).unwrap(),
            "pub fn v() -> u32 { 1 }\n"
        );

        wt_svc.remove_worktree(&repo, &wt.path).unwrap();
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn verifier_and_icon_exporter_work_cleanly() {
        let dir = temp_test_dir("verify-icon");
        let cancel = AtomicBool::new(false);
        let ok = run_workspace_verification_command(&dir, "printf 'all 42 tests passed'", 10, &cancel);
        assert!(ok.executed && ok.passed);
        assert!(ok.summary_markdown.contains("all 42 tests passed"));

        let rgba = generate_app_icon_rgba(64);
        assert_eq!(rgba.len(), 64 * 64 * 4);
        let png_path = dir.join("TriModel.png");
        export_icon_png(&png_path, 128).unwrap();
        let bytes = fs::read(&png_path).unwrap();
        assert!(bytes.starts_with(&[0x89, b'P', b'N', b'G']));

        let ctx = build_shared_context_prefix("/tmp/ws", &[]);
        assert!(ctx.contains("/tmp/ws"));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn all_orchestration_workflows_and_approved_coder_pass_verify_consensus() {
        let flight = Arc::new(StageFlightController::new());
        let engine = OrchestrationEngine::new(Arc::clone(&flight));

        let mut clients: BTreeMap<ModelProviderType, Arc<dyn ModelClient>> = BTreeMap::new();
        clients.insert(
            ModelProviderType::Claude,
            MockClient::new(ModelProviderType::Claude, "claude-sonnet-5-6", |_req, idx| {
                ModelResponse::ok(
                    ModelProviderType::Claude,
                    "claude-sonnet-5-6",
                    format!("### FILE: src/lib.rs\n```rust\npub const V: usize = {idx};\n```\n"),
                    "",
                    120,
                    80,
                    60,
                    50,
                )
            }),
        );
        clients.insert(
            ModelProviderType::Chatgpt,
            MockClient::new(ModelProviderType::Chatgpt, "gpt-6.2-sol", |_req, idx| {
                let body = if idx == 0 {
                    "[HIGH] Missing edge case.\nVERDICT: REVISE"
                } else {
                    "Verified clean.\n```json\n{\"verdict\":\"APPROVE\",\"findings\":[]}\n```"
                };
                ModelResponse::ok(ModelProviderType::Chatgpt, "gpt-6.2-sol", body, "", 90, 45, 0, 40)
            }),
        );
        clients.insert(
            ModelProviderType::Gemini,
            MockClient::new(ModelProviderType::Gemini, "gemini-2.5-pro", |_req, _idx| {
                ModelResponse::ok(
                    ModelProviderType::Gemini,
                    "gemini-2.5-pro",
                    "All good.\nVERDICT: APPROVE",
                    "",
                    85,
                    40,
                    0,
                    35,
                )
            }),
        );

        let noop_s = |_s: &_| {};
        let noop_p = |_id: &str, _p: ModelProviderType, _ev: &ModelProgressEvent| {};
        let noop_d = |_s: &_| {};
        let cb = OrchestrationCallbacks {
            on_stage_started: &noop_s,
            on_stage_progress: &noop_p,
            on_stage_completed: &noop_d,
            approval_gate: None,
        };
        let cancel = AtomicBool::new(false);

        // 1. IterativeLoop: Round 1 REVISE -> Refine -> Final Verification APPROVE
        let mut cfg = OrchestrationRunConfig {
            mode: OrchestrationMode::IterativeLoop,
            max_review_rounds: 1,
            ..OrchestrationRunConfig::default()
        };
        let loop_res = engine.execute("Build lib", &[], &[], &cfg, &clients, &cb, &cancel);
        assert!(loop_res.success);
        assert!(loop_res.final_markdown.contains("Review Consensus: APPROVED"));

        // 2. ParallelCouncil with Blind Cross-Critique
        cfg.mode = OrchestrationMode::ParallelCouncil;
        let council_res = engine.execute("Design system", &[], &[], &cfg, &clients, &cb, &cancel);
        assert!(council_res.success);
        assert_eq!(council_res.stages.len(), 7); // 3 proposals + 3 blind critiques + 1 chair

        // 3. DeepAnalysis (3 lenses + chair)
        cfg.mode = OrchestrationMode::DeepAnalysis;
        let audit_res = engine.execute("Audit repo", &[], &[], &cfg, &clients, &cb, &cancel);
        assert!(audit_res.success);
        assert_eq!(audit_res.stages.len(), 4);

        // 4. SideBySide
        cfg.mode = OrchestrationMode::SideBySide;
        let sbs_res = engine.execute("Compare", &[], &[], &cfg, &clients, &cb, &cancel);
        assert!(sbs_res.success);
        assert_eq!(sbs_res.stages.len(), 3);

        // 5. Post-Run Approved Coder Pass
        let coder_res = engine.execute_approved_coder_pass(
            "Build lib",
            "Approved audit specification",
            "Keep API minimal",
            &[],
            &cfg,
            &clients,
            &cb,
            &cancel,
        );
        assert!(coder_res.success);
        assert_eq!(coder_res.proposed_changes.len(), 1);
        assert_eq!(coder_res.proposed_changes[0].file_path, "src/lib.rs");
    }

    #[test]
    fn unicode_markdown_and_http_truncation_never_panic_on_multibyte_chars() {
        let pal = crate::gui::theme::StudioPalette::for_theme(true);
        let tricky_inputs = [
            "– en-dash at start with [CRITICAL] and `code` and **bold**",
            "— em-dash — … ellipsis • bullet ✓ check ⚠ warning [VERIFIED]",
            "–[HIGH]–`utf8_ქართული`–**⚡🌿🌐**–VERDICT: APPROVE",
            "ქართული ტექსტი [DISPUTED] და `კოდი` **მუქი**",
            "unclosed `tick with – en-dash and [bracket",
            "unclosed **stars with — em-dash and [bracket",
        ];
        for sample in tricky_inputs {
            let tokens = crate::gui::markdown::tokenize_inline_spans(sample, &pal);
            assert!(!tokens.is_empty());
        }

        let long_unicode_err = "–".repeat(500);
        let detail = crate::http_transport::extract_error_detail(500, &long_unicode_err);
        assert!(detail.starts_with("HTTP 500:"));
        assert!(detail.ends_with("..."));
    }

    #[test]
    fn gui_buttons_open_all_dialogs_under_macos_dual_display_pointer_glitches() {
        let dir = temp_test_dir("gui-hit");
        std::env::set_var("TRIMODEL_HOME", &dir);
        let mut app = crate::gui::TriModelStudioApp::new(None);
        let ctx = egui::Context::default();
        ctx.enable_accesskit();

        let find_node_rect =
            |ak: &egui::accesskit::TreeUpdate, needle: &str| -> Option<egui::Rect> {
                for (_id, node) in &ak.nodes {
                    if node.role() == egui::accesskit::Role::Button {
                        if let Some(label) = node.label() {
                            if label == needle || label.contains(needle) {
                                if let Some(b) = node.bounds() {
                                    return Some(egui::Rect::from_min_max(
                                        egui::pos2(b.x0 as f32, b.y0 as f32),
                                        egui::pos2(b.x1 as f32, b.y1 as f32),
                                    ));
                                }
                            }
                        }
                    }
                }
                None
            };

        // 1. Verify zero button overlap on both MacBook Air Retina logical viewport (1240x800) and narrow (980x680)
        for viewport_size in [egui::vec2(980.0, 680.0), egui::vec2(1240.0, 800.0)] {
            let screen = egui::Rect::from_min_size(egui::pos2(0.0, 0.0), viewport_size);
            let mut last_out = None;
            for _ in 0..2 {
                let mut input = egui::RawInput {
                    screen_rect: Some(screen),
                    ..Default::default()
                };
                app.sanitize_raw_input(&mut input);
                last_out = Some(ctx.run(input, |ctx| app.render_ui(ctx)));
            }
            let ak = last_out
                .unwrap()
                .platform_output
                .accesskit_update
                .expect("accesskit tree");

            let tracked_buttons = [
                "Claude (",
                "ChatGPT (",
                "Gemini (",
                "⚙ Configure Models",
                "🌐 SSH Remote",
                "🛡 Skills & Settings",
                "📂 Open Folder...",
                "🖥 Finder...",
                "🌐 SSH Mount...",
                "➕ Add File...",
                "➕ Snippet",
            ];
            let mut rects: Vec<(&str, egui::Rect)> = Vec::new();
            for name in tracked_buttons {
                let r = find_node_rect(&ak, name)
                    .unwrap_or_else(|| panic!("Missing button '{name}' at {viewport_size:?}"));
                assert!(
                    screen.contains_rect(r.shrink(1.0)),
                    "Button '{name}' rect {r:?} fell outside viewport {screen:?}"
                );
                for (prev_name, prev_r) in &rects {
                    let overlap = prev_r.intersect(r);
                    assert!(
                        overlap.width() <= 1.0 || overlap.height() <= 1.0,
                        "Buttons '{prev_name}' ({prev_r:?}) and '{name}' ({r:?}) overlap at {viewport_size:?}"
                    );
                }
                rects.push((name, r));
            }
        }

        // 2. Simulate macOS dual-monitor (-2560px stray PointerMoved + PointerGone between mouseDown and mouseUp)
        // on every dialog-opening button and verify each modal window opens in the foreground!
        let screen = egui::Rect::from_min_size(egui::pos2(0.0, 0.0), egui::vec2(1240.0, 800.0));
        let click_with_macos_dual_monitor_glitch =
            |app: &mut crate::gui::TriModelStudioApp, pos: egui::Pos2| -> egui::accesskit::TreeUpdate {
                let glitched_pos = egui::pos2(pos.x - 2560.0, pos.y);

                let mut down_input = egui::RawInput {
                    screen_rect: Some(screen),
                    events: vec![
                        egui::Event::PointerMoved(pos),
                        egui::Event::PointerButton {
                            pos,
                            button: egui::PointerButton::Primary,
                            pressed: true,
                            modifiers: egui::Modifiers::NONE,
                        },
                        // Stray winit multi-display CursorMoved + CursorLeft while mouse button is held
                        egui::Event::PointerMoved(glitched_pos),
                        egui::Event::PointerGone,
                    ],
                    ..Default::default()
                };
                app.sanitize_raw_input(&mut down_input);
                let _ = ctx.run(down_input, |ctx| app.render_ui(ctx));

                let mut up_input = egui::RawInput {
                    screen_rect: Some(screen),
                    events: vec![egui::Event::PointerButton {
                        pos: glitched_pos,
                        button: egui::PointerButton::Primary,
                        pressed: false,
                        modifiers: egui::Modifiers::NONE,
                    }],
                    ..Default::default()
                };
                app.sanitize_raw_input(&mut up_input);
                let _ = ctx.run(up_input, |ctx| app.render_ui(ctx));

                // Settle frame so newly opened window emits full AccessKit nodes
                let mut settle = egui::RawInput {
                    screen_rect: Some(screen),
                    ..Default::default()
                };
                app.sanitize_raw_input(&mut settle);
                ctx.run(settle, |ctx| app.render_ui(ctx))
                    .platform_output
                    .accesskit_update
                    .expect("accesskit tree")
            };

        let baseline_ak = {
            let mut inp = egui::RawInput {
                screen_rect: Some(screen),
                ..Default::default()
            };
            app.sanitize_raw_input(&mut inp);
            ctx.run(inp, |ctx| app.render_ui(ctx))
                .platform_output
                .accesskit_update
                .expect("accesskit")
        };

        let has_onscreen_window =
            |ak: &egui::accesskit::TreeUpdate, needle: &str, viewport: egui::Rect| -> bool {
                ak.nodes.iter().any(|(_id, n)| {
                    n.label()
                        .map(|l| l.contains(needle))
                        .unwrap_or(false)
                        && n.bounds()
                            .map(|b| {
                                let r = egui::Rect::from_min_max(
                                    egui::pos2(b.x0 as f32, b.y0 as f32),
                                    egui::pos2(b.x1 as f32, b.y1 as f32),
                                );
                                r.width() > 40.0
                                    && r.height() > 10.0
                                    && viewport.intersects(r)
                            })
                            .unwrap_or(false)
                })
            };

        let settle_frame = |app: &mut crate::gui::TriModelStudioApp| {
            let mut inp = egui::RawInput {
                screen_rect: Some(screen),
                ..Default::default()
            };
            app.sanitize_raw_input(&mut inp);
            let _ = ctx.run(inp, |ctx| app.render_ui(ctx));
        };

        // Case A: Top bar "⚙ Configure Models"
        let cfg_pos = find_node_rect(&baseline_ak, "⚙ Configure Models")
            .unwrap()
            .center();
        let ak_models = click_with_macos_dual_monitor_glitch(&mut app, cfg_pos);
        assert!(app.models_dlg.open, "Configure Models dialog failed to open");
        assert!(has_onscreen_window(
            &ak_models,
            "Configure AI Models (Claude · ChatGPT · Gemini)",
            screen
        ));
        app.models_dlg.open = false;
        settle_frame(&mut app);

        // Case B: Top bar clickable provider pill "Gemini ("
        let gem_pos = find_node_rect(&baseline_ak, "Gemini (").unwrap().center();
        let _ = click_with_macos_dual_monitor_glitch(&mut app, gem_pos);
        assert!(app.models_dlg.open, "Clicking Gemini pill failed to open Models dialog");
        assert_eq!(app.models_dlg.selected_provider, ModelProviderType::Gemini);
        app.models_dlg.open = false;
        settle_frame(&mut app);

        // Case C: Top bar "🌐 SSH Remote"
        let ssh_pos = find_node_rect(&baseline_ak, "🌐 SSH Remote")
            .unwrap()
            .center();
        let ak_ssh = click_with_macos_dual_monitor_glitch(&mut app, ssh_pos);
        assert!(app.ssh_dlg.open, "SSH Remote dialog failed to open");
        assert!(has_onscreen_window(
            &ak_ssh,
            "Mount Remote Directory via SSH",
            screen
        ));
        app.ssh_dlg.open = false;
        settle_frame(&mut app);

        // Case D: Top bar "🛡 Skills & Settings"
        let skills_pos = find_node_rect(&baseline_ak, "🛡 Skills & Settings")
            .unwrap()
            .center();
        let ak_skills = click_with_macos_dual_monitor_glitch(&mut app, skills_pos);
        assert!(app.skills_dlg.open, "Skills & Settings dialog failed to open");
        assert!(has_onscreen_window(
            &ak_skills,
            "Verification Skills, Testing & Engine Budgets",
            screen
        ));
        app.skills_dlg.open = false;
        settle_frame(&mut app);

        // Case E: Left sidebar "📂 Open Folder..."
        let folder_pos = find_node_rect(&baseline_ak, "📂 Open Folder...")
            .unwrap()
            .center();
        let ak_folder = click_with_macos_dual_monitor_glitch(&mut app, folder_pos);
        assert!(app.local_browser.open, "Local folder browser failed to open");
        assert!(has_onscreen_window(
            &ak_folder,
            "Select Local Workspace Directory",
            screen
        ));
        app.local_browser.open = false;
        settle_frame(&mut app);

        // Case F: Left sidebar "➕ Snippet"
        let snip_pos = find_node_rect(&baseline_ak, "➕ Snippet")
            .unwrap()
            .center();
        let ak_snip = click_with_macos_dual_monitor_glitch(&mut app, snip_pos);
        assert!(app.snippet_dlg.open, "Snippet dialog failed to open");
        assert!(has_onscreen_window(&ak_snip, "Attach Code Snippet", screen));
        app.snippet_dlg.open = false;
        settle_frame(&mut app);

        // Case G: Central Welcome Card "⚙ Setup AI Models..."
        let welcome_cfg_pos = find_node_rect(&baseline_ak, "⚙ Setup AI Models...")
            .unwrap()
            .center();
        let _ = click_with_macos_dual_monitor_glitch(&mut app, welcome_cfg_pos);
        assert!(
            app.models_dlg.open,
            "Welcome card Setup AI Models button failed to open Models dialog"
        );
        app.models_dlg.open = false;
        settle_frame(&mut app);

        let _ = fs::remove_dir_all(&dir);
    }
}
