use crate::model::{
    AgentSkillConfig, ChatMessage, ModelProviderType, ModelResponse, OrchestrationMode,
    OrchestrationResult, ProposedFileChange, ProviderConfig, RoleAssignment, StageResult,
    StageStatus,
};
use chrono::{Local, TimeZone};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Mutex, OnceLock};
use uuid::Uuid;

const KEYCHAIN_SERVICE: &str = "TriModelAIStudio";
const MAX_SESSIONS: usize = 25;
const MAX_TURNS_PER_SESSION: usize = 15;
const MAX_TEXT_FIELD_CHARS: usize = 64_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SshMountMode {
    #[default]
    Auto,
    OpensshMirror,
    SshfsFuse,
}

impl SshMountMode {
    pub const ALL: [SshMountMode; 3] = [
        SshMountMode::Auto,
        SshMountMode::OpensshMirror,
        SshMountMode::SshfsFuse,
    ];

    pub fn display_name(self) -> &'static str {
        match self {
            Self::Auto => "Auto (SSHFS if available, else OpenSSH Sync)",
            Self::OpensshMirror => "OpenSSH Mirror & Write-Through Sync (No FUSE needed)",
            Self::SshfsFuse => "Native SSHFS FUSE Mount (Requires sshfs)",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SshMountProfile {
    pub id: String,
    pub label: String,
    pub host: String,
    pub user: String,
    pub port: u16,
    pub remote_path: String,
    pub identity_file: String,
    pub jump_host: String,
    pub known_hosts_file: String,
    pub strict_host_key_checking: bool,
    pub mount_mode: SshMountMode,
}

impl Default for SshMountProfile {
    fn default() -> Self {
        Self {
            id: String::new(),
            label: String::new(),
            host: String::new(),
            user: std::env::var("USER")
                .or_else(|_| std::env::var("USERNAME"))
                .unwrap_or_default(),
            port: 22,
            remote_path: "~".to_string(),
            identity_file: String::new(),
            jump_host: String::new(),
            known_hosts_file: String::new(),
            strict_host_key_checking: false,
            mount_mode: SshMountMode::Auto,
        }
    }
}

impl SshMountProfile {
    pub fn user_at_host(&self) -> String {
        let h = self.host.trim();
        let u = self.user.trim();
        if h.contains('@') || u.is_empty() {
            h.to_string()
        } else {
            format!("{u}@{h}")
        }
    }

    pub fn display_spec(&self) -> String {
        let port_part = if self.port > 0 && self.port != 22 {
            format!(":{}", self.port)
        } else {
            String::new()
        };
        let path_part = if self.remote_path.trim().is_empty() {
            "~"
        } else {
            self.remote_path.trim()
        };
        format!("{}{port_part}:{path_part}", self.user_at_host())
    }

    pub fn effective_label(&self) -> String {
        if !self.label.trim().is_empty() {
            self.label.trim().to_string()
        } else {
            self.display_spec()
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StudioState {
    pub schema_version: u32,
    pub auto_detected_once: bool,
    pub dark_theme: Option<bool>,
    pub claude: ProviderConfig,
    pub chatgpt: ProviderConfig,
    pub gemini: ProviderConfig,
    pub default_mode: OrchestrationMode,
    pub architect_role: ModelProviderType,
    pub coder_role: ModelProviderType,
    pub reviewer_role: ModelProviderType,
    pub synthesizer_role: ModelProviderType,
    pub max_review_rounds: u32,
    pub council_cross_critique: bool,
    pub agent_skills: AgentSkillConfig,
    pub request_timeout_seconds: u64,
    pub max_output_tokens: u32,
    pub custom_system_instructions: String,
    pub verification_test_command: String,
    pub max_run_cost_usd: f64,
    pub workspace_root: String,
    pub authorized_directories: Vec<String>,
    pub authorize_workspace_by_default: bool,
    pub pause_for_approval_before_coder: bool,
    pub auto_apply_approved_coder_changes: bool,
    pub ssh_profiles: Vec<SshMountProfile>,
}

impl Default for StudioState {
    fn default() -> Self {
        Self {
            schema_version: 2,
            auto_detected_once: false,
            dark_theme: Some(true),
            claude: ProviderConfig::defaults_for(ModelProviderType::Claude),
            chatgpt: ProviderConfig::defaults_for(ModelProviderType::Chatgpt),
            gemini: ProviderConfig::defaults_for(ModelProviderType::Gemini),
            default_mode: OrchestrationMode::Pipeline,
            architect_role: ModelProviderType::Gemini,
            coder_role: ModelProviderType::Claude,
            reviewer_role: ModelProviderType::Chatgpt,
            synthesizer_role: ModelProviderType::Claude,
            max_review_rounds: 2,
            council_cross_critique: true,
            agent_skills: AgentSkillConfig::default(),
            request_timeout_seconds: 300,
            max_output_tokens: 24_576,
            custom_system_instructions: String::new(),
            verification_test_command: String::new(),
            max_run_cost_usd: 0.0,
            workspace_root: String::new(),
            authorized_directories: Vec::new(),
            authorize_workspace_by_default: true,
            pause_for_approval_before_coder: false,
            auto_apply_approved_coder_changes: true,
            ssh_profiles: Vec::new(),
        }
    }
}

impl StudioState {
    pub fn provider_config(&self, provider: ModelProviderType) -> &ProviderConfig {
        match provider {
            ModelProviderType::Claude => &self.claude,
            ModelProviderType::Chatgpt => &self.chatgpt,
            ModelProviderType::Gemini => &self.gemini,
        }
    }

    pub fn provider_config_mut(&mut self, provider: ModelProviderType) -> &mut ProviderConfig {
        match provider {
            ModelProviderType::Claude => &mut self.claude,
            ModelProviderType::Chatgpt => &mut self.chatgpt,
            ModelProviderType::Gemini => &mut self.gemini,
        }
    }

    pub fn role_assignment(&self) -> RoleAssignment {
        RoleAssignment {
            architect: self.architect_role,
            coder: self.coder_role,
            reviewer: self.reviewer_role,
            synthesizer: self.synthesizer_role,
        }
    }
}

pub fn default_config_dir() -> PathBuf {
    if let Ok(custom) = std::env::var("TRIMODEL_HOME") {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    dirs::home_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join(".tri-model-orchestrator")
}

pub fn restrict_owner_only_permissions(path: &Path, is_dir: bool) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = if is_dir { 0o700 } else { 0o600 };
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(mode));
    }
    #[cfg(not(unix))]
    {
        let _ = (path, is_dir);
    }
}

pub fn atomic_write_private_json(path: &Path, contents: &str) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
        restrict_owner_only_permissions(parent, true);
    }
    let tmp = path.with_extension(format!("tmp.{}", std::process::id()));
    fs::write(&tmp, contents.as_bytes())?;
    restrict_owner_only_permissions(&tmp, false);
    fs::rename(&tmp, path)?;
    restrict_owner_only_permissions(path, false);
    Ok(())
}

pub struct StudioConfigStore {
    config_file: PathBuf,
    pub state: StudioState,
}

impl StudioConfigStore {
    pub fn new(config_file: PathBuf, initial_workspace: Option<&str>) -> Self {
        let mut store = Self {
            config_file,
            state: StudioState::default(),
        };
        store.load_from_disk();
        if store.state.workspace_root.trim().is_empty() {
            if let Some(ws) = initial_workspace {
                if !ws.trim().is_empty() {
                    store.set_workspace_root(ws);
                }
            }
        }
        store
    }

