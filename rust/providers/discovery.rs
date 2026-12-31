use crate::http_transport::{extract_error_detail, get_json};
use crate::model::{ConnectionMode, ModelProviderType, ProviderConfig};
use crate::oauth::{resolve_valid_oauth_bearer, url_encode};
use crate::providers::cli::{
    canonical_cli_name, invalidate_path_cache, resolve_executable, run_utility_command,
    strip_ansi_and_control,
};
use crate::storage::SecretStorage;
use regex::Regex;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredModel {
    pub id: String,
    pub display_name: String,
}

impl DiscoveredModel {
    pub fn new(id: impl Into<String>, display_name: impl Into<String>) -> Self {
        let id_str = id.into().trim().to_string();
        let disp = display_name.into().trim().to_string();
        Self {
            display_name: if disp.is_empty() { id_str.clone() } else { disp },
            id: id_str,
        }
    }

    pub fn auto(label: &str) -> Self {
        Self::new("auto", label)
    }

    pub fn combo_label(&self) -> String {
        if self.id == "auto" || self.display_name.eq_ignore_ascii_case(&self.id) {
            self.display_name.clone()
        } else {
            format!("{} — {}", self.id, self.display_name)
        }
    }
}

#[derive(Debug, Clone)]
pub struct DiscoveryResult {
    pub success: bool,
    pub models: Vec<DiscoveredModel>,
    pub source: String,
    pub error_message: String,
}

impl DiscoveryResult {
    pub fn ok(models: Vec<DiscoveredModel>, source: impl Into<String>) -> Self {
        Self {
            success: true,
            models,
            source: source.into(),
            error_message: String::new(),
        }
    }

    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            success: false,
            models: Vec::new(),
            source: String::new(),
            error_message: msg.into(),
        }
    }

    pub fn first_concrete_model_id(&self) -> String {
        self.models
            .iter()
            .find(|m| m.id != "auto" && !m.id.is_empty())
            .or_else(|| self.models.first())
            .map(|m| m.id.clone())
            .unwrap_or_default()
    }
}

static DISCOVERY_CACHE: OnceLock<Mutex<HashMap<String, DiscoveryResult>>> = OnceLock::new();

fn cache_map() -> &'static Mutex<HashMap<String, DiscoveryResult>> {
    DISCOVERY_CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn clear_discovery_cache() {
    if let Ok(mut guard) = cache_map().lock() {
        guard.clear();
    }
}

pub fn fetch_available_models(
    provider: ModelProviderType,
    config: &ProviderConfig,
    api_key_override: Option<&str>,
    force_refresh: bool,
    cancel: &AtomicBool,
) -> DiscoveryResult {
    let key = format!(
        "{:?}|{:?}|{}|{}",
        provider,
        config.connection_mode,
        config.effective_base_url(provider),
        config.effective_cli_executable(provider)
    );
    let cached = cache_map()
        .lock()
        .ok()
        .and_then(|m| m.get(&key).cloned())
        .filter(|c| c.success && !c.models.is_empty());

    if !force_refresh {
        if let Some(c) = cached.clone() {
            return c;
        }
    }

    let fresh = match config.connection_mode {
        ConnectionMode::LocalCli => discover_from_cli(provider, config, api_key_override, cancel),
        ConnectionMode::RestApi | ConnectionMode::OauthBrowser => {
            let use_bearer = config.connection_mode == ConnectionMode::OauthBrowser;
            let cred = if use_bearer {
                match resolve_valid_oauth_bearer(provider, config, cancel) {
                    Ok(tok) => tok,
                    Err(e) => return DiscoveryResult::err(e),
                }
            } else {
                api_key_override
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .unwrap_or_else(|| SecretStorage::resolve_api_key(provider))
            };
            if cred.trim().is_empty() {
                return DiscoveryResult::err(format!(
                    "Enter a {} API key (or set {}) to fetch available models.",
                    provider.short_name(),
                    provider.env_var_name()
                ));
            }
            discover_from_rest(provider, config, &cred, use_bearer, cancel)
        }
    };

    if fresh.success && !fresh.models.is_empty() {
        if let Ok(mut guard) = cache_map().lock() {
            guard.insert(key, fresh.clone());
        }
        return fresh;
    }

    // Last-known-good cached recovery on transient refresh outage
    if !cancel.load(Ordering::Relaxed) && !is_permanent_auth_error(&fresh.error_message) {
        if let Some(mut c) = cached {
            c.source = format!("{} (cached recovery)", c.source);
            return c;
        }
    }
    fresh
}

fn is_permanent_auth_error(msg: &str) -> bool {
    let l = msg.to_ascii_lowercase();
    l.contains("http 401")
        || l.contains("http 403")
        || l.contains("not signed in")
        || l.contains("sign in")
        || l.contains("invalid api key")
}

