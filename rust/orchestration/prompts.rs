use crate::model::{AgentSkillConfig, ContextAttachment, ModelProviderType};

pub const CODE_OUTPUT_PROTOCOL: &str = "\
CODE FILE EMISSION PROTOCOL (MANDATORY WHEN PROPOSING OR WRITING CODE):
- For every file you create or modify, emit a header line in the exact format:
  ### FILE: relative/path/from/workspace/root.ext
- Immediately follow that header with a complete, closed fenced code block containing the FULL, UNTRUNCATED file contents (never emit `// ... existing code ...` placeholders).
- If emitting a Markdown (`.md`) file that itself contains triple-backtick code examples, wrap the outer file block in FOUR backticks (````markdown ... ````) so inner fences never close the file block early.";

pub const REVIEW_JSON_VERDICT_PROTOCOL: &str = "\
STRUCTURED VERDICT PROTOCOL (MANDATORY AT END OF REVIEW):
Conclude your review with a fenced `json` block matching this exact schema:
```json
{
  \"verdict\": \"APPROVE\" | \"REVISE\",
  \"findings\": [
    {
      \"severity\": \"CRITICAL\" | \"HIGH\" | \"MEDIUM\" | \"LOW\",
      \"file\": \"relative/path.ext\",
      \"summary\": \"Precise defect and required fix\"
    }
  ]
}
```
Also write a final summary line `VERDICT: APPROVE` only if there are ZERO `CRITICAL` or `HIGH` defects, otherwise `VERDICT: REVISE`.";

pub fn build_skills_system_block(skills: &AgentSkillConfig) -> String {
    let mut rules = Vec::new();
    if skills.no_blind_agreement {
        rules.push("- NO BLIND AGREEMENT: Verify every claim, API signature, and edge case independently against the actual code before agreeing with another model.");
    }
    if skills.topic_by_topic_audit {
        rules.push("- TOPIC-BY-TOPIC AUDIT: Break complex reviews into explicit sub-topics and mark verified claims `[VERIFIED]` and contested claims `[DISPUTED]`.");
    }
    if skills.detail_precision {
        rules.push("- PINPOINT PRECISION: Cite exact file paths, function/struct names, and failure conditions rather than vague generalities.");
    }
    if skills.devils_advocate {
        rules.push("- DEVIL'S ADVOCATE: Actively probe how the proposed design could fail under concurrency, malformed inputs, network timeouts, or partial state.");
    }
    if skills.surgical_minimal_diff {
        rules.push("- SURGICAL MINIMAL DIFF: Keep changes tightly scoped to the user's goal; preserve unrelated comments, public APIs, and formatting.");
    }
    if skills.security_threat_guard {
        rules.push("- SECURITY THREAT GUARD: Audit for command injection, path traversal, symlink escape, SSRF, secret leakage, and privilege escalation.");
    }
    if skills.regression_test_proof {
        rules.push("- REGRESSION TEST PROOF: Identify or include concrete unit/integration test cases proving the fix and guarding edge cases.");
    }
    if rules.is_empty() {
        String::new()
    } else {
        format!("ACTIVE VERIFICATION SKILLS:\n{}", rules.join("\n"))
    }
}

pub fn build_shared_context_prefix(
    workspace_root: &str,
    attachments: &[ContextAttachment],
) -> String {
    let mut out = String::new();
    if !workspace_root.trim().is_empty() {
        out.push_str(&format!("WORKSPACE ROOT: `{}`\n\n", workspace_root.trim()));
    }
    if !attachments.is_empty() {
        out.push_str("## ATTACHED WORKSPACE & CODE CONTEXT\n\n");
        for att in attachments {
            out.push_str(&att.format_for_prompt());
            out.push('\n');
        }
    }
    out
}

pub fn compose_system_prompt(
    role_header: &str,
    skills: &AgentSkillConfig,
    custom_instructions: &str,
    include_code_protocol: bool,
    include_review_protocol: bool,
) -> String {
    let mut parts = vec![role_header.trim().to_string()];
    let skill_block = build_skills_system_block(skills);
    if !skill_block.is_empty() {
        parts.push(skill_block);
    }
    if include_code_protocol {
        parts.push(CODE_OUTPUT_PROTOCOL.to_string());
    }
    if include_review_protocol {
        parts.push(REVIEW_JSON_VERDICT_PROTOCOL.to_string());
    }
    if !custom_instructions.trim().is_empty() {
        parts.push(format!(
            "USER CUSTOM SYSTEM INSTRUCTIONS:\n{}",
            custom_instructions.trim()
        ));
    }
    parts.join("\n\n")
}

