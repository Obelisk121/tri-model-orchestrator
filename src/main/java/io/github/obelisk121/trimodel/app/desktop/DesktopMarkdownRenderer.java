package io.github.obelisk121.trimodel.app.desktop;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java theme-aware Markdown-to-HTML renderer for the standalone desktop app's Swing JEditorPane.
 */
public final class DesktopMarkdownRenderer {
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*]+)\\*\\*");
    private static final Pattern ITALIC = Pattern.compile("(?<!\\*)\\*([^*]+)\\*(?!\\*)");
    private static final Pattern HR_LINE = Pattern.compile("^[-*_]{3,}$");
    private static final Pattern BULLET_LINE = Pattern.compile("^[-*+]\\s+.*");
    private static final Pattern NUMBERED_LINE = Pattern.compile("^\\d+\\.\\s+(.*)$");
    private static final Pattern TABLE_SEP_CHARS = Pattern.compile("[|:\\-\\s]");

    private DesktopMarkdownRenderer() {
    }

    public static String toHtmlDocument(String markdown, DesktopTheme theme) {
        boolean dark = theme == null || theme.dark;
        DesktopTheme t = theme == null ? DesktopTheme.DARK : theme;

        String bg = DesktopTheme.toHex(t.bgSurface);
        String fg = DesktopTheme.toHex(t.textPrimary);
        String muted = DesktopTheme.toHex(t.textMuted);
        String codeBg = DesktopTheme.toHex(t.bgCode);
        String border = DesktopTheme.toHex(t.borderSubtle);
        String accent = DesktopTheme.toHex(t.accentPrimary);
        String quoteBg = DesktopTheme.toHex(t.bgElevated);

        String body = renderBody(markdown == null ? "" : markdown);

        return "<html><head><style>"
                + "body { font-family: '" + t.fontSans.getFamily() + "', sans-serif; font-size: 12.5px; "
                + "color: " + fg + "; background-color: " + bg + "; margin: 12px 14px; line-height: 1.5; }"
                + "h1 { font-size: 16px; margin: 12px 0 6px 0; border-bottom: 1px solid " + border + "; padding-bottom: 4px; }"
                + "h2 { font-size: 14px; margin: 12px 0 5px 0; color: " + accent + "; }"
                + "h3 { font-size: 13px; margin: 10px 0 4px 0; }"
                + "h4 { font-size: 12px; margin: 8px 0 4px 0; color: " + muted + "; }"
                + "p { margin: 5px 0; }"
                + "ul, ol { margin: 4px 0 6px 20px; padding: 0; }"
                + "li { margin: 2px 0; }"
                + "code { font-family: '" + t.fontMono.getFamily() + "', monospace; font-size: 11.5px; "
                + "background-color: " + codeBg + "; padding: 1px 4px; }"
                + "pre { font-family: '" + t.fontMono.getFamily() + "', monospace; font-size: 11.5px; "
                + "background-color: " + codeBg + "; border: 1px solid " + border + "; padding: 8px 10px; margin: 6px 0; }"
                + ".code-lang { font-family: sans-serif; font-size: 10px; color: " + muted + "; "
                + "margin-top: 6px; margin-bottom: -4px; font-weight: bold; }"
                + "blockquote { margin: 6px 0; padding: 6px 10px; border-left: 3px solid " + accent + "; background-color: " + quoteBg + "; }"
                + "table { border-collapse: collapse; margin: 8px 0; width: 100%; }"
                + "th, td { border: 1px solid " + border + "; padding: 5px 8px; text-align: left; font-size: 11.5px; }"
                + "th { background-color: " + quoteBg + "; }"
                + "hr { border: 0; border-top: 1px solid " + border + "; margin: 10px 0; }"
                + ".badge-crit { color: #FFFFFF; background-color: " + (dark ? "#DC2626" : "#B91C1C") + "; padding: 1px 5px; font-weight: bold; }"
                + ".badge-warn { color: #FFFFFF; background-color: " + (dark ? "#D97706" : "#B45309") + "; padding: 1px 5px; font-weight: bold; }"
                + ".badge-ok { color: #FFFFFF; background-color: " + (dark ? "#059669" : "#047857") + "; padding: 1px 5px; font-weight: bold; }"
                + "</style></head><body>"
                + body
                + "</body></html>";
    }

    private static String renderBody(String markdown) {
        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        StringBuilder html = new StringBuilder();
        boolean inCodeBlock = false;
        StringBuilder codeBuf = new StringBuilder();
        boolean inUl = false;
        boolean inOl = false;
        List<String> tableLines = new ArrayList<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                closeLists(html, inUl, inOl);
                inUl = false;
                inOl = false;
                flushTable(html, tableLines);
                if (!inCodeBlock) {
                    inCodeBlock = true;
                    String codeLang = trimmed.substring(3).trim();
                    codeBuf.setLength(0);
                    if (!codeLang.isEmpty()) {
                        html.append("<div class='code-lang'>").append(escapeHtml(codeLang.toUpperCase())).append("</div>");
                    }
                } else {
                    html.append("<pre>").append(escapeHtml(codeBuf.toString())).append("</pre>");
                    inCodeBlock = false;
                }
                continue;
            }
            if (inCodeBlock) {
                codeBuf.append(line).append("\n");
                continue;
            }

            if (isTableRow(trimmed)) {
                closeLists(html, inUl, inOl);
                inUl = false;
                inOl = false;
                tableLines.add(trimmed);
                continue;
            } else if (!tableLines.isEmpty()) {
                flushTable(html, tableLines);
            }

            if (trimmed.isEmpty()) {
                closeLists(html, inUl, inOl);
                inUl = false;
                inOl = false;
                continue;
            }
            if (HR_LINE.matcher(trimmed).matches()) {
                closeLists(html, inUl, inOl);
                inUl = false;
                inOl = false;
                html.append("<hr/>");
                continue;
            }
            if (trimmed.startsWith("#### ")) {
                closeLists(html, inUl, inOl);
                inUl = inOl = false;
                html.append("<h4>").append(formatInline(trimmed.substring(5))).append("</h4>");
                continue;
            }
            if (trimmed.startsWith("### ")) {
                closeLists(html, inUl, inOl);
                inUl = inOl = false;
                html.append("<h3>").append(formatInline(trimmed.substring(4))).append("</h3>");
                continue;
            }
            if (trimmed.startsWith("## ")) {
                closeLists(html, inUl, inOl);
                inUl = inOl = false;
                html.append("<h2>").append(formatInline(trimmed.substring(3))).append("</h2>");
                continue;
            }
            if (trimmed.startsWith("# ")) {
                closeLists(html, inUl, inOl);
                inUl = inOl = false;
                html.append("<h1>").append(formatInline(trimmed.substring(2))).append("</h1>");
                continue;
            }
            if (trimmed.startsWith(">")) {
                closeLists(html, inUl, inOl);
                inUl = inOl = false;
                String quoteText = trimmed.substring(1).trim();
                html.append("<blockquote>").append(formatInline(quoteText)).append("</blockquote>");
                continue;
            }
            if (BULLET_LINE.matcher(trimmed).matches()) {
                if (inOl) {
                    html.append("</ol>");
                    inOl = false;
                }
                if (!inUl) {
                    html.append("<ul>");
                    inUl = true;
                }
                html.append("<li>").append(formatInline(trimmed.substring(2).trim())).append("</li>");
                continue;
            }
            Matcher numMatcher = NUMBERED_LINE.matcher(trimmed);
            if (numMatcher.matches()) {
                if (inUl) {
                    html.append("</ul>");
                    inUl = false;
                }
                if (!inOl) {
                    html.append("<ol>");
                    inOl = true;
                }
                html.append("<li>").append(formatInline(numMatcher.group(1).trim())).append("</li>");
                continue;
            }

            closeLists(html, inUl, inOl);
            inUl = inOl = false;
            html.append("<p>").append(formatInline(trimmed)).append("</p>");
        }

        if (inCodeBlock) {
            html.append("<pre>").append(escapeHtml(codeBuf.toString())).append("</pre>");
        }
        closeLists(html, inUl, inOl);
        flushTable(html, tableLines);
        return html.toString();
    }

    private static void closeLists(StringBuilder html, boolean inUl, boolean inOl) {
        if (inUl) html.append("</ul>");
        if (inOl) html.append("</ol>");
    }

    private static boolean isTableRow(String trimmed) {
        return trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() > 2;
    }

    private static boolean isSeparatorRow(String row) {
        String stripped = row.substring(1, row.length() - 1);
        return stripped.contains("-") && TABLE_SEP_CHARS.matcher(stripped).replaceAll("").isEmpty();
    }

    private static void flushTable(StringBuilder html, List<String> rows) {
        if (rows.isEmpty()) return;
        html.append("<table>");
        boolean headerDone = false;
        for (String row : rows) {
            if (isSeparatorRow(row)) continue;
            String inner = row.substring(1, row.length() - 1);
            String[] cells = inner.split("\\|", -1);
            html.append("<tr>");
            String tag = !headerDone ? "th" : "td";
            for (String c : cells) {
                html.append("<").append(tag).append(">")
                        .append(formatInline(c.trim()))
                        .append("</").append(tag).append(">");
            }
            html.append("</tr>");
            headerDone = true;
        }
        html.append("</table>");
        rows.clear();
    }

    private static String formatInline(String raw) {
        String escaped = escapeHtml(raw);
        List<String> codeSlots = new ArrayList<>();
        Matcher cm = INLINE_CODE.matcher(escaped);
        StringBuilder sb = new StringBuilder();
        while (cm.find()) {
            int idx = codeSlots.size();
            codeSlots.add("<code>" + cm.group(1) + "</code>");
            cm.appendReplacement(sb, "\u0000CODE" + idx + "\u0000");
        }
        cm.appendTail(sb);

        String s = sb.toString();
        s = BOLD.matcher(s).replaceAll("<b>$1</b>");
        s = ITALIC.matcher(s).replaceAll("<i>$1</i>");
        s = s.replace("[CRITICAL]", "<span class='badge-crit'>CRITICAL</span>")
                .replace("[HIGH]", "<span class='badge-warn'>HIGH</span>")
                .replace("[MAJOR]", "<span class='badge-warn'>MAJOR</span>")
                .replace("[DISPUTED]", "<span class='badge-crit'>DISPUTED</span>")
                .replace("[MISSING]", "<span class='badge-warn'>MISSING</span>")
                .replace("[UNPROVEN]", "<span class='badge-warn'>UNPROVEN</span>")
                .replace("[VERIFIED]", "<span class='badge-ok'>VERIFIED</span>")
                .replace("VERDICT: APPROVE", "<span class='badge-ok'>VERDICT: APPROVE</span>")
                .replace("VERDICT: REVISE", "<span class='badge-warn'>VERDICT: REVISE</span>");

        for (int i = 0; i < codeSlots.size(); i++) {
            s = s.replace("\u0000CODE" + i + "\u0000", codeSlots.get(i));
        }
        return s;
    }

    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
