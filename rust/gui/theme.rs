use crate::model::ModelProviderType;
use crate::orchestration::DeliveryPhase;
use egui::{Color32, CornerRadius, FontId, RichText, Stroke, Ui, Visuals};

#[derive(Debug, Clone, Copy)]
pub struct StudioPalette {
    pub dark: bool,
    pub bg_primary: Color32,
    pub bg_panel: Color32,
    pub bg_card: Color32,
    pub bg_code: Color32,
    pub border: Color32,
    pub text_primary: Color32,
    pub text_muted: Color32,
    pub accent: Color32,
    pub success: Color32,
    pub warning: Color32,
    pub danger: Color32,
    pub diff_add_bg: Color32,
    pub diff_add_fg: Color32,
    pub diff_del_bg: Color32,
    pub diff_del_fg: Color32,
    pub diff_hunk_fg: Color32,
}

impl StudioPalette {
    pub fn for_theme(dark: bool) -> Self {
        if dark {
            Self {
                dark: true,
                bg_primary: Color32::from_rgb(15, 18, 25),
                bg_panel: Color32::from_rgb(20, 24, 34),
                bg_card: Color32::from_rgb(27, 32, 45),
                bg_code: Color32::from_rgb(12, 15, 22),
                border: Color32::from_rgb(48, 57, 78),
                text_primary: Color32::from_rgb(232, 237, 247),
                text_muted: Color32::from_rgb(148, 160, 184),
                accent: Color32::from_rgb(88, 154, 248),
                success: Color32::from_rgb(44, 198, 128),
                warning: Color32::from_rgb(240, 174, 58),
                danger: Color32::from_rgb(238, 92, 92),
                diff_add_bg: Color32::from_rgba_premultiplied(20, 72, 44, 140),
                diff_add_fg: Color32::from_rgb(126, 238, 172),
                diff_del_bg: Color32::from_rgba_premultiplied(86, 26, 32, 140),
                diff_del_fg: Color32::from_rgb(252, 150, 154),
                diff_hunk_fg: Color32::from_rgb(112, 186, 255),
            }
        } else {
            Self {
                dark: false,
                bg_primary: Color32::from_rgb(246, 248, 252),
                bg_panel: Color32::from_rgb(238, 242, 248),
                bg_card: Color32::from_rgb(255, 255, 255),
                bg_code: Color32::from_rgb(241, 244, 250),
                border: Color32::from_rgb(203, 213, 228),
                text_primary: Color32::from_rgb(22, 29, 43),
                text_muted: Color32::from_rgb(95, 108, 133),
                accent: Color32::from_rgb(37, 99, 235),
                success: Color32::from_rgb(16, 148, 88),
                warning: Color32::from_rgb(196, 122, 14),
                danger: Color32::from_rgb(204, 45, 52),
                diff_add_bg: Color32::from_rgb(226, 249, 235),
                diff_add_fg: Color32::from_rgb(15, 108, 56),
                diff_del_bg: Color32::from_rgb(254, 231, 233),
                diff_del_fg: Color32::from_rgb(162, 30, 38),
                diff_hunk_fg: Color32::from_rgb(30, 96, 198),
            }
        }
    }
}

