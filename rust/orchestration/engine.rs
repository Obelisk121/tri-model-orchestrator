use crate::model::{
    AgentSkillConfig, ChatMessage, ContextAttachment, ModelProgressEvent, ModelProviderType,
    ModelRequest, ModelResponse, OrchestrationMode, OrchestrationResult, ProposedFileChange,
    RoleAssignment, StageResult, StageStatus,
};
use crate::orchestration::extractor::extract_code_changes;
use crate::orchestration::prompts::{
    approved_coder_pass_prompt, architect_user_prompt, build_shared_context_prefix,
    coder_user_prompt, compose_system_prompt, council_blind_critique_prompt, council_chair_prompt,
    deep_audit_chair_prompt, deep_audit_lens_prompt, finalizer_user_prompt,
    iterative_refine_user_prompt, reviewer_user_prompt,
};
use crate::orchestration::supervisor::{SelfHealingSupervisor, StageFlightController};
use crate::orchestration::verdict::parse_review_verdict;
use crate::orchestration::verifier::run_workspace_verification_command;
use crate::providers::ModelClient;
use std::collections::BTreeMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

#[derive(Debug, Clone)]
pub enum ApprovalDecision {
    Approve { coder_note: String },
    Decline,
}

#[derive(Debug, Clone)]
pub struct OrchestrationRunConfig {
    pub mode: OrchestrationMode,
    pub roles: RoleAssignment,
    pub skills: AgentSkillConfig,
    pub max_review_rounds: u32,
    pub council_cross_critique: bool,
    pub timeout_seconds: u64,
    pub max_output_tokens: u32,
    pub custom_system_instructions: String,
    pub verification_test_command: String,
    pub max_run_cost_usd: f64,
    pub workspace_root: String,
    pub coder_working_directory: String,
    pub authorized_directories: Vec<String>,
    pub pause_for_approval_before_coder: bool,
}

impl Default for OrchestrationRunConfig {
    fn default() -> Self {
        Self {
            mode: OrchestrationMode::Pipeline,
            roles: RoleAssignment::default(),
            skills: AgentSkillConfig::default(),
            max_review_rounds: 2,
            council_cross_critique: true,
            timeout_seconds: 300,
            max_output_tokens: 24_576,
            custom_system_instructions: String::new(),
            verification_test_command: String::new(),
            max_run_cost_usd: 0.0,
            workspace_root: String::new(),
            coder_working_directory: String::new(),
            authorized_directories: Vec::new(),
            pause_for_approval_before_coder: false,
        }
    }
}

pub struct OrchestrationCallbacks<'a> {
    pub on_stage_started: &'a (dyn Fn(&StageResult) + Send + Sync),
    pub on_stage_progress: &'a (dyn Fn(&str, ModelProviderType, &ModelProgressEvent) + Send + Sync),
    pub on_stage_completed: &'a (dyn Fn(&StageResult) + Send + Sync),
    pub approval_gate: Option<&'a (dyn Fn(&StageResult) -> ApprovalDecision + Send + Sync)>,
}

pub struct OrchestrationEngine {
    pub supervisor: Arc<SelfHealingSupervisor>,
}

impl OrchestrationEngine {
    pub fn new(flight: Arc<StageFlightController>) -> Self {
        Self {
            supervisor: Arc::new(SelfHealingSupervisor::new(flight)),
        }
    }

    pub fn execute(
        &self,
        user_prompt: &str,
        attachments: &[ContextAttachment],
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        self.supervisor.flight.clear();
        let started = Instant::now();

        if clients.is_empty() {
            return OrchestrationResult {
                mode: cfg.mode,
                success: false,
                error_summary:
                    "No AI models are enabled. Open Configure Models to enable Claude, ChatGPT, or Gemini."
                        .to_string(),
                ..OrchestrationResult::default()
            };
        }

        let shared_ctx = build_shared_context_prefix(&cfg.workspace_root, attachments);

        let mut result = match cfg.mode {
            OrchestrationMode::Pipeline => {
                self.run_pipeline(user_prompt, &shared_ctx, history, cfg, clients, cb, cancel)
            }
            OrchestrationMode::IterativeLoop => {
                self.run_iterative_loop(user_prompt, &shared_ctx, history, cfg, clients, cb, cancel)
            }
            OrchestrationMode::ParallelCouncil => {
                self.run_parallel_council(user_prompt, &shared_ctx, history, cfg, clients, cb, cancel)
            }
            OrchestrationMode::DeepAnalysis => {
                self.run_deep_analysis(user_prompt, &shared_ctx, history, cfg, clients, cb, cancel)
            }
            OrchestrationMode::SideBySide => {
                self.run_side_by_side(user_prompt, &shared_ctx, history, cfg, clients, cb, cancel)
            }
        };

        result.mode = cfg.mode;
        result.cancelled = cancel.load(Ordering::Relaxed);
        result.total_latency_ms = started.elapsed().as_millis() as u64;
        recompute_aggregates(&mut result);
        result
    }

