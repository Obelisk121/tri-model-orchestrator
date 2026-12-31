use crate::git_worktree::GitWorktreeService;
use crate::gui::coder_visualizer::{
    render_coder_visualizer_tab, CoderTabAction, CoderVisualizerState, VisualizedChangeCard,
    VisualizerPhase,
};
use crate::gui::dialogs::{
    render_models_dialog, render_protected_confirm_modal, render_skills_settings_dialog,
    render_snippet_dialog, render_ssh_mount_dialog, DialogAsyncEvent, ModelsDialogState,
    ProtectedConfirmModal, SkillsDialogState, SnippetDialogState, SshDialogState,
};
use crate::gui::flight_deck::render_flight_deck;
use crate::gui::markdown::render_markdown;
use crate::gui::theme::{
    apply_studio_theme, draw_pill_badge, provider_color, render_unified_diff, tint_bg,
    StudioPalette,
};
use crate::model::{
    ContextAttachment, ModelProgressEvent, ModelProviderType, OrchestrationMode,
    OrchestrationResult, ProposedFileChange, StageResult, StageStatus,
};
use crate::orchestration::{
    ApprovalDecision, OrchestrationCallbacks, OrchestrationEngine, OrchestrationRunConfig,
    StageFlightController,
};
use crate::providers::{auto_detect_environment_if_needed, build_enabled_clients};
use crate::ssh_mount::SshMountService;
use crate::storage::{SavedTurn, SessionHistoryStore, StudioConfigStore};
use crate::workspace::{
    browse_local_directories, collect_directory_snapshot, preview_workspace_diff,
    scan_workspace_tree, DirectoryEntry, FileWriteRequest, StudioWorkspaceService,
};
use egui::{Color32, CornerRadius, Key, Modifiers, RichText, Stroke};
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender, SyncSender};
use std::sync::Arc;
use std::time::Instant;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MainTab {
    Synthesis,
    Timeline,
    Claude,
    Chatgpt,
    Gemini,
    CodeChanges,
    CoderWorktree,
}

impl MainTab {
    pub const ALL: [MainTab; 7] = [
        MainTab::Synthesis,
        MainTab::Timeline,
        MainTab::Claude,
        MainTab::Chatgpt,
        MainTab::Gemini,
        MainTab::CodeChanges,
        MainTab::CoderWorktree,
    ];
}

enum EngineUiEvent {
    StageStarted(StageResult),
    StageProgress {
        stage_id: String,
        provider: ModelProviderType,
        event: ModelProgressEvent,
    },
    StageCompleted {
        turn_id: String,
        stage: StageResult,
    },
    AwaitingCoderApproval {
        blueprint_stage: StageResult,
        reply_tx: SyncSender<ApprovalDecision>,
    },
    RunFinished {
        turn_id: String,
        prompt: String,
        is_approved_coder_pass: bool,
        result: OrchestrationResult,
    },
    WorktreeCreated(Result<crate::git_worktree::WorktreeInfo, String>),
    GitCommitFinished(Result<String, String>),
}

struct PendingApprovalBanner {
    blueprint_markdown: String,
    coder_note: String,
    reply_tx: SyncSender<ApprovalDecision>,
}

pub struct LocalFolderBrowserModal {
    pub open: bool,
    pub current_dir: PathBuf,
    pub parent_dir: Option<PathBuf>,
    pub entries: Vec<DirectoryEntry>,
    pub error: String,
}

impl Default for LocalFolderBrowserModal {
    fn default() -> Self {
        Self {
            open: false,
            current_dir: dirs::home_dir().unwrap_or_else(|| PathBuf::from(".")),
            parent_dir: None,
            entries: Vec::new(),
            error: String::new(),
        }
    }
}

pub struct TriModelStudioApp {
    pub config_store: StudioConfigStore,
    pub history_store: SessionHistoryStore,
    pub workspace_service: Arc<StudioWorkspaceService>,
    pub ssh_service: Arc<SshMountService>,
    pub worktree_service: Arc<GitWorktreeService>,
    pub flight: Arc<StageFlightController>,
    pub engine: Arc<OrchestrationEngine>,

    // UI & Composer state
    pub active_tab: MainTab,
    pub prompt_text: String,
    pub attachments: Vec<ContextAttachment>,
    pub status_line: String,
    pub last_theme_applied: Option<bool>,

    // Live / Displayed Run Output
    pub is_running: bool,
    pub active_cancel: Arc<AtomicBool>,
    pub final_markdown: String,
    pub live_provider_streams: BTreeMap<ModelProviderType, String>,
    pub stages: Vec<StageResult>,
    pub proposed_changes: Vec<ProposedFileChange>,
    pub selected_change_idx: usize,
    pub run_metrics_badge: String,
    pending_approval: Option<PendingApprovalBanner>,

    // Coder & Worktree Visualizer
    pub coder_vis: CoderVisualizerState,

    // Dialogs & Async Channels
    pub models_dlg: ModelsDialogState,
    pub ssh_dlg: SshDialogState,
    pub skills_dlg: SkillsDialogState,
    pub snippet_dlg: SnippetDialogState,
    pub protected_modal: ProtectedConfirmModal,
    pub local_browser: LocalFolderBrowserModal,

    engine_tx: Sender<EngineUiEvent>,
    engine_rx: Receiver<EngineUiEvent>,
    dlg_tx: Sender<DialogAsyncEvent>,
    dlg_rx: Receiver<DialogAsyncEvent>,

    // Multi-monitor pointer event sanitizer (guards against macOS winit stray -2560px CursorMoved / PointerGone during clicks)
    last_valid_pointer_pos: Option<egui::Pos2>,
    active_press_origin: Option<(egui::Pos2, Instant)>,
}

impl TriModelStudioApp {
    pub fn new(initial_workspace: Option<&str>) -> Self {
        let mut config_store = StudioConfigStore::default_store(initial_workspace);
        if auto_detect_environment_if_needed(&mut config_store.state) {
            config_store.save_to_disk();
        }

        let history_store = SessionHistoryStore::new(
            config_store.history_file(),
            &config_store.state.workspace_root,
        );
        let ssh_service = Arc::new(SshMountService::new(config_store.mounts_dir()));
        let worktree_service = Arc::new(GitWorktreeService::new(config_store.worktrees_dir()));
        let workspace_service = Arc::new(StudioWorkspaceService::new());
        let flight = Arc::new(StageFlightController::new());
        let engine = Arc::new(OrchestrationEngine::new(Arc::clone(&flight)));

        let (engine_tx, engine_rx) = mpsc::channel();
        let (dlg_tx, dlg_rx) = mpsc::channel();

        let initial_draft = history_store
            .active_session()
            .map(|s| s.draft_prompt.clone())
            .unwrap_or_default();

        let mut app = Self {
            config_store,
            history_store,
            workspace_service,
            ssh_service,
            worktree_service,
            flight,
            engine,
            active_tab: MainTab::Synthesis,
            prompt_text: initial_draft,
            attachments: Vec::new(),
            status_line: "Ready — Pure-Rust Native Desktop Engine".to_string(),
            last_theme_applied: None,
            is_running: false,
            active_cancel: Arc::new(AtomicBool::new(false)),
            final_markdown: String::new(),
            live_provider_streams: BTreeMap::new(),
            stages: Vec::new(),
            proposed_changes: Vec::new(),
            selected_change_idx: 0,
            run_metrics_badge: String::new(),
            pending_approval: None,
            coder_vis: CoderVisualizerState::default(),
            models_dlg: ModelsDialogState::default(),
            ssh_dlg: SshDialogState::default(),
            skills_dlg: SkillsDialogState::default(),
            snippet_dlg: SnippetDialogState::default(),
            protected_modal: ProtectedConfirmModal::default(),
            local_browser: LocalFolderBrowserModal::default(),
            engine_tx,
            engine_rx,
            dlg_tx,
            dlg_rx,
            last_valid_pointer_pos: None,
            active_press_origin: None,
        };

        // Restore most recent turn if available
        if let Some(turn) = app
            .history_store
            .active_session()
            .and_then(|s| s.turns.first())
            .cloned()
        {
            app.load_saved_turn(&turn);
        }
        app.refresh_workspace_and_worktrees();
        app
    }

    fn is_dark(&self) -> bool {
        self.config_store.state.dark_theme.unwrap_or(true)
    }

    pub fn refresh_workspace_and_worktrees(&mut self) {
        let ws = self.config_store.state.workspace_root.trim().to_string();
        self.coder_vis.active_coder = self.config_store.state.coder_role;
        if ws.is_empty() {
            self.coder_vis.repo_status = Default::default();
            self.coder_vis.worktrees.clear();
            self.coder_vis.workspace_files.clear();
            return;
        }
        let ws_path = Path::new(&ws);
        self.coder_vis.repo_status = GitWorktreeService::inspect_repository(ws_path);
        self.coder_vis.worktrees = self
            .worktree_service
            .list_worktrees(ws_path)
            .unwrap_or_default();

        if let Some(ref active_wt) = self.coder_vis.active_worktree_path {
            if !active_wt.is_dir() {
                self.coder_vis.active_worktree_path = None;
            }
        }
        let target_dir = self.coder_vis.effective_target_dir(&ws);
        self.coder_vis.workspace_files = scan_workspace_tree(Path::new(&target_dir), 1200);
        self.rebuild_visualizer_cards();
    }

    fn rebuild_visualizer_cards(&mut self) {
        let ws = self.config_store.state.workspace_root.clone();
        let target_dir = self.coder_vis.effective_target_dir(&ws);
        let target_path = Path::new(&target_dir);

        let mut cards = Vec::new();
        for ch in &self.proposed_changes {
            if !ch.has_target_file() {
                continue;
            }
            let diff = if target_dir.is_empty() {
                crate::workspace::compute_content_diff(&ch.file_path, None, &ch.code)
            } else {
                preview_workspace_diff(target_path, ch).unwrap_or_else(|_| {
                    crate::workspace::compute_content_diff(&ch.file_path, None, &ch.code)
                })
            };
            let already_written = diff.exists_before && diff.identical;
            cards.push(VisualizedChangeCard {
                change: ch.clone(),
                diff,
                written_to_disk: already_written,
            });
        }

        // If on a secondary Git worktree and no extracted cards are loaded, inspect actual worktree diffs vs main!
        if cards.is_empty() {
            if let Some(ref wt_path) = self.coder_vis.active_worktree_path {
                if !ws.is_empty() && wt_path != Path::new(&ws) {
                    if let Ok(wt_pairs) = self
                        .worktree_service
                        .collect_worktree_changes(Path::new(&ws), wt_path)
                    {
                        for (req, diff) in wt_pairs {
                            cards.push(VisualizedChangeCard {
                                change: ProposedFileChange {
                                    file_path: req.file_path.clone(),
                                    language: String::new(),
                                    code: req.content,
                                    description: "Modified in Git worktree".to_string(),
                                },
                                diff,
                                written_to_disk: true,
                            });
                        }
                    }
                }
            }
        }

        self.coder_vis.cards = cards;
        if self.coder_vis.selected_card_idx >= self.coder_vis.cards.len() {
            self.coder_vis.selected_card_idx = 0;
        }
    }