fn discover_from_cli(
    provider: ModelProviderType,
    config: &ProviderConfig,
    api_key_override: Option<&str>,
    cancel: &AtomicBool,
) -> DiscoveryResult {
    let exe = config.effective_cli_executable(provider);
    let canonical = canonical_cli_name(&exe);

    let run_cli_healed = |args: &[&str], timeout_sec: u64| {
        let Some(resolved) = resolve_executable(&exe) else {
            return Err(format!(
                "CLI '{exe}' is not installed. {}",
                provider.cli_install_hint()
            ));
        };
        let first = run_utility_command(&resolved, args, timeout_sec, cancel);
        if (first.launch_error.is_none() && first.exit_code == 0 && !first.stdout.trim().is_empty())
            || first.cancelled
            || cancel.load(Ordering::Relaxed)
        {
            return Ok(first);
        }
        let comb = format!("{} {}", first.stderr, first.stdout).to_ascii_lowercase();
        if comb.contains("not logged in")
            || comb.contains("\"loggedin\":false")
            || is_permanent_auth_error(&comb)
        {
            return Ok(first);
        }
        invalidate_path_cache();
        std::thread::sleep(Duration::from_millis(200));
        let refreshed = resolve_executable(&exe).unwrap_or(resolved);
        Ok(run_utility_command(&refreshed, args, timeout_sec + 5, cancel))
    };

    if canonical == "agy" {
        if let Ok(res) = run_cli_healed(&["models"], 18) {
            if res.exit_code == 0 {
                let models = parse_agy_models_stdout(&res.stdout, provider);
                if !models.is_empty() {
                    return DiscoveryResult::ok(models, "Antigravity (agy) CLI");
                }
            }
        }
        let fallback = api_key_override
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| SecretStorage::resolve_api_key(provider));
        if !fallback.is_empty() {
            return discover_from_rest(provider, config, &fallback, false, cancel);
        }
        return DiscoveryResult::err("Could not list models from Antigravity (agy) CLI. Sign in via agy first.");
    }

    if canonical == "codex" {
        if let Ok(res) = run_cli_healed(&["debug", "models"], 18) {
            if res.exit_code == 0 {
                let models = parse_codex_debug_models(&res.stdout);
                if !models.is_empty() {
                    return DiscoveryResult::ok(models, "codex CLI");
                }
            }
        }
        let fallback = api_key_override
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| SecretStorage::resolve_api_key(provider));
        if !fallback.is_empty() {
            return discover_from_rest(provider, config, &fallback, false, cancel);
        }
        return DiscoveryResult::err("Could not list Codex CLI models. Sign in to codex first.");
    }

    if canonical == "claude" {
        let fallback = api_key_override
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| SecretStorage::resolve_api_key(provider));
        if !fallback.is_empty() {
            let api_res = discover_from_rest(provider, config, &fallback, false, cancel);
            if api_res.success && !api_res.models.is_empty() {
                let mut out = vec![DiscoveredModel::auto("Auto (Claude CLI default)")];
                out.extend(api_res.models);
                return DiscoveryResult::ok(out, "Anthropic API (/v1/models)");
            }
        }
        match run_cli_healed(&["auth", "status", "--json"], 8) {
            Ok(res) if res.exit_code == 0 && res.stdout.contains("\"loggedIn\":true")
                || res.stdout.contains("\"loggedIn\": true") =>
            {
                return DiscoveryResult::ok(
                    vec![DiscoveredModel::auto("Auto (Claude CLI default)")],
                    "claude CLI (account default)",
                );
            }
            Err(e) => return DiscoveryResult::err(e),
            _ => {
                return DiscoveryResult::err(
                    "Claude CLI is not signed in. Click 'Sign In in Browser' first.",
                );
            }
        }
    }

    DiscoveryResult::ok(
        vec![DiscoveredModel::auto(&format!("Auto ({exe} default)"))],
        format!("{exe} CLI"),
    )
}