    /// Executes an interactive post-run or worktree Coder pass on user-approved output.
    #[allow(clippy::too_many_arguments)]
    pub fn execute_approved_coder_pass(
        &self,
        original_task: &str,
        approved_output: &str,
        coder_note: &str,
        attachments: &[ContextAttachment],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        self.supervisor.flight.clear();
        let started = Instant::now();
        let target_dir = if !cfg.coder_working_directory.trim().is_empty() {
            cfg.coder_working_directory.trim().to_string()
        } else {
            cfg.workspace_root.trim().to_string()
        };
        let shared_ctx = build_shared_context_prefix(&target_dir, attachments);
        let sys = compose_system_prompt(
            "You are the Lead Implementation Engineer executing a user-approved specification.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let usr = approved_coder_pass_prompt(original_task, approved_output, coder_note);

        let stage = self.invoke_single_stage(
            "approved-coder",
            "Approved Coder Implementation",
            "Lead Coder (Approved Output -> Code)",
            cfg.roles.coder,
            &[],
            true,
            ModelRequest {
                system_prompt: sys,
                user_prompt: usr,
                shared_cacheable_context: shared_ctx,
                history: Vec::new(),
                max_output_tokens: cfg.max_output_tokens.max(24_576),
                timeout_seconds: cfg.timeout_seconds,
                working_directory: target_dir,
                authorized_directories: cfg.authorized_directories.clone(),
                // Extract & apply deterministically through StudioWorkspaceService so Undo & protected-path checks always run
                allow_direct_workspace_edits: false,
            },
            clients,
            cb,
            cancel,
        );

        let extraction = extract_code_changes(&stage.response.content);
        let ok = stage.response.success && !cancel.load(Ordering::Relaxed);
        let err = if ok {
            String::new()
        } else {
            stage.response.error_message.clone()
        };

        let mut res = OrchestrationResult {
            mode: cfg.mode,
            success: ok,
            cancelled: cancel.load(Ordering::Relaxed),
            final_markdown: stage.response.content.clone(),
            stages: vec![stage],
            proposed_changes: extraction.changes,
            total_latency_ms: started.elapsed().as_millis() as u64,
            error_summary: err,
            ..OrchestrationResult::default()
        };
        recompute_aggregates(&mut res);
        res
    }

    #[allow(clippy::too_many_arguments)]
    fn run_pipeline(
        &self,
        user_prompt: &str,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        let mut stages = Vec::new();

        // Stage 1: Architect (strictly read-only)
        let arch_sys = compose_system_prompt(
            "You are Stage 1 (Principal Software Architect). Design a precise, verifiable implementation plan.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            false,
            false,
        );
        let s1 = self.invoke_single_stage(
            "pipeline-1-architect",
            "Stage 1 · Architecture & Plan",
            "Architect (Read-Only Blueprint)",
            cfg.roles.architect,
            &[],
            false,
            self.make_readonly_request(
                arch_sys,
                architect_user_prompt(user_prompt),
                shared_ctx,
                history,
                cfg,
            ),
            clients,
            cb,
            cancel,
        );
        let mut blueprint = s1.response.content.clone();
        let s1_ok = s1.response.success;
        stages.push(s1);

        if !s1_ok || cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }
        if self.exceeded_budget(&stages, cfg.max_run_cost_usd) {
            return build_budget_stopped_result(stages, cfg.max_run_cost_usd);
        }

        // Optional mid-pipeline interactive user approval gate before Coder executes
        if cfg.pause_for_approval_before_coder {
            if let Some(gate) = cb.approval_gate {
                match gate(&stages[0]) {
                    ApprovalDecision::Approve { coder_note } => {
                        if !coder_note.trim().is_empty() {
                            blueprint.push_str(&format!(
                                "\n\n## USER APPROVAL DIRECTIVES\n{}",
                                coder_note.trim()
                            ));
                        }
                    }
                    ApprovalDecision::Decline => {
                        return OrchestrationResult {
                            success: true,
                            final_markdown: format!(
                                "### Stage 1 Blueprint (Coder Paused by User)\n\n{blueprint}"
                            ),
                            stages,
                            ..OrchestrationResult::default()
                        };
                    }
                }
            }
        }

        // Stage 2: Coder
        let coder_sys = compose_system_prompt(
            "You are Stage 2 (Lead Implementation Coder). Turn the blueprint into complete, production-ready code.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let coder_dir = effective_coder_dir(cfg);
        let s2 = self.invoke_single_stage(
            "pipeline-2-coder",
            "Stage 2 · Implementation",
            "Coder (Full File Emission)",
            cfg.roles.coder,
            &[],
            true,
            ModelRequest {
                system_prompt: coder_sys,
                user_prompt: coder_user_prompt(user_prompt, Some(&blueprint)),
                shared_cacheable_context: shared_ctx.to_string(),
                history: Vec::new(),
                max_output_tokens: cfg.max_output_tokens.max(24_576),
                timeout_seconds: cfg.timeout_seconds,
                working_directory: coder_dir.clone(),
                authorized_directories: cfg.authorized_directories.clone(),
                allow_direct_workspace_edits: false,
            },
            clients,
            cb,
            cancel,
        );
        let coder_provider_used = s2.provider;
        let coder_output = s2.response.content.clone();
        let s2_ok = s2.response.success;
        stages.push(s2);

        if !s2_ok || cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        // Optional automated workspace test verification command
        let test_md = self.maybe_run_verification_tests(&coder_dir, cfg, cancel);

        // Stage 3: Independent Reviewer (Coder is EXCLUDED from fallback so Coder never reviews itself!)
        let rev_sys = compose_system_prompt(
            "You are Stage 3 (Independent Adversarial Code Reviewer). Audit the implementation independently.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            false,
            true,
        );
        let mut s3 = self.invoke_single_stage(
            "pipeline-3-reviewer",
            "Stage 3 · Independent Review",
            "Independent Reviewer (Read-Only Audit)",
            cfg.roles.reviewer,
            &[coder_provider_used],
            false,
            self.make_readonly_request(
                rev_sys,
                reviewer_user_prompt(
                    user_prompt,
                    Some(&blueprint),
                    &coder_output,
                    test_md.as_deref(),
                    1,
                ),
                shared_ctx,
                &[],
                cfg,
            ),
            clients,
            cb,
            cancel,
        );

        let verdict = if s3.response.success {
            let v = parse_review_verdict(&s3.response.content);
            s3.verdict = v.summary_tag.clone();
            v
        } else {
            s3.verdict = "NOT_REVIEWED".to_string();
            crate::orchestration::verdict::ReviewVerdict {
                approved: false,
                explicit_verdict: false,
                blocking_findings: 0,
                summary_tag: "NOT_REVIEWED".to_string(),
            }
        };
        let review_text = if s3.response.success {
            s3.response.content.clone()
        } else {
            format!(
                "Independent review could not complete: {}",
                s3.response.error_message
            )
        };
        stages.push(s3);

        if cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        // Stage 4: Finalizer / Synthesizer
        let fin_sys = compose_system_prompt(
            "You are Stage 4 (Principal Finalizer). Integrate verified review fixes and present the final engineering deliverable.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let s4 = self.invoke_single_stage(
            "pipeline-4-finalizer",
            "Stage 4 · Final Synthesis",
            "Finalizer (Verified Deliverable)",
            cfg.roles.synthesizer,
            &[],
            true,
            self.make_readonly_request(
                fin_sys,
                finalizer_user_prompt(
                    user_prompt,
                    &blueprint,
                    &coder_output,
                    &review_text,
                    verdict.approved,
                    test_md.as_deref(),
                ),
                shared_ctx,
                &[],
                cfg,
            ),
            clients,
            cb,
            cancel,
        );

        let mut final_md = if s4.response.success {
            s4.response.content.clone()
        } else {
            coder_output.clone()
        };
        if !verdict.approved {
            final_md = format!(
                "> **Review Status:** `{}` — Independent review requested revisions or was unavailable. Inspect the Timeline & Diff carefully before applying.\n\n{}",
                verdict.summary_tag, final_md
            );
        }
        stages.push(s4);

        let proposed = extract_latest_proposed_changes(&stages, &coder_output);
        OrchestrationResult {
            success: true,
            final_markdown: final_md,
            stages,
            proposed_changes: proposed,
            ..OrchestrationResult::default()
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn run_iterative_loop(
        &self,
        user_prompt: &str,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        let mut stages = Vec::new();
        let coder_dir = effective_coder_dir(cfg);

        // Initial Coder implementation
        let coder_sys = compose_system_prompt(
            "You are the Lead Implementation Coder in an Iterative Consensus Review Loop.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let init_stage = self.invoke_single_stage(
            "loop-0-coder",
            "Round 0 · Initial Implementation",
            "Coder",
            cfg.roles.coder,
            &[],
            true,
            ModelRequest {
                system_prompt: coder_sys.clone(),
                user_prompt: coder_user_prompt(user_prompt, None),
                shared_cacheable_context: shared_ctx.to_string(),
                history: history.to_vec(),
                max_output_tokens: cfg.max_output_tokens.max(24_576),
                timeout_seconds: cfg.timeout_seconds,
                working_directory: coder_dir.clone(),
                authorized_directories: cfg.authorized_directories.clone(),
                allow_direct_workspace_edits: false,
            },
            clients,
            cb,
            cancel,
        );

        let coder_prov = init_stage.provider;
        let mut current_code = init_stage.response.content.clone();
        let ok = init_stage.response.success;
        stages.push(init_stage);

        if !ok || cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        // Independent reviewers strictly exclude `coder_prov`
        let independent_reviewers: Vec<ModelProviderType> = clients
            .keys()
            .copied()
            .filter(|p| *p != coder_prov)
            .collect();

        if independent_reviewers.is_empty() {
            let banner = "> **Review Status: NOT FULLY REVIEWED** — Only the Coder model is currently enabled, and a model is not permitted to approve its own code. Enable at least one independent reviewer in Configure Models.\n\n";
            let proposed = extract_code_changes(&current_code).changes;
            return OrchestrationResult {
                success: true,
                final_markdown: format!("{banner}{current_code}"),
                stages,
                proposed_changes: proposed,
                ..OrchestrationResult::default()
            };
        }

        let max_rounds = cfg.max_review_rounds.clamp(1, 5);
        let mut consensus_approved = false;
        let mut unreviewed_final_fix = false;

        for round in 1..=max_rounds {
            if cancel.load(Ordering::Relaxed)
                || self.exceeded_budget(&stages, cfg.max_run_cost_usd)
            {
                break;
            }

            let test_md = self.maybe_run_verification_tests(&coder_dir, cfg, cancel);
            let rev_sys = compose_system_prompt(
                "You are an Independent Adversarial Reviewer in an Iterative Review Loop.",
                &cfg.skills,
                &cfg.custom_system_instructions,
                false,
                true,
            );
            let rev_usr = reviewer_user_prompt(
                user_prompt,
                None,
                &current_code,
                test_md.as_deref(),
                round,
            );

            // Run all independent reviewers in parallel
            let round_reviews: Vec<StageResult> = std::thread::scope(|s| {
                let mut handles = Vec::new();
                for &rev_prov in &independent_reviewers {
                    let sid = format!("loop-{round}-rev-{}", rev_prov.short_name().to_ascii_lowercase());
                    let sname = format!("Round {round} · Review ({})", rev_prov.short_name());
                    let req = self.make_readonly_request(
                        rev_sys.clone(),
                        rev_usr.clone(),
                        shared_ctx,
                        &[],
                        cfg,
                    );
                    let excluded = vec![coder_prov];
                    handles.push(s.spawn(move || {
                        let mut st = self.invoke_single_stage(
                            &sid,
                            &sname,
                            "Independent Reviewer",
                            rev_prov,
                            &excluded,
                            false,
                            req,
                            clients,
                            cb,
                            cancel,
                        );
                        if st.response.success {
                            let v = parse_review_verdict(&st.response.content);
                            st.verdict = v.summary_tag;
                        } else {
                            st.verdict = "FAILED".to_string();
                        }
                        st
                    }));
                }
                handles
                    .into_iter()
                    .filter_map(|h| h.join().ok())
                    .collect()
            });

            // Strict consensus: EVERY independent reviewer must succeed AND explicitly APPROVE, plus tests (if run) must pass
            let mut all_explicitly_approved = !round_reviews.is_empty();
            let mut feedback_pairs = Vec::new();

            for st in round_reviews {
                let approved_this = st.response.success && st.verdict == "APPROVE";
                if !approved_this {
                    all_explicitly_approved = false;
                }
                if st.response.success {
                    feedback_pairs.push((st.provider, st.response.content.clone()));
                }
                stages.push(st);
            }

            if feedback_pairs.is_empty() {
                // Every independent reviewer failed! Never claim approval.
                consensus_approved = false;
                break;
            }

            if all_explicitly_approved {
                consensus_approved = true;
                unreviewed_final_fix = false;
                break;
            }

            // Refine code with Coder
            let refine_stage = self.invoke_single_stage(
                &format!("loop-{round}-refine"),
                &format!("Round {round} · Coder Refinement"),
                "Coder Refinement",
                coder_prov,
                &[],
                true,
                ModelRequest {
                    system_prompt: coder_sys.clone(),
                    user_prompt: iterative_refine_user_prompt(
                        user_prompt,
                        &current_code,
                        &feedback_pairs,
                        test_md.as_deref(),
                        round,
                    ),
                    shared_cacheable_context: shared_ctx.to_string(),
                    history: Vec::new(),
                    max_output_tokens: cfg.max_output_tokens.max(24_576),
                    timeout_seconds: cfg.timeout_seconds,
                    working_directory: coder_dir.clone(),
                    authorized_directories: cfg.authorized_directories.clone(),
                    allow_direct_workspace_edits: false,
                },
                clients,
                cb,
                cancel,
            );
            if refine_stage.response.success {
                current_code = refine_stage.response.content.clone();
                unreviewed_final_fix = true;
            }
            let refine_ok = refine_stage.response.success;
            stages.push(refine_stage);
            if !refine_ok {
                break;
            }
        }

        // If the final round produced a refinement, run one quick final independent verification check
        // so the last fix is never returned unverified!
        if !consensus_approved
            && unreviewed_final_fix
            && !cancel.load(Ordering::Relaxed)
            && !self.exceeded_budget(&stages, cfg.max_run_cost_usd)
        {
            let test_md = self.maybe_run_verification_tests(&coder_dir, cfg, cancel);
            let rev_sys = compose_system_prompt(
                "You are performing the Final Independent Verification Check on the refined implementation.",
                &cfg.skills,
                &cfg.custom_system_instructions,
                false,
                true,
            );
            let rev_usr = reviewer_user_prompt(
                user_prompt,
                None,
                &current_code,
                test_md.as_deref(),
                max_rounds + 1,
            );
            let excluded = vec![coder_prov];
            let final_checks: Vec<StageResult> = std::thread::scope(|s| {
                let mut handles = Vec::new();
                for &rev_prov in &independent_reviewers {
                    let sid = format!(
                        "loop-final-verify-{}",
                        rev_prov.short_name().to_ascii_lowercase()
                    );
                    let sname = format!("Final Verification ({})", rev_prov.short_name());
                    let req = self.make_readonly_request(
                        rev_sys.clone(),
                        rev_usr.clone(),
                        shared_ctx,
                        &[],
                        cfg,
                    );
                    let excl = excluded.clone();
                    handles.push(s.spawn(move || {
                        let mut st = self.invoke_single_stage(
                            &sid,
                            &sname,
                            "Final Independent Verification",
                            rev_prov,
                            &excl,
                            false,
                            req,
                            clients,
                            cb,
                            cancel,
                        );
                        if st.response.success {
                            st.verdict = parse_review_verdict(&st.response.content).summary_tag;
                        } else {
                            st.verdict = "FAILED".to_string();
                        }
                        st
                    }));
                }
                handles
                    .into_iter()
                    .filter_map(|h| h.join().ok())
                    .collect()
            });

            let all_ok = !final_checks.is_empty()
                && final_checks
                    .iter()
                    .all(|st| st.response.success && st.verdict == "APPROVE");
            for st in final_checks {
                stages.push(st);
            }
            consensus_approved = all_ok;
        }

        let status_banner = if consensus_approved {
            format!(
                "> **Review Consensus: APPROVED** — Unanimously verified by {} independent model(s).\n\n",
                independent_reviewers.len()
            )
        } else {
            "> **Review Consensus: NOT FULLY REVIEWED / REVISIONS REMAINING** — Independent consensus approval was not reached within the configured rounds. Review Timeline findings before applying.\n\n".to_string()
        };

        let proposed = extract_code_changes(&current_code).changes;
        OrchestrationResult {
            success: true,
            final_markdown: format!("{status_banner}{current_code}"),
            stages,
            proposed_changes: proposed,
            ..OrchestrationResult::default()
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn run_parallel_council(
        &self,
        user_prompt: &str,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        let mut stages = Vec::new();
        let active_providers: Vec<ModelProviderType> = clients.keys().copied().collect();

        // Round 1: Parallel independent analysis
        let member_sys = compose_system_prompt(
            "You are an independent member of a Multi-Model Engineering Council. Provide your deepest, well-verified technical solution.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let round1: Vec<StageResult> = std::thread::scope(|s| {
            let mut handles = Vec::new();
            for &prov in &active_providers {
                let sid = format!("council-1-{}", prov.short_name().to_ascii_lowercase());
                let sname = format!("Council · {} Proposal", prov.short_name());
                let req = self.make_readonly_request(
                    member_sys.clone(),
                    user_prompt.to_string(),
                    shared_ctx,
                    history,
                    cfg,
                );
                handles.push(s.spawn(move || {
                    self.invoke_single_stage(
                        &sid,
                        &sname,
                        "Council Member (Independent)",
                        prov,
                        &[],
                        false,
                        req,
                        clients,
                        cb,
                        cancel,
                    )
                }));
            }
            handles
                .into_iter()
                .filter_map(|h| h.join().ok())
                .collect()
        });

        let mut proposals = Vec::new();
        for st in round1 {
            if st.response.success {
                proposals.push((st.provider, st.response.content.clone()));
            }
            stages.push(st);
        }

        if proposals.is_empty() || cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        // Round 2: Optional Blind Cross-Critique (`Proposal A`, `Proposal B`, `Proposal C`)
        let mut critiques = Vec::new();
        if cfg.council_cross_critique
            && proposals.len() >= 2
            && !self.exceeded_budget(&stages, cfg.max_run_cost_usd)
        {
            let labels = ["Proposal A", "Proposal B", "Proposal C"];
            let anon: Vec<(&str, &str)> = proposals
                .iter()
                .enumerate()
                .map(|(idx, (_, text))| (*labels.get(idx).unwrap_or(&"Proposal"), text.as_str()))
                .collect();
            let critique_usr = council_blind_critique_prompt(user_prompt, &anon);
            let critique_sys = compose_system_prompt(
                "You are performing a Blind Technical Cross-Critique of anonymized council proposals.",
                &cfg.skills,
                &cfg.custom_system_instructions,
                false,
                false,
            );

            let round2: Vec<StageResult> = std::thread::scope(|s| {
                let mut handles = Vec::new();
                for &(prov, _) in &proposals {
                    let sid = format!("council-2-critique-{}", prov.short_name().to_ascii_lowercase());
                    let sname = format!("Council · {} Blind Critique", prov.short_name());
                    let req = self.make_readonly_request(
                        critique_sys.clone(),
                        critique_usr.clone(),
                        shared_ctx,
                        &[],
                        cfg,
                    );
                    handles.push(s.spawn(move || {
                        self.invoke_single_stage(
                            &sid,
                            &sname,
                            "Blind Cross-Critique",
                            prov,
                            &[],
                            false,
                            req,
                            clients,
                            cb,
                            cancel,
                        )
                    }));
                }
                handles
                    .into_iter()
                    .filter_map(|h| h.join().ok())
                    .collect()
            });

            for st in round2 {
                if st.response.success {
                    critiques.push((st.provider, st.response.content.clone()));
                }
                stages.push(st);
            }
        }

        if cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        // Round 3: Council Chair synthesis
        let chair_sys = compose_system_prompt(
            "You are the Council Chair synthesizing verified proposals and blind cross-critiques into one authoritative response.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let chair_stage = self.invoke_single_stage(
            "council-3-chair",
            "Council Chair · Final Synthesis",
            "Council Chair",
            cfg.roles.synthesizer,
            &[],
            true,
            self.make_readonly_request(
                chair_sys,
                council_chair_prompt(user_prompt, &proposals, &critiques),
                shared_ctx,
                &[],
                cfg,
            ),
            clients,
            cb,
            cancel,
        );

        let final_md = if chair_stage.response.success {
            chair_stage.response.content.clone()
        } else {
            proposals[0].1.clone()
        };
        stages.push(chair_stage);

        let proposed = extract_latest_proposed_changes(&stages, &final_md);
        OrchestrationResult {
            success: true,
            final_markdown: final_md,
            stages,
            proposed_changes: proposed,
            ..OrchestrationResult::default()
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn run_deep_analysis(
        &self,
        user_prompt: &str,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        let mut stages = Vec::new();
        let lens_providers = [
            cfg.roles.architect,
            cfg.roles.reviewer,
            cfg.roles.coder,
        ];

        let lens_sys = compose_system_prompt(
            "You are a Principal Specialist Auditor executing an evidence-backed deep code audit.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            false,
            false,
        );

        let lens_results: Vec<(&'static str, StageResult)> = std::thread::scope(|s| {
            let mut handles = Vec::new();
            for (idx, &pref_prov) in lens_providers.iter().enumerate() {
                let (lens_title, lens_usr) = deep_audit_lens_prompt(user_prompt, idx);
                let sid = format!("audit-lens-{}", idx + 1);
                let sname = format!("Audit Lens {} · {lens_title}", idx + 1);
                let req = self.make_readonly_request(
                    lens_sys.clone(),
                    lens_usr,
                    shared_ctx,
                    history,
                    cfg,
                );
                handles.push(s.spawn(move || {
                    let st = self.invoke_single_stage(
                        &sid,
                        &sname,
                        lens_title,
                        pref_prov,
                        &[],
                        false,
                        req,
                        clients,
                        cb,
                        cancel,
                    );
                    (lens_title, st)
                }));
            }
            handles
                .into_iter()
                .filter_map(|h| h.join().ok())
                .collect()
        });

        let mut reports = Vec::new();
        for (lens_title, st) in lens_results {
            if st.response.success {
                reports.push((lens_title, st.provider, st.response.content.clone()));
            }
            stages.push(st);
        }

        if reports.is_empty() || cancel.load(Ordering::Relaxed) {
            return build_partial_failure_result(stages);
        }

        let chair_sys = compose_system_prompt(
            "You are the Lead Audit Chair consolidating specialist audit lenses into a ranked, actionable audit report.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );
        let chair_stage = self.invoke_single_stage(
            "audit-chair",
            "Audit Chair · Unified Report",
            "Audit Chair",
            cfg.roles.synthesizer,
            &[],
            false,
            self.make_readonly_request(
                chair_sys,
                deep_audit_chair_prompt(user_prompt, &reports),
                shared_ctx,
                &[],
                cfg,
            ),
            clients,
            cb,
            cancel,
        );

        let final_md = if chair_stage.response.success {
            chair_stage.response.content.clone()
        } else {
            reports
                .iter()
                .map(|(l, p, b)| format!("## {l} ({})\n\n{b}", p.short_name()))
                .collect::<Vec<_>>()
                .join("\n\n---\n\n")
        };
        stages.push(chair_stage);

        let proposed = extract_latest_proposed_changes(&stages, &final_md);
        OrchestrationResult {
            success: true,
            final_markdown: final_md,
            stages,
            proposed_changes: proposed,
            ..OrchestrationResult::default()
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn run_side_by_side(
        &self,
        user_prompt: &str,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> OrchestrationResult {
        let active_providers: Vec<ModelProviderType> = clients.keys().copied().collect();
        let sys = compose_system_prompt(
            "You are responding in a parallel Side-by-Side multi-model comparison.",
            &cfg.skills,
            &cfg.custom_system_instructions,
            true,
            false,
        );

        let stages: Vec<StageResult> = std::thread::scope(|s| {
            let mut handles = Vec::new();
            for &prov in &active_providers {
                let sid = format!("sbs-{}", prov.short_name().to_ascii_lowercase());
                let sname = format!("Side-by-Side · {}", prov.short_name());
                let req = self.make_readonly_request(
                    sys.clone(),
                    user_prompt.to_string(),
                    shared_ctx,
                    history,
                    cfg,
                );
                // Exclude peers so Side-by-Side compares the actual requested provider rather than failing over silently to a duplicate
                let excluded: Vec<ModelProviderType> = active_providers
                    .iter()
                    .copied()
                    .filter(|p| *p != prov)
                    .collect();
                handles.push(s.spawn(move || {
                    self.invoke_single_stage(
                        &sid,
                        &sname,
                        "Direct Comparison",
                        prov,
                        &excluded,
                        false,
                        req,
                        clients,
                        cb,
                        cancel,
                    )
                }));
            }
            handles
                .into_iter()
                .filter_map(|h| h.join().ok())
                .collect()
        });

        let mut sections = Vec::new();
        let mut any_ok = false;
        for st in &stages {
            if st.response.success {
                any_ok = true;
                sections.push(format!(
                    "## {} (`{}` · {:.1}s)\n\n{}",
                    st.provider.short_name(),
                    st.model_id,
                    st.response.latency_ms as f64 / 1000.0,
                    st.response.content.trim()
                ));
            } else {
                sections.push(format!(
                    "## {} (Failed)\n\n> {}",
                    st.provider.short_name(),
                    st.response.error_message
                ));
            }
        }

        if !any_ok {
            return build_partial_failure_result(stages);
        }

        let final_md = sections.join("\n\n---\n\n");
        let proposed = extract_latest_proposed_changes(&stages, &final_md);
        OrchestrationResult {
            success: true,
            final_markdown: final_md,
            stages,
            proposed_changes: proposed,
            ..OrchestrationResult::default()
        }
    }

    fn make_readonly_request(
        &self,
        system_prompt: String,
        user_prompt: String,
        shared_ctx: &str,
        history: &[ChatMessage],
        cfg: &OrchestrationRunConfig,
    ) -> ModelRequest {
        ModelRequest {
            system_prompt,
            user_prompt,
            shared_cacheable_context: shared_ctx.to_string(),
            history: history.to_vec(),
            max_output_tokens: cfg.max_output_tokens,
            timeout_seconds: cfg.timeout_seconds,
            working_directory: cfg.workspace_root.clone(),
            authorized_directories: cfg.authorized_directories.clone(),
            allow_direct_workspace_edits: false,
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn invoke_single_stage(
        &self,
        stage_id: &str,
        stage_name: &str,
        role_desc: &str,
        preferred_provider: ModelProviderType,
        excluded_providers: &[ModelProviderType],
        require_complete_code_fences: bool,
        request: ModelRequest,
        clients: &BTreeMap<ModelProviderType, Arc<dyn ModelClient>>,
        cb: &OrchestrationCallbacks<'_>,
        cancel: &AtomicBool,
    ) -> StageResult {
        let init_model = clients
            .get(&preferred_provider)
            .map(|c| c.model_id())
            .unwrap_or_default();

        let running = StageResult {
            stage_id: stage_id.to_string(),
            stage_name: stage_name.to_string(),
            role_description: role_desc.to_string(),
            provider: preferred_provider,
            model_id: init_model,
            status: StageStatus::Running,
            response: ModelResponse::default(),
            verdict: String::new(),
        };
        (cb.on_stage_started)(&running);

        let progress_lock = Mutex::new(());
        let outcome = self.supervisor.execute_stage(
            stage_id,
            stage_name,
            preferred_provider,
            clients,
            excluded_providers,
            require_complete_code_fences,
            &request,
            &|prov, ev| {
                let _g = progress_lock.lock();
                (cb.on_stage_progress)(stage_id, prov, ev);
            },
            cancel,
        );

        let mut role_note = role_desc.to_string();
        if outcome.failed_over {
            role_note.push_str(&format!(
                " [failover from {}]",
                preferred_provider.short_name()
            ));
        } else if outcome.self_healed {
            role_note.push_str(" [self-healed]");
        }

        let done = StageResult {
            stage_id: stage_id.to_string(),
            stage_name: stage_name.to_string(),
            role_description: role_note,
            provider: outcome.provider_used,
            model_id: outcome.model_id_used,
            status: if outcome.response.success {
                StageStatus::Completed
            } else {
                StageStatus::Failed
            },
            response: outcome.response,
            verdict: String::new(),
        };
        (cb.on_stage_completed)(&done);
        done
    }

    fn maybe_run_verification_tests(
        &self,
        dir_str: &str,
        cfg: &OrchestrationRunConfig,
        cancel: &AtomicBool,
    ) -> Option<String> {
        let cmd = cfg.verification_test_command.trim();
        if cmd.is_empty() || dir_str.trim().is_empty() {
            return None;
        }
        let outcome = run_workspace_verification_command(
            Path::new(dir_str.trim()),
            cmd,
            cfg.timeout_seconds.min(180),
            cancel,
        );
        if outcome.executed {
            Some(outcome.summary_markdown)
        } else {
            None
        }
    }

    fn exceeded_budget(&self, stages: &[StageResult], max_usd: f64) -> bool {
        if max_usd <= 0.0 {
            return false;
        }
        let spent: f64 = stages.iter().map(|s| s.response.estimated_cost_usd()).sum();
        spent >= max_usd
    }
}

fn effective_coder_dir(cfg: &OrchestrationRunConfig) -> String {
    if !cfg.coder_working_directory.trim().is_empty() {
        cfg.coder_working_directory.trim().to_string()
    } else {
        cfg.workspace_root.trim().to_string()
    }
}

fn extract_latest_proposed_changes(
    stages: &[StageResult],
    fallback_markdown: &str,
) -> Vec<ProposedFileChange> {
    let from_final = extract_code_changes(fallback_markdown).changes;
    if !from_final.is_empty() {
        return from_final;
    }
    for st in stages.iter().rev() {
        if st.response.success {
            let found = extract_code_changes(&st.response.content).changes;
            if !found.is_empty() {
                return found;
            }
        }
    }
    Vec::new()
}

fn build_partial_failure_result(stages: Vec<StageResult>) -> OrchestrationResult {
    let mut errors = Vec::new();
    let mut last_good_md = String::new();
    for st in &stages {
        if st.response.success && !st.response.content.trim().is_empty() {
            last_good_md = st.response.content.clone();
        } else if !st.response.error_message.trim().is_empty() {
            errors.push(format!(
                "{} ({}): {}",
                st.stage_name,
                st.provider.short_name(),
                st.response.error_message
            ));
        }
    }
    let summary = if errors.is_empty() {
        "Orchestration stopped before completion.".to_string()
    } else {
        errors.join(" | ")
    };
    let final_md = if last_good_md.is_empty() {
        format!("### Orchestration Incomplete\n\n> {summary}")
    } else {
        format!("> **Partial Output (Later stage failed):** {summary}\n\n{last_good_md}")
    };
    let proposed = extract_code_changes(&last_good_md).changes;
    OrchestrationResult {
        success: false,
        final_markdown: final_md,
        stages,
        proposed_changes: proposed,
        error_summary: summary,
        ..OrchestrationResult::default()
    }
}

fn build_budget_stopped_result(stages: Vec<StageResult>, limit: f64) -> OrchestrationResult {
    let last_md = stages
        .iter()
        .rev()
        .find(|s| s.response.success)
        .map(|s| s.response.content.clone())
        .unwrap_or_default();
    let note = format!("Run paused at configured spending cap (${limit:.2} USD).");
    OrchestrationResult {
        success: true,
        final_markdown: format!("> **{note}**\n\n{last_md}"),
        stages,
        error_summary: note,
        ..OrchestrationResult::default()
    }
}

fn recompute_aggregates(res: &mut OrchestrationResult) {
    let mut in_tok = 0u64;
    let mut out_tok = 0u64;
    let mut cached_tok = 0u64;
    let mut cost = 0.0f64;
    let mut by_provider: BTreeMap<ModelProviderType, Vec<String>> = BTreeMap::new();

    for st in &res.stages {
        in_tok += st.response.input_tokens;
        out_tok += st.response.output_tokens;
        cached_tok += st.response.cached_input_tokens;
        cost += st.response.estimated_cost_usd();
        if st.response.success && !st.response.content.trim().is_empty() {
            by_provider.entry(st.provider).or_default().push(format!(
                "### {} ({})\n\n{}",
                st.stage_name,
                st.role_description,
                st.response.content.trim()
            ));
        } else if !st.response.error_message.trim().is_empty() {
            by_provider.entry(st.provider).or_default().push(format!(
                "### {} (Failed)\n\n> {}",
                st.stage_name, st.response.error_message
            ));
        }
    }

    res.total_input_tokens = in_tok;
    res.total_output_tokens = out_tok;
    res.total_cached_input_tokens = cached_tok;
    res.total_estimated_cost_usd = cost;
    res.provider_markdown = by_provider
        .into_iter()
        .map(|(p, chunks)| (p, chunks.join("\n\n---\n\n")))
        .collect();
}