    fn load_saved_turn(&mut self, turn: &SavedTurn) {
        self.final_markdown = turn.final_markdown.clone();
        self.stages = turn.to_stage_results();
        self.proposed_changes = turn.proposed_changes.clone();
        self.selected_change_idx = 0;
        self.live_provider_streams.clear();
        for (prov, text) in &turn.provider_markdown {
            self.live_provider_streams.insert(*prov, text.clone());
        }
        for st in &self.stages {
            if st.response.success && !st.response.content.trim().is_empty() {
                let entry = self.live_provider_streams.entry(st.provider).or_default();
                if !entry.is_empty() {
                    entry.push_str("\n\n---\n\n");
                }
                entry.push_str(&format!("### {}\n\n{}", st.stage_name, st.response.content));
            }
        }
        self.run_metrics_badge = format!(
            "{} in / {} out tok · {:.1}s",
            turn.input_tokens,
            turn.output_tokens,
            turn.latency_ms as f64 / 1000.0
        );
        self.rebuild_visualizer_cards();
    }

    fn current_approvable_markdown(&self) -> String {
        match self.active_tab {
            MainTab::Claude => self
                .live_provider_streams
                .get(&ModelProviderType::Claude)
                .cloned()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| self.final_markdown.clone()),
            MainTab::Chatgpt => self
                .live_provider_streams
                .get(&ModelProviderType::Chatgpt)
                .cloned()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| self.final_markdown.clone()),
            MainTab::Gemini => self
                .live_provider_streams
                .get(&ModelProviderType::Gemini)
                .cloned()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| self.final_markdown.clone()),
            _ => {
                if !self.final_markdown.trim().is_empty() {
                    self.final_markdown.clone()
                } else {
                    self.stages
                        .iter()
                        .rev()
                        .find(|s| s.response.success)
                        .map(|s| s.response.content.clone())
                        .unwrap_or_default()
                }
            }
        }
    }

    fn build_run_config(&self) -> OrchestrationRunConfig {
        let st = &self.config_store.state;
        let coder_dir = self.coder_vis.effective_target_dir(&st.workspace_root);
        let mut auth_dirs = st.authorized_directories.clone();
        if !coder_dir.is_empty() && !auth_dirs.contains(&coder_dir) {
            auth_dirs.push(coder_dir.clone());
        }
        OrchestrationRunConfig {
            mode: st.default_mode,
            roles: st.role_assignment(),
            skills: st.agent_skills.clone(),
            max_review_rounds: st.max_review_rounds,
            council_cross_critique: st.council_cross_critique,
            timeout_seconds: st.request_timeout_seconds,
            max_output_tokens: st.max_output_tokens,
            custom_system_instructions: st.custom_system_instructions.clone(),
            verification_test_command: st.verification_test_command.clone(),
            max_run_cost_usd: st.max_run_cost_usd,
            workspace_root: st.workspace_root.clone(),
            coder_working_directory: coder_dir,
            authorized_directories: auth_dirs,
            pause_for_approval_before_coder: st.pause_for_approval_before_coder,
        }
    }

    fn start_orchestration(&mut self, ctx: &egui::Context) {
        let prompt = self.prompt_text.trim().to_string();
        if prompt.is_empty() || self.is_running {
            return;
        }
        let clients = build_enabled_clients(&self.config_store.state);
        if clients.is_empty() {
            self.models_dlg.open = true;
            self.status_line =
                "Enable at least one AI model in Configure Models before running.".to_string();
            return;
        }

        let cfg = self.build_run_config();
        let turn_id =
            self.history_store
                .begin_turn(&prompt, cfg.mode, &cfg.workspace_root);
        let conv_history = self
            .history_store
            .active_session()
            .map(|s| s.conversation_history.clone())
            .unwrap_or_default();

        self.is_running = true;
        self.pending_approval = None;
        self.final_markdown.clear();
        self.stages.clear();
        self.proposed_changes.clear();
        self.live_provider_streams.clear();
        self.active_tab = MainTab::Synthesis;
        self.status_line = format!("Running {}...", cfg.mode.short_title());

        let cancel = Arc::new(AtomicBool::new(false));
        self.active_cancel = Arc::clone(&cancel);
        let attachments = self.attachments.clone();
        let engine = Arc::clone(&self.engine);
        let tx = self.engine_tx.clone();
        let egui_ctx = ctx.clone();

        std::thread::spawn(move || {
            let tx_start = tx.clone();
            let ctx_start = egui_ctx.clone();
            let on_start = move |st: &StageResult| {
                let _ = tx_start.send(EngineUiEvent::StageStarted(st.clone()));
                ctx_start.request_repaint();
            };

            let tx_prog = tx.clone();
            let ctx_prog = egui_ctx.clone();
            let on_prog = move |sid: &str, prov: ModelProviderType, ev: &ModelProgressEvent| {
                let _ = tx_prog.send(EngineUiEvent::StageProgress {
                    stage_id: sid.to_string(),
                    provider: prov,
                    event: ev.clone(),
                });
                ctx_prog.request_repaint();
            };

            let tx_done = tx.clone();
            let ctx_done = egui_ctx.clone();
            let tid_done = turn_id.clone();
            let on_done = move |st: &StageResult| {
                let _ = tx_done.send(EngineUiEvent::StageCompleted {
                    turn_id: tid_done.clone(),
                    stage: st.clone(),
                });
                ctx_done.request_repaint();
            };

            let tx_gate = tx.clone();
            let ctx_gate = egui_ctx.clone();
            let gate_fn = move |blueprint_stage: &StageResult| -> ApprovalDecision {
                let (reply_tx, reply_rx) = mpsc::sync_channel(1);
                let _ = tx_gate.send(EngineUiEvent::AwaitingCoderApproval {
                    blueprint_stage: blueprint_stage.clone(),
                    reply_tx,
                });
                ctx_gate.request_repaint();
                reply_rx.recv().unwrap_or(ApprovalDecision::Decline)
            };

            let callbacks = OrchestrationCallbacks {
                on_stage_started: &on_start,
                on_stage_progress: &on_prog,
                on_stage_completed: &on_done,
                approval_gate: Some(&gate_fn),
            };

            let result = engine.execute(
                &prompt,
                &attachments,
                &conv_history,
                &cfg,
                &clients,
                &callbacks,
                &cancel,
            );
            let _ = tx.send(EngineUiEvent::RunFinished {
                turn_id,
                prompt,
                is_approved_coder_pass: false,
                result,
            });
            egui_ctx.request_repaint();
        });
    }

    fn start_approved_coder_pass(&mut self, ctx: &egui::Context) {
        if self.is_running {
            return;
        }
        let approved_md = self.current_approvable_markdown();
        if approved_md.trim().is_empty() {
            self.status_line =
                "No output available to approve yet — run an orchestration or audit first."
                    .to_string();
            return;
        }
        let clients = build_enabled_clients(&self.config_store.state);
        if clients.is_empty() {
            self.models_dlg.open = true;
            return;
        }

        let cfg = self.build_run_config();
        let coder_prov = cfg.roles.coder;
        let coder_note = self.coder_vis.coder_steering_note.clone();
        let orig_prompt = self.prompt_text.clone();
        let turn_label = format!(
            "[Approved -> {} Coder] {}",
            coder_prov.short_name(),
            if orig_prompt.trim().is_empty() {
                "Apply approved changes"
            } else {
                orig_prompt.trim()
            }
        );
        let turn_id =
            self.history_store
                .begin_turn(&turn_label, cfg.mode, &cfg.coder_working_directory);

        self.is_running = true;
        self.active_tab = MainTab::CoderWorktree;
        self.coder_vis.active_coder = coder_prov;
        self.coder_vis.phase = VisualizerPhase::CoderRunning;
        self.coder_vis.started_at = Some(Instant::now());
        self.coder_vis.cards.clear();
        self.coder_vis.activity_feed.clear();
        self.coder_vis.push_feed(format!(
            "Dispatching approved output to {} Coder in '{}'...",
            coder_prov.short_name(),
            if cfg.coder_working_directory.is_empty() {
                "(in-memory)"
            } else {
                &cfg.coder_working_directory
            }
        ));

        let cancel = Arc::new(AtomicBool::new(false));
        self.active_cancel = Arc::clone(&cancel);
        let mut attachments = self.attachments.clone();
        if attachments.is_empty() && !cfg.coder_working_directory.is_empty() {
            let (snap, note) =
                collect_directory_snapshot(Path::new(&cfg.coder_working_directory), 24, 96_000);
            self.coder_vis.push_feed(note);
            attachments = snap;
        }

        let engine = Arc::clone(&self.engine);
        let tx = self.engine_tx.clone();
        let egui_ctx = ctx.clone();

        std::thread::spawn(move || {
            let tx_start = tx.clone();
            let ctx_start = egui_ctx.clone();
            let on_start = move |st: &StageResult| {
                let _ = tx_start.send(EngineUiEvent::StageStarted(st.clone()));
                ctx_start.request_repaint();
            };

            let tx_prog = tx.clone();
            let ctx_prog = egui_ctx.clone();
            let on_prog = move |sid: &str, prov: ModelProviderType, ev: &ModelProgressEvent| {
                let _ = tx_prog.send(EngineUiEvent::StageProgress {
                    stage_id: sid.to_string(),
                    provider: prov,
                    event: ev.clone(),
                });
                ctx_prog.request_repaint();
            };

            let tx_done = tx.clone();
            let ctx_done = egui_ctx.clone();
            let tid_done = turn_id.clone();
            let on_done = move |st: &StageResult| {
                let _ = tx_done.send(EngineUiEvent::StageCompleted {
                    turn_id: tid_done.clone(),
                    stage: st.clone(),
                });
                ctx_done.request_repaint();
            };

            let callbacks = OrchestrationCallbacks {
                on_stage_started: &on_start,
                on_stage_progress: &on_prog,
                on_stage_completed: &on_done,
                approval_gate: None,
            };

            let result = engine.execute_approved_coder_pass(
                &orig_prompt,
                &approved_md,
                &coder_note,
                &attachments,
                &cfg,
                &clients,
                &callbacks,
                &cancel,
            );

            let _ = tx.send(EngineUiEvent::RunFinished {
                turn_id,
                prompt: turn_label,
                is_approved_coder_pass: true,
                result,
            });
            egui_ctx.request_repaint();
        });
    }

    fn apply_changes_to_directory(
        &mut self,
        target_dir: &Path,
        changes: &[ProposedFileChange],
        allow_protected: bool,
    ) {
        if changes.is_empty() {
            self.status_line = "No file changes to write.".to_string();
            return;
        }
        let ssh_ref = Arc::clone(&self.ssh_service);
        let hook = |root: &Path, synced: &[FileWriteRequest]| -> Result<String, String> {
            ssh_ref.push_changes_to_remote_if_mirrored(root, synced)
        };

        match self.workspace_service.apply_proposed_changes(
            target_dir,
            changes,
            allow_protected,
            "Coder file updates",
            Some(&hook),
        ) {
            Ok(outcome) => {
                if !outcome.requires_confirmation.is_empty() {
                    self.protected_modal = ProtectedConfirmModal {
                        open: true,
                        protected_paths: outcome.requires_confirmation,
                        pending_changes: changes.to_vec(),
                        target_dir: target_dir.to_path_buf(),
                    };
                    return;
                }
                let mut msg = format!(
                    "Wrote {} file(s) to '{}'",
                    outcome.applied_files.len(),
                    target_dir.display()
                );
                if !outcome.remote_sync_note.is_empty() {
                    msg.push_str(&format!(" · {}", outcome.remote_sync_note));
                }
                if !outcome.blocked_files.is_empty() {
                    msg.push_str(&format!(" ({} blocked)", outcome.blocked_files.len()));
                }
                self.status_line = msg.clone();
                self.coder_vis.status_banner = msg.clone();
                self.coder_vis.push_feed(msg);
                self.coder_vis.phase = VisualizerPhase::WrittenToWorkspace;
                self.refresh_workspace_and_worktrees();
            }
            Err(err) => {
                self.status_line = format!("Write failed: {err}");
                self.coder_vis.status_banner = self.status_line.clone();
                self.coder_vis.push_feed(self.status_line.clone());
            }
        }
    }

    fn drain_async_events(&mut self) {
        while let Ok(ev) = self.engine_rx.try_recv() {
            match ev {
                EngineUiEvent::StageStarted(st) => {
                    self.status_line =
                        format!("{} ({})...", st.stage_name, st.provider.short_name());
                    self.coder_vis.push_feed(format!(
                        "Started {} via {}",
                        st.stage_name,
                        st.provider.short_name()
                    ));
                    if let Some(existing) =
                        self.stages.iter_mut().find(|s| s.stage_id == st.stage_id)
                    {
                        *existing = st;
                    } else {
                        self.stages.push(st);
                    }
                }
                EngineUiEvent::StageProgress {
                    stage_id,
                    provider,
                    event,
                } => {
                    if !event.stream_delta.is_empty() {
                        self.live_provider_streams
                            .entry(provider)
                            .or_default()
                            .push_str(&event.stream_delta);
                        if let Some(st) = self.stages.iter_mut().find(|s| s.stage_id == stage_id) {
                            st.provider = provider;
                            st.response.success = true;
                            st.response.content.push_str(&event.stream_delta);
                        }
                    }
                    if !event.message.is_empty() {
                        self.status_line =
                            format!("{}: {}", provider.short_name(), event.message);
                        if self.coder_vis.phase == VisualizerPhase::CoderRunning {
                            self.coder_vis.push_feed(&event.message);
                        }
                    }
                }
                EngineUiEvent::StageCompleted { turn_id, stage } => {
                    self.history_store.checkpoint_stage(&turn_id, &stage);
                    self.coder_vis.push_feed(format!(
                        "{} finished ({:?}, {:.1}s)",
                        stage.stage_name,
                        stage.status,
                        stage.response.latency_ms as f64 / 1000.0
                    ));
                    if let Some(existing) = self
                        .stages
                        .iter_mut()
                        .find(|s| s.stage_id == stage.stage_id)
                    {
                        *existing = stage;
                    } else {
                        self.stages.push(stage);
                    }
                }
                EngineUiEvent::AwaitingCoderApproval {
                    blueprint_stage,
                    reply_tx,
                } => {
                    self.final_markdown = blueprint_stage.response.content.clone();
                    self.status_line =
                        "Paused after Stage 1 — Review blueprint and click Approve & Run Coder."
                            .to_string();
                    self.pending_approval = Some(PendingApprovalBanner {
                        blueprint_markdown: blueprint_stage.response.content,
                        coder_note: String::new(),
                        reply_tx,
                    });
                }
                EngineUiEvent::RunFinished {
                    turn_id,
                    prompt,
                    is_approved_coder_pass,
                    result,
                } => {
                    self.is_running = false;
                    self.pending_approval = None;
                    self.history_store.finalize_turn(&turn_id, &prompt, &result);

                    self.final_markdown = result.final_markdown.clone();
                    self.stages = result.stages.clone();
                    self.proposed_changes = result.proposed_changes.clone();
                    for (prov, md) in &result.provider_markdown {
                        self.live_provider_streams.insert(*prov, md.clone());
                    }
                    self.run_metrics_badge = format!(
                        "{} in / {} out tok ({} cached) · ${:.4} · {:.1}s",
                        result.total_input_tokens,
                        result.total_output_tokens,
                        result.total_cached_input_tokens,
                        result.total_estimated_cost_usd,
                        result.total_latency_ms as f64 / 1000.0
                    );

                    if is_approved_coder_pass {
                        self.coder_vis.last_duration_ms = result.total_latency_ms;
                        self.coder_vis.started_at = None;
                        if result.success && !self.proposed_changes.is_empty() {
                            self.rebuild_visualizer_cards();
                            let target_dir = self
                                .coder_vis
                                .effective_target_dir(&self.config_store.state.workspace_root);
                            if self.config_store.state.auto_apply_approved_coder_changes
                                && !target_dir.is_empty()
                            {
                                let changes_copy = self.proposed_changes.clone();
                                self.apply_changes_to_directory(
                                    Path::new(&target_dir),
                                    &changes_copy,
                                    false,
                                );
                            } else {
                                self.coder_vis.phase = VisualizerPhase::StagedForReview;
                                self.coder_vis.status_banner = format!(
                                    "Staged {} changed file(s) — review diff and click 'Write Changes Now'.",
                                    self.proposed_changes.len()
                                );
                            }
                        } else if !result.success {
                            self.coder_vis.phase = VisualizerPhase::Failed;
                            self.coder_vis.status_banner = result.error_summary.clone();
                        } else {
                            self.coder_vis.phase = VisualizerPhase::StagedForReview;
                            self.coder_vis.status_banner =
                                "Coder finished with no `### FILE:` code blocks emitted."
                                    .to_string();
                        }
                    } else {
                        self.rebuild_visualizer_cards();
                    }

                    self.status_line = if result.cancelled {
                        "Run stopped by user.".to_string()
                    } else if result.success {
                        format!(
                            "Completed ({} proposed file change(s))",
                            self.proposed_changes.len()
                        )
                    } else {
                        format!("Run finished with errors: {}", result.error_summary)
                    };
                }
                EngineUiEvent::WorktreeCreated(res) => match res {
                    Ok(wt) => {
                        let msg = format!(
                            "Created isolated Git worktree '{}' on branch '{}'",
                            wt.path.display(),
                            wt.branch
                        );
                        self.coder_vis.active_worktree_path = Some(wt.path);
                        self.coder_vis.status_banner = msg.clone();
                        self.coder_vis.push_feed(msg.clone());
                        self.status_line = msg;
                        self.refresh_workspace_and_worktrees();
                    }
                    Err(e) => {
                        self.coder_vis.status_banner = e.clone();
                        self.status_line = e;
                    }
                },
                EngineUiEvent::GitCommitFinished(res) => match res {
                    Ok(msg) => {
                        self.coder_vis.commit_message.clear();
                        self.coder_vis.status_banner = msg.clone();
                        self.coder_vis.push_feed(msg.clone());
                        self.status_line = msg;
                        self.refresh_workspace_and_worktrees();
                    }
                    Err(e) => {
                        self.coder_vis.status_banner = e.clone();
                        self.status_line = e;
                    }
                },
            }
        }

        while let Ok(dev) = self.dlg_rx.try_recv() {
            match dev {
                DialogAsyncEvent::CliAuthChecked(prov, st) => {
                    self.models_dlg.cli_statuses.insert(prov, st);
                }
                DialogAsyncEvent::ModelsDiscovered {
                    provider,
                    models,
                    source,
                    error,
                } => {
                    self.models_dlg.busy_providers.insert(provider, false);
                    if !models.is_empty() {
                        let first_id = models
                            .iter()
                            .find(|m| m.id != "auto")
                            .or_else(|| models.first())
                            .map(|m| m.id.clone())
                            .unwrap_or_default();
                        let cfg = self.config_store.state.provider_config_mut(provider);
                        if cfg.model_id.trim().is_empty() && !first_id.is_empty() {
                            cfg.model_id = first_id;
                            self.config_store.save_to_disk();
                        }
                        self.models_dlg.discovered.insert(provider, models);
                        self.models_dlg
                            .status_notes
                            .insert(provider, (format!("Loaded models via {source}"), true));
                    } else if !error.is_empty() {
                        self.models_dlg
                            .status_notes
                            .insert(provider, (error, false));
                    }
                }
                DialogAsyncEvent::ModelTestFinished {
                    provider,
                    status,
                    ok,
                } => {
                    self.models_dlg.busy_providers.insert(provider, false);
                    self.models_dlg.status_notes.insert(provider, (status, ok));
                }
                DialogAsyncEvent::OAuthFinished {
                    provider,
                    status,
                    ok,
                } => {
                    self.models_dlg.busy_providers.insert(provider, false);
                    self.models_dlg.status_notes.insert(provider, (status, ok));
                }
                DialogAsyncEvent::SshProgress(msg) => {
                    self.ssh_dlg.status_text = msg;
                }
                DialogAsyncEvent::SshTestFinished(res) => {
                    self.ssh_dlg.busy = false;
                    match res {
                        Ok(msg) => {
                            self.ssh_dlg.status_text = msg;
                            self.ssh_dlg.is_error = false;
                        }
                        Err(err) => {
                            self.ssh_dlg.status_text = err;
                            self.ssh_dlg.is_error = true;
                        }
                    }
                }
                DialogAsyncEvent::SshBrowseFinished(res) => {
                    self.ssh_dlg.busy = false;
                    match res {
                        Ok(browser) => {
                            self.ssh_dlg.status_text = format!(
                                "Browsing {} ({} subfolders)",
                                browser.resolved_path,
                                browser.entries.len()
                            );
                            self.ssh_dlg.is_error = false;
                            self.ssh_dlg.remote_browser = Some(browser);
                        }
                        Err(err) => {
                            self.ssh_dlg.status_text = err;
                            self.ssh_dlg.is_error = true;
                        }
                    }
                }
                DialogAsyncEvent::SshMountFinished(res) => {
                    self.ssh_dlg.busy = false;
                    match res {
                        Ok(active) => {
                            let path_str = active.local_mount_path.to_string_lossy().to_string();
                            self.config_store.set_workspace_root(&path_str);
                            self.coder_vis.active_worktree_path = None;
                            self.ssh_dlg.status_text = active.status_note.clone();
                            self.ssh_dlg.is_error = false;
                            self.status_line = active.status_note;
                            self.refresh_workspace_and_worktrees();
                        }
                        Err(err) => {
                            self.ssh_dlg.status_text = err;
                            self.ssh_dlg.is_error = true;
                        }
                    }
                }
                DialogAsyncEvent::LocalFolderPicked(folder) => {
                    self.local_browser.open = false;
                    self.set_workspace_folder(folder);
                }
                DialogAsyncEvent::FilesAttached(files) => {
                    for f in files {
                        if let Ok(content) = fs::read_to_string(&f) {
                            let label = f
                                .file_name()
                                .and_then(|s| s.to_str())
                                .unwrap_or("file")
                                .to_string();
                            self.attachments
                                .push(ContextAttachment::from_file(label, &f, content));
                        }
                    }
                    self.status_line = format!(
                        "{} file(s) attached to prompt context.",
                        self.attachments.len()
                    );
                }
                DialogAsyncEvent::SshKeyPicked(key_path) => {
                    self.ssh_dlg.draft.identity_file = key_path.to_string_lossy().to_string();
                }
            }
        }
    }

    fn set_workspace_folder(&mut self, dir: PathBuf) {
        let dir_str = dir.to_string_lossy().to_string();
        self.config_store.set_workspace_root(&dir_str);
        self.coder_vis.active_worktree_path = None;
        self.status_line = format!("Active workspace: {dir_str}");
        self.refresh_workspace_and_worktrees();
    }

    fn handle_coder_tab_actions(&mut self, actions: Vec<CoderTabAction>, ctx: &egui::Context) {
        for act in actions {
            match act {
                CoderTabAction::RefreshWorkspaceAndWorktrees => {
                    self.refresh_workspace_and_worktrees();
                }
                CoderTabAction::SelectWorktree(path) => {
                    self.coder_vis.active_worktree_path = Some(path);
                    self.refresh_workspace_and_worktrees();
                }
                CoderTabAction::CreateWorktree { name } => {
                    let ws = self.config_store.state.workspace_root.clone();
                    if ws.trim().is_empty() {
                        continue;
                    }
                    self.coder_vis.status_banner = format!("Creating Git worktree '{name}'...");
                    let svc = Arc::clone(&self.worktree_service);
                    let tx = self.engine_tx.clone();
                    let egui_ctx = ctx.clone();
                    std::thread::spawn(move || {
                        let res = svc.create_worktree(Path::new(&ws), &name, None);
                        let _ = tx.send(EngineUiEvent::WorktreeCreated(res));
                        egui_ctx.request_repaint();
                    });
                }
                CoderTabAction::RemoveCurrentWorktree => {
                    let ws = self.config_store.state.workspace_root.clone();
                    if let Some(wt_path) = self.coder_vis.active_worktree_path.clone() {
                        match self
                            .worktree_service
                            .remove_worktree(Path::new(&ws), &wt_path)
                        {
                            Ok(msg) => {
                                self.coder_vis.active_worktree_path = None;
                                self.coder_vis.status_banner = msg.clone();
                                self.status_line = msg;
                                self.refresh_workspace_and_worktrees();
                            }
                            Err(e) => {
                                self.coder_vis.status_banner = e;
                            }
                        }
                    }
                }
                CoderTabAction::ApplyWorktreeToMain => {
                    let ws = self.config_store.state.workspace_root.clone();
                    if let Some(wt_path) = self.coder_vis.active_worktree_path.clone() {
                        match self.worktree_service.apply_worktree_to_main(
                            Path::new(&ws),
                            &wt_path,
                            &self.workspace_service,
                            Some(&self.ssh_service),
                            false,
                        ) {
                            Ok(outcome) => {
                                if !outcome.requires_confirmation.is_empty() {
                                    let _ = self.worktree_service.apply_worktree_to_main(
                                        Path::new(&ws),
                                        &wt_path,
                                        &self.workspace_service,
                                        Some(&self.ssh_service),
                                        true,
                                    );
                                }
                                let msg = format!(
                                    "Applied {} worktree file(s) to main checkout (Undoable).",
                                    outcome.applied_files.len()
                                );
                                self.coder_vis.status_banner = msg.clone();
                                self.coder_vis.push_feed(msg.clone());
                                self.status_line = msg;
                                self.refresh_workspace_and_worktrees();
                            }
                            Err(e) => {
                                self.coder_vis.status_banner = e;
                            }
                        }
                    }
                }
                CoderTabAction::ApplyProposedChanges => {
                    let target = self
                        .coder_vis
                        .effective_target_dir(&self.config_store.state.workspace_root);
                    if target.is_empty() {
                        self.open_local_folder_picker();
                    } else {
                        let changes_copy = self.proposed_changes.clone();
                        self.apply_changes_to_directory(Path::new(&target), &changes_copy, false);
                    }
                }
                CoderTabAction::UndoLastWrite => {
                    let ssh_ref = Arc::clone(&self.ssh_service);
                    let hook =
                        |root: &Path, synced: &[FileWriteRequest]| -> Result<String, String> {
                            ssh_ref.push_changes_to_remote_if_mirrored(root, synced)
                        };
                    match self.workspace_service.undo_last(Some(&hook)) {
                        Ok(undo) => {
                            let msg = format!(
                                "Reverted {} file(s) ({})",
                                undo.restored_files.len(),
                                undo.label
                            );
                            self.coder_vis.phase = VisualizerPhase::Reverted;
                            self.coder_vis.status_banner = msg.clone();
                            self.coder_vis.push_feed(msg.clone());
                            self.status_line = msg;
                            self.refresh_workspace_and_worktrees();
                        }
                        Err(e) => {
                            self.coder_vis.status_banner = e;
                        }
                    }
                }
                CoderTabAction::ToggleAutoApply(val) => {
                    self.config_store.state.auto_apply_approved_coder_changes = val;
                    self.config_store.save_to_disk();
                }
                CoderTabAction::AttachWorkspaceFile(rel) => {
                    let target = self
                        .coder_vis
                        .effective_target_dir(&self.config_store.state.workspace_root);
                    let full = Path::new(&target).join(&rel);
                    if let Ok(content) = fs::read_to_string(&full) {
                        if !self.attachments.iter().any(|a| a.label == rel) {
                            self.attachments
                                .push(ContextAttachment::from_file(rel.clone(), &full, content));
                            self.status_line = format!("Attached '{rel}' to prompt context.");
                        }
                    }
                }
                CoderTabAction::PreviewWorkspaceFile(rel) => {
                    let target = self
                        .coder_vis
                        .effective_target_dir(&self.config_store.state.workspace_root);
                    let full = Path::new(&target).join(&rel);
                    if let Ok(content) = fs::read_to_string(&full) {
                        self.coder_vis.previewed_workspace_file = Some((rel, content));
                    }
                }
                CoderTabAction::CommitBranch { push_to_origin } => {
                    let target = self
                        .coder_vis
                        .effective_target_dir(&self.config_store.state.workspace_root);
                    if target.is_empty() {
                        continue;
                    }
                    let msg = self.coder_vis.commit_message.clone();
                    let allow_main = self.coder_vis.allow_push_to_main_override;
                    let svc = Arc::clone(&self.worktree_service);
                    let tx = self.engine_tx.clone();
                    let egui_ctx = ctx.clone();
                    self.coder_vis.status_banner = if push_to_origin {
                        "Committing and pushing branch to origin...".to_string()
                    } else {
                        "Committing changes to branch...".to_string()
                    };
                    std::thread::spawn(move || {
                        let res = svc.commit_and_push_branch(
                            Path::new(&target),
                            &msg,
                            push_to_origin,
                            allow_main,
                        );
                        let _ = tx.send(EngineUiEvent::GitCommitFinished(res));
                        egui_ctx.request_repaint();
                    });
                }
                CoderTabAction::RunApprovedCoderNow => {
                    self.start_approved_coder_pass(ctx);
                }
            }
        }
    }

    fn open_local_folder_picker(&mut self) {
        let start_dir = if !self.config_store.state.workspace_root.trim().is_empty() {
            PathBuf::from(self.config_store.state.workspace_root.trim())
        } else {
            dirs::home_dir().unwrap_or_else(|| PathBuf::from("."))
        };
        self.navigate_local_browser(&start_dir);
        self.local_browser.open = true;
    }

    fn spawn_os_folder_picker(&self, ctx: &egui::Context) {
        let tx = self.dlg_tx.clone();
        let egui_ctx = ctx.clone();
        let start_dir = if !self.config_store.state.workspace_root.trim().is_empty() {
            Some(PathBuf::from(self.config_store.state.workspace_root.trim()))
        } else {
            dirs::home_dir()
        };
        std::thread::spawn(move || {
            let mut dlg = rfd::FileDialog::new();
            if let Some(d) = start_dir.filter(|p| p.is_dir()) {
                dlg = dlg.set_directory(d);
            }
            if let Some(folder) = dlg.pick_folder() {
                let _ = tx.send(DialogAsyncEvent::LocalFolderPicked(folder));
                egui_ctx.request_repaint();
            }
        });
    }

    fn spawn_os_file_picker(&self, ctx: &egui::Context) {
        let tx = self.dlg_tx.clone();
        let egui_ctx = ctx.clone();
        let start_dir = if !self.config_store.state.workspace_root.trim().is_empty() {
            Some(PathBuf::from(self.config_store.state.workspace_root.trim()))
        } else {
            dirs::home_dir()
        };
        std::thread::spawn(move || {
            let mut dlg = rfd::FileDialog::new();
            if let Some(d) = start_dir.filter(|p| p.is_dir()) {
                dlg = dlg.set_directory(d);
            }
            if let Some(files) = dlg.pick_files() {
                let _ = tx.send(DialogAsyncEvent::FilesAttached(files));
                egui_ctx.request_repaint();
            }
        });
    }

    fn navigate_local_browser(&mut self, dir: &Path) {
        match browse_local_directories(dir) {
            Ok((canon, parent, entries)) => {
                self.local_browser.current_dir = canon;
                self.local_browser.parent_dir = parent;
                self.local_browser.entries = entries;
                self.local_browser.error.clear();
            }
            Err(e) => {
                self.local_browser.error = e;
            }
        }
    }

    fn render_local_folder_browser_modal(&mut self, ctx: &egui::Context, pal: &StudioPalette) {
        if !self.local_browser.open {
            return;
        }
        let mut keep_open = true;
        let mut close_clicked = false;
        let mut chosen_dir: Option<PathBuf> = None;
        let mut nav_dir: Option<PathBuf> = None;
        let mut launch_os_finder = false;

        egui::Window::new("📂 Select Local Workspace Directory")
            .open(&mut keep_open)
            .order(egui::Order::Foreground)
            .collapsible(false)
            .fade_out(false)
            .resizable(true)
            .vscroll(true)
            .pivot(egui::Align2::CENTER_CENTER)
            .default_pos(ctx.screen_rect().center())
            .constrain(true)
            .default_width(560.0)
            .max_height((ctx.screen_rect().height() - 100.0).max(340.0))
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(pal.bg_card)
                    .stroke(Stroke::new(1.5_f32, pal.accent)),
            )
            .show(ctx, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new(self.local_browser.current_dir.to_string_lossy())
                            .monospace()
                            .strong()
                            .color(pal.accent),
                    );
                });
                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    if let Some(ref p) = self.local_browser.parent_dir {
                        if ui.button("⬆ Parent Folder").clicked() {
                            nav_dir = Some(p.clone());
                        }
                    }
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new("✓ Open This Folder")
                                    .color(Color32::WHITE)
                                    .strong(),
                            )
                            .fill(pal.accent),
                        )
                        .clicked()
                    {
                        chosen_dir = Some(self.local_browser.current_dir.clone());
                    }
                    if ui
                        .button("🖥 System Finder / OS Dialog...")
                        .on_hover_text("Open native macOS Finder / OS directory chooser")
                        .clicked()
                    {
                        launch_os_finder = true;
                    }
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui.button("Cancel").clicked() {
                            close_clicked = true;
                        }
                    });
                });
                if !self.local_browser.error.is_empty() {
                    ui.label(RichText::new(&self.local_browser.error).color(pal.danger));
                }
                ui.separator();
                egui::ScrollArea::vertical()
                    .id_salt("local_dir_browser_scroll")
                    .max_height(300.0)
                    .show(ui, |ui| {
                        for entry in &self.local_browser.entries {
                            let icon = if entry.is_git_repo { "🌿 [git]" } else { "📁" };
                            if ui
                                .selectable_label(false, format!("{icon} {}", entry.name))
                                .clicked()
                            {
                                nav_dir = Some(entry.path.clone());
                            }
                        }
                    });
            });

        if launch_os_finder {
            self.spawn_os_folder_picker(ctx);
        }
        if let Some(nd) = nav_dir {
            self.navigate_local_browser(&nd);
        }
        if let Some(chosen) = chosen_dir {
            self.set_workspace_folder(chosen);
            keep_open = false;
        }
        if !keep_open || close_clicked {
            self.local_browser.open = false;
        }
    }

    pub fn any_modal_open(&self) -> bool {
        self.models_dlg.open
            || self.ssh_dlg.open
            || self.skills_dlg.open
            || self.snippet_dlg.open
            || self.protected_modal.open
            || self.local_browser.open
    }

    /// Filters out stray out-of-window `PointerMoved` jumps (e.g. `-2560px` on secondary macOS
    /// displays when `NSEvent::pressedMouseButtons() != 0` in `winit 0.30`) and stray `PointerGone`
    /// events during active mouse presses so `egui` never cancels button clicks.
    pub fn sanitize_raw_input(&mut self, raw_input: &mut egui::RawInput) {
        let Some(screen) = raw_input.screen_rect else {
            return;
        };
        let has_button_event = raw_input
            .events
            .iter()
            .any(|e| matches!(e, egui::Event::PointerButton { .. }));

        let old_events = std::mem::take(&mut raw_input.events);
        let mut clean = Vec::with_capacity(old_events.len());

        for ev in old_events {
            match ev {
                egui::Event::PointerMoved(pos) => {
                    if screen.contains(pos) {
                        self.last_valid_pointer_pos = Some(pos);
                        clean.push(egui::Event::PointerMoved(pos));
                    } else {
                        let press_active = self
                            .active_press_origin
                            .map(|(_, t)| t.elapsed().as_millis() < 1500)
                            .unwrap_or(false);
                        let huge_jump = self
                            .last_valid_pointer_pos
                            .map(|lp| lp.distance(pos) > 350.0)
                            .unwrap_or(false);
                        if press_active || has_button_event || huge_jump {
                            // Drop stray multi-display out-of-window CursorMoved glitch
                            continue;
                        }
                        clean.push(egui::Event::PointerMoved(pos));
                    }
                }
                egui::Event::PointerGone => {
                    let press_active = self
                        .active_press_origin
                        .map(|(_, t)| t.elapsed().as_millis() < 1500)
                        .unwrap_or(false);
                    if press_active || has_button_event {
                        continue;
                    }
                    clean.push(egui::Event::PointerGone);
                }
                egui::Event::PointerButton {
                    mut pos,
                    button,
                    pressed,
                    modifiers,
                } => {
                    if !screen.contains(pos) {
                        if let Some(valid) = self
                            .active_press_origin
                            .map(|(p, _)| p)
                            .or(self.last_valid_pointer_pos)
                        {
                            if !pressed || valid.distance(pos) > 350.0 {
                                pos = valid;
                            }
                        }
                    } else {
                        self.last_valid_pointer_pos = Some(pos);
                    }

                    if button == egui::PointerButton::Primary {
                        if pressed && screen.contains(pos) {
                            self.active_press_origin = Some((pos, Instant::now()));
                        } else if !pressed {
                            self.active_press_origin = None;
                        }
                    }
                    clean.push(egui::Event::PointerButton {
                        pos,
                        button,
                        pressed,
                        modifiers,
                    });
                }
                other => clean.push(other),
            }
        }
        raw_input.events = clean;
    }

    pub fn render_ui(&mut self, ctx: &egui::Context) {
        self.drain_async_events();

        let dark = self.is_dark();
        if self.last_theme_applied != Some(dark) {
            apply_studio_theme(ctx, dark);
            self.last_theme_applied = Some(dark);
        }
        let pal = StudioPalette::for_theme(dark);

        // Global keyboard shortcuts
        let cmd_enter = ctx.input(|i| {
            (i.modifiers.command || i.modifiers.ctrl) && i.key_pressed(Key::Enter)
        });
        let cmd_shift_g = ctx.input(|i| {
            (i.modifiers.command || i.modifiers.ctrl)
                && i.modifiers.shift
                && i.key_pressed(Key::G)
        });
        let cmd_n = ctx.input(|i| {
            i.modifiers.matches_logically(Modifiers::COMMAND) && i.key_pressed(Key::N)
        });
        let esc_pressed = ctx.input(|i| i.key_pressed(Key::Escape));

        if cmd_enter && !self.is_running {
            self.start_orchestration(ctx);
        } else if cmd_shift_g && !self.is_running {
            self.start_approved_coder_pass(ctx);
        } else if cmd_n && !self.is_running {
            let ws = self.config_store.state.workspace_root.clone();
            let mode = self.config_store.state.default_mode;
            self.history_store.create_new_session(&ws, mode);
            self.prompt_text.clear();
            self.final_markdown.clear();
            self.stages.clear();
            self.proposed_changes.clear();
        } else if esc_pressed && self.is_running {
            self.active_cancel.store(true, Ordering::Relaxed);
            self.status_line = "Stopping active orchestration...".to_string();
        }

        // TOP HEADER BAR
        egui::TopBottomPanel::top("studio_top_bar")
            .frame(
                egui::Frame::new()
                    .fill(pal.bg_panel)
                    .stroke(Stroke::new(1.0_f32, pal.border))
                    .inner_margin(egui::Margin::symmetric(12, 8)),
            )
            .show(ctx, |ui| {
                let header_w = ui.available_width();
                let mut open_models_for: Option<Option<ModelProviderType>> = None;
                let mut open_ssh = false;
                let mut open_skills = false;
                let mut toggle_theme = false;

                let render_top_action_buttons = |ui: &mut egui::Ui,
                                                 open_models_for: &mut Option<Option<ModelProviderType>>,
                                                 open_ssh: &mut bool,
                                                 open_skills: &mut bool,
                                                 toggle_theme: &mut bool,
                                                 ssh_btn_text: &str,
                                                 rtl: bool| {
                    if rtl {
                        let theme_label = if dark { "☀ Light" } else { "🌙 Dark" };
                        if ui.button(theme_label).clicked() {
                            *toggle_theme = true;
                        }
                        if ui.button("🛡 Skills & Settings").clicked() {
                            *open_skills = true;
                        }
                        if ui.button(ssh_btn_text).clicked() {
                            *open_ssh = true;
                        }
                        if ui.button("⚙ Configure Models").clicked() {
                            *open_models_for = Some(None);
                        }
                    } else {
                        if ui.button("⚙ Configure Models").clicked() {
                            *open_models_for = Some(None);
                        }
                        if ui.button(ssh_btn_text).clicked() {
                            *open_ssh = true;
                        }
                        if ui.button("🛡 Skills & Settings").clicked() {
                            *open_skills = true;
                        }
                        let theme_label = if dark { "☀ Light" } else { "🌙 Dark" };
                        if ui.button(theme_label).clicked() {
                            *toggle_theme = true;
                        }
                    }
                };

                let ssh_btn_text = if let Some(active) = self.ssh_service.active_mount() {
                    format!("🌐 SSH: {}", active.profile.effective_label())
                } else {
                    "🌐 SSH Remote".to_string()
                };

                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new("⚡ Tri-Model AI Studio")
                            .size(16.5)
                            .strong()
                            .color(pal.text_primary),
                    );
                    draw_pill_badge(
                        ui,
                        "Pure Rust v2.0",
                        pal.accent,
                        tint_bg(pal.accent, pal.dark),
                    );

                    ui.separator();

                    // Live Model Status Pills (clickable -> opens Configure AI Models for that provider)
                    for prov in ModelProviderType::ALL {
                        let cfg = self.config_store.state.provider_config(prov);
                        let p_col = if cfg.enabled {
                            provider_color(prov, pal.dark)
                        } else {
                            pal.text_muted
                        };
                        let mode_short = match cfg.connection_mode {
                            crate::model::ConnectionMode::LocalCli => "CLI",
                            crate::model::ConnectionMode::RestApi => "API",
                            crate::model::ConnectionMode::OauthBrowser => "OAuth",
                        };
                        let pill_txt = if cfg.enabled {
                            format!("● {} ({mode_short})", prov.short_name())
                        } else {
                            format!("○ {} (off)", prov.short_name())
                        };
                        let pill_btn = egui::Button::new(
                            RichText::new(&pill_txt).size(11.5).strong().color(p_col),
                        )
                        .fill(tint_bg(p_col, pal.dark))
                        .stroke(Stroke::new(1.0_f32, p_col.gamma_multiply(0.45)))
                        .corner_radius(CornerRadius::same(10));
                        if ui
                            .add(pill_btn)
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .on_hover_text(format!(
                                "Click to configure {} connection, CLI path, API key, or OAuth",
                                prov.full_name()
                            ))
                            .clicked()
                        {
                            open_models_for = Some(Some(prov));
                        }
                    }

                    if header_w >= 1140.0 {
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            render_top_action_buttons(
                                ui,
                                &mut open_models_for,
                                &mut open_ssh,
                                &mut open_skills,
                                &mut toggle_theme,
                                &ssh_btn_text,
                                true,
                            );
                        });
                    }
                });

                if header_w < 1140.0 {
                    ui.add_space(4.0);
                    ui.horizontal_wrapped(|ui| {
                        render_top_action_buttons(
                            ui,
                            &mut open_models_for,
                            &mut open_ssh,
                            &mut open_skills,
                            &mut toggle_theme,
                            &ssh_btn_text,
                            false,
                        );
                    });
                }

                if toggle_theme {
                    self.config_store.state.dark_theme = Some(!dark);
                    self.config_store.save_to_disk();
                    ctx.request_repaint();
                }
                if open_skills {
                    self.skills_dlg.open = true;
                    ctx.request_repaint();
                }
                if open_ssh {
                    self.ssh_dlg.open = true;
                    ctx.request_repaint();
                }
                if let Some(maybe_prov) = open_models_for {
                    if let Some(p) = maybe_prov {
                        self.models_dlg.selected_provider = p;
                    }
                    self.models_dlg.open = true;
                    ctx.request_repaint();
                }

                ui.add_space(5.0);

                // Second Header Strip: Orchestration Workflow + Role Assignments + Send to Coder & Worktree
                let mut trigger_approve = false;
                let can_approve =
                    !self.is_running && !self.current_approvable_markdown().trim().is_empty();

                ui.horizontal_wrapped(|ui| {
                    let mut cfg_changed = false;
                    ui.label(RichText::new("Workflow:").color(pal.text_muted).strong());
                    egui::ComboBox::from_id_salt("top_workflow_mode")
                        .width(215.0)
                        .selected_text(self.config_store.state.default_mode.short_title())
                        .show_ui(ui, |ui| {
                            for m in OrchestrationMode::ALL {
                                if ui
                                    .selectable_value(
                                        &mut self.config_store.state.default_mode,
                                        m,
                                        m.short_title(),
                                    )
                                    .on_hover_text(m.description())
                                    .changed()
                                {
                                    cfg_changed = true;
                                }
                            }
                        });

                    ui.separator();
                    cfg_changed |= role_combo(
                        ui,
                        "Architect",
                        &mut self.config_store.state.architect_role,
                    );
                    cfg_changed |=
                        role_combo(ui, "Coder", &mut self.config_store.state.coder_role);
                    cfg_changed |=
                        role_combo(ui, "Reviewer", &mut self.config_store.state.reviewer_role);
                    cfg_changed |= role_combo(
                        ui,
                        "Finalizer",
                        &mut self.config_store.state.synthesizer_role,
                    );

                    if cfg_changed {
                        self.coder_vis.active_coder = self.config_store.state.coder_role;
                        self.config_store.save_to_disk();
                    }

                    if header_w >= 1160.0 {
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if ui
                                .add_enabled(
                                    can_approve,
                                    egui::Button::new(
                                        RichText::new("✓ Send to Coder & Worktree")
                                            .color(Color32::WHITE)
                                            .strong(),
                                    )
                                    .fill(pal.success),
                                )
                                .on_hover_text("Approve the visible output/audit/plan and let the Coder model generate & apply file diffs in your workspace or isolated Git worktree (Cmd/Ctrl+Shift+G)")
                                .clicked()
                            {
                                trigger_approve = true;
                            }
                        });
                    } else if ui
                        .add_enabled(
                            can_approve,
                            egui::Button::new(
                                RichText::new("✓ Send to Coder & Worktree")
                                    .color(Color32::WHITE)
                                    .strong(),
                            )
                            .fill(pal.success),
                        )
                        .on_hover_text("Approve the visible output/audit/plan and let the Coder model generate & apply file diffs in your workspace or isolated Git worktree (Cmd/Ctrl+Shift+G)")
                        .clicked()
                    {
                        trigger_approve = true;
                    }
                });

                if trigger_approve {
                    self.start_approved_coder_pass(ctx);
                }
            });

        // BOTTOM STATUS BAR
        egui::TopBottomPanel::bottom("studio_status_bar")
            .frame(
                egui::Frame::new()
                    .fill(pal.bg_panel)
                    .stroke(Stroke::new(1.0_f32, pal.border))
                    .inner_margin(egui::Margin::symmetric(12, 5)),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    let dot_col = if self.is_running {
                        pal.success
                    } else {
                        pal.accent
                    };
                    ui.label(RichText::new("●").color(dot_col));
                    ui.label(RichText::new(&self.status_line).size(12.0));
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if !self.run_metrics_badge.is_empty() {
                            ui.label(
                                RichText::new(&self.run_metrics_badge)
                                    .monospace()
                                    .size(11.5)
                                    .color(pal.text_muted),
                            );
                        }
                    });
                });
            });

        // LEFT SIDEBAR: Sessions/History + Workspace/Attachments + Prompt Composer
        egui::SidePanel::left("studio_left_sidebar")
            .resizable(true)
            .default_width(355.0)
            .width_range(290.0..=520.0)
            .frame(
                egui::Frame::new()
                    .fill(pal.bg_panel)
                    .stroke(Stroke::new(1.0_f32, pal.border))
                    .inner_margin(egui::Margin::same(10)),
            )
            .show(ctx, |ui| {
                // 1. Persistent Sessions & Saved Run History
                ui.horizontal(|ui| {
                    ui.label(RichText::new("🗂 Sessions & History").strong());
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui
                            .small_button("🗑")
                            .on_hover_text("Delete current session")
                            .clicked()
                        {
                            let cur_id = self.history_store.root.active_session_id.clone();
                            let ws = self.config_store.state.workspace_root.clone();
                            self.history_store.delete_session(&cur_id, &ws);
                            self.prompt_text.clear();
                            self.final_markdown.clear();
                            self.stages.clear();
                            self.proposed_changes.clear();
                        }
                        if ui
                            .small_button("➕ New")
                            .on_hover_text("Start a fresh session (Cmd/Ctrl+N)")
                            .clicked()
                        {
                            let ws = self.config_store.state.workspace_root.clone();
                            let mode = self.config_store.state.default_mode;
                            self.history_store.create_new_session(&ws, mode);
                            self.prompt_text.clear();
                            self.final_markdown.clear();
                            self.stages.clear();
                            self.proposed_changes.clear();
                        }
                    });
                });

                let active_sess_label = self
                    .history_store
                    .active_session()
                    .map(|s| s.display_label())
                    .unwrap_or_else(|| "New Session".to_string());
                let sess_list: Vec<(String, String)> = self
                    .history_store
                    .root
                    .sessions
                    .iter()
                    .map(|s| (s.id.clone(), s.display_label()))
                    .collect();

                let mut switch_to_sess = None;
                egui::ComboBox::from_id_salt("session_selector_combo")
                    .width(ui.available_width())
                    .selected_text(active_sess_label)
                    .show_ui(ui, |ui| {
                        for (sid, label) in &sess_list {
                            if ui
                                .selectable_label(
                                    self.history_store.root.active_session_id == *sid,
                                    label,
                                )
                                .clicked()
                            {
                                switch_to_sess = Some(sid.clone());
                            }
                        }
                    });
                if let Some(sid) = switch_to_sess {
                    self.history_store.root.active_session_id = sid;
                    self.history_store.save_to_disk();
                    if let Some(sess) = self.history_store.active_session().cloned() {
                        self.prompt_text = sess.draft_prompt;
                        if let Some(first_turn) = sess.turns.first() {
                            self.load_saved_turn(first_turn);
                        } else {
                            self.final_markdown.clear();
                            self.stages.clear();
                            self.proposed_changes.clear();
                        }
                    }
                }

                // Clickable turns inside current session
                let turns_snapshot: Vec<SavedTurn> = self
                    .history_store
                    .active_session()
                    .map(|s| s.turns.clone())
                    .unwrap_or_default();
                if !turns_snapshot.is_empty() {
                    egui::ScrollArea::vertical()
                        .id_salt("session_turns_scroll")
                        .max_height(88.0)
                        .show(ui, |ui| {
                            for turn in &turns_snapshot {
                                if ui
                                    .selectable_label(false, turn.display_label())
                                    .on_hover_text("Click to restore this run's synthesis, model tabs, timeline & diffs")
                                    .clicked()
                                {
                                    self.load_saved_turn(turn);
                                }
                            }
                        });
                }

                ui.separator();

                // 2. Workspace Directory & Context Attachments
                ui.label(RichText::new("📁 Workspace & Context").strong());
                ui.add_space(2.0);
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .small_button("📂 Open Folder...")
                        .on_hover_text("Select local Git repository or workspace directory")
                        .clicked()
                    {
                        self.open_local_folder_picker();
                        ctx.request_repaint();
                    }
                    if ui
                        .small_button("🖥 Finder...")
                        .on_hover_text("Open native macOS Finder / OS directory dialog")
                        .clicked()
                    {
                        self.spawn_os_folder_picker(ctx);
                    }
                    if ui
                        .small_button("🌐 SSH Mount...")
                        .on_hover_text("Mount remote directory over OpenSSH or SSHFS")
                        .clicked()
                    {
                        self.ssh_dlg.open = true;
                        ctx.request_repaint();
                    }
                });

                let ws_display = if self.config_store.state.workspace_root.trim().is_empty() {
                    "(No folder selected — click Open Folder or SSH Mount)".to_string()
                } else {
                    self.config_store.state.workspace_root.clone()
                };
                ui.label(
                    RichText::new(ws_display)
                        .monospace()
                        .size(11.3)
                        .color(pal.accent),
                );

                ui.horizontal_wrapped(|ui| {
                    if ui
                        .small_button("📸 Snapshot Repo")
                        .on_hover_text("Attach safe source files from active workspace")
                        .clicked()
                    {
                        let target = self
                            .coder_vis
                            .effective_target_dir(&self.config_store.state.workspace_root);
                        if target.is_empty() {
                            self.open_local_folder_picker();
                            ctx.request_repaint();
                        } else {
                            let (atts, summary) =
                                collect_directory_snapshot(Path::new(&target), 28, 110_000);
                            self.attachments = atts;
                            self.status_line = summary;
                        }
                    }
                    if ui
                        .small_button("➕ Add File...")
                        .on_hover_text("Attach specific source files from disk")
                        .clicked()
                    {
                        self.spawn_os_file_picker(ctx);
                    }
                    if ui.small_button("➕ Snippet").clicked() {
                        self.snippet_dlg.open = true;
                        ctx.request_repaint();
                    }
                    if !self.attachments.is_empty() && ui.small_button("✕ Clear").clicked() {
                        self.attachments.clear();
                    }
                });

                if !self.attachments.is_empty() {
                    egui::ScrollArea::vertical()
                        .id_salt("attachments_scroll")
                        .max_height(68.0)
                        .show(ui, |ui| {
                            let mut remove_idx = None;
                            ui.horizontal_wrapped(|ui| {
                                for (idx, att) in self.attachments.iter().enumerate() {
                                    ui.horizontal(|ui| {
                                        draw_pill_badge(
                                            ui,
                                            &att.label,
                                            pal.accent,
                                            tint_bg(pal.accent, pal.dark),
                                        );
                                        if ui.small_button("×").clicked() {
                                            remove_idx = Some(idx);
                                        }
                                    });
                                }
                            });
                            if let Some(i) = remove_idx {
                                self.attachments.remove(i);
                            }
                        });
                }

                ui.separator();

                // 3. Prompt Composer
                ui.label(RichText::new("💬 Task / Audit / Engineering Prompt").strong());
                let avail_composer_h = (ui.available_height() - 82.0).max(110.0);
                let prompt_edited = egui::ScrollArea::vertical()
                    .id_salt("prompt_composer_scroll")
                    .max_height(avail_composer_h)
                    .show(ui, |ui| {
                        ui.add_sized(
                            [ui.available_width(), avail_composer_h],
                            egui::TextEdit::multiline(&mut self.prompt_text).hint_text(
                                "Describe what to architect, implement, audit, or compare across Claude, ChatGPT & Gemini...\n(Cmd/Ctrl + Enter to Run)",
                            ),
                        )
                        .changed()
                    })
                    .inner;
                if prompt_edited {
                    self.history_store.update_draft_prompt(&self.prompt_text);
                }

                if self.config_store.state.default_mode == OrchestrationMode::Pipeline {
                    if ui
                        .checkbox(
                            &mut self.config_store.state.pause_for_approval_before_coder,
                            "Pause for approval after Stage 1 Plan",
                        )
                        .changed()
                    {
                        self.config_store.save_to_disk();
                    }
                }

                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    let can_run = !self.is_running && !self.prompt_text.trim().is_empty();
                    if ui
                        .add_enabled(
                            can_run,
                            egui::Button::new(
                                RichText::new("▶ Run Orchestration")
                                    .color(Color32::WHITE)
                                    .strong(),
                            )
                            .fill(pal.accent)
                            .min_size(egui::vec2(180.0, 32.0)),
                        )
                        .clicked()
                    {
                        self.start_orchestration(ctx);
                    }

                    if self.is_running
                        && ui
                            .add(
                                egui::Button::new(
                                    RichText::new("■ Stop").color(Color32::WHITE).strong(),
                                )
                                .fill(pal.danger)
                                .min_size(egui::vec2(90.0, 32.0)),
                            )
                            .clicked()
                    {
                        self.active_cancel.store(true, Ordering::Relaxed);
                        self.status_line = "Stopping active orchestration...".to_string();
                    }
                });
            });

        // CENTER MAIN WORKSPACE
        egui::CentralPanel::default()
            .frame(
                egui::Frame::new()
                    .fill(pal.bg_primary)
                    .inner_margin(egui::Margin::same(12)),
            )
            .show(ctx, |ui| {
                // Live Request Delivery & Self-Healing Flight Deck
                render_flight_deck(ui, &self.flight, self.is_running, &pal);
                if !self.flight.snapshots().is_empty() {
                    ui.add_space(6.0);
                }

                // Interactive Mid-Pipeline Approval Gate Banner
                let mut approval_choice = None;
                if let Some(ref mut gate) = self.pending_approval {
                    let _ = &gate.blueprint_markdown;
                    egui::Frame::new()
                        .fill(tint_bg(pal.success, pal.dark))
                        .stroke(Stroke::new(1.5_f32, pal.success))
                        .corner_radius(CornerRadius::same(8))
                        .inner_margin(egui::Margin::same(10))
                        .show(ui, |ui| {
                            ui.horizontal_wrapped(|ui| {
                                ui.label(
                                    RichText::new(
                                        "⏸ Stage 1 Blueprint Ready — Approve to Run Stage 2 Coder:",
                                    )
                                    .color(pal.success)
                                    .strong(),
                                );
                                ui.add(
                                    egui::TextEdit::singleline(&mut gate.coder_note)
                                        .desired_width(240.0)
                                        .hint_text("Optional steering note for Coder..."),
                                );
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new("✓ Approve & Run Coder")
                                                .color(Color32::WHITE)
                                                .strong(),
                                        )
                                        .fill(pal.success),
                                    )
                                    .clicked()
                                {
                                    approval_choice = Some(ApprovalDecision::Approve {
                                        coder_note: gate.coder_note.clone(),
                                    });
                                }
                                if ui.button("✕ Decline").clicked() {
                                    approval_choice = Some(ApprovalDecision::Decline);
                                }
                            });
                        });
                    ui.add_space(6.0);
                }
                if let Some(decision) = approval_choice {
                    if let Some(gate) = self.pending_approval.take() {
                        let _ = gate.reply_tx.send(decision);
                    }
                }

                // Main Tab Bar
                ui.horizontal_wrapped(|ui| {
                    for tab in MainTab::ALL {
                        let label = match tab {
                            MainTab::Synthesis => "✦ Final Synthesis".to_string(),
                            MainTab::Timeline => format!("⏱ Timeline ({})", self.stages.len()),
                            MainTab::Claude => "● Claude".to_string(),
                            MainTab::Chatgpt => "● ChatGPT".to_string(),
                            MainTab::Gemini => "● Gemini".to_string(),
                            MainTab::CodeChanges => {
                                format!("📝 Code Changes ({})", self.proposed_changes.len())
                            }
                            MainTab::CoderWorktree => "🌿 Coder & Worktree".to_string(),
                        };
                        let col = match tab {
                            MainTab::Claude => provider_color(ModelProviderType::Claude, dark),
                            MainTab::Chatgpt => provider_color(ModelProviderType::Chatgpt, dark),
                            MainTab::Gemini => provider_color(ModelProviderType::Gemini, dark),
                            MainTab::CoderWorktree => pal.success,
                            _ => pal.text_primary,
                        };
                        if ui
                            .selectable_label(
                                self.active_tab == tab,
                                RichText::new(label).color(col).strong(),
                            )
                            .clicked()
                        {
                            self.active_tab = tab;
                        }
                    }
                });
                ui.separator();

                // Active Tab Content
                match self.active_tab {
                    MainTab::Synthesis => {
                        ui.horizontal(|ui| {
                            if !self.final_markdown.is_empty()
                                && ui.small_button("📋 Copy Synthesis").clicked()
                            {
                                ui.ctx().copy_text(self.final_markdown.clone());
                            }
                        });
                        let mut welcome_action = None;
                        egui::ScrollArea::vertical()
                            .id_salt("main_synthesis_scroll")
                            .show(ui, |ui| {
                                if self.final_markdown.trim().is_empty() {
                                    welcome_action = render_empty_welcome(ui, &pal);
                                } else {
                                    render_markdown(ui, "final_syn", &self.final_markdown, &pal);
                                }
                            });
                        if let Some(act) = welcome_action {
                            match act {
                                WelcomeAction::ConfigureModels => {
                                    self.models_dlg.open = true;
                                    ctx.request_repaint();
                                }
                                WelcomeAction::OpenLocalFolder => {
                                    self.open_local_folder_picker();
                                    ctx.request_repaint();
                                }
                                WelcomeAction::OpenFinder => {
                                    self.spawn_os_folder_picker(ctx);
                                }
                                WelcomeAction::MountSsh => {
                                    self.ssh_dlg.open = true;
                                    ctx.request_repaint();
                                }
                                WelcomeAction::OpenSkills => {
                                    self.skills_dlg.open = true;
                                    ctx.request_repaint();
                                }
                            }
                        }
                    }
                    MainTab::Timeline => {
                        egui::ScrollArea::vertical()
                            .id_salt("timeline_scroll")
                            .show(ui, |ui| {
                                if self.stages.is_empty() {
                                    ui.label(
                                        RichText::new("No stages recorded yet.")
                                            .color(pal.text_muted),
                                    );
                                }
                                for (idx, st) in self.stages.iter().enumerate() {
                                    let p_col = provider_color(st.provider, dark);
                                    egui::Frame::new()
                                        .fill(pal.bg_card)
                                        .stroke(Stroke::new(1.0_f32, pal.border))
                                        .corner_radius(CornerRadius::same(8))
                                        .inner_margin(egui::Margin::same(10))
                                        .show(ui, |ui| {
                                            ui.horizontal_wrapped(|ui| {
                                                draw_pill_badge(
                                                    ui,
                                                    st.provider.short_name(),
                                                    p_col,
                                                    tint_bg(p_col, dark),
                                                );
                                                ui.label(
                                                    RichText::new(&st.stage_name)
                                                        .strong()
                                                        .size(14.0),
                                                );
                                                ui.label(
                                                    RichText::new(format!(
                                                        "({})",
                                                        st.role_description
                                                    ))
                                                    .color(pal.text_muted)
                                                    .size(12.0),
                                                );
                                                if !st.verdict.is_empty() {
                                                    let vc = if st.verdict == "APPROVE" {
                                                        pal.success
                                                    } else {
                                                        pal.warning
                                                    };
                                                    draw_pill_badge(
                                                        ui,
                                                        &st.verdict,
                                                        vc,
                                                        tint_bg(vc, dark),
                                                    );
                                                }
                                                let st_col = match st.status {
                                                    StageStatus::Completed => pal.success,
                                                    StageStatus::Running => pal.accent,
                                                    StageStatus::Failed => pal.danger,
                                                    StageStatus::Skipped => pal.text_muted,
                                                };
                                                draw_pill_badge(
                                                    ui,
                                                    &format!(
                                                        "{:?} · {:.1}s · {} in/{} out",
                                                        st.status,
                                                        st.response.latency_ms as f64 / 1000.0,
                                                        st.response.input_tokens,
                                                        st.response.output_tokens
                                                    ),
                                                    st_col,
                                                    tint_bg(st_col, dark),
                                                );
                                            });
                                            if !st.response.thinking.trim().is_empty() {
                                                egui::CollapsingHeader::new(
                                                    "🧠 Model Reasoning / Thinking Trace",
                                                )
                                                .id_salt(format!("think_{idx}"))
                                                .show(ui, |ui| {
                                                    ui.label(
                                                        RichText::new(&st.response.thinking)
                                                            .monospace()
                                                            .size(11.5)
                                                            .color(pal.text_muted),
                                                    );
                                                });
                                            }
                                            ui.separator();
                                            if st.response.success {
                                                render_markdown(
                                                    ui,
                                                    &format!("stage_md_{idx}"),
                                                    &st.response.content,
                                                    &pal,
                                                );
                                            } else if !st.response.error_message.is_empty() {
                                                ui.label(
                                                    RichText::new(&st.response.error_message)
                                                        .color(pal.danger),
                                                );
                                            }
                                        });
                                    ui.add_space(6.0);
                                }
                            });
                    }
                    MainTab::Claude => {
                        render_provider_stream_tab(
                            ui,
                            ModelProviderType::Claude,
                            &self.live_provider_streams,
                            &pal,
                        );
                    }
                    MainTab::Chatgpt => {
                        render_provider_stream_tab(
                            ui,
                            ModelProviderType::Chatgpt,
                            &self.live_provider_streams,
                            &pal,
                        );
                    }
                    MainTab::Gemini => {
                        render_provider_stream_tab(
                            ui,
                            ModelProviderType::Gemini,
                            &self.live_provider_streams,
                            &pal,
                        );
                    }
                    MainTab::CodeChanges => {
                        let mut apply_all = false;
                        let mut apply_one = None;
                        ui.horizontal(|ui| {
                            if ui
                                .add_enabled(
                                    !self.is_running && !self.proposed_changes.is_empty(),
                                    egui::Button::new("💾 Apply All Changes to Target"),
                                )
                                .clicked()
                            {
                                apply_all = true;
                            }
                            if ui
                                .add_enabled(
                                    !self.is_running && self.workspace_service.undo_depth() > 0,
                                    egui::Button::new("↶ Undo Last Write"),
                                )
                                .clicked()
                            {
                                self.handle_coder_tab_actions(
                                    vec![CoderTabAction::UndoLastWrite],
                                    ctx,
                                );
                            }
                        });
                        ui.separator();

                        if self.proposed_changes.is_empty() {
                            ui.label(
                                RichText::new(
                                    "No `### FILE:` code changes extracted from this run yet.",
                                )
                                .color(pal.text_muted),
                            );
                        } else {
                            ui.horizontal(|ui| {
                                for (idx, ch) in self.proposed_changes.iter().enumerate() {
                                    if ui
                                        .selectable_label(
                                            self.selected_change_idx == idx,
                                            &ch.file_path,
                                        )
                                        .clicked()
                                    {
                                        self.selected_change_idx = idx;
                                    }
                                }
                            });
                            ui.separator();
                            if let Some(ch) =
                                self.proposed_changes.get(self.selected_change_idx).cloned()
                            {
                                ui.horizontal(|ui| {
                                    ui.label(
                                        RichText::new(&ch.file_path).monospace().strong(),
                                    );
                                    if ui.small_button("💾 Apply This File").clicked() {
                                        apply_one = Some(ch.clone());
                                    }
                                    if ui.small_button("📋 Copy Code").clicked() {
                                        ui.ctx().copy_text(ch.code.clone());
                                    }
                                });
                                let target = self
                                    .coder_vis
                                    .effective_target_dir(&self.config_store.state.workspace_root);
                                let diff = if target.is_empty() {
                                    crate::workspace::compute_content_diff(
                                        &ch.file_path,
                                        None,
                                        &ch.code,
                                    )
                                } else {
                                    preview_workspace_diff(Path::new(&target), &ch).unwrap_or_else(
                                        |_| {
                                            crate::workspace::compute_content_diff(
                                                &ch.file_path,
                                                None,
                                                &ch.code,
                                            )
                                        },
                                    )
                                };
                                egui::ScrollArea::both()
                                    .id_salt("code_changes_diff_scroll")
                                    .show(ui, |ui| {
                                        render_unified_diff(ui, &diff.unified_diff, &pal);
                                    });
                            }
                        }

                        if apply_all {
                            let target = self
                                .coder_vis
                                .effective_target_dir(&self.config_store.state.workspace_root);
                            if target.is_empty() {
                                self.open_local_folder_picker();
                            } else {
                                let all = self.proposed_changes.clone();
                                self.apply_changes_to_directory(Path::new(&target), &all, false);
                            }
                        } else if let Some(single) = apply_one {
                            let target = self
                                .coder_vis
                                .effective_target_dir(&self.config_store.state.workspace_root);
                            if target.is_empty() {
                                self.open_local_folder_picker();
                            } else {
                                self.apply_changes_to_directory(
                                    Path::new(&target),
                                    &[single],
                                    false,
                                );
                            }
                        }
                    }
                    MainTab::CoderWorktree => {
                        let has_approvable = !self.current_approvable_markdown().trim().is_empty();
                        let ws_root = self.config_store.state.workspace_root.clone();
                        let auto_apply = self.config_store.state.auto_apply_approved_coder_changes;
                        let undo_depth = self.workspace_service.undo_depth();
                        let actions = render_coder_visualizer_tab(
                            ui,
                            &mut self.coder_vis,
                            &ws_root,
                            auto_apply,
                            undo_depth,
                            self.is_running,
                            has_approvable,
                            &pal,
                        );
                        self.handle_coder_tab_actions(actions, ctx);
                    }
                }
            });

        // MODAL WINDOWS (Order::Foreground above a subtle Order::Middle backdrop scrim)
        if self.any_modal_open() {
            let scrim_layer = egui::LayerId::new(
                egui::Order::Middle,
                egui::Id::new("studio_modal_backdrop_scrim"),
            );
            ctx.layer_painter(scrim_layer).rect_filled(
                ctx.screen_rect(),
                0.0,
                Color32::from_black_alpha(if dark { 140 } else { 95 }),
            );
        }

        render_models_dialog(
            ctx,
            &mut self.models_dlg,
            &mut self.config_store,
            &self.dlg_tx,
            &pal,
        );
        if render_ssh_mount_dialog(
            ctx,
            &mut self.ssh_dlg,
            &mut self.config_store,
            &self.ssh_service,
            &self.dlg_tx,
            &pal,
        )
        .is_some()
        {
            self.refresh_workspace_and_worktrees();
        }
        render_skills_settings_dialog(ctx, &mut self.skills_dlg, &mut self.config_store, &pal);
        if let Some((title, lang, content)) =
            render_snippet_dialog(ctx, &mut self.snippet_dlg, &pal)
        {
            self.attachments.push(ContextAttachment {
                label: title.clone(),
                file_path: title,
                language: lang,
                content,
            });
        }
        if let Some(confirmed) =
            render_protected_confirm_modal(ctx, &mut self.protected_modal, &pal)
        {
            if confirmed {
                let target = self.protected_modal.target_dir.clone();
                let pending = self.protected_modal.pending_changes.clone();
                self.apply_changes_to_directory(&target, &pending, true);
            }
        }
        self.render_local_folder_browser_modal(ctx, &pal);
    }
}

