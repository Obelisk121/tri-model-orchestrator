use serde_json::Value;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

const MAX_ATTEMPTS: usize = 3;
const DEFAULT_BACKOFF_MS: [u64; 2] = [350, 900];

#[derive(Debug, Clone)]
pub struct HttpResult {
    pub status_code: u16,
    pub body: String,
    pub latency_ms: u64,
    pub cancelled: bool,
    pub transport_error: Option<String>,
}

impl HttpResult {
    pub fn is_2xx(&self) -> bool {
        self.transport_error.is_none()
            && !self.cancelled
            && (200..300).contains(&self.status_code)
    }
}

pub fn is_loopback_host(host: &str) -> bool {
    let h = host.trim().trim_matches(|c| c == '[' || c == ']');
    h.eq_ignore_ascii_case("localhost") || h == "127.0.0.1" || h == "::1"
}

pub fn is_secure_or_loopback_endpoint(url: &str) -> bool {
    let trimmed = url.trim();
    if let Some(rest) = trimmed.strip_prefix("https://") {
        let host = rest.split(['/', ':', '?']).next().unwrap_or("");
        return !host.is_empty();
    }
    if let Some(rest) = trimmed.strip_prefix("http://") {
        let host = if rest.starts_with('[') {
            rest.split(']').next().unwrap_or("").trim_start_matches('[')
        } else {
            rest.split(['/', ':', '?']).next().unwrap_or("")
        };
        return is_loopback_host(host);
    }
    false
}

pub fn is_retryable_http_status(status: u16) -> bool {
    matches!(status, 408 | 425 | 429 | 500 | 502 | 503 | 504 | 529)
}

pub fn post_json(
    url: &str,
    headers: &[(&str, &str)],
    json_body: &str,
    timeout_seconds: u64,
    cancel: &AtomicBool,
) -> HttpResult {
    execute_request(
        "POST",
        url,
        headers,
        Some(("application/json", json_body)),
        timeout_seconds,
        cancel,
    )
}

pub fn post_form_encoded(
    url: &str,
    headers: &[(&str, &str)],
    form_body: &str,
    timeout_seconds: u64,
    cancel: &AtomicBool,
) -> HttpResult {
    execute_request(
        "POST",
        url,
        headers,
        Some(("application/x-www-form-urlencoded", form_body)),
        timeout_seconds,
        cancel,
    )
}

pub fn get_json(
    url: &str,
    headers: &[(&str, &str)],
    timeout_seconds: u64,
    cancel: &AtomicBool,
) -> HttpResult {
    execute_request("GET", url, headers, None, timeout_seconds, cancel)
}