    pub fn default_store(initial_workspace: Option<&str>) -> Self {
        Self::new(
            default_config_dir().join("studio-config.json"),
            initial_workspace,
        )
    }

    pub fn base_dir(&self) -> PathBuf {
        self.config_file
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(default_config_dir)
    }

    pub fn mounts_dir(&self) -> PathBuf {
        self.base_dir().join("mounts")
    }

    pub fn worktrees_dir(&self) -> PathBuf {
        self.base_dir().join("worktrees")
    }

    pub fn history_file(&self) -> PathBuf {
        self.base_dir().join("chat-sessions.json")
    }

    pub fn load_from_disk(&mut self) {
        if let Ok(raw) = fs::read_to_string(&self.config_file) {
            if let Ok(mut parsed) = serde_json::from_str::<StudioState>(&raw) {
                parsed.max_review_rounds = parsed.max_review_rounds.clamp(1, 5);
                parsed.request_timeout_seconds = parsed.request_timeout_seconds.max(30);
                parsed.max_output_tokens = parsed.max_output_tokens.max(4096);
                if parsed.gemini.cli_executable.trim() == "gemini" {
                    parsed.gemini.cli_executable = "agy".to_string();
                }
                self.state = parsed;
            }
        }
    }

    pub fn save_to_disk(&self) {
        if let Ok(json) = serde_json::to_string_pretty(&self.state) {
            let _ = atomic_write_private_json(&self.config_file, &json);
        }
    }

