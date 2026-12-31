use crate::gui::theme::{draw_pill_badge, tint_bg, StudioPalette};
use egui::{Color32, CornerRadius, FontId, RichText, Stroke, Ui};

/// Pure-Rust native `egui` Markdown renderer supporting headings, blockquotes, bullet/numbered
/// lists, fence-length-aware code blocks with 1-click Copy buttons, Markdown tables, inline
/// `code`/`**bold**`/`*italic*`, and semantic severity/verdict badges.
pub fn render_markdown(ui: &mut Ui, id_salt: &str, text: &str, pal: &StudioPalette) {
    if text.trim().is_empty() {
        ui.label(RichText::new("No content yet.").color(pal.text_muted).italics());
        return;
    }

    let lines: Vec<&str> = text.lines().collect();
    let mut i = 0usize;
    let mut block_idx = 0usize;

    while i < lines.len() {
        let line = lines[i];
        let trimmed = line.trim();

        if trimmed.is_empty() {
            ui.add_space(4.0);
            i += 1;
            continue;
        }

        // Fenced code block (supports 3, 4, or 5+ backticks or tildes!)
        if let Some((fence_ch, fence_len, lang)) = parse_fence_open(line) {
            let mut code_lines = Vec::new();
            i += 1;
            while i < lines.len() {
                if is_fence_close(lines[i], fence_ch, fence_len) {
                    i += 1;
                    break;
                }
                code_lines.push(lines[i]);
                i += 1;
            }
            let code_body = code_lines.join("\n");
            render_code_block(ui, &format!("{id_salt}_code_{block_idx}"), &lang, &code_body, pal);
            block_idx += 1;
            ui.add_space(4.0);
            continue;
        }

        // Horizontal rule
        if matches!(trimmed, "---" | "***" | "___") {
            ui.separator();
            i += 1;
            continue;
        }

        // Markdown Table (`| col1 | col2 |`)
        if trimmed.starts_with('|')
            && i + 1 < lines.len()
            && is_table_separator_row(lines[i + 1].trim())
        {
            let header = split_table_row(trimmed);
            i += 2; // Skip header + separator
            let mut rows = Vec::new();
            while i < lines.len() && lines[i].trim().starts_with('|') {
                rows.push(split_table_row(lines[i].trim()));
                i += 1;
            }
            render_table(ui, &format!("{id_salt}_tbl_{block_idx}"), &header, &rows, pal);
            block_idx += 1;
            ui.add_space(4.0);
            continue;
        }

        // Headings (`#` .. `####`)
        if let Some((level, heading_text)) = parse_heading(trimmed) {
            ui.add_space(if level <= 2 { 6.0 } else { 3.0 });
            let size = match level {
                1 => 20.0,
                2 => 17.0,
                3 => 15.0,
                _ => 13.8,
            };
            let color = if heading_text.starts_with("FILE:") || heading_text.starts_with("File:") {
                pal.accent
            } else {
                pal.text_primary
            };
            ui.label(
                RichText::new(heading_text)
                    .font(FontId::proportional(size))
                    .strong()
                    .color(color),
            );
            if level <= 2 {
                ui.separator();
            }
            i += 1;
            continue;
        }

        // Blockquotes (`> ...`)
        if trimmed.starts_with('>') {
            let mut quote_lines = Vec::new();
            while i < lines.len() && lines[i].trim().starts_with('>') {
                let stripped = lines[i]
                    .trim()
                    .trim_start_matches('>')
                    .trim_start();
                quote_lines.push(stripped);
                i += 1;
            }
            let joined = quote_lines.join("\n");
            let accent_col = if joined.contains("APPROVED") {
                pal.success
            } else if joined.contains("NOT FULLY REVIEWED") || joined.contains("REVISE") {
                pal.warning
            } else {
                pal.accent
            };
            egui::Frame::new()
                .fill(tint_bg(accent_col, pal.dark))
                .stroke(Stroke::new(1.0_f32, accent_col.gamma_multiply(0.55)))
                .corner_radius(CornerRadius::same(6))
                .inner_margin(egui::Margin::symmetric(10, 7))
                .show(ui, |ui| {
                    render_inline_paragraph(ui, &joined, pal);
                });
            ui.add_space(3.0);
            continue;
        }

        // Bullet list item (`- `, `* `, `+ `)
        if let Some(item_body) = strip_bullet_prefix(trimmed) {
            let indent = (line.len() - line.trim_start().len()).min(12) as f32 * 6.0;
            ui.horizontal_wrapped(|ui| {
                if indent > 0.0 {
                    ui.add_space(indent);
                }
                ui.label(RichText::new("•").color(pal.accent).strong());
                render_inline_spans(ui, item_body, pal);
            });
            i += 1;
            continue;
        }

        // Numbered list item (`1. `)
        if let Some((num_prefix, item_body)) = strip_numbered_prefix(trimmed) {
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new(num_prefix).color(pal.accent).strong());
                render_inline_spans(ui, item_body, pal);
            });
            i += 1;
            continue;
        }

        // Standard paragraph line
        render_inline_paragraph(ui, trimmed, pal);
        i += 1;
    }
}