pub fn architect_user_prompt(user_task: &str) -> String {
    format!(
        "## USER TASK\n{user_task}\n\n\
         Produce a clear, actionable engineering blueprint:\n\
         1. Root-cause / requirement analysis grounded in the workspace files.\n\
         2. Exact files and symbols to create or modify.\n\
         3. Edge cases, security invariants, and verification steps.\n\
         (Read-only planning phase: do NOT modify files on disk.)"
    )
}

pub fn coder_user_prompt(user_task: &str, blueprint: Option<&str>) -> String {
    match blueprint.filter(|b| !b.trim().is_empty()) {
        Some(plan) => format!(
            "## USER TASK\n{user_task}\n\n\
             ## ARCHITECT BLUEPRINT\n{plan}\n\n\
             Implement the solution completely. Emit every created or modified file in full using `### FILE: relative/path.ext`."
        ),
        None => format!(
            "## USER TASK\n{user_task}\n\n\
             Implement the solution completely. Emit every created or modified file in full using `### FILE: relative/path.ext`."
        ),
    }
}

pub fn approved_coder_pass_prompt(
    original_task: &str,
    approved_output: &str,
    coder_note: &str,
) -> String {
    let mut p = String::new();
    if !original_task.trim().is_empty() {
        p.push_str(&format!("## ORIGINAL USER REQUEST\n{}\n\n", original_task.trim()));
    }
    p.push_str(&format!(
        "## USER-APPROVED SPECIFICATION / AUDIT OUTPUT\n{}\n\n",
        approved_output.trim()
    ));
    if !coder_note.trim().is_empty() {
        p.push_str(&format!(
            "## ADDITIONAL USER STEERING DIRECTIVES FOR CODER\n{}\n\n",
            coder_note.trim()
        ));
    }
    p.push_str(
        "Apply the approved changes cleanly to the codebase. Emit every created or modified file in full using `### FILE: relative/path.ext` followed by a complete closed code block.",
    );
    p
}

pub fn reviewer_user_prompt(
    user_task: &str,
    blueprint: Option<&str>,
    candidate_implementation: &str,
    test_verification_markdown: Option<&str>,
    round: u32,
) -> String {
    let mut p = format!("## USER TASK\n{user_task}\n\n");
    if let Some(plan) = blueprint.filter(|b| !b.trim().is_empty()) {
        p.push_str(&format!("## ARCHITECT BLUEPRINT\n{plan}\n\n"));
    }
    p.push_str(&format!(
        "## CANDIDATE IMPLEMENTATION (ROUND {round})\n{candidate_implementation}\n\n"
    ));
    if let Some(test_md) = test_verification_markdown.filter(|t| !t.trim().is_empty()) {
        p.push_str(&format!("## AUTOMATED WORKSPACE TEST EXECUTION\n{test_md}\n\n"));
    }
    p.push_str(
        "Perform an independent adversarial code review (read-only: do NOT edit files). \
         Check correctness, truncation/completeness, security, concurrency, edge cases, and adherence to requirements. \
         End with the mandatory JSON verdict block and `VERDICT: APPROVE` or `VERDICT: REVISE`.",
    );
    p
}

pub fn iterative_refine_user_prompt(
    user_task: &str,
    previous_implementation: &str,
    reviews: &[(ModelProviderType, String)],
    test_verification_markdown: Option<&str>,
    round: u32,
) -> String {
    let mut p = format!(
        "## USER TASK\n{user_task}\n\n\
         ## PREVIOUS IMPLEMENTATION\n{previous_implementation}\n\n\
         ## INDEPENDENT REVIEW FEEDBACK (ROUND {round})\n"
    );
    for (prov, text) in reviews {
        p.push_str(&format!("### Reviewer ({})\n{}\n\n", prov.short_name(), text.trim()));
    }
    if let Some(test_md) = test_verification_markdown.filter(|t| !t.trim().is_empty()) {
        p.push_str(&format!("## AUTOMATED TEST OUTPUT\n{test_md}\n\n"));
    }
    p.push_str(
        "Resolve every legitimate defect raised by the independent reviewers and failing tests. \
         Re-emit ALL created or modified files in full using `### FILE: relative/path.ext`.",
    );
    p
}