    pub fn set_workspace_root(&mut self, root: &str) {
        let trimmed = root.trim().to_string();
        self.state.workspace_root = trimmed.clone();
        if !trimmed.is_empty() && !self.state.authorized_directories.contains(&trimmed) {
            self.state.authorized_directories.insert(0, trimmed);
        }
        self.save_to_disk();
    }

    pub fn upsert_ssh_profile(&mut self, mut profile: SshMountProfile) -> SshMountProfile {
        if profile.id.trim().is_empty() {
            profile.id = format!("ssh-{}", &Uuid::new_v4().to_string()[..8]);
        }
        if let Some(existing) = self
            .state
            .ssh_profiles
            .iter_mut()
            .find(|p| p.id == profile.id)
        {
            *existing = profile.clone();
        } else {
            self.state.ssh_profiles.push(profile.clone());
        }
        self.save_to_disk();
        profile
    }

    pub fn delete_ssh_profile(&mut self, id: &str) -> bool {
        let before = self.state.ssh_profiles.len();
        self.state.ssh_profiles.retain(|p| p.id != id);
        let changed = self.state.ssh_profiles.len() != before;
        if changed {
            self.save_to_disk();
        }
        changed
    }
}

// ---- Native OS Keychain + 0600 Vault Secret Storage ----

static SECRET_MEMORY_CACHE: OnceLock<Mutex<HashMap<String, String>>> = OnceLock::new();

fn secret_cache() -> &'static Mutex<HashMap<String, String>> {
    SECRET_MEMORY_CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub struct SecretStorage;

impl SecretStorage {
    fn secrets_file() -> PathBuf {
        default_config_dir().join("secrets.json")
    }

    fn api_key_account(provider: ModelProviderType) -> String {
        format!("api_key_{}", provider.short_name().to_ascii_lowercase())
    }

    fn oauth_secret_account(provider: ModelProviderType) -> String {
        format!("oauth_secret_{}", provider.short_name().to_ascii_lowercase())
    }

    fn oauth_token_account(provider: ModelProviderType) -> String {
        format!("oauth_token_{}", provider.short_name().to_ascii_lowercase())
    }

    pub fn resolve_api_key(provider: ModelProviderType) -> String {
        let stored = Self::get_secret(&Self::api_key_account(provider));
        if !stored.trim().is_empty() {
            return stored.trim().to_string();
        }
        if let Ok(env_val) = std::env::var(provider.env_var_name()) {
            if !env_val.trim().is_empty() {
                return env_val.trim().to_string();
            }
        }
        if let Some(sec) = provider.secondary_env_var_name() {
            if let Ok(env_val) = std::env::var(sec) {
                if !env_val.trim().is_empty() {
                    return env_val.trim().to_string();
                }
            }
        }
        String::new()
    }

    pub fn get_stored_api_key(provider: ModelProviderType) -> String {
        Self::get_secret(&Self::api_key_account(provider))
    }

    pub fn save_api_key(provider: ModelProviderType, api_key: &str) {
        Self::set_secret(&Self::api_key_account(provider), api_key.trim());
    }

    pub fn get_oauth_client_secret(provider: ModelProviderType) -> String {
        Self::get_secret(&Self::oauth_secret_account(provider))
    }

