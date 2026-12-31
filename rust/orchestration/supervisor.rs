use crate::model::{
    ModelProgressEvent, ModelProviderType, ModelRequest, ModelResponse, ProgressKind,
};
use crate::orchestration::extractor::extract_code_changes;
use crate::providers::ModelClient;
use crate::workspace::collect_directory_snapshot;
use std::collections::{BTreeMap, HashMap};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const CIRCUIT_BREAKER_COOLDOWN_SECS: u64 = 90;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeliveryPhase {
    Queued,
    Sending,
    Delivered,
    Acknowledged,
    Streaming,
    SelfHealing,
    Failover,
    Completed,
    Failed,
    Cancelled,
}

impl DeliveryPhase {
    pub fn badge_text(self) -> &'static str {
        match self {
            Self::Queued => "○ QUEUED",
            Self::Sending => "▸ SENDING",
            Self::Delivered => "✓ DELIVERED",
            Self::Acknowledged => "● ACKED",
            Self::Streaming => "● ACTIVE",
            Self::SelfHealing => "↻ HEALING",
            Self::Failover => "⇄ FAILOVER",
            Self::Completed => "✓ DONE",
            Self::Failed => "✕ FAILED",
            Self::Cancelled => "⊘ STOPPED",
        }
    }

    pub fn is_in_flight(self) -> bool {
        matches!(
            self,
            Self::Sending
                | Self::Delivered
                | Self::Acknowledged
                | Self::Streaming
                | Self::SelfHealing
                | Self::Failover
        )
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FailureClass {
    None,
    StartupStall,
    RateLimit,
    TransientTransport,
    TruncatedOutput,
    HeadlessPermissionBlock,
    CliCrash,
    PermanentAuthOrConfig,
    ManualTrigger,
}

#[derive(Debug, Clone)]
pub struct StageFlightSnapshot {
    pub stage_id: String,
    pub stage_name: String,
    pub provider: ModelProviderType,
    pub model_id: String,
    pub phase: DeliveryPhase,
    pub attempt: u32,
    pub max_attempts: u32,
    pub bytes_received: u64,
    pub elapsed_ms: u64,
    pub since_last_heartbeat_ms: u64,
    pub status_detail: String,
    pub active_file: String,
    pub can_manual_self_heal: bool,
}

struct LiveStageTracker {
    snapshot: StageFlightSnapshot,
    started_at: Instant,
    last_heartbeat_at: Instant,
    attempt_cancel: Arc<AtomicBool>,
    manual_heal_requested: Arc<AtomicBool>,
}

/// Shared live monitor connecting the orchestration engine to the GUI's Live Flight Deck.
/// Supports real-time stage delivery telemetry AND 1-click manual `↻ Self-Heal` on any stage.
#[derive(Default)]
pub struct StageFlightController {
    stages: Mutex<Vec<LiveStageTracker>>,
}

impl StageFlightController {
    pub fn new() -> Self {
        Self {
            stages: Mutex::new(Vec::new()),
        }
    }

    pub fn clear(&self) {
        if let Ok(mut guard) = self.stages.lock() {
            guard.clear();
        }
    }

    pub fn snapshots(&self) -> Vec<StageFlightSnapshot> {
        let Ok(guard) = self.stages.lock() else {
            return Vec::new();
        };
        guard
            .iter()
            .map(|t| {
                let mut snap = t.snapshot.clone();
                if snap.phase.is_in_flight() {
                    snap.elapsed_ms = t.started_at.elapsed().as_millis() as u64;
                    snap.since_last_heartbeat_ms = t.last_heartbeat_at.elapsed().as_millis() as u64;
                    snap.can_manual_self_heal = true;
                } else {
                    snap.can_manual_self_heal = false;
                }
                snap
            })
            .collect()
    }

    pub fn trigger_manual_self_heal(&self, stage_id: &str) -> bool {
        let Ok(mut guard) = self.stages.lock() else {
            return false;
        };
        if let Some(tracker) = guard.iter_mut().find(|t| t.snapshot.stage_id == stage_id) {
            if tracker.snapshot.phase.is_in_flight() {
                tracker.manual_heal_requested.store(true, Ordering::Relaxed);
                tracker.attempt_cancel.store(true, Ordering::Relaxed);
                tracker.snapshot.phase = DeliveryPhase::SelfHealing;
                tracker.snapshot.status_detail =
                    "Manual self-heal requested — restarting stage cleanly...".to_string();
                tracker.last_heartbeat_at = Instant::now();
                return true;
            }
        }
        false
    }

    fn register_attempt(
        &self,
        stage_id: &str,
        stage_name: &str,
        provider: ModelProviderType,
        model_id: &str,
        phase: DeliveryPhase,
        attempt: u32,
        max_attempts: u32,
        detail: &str,
    ) -> (Arc<AtomicBool>, Arc<AtomicBool>) {
        let attempt_cancel = Arc::new(AtomicBool::new(false));
        let manual_heal = Arc::new(AtomicBool::new(false));
        let now = Instant::now();

        if let Ok(mut guard) = self.stages.lock() {
            if let Some(existing) = guard.iter_mut().find(|t| t.snapshot.stage_id == stage_id) {
                existing.snapshot.provider = provider;
                existing.snapshot.model_id = model_id.to_string();
                existing.snapshot.phase = phase;
                existing.snapshot.attempt = attempt;
                existing.snapshot.max_attempts = max_attempts;
                existing.snapshot.status_detail = detail.to_string();
                existing.last_heartbeat_at = now;
                existing.attempt_cancel = Arc::clone(&attempt_cancel);
                existing.manual_heal_requested = Arc::clone(&manual_heal);
            } else {
                guard.push(LiveStageTracker {
                    snapshot: StageFlightSnapshot {
                        stage_id: stage_id.to_string(),
                        stage_name: stage_name.to_string(),
                        provider,
                        model_id: model_id.to_string(),
                        phase,
                        attempt,
                        max_attempts,
                        bytes_received: 0,
                        elapsed_ms: 0,
                        since_last_heartbeat_ms: 0,
                        status_detail: detail.to_string(),
                        active_file: String::new(),
                        can_manual_self_heal: true,
                    },
                    started_at: now,
                    last_heartbeat_at: now,
                    attempt_cancel: Arc::clone(&attempt_cancel),
                    manual_heal_requested: Arc::clone(&manual_heal),
                });
            }
        }
        (attempt_cancel, manual_heal)
    }

    fn record_event(&self, stage_id: &str, ev: &ModelProgressEvent) {
        let Ok(mut guard) = self.stages.lock() else {
            return;
        };
        let Some(tracker) = guard.iter_mut().find(|t| t.snapshot.stage_id == stage_id) else {
            return;
        };
        tracker.last_heartbeat_at = Instant::now();
        tracker.snapshot.elapsed_ms = tracker.started_at.elapsed().as_millis() as u64;
        if ev.total_chars > 0 {
            tracker.snapshot.bytes_received = ev.total_chars;
        }
        if !ev.file_path.is_empty() {
            tracker.snapshot.active_file = ev.file_path.clone();
        }
        if !ev.message.is_empty() {
            tracker.snapshot.status_detail = ev.message.clone();
        }
        tracker.snapshot.phase = match ev.kind {
            ProgressKind::Connected => DeliveryPhase::Sending,
            ProgressKind::Delivered => DeliveryPhase::Delivered,
            ProgressKind::Acknowledged => DeliveryPhase::Acknowledged,
            ProgressKind::SelfHealing => DeliveryPhase::SelfHealing,
            ProgressKind::Failover => DeliveryPhase::Failover,
            ProgressKind::Thinking
            | ProgressKind::ReadingFile
            | ProgressKind::Searching
            | ProgressKind::EditingFile
            | ProgressKind::WritingOutput
            | ProgressKind::Heartbeat => DeliveryPhase::Streaming,
        };
    }

    fn finish_stage(&self, stage_id: &str, phase: DeliveryPhase, detail: &str) {
        let Ok(mut guard) = self.stages.lock() else {
            return;
        };
        if let Some(tracker) = guard.iter_mut().find(|t| t.snapshot.stage_id == stage_id) {
            tracker.snapshot.phase = phase;
            tracker.snapshot.elapsed_ms = tracker.started_at.elapsed().as_millis() as u64;
            tracker.snapshot.since_last_heartbeat_ms = 0;
            tracker.snapshot.can_manual_self_heal = false;
            if !detail.is_empty() {
                tracker.snapshot.status_detail = detail.to_string();
            }
        }
    }
}

#[derive(Default)]
struct ProviderHealth {
    consecutive_failures: u32,
    circuit_open_until: Option<Instant>,
}

pub struct SupervisedCallOutcome {
    pub provider_used: ModelProviderType,
    pub model_id_used: String,
    pub response: ModelResponse,
    pub attempts_made: u32,
    pub self_healed: bool,
    pub failed_over: bool,
}

pub struct SelfHealingSupervisor {
    health: Mutex<HashMap<ModelProviderType, ProviderHealth>>,
    pub flight: Arc<StageFlightController>,
}

impl SelfHealingSupervisor {
    pub fn new(flight: Arc<StageFlightController>) -> Self {
        Self {
            health: Mutex::new(HashMap::new()),
            flight,
        }
    }

    fn is_circuit_open(&self, provider: ModelProviderType) -> bool {
        let Ok(guard) = self.health.lock() else {
            return false;
        };
        guard
            .get(&provider)
            .and_then(|h| h.circuit_open_until)
            .map(|until| Instant::now() < until)
            .unwrap_or(false)
    }

    fn record_success(&self, provider: ModelProviderType) {
        if let Ok(mut guard) = self.health.lock() {
            let entry = guard.entry(provider).or_default();
            entry.consecutive_failures = 0;
            entry.circuit_open_until = None;
        }
    }

    fn record_failure(&self, provider: ModelProviderType, permanent: bool) {
        if let Ok(mut guard) = self.health.lock() {
            let entry = guard.entry(provider).or_default();
            entry.consecutive_failures += 1;
            if permanent || entry.consecutive_failures >= 2 {
                entry.circuit_open_until =
                    Some(Instant::now() + Duration::from_secs(CIRCUIT_BREAKER_COOLDOWN_SECS));
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn execute_stage(
        &self,
        stage_id: &str,
        stage_name: &str,
        preferred_provider: ModelProviderType,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        excluded_providers: &[ModelProviderType],
        require_complete_code_fences: bool,
        base_request: &ModelRequest,
        on_progress: &dyn Fn(ModelProviderType, &ModelProgressEvent),
        global_cancel: &AtomicBool,
    ) -> SupervisedCallOutcome {
        let max_attempts = 3u32;
        let mut current_provider =
            self.pick_initial_provider(preferred_provider, clients, excluded_providers);

        let Some(initial_prov) = current_provider else {
            let msg = if !excluded_providers.is_empty() {
                "No independent enabled model provider available (Coder cannot review its own output). Enable a second model in Configure Models."
            } else {
                "No enabled AI model provider available. Configure Claude, ChatGPT, or Gemini first."
            };
            self.flight
                .finish_stage(stage_id, DeliveryPhase::Failed, msg);
            return SupervisedCallOutcome {
                provider_used: preferred_provider,
                model_id_used: String::new(),
                response: ModelResponse::error(preferred_provider, "", msg, 0),
                attempts_made: 0,
                self_healed: false,
                failed_over: false,
            };
        };

        current_provider = Some(initial_prov);
        let mut current_request = base_request.clone();
        let mut self_healed = false;
        let mut failed_over = initial_prov != preferred_provider;
        let mut last_resp = ModelResponse::error(initial_prov, "", "Stage did not execute", 0);
        let mut tried_providers = Vec::new();

        for attempt in 1..=max_attempts {
            if global_cancel.load(Ordering::Relaxed) {
                self.flight
                    .finish_stage(stage_id, DeliveryPhase::Cancelled, "Cancelled by user");
                return SupervisedCallOutcome {
                    provider_used: current_provider.unwrap_or(preferred_provider),
                    model_id_used: String::new(),
                    response: ModelResponse::error(
                        current_provider.unwrap_or(preferred_provider),
                        "",
                        "Cancelled by user",
                        0,
                    ),
                    attempts_made: attempt - 1,
                    self_healed,
                    failed_over,
                };
            }

            let prov = current_provider.unwrap_or(initial_prov);
            let Some(client) = clients.get(&prov) else {
                break;
            };
            if !tried_providers.contains(&prov) {
                tried_providers.push(prov);
            }

            let init_phase = if attempt == 1 && !failed_over {
                DeliveryPhase::Sending
            } else if failed_over && attempt > 1 {
                DeliveryPhase::Failover
            } else {
                DeliveryPhase::SelfHealing
            };
            let detail = match init_phase {
                DeliveryPhase::Sending => format!("Dispatching request to {}...", prov.short_name()),
                DeliveryPhase::SelfHealing => format!(
                    "Self-healing retry ({attempt}/{max_attempts}) on {}...",
                    prov.short_name()
                ),
                DeliveryPhase::Failover => format!(
                    "Automatic failover ({attempt}/{max_attempts}) -> {}...",
                    prov.short_name()
                ),
                _ => String::new(),
            };

            let (attempt_cancel, manual_heal) = self.flight.register_attempt(
                stage_id,
                stage_name,
                prov,
                &client.model_id(),
                init_phase,
                attempt,
                max_attempts,
                &detail,
            );

            // Bridge global_cancel + manual_heal into a combined pollable flag during progress callbacks
            let flight_ref = Arc::clone(&self.flight);
            let sid_owned = stage_id.to_string();
            let combined_cancel = Arc::clone(&attempt_cancel);

            let mut progress_cb = |ev: ModelProgressEvent| {
                if global_cancel.load(Ordering::Relaxed) {
                    combined_cancel.store(true, Ordering::Relaxed);
                }
                flight_ref.record_event(&sid_owned, &ev);
                on_progress(prov, &ev);
            };

            // Also run a lightweight watcher if global_cancel fires while HTTP/CLI blocks
            let global_already_cancelled = global_cancel.load(Ordering::Relaxed);
            if global_already_cancelled {
                attempt_cancel.store(true, Ordering::Relaxed);
            }

            let mut resp = client.generate(&current_request, &mut progress_cb, &attempt_cancel);

            if global_cancel.load(Ordering::Relaxed) {
                self.flight
                    .finish_stage(stage_id, DeliveryPhase::Cancelled, "Cancelled by user");
                return SupervisedCallOutcome {
                    provider_used: prov,
                    model_id_used: client.model_id(),
                    response: ModelResponse::error(prov, client.model_id(), "Cancelled by user", resp.latency_ms),
                    attempts_made: attempt,
                    self_healed,
                    failed_over,
                };
            }

            // Check for unclosed code fences when running Coder/Finalizer stages
            if resp.success && require_complete_code_fences {
                let ext = extract_code_changes(&resp.content);
                if !ext.unclosed_files.is_empty() {
                    resp.success = false;
                    resp.truncated = true;
                    resp.error_message = format!(
                        "Model output truncated inside unclosed code fence for: {}",
                        ext.unclosed_files.join(", ")
                    );
                }
            }

            if resp.success && !resp.content.trim().is_empty() {
                self.record_success(prov);
                self.flight.finish_stage(
                    stage_id,
                    DeliveryPhase::Completed,
                    &format!("Completed via {} ({:.1}s)", prov.short_name(), resp.latency_ms as f64 / 1000.0),
                );
                return SupervisedCallOutcome {
                    provider_used: prov,
                    model_id_used: resp.model_id.clone(),
                    response: resp,
                    attempts_made: attempt,
                    self_healed,
                    failed_over,
                };
            }

            if resp.success && resp.content.trim().is_empty() {
                resp.success = false;
                resp.error_message = format!("{} returned an empty response.", prov.short_name());
            }

            let manual_triggered = manual_heal.load(Ordering::Relaxed);
            let failure_class = if manual_triggered {
                FailureClass::ManualTrigger
            } else {
                classify_failure(&resp)
            };
            let is_perm = failure_class == FailureClass::PermanentAuthOrConfig;
            self.record_failure(prov, is_perm);
            last_resp = resp;

            if attempt == max_attempts {
                break;
            }

            // Decide whether to retry same provider with adapted self-healed request OR fail over to a healthy peer
            let retry_same_provider = !is_perm
                && attempt == 1
                && matches!(
                    failure_class,
                    FailureClass::StartupStall
                        | FailureClass::TransientTransport
                        | FailureClass::RateLimit
                        | FailureClass::TruncatedOutput
                        | FailureClass::HeadlessPermissionBlock
                        | FailureClass::ManualTrigger
                        | FailureClass::CliCrash
                );

            if retry_same_provider {
                self_healed = true;
                current_request = build_compact_self_healed_request(
                    &current_request,
                    failure_class,
                    client.is_cli_client(),
                );
                let heal_ev = ModelProgressEvent::status(
                    ProgressKind::SelfHealing,
                    format!(
                        "Self-healing {} ({:?}) — adapting request & retrying...",
                        prov.short_name(),
                        failure_class
                    ),
                    "",
                    0,
                );
                self.flight.record_event(stage_id, &heal_ev);
                on_progress(prov, &heal_ev);
                sleep_interruptible(
                    if failure_class == FailureClass::RateLimit {
                        1100
                    } else {
                        350
                    },
                    global_cancel,
                );
                continue;
            }

            // Otherwise fail over to an eligible healthy peer provider
            if let Some(peer) =
                self.pick_failover_peer(clients, excluded_providers, &tried_providers)
            {
                self_healed = true;
                failed_over = true;
                current_provider = Some(peer);
                let peer_is_cli = clients.get(&peer).map(|c| c.is_cli_client()).unwrap_or(false);
                current_request =
                    build_compact_self_healed_request(base_request, failure_class, peer_is_cli);
                let fo_ev = ModelProgressEvent::status(
                    ProgressKind::Failover,
                    format!(
                        "{} unavailable ({}) — failing over to {}...",
                        prov.short_name(),
                        truncate_short(&last_resp.error_message, 72),
                        peer.short_name()
                    ),
                    "",
                    0,
                );
                self.flight.record_event(stage_id, &fo_ev);
                on_progress(peer, &fo_ev);
                sleep_interruptible(250, global_cancel);
            } else {
                break;
            }
        }

        let final_prov = current_provider.unwrap_or(preferred_provider);
        self.flight.finish_stage(
            stage_id,
            DeliveryPhase::Failed,
            &truncate_short(&last_resp.error_message, 110),
        );
        SupervisedCallOutcome {
            provider_used: final_prov,
            model_id_used: last_resp.model_id.clone(),
            response: last_resp,
            attempts_made: max_attempts,
            self_healed,
            failed_over,
        }
    }

    fn pick_initial_provider(
        &self,
        preferred: ModelProviderType,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        excluded: &[ModelProviderType],
    ) -> Option<ModelProviderType> {
        if !excluded.contains(&preferred)
            && clients.contains_key(&preferred)
            && !self.is_circuit_open(preferred)
        {
            return Some(preferred);
        }
        // Try healthy non-excluded peer first
        for (&prov, _) in clients {
            if !excluded.contains(&prov) && !self.is_circuit_open(prov) {
                return Some(prov);
            }
        }
        // Even if circuit was open, try preferred or any non-excluded provider rather than failing cold
        if !excluded.contains(&preferred) && clients.contains_key(&preferred) {
            return Some(preferred);
        }
        clients
            .keys()
            .copied()
            .find(|p| !excluded.contains(p))
    }

    fn pick_failover_peer(
        &self,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        excluded: &[ModelProviderType],
        already_tried: &[ModelProviderType],
    ) -> Option<ModelProviderType> {
        for (&prov, _) in clients {
            if !excluded.contains(&prov)
                && !already_tried.contains(&prov)
                && !self.is_circuit_open(prov)
            {
                return Some(prov);
            }
        }
        for (&prov, _) in clients {
            if !excluded.contains(&prov) && !already_tried.contains(&prov) {
                return Some(prov);
            }
        }
        None
    }
}

pub fn classify_failure(resp: &ModelResponse) -> FailureClass {
    if resp.truncated || resp.stop_reason == "max_tokens" {
        return FailureClass::TruncatedOutput;
    }
    let lower = resp.error_message.to_ascii_lowercase();
    if lower.contains("permission")
        || lower.contains("waiting for approval")
        || lower.contains("tool execution denied")
        || lower.contains("requires user confirmation")
        || lower.contains("denied by sandbox")
        || (lower.contains("command") && lower.contains("abort"))
    {
        return FailureClass::HeadlessPermissionBlock;
    }
    if lower.contains("401")
        || lower.contains("invalid x-api-key")
        || lower.contains("invalid api key")
        || lower.contains("api_key_invalid")
        || lower.contains("not installed")
        || lower.contains("sign in required")
        || lower.contains("not logged in")
    {
        return FailureClass::PermanentAuthOrConfig;
    }
    if lower.contains("429") || lower.contains("rate limit") || lower.contains("quota") {
        return FailureClass::RateLimit;
    }
    if lower.contains("startup")
        || lower.contains("acknowledg")
        || lower.contains("no output within")
        || lower.contains("timed out")
        || lower.contains("stall")
    {
        return FailureClass::StartupStall;
    }
    if lower.contains("500")
        || lower.contains("502")
        || lower.contains("503")
        || lower.contains("504")
        || lower.contains("529")
        || lower.contains("overloaded")
        || lower.contains("connection")
        || lower.contains("transport")
        || lower.contains("reset")
    {
        return FailureClass::TransientTransport;
    }
    FailureClass::CliCrash
}

pub fn build_compact_self_healed_request(
    req: &ModelRequest,
    failure: FailureClass,
    is_cli: bool,
) -> ModelRequest {
    let mut healed = req.clone();

    // Trim long conversation history on self-heal so stalled CLIs or tight context windows recover fast
    if healed.history.len() > 4 {
        let keep_from = healed.history.len() - 4;
        healed.history = healed.history[keep_from..].to_vec();
    }

    match failure {
        FailureClass::TruncatedOutput => {
            healed.max_output_tokens = (healed.max_output_tokens.saturating_mul(3) / 2).clamp(24_576, 49_152);
            healed.system_prompt.push_str(
                "\n\nSELF-HEAL RECOVERY: Your previous output hit the token limit before closing a code fence. \
                 Keep prose explanations brief and prioritize emitting complete, closed `### FILE:` code blocks.",
            );
        }
        FailureClass::HeadlessPermissionBlock => {
            healed.system_prompt = format!(
                "CRITICAL HEADLESS SANDBOX RECOVERY:\n\
                 Your previous invocation aborted on a restricted shell/terminal command permission check (`run_command` / `Bash`). \
                 Do NOT invoke any shell or terminal execution tools (`run_command`, `Bash`, `exec`). \
                 Rely strictly on read-only file inspection tools or the inline workspace context provided below.\n\n{}",
                healed.system_prompt
            );
            embed_inline_workspace_snapshot_if_missing(&mut healed);
        }
        FailureClass::StartupStall | FailureClass::ManualTrigger | FailureClass::CliCrash if is_cli => {
            healed.timeout_seconds = healed.timeout_seconds.max(360);
            embed_inline_workspace_snapshot_if_missing(&mut healed);
        }
        _ => {}
    }

    healed
}

fn embed_inline_workspace_snapshot_if_missing(req: &mut ModelRequest) {
    if !req.shared_cacheable_context.contains("## ATTACHED WORKSPACE")
        && !req.working_directory.trim().is_empty()
    {
        let ws_path = Path::new(req.working_directory.trim());
        if ws_path.is_dir() {
            let (atts, _) = collect_directory_snapshot(ws_path, 14, 48_000);
            if !atts.is_empty() {
                let mut block = String::from("\n## INLINE WORKSPACE SNAPSHOT (SELF-HEAL RECOVERY)\n\n");
                for a in atts {
                    block.push_str(&a.format_for_prompt());
                }
                req.shared_cacheable_context.push_str(&block);
            }
        }
    }
}

fn sleep_interruptible(ms: u64, cancel: &AtomicBool) {
    let mut waited = 0u64;
    while waited < ms {
        if cancel.load(Ordering::Relaxed) {
            return;
        }
        let step = 40.min(ms - waited);
        std::thread::sleep(Duration::from_millis(step));
        waited += step;
    }
}

fn truncate_short(s: &str, max_chars: usize) -> String {
    let line = s.lines().next().unwrap_or(s).trim();
    if line.chars().count() <= max_chars {
        line.to_string()
    } else {
        line.chars().take(max_chars.saturating_sub(1)).collect::<String>() + "…"
    }
}