pub fn finalizer_user_prompt(
    user_task: &str,
    blueprint: &str,
    coder_output: &str,
    review_output: &str,
    review_approved: bool,
    test_verification_markdown: Option<&str>,
) -> String {
    let mut p = format!(
        "## USER TASK\n{user_task}\n\n\
         ## ARCHITECT BLUEPRINT\n{blueprint}\n\n\
         ## CODER IMPLEMENTATION\n{coder_output}\n\n\
         ## INDEPENDENT REVIEW ({})\n{review_output}\n\n",
        if review_approved {
            "APPROVED"
        } else {
            "REVISIONS REQUESTED / NOT FULLY APPROVED"
        }
    );
    if let Some(test_md) = test_verification_markdown.filter(|t| !t.trim().is_empty()) {
        p.push_str(&format!("## AUTOMATED TEST EXECUTION\n{test_md}\n\n"));
    }
    p.push_str(
        "Produce the polished final engineering response integrating all verified fixes from the review. \
         If any code files were created or modified, include every final file in full using `### FILE: relative/path.ext`.",
    );
    p
}

pub fn council_blind_critique_prompt(
    user_task: &str,
    anonymized_proposals: &[(&str, &str)],
) -> String {
    let mut p = format!("## USER TASK\n{user_task}\n\n## ANONYMIZED COUNCIL PROPOSALS\n\n");
    for (label, body) in anonymized_proposals {
        p.push_str(&format!("### {label}\n{}\n\n", body.trim()));
    }
    p.push_str(
        "Cross-examine each anonymized proposal (`Proposal A`, `Proposal B`, etc.) without bias:\n\
         1. Fact-check technical claims, marking `[VERIFIED]` vs `[DISPUTED]`.\n\
         2. Identify subtle bugs, omissions, security flaws, or superior insights in each proposal.\n\
         3. State which elements should be combined into the final synthesis.",
    );
    p
}

pub fn council_chair_prompt(
    user_task: &str,
    proposals: &[(ModelProviderType, String)],
    critiques: &[(ModelProviderType, String)],
) -> String {
    let mut p = format!("## USER TASK\n{user_task}\n\n## COUNCIL MEMBER PROPOSALS\n\n");
    for (prov, body) in proposals {
        p.push_str(&format!("### {}\n{}\n\n", prov.short_name(), body.trim()));
    }
    if !critiques.is_empty() {
        p.push_str("## BLIND CROSS-CRITIQUE ROUND\n\n");
        for (prov, body) in critiques {
            p.push_str(&format!(
                "### Critique by {}\n{}\n\n",
                prov.short_name(),
                body.trim()
            ));
        }
    }
    p.push_str(
        "As Council Chair, synthesize the strongest verified answer, explicitly resolving any `[DISPUTED]` points. \
         If code changes are warranted, emit complete files using `### FILE: relative/path.ext`.",
    );
    p
}

pub fn deep_audit_lens_prompt(user_task: &str, lens_index: usize) -> (&'static str, String) {
    let (lens_title, focus) = match lens_index {
        0 => (
            "Architecture & Correctness Lens",
            "Analyze control flow, state invariants, module boundaries, API contracts, error handling, and logic bugs.",
        ),
        1 => (
            "Security & Edge-Case Threat Lens",
            "Audit command/shell execution, path & symlink traversal, authentication/secrets, network/SSRF/DNS-rebinding, untrusted input parsing, and cutoff/truncation hazards.",
        ),
        _ => (
            "Performance, Concurrency & Reliability Lens",
            "Audit thread safety, deadlocks, UI freezes, memory/FD leaks, retry/self-healing resilience, I/O bottlenecks, and test coverage gaps.",
        ),
    };
    let prompt = format!(
        "## USER AUDIT REQUEST\n{user_task}\n\n\
         ## ASSIGNED AUDIT LENS: {lens_title}\n{focus}\n\n\
         Classify each concrete finding with `[CRITICAL]`, `[HIGH]`, `[MEDIUM]`, or `[LOW]`, citing exact file paths and line/symbol evidence. (Read-only audit: do NOT modify workspace files.)"
    );
    (lens_title, prompt)
}

pub fn deep_audit_chair_prompt(
    user_task: &str,
    lens_reports: &[(&str, ModelProviderType, String)],
) -> String {
    let mut p = format!("## USER AUDIT REQUEST\n{user_task}\n\n## SPECIALIST LENS REPORTS\n\n");
    for (lens, prov, body) in lens_reports {
        p.push_str(&format!(
            "### {lens} ({})\n{}\n\n",
            prov.short_name(),
            body.trim()
        ));
    }
    p.push_str(
        "Synthesize a deduplicated, severity-ranked Tri-Model Deep Audit Report (`[CRITICAL]` -> `[HIGH]` -> `[MEDIUM]` -> `[LOW]`). \
         Verify cross-lens agreement (`[VERIFIED]` vs `[DISPUTED]`), list exact file/symbol locations, and provide concrete remediation steps.",
    );
    p
}
