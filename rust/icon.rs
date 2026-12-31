use egui::IconData;
use std::fs::File;
use std::io::BufWriter;
use std::path::Path;

pub fn generate_app_icon_rgba(size: u32) -> Vec<u8> {
    let mut buf = vec![0u8; (size * size * 4) as usize];
    let s = size as f32;
    let center = s * 0.5;
    let half = s * 0.46;
    let corner_r = s * 0.22;

    // Tri-model node centers: Top (Gemini blue), Bottom-Left (Claude coral), Bottom-Right (ChatGPT emerald)
    let nodes: [(f32, f32, [f32; 3]); 3] = [
        (s * 0.50, s * 0.27, [91.0, 156.0, 246.0]),
        (s * 0.29, s * 0.66, [229.0, 142.0, 91.0]),
        (s * 0.71, s * 0.66, [40.0, 199.0, 128.0]),
    ];
    let node_r = s * 0.115;

    for y in 0..size {
        for x in 0..size {
            let px = x as f32 + 0.5;
            let py = y as f32 + 0.5;

            // Signed distance to rounded squircle
            let dx = (px - center).abs() - (half - corner_r);
            let dy = (py - center).abs() - (half - corner_r);
            let dist_sq = dx.max(0.0).hypot(dy.max(0.0)) + dx.min(0.0).max(dy.min(0.0)) - corner_r;

            let idx = ((y * size + x) * 4) as usize;
            if dist_sq > 1.0 {
                continue;
            }
            let bg_alpha = (0.5 - dist_sq).clamp(0.0, 1.0);

            // Subtle diagonal dark slate gradient
            let grad = ((px + py) / (2.0 * s)).clamp(0.0, 1.0);
            let mut r = 18.0 + grad * 14.0;
            let mut g = 22.0 + grad * 18.0;
            let mut b = 34.0 + grad * 26.0;

            // Subtle inner border highlight
            if dist_sq > -2.2 {
                let border_t = (1.0 - (-dist_sq / 2.2)).clamp(0.0, 1.0) * 0.35;
                r = r * (1.0 - border_t) + 120.0 * border_t;
                g = g * (1.0 - border_t) + 150.0 * border_t;
                b = b * (1.0 - border_t) + 215.0 * border_t;
            }

            // Draw glowing edges connecting the 3 model nodes
            for pair in [(0, 1), (1, 2), (2, 0)] {
                let (ax, ay, ac) = nodes[pair.0];
                let (bx, by, bc) = nodes[pair.1];
                let (d_seg, t_seg) = point_segment_distance(px, py, ax, ay, bx, by);
                let line_w = s * 0.024;
                if d_seg < line_w + 1.5 {
                    let cov = ((line_w + 0.8 - d_seg).clamp(0.0, 1.0)) * 0.82;
                    let lc = [
                        ac[0] * (1.0 - t_seg) + bc[0] * t_seg,
                        ac[1] * (1.0 - t_seg) + bc[1] * t_seg,
                        ac[2] * (1.0 - t_seg) + bc[2] * t_seg,
                    ];
                    r = r * (1.0 - cov) + lc[0] * cov;
                    g = g * (1.0 - cov) + lc[1] * cov;
                    b = b * (1.0 - cov) + lc[2] * cov;
                }
            }

            // Center synthesis hub
            let hub_d = (px - s * 0.50).hypot(py - s * 0.53);
            let hub_r = s * 0.055;
            if hub_d < hub_r + 1.2 {
                let cov = (hub_r + 0.6 - hub_d).clamp(0.0, 1.0);
                r = r * (1.0 - cov) + 238.0 * cov;
                g = g * (1.0 - cov) + 243.0 * cov;
                b = b * (1.0 - cov) + 255.0 * cov;
            }

            // Draw the 3 provider nodes + soft radial glow
            for &(nx, ny, col) in &nodes {
                let nd = (px - nx).hypot(py - ny);
                if nd < node_r * 1.85 {
                    let glow = ((1.0 - nd / (node_r * 1.85)).clamp(0.0, 1.0)).powi(2) * 0.28;
                    r = (r + col[0] * glow).min(255.0);
                    g = (g + col[1] * glow).min(255.0);
                    b = (b + col[2] * glow).min(255.0);
                }
                if nd < node_r + 1.0 {
                    let cov = (node_r + 0.5 - nd).clamp(0.0, 1.0);
                    r = r * (1.0 - cov) + col[0] * cov;
                    g = g * (1.0 - cov) + col[1] * cov;
                    b = b * (1.0 - cov) + col[2] * cov;
                }
                // Crisp inner core
                let core_r = node_r * 0.42;
                if nd < core_r + 1.0 {
                    let cov = (core_r + 0.5 - nd).clamp(0.0, 1.0) * 0.85;
                    r = r * (1.0 - cov) + 250.0 * cov;
                    g = g * (1.0 - cov) + 252.0 * cov;
                    b = b * (1.0 - cov) + 255.0 * cov;
                }
            }

            buf[idx] = r.round().clamp(0.0, 255.0) as u8;
            buf[idx + 1] = g.round().clamp(0.0, 255.0) as u8;
            buf[idx + 2] = b.round().clamp(0.0, 255.0) as u8;
            buf[idx + 3] = (bg_alpha * 255.0).round().clamp(0.0, 255.0) as u8;
        }
    }
    buf
}

fn point_segment_distance(px: f32, py: f32, ax: f32, ay: f32, bx: f32, by: f32) -> (f32, f32) {
    let vx = bx - ax;
    let vy = by - ay;
    let len_sq = vx * vx + vy * vy;
    if len_sq <= f32::EPSILON {
        return ((px - ax).hypot(py - ay), 0.0);
    }
    let t = (((px - ax) * vx + (py - ay) * vy) / len_sq).clamp(0.0, 1.0);
    let proj_x = ax + t * vx;
    let proj_y = ay + t * vy;
    ((px - proj_x).hypot(py - proj_y), t)
}

pub fn build_eframe_icon_data() -> IconData {
    let size = 128u32;
    IconData {
        rgba: generate_app_icon_rgba(size),
        width: size,
        height: size,
    }
}

pub fn export_icon_png(path: &Path, size: u32) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Failed creating icon parent directory: {e}"))?;
    }
    let file =
        File::create(path).map_err(|e| format!("Failed creating '{}': {e}", path.display()))?;
    let w = BufWriter::new(file);
    let mut encoder = png::Encoder::new(w, size, size);
    encoder.set_color(png::ColorType::Rgba);
    encoder.set_depth(png::BitDepth::Eight);
    let mut writer = encoder
        .write_header()
        .map_err(|e| format!("Failed writing PNG header: {e}"))?;
    let rgba = generate_app_icon_rgba(size);
    writer
        .write_image_data(&rgba)
        .map_err(|e| format!("Failed writing PNG image data: {e}"))?;
    Ok(())
}