fn execute_request(
    method: &str,
    url: &str,
    headers: &[(&str, &str)],
    body: Option<(&str, &str)>,
    timeout_seconds: u64,
    cancel: &AtomicBool,
) -> HttpResult {
    let start = Instant::now();
    if cancel.load(Ordering::Relaxed) {
        return HttpResult {
            status_code: 0,
            body: String::new(),
            latency_ms: 0,
            cancelled: true,
            transport_error: Some("Cancelled before request started".to_string()),
        };
    }
    if !is_secure_or_loopback_endpoint(url) {
        return HttpResult {
            status_code: 0,
            body: String::new(),
            latency_ms: start.elapsed().as_millis() as u64,
            cancelled: false,
            transport_error: Some(format!(
                "Refusing insecure non-HTTPS endpoint '{url}' (HTTPS is required for all non-localhost API endpoints to protect credentials)."
            )),
        };
    }

    let eff_timeout = Duration::from_secs(timeout_seconds.max(5));
    // Redirects strictly set to 0 so API keys / Authorization headers never leak across host redirects
    let agent = ureq::AgentBuilder::new()
        .redirects(0)
        .timeout_connect(Duration::from_secs(18))
        .timeout_read(eff_timeout)
        .timeout_write(Duration::from_secs(30))
        .build();

    let mut last_res = HttpResult {
        status_code: 0,
        body: String::new(),
        latency_ms: 0,
        cancelled: false,
        transport_error: Some("Request did not execute".to_string()),
    };

    for attempt in 0..MAX_ATTEMPTS {
        if cancel.load(Ordering::Relaxed) {
            return HttpResult {
                status_code: 0,
                body: String::new(),
                latency_ms: start.elapsed().as_millis() as u64,
                cancelled: true,
                transport_error: Some("Request cancelled by user".to_string()),
            };
        }

        let mut req = agent.request(method, url).set("Accept", "application/json");
        if let Some((ct, _)) = body {
            req = req.set("Content-Type", ct);
        }
        for (k, v) in headers {
            if !k.is_empty() {
                req = req.set(k, v);
            }
        }

        let call_outcome = if let Some((_, payload)) = body {
            req.send_string(payload)
        } else {
            req.call()
        };

        match call_outcome {
            Ok(resp) => {
                let status = resp.status();
                let text = resp.into_string().unwrap_or_default();
                return HttpResult {
                    status_code: status,
                    body: text,
                    latency_ms: start.elapsed().as_millis() as u64,
                    cancelled: false,
                    transport_error: None,
                };
            }
            Err(ureq::Error::Status(status, resp)) => {
                let retry_after_ms = resp
                    .header("Retry-After")
                    .and_then(|v| v.trim().parse::<f64>().ok())
                    .filter(|s| *s > 0.0 && *s <= 60.0)
                    .map(|s| (s * 1000.0) as u64)
                    .unwrap_or(0);
                let text = resp.into_string().unwrap_or_default();
                last_res = HttpResult {
                    status_code: status,
                    body: text,
                    latency_ms: start.elapsed().as_millis() as u64,
                    cancelled: false,
                    transport_error: None,
                };
                if !is_retryable_http_status(status) || attempt + 1 >= MAX_ATTEMPTS {
                    return last_res;
                }
                let wait_ms = if retry_after_ms > 0 {
                    retry_after_ms.min(2_500)
                } else {
                    DEFAULT_BACKOFF_MS[attempt.min(DEFAULT_BACKOFF_MS.len() - 1)]
                };
                if !sleep_with_cancel(wait_ms, cancel) {
                    return HttpResult {
                        status_code: 0,
                        body: String::new(),
                        latency_ms: start.elapsed().as_millis() as u64,
                        cancelled: true,
                        transport_error: Some("Request cancelled by user".to_string()),
                    };
                }
            }
            Err(ureq::Error::Transport(tp)) => {
                let msg = tp.to_string();
                let lower = msg.to_ascii_lowercase();
                let permanent_tls = lower.contains("certificate") || lower.contains("unknown issuer");
                let is_long_timeout =
                    timeout_seconds > 20 && (lower.contains("timed out") || lower.contains("timeout"));
                last_res = HttpResult {
                    status_code: 0,
                    body: String::new(),
                    latency_ms: start.elapsed().as_millis() as u64,
                    cancelled: false,
                    transport_error: Some(format!("Network error calling {url}: {msg}")),
                };
                if permanent_tls || is_long_timeout || attempt + 1 >= MAX_ATTEMPTS {
                    return last_res;
                }
                let wait_ms = DEFAULT_BACKOFF_MS[attempt.min(DEFAULT_BACKOFF_MS.len() - 1)];
                if !sleep_with_cancel(wait_ms, cancel) {
                    return HttpResult {
                        status_code: 0,
                        body: String::new(),
                        latency_ms: start.elapsed().as_millis() as u64,
                        cancelled: true,
                        transport_error: Some("Request cancelled by user".to_string()),
                    };
                }
            }
        }
    }

    last_res
}

fn sleep_with_cancel(total_ms: u64, cancel: &AtomicBool) -> bool {
    let deadline = Instant::now() + Duration::from_millis(total_ms);
    while Instant::now() < deadline {
        if cancel.load(Ordering::Relaxed) {
            return false;
        }
        std::thread::sleep(Duration::from_millis(40));
    }
    !cancel.load(Ordering::Relaxed)
}

pub fn extract_error_detail(status_code: u16, body: &str) -> String {
    let prefix = format!("HTTP {status_code}");
    let trimmed = body.trim();
    if trimmed.is_empty() {
        return format!("{prefix} (empty response body)");
    }
    if let Ok(mut parsed) = serde_json::from_str::<Value>(trimmed) {
        if let Some(arr) = parsed.as_array() {
            if let Some(first) = arr.first() {
                if first.is_object() {
                    parsed = first.clone();
                }
            }
        }
        if let Some(obj) = parsed.as_object() {
            if let Some(err) = obj.get("error") {
                if let Some(err_obj) = err.as_object() {
                    let msg = err_obj
                        .get("message")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim();
                    let code = err_obj
                        .get("type")
                        .and_then(Value::as_str)
                        .or_else(|| err_obj.get("status").and_then(Value::as_str))
                        .unwrap_or("")
                        .trim();
                    if !msg.is_empty() {
                        return if code.is_empty() {
                            format!("{prefix}: {msg}")
                        } else {
                            format!("{prefix} ({code}): {msg}")
                        };
                    }
                } else if let Some(err_str) = err.as_str() {
                    return format!("{prefix}: {err_str}");
                }
            }
            if let Some(direct) = obj.get("message").and_then(Value::as_str) {
                if !direct.trim().is_empty() {
                    return format!("{prefix}: {}", direct.trim());
                }
            }
        }
    }
    let compact: String = trimmed.split_whitespace().collect::<Vec<_>>().join(" ");
    if compact.chars().count() > 380 {
        let head: String = compact.chars().take(380).collect();
        format!("{prefix}: {head}...")
    } else {
        format!("{prefix}: {compact}")
    }
}
