use crate::gui::theme::{draw_pill_badge, provider_color, tint_bg, StudioPalette};
use crate::model::{
    ConnectionMode, GeminiApiStyle, ModelProgressEvent, ModelProviderType, ModelRequest,
    OpenAiApiStyle, ProposedFileChange, ProviderConfig, SkillPreset,
};
use crate::oauth::authorize_in_browser;
use crate::providers::cli::{
    check_cli_auth_status, launch_cli_browser_login, CliAuthState, CliAuthStatus,
};
use crate::providers::discovery::{
    clear_discovery_cache, fetch_available_models, DiscoveredModel,
};
use crate::providers::{auto_detect_environment_if_needed, ConfiguredModelClient, ModelClient};
use crate::ssh_mount::{ActiveSshMount, RemoteBrowseResult, SshMountService};
use crate::storage::{
    OAuthSessionStore, SecretStorage, SshMountMode, SshMountProfile, StudioConfigStore,
};
use egui::{Color32, Context, CornerRadius, RichText, Stroke};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;

#[derive(Debug)]
pub enum DialogAsyncEvent {
    CliAuthChecked(ModelProviderType, CliAuthStatus),
    ModelsDiscovered {
        provider: ModelProviderType,
        models: Vec<DiscoveredModel>,
        source: String,
        error: String,
    },
    ModelTestFinished {
        provider: ModelProviderType,
        status: String,
        ok: bool,
    },
    OAuthFinished {
        provider: ModelProviderType,
        status: String,
        ok: bool,
    },
    SshProgress(String),
    SshTestFinished(Result<String, String>),
    SshBrowseFinished(Result<RemoteBrowseResult, String>),
    SshMountFinished(Result<ActiveSshMount, String>),
    LocalFolderPicked(PathBuf),
    FilesAttached(Vec<PathBuf>),
    SshKeyPicked(PathBuf),
}

pub struct ModelsDialogState {
    pub open: bool,
    pub selected_provider: ModelProviderType,
    pub api_key_inputs: HashMap<ModelProviderType, String>,
    pub oauth_secret_inputs: HashMap<ModelProviderType, String>,
    pub cli_statuses: HashMap<ModelProviderType, CliAuthStatus>,
    pub discovered: HashMap<ModelProviderType, Vec<DiscoveredModel>>,
    pub status_notes: HashMap<ModelProviderType, (String, bool)>,
    pub busy_providers: HashMap<ModelProviderType, bool>,
}

impl Default for ModelsDialogState {
    fn default() -> Self {
        let mut api_keys = HashMap::new();
        let mut oauth_secrets = HashMap::new();
        for p in ModelProviderType::ALL {
            api_keys.insert(p, SecretStorage::get_stored_api_key(p));
            oauth_secrets.insert(p, SecretStorage::get_oauth_client_secret(p));
        }
        Self {
            open: false,
            selected_provider: ModelProviderType::Claude,
            api_key_inputs: api_keys,
            oauth_secret_inputs: oauth_secrets,
            cli_statuses: HashMap::new(),
            discovered: HashMap::new(),
            status_notes: HashMap::new(),
            busy_providers: HashMap::new(),
        }
    }
}

pub struct SshDialogState {
    pub open: bool,
    pub selected_profile_id: String,
    pub draft: SshMountProfile,
    pub password_in_ram: String,
    pub remote_browser: Option<RemoteBrowseResult>,
    pub status_text: String,
    pub is_error: bool,
    pub busy: bool,
    pub cancel_flag: Arc<AtomicBool>,
}

impl Default for SshDialogState {
    fn default() -> Self {
        Self {
            open: false,
            selected_profile_id: String::new(),
            draft: SshMountProfile::default(),
            password_in_ram: String::new(),
            remote_browser: None,
            status_text: "Ready — select a saved SSH profile or enter host & remote folder."
                .to_string(),
            is_error: false,
            busy: false,
            cancel_flag: Arc::new(AtomicBool::new(false)),
        }
    }
}

#[derive(Default)]
pub struct SkillsDialogState {
    pub open: bool,
}

pub struct SnippetDialogState {
    pub open: bool,
    pub title: String,
    pub language: String,
    pub content: String,
}

impl Default for SnippetDialogState {
    fn default() -> Self {
        Self {
            open: false,
            title: "snippet.rs".to_string(),
            language: "rust".to_string(),
            content: String::new(),
        }
    }
}

#[derive(Default)]
pub struct ProtectedConfirmModal {
    pub open: bool,
    pub protected_paths: Vec<String>,
    pub pending_changes: Vec<ProposedFileChange>,
    pub target_dir: PathBuf,
}