    pub fn save_oauth_client_secret(provider: ModelProviderType, secret: &str) {
        Self::set_secret(&Self::oauth_secret_account(provider), secret.trim());
    }

    pub fn get_persisted_oauth_token_json(provider: ModelProviderType) -> String {
        Self::get_secret(&Self::oauth_token_account(provider))
    }

    pub fn save_persisted_oauth_token_json(provider: ModelProviderType, json: &str) {
        Self::set_secret(&Self::oauth_token_account(provider), json.trim());
    }

    pub fn get_secret(account: &str) -> String {
        if let Ok(guard) = secret_cache().lock() {
            if let Some(val) = guard.get(account) {
                return val.clone();
            }
        }

        let val = Self::read_os_keychain(account).unwrap_or_else(|| Self::read_file_vault(account));
        if let Ok(mut guard) = secret_cache().lock() {
            guard.insert(account.to_string(), val.clone());
        }
        val
    }

    pub fn set_secret(account: &str, value: &str) {
        if let Ok(mut guard) = secret_cache().lock() {
            guard.insert(account.to_string(), value.to_string());
        }
        if Self::write_os_keychain(account, value) {
            // Scrub any stale copy in secrets.json if OS keychain succeeded
            Self::remove_from_file_vault(account);
        } else {
            Self::write_file_vault(account, value);
        }
    }

    fn read_os_keychain(account: &str) -> Option<String> {
        if std::env::var("TRIMODEL_DISABLE_OS_KEYCHAIN").ok().as_deref() == Some("1") {
            return None;
        }
        if cfg!(target_os = "macos") && Path::new("/usr/bin/security").exists() {
            let out = Command::new("/usr/bin/security")
                .args(["find-generic-password", "-s", KEYCHAIN_SERVICE, "-a", account, "-w"])
                .output()
                .ok()?;
            if out.status.success() {
                return Some(String::from_utf8_lossy(&out.stdout).trim().to_string());
            }
        }
        None
    }

    fn write_os_keychain(account: &str, value: &str) -> bool {
        if std::env::var("TRIMODEL_DISABLE_OS_KEYCHAIN").ok().as_deref() == Some("1") {
            return false;
        }
        if cfg!(target_os = "macos") && Path::new("/usr/bin/security").exists() {
            if value.is_empty() {
                let _ = Command::new("/usr/bin/security")
                    .args(["delete-generic-password", "-s", KEYCHAIN_SERVICE, "-a", account])
                    .output();
                return true;
            }
            let status = Command::new("/usr/bin/security")
                .args([
                    "add-generic-password",
                    "-U",
                    "-s",
                    KEYCHAIN_SERVICE,
                    "-a",
                    account,
                    "-w",
                    value,
                ])
                .output();
            return matches!(status, Ok(out) if out.status.success());
        }
        false
    }

    fn read_file_vault(account: &str) -> String {
        let path = Self::secrets_file();
        let Ok(raw) = fs::read_to_string(&path) else {
            return String::new();
        };
        let Ok(map) = serde_json::from_str::<HashMap<String, String>>(&raw) else {
            return String::new();
        };
        map.get(account).cloned().unwrap_or_default()
    }

    fn write_file_vault(account: &str, value: &str) {
        let path = Self::secrets_file();
        let mut map: HashMap<String, String> = fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        if value.is_empty() {
            map.remove(account);
        } else {
            map.insert(account.to_string(), value.to_string());
        }
        if let Ok(json) = serde_json::to_string_pretty(&map) {
            let _ = atomic_write_private_json(&path, &json);
        }
    }

    fn remove_from_file_vault(account: &str) {
        let path = Self::secrets_file();
        if !path.is_file() {
            return;
        }
        Self::write_file_vault(account, "");
    }
}

// ---- OAuth 2.0 Token & Session Store ----

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct OAuthToken {
    pub access_token: String,
    #[serde(default)]
    pub refresh_token: String,
    #[serde(default)]
    pub token_type: String,
    #[serde(default)]
    pub scope: String,
    #[serde(default)]
    pub issued_at_epoch_sec: i64,
    #[serde(default)]
    pub expires_at_epoch_sec: i64,
    #[serde(default)]
    pub temporary_only: bool,
}

impl OAuthToken {
    pub fn has_access_token(&self) -> bool {
        !self.access_token.trim().is_empty()
    }