pub fn discover_from_rest(
    provider: ModelProviderType,
    config: &ProviderConfig,
    credential: &str,
    use_bearer: bool,
    cancel: &AtomicBool,
) -> DiscoveryResult {
    let base = config.effective_base_url(provider);
    match provider {
        ModelProviderType::Claude => {
            let clean = base.trim_end_matches("/messages");
            let endpoint = if clean.ends_with("/models") {
                clean.to_string()
            } else if clean.ends_with("/v1") {
                format!("{clean}/models")
            } else {
                format!("{clean}/v1/models")
            };
            let auth = if use_bearer {
                format!("Bearer {}", credential.trim())
            } else {
                credential.trim().to_string()
            };
            let ver = config.effective_anthropic_version();
            let headers: Vec<(&str, &str)> = if use_bearer {
                vec![("Authorization", &auth), ("anthropic-version", &ver)]
            } else {
                vec![("x-api-key", &auth), ("anthropic-version", &ver)]
            };
            let url = format!("{endpoint}?limit=100");
            let res = get_json(&url, &headers, 15, cancel);
            if let Some(tp) = res.transport_error {
                return DiscoveryResult::err(tp);
            }
            if !res.is_2xx() {
                return DiscoveryResult::err(extract_error_detail(res.status_code, &res.body));
            }
            let models = parse_anthropic_models(&res.body);
            if models.is_empty() {
                DiscoveryResult::err("Anthropic /v1/models returned no models.")
            } else {
                DiscoveryResult::ok(models, "Anthropic API (/v1/models)")
            }
        }
        ModelProviderType::Chatgpt => {
            let clean = base
                .trim_end_matches("/responses")
                .trim_end_matches("/chat/completions");
            let url = if clean.ends_with("/models") {
                clean.to_string()
            } else if clean.ends_with("/v1") {
                format!("{clean}/models")
            } else {
                format!("{clean}/v1/models")
            };
            let auth = format!("Bearer {}", credential.trim());
            let res = get_json(&url, &[("Authorization", &auth)], 15, cancel);
            if let Some(tp) = res.transport_error {
                return DiscoveryResult::err(tp);
            }
            if !res.is_2xx() {
                return DiscoveryResult::err(extract_error_detail(res.status_code, &res.body));
            }
            let models = parse_openai_models(&res.body);
            if models.is_empty() {
                DiscoveryResult::err("OpenAI /v1/models returned no models.")
            } else {
                DiscoveryResult::ok(models, "OpenAI API (/v1/models)")
            }
        }
        ModelProviderType::Gemini => {
            let clean = base.trim_end_matches("/interactions");
            let endpoint = if clean.ends_with("/models") {
                clean.to_string()
            } else if clean.ends_with("/v1beta") || clean.ends_with("/v1") {
                format!("{clean}/models")
            } else {
                format!("{clean}/v1beta/models")
            };
            let auth = if use_bearer {
                format!("Bearer {}", credential.trim())
            } else {
                credential.trim().to_string()
            };
            let headers: Vec<(&str, &str)> = if use_bearer {
                vec![("Authorization", &auth)]
            } else {
                vec![("x-goog-api-key", &auth)]
            };
            let mut models = Vec::new();
            let mut page_tok = String::new();
            for _ in 0..4 {
                let url = if page_tok.is_empty() {
                    format!("{endpoint}?pageSize=100")
                } else {
                    format!("{endpoint}?pageSize=100&pageToken={}", url_encode(&page_tok))
                };
                let res = get_json(&url, &headers, 15, cancel);
                if let Some(tp) = res.transport_error {
                    return DiscoveryResult::err(tp);
                }
                if !res.is_2xx() {
                    return DiscoveryResult::err(extract_error_detail(res.status_code, &res.body));
                }
                let (page_models, next) = parse_gemini_models(&res.body);
                for m in page_models {
                    if !models.iter().any(|existing: &DiscoveredModel| existing.id == m.id) {
                        models.push(m);
                    }
                }
                if next.is_empty() || next == page_tok {
                    break;
                }
                page_tok = next;
            }
            if models.is_empty() {
                DiscoveryResult::err("Gemini /models returned no text-generation models.")
            } else {
                DiscoveryResult::ok(models, "Gemini API (/models)")
            }
        }
    }
}

pub fn parse_anthropic_models(json_str: &str) -> Vec<DiscoveredModel> {
    let Ok(root) = serde_json::from_str::<Value>(json_str) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    if let Some(arr) = root.get("data").and_then(Value::as_array) {
        for item in arr {
            let id = item.get("id").and_then(Value::as_str).unwrap_or("");
            if !id.is_empty() {
                let disp = item.get("display_name").and_then(Value::as_str).unwrap_or(id);
                out.push(DiscoveredModel::new(id, disp));
            }
        }
    }
    out
}

pub fn parse_openai_models(json_str: &str) -> Vec<DiscoveredModel> {
    let Ok(root) = serde_json::from_str::<Value>(json_str) else {
        return Vec::new();
    };
    let Some(arr) = root.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut entries: Vec<(i64, String)> = Vec::new();
    for item in arr {
        let id = item.get("id").and_then(Value::as_str).unwrap_or("");
        if id.is_empty() {
            continue;
        }
        let l = id.to_ascii_lowercase();
        let utility = l.contains("embedding")
            || l.starts_with("whisper")
            || l.contains("tts")
            || l.starts_with("dall-e")
            || l.contains("moderation")
            || l.contains("transcribe")
            || l.contains("-image")
            || l.contains("realtime")
            || l.contains("-audio");
        if !utility {
            let created = item.get("created").and_then(Value::as_i64).unwrap_or(0);
            entries.push((created, id.to_string()));
        }
    }
    entries.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    entries
        .into_iter()
        .map(|(_, id)| DiscoveredModel::new(id.clone(), id))
        .collect()
}