pub fn render_models_dialog(
    ctx: &Context,
    dlg: &mut ModelsDialogState,
    config_store: &mut StudioConfigStore,
    tx: &Sender<DialogAsyncEvent>,
    pal: &StudioPalette,
) {
    if !dlg.open {
        return;
    }
    let mut keep_open = true;
    let mut close_clicked = false;
    egui::Window::new("⚙ Configure AI Models (Claude · ChatGPT · Gemini)")
        .open(&mut keep_open)
        .order(egui::Order::Foreground)
        .collapsible(false)
        .fade_out(false)
        .resizable(true)
        .vscroll(true)
        .pivot(egui::Align2::CENTER_CENTER)
        .default_pos(ctx.screen_rect().center())
        .constrain(true)
        .default_width(680.0)
        .max_height((ctx.screen_rect().height() - 100.0).max(340.0))
        .frame(
            egui::Frame::window(&ctx.style())
                .fill(pal.bg_card)
                .stroke(Stroke::new(1.5_f32, pal.accent)),
        )
        .show(ctx, |ui| {
            ui.horizontal(|ui| {
                for prov in ModelProviderType::ALL {
                    let col = provider_color(prov, pal.dark);
                    let is_sel = dlg.selected_provider == prov;
                    let enabled = config_store.state.provider_config(prov).enabled;
                    let label = format!(
                        "{} {}",
                        if enabled { "●" } else { "○" },
                        prov.full_name()
                    );
                    if ui
                        .selectable_label(
                            is_sel,
                            RichText::new(label).color(col).strong(),
                        )
                        .clicked()
                    {
                        dlg.selected_provider = prov;
                    }
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui
                        .button("⚡ Auto-Detect CLIs & Keys")
                        .on_hover_text("Scan PATH for signed-in claude, codex, agy CLIs and environment API keys")
                        .clicked()
                    {
                        config_store.state.auto_detected_once = false;
                        auto_detect_environment_if_needed(&mut config_store.state);
                        config_store.save_to_disk();
                        for p in ModelProviderType::ALL {
                            spawn_cli_check_and_discovery(
                                p,
                                config_store.state.provider_config(p).clone(),
                                true,
                                tx.clone(),
                                ctx.clone(),
                            );
                        }
                    }
                });
            });
            ui.separator();

            let prov = dlg.selected_provider;
            let p_col = provider_color(prov, pal.dark);
            let is_busy = dlg.busy_providers.get(&prov).copied().unwrap_or(false);

            // Trigger initial background CLI check + discovery when first viewing a provider
            if !dlg.cli_statuses.contains_key(&prov) && !is_busy {
                dlg.busy_providers.insert(prov, true);
                spawn_cli_check_and_discovery(
                    prov,
                    config_store.state.provider_config(prov).clone(),
                    false,
                    tx.clone(),
                    ctx.clone(),
                );
            }

            let mut changed = false;
            {
                let cfg = config_store.state.provider_config_mut(prov);

                ui.horizontal(|ui| {
                    if ui
                        .checkbox(&mut cfg.enabled, RichText::new(format!("Enable {}", prov.full_name())).strong().color(p_col))
                        .changed()
                    {
                        changed = true;
                    }
                });

                ui.add_space(4.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Connection Method:").strong());
                    for mode in ConnectionMode::ALL {
                        if ui
                            .selectable_value(&mut cfg.connection_mode, mode, mode.display_name())
                            .changed()
                        {
                            changed = true;
                            dlg.busy_providers.insert(prov, true);
                            spawn_cli_check_and_discovery(
                                prov,
                                cfg.clone(),
                                true,
                                tx.clone(),
                                ctx.clone(),
                            );
                        }
                    }
                });

                ui.separator();

                match cfg.connection_mode {
                    ConnectionMode::LocalCli => {
                        egui::Grid::new("cli_cfg_grid")
                            .num_columns(2)
                            .spacing([10.0, 7.0])
                            .show(ui, |ui| {
                                ui.label("CLI Executable:");
                                if ui
                                    .add(
                                        egui::TextEdit::singleline(&mut cfg.cli_executable)
                                            .desired_width(360.0)
                                            .hint_text(prov.default_cli_executable()),
                                    )
                                    .changed()
                                {
                                    changed = true;
                                }
                                ui.end_row();

                                ui.label("Headless Flags:");
                                if ui
                                    .add(
                                        egui::TextEdit::singleline(&mut cfg.cli_args)
                                            .desired_width(440.0)
                                            .hint_text(prov.default_cli_args()),
                                    )
                                    .changed()
                                {
                                    changed = true;
                                }
                                ui.end_row();
                            });

                        ui.add_space(4.0);
                        ui.horizontal(|ui| {
                            if let Some(st) = dlg.cli_statuses.get(&prov) {
                                let badge_col = match st.state {
                                    CliAuthState::SignedIn => pal.success,
                                    CliAuthState::SignedOut | CliAuthState::NotInstalled => {
                                        pal.warning
                                    }
                                    CliAuthState::Unknown => pal.accent,
                                };
                                draw_pill_badge(
                                    ui,
                                    &st.detail,
                                    badge_col,
                                    tint_bg(badge_col, pal.dark),
                                );
                            }
                            if ui.button("🔑 Sign In via CLI").clicked() {
                                let exe = cfg.effective_cli_executable(prov);
                                match launch_cli_browser_login(prov, &exe) {
                                    Ok(msg) => {
                                        dlg.status_notes.insert(prov, (msg, true));
                                    }
                                    Err(err) => {
                                        dlg.status_notes.insert(prov, (err, false));
                                    }
                                }
                            }
                            if ui.button("↻ Re-check CLI").clicked() {
                                dlg.busy_providers.insert(prov, true);
                                spawn_cli_check_and_discovery(
                                    prov,
                                    cfg.clone(),
                                    true,
                                    tx.clone(),
                                    ctx.clone(),
                                );
                            }
                        });
                    }
                    ConnectionMode::RestApi => {
                        let key_entry = dlg.api_key_inputs.entry(prov).or_default();
                        egui::Grid::new("rest_cfg_grid")
                            .num_columns(2)
                            .spacing([10.0, 7.0])
                            .show(ui, |ui| {
                                ui.label(format!("API Key ({}):", prov.env_var_name()));
                                ui.horizontal(|ui| {
                                    let edited = ui
                                        .add(
                                            egui::TextEdit::singleline(key_entry)
                                                .password(true)
                                                .desired_width(340.0)
                                                .hint_text("Stored in OS Keychain / 0600 vault (or leave empty to use env var)"),
                                        )
                                        .changed();
                                    if edited {
                                        SecretStorage::save_api_key(prov, key_entry);
                                    }
                                    if !SecretStorage::resolve_api_key(prov).is_empty() {
                                        draw_pill_badge(
                                            ui,
                                            "Key Ready ✓",
                                            pal.success,
                                            tint_bg(pal.success, pal.dark),
                                        );
                                    }
                                });
                                ui.end_row();

                                ui.label("Endpoint URL:");
                                if ui
                                    .add(
                                        egui::TextEdit::singleline(&mut cfg.base_url)
                                            .desired_width(420.0)
                                            .hint_text(prov.default_base_url()),
                                    )
                                    .changed()
                                {
                                    changed = true;
                                }
                                ui.end_row();

                                if prov == ModelProviderType::Chatgpt {
                                    ui.label("OpenAI API Style:");
                                    ui.horizontal(|ui| {
                                        changed |= ui
                                            .selectable_value(
                                                &mut cfg.open_ai_api_style,
                                                OpenAiApiStyle::Responses,
                                                "Responses API (/v1/responses)",
                                            )
                                            .changed();
                                        changed |= ui
                                            .selectable_value(
                                                &mut cfg.open_ai_api_style,
                                                OpenAiApiStyle::ChatCompletions,
                                                "Chat Completions (/v1/chat/completions)",
                                            )
                                            .changed();
                                    });
                                    ui.end_row();
                                } else if prov == ModelProviderType::Gemini {
                                    ui.label("Gemini API Style:");
                                    ui.horizontal(|ui| {
                                        changed |= ui
                                            .selectable_value(
                                                &mut cfg.gemini_api_style,
                                                GeminiApiStyle::Interactions,
                                                "Interactions API (/v1beta/interactions)",
                                            )
                                            .changed();
                                        changed |= ui
                                            .selectable_value(
                                                &mut cfg.gemini_api_style,
                                                GeminiApiStyle::GenerateContent,
                                                "GenerateContent (:generateContent)",
                                            )
                                            .changed();
                                    });
                                    ui.end_row();
                                }
                            });
                    }
                    ConnectionMode::OauthBrowser => {
                        let sec_entry = dlg.oauth_secret_inputs.entry(prov).or_default();
                        egui::Grid::new("oauth_cfg_grid")
                            .num_columns(2)
                            .spacing([10.0, 7.0])
                            .show(ui, |ui| {
                                ui.label("OAuth Client ID:");
                                changed |= ui
                                    .add(
                                        egui::TextEdit::singleline(&mut cfg.oauth_client_id)
                                            .desired_width(360.0),
                                    )
                                    .changed();
                                ui.end_row();

                                ui.label("Client Secret (optional):");
                                if ui
                                    .add(
                                        egui::TextEdit::singleline(sec_entry)
                                            .password(true)
                                            .desired_width(360.0),
                                    )
                                    .changed()
                                {
                                    SecretStorage::save_oauth_client_secret(prov, sec_entry);
                                }
                                ui.end_row();

                                ui.label("Scopes:");
                                changed |= ui
                                    .add(
                                        egui::TextEdit::singleline(&mut cfg.oauth_scopes)
                                            .desired_width(360.0),
                                    )
                                    .changed();
                                ui.end_row();
                            });

                        changed |= ui
                            .checkbox(
                                &mut cfg.oauth_temporary_only,
                                "Keep OAuth session in RAM only (clear on quit)",
                            )
                            .changed();

                        ui.horizontal(|ui| {
                            let has_tok = OAuthSessionStore::has_usable_session(prov);
                            draw_pill_badge(
                                ui,
                                if has_tok {
                                    "OAuth Session Active ✓"
                                } else {
                                    "Not Signed In"
                                },
                                if has_tok { pal.success } else { pal.warning },
                                tint_bg(
                                    if has_tok { pal.success } else { pal.warning },
                                    pal.dark,
                                ),
                            );
                            if ui
                                .add_enabled(!is_busy, egui::Button::new("🌐 Sign In in Browser"))
                                .clicked()
                            {
                                dlg.busy_providers.insert(prov, true);
                                let cfg_clone = cfg.clone();
                                let secret_clone = SecretStorage::get_oauth_client_secret(prov);
                                let tx_c = tx.clone();
                                let ctx_c = ctx.clone();
                                std::thread::spawn(move || {
                                    let cancel = AtomicBool::new(false);
                                    let res = authorize_in_browser(
                                        prov,
                                        &cfg_clone,
                                        &secret_clone,
                                        |_msg| {},
                                        &cancel,
                                    );
                                    let (status, ok) = match res {
                                        Ok(_) => (
                                            format!(
                                                "{} OAuth 2.0 PKCE sign-in succeeded!",
                                                prov.short_name()
                                            ),
                                            true,
                                        ),
                                        Err(e) => (e, false),
                                    };
                                    let _ = tx_c.send(DialogAsyncEvent::OAuthFinished {
                                        provider: prov,
                                        status,
                                        ok,
                                    });
                                    ctx_c.request_repaint();
                                });
                            }
                            if has_tok && ui.button("Sign Out").clicked() {
                                OAuthSessionStore::clear_session(prov);
                            }
                        });
                    }
                }

                ui.separator();

                // Live Model Selector + Refresh + Test Model
                ui.horizontal(|ui| {
                    ui.label(RichText::new("Model:").strong());
                    let models = dlg.discovered.get(&prov).cloned().unwrap_or_default();
                    let current_display = if cfg.model_id.trim().is_empty() {
                        "auto (Provider Default)".to_string()
                    } else {
                        cfg.model_id.clone()
                    };
                    egui::ComboBox::from_id_salt(("model_id_combo", prov))
                        .width(270.0)
                        .selected_text(current_display)
                        .show_ui(ui, |ui| {
                            if ui
                                .selectable_label(
                                    cfg.model_id.is_empty() || cfg.model_id == "auto",
                                    "auto — Provider / CLI Default",
                                )
                                .clicked()
                            {
                                cfg.model_id = "auto".to_string();
                                changed = true;
                            }
                            for m in &models {
                                if m.id == "auto" {
                                    continue;
                                }
                                if ui
                                    .selectable_label(cfg.model_id == m.id, m.combo_label())
                                    .clicked()
                                {
                                    cfg.model_id = m.id.clone();
                                    changed = true;
                                }
                            }
                        });

                    if ui
                        .add(
                            egui::TextEdit::singleline(&mut cfg.model_id)
                                .desired_width(155.0)
                                .hint_text("or type model id"),
                        )
                        .changed()
                    {
                        changed = true;
                    }

                    if ui
                        .add_enabled(!is_busy, egui::Button::new("↻ Refresh Models"))
                        .clicked()
                    {
                        clear_discovery_cache();
                        dlg.busy_providers.insert(prov, true);
                        spawn_cli_check_and_discovery(
                            prov,
                            cfg.clone(),
                            true,
                            tx.clone(),
                            ctx.clone(),
                        );
                    }

                    if ui
                        .add_enabled(!is_busy, egui::Button::new("▶ Test Model"))
                        .clicked()
                    {
                        dlg.busy_providers.insert(prov, true);
                        dlg.status_notes.insert(
                            prov,
                            (format!("Testing {} connection...", prov.short_name()), true),
                        );
                        let cfg_clone = cfg.clone();
                        let tx_c = tx.clone();
                        let ctx_c = ctx.clone();
                        std::thread::spawn(move || {
                            let client = ConfiguredModelClient {
                                provider: prov,
                                config: cfg_clone,
                            };
                            let req = ModelRequest {
                                system_prompt: "Reply concisely.".to_string(),
                                user_prompt: "Reply with the exact word READY.".to_string(),
                                max_output_tokens: 256,
                                timeout_seconds: 45,
                                ..ModelRequest::default()
                            };
                            let cancel = AtomicBool::new(false);
                            let mut noop = |_ev: ModelProgressEvent| {};
                            let resp = client.generate(&req, &mut noop, &cancel);
                            let (status, ok) = if resp.success {
                                (
                                    format!(
                                        "✓ {} (`{}`) responded in {:.1}s: {}",
                                        prov.short_name(),
                                        resp.model_id,
                                        resp.latency_ms as f64 / 1000.0,
                                        resp.content.lines().next().unwrap_or("OK").trim()
                                    ),
                                    true,
                                )
                            } else {
                                (format!("✕ {}", resp.error_message), false)
                            };
                            let _ = tx_c.send(DialogAsyncEvent::ModelTestFinished {
                                provider: prov,
                                status,
                                ok,
                            });
                            ctx_c.request_repaint();
                        });
                    }
                });

                if let Some((note, ok)) = dlg.status_notes.get(&prov) {
                    ui.add_space(4.0);
                    let col = if *ok { pal.success } else { pal.danger };
                    ui.label(RichText::new(note).color(col).size(12.0));
                }
            }

            if changed {
                config_store.save_to_disk();
            }

            ui.separator();
            ui.horizontal(|ui| {
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("Done").clicked() {
                        close_clicked = true;
                    }
                });
            });
        });

    if !keep_open || close_clicked {
        dlg.open = false;
    }
}

