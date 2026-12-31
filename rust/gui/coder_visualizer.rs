use crate::git_worktree::{GitRepoStatus, WorktreeInfo};
use crate::gui::theme::{
    draw_pill_badge, provider_color, render_unified_diff, tint_bg, StudioPalette,
};
use crate::model::{ModelProviderType, ProposedFileChange};
use crate::workspace::{FileDiffResult, WorkspaceFileEntry};
use egui::{Color32, CornerRadius, FontId, Pos2, Rect, RichText, Stroke, Ui, Vec2};
use std::collections::HashSet;
use std::path::PathBuf;
use std::time::Instant;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VisualizerPhase {
    Idle,
    CoderRunning,
    StagedForReview,
    WrittenToWorkspace,
    Reverted,
    Failed,
}

#[derive(Debug, Clone)]
pub struct VisualizedChangeCard {
    pub change: ProposedFileChange,
    pub diff: FileDiffResult,
    pub written_to_disk: bool,
}

#[derive(Debug, Clone)]
pub enum CoderTabAction {
    RefreshWorkspaceAndWorktrees,
    SelectWorktree(PathBuf),
    CreateWorktree { name: String },
    RemoveCurrentWorktree,
    ApplyWorktreeToMain,
    ApplyProposedChanges,
    UndoLastWrite,
    ToggleAutoApply(bool),
    AttachWorkspaceFile(String),
    PreviewWorkspaceFile(String),
    CommitBranch { push_to_origin: bool },
    RunApprovedCoderNow,
}

pub struct CoderVisualizerState {
    pub phase: VisualizerPhase,
    pub active_coder: ModelProviderType,
    pub started_at: Option<Instant>,
    pub last_duration_ms: u64,
    pub repo_status: GitRepoStatus,
    pub worktrees: Vec<WorktreeInfo>,
    pub active_worktree_path: Option<PathBuf>,
    pub new_worktree_name: String,
    pub workspace_files: Vec<WorkspaceFileEntry>,
    pub file_filter: String,
    pub cards: Vec<VisualizedChangeCard>,
    pub selected_card_idx: usize,
    pub previewed_workspace_file: Option<(String, String)>,
    pub activity_feed: Vec<String>,
    pub commit_message: String,
    pub allow_push_to_main_override: bool,
    pub status_banner: String,
    pub coder_steering_note: String,
}

impl Default for CoderVisualizerState {
    fn default() -> Self {
        Self {
            phase: VisualizerPhase::Idle,
            active_coder: ModelProviderType::Claude,
            started_at: None,
            last_duration_ms: 0,
            repo_status: GitRepoStatus::default(),
            worktrees: Vec::new(),
            active_worktree_path: None,
            new_worktree_name: "feature-fix".to_string(),
            workspace_files: Vec::new(),
            file_filter: String::new(),
            cards: Vec::new(),
            selected_card_idx: 0,
            previewed_workspace_file: None,
            activity_feed: Vec::new(),
            commit_message: String::new(),
            allow_push_to_main_override: false,
            status_banner: String::new(),
            coder_steering_note: String::new(),
        }
    }
}

impl CoderVisualizerState {
    pub fn push_feed(&mut self, msg: impl Into<String>) {
        let ts = chrono::Local::now().format("%H:%M:%S");
        self.activity_feed.push(format!("[{ts}] {}", msg.into()));
        if self.activity_feed.len() > 140 {
            let drain = self.activity_feed.len() - 140;
            self.activity_feed.drain(0..drain);
        }
    }

    pub fn effective_target_dir(&self, main_workspace: &str) -> String {
        if let Some(ref wt) = self.active_worktree_path {
            if wt.is_dir() {
                return wt.to_string_lossy().to_string();
            }
        }
        main_workspace.trim().to_string()
    }
}

