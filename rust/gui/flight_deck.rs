use crate::gui::theme::{
    draw_pill_badge, phase_color, provider_color, tint_bg, StudioPalette,
};
use crate::orchestration::StageFlightController;
use egui::{CornerRadius, FontId, RichText, Stroke, Ui};

/// Renders the Live Request Delivery & Self-Healing Flight Deck strip above the main output tabs.
/// Shows real-time delivery acknowledgment (`SENDING` -> `DELIVERED` -> `ACKED` -> `ACTIVE`),
/// streamed KB, heartbeat freshness, and a 1-click `↻ Self-Heal` button on any active stage.
pub fn render_flight_deck(
    ui: &mut Ui,
    flight: &StageFlightController,
    is_running: bool,
    pal: &StudioPalette,
) {
    let snapshots = flight.snapshots();
    if snapshots.is_empty() {
        return;
    }

    egui::Frame::new()
        .fill(pal.bg_panel)
        .stroke(Stroke::new(1.0_f32, pal.border))
        .corner_radius(CornerRadius::same(8))
        .inner_margin(egui::Margin::symmetric(10, 7))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                let header_dot = if is_running { pal.success } else { pal.text_muted };
                ui.label(RichText::new("●").color(header_dot).size(12.0));
                ui.label(
                    RichText::new("LIVE FLIGHT DECK · REQUEST DELIVERY & SELF-HEALING MONITOR")
                        .font(FontId::proportional(11.5))
                        .strong()
                        .color(pal.text_muted),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let done_count = snapshots
                        .iter()
                        .filter(|s| !s.phase.is_in_flight())
                        .count();
                    ui.label(
                        RichText::new(format!("{}/{} stages settled", done_count, snapshots.len()))
                            .size(11.5)
                            .color(pal.text_muted),
                    );
                });
            });

            ui.add_space(3.0);

            for snap in &snapshots {
                let p_col = provider_color(snap.provider, pal.dark);
                let ph_col = phase_color(snap.phase, pal);

                egui::Frame::new()
                    .fill(pal.bg_card)
                    .stroke(Stroke::new(1.0_f32, pal.border))
                    .corner_radius(CornerRadius::same(6))
                    .inner_margin(egui::Margin::symmetric(8, 4))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            draw_pill_badge(
                                ui,
                                snap.phase.badge_text(),
                                ph_col,
                                tint_bg(ph_col, pal.dark),
                            );

                            ui.label(
                                RichText::new(snap.provider.short_name())
                                    .color(p_col)
                                    .strong()
                                    .size(12.5),
                            );
                            ui.label(
                                RichText::new(&snap.stage_name)
                                    .color(pal.text_primary)
                                    .strong()
                                    .size(12.5),
                            );

                            if snap.attempt > 1 {
                                draw_pill_badge(
                                    ui,
                                    &format!("try {}/{}", snap.attempt, snap.max_attempts),
                                    pal.warning,
                                    tint_bg(pal.warning, pal.dark),
                                );
                            }

                            if !snap.active_file.is_empty() && snap.phase.is_in_flight() {
                                ui.label(
                                    RichText::new(format!("[{}]", snap.active_file))
                                        .monospace()
                                        .size(11.5)
                                        .color(pal.accent),
                                );
                            }

                            ui.label(
                                RichText::new(&snap.status_detail)
                                    .size(11.8)
                                    .color(pal.text_muted),
                            );

                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if snap.can_manual_self_heal && is_running {
                                        let heal_btn = ui.add(
                                            egui::Button::new(
                                                RichText::new("↻ Self-Heal")
                                                    .size(11.5)
                                                    .color(pal.warning)
                                                    .strong(),
                                            )
                                            .stroke(Stroke::new(1.0_f32, pal.warning)),
                                        );
                                        if heal_btn
                                            .on_hover_text(
                                                "Immediately cancel this attempt and trigger self-healed retry / healthy model failover",
                                            )
                                            .clicked()
                                        {
                                            flight.trigger_manual_self_heal(&snap.stage_id);
                                        }
                                    }

                                    let secs = snap.elapsed_ms as f64 / 1000.0;
                                    let kb = snap.bytes_received as f64 / 1024.0;
                                    let hb_secs = snap.since_last_heartbeat_ms / 1000;
                                    let telemetry = if snap.phase.is_in_flight() {
                                        format!("{kb:.1} KB · hb {hb_secs}s · {secs:.1}s")
                                    } else {
                                        format!("{kb:.1} KB · {secs:.1}s")
                                    };
                                    let hb_color = if snap.phase.is_in_flight() && hb_secs >= 25 {
                                        pal.warning
                                    } else {
                                        pal.text_muted
                                    };
                                    ui.label(
                                        RichText::new(telemetry)
                                            .monospace()
                                            .size(11.2)
                                            .color(hb_color),
                                    );
                                },
                            );
                        });
                    });
            }
        });
}