fn spawn_cli_check_and_discovery(
    provider: ModelProviderType,
    cfg: ProviderConfig,
    force_refresh: bool,
    tx: Sender<DialogAsyncEvent>,
    ctx: Context,
) {
    std::thread::spawn(move || {
        let exe = cfg.effective_cli_executable(provider);
        let auth = check_cli_auth_status(provider, &exe);
        let _ = tx.send(DialogAsyncEvent::CliAuthChecked(provider, auth));

        let cancel = AtomicBool::new(false);
        let disc = fetch_available_models(provider, &cfg, None, force_refresh, &cancel);
        let _ = tx.send(DialogAsyncEvent::ModelsDiscovered {
            provider,
            models: disc.models,
            source: disc.source,
            error: disc.error_message,
        });
        ctx.request_repaint();
    });
}

pub fn render_ssh_mount_dialog(
    ctx: &Context,
    dlg: &mut SshDialogState,
    config_store: &mut StudioConfigStore,
    ssh_service: &Arc<SshMountService>,
    tx: &Sender<DialogAsyncEvent>,
    pal: &StudioPalette,
) -> Option<PathBuf> {
    if !dlg.open {
        return None;
    }
    let mut unmounted_clear = None;
    let mut keep_open = true;
    let mut close_clicked = false;

    egui::Window::new("🌐 Mount Remote Directory via SSH")
        .open(&mut keep_open)
        .order(egui::Order::Foreground)
        .collapsible(false)
        .fade_out(false)
        .resizable(true)
        .vscroll(true)
        .pivot(egui::Align2::CENTER_CENTER)
        .default_pos(ctx.screen_rect().center())
        .constrain(true)
        .default_width(660.0)
        .max_height((ctx.screen_rect().height() - 100.0).max(340.0))
        .frame(
            egui::Frame::window(&ctx.style())
                .fill(pal.bg_card)
                .stroke(Stroke::new(1.5_f32, pal.accent)),
        )
        .show(ctx, |ui| {
            // Active mount status banner
            if let Some(active) = ssh_service.active_mount() {
                egui::Frame::new()
                    .fill(tint_bg(pal.success, pal.dark))
                    .stroke(Stroke::new(1.0_f32, pal.success))
                    .corner_radius(CornerRadius::same(6))
                    .inner_margin(egui::Margin::symmetric(8, 6))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(format!("✓ Active Mount: {}", active.status_note))
                                    .color(pal.success)
                                    .strong(),
                            );
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if ui
                                        .add_enabled(!dlg.busy, egui::Button::new("⏏ Unmount"))
                                        .clicked()
                                    {
                                        match ssh_service.unmount_current() {
                                            Ok(msg) => {
                                                dlg.status_text = msg;
                                                dlg.is_error = false;
                                                unmounted_clear = Some(PathBuf::new());
                                            }
                                            Err(e) => {
                                                dlg.status_text = e;
                                                dlg.is_error = true;
                                            }
                                        }
                                    }
                                    if ui
                                        .add_enabled(!dlg.busy, egui::Button::new("↻ Sync Remote"))
                                        .clicked()
                                    {
                                        dlg.busy = true;
                                        dlg.is_error = false;
                                        dlg.status_text = "Re-syncing remote directory...".to_string();
                                        let cancel = Arc::new(AtomicBool::new(false));
                                        dlg.cancel_flag = Arc::clone(&cancel);
                                        let svc = Arc::clone(ssh_service);
                                        let pw = dlg.password_in_ram.clone();
                                        let tx_c = tx.clone();
                                        let ctx_c = ctx.clone();
                                        std::thread::spawn(move || {
                                            let tx_p = tx_c.clone();
                                            let ctx_p = ctx_c.clone();
                                            let mut prog = |m: &str| {
                                                let _ = tx_p
                                                    .send(DialogAsyncEvent::SshProgress(m.to_string()));
                                                ctx_p.request_repaint();
                                            };
                                            let res = svc.sync_from_remote(&pw, &mut prog, &cancel);
                                            let _ = tx_c.send(DialogAsyncEvent::SshMountFinished(res));
                                            ctx_c.request_repaint();
                                        });
                                    }
                                },
                            );
                        });
                    });
                ui.add_space(5.0);
            }

            // Saved SSH Bookmark Row
            ui.horizontal(|ui| {
                ui.label(RichText::new("Saved Bookmark:").strong());
                let current_title = config_store
                    .state
                    .ssh_profiles
                    .iter()
                    .find(|p| p.id == dlg.selected_profile_id)
                    .map(SshMountProfile::effective_label)
                    .unwrap_or_else(|| "(New SSH Connection)".to_string());

                egui::ComboBox::from_id_salt("ssh_saved_bookmarks")
                    .width(260.0)
                    .selected_text(current_title)
                    .show_ui(ui, |ui| {
                        if ui
                            .selectable_label(
                                dlg.selected_profile_id.is_empty(),
                                "(New SSH Connection)",
                            )
                            .clicked()
                        {
                            dlg.selected_profile_id.clear();
                            dlg.draft = SshMountProfile::default();
                        }
                        for p in &config_store.state.ssh_profiles {
                            if ui
                                .selectable_label(
                                    dlg.selected_profile_id == p.id,
                                    p.effective_label(),
                                )
                                .clicked()
                            {
                                dlg.selected_profile_id = p.id.clone();
                                dlg.draft = p.clone();
                            }
                        }
                    });

                if ui.button("💾 Save Bookmark").clicked() {
                    let saved = config_store.upsert_ssh_profile(dlg.draft.clone());
                    dlg.selected_profile_id = saved.id.clone();
                    dlg.draft = saved;
                    dlg.status_text = format!("Saved SSH bookmark '{}'.", dlg.draft.effective_label());
                    dlg.is_error = false;
                }
                if !dlg.selected_profile_id.is_empty() && ui.button("🗑 Delete").clicked() {
                    let id = dlg.selected_profile_id.clone();
                    config_store.delete_ssh_profile(&id);
                    dlg.selected_profile_id.clear();
                    dlg.status_text = "Deleted saved SSH bookmark.".to_string();
                }
            });

            ui.separator();

            egui::Grid::new("ssh_form_grid")
                .num_columns(2)
                .spacing([10.0, 7.0])
                .show(ui, |ui| {
                    ui.label("Bookmark Label:");
                    ui.add(
                        egui::TextEdit::singleline(&mut dlg.draft.label)
                            .desired_width(360.0)
                            .hint_text("e.g. waypost-home"),
                    );
                    ui.end_row();

                    ui.label("Host / Alias:");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut dlg.draft.host)
                                .desired_width(210.0)
                                .hint_text("home-devops or 192.168.1.50"),
                        );
                        ui.label("User:");
                        ui.add(
                            egui::TextEdit::singleline(&mut dlg.draft.user).desired_width(110.0),
                        );
                        ui.label("Port:");
                        let mut port_val = dlg.draft.port as u32;
                        if ui
                            .add(egui::DragValue::new(&mut port_val).range(1..=65535))
                            .changed()
                        {
                            dlg.draft.port = port_val as u16;
                        }
                    });
                    ui.end_row();

                    ui.label("Remote Directory:");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut dlg.draft.remote_path)
                                .desired_width(320.0)
                                .hint_text("/opt/repo/my-project or ~/projects/app"),
                        );
                        if ui
                            .add_enabled(!dlg.busy, egui::Button::new("📂 Browse Remote..."))
                            .clicked()
                        {
                            spawn_ssh_browse(
                                dlg,
                                Arc::clone(ssh_service),
                                dlg.draft.remote_path.clone(),
                                tx.clone(),
                                ctx.clone(),
                            );
                        }
                    });
                    ui.end_row();

                    ui.label("SSH Key (optional):");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut dlg.draft.identity_file)
                                .desired_width(320.0)
                                .hint_text("~/.ssh/id_ed25519 (leave empty for default SSH agent/config)"),
                        );
                        if ui.button("Browse Key...").clicked() {
                            let tx_k = tx.clone();
                            let ctx_k = ctx.clone();
                            std::thread::spawn(move || {
                                if let Some(f) = rfd::FileDialog::new().pick_file() {
                                    let _ = tx_k.send(DialogAsyncEvent::SshKeyPicked(f));
                                    ctx_k.request_repaint();
                                }
                            });
                        }
                    });
                    ui.end_row();

                    ui.label("Password / Passphrase:");
                    ui.add(
                        egui::TextEdit::singleline(&mut dlg.password_in_ram)
                            .password(true)
                            .desired_width(320.0)
                            .hint_text("Optional — kept in RAM only, never saved to disk"),
                    );
                    ui.end_row();

                    ui.label("Jump Host (-J):");
                    ui.add(
                        egui::TextEdit::singleline(&mut dlg.draft.jump_host)
                            .desired_width(320.0)
                            .hint_text("Optional bastion user@bastion:22"),
                    );
                    ui.end_row();

                    ui.label("Mount Strategy:");
                    egui::ComboBox::from_id_salt("ssh_mount_mode_combo")
                        .width(340.0)
                        .selected_text(dlg.draft.mount_mode.display_name())
                        .show_ui(ui, |ui| {
                            for m in SshMountMode::ALL {
                                ui.selectable_value(&mut dlg.draft.mount_mode, m, m.display_name());
                            }
                        });
                    ui.end_row();
                });

            ui.checkbox(
                &mut dlg.draft.strict_host_key_checking,
                "Require pre-existing known_hosts entry (StrictHostKeyChecking=yes)",
            );

            // Interactive Remote Directory Browser Panel (if opened)
            if let Some(browser) = dlg.remote_browser.clone() {
                ui.separator();
                egui::Frame::new()
                    .fill(pal.bg_code)
                    .stroke(Stroke::new(1.0_f32, pal.border))
                    .corner_radius(CornerRadius::same(6))
                    .inner_margin(egui::Margin::same(7))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(format!("Remote Path: {}", browser.resolved_path))
                                    .monospace()
                                    .strong()
                                    .color(pal.accent),
                            );
                            if let Some(ref parent) = browser.parent_path {
                                if ui
                                    .add_enabled(!dlg.busy, egui::Button::new("⬆ Up"))
                                    .clicked()
                                {
                                    dlg.draft.remote_path = parent.clone();
                                    spawn_ssh_browse(
                                        dlg,
                                        Arc::clone(ssh_service),
                                        parent.clone(),
                                        tx.clone(),
                                        ctx.clone(),
                                    );
                                }
                            }
                            if ui.small_button("✓ Use This Folder").clicked() {
                                dlg.draft.remote_path = browser.resolved_path.clone();
                                dlg.remote_browser = None;
                            }
                        });
                        egui::ScrollArea::vertical()
                            .id_salt("ssh_remote_dir_list")
                            .max_height(150.0)
                            .show(ui, |ui| {
                                for entry in &browser.entries {
                                    let icon = if entry.is_git_repo { "🌿 [git]" } else { "📁" };
                                    if ui
                                        .selectable_label(
                                            false,
                                            format!("{icon} {}", entry.name),
                                        )
                                        .clicked()
                                    {
                                        dlg.draft.remote_path = entry.full_path.clone();
                                        spawn_ssh_browse(
                                            dlg,
                                            Arc::clone(ssh_service),
                                            entry.full_path.clone(),
                                            tx.clone(),
                                            ctx.clone(),
                                        );
                                    }
                                }
                            });
                    });
            }

            ui.separator();

            let status_col = if dlg.is_error {
                pal.danger
            } else if dlg.busy {
                pal.warning
            } else {
                pal.accent
            };
            ui.label(RichText::new(&dlg.status_text).color(status_col).size(12.2));

            ui.add_space(4.0);
            ui.horizontal(|ui| {
                if ui
                    .add_enabled(!dlg.busy, egui::Button::new("🔌 Test SSH"))
                    .clicked()
                {
                    dlg.busy = true;
                    dlg.is_error = false;
                    dlg.status_text = format!(
                        "Testing SSH connection to {}...",
                        dlg.draft.user_at_host()
                    );
                    let cancel = Arc::new(AtomicBool::new(false));
                    dlg.cancel_flag = Arc::clone(&cancel);
                    let svc = Arc::clone(ssh_service);
                    let prof = dlg.draft.clone();
                    let pw = dlg.password_in_ram.clone();
                    let tx_c = tx.clone();
                    let ctx_c = ctx.clone();
                    std::thread::spawn(move || {
                        let res = svc.test_connection(&prof, &pw, &cancel);
                        let _ = tx_c.send(DialogAsyncEvent::SshTestFinished(res));
                        ctx_c.request_repaint();
                    });
                }

                if ui
                    .add_enabled(
                        !dlg.busy,
                        egui::Button::new(
                            RichText::new("🌐 Mount Remote Folder")
                                .color(Color32::WHITE)
                                .strong(),
                        )
                        .fill(pal.accent),
                    )
                    .clicked()
                {
                    let saved = config_store.upsert_ssh_profile(dlg.draft.clone());
                    dlg.selected_profile_id = saved.id.clone();
                    dlg.draft = saved.clone();
                    dlg.busy = true;
                    dlg.is_error = false;
                    dlg.status_text = format!("Mounting {}...", saved.display_spec());
                    let cancel = Arc::new(AtomicBool::new(false));
                    dlg.cancel_flag = Arc::clone(&cancel);
                    let svc = Arc::clone(ssh_service);
                    let pw = dlg.password_in_ram.clone();
                    let tx_c = tx.clone();
                    let ctx_c = ctx.clone();
                    std::thread::spawn(move || {
                        let tx_p = tx_c.clone();
                        let ctx_p = ctx_c.clone();
                        let mut prog = |m: &str| {
                            let _ = tx_p.send(DialogAsyncEvent::SshProgress(m.to_string()));
                            ctx_p.request_repaint();
                        };
                        let res = svc.mount(&saved, &pw, &mut prog, &cancel);
                        let _ = tx_c.send(DialogAsyncEvent::SshMountFinished(res));
                        ctx_c.request_repaint();
                    });
                }

                if dlg.busy
                    && ui
                        .add(
                            egui::Button::new(
                                RichText::new("■ Stop").color(Color32::WHITE).strong(),
                            )
                            .fill(pal.danger),
                        )
                        .clicked()
                {
                    dlg.cancel_flag.store(true, Ordering::Relaxed);
                    dlg.status_text = "Stopping SSH command...".to_string();
                }

                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("Close").clicked() {
                        close_clicked = true;
                    }
                });
            });
        });

    if !keep_open || close_clicked {
        dlg.open = false;
    }
    unmounted_clear
}