    pub fn is_expired(&self) -> bool {
        if self.expires_at_epoch_sec <= 0 {
            return false;
        }
        let now = chrono::Utc::now().timestamp();
        now + 45 >= self.expires_at_epoch_sec
    }

    pub fn can_refresh(&self) -> bool {
        !self.refresh_token.trim().is_empty()
    }
}

static OAUTH_MEMORY_TOKENS: OnceLock<Mutex<HashMap<ModelProviderType, OAuthToken>>> = OnceLock::new();

fn oauth_mem() -> &'static Mutex<HashMap<ModelProviderType, OAuthToken>> {
    OAUTH_MEMORY_TOKENS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub struct OAuthSessionStore;

impl OAuthSessionStore {
    pub fn get_token(provider: ModelProviderType) -> Option<OAuthToken> {
        if let Ok(guard) = oauth_mem().lock() {
            if let Some(tok) = guard.get(&provider) {
                if tok.has_access_token() {
                    return Some(tok.clone());
                }
            }
        }
        let raw = SecretStorage::get_persisted_oauth_token_json(provider);
        if !raw.trim().is_empty() {
            if let Ok(tok) = serde_json::from_str::<OAuthToken>(&raw) {
                if tok.has_access_token() {
                    if let Ok(mut guard) = oauth_mem().lock() {
                        guard.insert(provider, tok.clone());
                    }
                    return Some(tok);
                }
            }
        }
        None
    }

    pub fn save_token(provider: ModelProviderType, token: OAuthToken) {
        if !token.has_access_token() {
            Self::clear_session(provider);
            return;
        }
        if token.temporary_only {
            SecretStorage::save_persisted_oauth_token_json(provider, "");
        } else if let Ok(json) = serde_json::to_string(&token) {
            SecretStorage::save_persisted_oauth_token_json(provider, &json);
        }
        if let Ok(mut guard) = oauth_mem().lock() {
            guard.insert(provider, token);
        }
    }

    pub fn clear_session(provider: ModelProviderType) {
        if let Ok(mut guard) = oauth_mem().lock() {
            guard.remove(&provider);
        }
        SecretStorage::save_persisted_oauth_token_json(provider, "");
    }