pub fn parse_gemini_models(json_str: &str) -> (Vec<DiscoveredModel>, String) {
    let Ok(root) = serde_json::from_str::<Value>(json_str) else {
        return (Vec::new(), String::new());
    };
    let next = root
        .get("nextPageToken")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let mut out = Vec::new();
    if let Some(arr) = root.get("models").and_then(Value::as_array) {
        for item in arr {
            let raw = item
                .get("name")
                .or_else(|| item.get("baseModelId"))
                .and_then(Value::as_str)
                .unwrap_or("");
            if raw.is_empty() {
                continue;
            }
            let id = raw.strip_prefix("models/").unwrap_or(raw);
            let l = id.to_ascii_lowercase();
            let excluded = l.contains("embedding")
                || l.starts_with("imagen")
                || l.starts_with("veo")
                || l.starts_with("lyria")
                || l.starts_with("genie")
                || l.contains("-tts")
                || l.contains("transcribe")
                || l.contains("-live")
                || l.contains("-image");
            if !excluded {
                let disp = item.get("displayName").and_then(Value::as_str).unwrap_or(id);
                out.push(DiscoveredModel::new(id, disp));
            }
        }
    }
    (out, next)
}

pub fn parse_agy_models_stdout(stdout: &str, provider: ModelProviderType) -> Vec<DiscoveredModel> {
    static LINE_RE: OnceLock<Regex> = OnceLock::new();
    let re = LINE_RE.get_or_init(|| {
        Regex::new(r"^\s*([A-Za-z0-9][A-Za-z0-9._:/-]*)(?:\t+|\s{2,})(.+?)\s*$").unwrap()
    });
    let cleaned = strip_ansi_and_control(stdout);
    let mut primary = Vec::new();
    let mut secondary = Vec::new();
    let mut seen = Vec::new();

    for raw_line in cleaned.lines() {
        let line = raw_line.rsplit('\r').next().unwrap_or(raw_line);
        if line.contains("Fetching available models") {
            continue;
        }
        let Some(caps) = re.captures(line) else {
            continue;
        };
        let id = caps[1].trim();
        let disp = caps[2].trim();
        if id.eq_ignore_ascii_case("Usage") || id.eq_ignore_ascii_case("Flags") || seen.contains(&id.to_string()) {
            continue;
        }
        seen.push(id.to_string());
        let l = id.to_ascii_lowercase();
        let matches = match provider {
            ModelProviderType::Gemini => {
                l.starts_with("gemini") || l.starts_with("google/") || l.starts_with("orchestrator")
            }
            ModelProviderType::Claude => l.starts_with("claude") || l.starts_with("anthropic/"),
            ModelProviderType::Chatgpt => {
                l.starts_with("gpt") || l.starts_with("o1") || l.starts_with("o3") || l.starts_with("o4")
            }
        };
        let m = DiscoveredModel::new(id, disp);
        if matches {
            primary.push(m);
        } else {
            secondary.push(m);
        }
    }
    if primary.is_empty() {
        secondary
    } else {
        primary
    }
}

pub fn parse_codex_debug_models(stdout: &str) -> Vec<DiscoveredModel> {
    let cleaned = strip_ansi_and_control(stdout);
    let (Some(s), Some(e)) = (cleaned.find('{'), cleaned.rfind('}')) else {
        return Vec::new();
    };
    if e <= s {
        return Vec::new();
    }
    let Ok(root) = serde_json::from_str::<Value>(&cleaned[s..=e]) else {
        return Vec::new();
    };
    let Some(arr) = root.get("models").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut entries: Vec<(i64, DiscoveredModel)> = Vec::new();
    for item in arr {
        let slug = item
            .get("slug")
            .or_else(|| item.get("id"))
            .and_then(Value::as_str)
            .unwrap_or("");
        if slug.is_empty() {
            continue;
        }
        if item.get("visibility").and_then(Value::as_str) == Some("hide") {
            continue;
        }
        let disp = item.get("display_name").and_then(Value::as_str).unwrap_or(slug);
        let prio = item
            .get("priority")
            .and_then(Value::as_i64)
            .filter(|p| *p > 0)
            .unwrap_or(i64::MAX);
        entries.push((prio, DiscoveredModel::new(slug, disp)));
    }
    entries.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.id.cmp(&b.1.id)));
    entries.into_iter().map(|(_, m)| m).collect()
}