fn spawn_ssh_browse(
    dlg: &mut SshDialogState,
    svc: Arc<SshMountService>,
    path: String,
    tx: Sender<DialogAsyncEvent>,
    ctx: Context,
) {
    dlg.busy = true;
    dlg.is_error = false;
    dlg.status_text = format!("Listing remote folders in '{path}'...");
    let cancel = Arc::new(AtomicBool::new(false));
    dlg.cancel_flag = Arc::clone(&cancel);
    let prof = dlg.draft.clone();
    let pw = dlg.password_in_ram.clone();
    std::thread::spawn(move || {
        let res = svc.browse_remote_directories(&prof, &pw, &path, &cancel);
        let _ = tx.send(DialogAsyncEvent::SshBrowseFinished(res));
        ctx.request_repaint();
    });
}

pub fn render_skills_settings_dialog(
    ctx: &Context,
    dlg: &mut SkillsDialogState,
    config_store: &mut StudioConfigStore,
    pal: &StudioPalette,
) {
    if !dlg.open {
        return;
    }
    let mut keep_open = true;
    let mut close_clicked = false;
    let mut changed = false;

    egui::Window::new("🛡 Verification Skills, Testing & Engine Budgets")
        .open(&mut keep_open)
        .order(egui::Order::Foreground)
        .collapsible(false)
        .fade_out(false)
        .resizable(true)
        .vscroll(true)
        .pivot(egui::Align2::CENTER_CENTER)
        .default_pos(ctx.screen_rect().center())
        .constrain(true)
        .default_width(580.0)
        .max_height((ctx.screen_rect().height() - 100.0).max(340.0))
        .frame(
            egui::Frame::window(&ctx.style())
                .fill(pal.bg_card)
                .stroke(Stroke::new(1.5_f32, pal.accent)),
        )
        .show(ctx, |ui| {
            let st = &mut config_store.state;

            ui.horizontal(|ui| {
                ui.label(RichText::new("Verification Preset:").strong());
                egui::ComboBox::from_id_salt("skill_preset_combo")
                    .width(230.0)
                    .selected_text(st.agent_skills.preset.short_title())
                    .show_ui(ui, |ui| {
                        for p in SkillPreset::ALL {
                            if ui
                                .selectable_label(st.agent_skills.preset == p, p.short_title())
                                .clicked()
                            {
                                st.agent_skills = crate::model::AgentSkillConfig::for_preset(p);
                                changed = true;
                            }
                        }
                    });
            });

            ui.add_space(4.0);
            let sk = &mut st.agent_skills;
            let mut skill_toggled = false;
            skill_toggled |= ui
                .checkbox(&mut sk.no_blind_agreement, "No Blind Agreement (Verify code & signatures independently)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.topic_by_topic_audit, "Topic-by-Topic Audit (`[VERIFIED]` vs `[DISPUTED]`)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.detail_precision, "Pinpoint Precision (Exact file paths & symbols)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.devils_advocate, "Devil's Advocate (Concurrency, partial failure & adversarial probes)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.surgical_minimal_diff, "Surgical Minimal Diff (Preserve unrelated code & comments)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.security_threat_guard, "Security Threat Guard (Injection, path traversal, SSRF, secrets)")
                .changed();
            skill_toggled |= ui
                .checkbox(&mut sk.regression_test_proof, "Regression Test Proof (Demand concrete test cases)")
                .changed();
            if skill_toggled {
                sk.preset = SkillPreset::Custom;
                changed = true;
            }

            ui.separator();

            egui::Grid::new("engine_tuning_grid")
                .num_columns(2)
                .spacing([12.0, 8.0])
                .show(ui, |ui| {
                    ui.label("Iterative Review Max Rounds:");
                    changed |= ui
                        .add(egui::Slider::new(&mut st.max_review_rounds, 1..=5))
                        .changed();
                    ui.end_row();

                    ui.label("Council Cross-Critique:");
                    changed |= ui
                        .checkbox(
                            &mut st.council_cross_critique,
                            "Enable Blind Cross-Critique Round (Proposal A/B/C)",
                        )
                        .changed();
                    ui.end_row();

                    ui.label("Stage Timeout (seconds):");
                    changed |= ui
                        .add(egui::DragValue::new(&mut st.request_timeout_seconds).range(30..=1800))
                        .changed();
                    ui.end_row();

                    ui.label("Max Output Tokens:");
                    changed |= ui
                        .add(egui::DragValue::new(&mut st.max_output_tokens).range(4096..=65536))
                        .changed();
                    ui.end_row();

                    ui.label("Automated Test Command:");
                    changed |= ui
                        .add(
                            egui::TextEdit::singleline(&mut st.verification_test_command)
                                .desired_width(340.0)
                                .hint_text("Optional e.g. cargo test, pytest, npm test"),
                        )
                        .changed();
                    ui.end_row();

                    ui.label("Per-Run Cost Cap ($ USD):");
                    changed |= ui
                        .add(
                            egui::DragValue::new(&mut st.max_run_cost_usd)
                                .speed(0.05)
                                .range(0.0..=100.0)
                                .prefix("$"),
                        )
                        .on_hover_text("0.00 = unlimited")
                        .changed();
                    ui.end_row();
                });

            ui.separator();
            ui.label(RichText::new("Custom System Instructions:").strong());
            changed |= ui
                .add(
                    egui::TextEdit::multiline(&mut st.custom_system_instructions)
                        .desired_rows(3)
                        .desired_width(f32::INFINITY)
                        .hint_text("Optional project-wide instructions appended to all agent system prompts..."),
                )
                .changed();

            ui.add_space(6.0);
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui.button("Done").clicked() {
                    close_clicked = true;
                }
            });
        });

    if changed {
        config_store.save_to_disk();
    }
    if !keep_open || close_clicked {
        dlg.open = false;
    }
}

