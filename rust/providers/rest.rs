use crate::http_transport::{extract_error_detail, post_json};
use crate::model::{
    GeminiApiStyle, ModelProgressEvent, ModelProviderType, ModelRequest, ModelResponse,
    OpenAiApiStyle, ProgressKind, ProviderConfig,
};
use serde_json::{json, Value};
use std::sync::atomic::AtomicBool;

pub fn generate_claude_rest(
    config: &ProviderConfig,
    model_id: &str,
    credential: &str,
    use_bearer: bool,
    request: &ModelRequest,
    on_progress: &mut dyn FnMut(ModelProgressEvent),
    cancel: &AtomicBool,
) -> ModelResponse {
    if credential.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            "Claude API key or OAuth session is missing. Configure Anthropic in Settings.",
            0,
        );
    }
    if model_id.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Claude,
            "claude",
            "No Claude model selected. Open Configure Models and click Refresh Models.",
            0,
        );
    }

    let base = config.effective_base_url(ModelProviderType::Claude);
    let url = if base.ends_with("/messages") {
        base
    } else if base.ends_with("/v1") {
        format!("{base}/messages")
    } else {
        format!("{base}/v1/messages")
    };

    // Place shared workspace context FIRST with ephemeral prompt caching when large enough (>= 2048 chars)
    let mut system_blocks = Vec::new();
    if !request.shared_cacheable_context.trim().is_empty() {
        if request.shared_cacheable_context.len() >= 2048 {
            system_blocks.push(json!({
                "type": "text",
                "text": request.shared_cacheable_context,
                "cache_control": { "type": "ephemeral" }
            }));
        } else {
            system_blocks.push(json!({
                "type": "text",
                "text": request.shared_cacheable_context
            }));
        }
    }
    if !request.system_prompt.trim().is_empty() {
        system_blocks.push(json!({
            "type": "text",
            "text": request.system_prompt
        }));
    }

    let mut messages = Vec::new();
    for msg in &request.history {
        if !msg.content.trim().is_empty() {
            let role = if msg.role == "assistant" { "assistant" } else { "user" };
            messages.push(json!({ "role": role, "content": msg.content }));
        }
    }
    messages.push(json!({ "role": "user", "content": request.user_prompt }));

    let mut payload = json!({
        "model": model_id,
        "max_tokens": request.max_output_tokens.max(4096),
        "messages": messages,
    });
    if !system_blocks.is_empty() {
        payload["system"] = Value::Array(system_blocks);
    }

    let body_str = payload.to_string();
    on_progress(ModelProgressEvent::status(
        ProgressKind::Delivered,
        format!(
            "Delivered {:.1} KB to Claude ({model_id}) — awaiting response...",
            body_str.len() as f64 / 1024.0
        ),
        "",
        0,
    ));

    let auth_val = if use_bearer {
        format!("Bearer {}", credential.trim())
    } else {
        credential.trim().to_string()
    };
    let ver = config.effective_anthropic_version();
    let headers: Vec<(&str, &str)> = if use_bearer {
        vec![
            ("Authorization", auth_val.as_str()),
            ("anthropic-version", ver.as_str()),
        ]
    } else {
        vec![
            ("x-api-key", auth_val.as_str()),
            ("anthropic-version", ver.as_str()),
        ]
    };

    let res = post_json(&url, &headers, &body_str, request.timeout_seconds, cancel);
    if res.cancelled {
        return ModelResponse::error(ModelProviderType::Claude, model_id, "Cancelled", res.latency_ms);
    }
    if let Some(tp_err) = res.transport_error {
        return ModelResponse::error(ModelProviderType::Claude, model_id, tp_err, res.latency_ms);
    }
    if !res.is_2xx() {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            extract_error_detail(res.status_code, &res.body),
            res.latency_ms,
        );
    }

    let Ok(root) = serde_json::from_str::<Value>(&res.body) else {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            "Invalid JSON returned by Claude Messages API",
            res.latency_ms,
        );
    };

    let stop_reason = root
        .get("stop_reason")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    if stop_reason == "refusal" {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            "Claude declined the request (stop_reason=refusal).",
            res.latency_ms,
        );
    }
    if stop_reason == "max_tokens" || stop_reason == "model_context_window_exceeded" {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            format!(
                "Claude output was cut off ({stop_reason} at max_tokens={}). Refusing truncated output so incomplete files are never applied.",
                request.max_output_tokens
            ),
            res.latency_ms,
        );
    }

    let mut text = String::new();
    let mut thinking = String::new();
    if let Some(arr) = root.get("content").and_then(Value::as_array) {
        for block in arr {
            let btype = block.get("type").and_then(Value::as_str).unwrap_or("");
            if btype == "text" {
                if let Some(t) = block.get("text").and_then(Value::as_str) {
                    text.push_str(t);
                }
            } else if btype == "thinking" {
                if let Some(th) = block.get("thinking").and_then(Value::as_str) {
                    if !thinking.is_empty() {
                        thinking.push('\n');
                    }
                    thinking.push_str(th);
                }
            }
        }
    }

    let usage = root.get("usage");
    let direct_in = usage
        .and_then(|u| u.get("input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cache_create = usage
        .and_then(|u| u.get("cache_creation_input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cache_read = usage
        .and_then(|u| u.get("cache_read_input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let out_toks = usage
        .and_then(|u| u.get("output_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);

    if text.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Claude,
            model_id,
            "Claude returned an empty response body.",
            res.latency_ms,
        );
    }

    let mut resp = ModelResponse::ok(
        ModelProviderType::Claude,
        root.get("model")
            .and_then(Value::as_str)
            .unwrap_or(model_id),
        text,
        thinking,
        direct_in + cache_create + cache_read,
        out_toks,
        cache_read,
        res.latency_ms,
    );
    resp.stop_reason = stop_reason;
    resp
}

pub fn generate_chatgpt_rest(
    config: &ProviderConfig,
    model_id: &str,
    credential: &str,
    request: &ModelRequest,
    on_progress: &mut dyn FnMut(ModelProgressEvent),
    cancel: &AtomicBool,
) -> ModelResponse {
    if credential.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            model_id,
            "OpenAI API key or OAuth session is missing. Configure ChatGPT in Settings.",
            0,
        );
    }
    if model_id.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            "chatgpt",
            "No OpenAI model selected. Open Configure Models and click Refresh Models.",
            0,
        );
    }

    let base = config.effective_base_url(ModelProviderType::Chatgpt);
    let auth_header = format!("Bearer {}", credential.trim());
    let headers = [("Authorization", auth_header.as_str())];

    // Shared cacheable prefix goes first so OpenAI automatic prefix caching hits across stages
    let combined_user = if request.shared_cacheable_context.trim().is_empty() {
        request.user_prompt.clone()
    } else {
        format!(
            "{}\n\n{}",
            request.shared_cacheable_context.trim(),
            request.user_prompt
        )
    };

    if config.open_ai_api_style == OpenAiApiStyle::ChatCompletions
        || base.ends_with("/chat/completions")
    {
        let url = if base.ends_with("/chat/completions") {
            base
        } else if base.ends_with("/v1") {
            format!("{base}/chat/completions")
        } else {
            format!("{base}/v1/chat/completions")
        };

        let mut msgs = Vec::new();
        if !request.system_prompt.trim().is_empty() {
            msgs.push(json!({ "role": "developer", "content": request.system_prompt }));
        }
        for m in &request.history {
            if !m.content.trim().is_empty() {
                msgs.push(json!({ "role": m.role, "content": m.content }));
            }
        }
        msgs.push(json!({ "role": "user", "content": combined_user }));

        let payload = json!({
            "model": model_id,
            "max_completion_tokens": request.max_output_tokens.max(4096),
            "messages": msgs,
        });
        let body_str = payload.to_string();
        on_progress(ModelProgressEvent::status(
            ProgressKind::Delivered,
            format!(
                "Delivered {:.1} KB to ChatGPT ({model_id})...",
                body_str.len() as f64 / 1024.0
            ),
            "",
            0,
        ));
        let res = post_json(&url, &headers, &body_str, request.timeout_seconds, cancel);
        if res.cancelled {
            return ModelResponse::error(ModelProviderType::Chatgpt, model_id, "Cancelled", res.latency_ms);
        }
        if let Some(tp) = res.transport_error {
            return ModelResponse::error(ModelProviderType::Chatgpt, model_id, tp, res.latency_ms);
        }
        if !res.is_2xx() {
            return ModelResponse::error(
                ModelProviderType::Chatgpt,
                model_id,
                extract_error_detail(res.status_code, &res.body),
                res.latency_ms,
            );
        }
        let Ok(root) = serde_json::from_str::<Value>(&res.body) else {
            return ModelResponse::error(
                ModelProviderType::Chatgpt,
                model_id,
                "Invalid JSON from OpenAI Chat Completions API",
                res.latency_ms,
            );
        };
        let choice = root.get("choices").and_then(Value::as_array).and_then(|a| a.first());
        let finish_reason = choice
            .and_then(|c| c.get("finish_reason"))
            .and_then(Value::as_str)
            .unwrap_or("");
        if finish_reason == "length" {
            return ModelResponse::error(
                ModelProviderType::Chatgpt,
                model_id,
                "ChatGPT output was cut off (finish_reason=length). Refusing truncated output.",
                res.latency_ms,
            );
        }
        if let Some(refusal) = choice
            .and_then(|c| c.get("message"))
            .and_then(|m| m.get("refusal"))
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
        {
            return ModelResponse::error(
                ModelProviderType::Chatgpt,
                model_id,
                format!("ChatGPT refused request: {refusal}"),
                res.latency_ms,
            );
        }
        let content = choice
            .and_then(|c| c.get("message"))
            .and_then(|m| m.get("content"))
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let usage = root.get("usage");
        let in_toks = usage
            .and_then(|u| u.get("prompt_tokens"))
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let out_toks = usage
            .and_then(|u| u.get("completion_tokens"))
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let cached_toks = usage
            .and_then(|u| u.get("prompt_tokens_details"))
            .and_then(|d| d.get("cached_tokens"))
            .and_then(Value::as_u64)
            .unwrap_or(0);
        if content.trim().is_empty() {
            return ModelResponse::error(
                ModelProviderType::Chatgpt,
                model_id,
                "ChatGPT returned empty content.",
                res.latency_ms,
            );
        }
        return ModelResponse::ok(
            ModelProviderType::Chatgpt,
            model_id,
            content,
            "",
            in_toks,
            out_toks,
            cached_toks,
            res.latency_ms,
        );
    }

    // Default: OpenAI Responses API (/v1/responses)
    let url = if base.ends_with("/responses") {
        base
    } else if base.ends_with("/v1") {
        format!("{base}/responses")
    } else {
        format!("{base}/v1/responses")
    };

    let mut input_items = Vec::new();
    for m in &request.history {
        if !m.content.trim().is_empty() {
            let role = if m.role == "assistant" { "assistant" } else { "user" };
            input_items.push(json!({ "role": role, "content": m.content }));
        }
    }
    input_items.push(json!({ "role": "user", "content": combined_user }));

    let mut payload = json!({
        "model": model_id,
        "max_output_tokens": request.max_output_tokens.max(4096),
        "input": input_items,
    });
    if !request.system_prompt.trim().is_empty() {
        payload["instructions"] = Value::String(request.system_prompt.clone());
    }

    let body_str = payload.to_string();
    on_progress(ModelProgressEvent::status(
        ProgressKind::Delivered,
        format!(
            "Delivered {:.1} KB to ChatGPT Responses API ({model_id})...",
            body_str.len() as f64 / 1024.0
        ),
        "",
        0,
    ));
    let res = post_json(&url, &headers, &body_str, request.timeout_seconds, cancel);
    if res.cancelled {
        return ModelResponse::error(ModelProviderType::Chatgpt, model_id, "Cancelled", res.latency_ms);
    }
    if let Some(tp) = res.transport_error {
        return ModelResponse::error(ModelProviderType::Chatgpt, model_id, tp, res.latency_ms);
    }
    if !res.is_2xx() {
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            model_id,
            extract_error_detail(res.status_code, &res.body),
            res.latency_ms,
        );
    }

    let Ok(root) = serde_json::from_str::<Value>(&res.body) else {
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            model_id,
            "Invalid JSON from OpenAI Responses API",
            res.latency_ms,
        );
    };

    if root.get("status").and_then(Value::as_str) == Some("incomplete") {
        let reason = root
            .get("incomplete_details")
            .and_then(|d| d.get("reason"))
            .and_then(Value::as_str)
            .unwrap_or("max_output_tokens");
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            model_id,
            format!("ChatGPT output was cut off (status=incomplete, reason={reason}). Refusing truncated output."),
            res.latency_ms,
        );
    }

    let mut text = root
        .get("output_text")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let mut reasoning = String::new();
    if let Some(outputs) = root.get("output").and_then(Value::as_array) {
        for item in outputs {
            let itype = item.get("type").and_then(Value::as_str).unwrap_or("");
            if itype == "message" && text.is_empty() {
                if let Some(parts) = item.get("content").and_then(Value::as_array) {
                    for part in parts {
                        let ptype = part.get("type").and_then(Value::as_str).unwrap_or("");
                        if ptype == "refusal" {
                            let r = part.get("refusal").and_then(Value::as_str).unwrap_or("refused");
                            return ModelResponse::error(
                                ModelProviderType::Chatgpt,
                                model_id,
                                format!("ChatGPT refused request: {r}"),
                                res.latency_ms,
                            );
                        }
                        if let Some(t) = part.get("text").and_then(Value::as_str) {
                            text.push_str(t);
                        }
                    }
                }
            } else if itype == "reasoning" {
                if let Some(summaries) = item.get("summary").and_then(Value::as_array) {
                    for s in summaries {
                        if let Some(t) = s.get("text").and_then(Value::as_str) {
                            if !reasoning.is_empty() {
                                reasoning.push('\n');
                            }
                            reasoning.push_str(t);
                        }
                    }
                }
            }
        }
    }

    let usage = root.get("usage");
    let in_toks = usage
        .and_then(|u| u.get("input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let out_toks = usage
        .and_then(|u| u.get("output_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cached_toks = usage
        .and_then(|u| u.get("input_tokens_details"))
        .and_then(|d| d.get("cached_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);

    if text.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Chatgpt,
            model_id,
            "ChatGPT Responses API returned empty output.",
            res.latency_ms,
        );
    }

    ModelResponse::ok(
        ModelProviderType::Chatgpt,
        model_id,
        text,
        reasoning,
        in_toks,
        out_toks,
        cached_toks,
        res.latency_ms,
    )
}

pub fn generate_gemini_rest(
    config: &ProviderConfig,
    model_id: &str,
    credential: &str,
    use_bearer: bool,
    request: &ModelRequest,
    on_progress: &mut dyn FnMut(ModelProgressEvent),
    cancel: &AtomicBool,
) -> ModelResponse {
    if credential.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            "Gemini API key or OAuth session is missing. Configure Gemini in Settings.",
            0,
        );
    }
    if model_id.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            "gemini",
            "No Gemini model selected. Open Configure Models and click Refresh Models.",
            0,
        );
    }

    let base = config.effective_base_url(ModelProviderType::Gemini);
    let auth_val = if use_bearer {
        format!("Bearer {}", credential.trim())
    } else {
        credential.trim().to_string()
    };
    let headers: Vec<(&str, &str)> = if use_bearer {
        vec![("Authorization", auth_val.as_str())]
    } else {
        vec![("x-goog-api-key", auth_val.as_str())]
    };

    let combined_user = if request.shared_cacheable_context.trim().is_empty() {
        request.user_prompt.clone()
    } else {
        format!(
            "{}\n\n{}",
            request.shared_cacheable_context.trim(),
            request.user_prompt
        )
    };

    if config.gemini_api_style == GeminiApiStyle::Interactions && !base.contains(":generateContent") {
        let url = if base.ends_with("/interactions") {
            base.clone()
        } else if base.ends_with("/v1beta") || base.ends_with("/v1") {
            format!("{base}/interactions")
        } else {
            format!("{base}/v1beta/interactions")
        };

        let mut payload = json!({
            "model": model_id,
            "input": combined_user,
            "generation_config": {
                "max_output_tokens": request.max_output_tokens.max(4096)
            }
        });
        if !request.system_prompt.trim().is_empty() {
            payload["system_instruction"] = Value::String(request.system_prompt.clone());
        }

        let body_str = payload.to_string();
        on_progress(ModelProgressEvent::status(
            ProgressKind::Delivered,
            format!(
                "Delivered {:.1} KB to Gemini Interactions API ({model_id})...",
                body_str.len() as f64 / 1024.0
            ),
            "",
            0,
        ));
        let res = post_json(&url, &headers, &body_str, request.timeout_seconds, cancel);
        if res.cancelled {
            return ModelResponse::error(ModelProviderType::Gemini, model_id, "Cancelled", res.latency_ms);
        }
        if res.is_2xx() {
            if let Some(parsed) = parse_gemini_interactions_response(model_id, &res.body, res.latency_ms) {
                return parsed;
            }
        } else if res.status_code != 404 && res.status_code != 400 {
            return ModelResponse::error(
                ModelProviderType::Gemini,
                model_id,
                extract_error_detail(res.status_code, &res.body),
                res.latency_ms,
            );
        }
        // Automatic fallback to generateContent if endpoint/model uses standard generateContent
    }

    let clean_base = base.trim_end_matches("/interactions");
    let clean_model = model_id.trim_start_matches("models/");
    let url = if clean_base.contains(":generateContent") {
        clean_base.to_string()
    } else if clean_base.ends_with("/v1beta") || clean_base.ends_with("/v1") {
        format!("{clean_base}/models/{clean_model}:generateContent")
    } else {
        format!("{clean_base}/v1beta/models/{clean_model}:generateContent")
    };

    let mut contents = Vec::new();
    for m in &request.history {
        if !m.content.trim().is_empty() {
            let role = if m.role == "assistant" { "model" } else { "user" };
            contents.push(json!({
                "role": role,
                "parts": [{ "text": m.content }]
            }));
        }
    }
    contents.push(json!({
        "role": "user",
        "parts": [{ "text": combined_user }]
    }));

    let mut payload = json!({
        "contents": contents,
        "generationConfig": {
            "maxOutputTokens": request.max_output_tokens.max(4096)
        }
    });
    if !request.system_prompt.trim().is_empty() {
        payload["systemInstruction"] = json!({
            "parts": [{ "text": request.system_prompt }]
        });
    }

    let body_str = payload.to_string();
    on_progress(ModelProgressEvent::status(
        ProgressKind::Delivered,
        format!(
            "Delivered {:.1} KB to Gemini generateContent ({model_id})...",
            body_str.len() as f64 / 1024.0
        ),
        "",
        0,
    ));
    let res = post_json(&url, &headers, &body_str, request.timeout_seconds, cancel);
    if res.cancelled {
        return ModelResponse::error(ModelProviderType::Gemini, model_id, "Cancelled", res.latency_ms);
    }
    if let Some(tp) = res.transport_error {
        return ModelResponse::error(ModelProviderType::Gemini, model_id, tp, res.latency_ms);
    }
    if !res.is_2xx() {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            extract_error_detail(res.status_code, &res.body),
            res.latency_ms,
        );
    }

    let Ok(root) = serde_json::from_str::<Value>(&res.body) else {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            "Invalid JSON from Gemini generateContent API",
            res.latency_ms,
        );
    };

    let cand = root
        .get("candidates")
        .and_then(Value::as_array)
        .and_then(|a| a.first());
    let finish = cand
        .and_then(|c| c.get("finishReason"))
        .and_then(Value::as_str)
        .unwrap_or("");
    if finish == "MAX_TOKENS" {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            "Gemini output was cut off (finishReason=MAX_TOKENS). Refusing truncated output.",
            res.latency_ms,
        );
    }
    if matches!(finish, "SAFETY" | "RECITATION" | "BLOCKLIST" | "PROHIBITED_CONTENT") {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            format!("Gemini blocked response (finishReason={finish})."),
            res.latency_ms,
        );
    }

    let mut text = String::new();
    let mut thought = String::new();
    if let Some(parts) = cand
        .and_then(|c| c.get("content"))
        .and_then(|ct| ct.get("parts"))
        .and_then(Value::as_array)
    {
        for p in parts {
            let is_thought = p.get("thought").and_then(Value::as_bool).unwrap_or(false);
            if let Some(t) = p.get("text").and_then(Value::as_str) {
                if is_thought {
                    if !thought.is_empty() {
                        thought.push('\n');
                    }
                    thought.push_str(t);
                } else {
                    text.push_str(t);
                }
            }
        }
    }

    let usage = root.get("usageMetadata");
    let in_toks = usage
        .and_then(|u| u.get("promptTokenCount"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let out_toks = usage
        .and_then(|u| u.get("candidatesTokenCount"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cached_toks = usage
        .and_then(|u| u.get("cachedContentTokenCount"))
        .and_then(Value::as_u64)
        .unwrap_or(0);

    if text.trim().is_empty() {
        return ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            "Gemini generateContent returned no text.",
            res.latency_ms,
        );
    }

    ModelResponse::ok(
        ModelProviderType::Gemini,
        model_id,
        text,
        thought,
        in_toks,
        out_toks,
        cached_toks,
        res.latency_ms,
    )
}

fn parse_gemini_interactions_response(
    model_id: &str,
    body: &str,
    latency_ms: u64,
) -> Option<ModelResponse> {
    let root: Value = serde_json::from_str(body).ok()?;
    let status = root.get("status").and_then(Value::as_str).unwrap_or("");
    if status.eq_ignore_ascii_case("incomplete") || status.eq_ignore_ascii_case("truncated") {
        return Some(ModelResponse::error(
            ModelProviderType::Gemini,
            model_id,
            "Gemini Interactions output was truncated.",
            latency_ms,
        ));
    }

    let mut text = String::new();
    let mut thought = String::new();

    if let Some(outputs) = root.get("outputs").and_then(Value::as_array) {
        for item in outputs {
            let itype = item.get("type").and_then(Value::as_str).unwrap_or("");
            if itype == "thought" {
                if let Some(t) = item
                    .get("thought")
                    .or_else(|| item.get("summary"))
                    .or_else(|| item.get("text"))
                    .and_then(Value::as_str)
                {
                    if !thought.is_empty() {
                        thought.push('\n');
                    }
                    thought.push_str(t);
                }
            } else if let Some(t) = item.get("text").and_then(Value::as_str) {
                text.push_str(t);
            }
        }
    }

    if text.trim().is_empty() {
        if let Some(t) = root.get("output_text").and_then(Value::as_str) {
            text.push_str(t);
        }
    }
    if text.trim().is_empty() {
        return None;
    }

    let usage = root.get("usage");
    let in_toks = usage
        .and_then(|u| u.get("total_input_tokens").or_else(|| u.get("input_tokens")))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let out_toks = usage
        .and_then(|u| u.get("total_output_tokens").or_else(|| u.get("output_tokens")))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let cached_toks = usage
        .and_then(|u| u.get("cached_tokens").or_else(|| u.get("cache_read_tokens")))
        .and_then(Value::as_u64)
        .unwrap_or(0);

    Some(ModelResponse::ok(
        ModelProviderType::Gemini,
        model_id,
        text,
        thought,
        in_toks,
        out_toks,
        cached_toks,
        latency_ms,
    ))
}
