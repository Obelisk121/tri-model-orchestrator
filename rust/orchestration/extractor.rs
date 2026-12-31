use crate::model::ProposedFileChange;
use crate::workspace::sanitize_relative_path;

#[derive(Debug, Clone, Default)]
pub struct ExtractionReport {
    pub changes: Vec<ProposedFileChange>,
    pub unclosed_files: Vec<String>,
}

/// Extracts `### FILE: path/to/file.ext` blocks with fence-length awareness:
/// - Outer ````markdown fences are NOT prematurely closed by inner ``` code blocks.
/// - Unclosed/truncated fences are rejected and recorded in `unclosed_files` so cut-off model
///   output can never overwrite half a workspace file.
pub fn extract_code_changes(markdown: &str) -> ExtractionReport {
    let mut report = ExtractionReport::default();
    let lines: Vec<&str> = markdown.lines().collect();
    let mut i = 0usize;

    while i < lines.len() {
        let Some(raw_path) = parse_file_header_line(lines[i]) else {
            i += 1;
            continue;
        };
        let clean_path = match sanitize_relative_path(&raw_path) {
            Ok(p) => p,
            Err(_) => {
                i += 1;
                continue;
            }
        };

        // Look ahead up to 4 non-header lines for the opening fence (``` or ```` or ~~~)
        let mut fence_idx = None;
        let mut fence_char = '`';
        let mut fence_len = 0usize;
        let mut fence_lang = String::new();

        let mut look = i + 1;
        while look < lines.len() && look <= i + 4 {
            if parse_file_header_line(lines[look]).is_some() {
                break;
            }
            if let Some((ch, len, lang)) = parse_opening_fence(lines[look]) {
                fence_idx = Some(look);
                fence_char = ch;
                fence_len = len;
                fence_lang = lang;
                break;
            }
            if !lines[look].trim().is_empty() {
                // Allow a 1-line description note between `### FILE:` and opening fence
            }
            look += 1;
        }

        let Some(open_line_idx) = fence_idx else {
            i += 1;
            continue;
        };

        let mut body_lines = Vec::new();
        let mut closed_at = None;
        let mut cursor = open_line_idx + 1;
        while cursor < lines.len() {
            if is_closing_fence(lines[cursor], fence_char, fence_len) {
                closed_at = Some(cursor);
                break;
            }
            body_lines.push(lines[cursor]);
            cursor += 1;
        }

        let Some(end_idx) = closed_at else {
            // Unclosed code block -> truncated output! Refuse to apply.
            report.unclosed_files.push(clean_path);
            break;
        };

        let mut code = body_lines.join("\n");
        if !code.is_empty() && !code.ends_with('\n') {
            code.push('\n');
        }
        let lang = if fence_lang.is_empty() {
            infer_language_from_path(&clean_path).to_string()
        } else {
            fence_lang
        };

        let proposed = ProposedFileChange {
            file_path: clean_path.clone(),
            language: lang,
            code,
            description: format!("Updated {clean_path}"),
        };

        if let Some(existing) = report
            .changes
            .iter_mut()
            .find(|c| c.file_path == clean_path)
        {
            *existing = proposed;
        } else {
            report.changes.push(proposed);
        }

        i = end_idx + 1;
    }

    report
}

fn parse_file_header_line(line: &str) -> Option<String> {
    let trimmed = line.trim();
    // Match `### FILE: path`, `## FILE: path`, `#### FILE: path`, or `**FILE:** path`
    let rest = if let Some(h) = trimmed.strip_prefix('#') {
        let after_hashes = h.trim_start_matches('#').trim();
        after_hashes
            .strip_prefix("FILE:")
            .or_else(|| after_hashes.strip_prefix("File:"))
            .or_else(|| after_hashes.strip_prefix("file:"))?
    } else if let Some(b) = trimmed
        .strip_prefix("**FILE:**")
        .or_else(|| trimmed.strip_prefix("**File:**"))
    {
        b
    } else {
        return None;
    };

    let cleaned = rest
        .trim()
        .trim_matches('`')
        .trim_matches('*')
        .trim_matches('"')
        .trim_matches('\'')
        .trim();
    // Strip trailing parenthetical annotations like `src/app.rs (modified)`
    let path_only = if let Some((before_paren, _)) = cleaned.split_once(" (") {
        before_paren.trim().trim_matches('`')
    } else {
        cleaned
    };

    if path_only.is_empty() {
        None
    } else {
        Some(path_only.to_string())
    }
}

fn parse_opening_fence(line: &str) -> Option<(char, usize, String)> {
    let trimmed = line.trim_start();
    let first = trimmed.chars().next()?;
    if first != '`' && first != '~' {
        return None;
    }
    let count = trimmed.chars().take_while(|c| *c == first).count();
    if count < 3 {
        return None;
    }
    let rest = trimmed[count..].trim();
    // In CommonMark, backtick info strings cannot contain backticks
    if first == '`' && rest.contains('`') {
        return None;
    }
    let lang = rest
        .split_whitespace()
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    Some((first, count, lang))
}

fn is_closing_fence(line: &str, expected_char: char, min_len: usize) -> bool {
    let leading_spaces = line.chars().take_while(|c| *c == ' ').count();
    if leading_spaces > 3 {
        return false;
    }
    let trimmed = &line[leading_spaces..];
    let count = trimmed.chars().take_while(|c| *c == expected_char).count();
    if count < min_len {
        return false;
    }
    trimmed[count..].trim().is_empty()
}

fn infer_language_from_path(path: &str) -> &'static str {
    let ext = path
        .rsplit('.')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    match ext.as_str() {
        "rs" => "rust",
        "py" => "python",
        "java" => "java",
        "kt" | "kts" => "kotlin",
        "ts" | "tsx" => "typescript",
        "js" | "jsx" => "javascript",
        "go" => "go",
        "toml" => "toml",
        "json" => "json",
        "yaml" | "yml" => "yaml",
        "md" => "markdown",
        "sh" => "bash",
        "html" => "html",
        "css" => "css",
        _ => "",
    }
}