fn render_code_block(ui: &mut Ui, id: &str, lang: &str, code: &str, pal: &StudioPalette) {
    egui::Frame::new()
        .fill(pal.bg_code)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(6))
        .inner_margin(egui::Margin::same(8))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                let badge = if lang.is_empty() { "code" } else { lang };
                ui.label(
                    RichText::new(badge.to_ascii_uppercase())
                        .font(FontId::monospace(10.5))
                        .color(pal.text_muted)
                        .strong(),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.small_button("📋 Copy").clicked() {
                        ui.ctx().copy_text(code.to_string());
                        if let Ok(mut cb) = arboard::Clipboard::new() {
                            let _ = cb.set_text(code.to_string());
                        }
                    }
                });
            });
            ui.separator();
            egui::ScrollArea::horizontal()
                .id_salt(id)
                .show(ui, |ui| {
                    ui.add(
                        egui::Label::new(
                            RichText::new(code)
                                .font(FontId::monospace(12.2))
                                .color(pal.text_primary),
                        )
                        .selectable(true),
                    );
                });
        });
}

fn render_table(
    ui: &mut Ui,
    id: &str,
    header: &[String],
    rows: &[Vec<String>],
    pal: &StudioPalette,
) {
    egui::Frame::new()
        .fill(pal.bg_card)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(6))
        .inner_margin(egui::Margin::same(6))
        .show(ui, |ui| {
            egui::Grid::new(id)
                .striped(true)
                .spacing([12.0, 6.0])
                .show(ui, |ui| {
                    for col in header {
                        ui.label(RichText::new(col).strong().color(pal.accent));
                    }
                    ui.end_row();
                    for row in rows {
                        for idx in 0..header.len().max(row.len()) {
                            let cell = row.get(idx).map(String::as_str).unwrap_or("");
                            render_inline_paragraph(ui, cell, pal);
                        }
                        ui.end_row();
                    }
                });
        });
}