pub fn render_snippet_dialog(
    ctx: &Context,
    dlg: &mut SnippetDialogState,
    pal: &StudioPalette,
) -> Option<(String, String, String)> {
    if !dlg.open {
        return None;
    }
    let mut keep_open = true;
    let mut close_clicked = false;
    let mut added = None;

    egui::Window::new("➕ Attach Code Snippet")
        .open(&mut keep_open)
        .order(egui::Order::Foreground)
        .collapsible(false)
        .fade_out(false)
        .resizable(true)
        .vscroll(true)
        .pivot(egui::Align2::CENTER_CENTER)
        .default_pos(ctx.screen_rect().center())
        .constrain(true)
        .default_width(500.0)
        .max_height((ctx.screen_rect().height() - 100.0).max(340.0))
        .frame(
            egui::Frame::window(&ctx.style())
                .fill(pal.bg_card)
                .stroke(Stroke::new(1.5_f32, pal.accent)),
        )
        .show(ctx, |ui| {
            ui.horizontal(|ui| {
                ui.label("Label / Filename:");
                ui.text_edit_singleline(&mut dlg.title);
                ui.label("Language:");
                ui.add(egui::TextEdit::singleline(&mut dlg.language).desired_width(90.0));
            });
            ui.add_space(4.0);
            ui.add(
                egui::TextEdit::multiline(&mut dlg.content)
                    .code_editor()
                    .desired_rows(12)
                    .desired_width(f32::INFINITY)
                    .hint_text("Paste code, logs, or stack trace here..."),
            );
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                if ui
                    .add_enabled(!dlg.content.trim().is_empty(), egui::Button::new("Attach"))
                    .clicked()
                {
                    added = Some((
                        dlg.title.trim().to_string(),
                        dlg.language.trim().to_string(),
                        dlg.content.clone(),
                    ));
                    dlg.content.clear();
                    close_clicked = true;
                }
                if ui.button("Cancel").clicked() {
                    close_clicked = true;
                }
            });
        });

    if !keep_open || close_clicked {
        dlg.open = false;
    }
    added
}