impl eframe::App for TriModelStudioApp {
    fn raw_input_hook(&mut self, _ctx: &egui::Context, raw_input: &mut egui::RawInput) {
        self.sanitize_raw_input(raw_input);
    }

    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.render_ui(ctx);
    }
}

fn role_combo(ui: &mut egui::Ui, label: &str, role: &mut ModelProviderType) -> bool {
    let mut changed = false;
    ui.label(RichText::new(format!("{label}:")).size(12.0));
    egui::ComboBox::from_id_salt(("role_combo", label))
        .width(92.0)
        .selected_text(role.short_name())
        .show_ui(ui, |ui| {
            for p in ModelProviderType::ALL {
                if ui.selectable_value(role, p, p.short_name()).changed() {
                    changed = true;
                }
            }
        });
    changed
}

fn render_provider_stream_tab(
    ui: &mut egui::Ui,
    provider: ModelProviderType,
    streams: &BTreeMap<ModelProviderType, String>,
    pal: &StudioPalette,
) {
    let content = streams.get(&provider).map(String::as_str).unwrap_or("");
    egui::ScrollArea::vertical()
        .id_salt(("prov_tab_scroll", provider))
        .show(ui, |ui| {
            if content.trim().is_empty() {
                ui.label(
                    RichText::new(format!(
                        "No output from {} in this session yet.",
                        provider.full_name()
                    ))
                    .color(pal.text_muted),
                );
            } else {
                render_markdown(ui, provider.short_name(), content, pal);
            }
        });
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum WelcomeAction {
    ConfigureModels,
    OpenLocalFolder,
    OpenFinder,
    MountSsh,
    OpenSkills,
}

fn render_empty_welcome(ui: &mut egui::Ui, pal: &StudioPalette) -> Option<WelcomeAction> {
    let mut action = None;
    ui.add_space(24.0);
    egui::Frame::new()
        .fill(pal.bg_panel)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(10))
        .inner_margin(egui::Margin::same(20))
        .show(ui, |ui| {
            ui.label(
                RichText::new("Tri-Model AI Studio · Pure-Rust Native Desktop Edition")
                    .size(19.0)
                    .strong()
                    .color(pal.text_primary),
            );
            ui.add_space(6.0);
            ui.label(
                RichText::new(
                    "Orchestrate Anthropic Claude, OpenAI ChatGPT, and Google Gemini side-by-side with zero JVM overhead and zero browser UI.",
                )
                .color(pal.text_muted),
            );
            ui.add_space(10.0);
            for bullet in [
                "1. Click '⚙ Configure Models' to verify signed-in CLIs (`claude`, `codex`, `agy`), REST API keys, or OAuth 2.0 PKCE.",
                "2. Select a local Git repo via '📂 Open Folder...' or mount a remote Linux/macOS directory via '🌐 SSH Remote'.",
                "3. Run Role Pipeline, Iterative Consensus Review, Parallel Council, Deep Code Audit, or Side-by-Side Compare.",
                "4. Click '✓ Send to Coder & Worktree' to apply approved plans in an isolated Git worktree with live diffs & 1-click Undo.",
            ] {
                ui.label(RichText::new(bullet).color(pal.text_primary));
                ui.add_space(3.0);
            }

            ui.add_space(12.0);
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("⚙ Setup AI Models...")
                                .color(Color32::WHITE)
                                .strong(),
                        )
                        .fill(pal.accent),
                    )
                    .clicked()
                {
                    action = Some(WelcomeAction::ConfigureModels);
                }
                if ui.button("📂 Choose Local Repo...").clicked() {
                    action = Some(WelcomeAction::OpenLocalFolder);
                }
                if ui.button("🖥 macOS Finder / OS Dialog...").clicked() {
                    action = Some(WelcomeAction::OpenFinder);
                }
                if ui.button("🌐 Connect SSH Folder...").clicked() {
                    action = Some(WelcomeAction::MountSsh);
                }
                if ui.button("🛡 Skills & Guardrails...").clicked() {
                    action = Some(WelcomeAction::OpenSkills);
                }
            });
        });
    action
}