#[allow(clippy::too_many_arguments)]
pub fn render_coder_visualizer_tab(
    ui: &mut Ui,
    state: &mut CoderVisualizerState,
    main_workspace: &str,
    auto_apply_enabled: bool,
    undo_depth: usize,
    is_busy: bool,
    has_approvable_output: bool,
    pal: &StudioPalette,
) -> Vec<CoderTabAction> {
    let mut actions = Vec::new();

    // 1. 4-Stage Graphical Pipeline Banner (Pure-Rust Vector Painter)
    draw_four_stage_pipeline_banner(ui, state, pal);
    ui.add_space(6.0);

    // 2. Git Worktree & Coder Dispatch Control Bar
    egui::Frame::new()
        .fill(pal.bg_panel)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(8))
        .inner_margin(egui::Margin::symmetric(10, 8))
        .show(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new("🌿 Target Checkout / Worktree:").strong());

                let current_wt_label = state
                    .active_worktree_path
                    .as_ref()
                    .and_then(|ap| state.worktrees.iter().find(|w| &w.path == ap))
                    .map(WorktreeInfo::display_label)
                    .unwrap_or_else(|| {
                        if main_workspace.trim().is_empty() {
                            "(No workspace folder selected)".to_string()
                        } else if state.repo_status.is_git_repo {
                            format!(
                                "[MAIN] {} ({})",
                                std::path::Path::new(main_workspace)
                                    .file_name()
                                    .and_then(|s| s.to_str())
                                    .unwrap_or("workspace"),
                                state.repo_status.current_branch
                            )
                        } else {
                            format!("[FOLDER] {main_workspace}")
                        }
                    });

                egui::ComboBox::from_id_salt("coder_worktree_combo")
                    .width(260.0)
                    .selected_text(current_wt_label)
                    .show_ui(ui, |ui| {
                        if state.worktrees.is_empty() && !main_workspace.trim().is_empty() {
                            if ui
                                .selectable_label(state.active_worktree_path.is_none(), main_workspace)
                                .clicked()
                            {
                                actions.push(CoderTabAction::SelectWorktree(PathBuf::from(
                                    main_workspace,
                                )));
                            }
                        }
                        for wt in &state.worktrees {
                            let selected = state
                                .active_worktree_path
                                .as_ref()
                                .map(|p| p == &wt.path)
                                .unwrap_or(wt.is_main);
                            if ui.selectable_label(selected, wt.display_label()).clicked() {
                                actions.push(CoderTabAction::SelectWorktree(wt.path.clone()));
                            }
                        }
                    });

                ui.separator();
                ui.label(RichText::new("New:").color(pal.text_muted));
                ui.add(
                    egui::TextEdit::singleline(&mut state.new_worktree_name)
                        .desired_width(120.0)
                        .hint_text("worktree-name"),
                );
                if ui
                    .add_enabled(
                        !is_busy && state.repo_status.is_git_repo,
                        egui::Button::new("➕ Create Worktree"),
                    )
                    .on_hover_text("Create an isolated Git worktree branch (`tri/<name>`) so Coder edits never touch your main checkout until approved")
                    .clicked()
                {
                    actions.push(CoderTabAction::CreateWorktree {
                        name: state.new_worktree_name.clone(),
                    });
                }

                let on_secondary_wt = state
                    .active_worktree_path
                    .as_ref()
                    .and_then(|ap| state.worktrees.iter().find(|w| &w.path == ap))
                    .map(|w| !w.is_main)
                    .unwrap_or(false);

                if on_secondary_wt {
                    if ui
                        .add_enabled(!is_busy, egui::Button::new("⇄ Apply Worktree → Main"))
                        .on_hover_text("Copy all verified worktree file updates into your main workspace checkout (100% Undoable)")
                        .clicked()
                    {
                        actions.push(CoderTabAction::ApplyWorktreeToMain);
                    }
                    if ui
                        .add_enabled(!is_busy, egui::Button::new("🗑 Remove Worktree"))
                        .clicked()
                    {
                        actions.push(CoderTabAction::RemoveCurrentWorktree);
                    }
                }

                if ui.button("↻ Refresh Files").clicked() {
                    actions.push(CoderTabAction::RefreshWorkspaceAndWorktrees);
                }
            });

            ui.add_space(4.0);

            // Second row: Steering note + Run Coder + Auto-write + Undo + Branch Commit/Push
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new("Coder Note:").color(pal.text_muted));
                ui.add(
                    egui::TextEdit::singleline(&mut state.coder_steering_note)
                        .desired_width(210.0)
                        .hint_text("Optional steering instructions for Coder..."),
                );

                let run_coder_btn = ui.add_enabled(
                    !is_busy && has_approvable_output,
                    egui::Button::new(
                        RichText::new("✓ Run Coder on Approved Output")
                            .color(Color32::WHITE)
                            .strong(),
                    )
                    .fill(pal.success),
                );
                if run_coder_btn.clicked() {
                    actions.push(CoderTabAction::RunApprovedCoderNow);
                }

                let mut auto_flag = auto_apply_enabled;
                if ui
                    .checkbox(&mut auto_flag, "Auto-write to target (Undoable)")
                    .changed()
                {
                    actions.push(CoderTabAction::ToggleAutoApply(auto_flag));
                }

                if !state.cards.is_empty() {
                    let any_unwritten = state.cards.iter().any(|c| !c.written_to_disk);
                    if any_unwritten
                        && ui
                            .add_enabled(!is_busy, egui::Button::new("💾 Write Changes Now"))
                            .clicked()
                    {
                        actions.push(CoderTabAction::ApplyProposedChanges);
                    }
                }

                if ui
                    .add_enabled(
                        !is_busy && undo_depth > 0,
                        egui::Button::new(format!("↶ Undo ({undo_depth})")),
                    )
                    .clicked()
                {
                    actions.push(CoderTabAction::UndoLastWrite);
                }
            });

            // Third row: Git Commit & Branch Push Bar
            if state.repo_status.is_git_repo {
                ui.add_space(4.0);
                ui.horizontal_wrapped(|ui| {
                    let target_branch = state
                        .active_worktree_path
                        .as_ref()
                        .and_then(|ap| state.worktrees.iter().find(|w| &w.path == ap))
                        .map(|w| w.branch.as_str())
                        .unwrap_or(&state.repo_status.current_branch);

                    draw_pill_badge(
                        ui,
                        &format!("branch: {target_branch}"),
                        pal.accent,
                        tint_bg(pal.accent, pal.dark),
                    );
                    ui.add(
                        egui::TextEdit::singleline(&mut state.commit_message)
                            .desired_width(250.0)
                            .hint_text("Commit message for branch..."),
                    );
                    if ui
                        .add_enabled(
                            !is_busy && !state.commit_message.trim().is_empty(),
                            egui::Button::new("✓ Commit"),
                        )
                        .clicked()
                    {
                        actions.push(CoderTabAction::CommitBranch {
                            push_to_origin: false,
                        });
                    }
                    let is_main_branch = matches!(target_branch, "main" | "master");
                    let push_allowed = !is_main_branch || state.allow_push_to_main_override;
                    if ui
                        .add_enabled(
                            !is_busy && !state.commit_message.trim().is_empty() && push_allowed,
                            egui::Button::new("⬆ Commit & Push Branch"),
                        )
                        .on_hover_text(if is_main_branch && !push_allowed {
                            "Direct push to main/master is blocked by safety guard — create/select a worktree branch or check 'Allow main push'"
                        } else {
                            "Commit and push this branch to origin"
                        })
                        .clicked()
                    {
                        actions.push(CoderTabAction::CommitBranch {
                            push_to_origin: true,
                        });
                    }
                    if is_main_branch {
                        ui.checkbox(&mut state.allow_push_to_main_override, "Allow main push");
                    }
                });
            }

            if !state.status_banner.is_empty() {
                ui.add_space(3.0);
                ui.label(
                    RichText::new(&state.status_banner)
                        .size(12.0)
                        .color(pal.accent),
                );
            }
        });

    ui.add_space(6.0);

    // 3. Three-Pane Workspace Files + Changed File Cards + Unified Diff Preview
    let avail_h = ui.available_height().max(260.0);
    let total_w = ui.available_width();
    let left_w = (total_w * 0.24).clamp(190.0, 310.0);
    let mid_w = (total_w * 0.26).clamp(210.0, 330.0);

    let changed_set: HashSet<&str> = state
        .cards
        .iter()
        .map(|c| c.change.file_path.as_str())
        .collect();

    ui.horizontal(|ui| {
        // LEFT COLUMN: Live Workspace / Worktree File Tree + Activity Feed
        ui.vertical(|ui| {
            ui.set_width(left_w);
            ui.set_height(avail_h);

            egui::Frame::new()
                .fill(pal.bg_panel)
                .stroke(Stroke::new(1.0_f32, pal.border))
                .corner_radius(CornerRadius::same(7))
                .inner_margin(egui::Margin::same(8))
                .show(ui, |ui| {
                    ui.label(
                        RichText::new(format!(
                            "📁 Workspace Files ({})",
                            state
                                .workspace_files
                                .iter()
                                .filter(|e| !e.is_dir)
                                .count()
                        ))
                        .strong(),
                    );
                    ui.add(
                        egui::TextEdit::singleline(&mut state.file_filter)
                            .desired_width(f32::INFINITY)
                            .hint_text("Filter files..."),
                    );
                    let tree_h = (avail_h * 0.56).max(120.0);
                    let filter_lower = state.file_filter.trim().to_ascii_lowercase();

                    egui::ScrollArea::vertical()
                        .id_salt("coder_ws_file_tree")
                        .max_height(tree_h)
                        .show(ui, |ui| {
                            if state.workspace_files.is_empty() {
                                ui.label(
                                    RichText::new(
                                        "Select a local folder or mount an SSH remote folder to browse files here.",
                                    )
                                    .color(pal.text_muted)
                                    .size(12.0),
                                );
                            }
                            for entry in &state.workspace_files {
                                if !filter_lower.is_empty()
                                    && !entry.rel_path.to_ascii_lowercase().contains(&filter_lower)
                                {
                                    continue;
                                }
                                let indent = if filter_lower.is_empty() {
                                    (entry.depth as f32) * 11.0
                                } else {
                                    0.0
                                };
                                let short_name = if filter_lower.is_empty() {
                                    entry
                                        .rel_path
                                        .rsplit('/')
                                        .next()
                                        .unwrap_or(&entry.rel_path)
                                } else {
                                    &entry.rel_path
                                };
                                ui.horizontal(|ui| {
                                    if indent > 0.0 {
                                        ui.add_space(indent);
                                    }
                                    if entry.is_dir {
                                        ui.label(
                                            RichText::new(format!("📂 {short_name}"))
                                                .color(pal.text_muted)
                                                .size(12.0),
                                        );
                                    } else {
                                        let is_mod = changed_set.contains(entry.rel_path.as_str());
                                        let col = if is_mod {
                                            pal.success
                                        } else {
                                            pal.text_primary
                                        };
                                        let prefix = if is_mod { "● " } else { "📄 " };
                                        if ui
                                            .selectable_label(
                                                false,
                                                RichText::new(format!("{prefix}{short_name}"))
                                                    .color(col)
                                                    .size(12.0),
                                            )
                                            .on_hover_text(format!(
                                                "{} ({} bytes) — click to preview",
                                                entry.rel_path, entry.size_bytes
                                            ))
                                            .clicked()
                                        {
                                            actions.push(CoderTabAction::PreviewWorkspaceFile(
                                                entry.rel_path.clone(),
                                            ));
                                        }
                                        if ui
                                            .small_button("+")
                                            .on_hover_text("Attach file to prompt context")
                                            .clicked()
                                        {
                                            actions.push(CoderTabAction::AttachWorkspaceFile(
                                                entry.rel_path.clone(),
                                            ));
                                        }
                                    }
                                });
                            }
                        });

                    ui.separator();
                    ui.label(RichText::new("⚡ Live Execution Feed").strong().size(12.2));
                    egui::ScrollArea::vertical()
                        .id_salt("coder_activity_feed")
                        .stick_to_bottom(true)
                        .max_height((avail_h * 0.28).max(70.0))
                        .show(ui, |ui| {
                            if state.activity_feed.is_empty() {
                                ui.label(
                                    RichText::new("Waiting for Coder execution...")
                                        .color(pal.text_muted)
                                        .size(11.5),
                                );
                            }
                            for line in &state.activity_feed {
                                ui.label(
                                    RichText::new(line)
                                        .monospace()
                                        .size(11.0)
                                        .color(pal.text_muted),
                                );
                            }
                        });
                });
        });

        // MIDDLE COLUMN: Changed File Cards
        ui.vertical(|ui| {
            ui.set_width(mid_w);
            ui.set_height(avail_h);

            egui::Frame::new()
                .fill(pal.bg_panel)
                .stroke(Stroke::new(1.0_f32, pal.border))
                .corner_radius(CornerRadius::same(7))
                .inner_margin(egui::Margin::same(8))
                .show(ui, |ui| {
                    let total_add: usize = state.cards.iter().map(|c| c.diff.added_lines).sum();
                    let total_del: usize = state.cards.iter().map(|c| c.diff.removed_lines).sum();
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new(format!("📝 Changed Files ({})", state.cards.len()))
                                .strong(),
                        );
                        if !state.cards.is_empty() {
                            ui.label(
                                RichText::new(format!("+{total_add}"))
                                    .monospace()
                                    .size(12.0)
                                    .color(pal.success),
                            );
                            ui.label(
                                RichText::new(format!("-{total_del}"))
                                    .monospace()
                                    .size(12.0)
                                    .color(pal.danger),
                            );
                        }
                    });
                    ui.separator();

                    egui::ScrollArea::vertical()
                        .id_salt("coder_changed_cards")
                        .max_height(avail_h - 46.0)
                        .show(ui, |ui| {
                            if state.cards.is_empty() {
                                ui.label(
                                    RichText::new(
                                        "No code diffs staged yet.\n\nClick '✓ Send to Coder & Worktree' on any audit, plan, or synthesis tab to watch live code generation and diffs here.",
                                    )
                                    .color(pal.text_muted)
                                    .size(12.0),
                                );
                            }
                            for (idx, card) in state.cards.iter().enumerate() {
                                let is_sel = idx == state.selected_card_idx;
                                let border_col = if is_sel { pal.accent } else { pal.border };
                                let resp = egui::Frame::new()
                                    .fill(if is_sel {
                                        tint_bg(pal.accent, pal.dark)
                                    } else {
                                        pal.bg_card
                                    })
                                    .stroke(Stroke::new(if is_sel { 1.5_f32 } else { 1.0_f32 }, border_col))
                                    .corner_radius(CornerRadius::same(6))
                                    .inner_margin(egui::Margin::same(7))
                                    .show(ui, |ui| {
                                        ui.horizontal(|ui| {
                                            let (status_txt, status_col) = if card.written_to_disk {
                                                ("WRITTEN ✓", pal.success)
                                            } else {
                                                ("STAGED", pal.warning)
                                            };
                                            draw_pill_badge(
                                                ui,
                                                status_txt,
                                                status_col,
                                                tint_bg(status_col, pal.dark),
                                            );
                                            let op_txt = if card.diff.exists_before {
                                                "MODIFY"
                                            } else {
                                                "CREATE"
                                            };
                                            ui.label(
                                                RichText::new(op_txt)
                                                    .size(10.5)
                                                    .color(pal.text_muted)
                                                    .strong(),
                                            );
                                        });
                                        ui.label(
                                            RichText::new(&card.change.file_path)
                                                .monospace()
                                                .size(12.0)
                                                .strong()
                                                .color(pal.text_primary),
                                        );
                                        ui.horizontal(|ui| {
                                            ui.label(
                                                RichText::new(format!(
                                                    "+{}",
                                                    card.diff.added_lines
                                                ))
                                                .monospace()
                                                .size(11.5)
                                                .color(pal.success),
                                            );
                                            ui.label(
                                                RichText::new(format!(
                                                    "-{}",
                                                    card.diff.removed_lines
                                                ))
                                                .monospace()
                                                .size(11.5)
                                                .color(pal.danger),
                                            );
                                        });
                                    })
                                    .response;
                                if resp.interact(egui::Sense::click()).clicked() {
                                    state.selected_card_idx = idx;
                                    state.previewed_workspace_file = None;
                                }
                                ui.add_space(4.0);
                            }
                        });
                });
        });

        // RIGHT COLUMN: Color-Coded Unified Diff / Selected Workspace File Viewer
        ui.vertical(|ui| {
            ui.set_width(ui.available_width().max(240.0));
            ui.set_height(avail_h);

            egui::Frame::new()
                .fill(pal.bg_panel)
                .stroke(Stroke::new(1.0_f32, pal.border))
                .corner_radius(CornerRadius::same(7))
                .inner_margin(egui::Margin::same(8))
                .show(ui, |ui| {
                    if let Some((ref path, ref content)) = state.previewed_workspace_file {
                        let mut close_preview = false;
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(format!("📄 Workspace File: {path}"))
                                    .monospace()
                                    .strong(),
                            );
                            if ui.small_button("✕ Back to Diff").clicked() {
                                close_preview = true;
                            }
                        });
                        if close_preview {
                            state.previewed_workspace_file = None;
                        } else {
                            ui.separator();
                            egui::ScrollArea::both()
                                .id_salt("ws_raw_file_preview")
                                .max_height(avail_h - 48.0)
                                .show(ui, |ui| {
                                    ui.add(
                                        egui::Label::new(
                                            RichText::new(content)
                                                .monospace()
                                                .size(12.0)
                                                .color(pal.text_primary),
                                        )
                                        .selectable(true),
                                    );
                                });
                        }
                    } else if let Some(card) = state.cards.get(state.selected_card_idx) {
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(format!("Unified Diff · {}", card.change.file_path))
                                    .monospace()
                                    .strong(),
                            );
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if ui.small_button("📋 Copy File Code").clicked() {
                                        ui.ctx().copy_text(card.change.code.clone());
                                    }
                                },
                            );
                        });
                        ui.separator();
                        egui::ScrollArea::both()
                            .id_salt("coder_unified_diff_scroll")
                            .max_height(avail_h - 48.0)
                            .show(ui, |ui| {
                                render_unified_diff(ui, &card.diff.unified_diff, pal);
                            });
                    } else {
                        ui.label(
                            RichText::new(
                                "Unified Diff & File Inspector\n\nSelect any changed file card or click a file in the Workspace Explorer on the left to inspect its contents.",
                            )
                            .color(pal.text_muted),
                        );
                    }
                });
        });
    });

    actions
}