pub fn apply_studio_theme(ctx: &egui::Context, dark: bool) {
    let pal = StudioPalette::for_theme(dark);
    let mut visuals = if dark {
        Visuals::dark()
    } else {
        Visuals::light()
    };

    visuals.panel_fill = pal.bg_panel;
    visuals.window_fill = pal.bg_card;
    visuals.extreme_bg_color = pal.bg_code;
    visuals.faint_bg_color = pal.bg_card;
    visuals.code_bg_color = pal.bg_code;
    visuals.override_text_color = Some(pal.text_primary);

    let cr = CornerRadius::same(6);
    visuals.window_corner_radius = CornerRadius::same(10);
    visuals.widgets.noninteractive.bg_fill = pal.bg_card;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0_f32, pal.border);
    visuals.widgets.noninteractive.fg_stroke = Stroke::new(1.0_f32, pal.text_primary);
    visuals.widgets.noninteractive.corner_radius = cr;

    // Ensure inactive & disabled combo boxes / buttons always maintain dark-mode contrast!
    visuals.widgets.inactive.bg_fill = pal.bg_card;
    visuals.widgets.inactive.weak_bg_fill = pal.bg_card;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0_f32, pal.border);
    visuals.widgets.inactive.fg_stroke = Stroke::new(1.0_f32, pal.text_primary);
    visuals.widgets.inactive.corner_radius = cr;

    visuals.widgets.hovered.bg_fill = if dark {
        Color32::from_rgb(38, 46, 66)
    } else {
        Color32::from_rgb(228, 236, 250)
    };
    visuals.widgets.hovered.weak_bg_fill = visuals.widgets.hovered.bg_fill;
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.2_f32, pal.accent);
    visuals.widgets.hovered.fg_stroke = Stroke::new(1.2_f32, pal.text_primary);
    visuals.widgets.hovered.corner_radius = cr;

    visuals.widgets.active.bg_fill = pal.accent;
    visuals.widgets.active.weak_bg_fill = pal.accent;
    visuals.widgets.active.fg_stroke = Stroke::new(1.2_f32, Color32::WHITE);
    visuals.widgets.active.corner_radius = cr;

    visuals.selection.bg_fill = Color32::from_rgba_unmultiplied(
        pal.accent.r(),
        pal.accent.g(),
        pal.accent.b(),
        if dark { 85 } else { 55 },
    );
    visuals.selection.stroke = Stroke::new(1.2_f32, pal.accent);

    ctx.set_visuals(visuals);

    let mut style = (*ctx.style()).clone();
    style.spacing.item_spacing = egui::vec2(7.0, 6.0);
    style.spacing.button_padding = egui::vec2(9.0, 5.0);
    style.spacing.window_margin = egui::Margin::same(12);
    ctx.set_style(style);
}

pub fn provider_color(provider: ModelProviderType, dark: bool) -> Color32 {
    let [r, g, b] = provider.accent_rgb(dark);
    Color32::from_rgb(r, g, b)
}

pub fn phase_color(phase: DeliveryPhase, pal: &StudioPalette) -> Color32 {
    match phase {
        DeliveryPhase::Queued => pal.text_muted,
        DeliveryPhase::Sending | DeliveryPhase::Delivered => pal.accent,
        DeliveryPhase::Acknowledged | DeliveryPhase::Streaming => pal.success,
        DeliveryPhase::SelfHealing | DeliveryPhase::Failover => pal.warning,
        DeliveryPhase::Completed => pal.success,
        DeliveryPhase::Failed => pal.danger,
        DeliveryPhase::Cancelled => pal.text_muted,
    }
}

pub fn draw_pill_badge(ui: &mut Ui, text: &str, fg: Color32, bg: Color32) {
    egui::Frame::new()
        .fill(bg)
        .stroke(Stroke::new(1.0_f32, fg.gamma_multiply(0.45)))
        .corner_radius(CornerRadius::same(10))
        .inner_margin(egui::Margin::symmetric(7, 2))
        .show(ui, |ui| {
            ui.label(RichText::new(text).color(fg).font(FontId::proportional(11.5)).strong());
        });
}

pub fn tint_bg(color: Color32, dark: bool) -> Color32 {
    Color32::from_rgba_unmultiplied(
        color.r(),
        color.g(),
        color.b(),
        if dark { 38 } else { 28 },
    )
}

pub fn render_unified_diff(ui: &mut Ui, diff_text: &str, pal: &StudioPalette) {
    egui::Frame::new()
        .fill(pal.bg_code)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(6))
        .inner_margin(egui::Margin::same(8))
        .show(ui, |ui| {
            ui.style_mut().spacing.item_spacing.y = 1.0;
            for line in diff_text.lines() {
                let (fg, bg_opt) = if line.starts_with("+++") || line.starts_with("---") {
                    (pal.text_muted, None)
                } else if line.starts_with("@@") {
                    (pal.diff_hunk_fg, None)
                } else if line.starts_with('+') {
                    (pal.diff_add_fg, Some(pal.diff_add_bg))
                } else if line.starts_with('-') {
                    (pal.diff_del_fg, Some(pal.diff_del_bg))
                } else {
                    (pal.text_primary, None)
                };

                if let Some(bg) = bg_opt {
                    egui::Frame::new()
                        .fill(bg)
                        .inner_margin(egui::Margin::symmetric(4, 1))
                        .show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            ui.label(RichText::new(line).monospace().size(12.0).color(fg));
                        });
                } else {
                    ui.label(RichText::new(line).monospace().size(12.0).color(fg));
                }
            }
        });
}