pub fn render_protected_confirm_modal(
    ctx: &Context,
    modal: &mut ProtectedConfirmModal,
    pal: &StudioPalette,
) -> Option<bool> {
    if !modal.open {
        return None;
    }
    let mut decision = None;
    egui::Window::new("⚠ Confirm Protected Configuration File Edits")
        .order(egui::Order::Foreground)
        .collapsible(false)
        .fade_out(false)
        .resizable(false)
        .pivot(egui::Align2::CENTER_CENTER)
        .default_pos(ctx.screen_rect().center())
        .constrain(true)
        .default_width(480.0)
        .frame(
            egui::Frame::window(&ctx.style())
                .fill(pal.bg_card)
                .stroke(Stroke::new(1.5_f32, pal.warning)),
        )
        .show(ctx, |ui| {
            ui.label(
                RichText::new(
                    "The proposed changes modify sensitive project workflow or IDE configuration paths:",
                )
                .strong()
                .color(pal.warning),
            );
            ui.add_space(4.0);
            for p in &modal.protected_paths {
                ui.label(RichText::new(format!("• {p}")).monospace().color(pal.text_primary));
            }
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("✓ Allow & Write Files").color(Color32::WHITE).strong(),
                        )
                        .fill(pal.warning),
                    )
                    .clicked()
                {
                    decision = Some(true);
                }
                if ui.button("Cancel").clicked() {
                    decision = Some(false);
                }
            });
        });
    if decision.is_some() {
        modal.open = false;
    }
    decision
}
