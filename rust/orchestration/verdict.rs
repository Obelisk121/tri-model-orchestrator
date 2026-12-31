use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReviewVerdict {
    pub approved: bool,
    pub explicit_verdict: bool,
    pub blocking_findings: usize,
    pub summary_tag: String,
}

/// Parses an independent reviewer's response into a structured `ReviewVerdict`:
/// 1. Prefers structured JSON (`{"verdict": "APPROVE"|"REVISE", "findings": [...]}`).
/// 2. Falls back to line-anchored `VERDICT: APPROVE` / `VERDICT: REVISE` while ignoring
///    negated phrases such as `"no [CRITICAL] issues"` or `"zero [HIGH] defects"`.
/// 3. Never silently treats a missing/ambiguous verdict as approval.
pub fn parse_review_verdict(review_text: &str) -> ReviewVerdict {
    if let Some(json_verdict) = try_parse_json_verdict(review_text) {
        return json_verdict;
    }

    let mut explicit_approve = false;
    let mut explicit_revise = false;
    let mut blocking_tags = 0usize;

    for raw_line in review_text.lines() {
        let trimmed = raw_line.trim().trim_matches('*').trim_matches('#').trim();
        let upper = trimmed.to_ascii_uppercase();

        if let Some(rest) = upper.strip_prefix("VERDICT:") {
            let token = rest.trim();
            if token.starts_with("APPROVE")
                || token.starts_with("PASS")
                || token.starts_with("LGTM")
            {
                explicit_approve = true;
                explicit_revise = false;
            } else if token.starts_with("REVISE")
                || token.starts_with("REJECT")
                || token.starts_with("CHANGES_REQUESTED")
                || token.starts_with("FAIL")
            {
                explicit_revise = true;
                explicit_approve = false;
            }
            continue;
        }

        if line_has_positive_blocking_tag(&upper) {
            blocking_tags += 1;
        }
    }

    if explicit_revise || blocking_tags > 0 {
        return ReviewVerdict {
            approved: false,
            explicit_verdict: explicit_revise || explicit_approve,
            blocking_findings: blocking_tags.max(usize::from(explicit_revise)),
            summary_tag: "REVISE".to_string(),
        };
    }

    if explicit_approve {
        return ReviewVerdict {
            approved: true,
            explicit_verdict: true,
            blocking_findings: 0,
            summary_tag: "APPROVE".to_string(),
        };
    }

    // Strict consensus rule: missing verdict line does NOT count as approval
    ReviewVerdict {
        approved: false,
        explicit_verdict: false,
        blocking_findings: 0,
        summary_tag: "UNVERIFIED".to_string(),
    }
}

fn try_parse_json_verdict(text: &str) -> Option<ReviewVerdict> {
    // Scan from the last JSON object backward so we find the concluding verdict schema
    let mut search_end = text.len();
    while let Some(close_idx) = text[..search_end].rfind('}') {
        let mut depth = 0i32;
        let mut open_idx = None;
        for (idx, ch) in text[..=close_idx].char_indices().rev() {
            if ch == '}' {
                depth += 1;
            } else if ch == '{' {
                depth -= 1;
                if depth == 0 {
                    open_idx = Some(idx);
                    break;
                }
            }
            if close_idx - idx > 32_000 {
                break;
            }
        }
        if let Some(start) = open_idx {
            let slice = &text[start..=close_idx];
            if slice.contains("\"verdict\"") {
                if let Ok(val) = serde_json::from_str::<Value>(slice) {
                    if let Some(v_str) = val.get("verdict").and_then(Value::as_str) {
                        let v_upper = v_str.trim().to_ascii_uppercase();
                        let mut blocking = 0usize;
                        if let Some(arr) = val.get("findings").and_then(Value::as_array) {
                            for item in arr {
                                let sev = item
                                    .get("severity")
                                    .and_then(Value::as_str)
                                    .unwrap_or("")
                                    .to_ascii_uppercase();
                                if matches!(sev.as_str(), "CRITICAL" | "HIGH" | "BLOCKER") {
                                    blocking += 1;
                                }
                            }
                        }
                        let is_approve =
                            (v_upper == "APPROVE" || v_upper == "APPROVED") && blocking == 0;
                        return Some(ReviewVerdict {
                            approved: is_approve,
                            explicit_verdict: true,
                            blocking_findings: blocking,
                            summary_tag: if is_approve {
                                "APPROVE".to_string()
                            } else {
                                "REVISE".to_string()
                            },
                        });
                    }
                }
            }
            search_end = start;
        } else {
            break;
        }
    }
    None
}

fn line_has_positive_blocking_tag(upper_line: &str) -> bool {
    let has_tag = upper_line.contains("[CRITICAL]") || upper_line.contains("[HIGH]");
    if !has_tag {
        return false;
    }
    // Guard against negated statements like "No [CRITICAL] issues found" or "0 [HIGH] defects"
    for neg in [
        "NO [CRITICAL]",
        "NO [HIGH]",
        "ZERO [CRITICAL]",
        "ZERO [HIGH]",
        "0 [CRITICAL]",
        "0 [HIGH]",
        "WITHOUT [CRITICAL]",
        "WITHOUT [HIGH]",
        "NONE OF THE [CRITICAL]",
        "CLASSIFY EACH CONCRETE FINDING WITH `[CRITICAL]`",
    ] {
        if upper_line.contains(neg) {
            return false;
        }
    }
    true
}
