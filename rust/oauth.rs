use crate::http_transport::{extract_error_detail, is_secure_or_loopback_endpoint, post_form_encoded};
use crate::model::{ModelProviderType, ProviderConfig};
use crate::storage::{OAuthSessionStore, OAuthToken, SecretStorage};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use rand::RngCore;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};
use tiny_http::{Header, Response, Server};

pub const CALLBACK_PATH: &str = "/callback";

pub fn generate_code_verifier() -> String {
    let mut bytes = [0u8; 48];
    rand::thread_rng().fill_bytes(&mut bytes);
    URL_SAFE_NO_PAD.encode(bytes)
}

pub fn derive_code_challenge_s256(verifier: &str) -> String {
    let digest = Sha256::digest(verifier.as_bytes());
    URL_SAFE_NO_PAD.encode(digest)
}

pub fn generate_csrf_state() -> String {
    let mut bytes = [0u8; 24];
    rand::thread_rng().fill_bytes(&mut bytes);
    URL_SAFE_NO_PAD.encode(bytes)
}

pub fn url_encode(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for b in raw.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

pub fn url_decode(raw: &str) -> String {
    let mut bytes = Vec::with_capacity(raw.len());
    let src = raw.as_bytes();
    let mut i = 0;
    while i < src.len() {
        if src[i] == b'+' {
            bytes.push(b' ');
            i += 1;
        } else if src[i] == b'%' && i + 2 < src.len() {
            if let Ok(hex) = std::str::from_utf8(&src[i + 1..i + 3]) {
                if let Ok(val) = u8::from_str_radix(hex, 16) {
                    bytes.push(val);
                    i += 3;
                    continue;
                }
            }
            bytes.push(src[i]);
            i += 1;
        } else {
            bytes.push(src[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&bytes).to_string()
}

pub fn encode_form_params(params: &[(&str, &str)]) -> String {
    let mut out = String::new();
    for (k, v) in params {
        if !out.is_empty() {
            out.push('&');
        }
        out.push_str(&url_encode(k));
        out.push('=');
        out.push_str(&url_encode(v));
    }
    out
}

pub fn parse_query_string(query: &str) -> BTreeMap<String, String> {
    let mut map = BTreeMap::new();
    for pair in query.trim_start_matches('?').split('&') {
        if pair.is_empty() {
            continue;
        }
        let (k, v) = match pair.split_once('=') {
            Some((k, v)) => (k, v),
            None => (pair, ""),
        };
        map.insert(url_decode(k), url_decode(v));
    }
    map
}

pub fn build_authorization_url(
    provider: ModelProviderType,
    config: &ProviderConfig,
    redirect_uri: &str,
    state: &str,
    code_challenge: &str,
) -> String {
    let auth_url = config.effective_oauth_authorize_url(provider);
    let scopes = config.effective_oauth_scopes(provider);
    let mut params = vec![
        ("response_type", "code".to_string()),
        ("client_id", config.oauth_client_id.trim().to_string()),
        ("redirect_uri", redirect_uri.to_string()),
    ];
    if !scopes.is_empty() {
        params.push(("scope", scopes));
    }
    params.push(("state", state.to_string()));
    params.push(("code_challenge", code_challenge.to_string()));
    params.push(("code_challenge_method", "S256".to_string()));
    if provider == ModelProviderType::Gemini {
        params.push((
            "access_type",
            if config.oauth_temporary_only {
                "online".to_string()
            } else {
                "offline".to_string()
            },
        ));
        params.push((
            "prompt",
            if config.oauth_temporary_only {
                "select_account".to_string()
            } else {
                "consent".to_string()
            },
        ));
    }
    let borrowed: Vec<(&str, &str)> = params.iter().map(|(k, v)| (*k, v.as_str())).collect();
    let sep = if auth_url.contains('?') { "&" } else { "?" };
    format!("{auth_url}{sep}{}", encode_form_params(&borrowed))
}

pub fn validate_callback_query(raw_query: &str, expected_state: &str) -> Result<String, String> {
    let q = parse_query_string(raw_query);
    if let Some(err) = q.get("error").filter(|e| !e.is_empty()) {
        let desc = q.get("error_description").cloned().unwrap_or_default();
        return Err(if desc.is_empty() {
            format!("Provider declined authorization ({err})")
        } else {
            format!("Provider declined authorization ({err}): {desc}")
        });
    }
    let received_state = q.get("state").map(String::as_str).unwrap_or("");
    if expected_state.is_empty() || received_state != expected_state {
        return Err("OAuth CSRF state mismatch — authorization rejected for safety.".to_string());
    }
    let code = q.get("code").cloned().unwrap_or_default();
    if code.trim().is_empty() {
        return Err("Authorization callback did not include a 'code' parameter.".to_string());
    }
    Ok(code)
}

pub fn authorize_in_browser(
    provider: ModelProviderType,
    config: &ProviderConfig,
    client_secret: &str,
    mut on_status: impl FnMut(&str),
    cancel: &AtomicBool,
) -> Result<OAuthToken, String> {
    if config.oauth_client_id.trim().is_empty() {
        return Err(format!(
            "OAuth Client ID is required for {}. Enter your registered OAuth Client ID first.",
            provider.full_name()
        ));
    }
    let auth_endpoint = config.effective_oauth_authorize_url(provider);
    let tok_endpoint = config.effective_oauth_token_url(provider);
    if !is_secure_or_loopback_endpoint(&auth_endpoint) {
        return Err("OAuth Authorize URL must use HTTPS (or 127.0.0.1/localhost).".to_string());
    }
    if !is_secure_or_loopback_endpoint(&tok_endpoint) {
        return Err("OAuth Token URL must use HTTPS (or 127.0.0.1/localhost).".to_string());
    }

    let verifier = generate_code_verifier();
    let challenge = derive_code_challenge_s256(&verifier);
    let expected_state = generate_csrf_state();

    let bind_addr = format!("127.0.0.1:{}", config.oauth_callback_port);
    let server = Server::http(&bind_addr)
        .map_err(|e| format!("Failed to start local OAuth callback listener on {bind_addr}: {e}"))?;
    let port = server
        .server_addr()
        .to_ip()
        .map(|a| a.port())
        .ok_or_else(|| "Could not determine local OAuth callback port".to_string())?;
    let redirect_uri = format!("http://127.0.0.1:{port}{CALLBACK_PATH}");
    let auth_url = build_authorization_url(provider, config, &redirect_uri, &expected_state, &challenge);

    on_status(&format!(
        "Opening browser for {} authorization...",
        provider.short_name()
    ));
    open::that(&auth_url).map_err(|e| format!("Could not launch system browser: {e}"))?;
    on_status(&format!(
        "Waiting for browser callback on 127.0.0.1:{port} (up to 3 min)..."
    ));

    let deadline = Instant::now() + Duration::from_secs(180);
    let auth_code = loop {
        if cancel.load(Ordering::Relaxed) {
            return Err("Browser authorization cancelled.".to_string());
        }
        if Instant::now() > deadline {
            return Err("Timed out waiting for browser authorization after 180s.".to_string());
        }
        if let Ok(Some(req)) = server.recv_timeout(Duration::from_millis(150)) {
            let url = req.url().to_string();
            if !url.starts_with(CALLBACK_PATH) {
                let _ = req.respond(Response::from_string("Not found").with_status_code(404));
                continue;
            }
            let query = url.split_once('?').map(|(_, q)| q).unwrap_or("");
            match validate_callback_query(query, &expected_state) {
                Ok(code) => {
                    let html = format!(
                        "<!DOCTYPE html><html><body style='font-family:sans-serif;background:#11141c;color:#eceff6;display:flex;align-items:center;justify-content:center;height:100vh;margin:0'><div style='background:#171b24;border:1px solid #31394d;border-radius:10px;padding:24px 28px'><h2>{} Authorization Received</h2><p>You may close this browser tab and return to Tri-Model AI Studio.</p></div></body></html>",
                        provider.short_name()
                    );
                    let hdr = Header::from_bytes(&b"Content-Type"[..], &b"text/html; charset=utf-8"[..]).unwrap();
                    let _ = req.respond(Response::from_string(html).with_header(hdr));
                    break code;
                }
                Err(err) => {
                    let _ = req.respond(Response::from_string(err.clone()).with_status_code(400));
                    return Err(err);
                }
            }
        }
    };

    on_status("Exchanging authorization code for session token...");
    exchange_authorization_code(
        provider,
        config,
        client_secret,
        &auth_code,
        &verifier,
        &redirect_uri,
        cancel,
    )
}

pub fn exchange_authorization_code(
    provider: ModelProviderType,
    config: &ProviderConfig,
    client_secret: &str,
    authorization_code: &str,
    code_verifier: &str,
    redirect_uri: &str,
    cancel: &AtomicBool,
) -> Result<OAuthToken, String> {
    let cid = config.oauth_client_id.trim();
    let mut params = vec![
        ("grant_type", "authorization_code"),
        ("client_id", cid),
        ("code", authorization_code),
        ("code_verifier", code_verifier),
        ("redirect_uri", redirect_uri),
    ];
    let trimmed_secret = client_secret.trim();
    if !trimmed_secret.is_empty() {
        params.push(("client_secret", trimmed_secret));
    }
    execute_token_request(
        provider,
        &config.effective_oauth_token_url(provider),
        &params,
        config.oauth_temporary_only,
        "",
        cancel,
    )
}

pub fn refresh_access_token(
    provider: ModelProviderType,
    config: &ProviderConfig,
    client_secret: &str,
    existing: &OAuthToken,
    cancel: &AtomicBool,
) -> Result<OAuthToken, String> {
    if !existing.can_refresh() {
        return Err("No refresh token available; please authorize in browser again.".to_string());
    }
    let cid = config.oauth_client_id.trim();
    let mut params = vec![
        ("grant_type", "refresh_token"),
        ("client_id", cid),
        ("refresh_token", existing.refresh_token.as_str()),
    ];
    let trimmed_secret = client_secret.trim();
    if !trimmed_secret.is_empty() {
        params.push(("client_secret", trimmed_secret));
    }
    execute_token_request(
        provider,
        &config.effective_oauth_token_url(provider),
        &params,
        existing.temporary_only,
        &existing.refresh_token,
        cancel,
    )
}

pub fn resolve_valid_oauth_bearer(
    provider: ModelProviderType,
    config: &ProviderConfig,
    cancel: &AtomicBool,
) -> Result<String, String> {
    let tok = OAuthSessionStore::get_token(provider).ok_or_else(|| {
        format!(
            "No active OAuth session for {}. Click 'Sign In in Browser' first.",
            provider.short_name()
        )
    })?;
    if !tok.is_expired() {
        return Ok(tok.access_token);
    }
    if tok.can_refresh() {
        let secret = SecretStorage::get_oauth_client_secret(provider);
        let refreshed = refresh_access_token(provider, config, &secret, &tok, cancel)?;
        return Ok(refreshed.access_token);
    }
    Err(format!(
        "OAuth session for {} expired. Please sign in again.",
        provider.short_name()
    ))
}

fn execute_token_request(
    provider: ModelProviderType,
    token_url: &str,
    params: &[(&str, &str)],
    temporary_only: bool,
    fallback_refresh: &str,
    cancel: &AtomicBool,
) -> Result<OAuthToken, String> {
    let body = encode_form_params(params);
    let res = post_form_encoded(token_url, &[], &body, 30, cancel);
    if res.cancelled {
        return Err("Token exchange cancelled.".to_string());
    }
    if let Some(tp_err) = res.transport_error {
        return Err(tp_err);
    }
    if !res.is_2xx() {
        return Err(format!(
            "OAuth token endpoint error: {}",
            extract_error_detail(res.status_code, &res.body)
        ));
    }

    let obj: Value = serde_json::from_str(&res.body)
        .map_err(|e| format!("Failed to parse OAuth token JSON: {e}"))?;
    let access_token = obj
        .get("access_token")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string();
    if access_token.is_empty() {
        let msg = obj
            .get("error_description")
            .and_then(Value::as_str)
            .or_else(|| obj.get("error").and_then(Value::as_str))
            .unwrap_or("Token response missing access_token.");
        return Err(format!("OAuth error: {msg}"));
    }

    let mut refresh_token = obj
        .get("refresh_token")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string();
    if refresh_token.is_empty() && !temporary_only {
        refresh_token = fallback_refresh.to_string();
    }
    if temporary_only {
        refresh_token.clear();
    }

    let expires_in = obj.get("expires_in").and_then(Value::as_i64).unwrap_or(0);
    let now = chrono::Utc::now().timestamp();
    let token = OAuthToken {
        access_token,
        refresh_token,
        token_type: obj
            .get("token_type")
            .and_then(Value::as_str)
            .unwrap_or("Bearer")
            .to_string(),
        scope: obj
            .get("scope")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string(),
        issued_at_epoch_sec: now,
        expires_at_epoch_sec: if expires_in > 0 { now + expires_in } else { 0 },
        temporary_only,
    };
    OAuthSessionStore::save_token(provider, token.clone());
    Ok(token)
}