    pub fn has_usable_session(provider: ModelProviderType) -> bool {
        Self::get_token(provider)
            .map(|t| t.has_access_token() && (!t.is_expired() || t.can_refresh()))
            .unwrap_or(false)
    }
}

// ---- Persistent Session & Run History Store ----

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct PersistedHistoryRoot {
    pub schema_version: u32,
    pub active_session_id: String,
    pub sessions: Vec<SavedSession>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SavedSession {
    pub id: String,
    pub title: String,
    pub workspace_root: String,
    pub last_mode: OrchestrationMode,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    pub draft_prompt: String,
    pub conversation_history: Vec<ChatMessage>,
    pub turns: Vec<SavedTurn>,
}

impl Default for SavedSession {
    fn default() -> Self {
        let now = chrono::Utc::now().timestamp_millis();
        Self {
            id: format!("sess-{}", &Uuid::new_v4().to_string()[..8]),
            title: "New Session".to_string(),
            workspace_root: String::new(),
            last_mode: OrchestrationMode::Pipeline,
            created_at_ms: now,
            updated_at_ms: now,
            draft_prompt: String::new(),
            conversation_history: Vec::new(),
            turns: Vec::new(),
        }
    }
}

impl SavedSession {
    pub fn display_label(&self) -> String {
        let ts = Local
            .timestamp_millis_opt(self.updated_at_ms)
            .single()
            .map(|dt| dt.format("%m-%d %H:%M").to_string())
            .unwrap_or_else(|| "recent".to_string());
        let mut clean_title = if self.title.trim().is_empty() {
            "New Session".to_string()
        } else {
            self.title.trim().to_string()
        };
        if clean_title.chars().count() > 34 {
            clean_title = clean_title.chars().take(33).collect::<String>() + "…";
        }
        let ws_suffix = if !self.workspace_root.trim().is_empty() {
            Path::new(self.workspace_root.trim())
                .file_name()
                .and_then(|n| n.to_str())
                .filter(|n| !n.is_empty())
                .map(|n| format!(" [{n}]"))
                .unwrap_or_default()
        } else {
            String::new()
        };
        let n = self.turns.len();
        let unit = if n == 1 { "run" } else { "runs" };
        format!("[{ts}] {clean_title}{ws_suffix} ({n} {unit})")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SavedTurn {
    pub turn_id: String,
    pub prompt: String,
    pub mode: OrchestrationMode,
    pub timestamp_ms: i64,
    pub latency_ms: u64,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub status: String,
    pub final_markdown: String,
    pub provider_markdown: BTreeMap<ModelProviderType, String>,
    pub stages: Vec<SavedStageRecord>,
    pub proposed_changes: Vec<ProposedFileChange>,
    pub error_summary: String,
}

impl Default for SavedTurn {
    fn default() -> Self {
        Self {
            turn_id: format!("turn-{}", &Uuid::new_v4().to_string()[..8]),
            prompt: String::new(),
            mode: OrchestrationMode::Pipeline,
            timestamp_ms: chrono::Utc::now().timestamp_millis(),
            latency_ms: 0,
            input_tokens: 0,
            output_tokens: 0,
            status: "IN_PROGRESS".to_string(),
            final_markdown: String::new(),
            provider_markdown: BTreeMap::new(),
            stages: Vec::new(),
            proposed_changes: Vec::new(),
            error_summary: String::new(),
        }
    }
}

impl SavedTurn {
    pub fn display_label(&self) -> String {
        let ts = Local
            .timestamp_millis_opt(self.timestamp_ms)
            .single()
            .map(|dt| dt.format("%H:%M:%S").to_string())
            .unwrap_or_else(|| "run".to_string());
        let first_line = self
            .prompt
            .lines()
            .find(|l| !l.trim().is_empty())
            .unwrap_or("Run")
            .trim();
        let snippet: String = if first_line.chars().count() > 34 {
            first_line.chars().take(33).collect::<String>() + "…"
        } else {
            first_line.to_string()
        };
        let badge = match self.status.as_str() {
            "COMPLETED" => "✓",
            "IN_PROGRESS" => "●",
            "CANCELLED" => "⊘",
            _ => "!",
        };
        format!("{badge} [{ts}] {snippet}")
    }

    pub fn to_stage_results(&self) -> Vec<StageResult> {
        self.stages.iter().map(SavedStageRecord::to_stage_result).collect()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct SavedStageRecord {
    pub stage_id: String,
    pub stage_name: String,
    pub role_description: String,
    pub provider: ModelProviderType,
    pub model_id: String,
    pub status: StageStatus,
    pub response_success: bool,
    pub content: String,
    pub thinking: String,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cached_input_tokens: u64,
    pub latency_ms: u64,
    pub error_message: String,
    pub verdict: String,
}

impl Default for ModelProviderType {
    fn default() -> Self {
        ModelProviderType::Claude
    }
}

impl SavedStageRecord {
    pub fn from_stage_result(sr: &StageResult) -> Self {
        Self {
            stage_id: sr.stage_id.clone(),
            stage_name: sr.stage_name.clone(),
            role_description: sr.role_description.clone(),
            provider: sr.provider,
            model_id: sr.model_id.clone(),
            status: sr.status,
            response_success: sr.response.success,
            content: truncate_chars(&sr.response.content, MAX_TEXT_FIELD_CHARS),
            thinking: truncate_chars(&sr.response.thinking, 12_000),
            input_tokens: sr.response.input_tokens,
            output_tokens: sr.response.output_tokens,
            cached_input_tokens: sr.response.cached_input_tokens,
            latency_ms: sr.response.latency_ms,
            error_message: sr.response.error_message.clone(),
            verdict: sr.verdict.clone(),
        }
    }

    pub fn to_stage_result(&self) -> StageResult {
        let resp = if self.response_success {
            ModelResponse::ok(
                self.provider,
                self.model_id.clone(),
                self.content.clone(),
                self.thinking.clone(),
                self.input_tokens,
                self.output_tokens,
                self.cached_input_tokens,
                self.latency_ms,
            )
        } else {
            ModelResponse::error(
                self.provider,
                self.model_id.clone(),
                self.error_message.clone(),
                self.latency_ms,
            )
        };
        StageResult {
            stage_id: self.stage_id.clone(),
            stage_name: self.stage_name.clone(),
            role_description: self.role_description.clone(),
            provider: self.provider,
            model_id: self.model_id.clone(),
            status: self.status,
            response: resp,
            verdict: self.verdict.clone(),
        }
    }
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    if s.len() <= max_chars {
        return s.to_string();
    }
    s.chars().take(max_chars).collect()
}

pub struct SessionHistoryStore {
    file_path: PathBuf,
    pub root: PersistedHistoryRoot,
}

impl SessionHistoryStore {
    pub fn new(file_path: PathBuf, default_workspace: &str) -> Self {
        let mut store = Self {
            file_path,
            root: PersistedHistoryRoot {
                schema_version: 1,
                active_session_id: String::new(),
                sessions: Vec::new(),
            },
        };
        store.load_from_disk();
        if store.root.sessions.is_empty() {
            store.create_new_session(default_workspace, OrchestrationMode::Pipeline);
        } else if store.active_session().is_none() {
            store.root.active_session_id = store.root.sessions[0].id.clone();
        }
        store
    }

    pub fn load_from_disk(&mut self) {
        if let Ok(raw) = fs::read_to_string(&self.file_path) {
            if let Ok(parsed) = serde_json::from_str::<PersistedHistoryRoot>(&raw) {
                self.root = parsed;
            }
        }
    }

    pub fn save_to_disk(&self) {
        // Compact JSON (not pretty-printed) for fast saves and low heap allocation
        if let Ok(json) = serde_json::to_string(&self.root) {
            let _ = atomic_write_private_json(&self.file_path, &json);
        }
    }

    pub fn active_session(&self) -> Option<&SavedSession> {
        self.root
            .sessions
            .iter()
            .find(|s| s.id == self.root.active_session_id)
            .or_else(|| self.root.sessions.first())
    }

    pub fn active_session_mut(&mut self) -> Option<&mut SavedSession> {
        let active_id = self.root.active_session_id.clone();
        if self.root.sessions.iter().any(|s| s.id == active_id) {
            self.root.sessions.iter_mut().find(|s| s.id == active_id)
        } else {
            self.root.sessions.first_mut()
        }
    }

    pub fn create_new_session(&mut self, workspace_root: &str, mode: OrchestrationMode) -> SavedSession {
        let mut sess = SavedSession::default();
        sess.workspace_root = workspace_root.trim().to_string();
        sess.last_mode = mode;
        self.root.active_session_id = sess.id.clone();
        self.root.sessions.insert(0, sess.clone());
        if self.root.sessions.len() > MAX_SESSIONS {
            self.root.sessions.truncate(MAX_SESSIONS);
        }
        self.save_to_disk();
        sess
    }

    pub fn delete_session(&mut self, session_id: &str, default_workspace: &str) {
        self.root.sessions.retain(|s| s.id != session_id);
        if self.root.sessions.is_empty() {
            self.create_new_session(default_workspace, OrchestrationMode::Pipeline);
        } else if !self
            .root
            .sessions
            .iter()
            .any(|s| s.id == self.root.active_session_id)
        {
            self.root.active_session_id = self.root.sessions[0].id.clone();
            self.save_to_disk();
        } else {
            self.save_to_disk();
        }
    }

    pub fn update_draft_prompt(&mut self, draft: &str) {
        if let Some(sess) = self.active_session_mut() {
            if sess.draft_prompt != draft {
                sess.draft_prompt = truncate_chars(draft, MAX_TEXT_FIELD_CHARS);
                self.save_to_disk();
            }
        }
    }

    pub fn begin_turn(
        &mut self,
        prompt: &str,
        mode: OrchestrationMode,
        workspace_root: &str,
    ) -> String {
        let now = chrono::Utc::now().timestamp_millis();
        let turn = SavedTurn {
            turn_id: format!("turn-{}", &Uuid::new_v4().to_string()[..8]),
            prompt: truncate_chars(prompt, MAX_TEXT_FIELD_CHARS),
            mode,
            timestamp_ms: now,
            status: "IN_PROGRESS".to_string(),
            ..SavedTurn::default()
        };
        let turn_id = turn.turn_id.clone();

        if let Some(sess) = self.active_session_mut() {
            if sess.title == "New Session" || sess.title.trim().is_empty() {
                let first_line = prompt
                    .lines()
                    .find(|l| !l.trim().is_empty())
                    .unwrap_or("Session")
                    .trim();
                sess.title = truncate_chars(first_line, 48);
            }
            if !workspace_root.trim().is_empty() {
                sess.workspace_root = workspace_root.trim().to_string();
            }
            sess.last_mode = mode;
            sess.updated_at_ms = now;
            sess.turns.insert(0, turn);
            if sess.turns.len() > MAX_TURNS_PER_SESSION {
                sess.turns.truncate(MAX_TURNS_PER_SESSION);
            }
        }
        self.save_to_disk();
        turn_id
    }

    pub fn checkpoint_stage(&mut self, turn_id: &str, stage: &StageResult) {
        if let Some(sess) = self.active_session_mut() {
            if let Some(turn) = sess.turns.iter_mut().find(|t| t.turn_id == turn_id) {
                let rec = SavedStageRecord::from_stage_result(stage);
                if let Some(existing) = turn.stages.iter_mut().find(|s| s.stage_id == stage.stage_id) {
                    *existing = rec;
                } else {
                    turn.stages.push(rec);
                }
                sess.updated_at_ms = chrono::Utc::now().timestamp_millis();
                self.save_to_disk();
            }
        }
    }

    pub fn finalize_turn(&mut self, turn_id: &str, prompt: &str, result: &OrchestrationResult) {
        let now = chrono::Utc::now().timestamp_millis();
        if let Some(sess) = self.active_session_mut() {
            if let Some(turn) = sess.turns.iter_mut().find(|t| t.turn_id == turn_id) {
                turn.latency_ms = result.total_latency_ms;
                turn.input_tokens = result.total_input_tokens;
                turn.output_tokens = result.total_output_tokens;
                turn.status = if result.cancelled {
                    "CANCELLED".to_string()
                } else if result.success {
                    "COMPLETED".to_string()
                } else {
                    "FAILED".to_string()
                };
                turn.final_markdown = truncate_chars(&result.final_markdown, MAX_TEXT_FIELD_CHARS);
                turn.stages = result
                    .stages
                    .iter()
                    .map(SavedStageRecord::from_stage_result)
                    .collect();
                // Avoid duplicating providerMarkdown on disk when stages already store per-provider outputs
                turn.provider_markdown = if turn.stages.is_empty() {
                    result
                        .provider_markdown
                        .iter()
                        .map(|(k, v)| (*k, truncate_chars(v, MAX_TEXT_FIELD_CHARS)))
                        .collect()
                } else {
                    BTreeMap::new()
                };
                turn.proposed_changes = result.proposed_changes.clone();
                turn.error_summary = result.error_summary.clone();
            }
            if result.success && !result.final_markdown.trim().is_empty() {
                sess.conversation_history.push(ChatMessage::user(truncate_chars(prompt, 12_000)));
                sess.conversation_history.push(ChatMessage::assistant(truncate_chars(
                    &result.final_markdown,
                    16_000,
                )));
                if sess.conversation_history.len() > 20 {
                    let drain = sess.conversation_history.len() - 20;
                    sess.conversation_history.drain(0..drain);
                }
            }
            sess.updated_at_ms = now;
        }
        self.save_to_disk();
    }
}
