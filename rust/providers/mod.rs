pub mod cli;
pub mod discovery;
pub mod rest;

use crate::model::{
    ConnectionMode, ModelProgressEvent, ModelProviderType, ModelRequest, ModelResponse,
    ProviderConfig,
};
use crate::oauth::resolve_valid_oauth_bearer;
use crate::providers::cli::{canonical_cli_name, check_cli_auth_status, generate_via_cli, CliAuthState};
use crate::providers::discovery::fetch_available_models;
use crate::providers::rest::{generate_chatgpt_rest, generate_claude_rest, generate_gemini_rest};
use crate::storage::{SecretStorage, StudioState};
use std::collections::BTreeMap;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

pub trait ModelClient: Send + Sync {
    fn provider_type(&self) -> ModelProviderType;
    fn model_id(&self) -> String;
    fn is_cli_client(&self) -> bool;
    fn generate(
        &self,
        request: &ModelRequest,
        on_progress: &mut dyn FnMut(ModelProgressEvent),
        cancel: &AtomicBool,
    ) -> ModelResponse;
}

#[derive(Clone)]
pub struct ConfiguredModelClient {
    pub provider: ModelProviderType,
    pub config: ProviderConfig,
}

impl ModelClient for ConfiguredModelClient {
    fn provider_type(&self) -> ModelProviderType {
        self.provider
    }

    fn model_id(&self) -> String {
        match self.config.connection_mode {
            ConnectionMode::LocalCli => {
                let exe = canonical_cli_name(&self.config.effective_cli_executable(self.provider));
                let m = self.config.model_id.trim();
                if m.is_empty() || m.eq_ignore_ascii_case("auto") {
                    format!("cli:{exe}")
                } else {
                    format!("cli:{exe}/{m}")
                }
            }
            _ => {
                let m = self.config.model_id.trim();
                if m.is_empty() {
                    self.provider.short_name().to_ascii_lowercase()
                } else {
                    m.to_string()
                }
            }
        }
    }

    fn is_cli_client(&self) -> bool {
        self.config.connection_mode == ConnectionMode::LocalCli
    }

    fn generate(
        &self,
        request: &ModelRequest,
        on_progress: &mut dyn FnMut(ModelProgressEvent),
        cancel: &AtomicBool,
    ) -> ModelResponse {
        if self.config.connection_mode == ConnectionMode::LocalCli {
            let exe = self.config.effective_cli_executable(self.provider);
            let args = self.config.effective_cli_args(self.provider);
            return generate_via_cli(
                self.provider,
                &exe,
                &args,
                &self.config.model_id,
                request,
                on_progress,
                cancel,
            );
        }

        let use_bearer = self.config.connection_mode == ConnectionMode::OauthBrowser;
        let credential = if use_bearer {
            match resolve_valid_oauth_bearer(self.provider, &self.config, cancel) {
                Ok(tok) => tok,
                Err(e) => return ModelResponse::error(self.provider, self.model_id(), e, 0),
            }
        } else {
            SecretStorage::resolve_api_key(self.provider)
        };

        let mut model_id = self.config.model_id.trim().to_string();
        if model_id.is_empty() || model_id.eq_ignore_ascii_case("auto") {
            let disc = fetch_available_models(self.provider, &self.config, Some(&credential), false, cancel);
            if disc.success {
                model_id = disc.first_concrete_model_id();
            }
        }

        match self.provider {
            ModelProviderType::Claude => generate_claude_rest(
                &self.config,
                &model_id,
                &credential,
                use_bearer,
                request,
                on_progress,
                cancel,
            ),
            ModelProviderType::Chatgpt => generate_chatgpt_rest(
                &self.config,
                &model_id,
                &credential,
                request,
                on_progress,
                cancel,
            ),
            ModelProviderType::Gemini => generate_gemini_rest(
                &self.config,
                &model_id,
                &credential,
                use_bearer,
                request,
                on_progress,
                cancel,
            ),
        }
    }
}

pub fn build_enabled_clients(
    state: &StudioState,
) -> BTreeMap<ModelProviderType, Arc<dyn ModelClient>> {
    let mut map: BTreeMap<ModelProviderType, Arc<dyn ModelClient>> = BTreeMap::new();
    for provider in ModelProviderType::ALL {
        let cfg = state.provider_config(provider);
        if cfg.enabled {
            map.insert(
                provider,
                Arc::new(ConfiguredModelClient {
                    provider,
                    config: cfg.clone(),
                }),
            );
        }
    }
    map
}

/// Automatically detects signed-in local CLIs (`claude`, `codex`, `agy`) and environment API keys
/// on first run without overwriting existing user configurations.
pub fn auto_detect_environment_if_needed(state: &mut StudioState) -> bool {
    if state.auto_detected_once {
        return false;
    }
    let cancel = AtomicBool::new(false);
    for provider in ModelProviderType::ALL {
        let cfg = state.provider_config_mut(provider);
        let key = SecretStorage::resolve_api_key(provider);
        if !key.trim().is_empty() {
            cfg.connection_mode = ConnectionMode::RestApi;
            cfg.enabled = true;
            if cfg.model_id.trim().is_empty() {
                let disc = fetch_available_models(provider, cfg, Some(&key), false, &cancel);
                if disc.success {
                    cfg.model_id = disc.first_concrete_model_id();
                }
            }
            continue;
        }
        let exe = cfg.effective_cli_executable(provider);
        let auth = check_cli_auth_status(provider, &exe);
        if auth.installed && matches!(auth.state, CliAuthState::SignedIn | CliAuthState::Unknown) {
            cfg.connection_mode = ConnectionMode::LocalCli;
            cfg.cli_executable = exe;
            cfg.enabled = true;
            if cfg.model_id.trim().is_empty() {
                let disc = fetch_available_models(provider, cfg, None, false, &cancel);
                if disc.success {
                    cfg.model_id = disc.first_concrete_model_id();
                }
            }
        }
    }
    state.auto_detected_once = true;
    true
}
