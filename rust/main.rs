#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::path::PathBuf;
use tri_model_studio::gui::TriModelStudioApp;
use tri_model_studio::icon::{build_eframe_icon_data, export_icon_png};

const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut initial_workspace: Option<String> = None;
    let mut headless_check = false;

    let mut i = 0usize;
    while i < args.len() {
        match args[i].as_str() {
            "--version" | "-V" => {
                println!("Tri-Model AI Studio v{APP_VERSION} (Pure-Rust Native Desktop)");
                return;
            }
            "--help" | "-h" => {
                println!(
                    "Tri-Model AI Studio v{APP_VERSION} — Pure-Rust Native Multi-Model Desktop App\n\n\
                     Usage:\n  \
                       tri-model-studio [--workspace <DIR>]\n  \
                       tri-model-studio --export-icon <OUTPUT.png> [SIZE]\n  \
                       tri-model-studio --headless-check\n  \
                       tri-model-studio --version"
                );
                return;
            }
            "--headless-check" => {
                headless_check = true;
            }
            "--export-icon" => {
                let Some(out_path) = args.get(i + 1) else {
                    eprintln!("--export-icon requires an output PNG path");
                    std::process::exit(2);
                };
                let size: u32 = args
                    .get(i + 2)
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(512)
                    .clamp(32, 1024);
                if let Err(err) = export_icon_png(&PathBuf::from(out_path), size) {
                    eprintln!("Error exporting icon: {err}");
                    std::process::exit(1);
                }
                println!("Exported {size}x{size} icon to {out_path}");
                return;
            }
            "--workspace" | "-w" => {
                if let Some(dir) = args.get(i + 1) {
                    initial_workspace = Some(dir.clone());
                    i += 1;
                }
            }
            other if !other.starts_with('-') && initial_workspace.is_none() => {
                if PathBuf::from(other).is_dir() {
                    initial_workspace = Some(other.to_string());
                }
            }
            _ => {}
        }
        i += 1;
    }

    if headless_check {
        let app = TriModelStudioApp::new(initial_workspace.as_deref());
        println!(
            "HEADLESS_CHECK_OK version={APP_VERSION} sessions={} workspace='{}'",
            app.history_store.root.sessions.len(),
            app.config_store.state.workspace_root
        );
        return;
    }

    let viewport = egui::ViewportBuilder::default()
        .with_title("Tri-Model AI Studio")
        .with_app_id("dev.trimodel.studio")
        .with_inner_size([1420.0, 880.0])
        .with_min_inner_size([960.0, 620.0])
        .with_icon(build_eframe_icon_data());

    let native_options = eframe::NativeOptions {
        viewport,
        ..Default::default()
    };

    let ws_owned = initial_workspace;
    if let Err(err) = eframe::run_native(
        "Tri-Model AI Studio",
        native_options,
        Box::new(move |_cc| Ok(Box::new(TriModelStudioApp::new(ws_owned.as_deref())))),
    ) {
        eprintln!("Failed to launch Tri-Model AI Studio native desktop window: {err}");
        std::process::exit(1);
    }
}