fn render_inline_paragraph(ui: &mut Ui, text: &str, pal: &StudioPalette) {
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 3.5;
        render_inline_spans(ui, text, pal);
    });
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InlineToken<'a> {
    Badge(&'static str, Color32),
    Code(&'a str),
    Bold(&'a str),
    Text(&'a str),
}

pub fn tokenize_inline_spans<'a>(text: &'a str, pal: &StudioPalette) -> Vec<InlineToken<'a>> {
    let mut tokens = Vec::new();
    let mut rest = text;
    while !rest.is_empty() {
        if let Some((badge, color, after)) = match_semantic_badge(rest, pal) {
            tokens.push(InlineToken::Badge(badge, color));
            rest = after;
            continue;
        }

        if let Some(after_tick) = rest.strip_prefix('`') {
            if let Some(end_idx) = after_tick.find('`') {
                tokens.push(InlineToken::Code(&after_tick[..end_idx]));
                rest = &after_tick[end_idx + 1..];
                continue;
            }
        }

        if let Some(after_stars) = rest.strip_prefix("**") {
            if let Some(end_idx) = after_stars.find("**") {
                tokens.push(InlineToken::Bold(&after_stars[..end_idx]));
                rest = &after_stars[end_idx + 2..];
                continue;
            }
        }

        // Advance past the full UTF-8 byte length of the first character (e.g. 3 bytes for '–')
        let first_char_len = rest.chars().next().map(char::len_utf8).unwrap_or(rest.len());
        let tail = &rest[first_char_len..];
        let next_special = [
            tail.find('`').map(|p| p + first_char_len),
            tail.find("**").map(|p| p + first_char_len),
            tail.find('[').map(|p| p + first_char_len),
            tail.find("VERDICT:").map(|p| p + first_char_len),
        ]
        .into_iter()
        .flatten()
        .min()
        .unwrap_or(rest.len());

        tokens.push(InlineToken::Text(&rest[..next_special]));
        rest = &rest[next_special..];
    }
    tokens
}

fn render_inline_spans(ui: &mut Ui, text: &str, pal: &StudioPalette) {
    for tok in tokenize_inline_spans(text, pal) {
        match tok {
            InlineToken::Badge(badge, color) => {
                draw_pill_badge(ui, badge, color, tint_bg(color, pal.dark));
            }
            InlineToken::Code(code_span) => {
                egui::Frame::new()
                    .fill(pal.bg_code)
                    .corner_radius(CornerRadius::same(4))
                    .inner_margin(egui::Margin::symmetric(4, 1))
                    .show(ui, |ui| {
                        ui.label(
                            RichText::new(code_span)
                                .monospace()
                                .size(12.0)
                                .color(pal.accent),
                        );
                    });
            }
            InlineToken::Bold(bold_span) => {
                for word in bold_span.split_whitespace() {
                    ui.label(RichText::new(word).strong().color(pal.text_primary));
                }
            }
            InlineToken::Text(chunk) => {
                for word in chunk.split_whitespace() {
                    ui.label(RichText::new(word).color(pal.text_primary));
                }
            }
        }
    }
}

fn match_semantic_badge<'a>(
    s: &'a str,
    pal: &StudioPalette,
) -> Option<(&'static str, Color32, &'a str)> {
    let candidates: &[(&str, &'static str, Color32)] = &[
        ("[CRITICAL]", "CRITICAL", pal.danger),
        ("[HIGH]", "HIGH", Color32::from_rgb(245, 130, 62)),
        ("[MEDIUM]", "MEDIUM", pal.warning),
        ("[LOW]", "LOW", pal.text_muted),
        ("[VERIFIED]", "✓ VERIFIED", pal.success),
        ("[DISPUTED]", "⚠ DISPUTED", pal.warning),
        ("VERDICT: APPROVE", "✓ VERDICT: APPROVE", pal.success),
        ("VERDICT: REVISE", "↻ VERDICT: REVISE", pal.warning),
    ];
    for &(prefix, label, color) in candidates {
        if let Some(after) = s.strip_prefix(prefix) {
            return Some((label, color, after));
        }
    }
    None
}

fn parse_fence_open(line: &str) -> Option<(char, usize, String)> {
    let trimmed = line.trim_start();
    let ch = trimmed.chars().next()?;
    if ch != '`' && ch != '~' {
        return None;
    }
    let count = trimmed.chars().take_while(|c| *c == ch).count();
    if count < 3 {
        return None;
    }
    let info = trimmed[count..].trim();
    if ch == '`' && info.contains('`') {
        return None;
    }
    let lang = info.split_whitespace().next().unwrap_or("").to_string();
    Some((ch, count, lang))
}

fn is_fence_close(line: &str, ch: char, min_len: usize) -> bool {
    let trimmed = line.trim_start();
    let count = trimmed.chars().take_while(|c| *c == ch).count();
    count >= min_len && trimmed[count..].trim().is_empty()
}

fn parse_heading(trimmed: &str) -> Option<(usize, &str)> {
    if !trimmed.starts_with('#') {
        return None;
    }
    let level = trimmed.chars().take_while(|c| *c == '#').count();
    if level == 0 || level > 6 {
        return None;
    }
    let rest = trimmed[level..].trim();
    if rest.is_empty() {
        None
    } else {
        Some((level, rest))
    }
}

fn strip_bullet_prefix(trimmed: &str) -> Option<&str> {
    for p in ["- ", "* ", "+ "] {
        if let Some(rest) = trimmed.strip_prefix(p) {
            return Some(rest);
        }
    }
    None
}

fn strip_numbered_prefix(trimmed: &str) -> Option<(&str, &str)> {
    let dot_idx = trimmed.find(". ")?;
    if dot_idx == 0 || dot_idx > 4 {
        return None;
    }
    if trimmed[..dot_idx].chars().all(|c| c.is_ascii_digit()) {
        Some((&trimmed[..=dot_idx], trimmed[dot_idx + 2..].trim_start()))
    } else {
        None
    }
}

fn is_table_separator_row(trimmed: &str) -> bool {
    trimmed.starts_with('|')
        && trimmed.contains('-')
        && trimmed
            .chars()
            .all(|c| matches!(c, '|' | '-' | ':' | ' ' | '\t'))
}

fn split_table_row(trimmed: &str) -> Vec<String> {
    let inner = trimmed.trim_matches('|');
    inner.split('|').map(|c| c.trim().to_string()).collect()
}
