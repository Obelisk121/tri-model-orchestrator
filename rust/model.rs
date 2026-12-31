use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::Path;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ModelProviderType {
    #[serde(alias = "claude", alias = "Claude")]
    Claude,
    #[serde(alias = "chatgpt", alias = "ChatGPT", alias = "ChatGpt")]
    Chatgpt,
    #[serde(alias = "gemini", alias = "Gemini")]
    Gemini,
}

impl ModelProviderType {
    pub const ALL: [ModelProviderType; 3] = [
        ModelProviderType::Claude,
        ModelProviderType::Chatgpt,
        ModelProviderType::Gemini,
    ];

    pub fn short_name(self) -> &'static str {
        match self {
            Self::Claude => "Claude",
            Self::Chatgpt => "ChatGPT",
            Self::Gemini => "Gemini",
        }
    }

    pub fn full_name(self) -> &'static str {
        match self {
            Self::Claude => "Anthropic Claude",
            Self::Chatgpt => "OpenAI ChatGPT",
            Self::Gemini => "Google Gemini",
        }
    }

    pub fn env_var_name(self) -> &'static str {
        match self {
            Self::Claude => "ANTHROPIC_API_KEY",
            Self::Chatgpt => "OPENAI_API_KEY",
            Self::Gemini => "GEMINI_API_KEY",
        }
    }

    pub fn secondary_env_var_name(self) -> Option<&'static str> {
        match self {
            Self::Gemini => Some("GOOGLE_API_KEY"),
            _ => None,
        }
    }

    pub fn default_base_url(self) -> &'static str {
        match self {
            Self::Claude => "https://api.anthropic.com/v1/messages",
            Self::Chatgpt => "https://api.openai.com/v1",
            Self::Gemini => "https://generativelanguage.googleapis.com/v1beta",
        }
    }

    pub fn default_cli_executable(self) -> &'static str {
        match self {
            Self::Claude => "claude",
            Self::Chatgpt => "codex",
            Self::Gemini => "agy",
        }
    }

    pub fn default_cli_args(self) -> &'static str {
        match self {
            Self::Claude => "-p --output-format stream-json --verbose",
            Self::Chatgpt => "exec --sandbox read-only -",
            Self::Gemini => "--output-format stream-json --disable-slash-commands -p {prompt}",
        }
    }

    pub fn cli_install_hint(self) -> &'static str {
        match self {
            Self::Claude => "npm install -g @anthropic-ai/claude-code",
            Self::Chatgpt => "npm install -g @openai/codex",
            Self::Gemini => "Install Google Antigravity CLI ('agy') from https://antigravity.google/download",
        }
    }

    pub fn default_oauth_authorize_url(self) -> &'static str {
        match self {
            Self::Claude => "https://console.anthropic.com/oauth/authorize",
            Self::Chatgpt => "https://auth.openai.com/oauth/authorize",
            Self::Gemini => "https://accounts.google.com/o/oauth2/v2/auth",
        }
    }

    pub fn default_oauth_token_url(self) -> &'static str {
        match self {
            Self::Claude => "https://console.anthropic.com/v1/oauth/token",
            Self::Chatgpt => "https://auth.openai.com/oauth/token",
            Self::Gemini => "https://oauth2.googleapis.com/token",
        }
    }

    pub fn default_oauth_scopes(self) -> &'static str {
        match self {
            Self::Claude => "org:create_api_key user:profile user:inference",
            Self::Chatgpt => "openid profile email offline_access",
            Self::Gemini => "https://www.googleapis.com/auth/generative-language",
        }
    }

    pub fn accent_rgb(self, dark: bool) -> [u8; 3] {
        match (self, dark) {
            (Self::Claude, true) => [0xE5, 0x8E, 0x5B],
            (Self::Claude, false) => [0xC2, 0x5D, 0x24],
            (Self::Chatgpt, true) => [0x28, 0xC7, 0x80],
            (Self::Chatgpt, false) => [0x0D, 0x94, 0x58],
            (Self::Gemini, true) => [0x5B, 0x9C, 0xF6],
            (Self::Gemini, false) => [0x25, 0x63, 0xEB],
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ConnectionMode {
    #[serde(alias = "local_cli")]
    LocalCli,
    #[default]
    #[serde(alias = "rest_api")]
    RestApi,
    #[serde(alias = "oauth_browser")]
    OauthBrowser,
}

impl ConnectionMode {
    pub const ALL: [ConnectionMode; 3] = [
        ConnectionMode::LocalCli,
        ConnectionMode::RestApi,
        ConnectionMode::OauthBrowser,
    ];

    pub fn display_name(self) -> &'static str {
        match self {
            Self::LocalCli => "Local CLI (claude / codex / agy)",
            Self::RestApi => "Direct REST API Key",
            Self::OauthBrowser => "Browser OAuth 2.0 (PKCE)",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum OpenAiApiStyle {
    #[default]
    Responses,
    ChatCompletions,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum GeminiApiStyle {
    #[default]
    Interactions,
    GenerateContent,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum OrchestrationMode {
    #[default]
    Pipeline,
    IterativeLoop,
    ParallelCouncil,
    DeepAnalysis,
    SideBySide,
}

impl OrchestrationMode {
    pub const ALL: [OrchestrationMode; 5] = [
        OrchestrationMode::Pipeline,
        OrchestrationMode::IterativeLoop,
        OrchestrationMode::ParallelCouncil,
        OrchestrationMode::DeepAnalysis,
        OrchestrationMode::SideBySide,
    ];

    pub fn short_title(self) -> &'static str {
        match self {
            Self::Pipeline => "Role Pipeline (4 Stages)",
            Self::IterativeLoop => "Iterative Dual-Review Loop",
            Self::ParallelCouncil => "Parallel Council & Chair",
            Self::DeepAnalysis => "Tri-Model Deep Code Audit",
            Self::SideBySide => "Parallel Side-by-Side Compare",
        }
    }

    pub fn description(self) -> &'static str {
        match self {
            Self::Pipeline => "Architect plans -> Coder implements -> Independent Reviewer audits -> Finalizer synthesizes",
            Self::IterativeLoop => "Coder implements -> Parallel independent reviewers demand fixes until consensus approval",
            Self::ParallelCouncil => "All 3 models analyze independently -> Blind cross-critique -> Chair synthesizes final answer",
            Self::DeepAnalysis => "3 parallel audit lenses (Architecture, Security/Edge Cases, Performance) -> Unified report",
            Self::SideBySide => "Dispatch prompt to all enabled models in parallel for direct comparison",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SkillPreset {
    #[default]
    IndependentPrecise,
    StrictAdversarial,
    ProductionHardened,
    Balanced,
    Custom,
}

impl SkillPreset {
    pub const ALL: [SkillPreset; 5] = [
        SkillPreset::IndependentPrecise,
        SkillPreset::StrictAdversarial,
        SkillPreset::ProductionHardened,
        SkillPreset::Balanced,
        SkillPreset::Custom,
    ];

    pub fn short_title(self) -> &'static str {
        match self {
            Self::IndependentPrecise => "Independent & Precise",
            Self::StrictAdversarial => "Strict Adversarial",
            Self::ProductionHardened => "Production Hardened",
            Self::Balanced => "Balanced",
            Self::Custom => "Custom Skills",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AgentSkillConfig {
    pub preset: SkillPreset,
    pub no_blind_agreement: bool,
    pub topic_by_topic_audit: bool,
    pub detail_precision: bool,
    pub devils_advocate: bool,
    pub surgical_minimal_diff: bool,
    pub security_threat_guard: bool,
    pub regression_test_proof: bool,
}

impl Default for AgentSkillConfig {
    fn default() -> Self {
        Self::for_preset(SkillPreset::IndependentPrecise)
    }
}

impl AgentSkillConfig {
    pub fn for_preset(preset: SkillPreset) -> Self {
        match preset {
            SkillPreset::IndependentPrecise => Self {
                preset,
                no_blind_agreement: true,
                topic_by_topic_audit: true,
                detail_precision: true,
                devils_advocate: false,
                surgical_minimal_diff: true,
                security_threat_guard: true,
                regression_test_proof: false,
            },
            SkillPreset::StrictAdversarial => Self {
                preset,
                no_blind_agreement: true,
                topic_by_topic_audit: true,
                detail_precision: true,
                devils_advocate: true,
                surgical_minimal_diff: true,
                security_threat_guard: true,
                regression_test_proof: true,
            },
            SkillPreset::ProductionHardened => Self {
                preset,
                no_blind_agreement: true,
                topic_by_topic_audit: false,
                detail_precision: true,
                devils_advocate: false,
                surgical_minimal_diff: true,
                security_threat_guard: true,
                regression_test_proof: true,
            },
            SkillPreset::Balanced => Self {
                preset,
                no_blind_agreement: true,
                topic_by_topic_audit: false,
                detail_precision: true,
                devils_advocate: false,
                surgical_minimal_diff: true,
                security_threat_guard: false,
                regression_test_proof: false,
            },
            SkillPreset::Custom => Self {
                preset,
                no_blind_agreement: true,
                topic_by_topic_audit: true,
                detail_precision: true,
                devils_advocate: false,
                surgical_minimal_diff: true,
                security_threat_guard: true,
                regression_test_proof: false,
            },
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ProviderConfig {
    pub enabled: bool,
    pub connection_mode: ConnectionMode,
    pub model_id: String,
    pub base_url: String,
    pub open_ai_api_style: OpenAiApiStyle,
    pub gemini_api_style: GeminiApiStyle,
    pub anthropic_version: String,
    pub cli_executable: String,
    pub cli_args: String,
    pub oauth_client_id: String,
    pub oauth_authorize_url: String,
    pub oauth_token_url: String,
    pub oauth_scopes: String,
    pub oauth_callback_port: u16,
    pub oauth_temporary_only: bool,
}

impl Default for ProviderConfig {
    fn default() -> Self {
        Self::defaults_for(ModelProviderType::Claude)
    }
}

impl ProviderConfig {
    pub fn defaults_for(provider: ModelProviderType) -> Self {
        Self {
            enabled: true,
            connection_mode: ConnectionMode::RestApi,
            model_id: String::new(),
            base_url: provider.default_base_url().to_string(),
            open_ai_api_style: OpenAiApiStyle::Responses,
            gemini_api_style: GeminiApiStyle::Interactions,
            anthropic_version: "2026-10-21".to_string(),
            cli_executable: provider.default_cli_executable().to_string(),
            cli_args: provider.default_cli_args().to_string(),
            oauth_client_id: String::new(),
            oauth_authorize_url: provider.default_oauth_authorize_url().to_string(),
            oauth_token_url: provider.default_oauth_token_url().to_string(),
            oauth_scopes: provider.default_oauth_scopes().to_string(),
            oauth_callback_port: 0,
            oauth_temporary_only: true,
        }
    }

    pub fn effective_base_url(&self, provider: ModelProviderType) -> String {
        let raw = if self.base_url.trim().is_empty() {
            provider.default_base_url()
        } else {
            self.base_url.trim()
        };
        raw.trim_end_matches('/').to_string()
    }

    pub fn effective_cli_executable(&self, provider: ModelProviderType) -> String {
        let exe = self.cli_executable.trim();
        if exe.is_empty() || (provider == ModelProviderType::Gemini && exe == "gemini") {
            provider.default_cli_executable().to_string()
        } else {
            exe.to_string()
        }
    }

    pub fn effective_cli_args(&self, provider: ModelProviderType) -> String {
        if self.cli_args.trim().is_empty() {
            provider.default_cli_args().to_string()
        } else {
            self.cli_args.trim().to_string()
        }
    }

    pub fn effective_anthropic_version(&self) -> String {
        if self.anthropic_version.trim().is_empty() {
            "2026-10-21".to_string()
        } else {
            self.anthropic_version.trim().to_string()
        }
    }

    pub fn effective_oauth_authorize_url(&self, provider: ModelProviderType) -> String {
        if self.oauth_authorize_url.trim().is_empty() {
            provider.default_oauth_authorize_url().to_string()
        } else {
            self.oauth_authorize_url.trim().to_string()
        }
    }

    pub fn effective_oauth_token_url(&self, provider: ModelProviderType) -> String {
        if self.oauth_token_url.trim().is_empty() {
            provider.default_oauth_token_url().to_string()
        } else {
            self.oauth_token_url.trim().to_string()
        }
    }

    pub fn effective_oauth_scopes(&self, provider: ModelProviderType) -> String {
        if self.oauth_scopes.trim().is_empty() {
            provider.default_oauth_scopes().to_string()
        } else {
            self.oauth_scopes.trim().to_string()
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct RoleAssignment {
    pub architect: ModelProviderType,
    pub coder: ModelProviderType,
    pub reviewer: ModelProviderType,
    pub synthesizer: ModelProviderType,
}

impl Default for RoleAssignment {
    fn default() -> Self {
        Self {
            architect: ModelProviderType::Gemini,
            coder: ModelProviderType::Claude,
            reviewer: ModelProviderType::Chatgpt,
            synthesizer: ModelProviderType::Claude,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ChatMessage {
    pub role: String,
    pub content: String,
}

impl ChatMessage {
    pub fn user(content: impl Into<String>) -> Self {
        Self {
            role: "user".to_string(),
            content: content.into(),
        }
    }

    pub fn assistant(content: impl Into<String>) -> Self {
        Self {
            role: "assistant".to_string(),
            content: content.into(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ContextAttachment {
    pub label: String,
    pub file_path: String,
    pub language: String,
    pub content: String,
}

impl ContextAttachment {
    pub fn from_file(rel_or_label: impl Into<String>, path: &Path, content: String) -> Self {
        let ext = path
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        let lang = match ext.as_str() {
            "rs" => "rust",
            "py" => "python",
            "ts" | "tsx" => "typescript",
            "js" | "jsx" => "javascript",
            "java" => "java",
            "kt" | "kts" => "kotlin",
            "go" => "go",
            "c" | "h" => "c",
            "cpp" | "hpp" | "cc" => "cpp",
            "json" => "json",
            "toml" => "toml",
            "yaml" | "yml" => "yaml",
            "sh" | "bash" | "zsh" => "bash",
            "md" => "markdown",
            "html" => "html",
            "css" => "css",
            "sql" => "sql",
            _ => ext.as_str(),
        };
        Self {
            label: rel_or_label.into(),
            file_path: path.to_string_lossy().to_string(),
            language: lang.to_string(),
            content,
        }
    }

    pub fn format_for_prompt(&self) -> String {
        format!(
            "### `{}`\n```{}\n{}\n```\n",
            self.label,
            self.language,
            self.content.trim_end()
        )
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ProgressKind {
    Connected,
    Delivered,
    Acknowledged,
    Thinking,
    ReadingFile,
    Searching,
    EditingFile,
    WritingOutput,
    Heartbeat,
    SelfHealing,
    Failover,
}

#[derive(Debug, Clone)]
pub struct ModelProgressEvent {
    pub kind: ProgressKind,
    pub message: String,
    pub file_path: String,
    pub stream_delta: String,
    pub total_chars: u64,
}

impl ModelProgressEvent {
    pub fn status(
        kind: ProgressKind,
        message: impl Into<String>,
        file_path: impl Into<String>,
        total_chars: u64,
    ) -> Self {
        Self {
            kind,
            message: message.into(),
            file_path: file_path.into(),
            stream_delta: String::new(),
            total_chars,
        }
    }

    pub fn with_delta(
        kind: ProgressKind,
        message: impl Into<String>,
        file_path: impl Into<String>,
        stream_delta: impl Into<String>,
        total_chars: u64,
    ) -> Self {
        Self {
            kind,
            message: message.into(),
            file_path: file_path.into(),
            stream_delta: stream_delta.into(),
            total_chars,
        }
    }
}

#[derive(Debug, Clone)]
pub struct ModelRequest {
    pub system_prompt: String,
    pub user_prompt: String,
    pub shared_cacheable_context: String,
    pub history: Vec<ChatMessage>,
    pub max_output_tokens: u32,
    pub timeout_seconds: u64,
    pub working_directory: String,
    pub authorized_directories: Vec<String>,
    pub allow_direct_workspace_edits: bool,
}

impl Default for ModelRequest {
    fn default() -> Self {
        Self {
            system_prompt: String::new(),
            user_prompt: String::new(),
            shared_cacheable_context: String::new(),
            history: Vec::new(),
            max_output_tokens: 24_576,
            timeout_seconds: 300,
            working_directory: String::new(),
            authorized_directories: Vec::new(),
            allow_direct_workspace_edits: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ModelResponse {
    pub provider: ModelProviderType,
    pub model_id: String,
    pub success: bool,
    pub content: String,
    pub thinking: String,
    pub error_message: String,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cached_input_tokens: u64,
    pub latency_ms: u64,
    pub stop_reason: String,
    pub truncated: bool,
}

impl Default for ModelResponse {
    fn default() -> Self {
        Self {
            provider: ModelProviderType::Claude,
            model_id: String::new(),
            success: false,
            content: String::new(),
            thinking: String::new(),
            error_message: String::new(),
            input_tokens: 0,
            output_tokens: 0,
            cached_input_tokens: 0,
            latency_ms: 0,
            stop_reason: String::new(),
            truncated: false,
        }
    }
}

impl ModelResponse {
    pub fn ok(
        provider: ModelProviderType,
        model_id: impl Into<String>,
        content: impl Into<String>,
        thinking: impl Into<String>,
        input_tokens: u64,
        output_tokens: u64,
        cached_input_tokens: u64,
        latency_ms: u64,
    ) -> Self {
        Self {
            provider,
            model_id: model_id.into(),
            success: true,
            content: content.into(),
            thinking: thinking.into(),
            error_message: String::new(),
            input_tokens,
            output_tokens,
            cached_input_tokens,
            latency_ms,
            stop_reason: "end_turn".to_string(),
            truncated: false,
        }
    }

    pub fn error(
        provider: ModelProviderType,
        model_id: impl Into<String>,
        error_message: impl Into<String>,
        latency_ms: u64,
    ) -> Self {
        Self {
            provider,
            model_id: model_id.into(),
            success: false,
            content: String::new(),
            thinking: String::new(),
            error_message: error_message.into(),
            input_tokens: 0,
            output_tokens: 0,
            cached_input_tokens: 0,
            latency_ms,
            stop_reason: "error".to_string(),
            truncated: false,
        }
    }

    pub fn estimated_cost_usd(&self) -> f64 {
        estimate_model_cost_usd(
            self.provider,
            &self.model_id,
            self.input_tokens,
            self.output_tokens,
            self.cached_input_tokens,
        )
    }
}

pub fn estimate_model_cost_usd(
    provider: ModelProviderType,
    model_id: &str,
    input_tokens: u64,
    output_tokens: u64,
    cached_input_tokens: u64,
) -> f64 {
    if model_id.starts_with("cli:") {
        return 0.0;
    }
    let m = model_id.to_ascii_lowercase();
    let (in_per_m, out_per_m, cache_discount) = match provider {
        ModelProviderType::Claude => {
            if m.contains("opus") {
                (15.0, 75.0, 0.10)
            } else if m.contains("haiku") {
                (0.80, 4.0, 0.10)
            } else {
                (3.0, 15.0, 0.05) // Sonnet 5.x / 4.x
            }
        }
        ModelProviderType::Chatgpt => {
            if m.contains("mini") || m.contains("nano") {
                (0.40, 1.60, 0.25)
            } else if m.contains("pro") || m.contains("o1") || m.contains("o3") {
                (10.0, 40.0, 0.25)
            } else {
                (2.50, 10.0, 0.25)
            }
        }
        ModelProviderType::Gemini => {
            if m.contains("flash") || m.contains("helium") || m.contains("lite") {
                (0.30, 2.50, 0.25)
            } else {
                (1.25, 10.0, 0.25)
            }
        }
    };
    let uncached = input_tokens.saturating_sub(cached_input_tokens);
    let in_cost = (uncached as f64 / 1_000_000.0) * in_per_m;
    let cached_cost = (cached_input_tokens as f64 / 1_000_000.0) * (in_per_m * cache_discount);
    let out_cost = (output_tokens as f64 / 1_000_000.0) * out_per_m;
    in_cost + cached_cost + out_cost
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct ProposedFileChange {
    pub file_path: String,
    pub language: String,
    pub code: String,
    pub description: String,
}

impl ProposedFileChange {
    pub fn has_target_file(&self) -> bool {
        !self.file_path.trim().is_empty() && !self.file_path.starts_with("snippet")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum StageStatus {
    Running,
    #[default]
    Completed,
    Failed,
    Skipped,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct StageResult {
    pub stage_id: String,
    pub stage_name: String,
    pub role_description: String,
    pub provider: ModelProviderType,
    pub model_id: String,
    pub status: StageStatus,
    pub response: ModelResponse,
    pub verdict: String,
}

impl Default for StageResult {
    fn default() -> Self {
        Self {
            stage_id: String::new(),
            stage_name: String::new(),
            role_description: String::new(),
            provider: ModelProviderType::Claude,
            model_id: String::new(),
            status: StageStatus::Completed,
            response: ModelResponse::default(),
            verdict: String::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct OrchestrationResult {
    pub mode: OrchestrationMode,
    pub success: bool,
    pub cancelled: bool,
    pub final_markdown: String,
    pub provider_markdown: BTreeMap<ModelProviderType, String>,
    pub stages: Vec<StageResult>,
    pub proposed_changes: Vec<ProposedFileChange>,
    pub total_input_tokens: u64,
    pub total_output_tokens: u64,
    pub total_cached_input_tokens: u64,
    pub total_estimated_cost_usd: f64,
    pub total_latency_ms: u64,
    pub error_summary: String,
}