fn draw_four_stage_pipeline_banner(
    ui: &mut Ui,
    state: &CoderVisualizerState,
    pal: &StudioPalette,
) {
    let desired = Vec2::new(ui.available_width(), 64.0);
    let (rect, _) = ui.allocate_exact_size(desired, egui::Sense::hover());
    let painter = ui.painter_at(rect);

    painter.rect(
        rect,
        CornerRadius::same(8),
        pal.bg_panel,
        Stroke::new(1.0_f32, pal.border),
        egui::StrokeKind::Inside,
    );

    let coder_col = provider_color(state.active_coder, pal.dark);
    let elapsed_secs = state
        .started_at
        .map(|t| t.elapsed().as_secs_f32())
        .unwrap_or(state.last_duration_ms as f32 / 1000.0);

    if state.phase == VisualizerPhase::CoderRunning {
        ui.ctx().request_repaint_after(std::time::Duration::from_millis(60));
    }

    let total_add: usize = state.cards.iter().map(|c| c.diff.added_lines).sum();
    let total_del: usize = state.cards.iter().map(|c| c.diff.removed_lines).sum();

    let stages: [(String, String, bool, bool); 4] = [
        (
            "1. Approved Spec".to_string(),
            "Blueprint / Audit".to_string(),
            state.phase != VisualizerPhase::Idle,
            false,
        ),
        (
            format!("2. {} Coder", state.active_coder.short_name()),
            if state.phase == VisualizerPhase::CoderRunning {
                format!("Generating ({elapsed_secs:.1}s)")
            } else if state.last_duration_ms > 0 {
                format!("Done ({:.1}s)", state.last_duration_ms as f32 / 1000.0)
            } else {
                "Ready".to_string()
            },
            matches!(
                state.phase,
                VisualizerPhase::StagedForReview | VisualizerPhase::WrittenToWorkspace
            ),
            state.phase == VisualizerPhase::CoderRunning,
        ),
        (
            "3. Diff & Safety".to_string(),
            if state.cards.is_empty() {
                "Path & Fence Guard".to_string()
            } else {
                format!("{} files (+{total_add}/-{total_del})", state.cards.len())
            },
            !state.cards.is_empty(),
            false,
        ),
        (
            "4. Target Checkout".to_string(),
            match state.phase {
                VisualizerPhase::WrittenToWorkspace => "Written ✓ (Undoable)".to_string(),
                VisualizerPhase::StagedForReview => "Staged for Review".to_string(),
                VisualizerPhase::Reverted => "Reverted ↶".to_string(),
                VisualizerPhase::Failed => "Failed ✕".to_string(),
                _ => "Main / Worktree".to_string(),
            },
            state.phase == VisualizerPhase::WrittenToWorkspace,
            false,
        ),
    ];

    let step_w = rect.width() / 4.0;
    for (i, (title, sub, done, active_pulse)) in stages.iter().enumerate() {
        let cx = rect.left() + step_w * (i as f32 + 0.5);
        let cy = rect.center().y;

        if i < 3 {
            let next_cx = rect.left() + step_w * (i as f32 + 1.5);
            let line_col = if *done { pal.success } else { pal.border };
            painter.line_segment(
                [Pos2::new(cx + 58.0, cy), Pos2::new(next_cx - 58.0, cy)],
                Stroke::new(2.0_f32, line_col),
            );
        }

        let box_rect = Rect::from_center_size(Pos2::new(cx, cy), Vec2::new(step_w - 22.0, 46.0));
        let stroke_col = if *active_pulse {
            coder_col
        } else if *done {
            pal.success
        } else {
            pal.border
        };

        if *active_pulse {
            let pulse = (elapsed_secs * 4.5).sin().abs();
            let glow = coder_col.gamma_multiply(0.25 + 0.35 * pulse);
            painter.rect(
                box_rect.expand(2.5),
                CornerRadius::same(8),
                Color32::TRANSPARENT,
                Stroke::new(2.2_f32, glow),
                egui::StrokeKind::Outside,
            );
        }

        painter.rect(
            box_rect,
            CornerRadius::same(7),
            pal.bg_card,
            Stroke::new(1.3_f32, stroke_col),
            egui::StrokeKind::Inside,
        );

        painter.text(
            Pos2::new(box_rect.center().x, box_rect.top() + 15.0),
            egui::Align2::CENTER_CENTER,
            title,
            FontId::proportional(12.5),
            pal.text_primary,
        );
        painter.text(
            Pos2::new(box_rect.center().x, box_rect.bottom() - 13.0),
            egui::Align2::CENTER_CENTER,
            sub,
            FontId::monospace(10.8),
            if *active_pulse {
                coder_col
            } else if *done {
                pal.success
            } else {
                pal.text_muted
            },
        );
    }
}
