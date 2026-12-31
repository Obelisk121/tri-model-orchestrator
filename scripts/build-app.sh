#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_NAME="tri-model-studio"
APP_VERSION="2.0.0"

find_cargo_bin() {
  if command -v cargo >/dev/null 2>&1; then
    command -v cargo
    return 0
  fi
  for cand in \
    "$HOME/.cargo/bin/cargo" \
    "/opt/homebrew/bin/cargo" \
    "/usr/local/bin/cargo"; do
    if [[ -x "$cand" ]]; then
      echo "$cand"
      return 0
    fi
  done
  return 1
}

CARGO_BIN="$(find_cargo_bin || true)"
if [[ -z "$CARGO_BIN" ]]; then
  echo "ERROR: Rust toolchain ('cargo') was not found." >&2
  echo "Install Rust in one command: curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh" >&2
  exit 1
fi

CARGO_DIR="$(dirname "$CARGO_BIN")"
export PATH="$CARGO_DIR:$PATH"

echo "==> Using Rust toolchain: $("$CARGO_BIN" --version) ($(command -v rustc >/dev/null 2>&1 && rustc --version || echo 'rustc'))"
echo "==> Building Pure-Rust Native Desktop App ($APP_NAME v$APP_VERSION) in --release mode (Zero Java/JVM)..."

"$CARGO_BIN" build --release --manifest-path "$ROOT_DIR/Cargo.toml"

EXE_EXT=""
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE_EXT=".exe" ;;
esac

BUILT_BIN="$ROOT_DIR/target/release/${APP_NAME}${EXE_EXT}"
DIST_DIR="$ROOT_DIR/build/distributions"
OUT_BIN="$DIST_DIR/${APP_NAME}${EXE_EXT}"

mkdir -p "$DIST_DIR"
# Always unlink before copying on macOS Apple Silicon so cp never overwrites an existing Mach-O vnode in-place (which triggers SIGKILL / Killed: 9)
rm -f "$OUT_BIN"
cp "$BUILT_BIN" "$OUT_BIN"
chmod +x "$OUT_BIN"

if [[ "$(uname -s)" == "Darwin" ]]; then
  if command -v codesign >/dev/null 2>&1; then
    codesign --force --sign - "$OUT_BIN" >/dev/null 2>&1 || true
  fi

  # Also maintain an up-to-date macOS .app bundle so ./scripts/run-app.sh runs with
  # CFBundlePackageType=APPL (Role: Foreground) and NSHighResolutionCapable=true across mixed Retina/QHD displays.
  APP_BUNDLE="$ROOT_DIR/build/native-app/Tri-Model AI Studio.app"
  mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"
  rm -f "$APP_BUNDLE/Contents/MacOS/$APP_NAME"
  cp "$OUT_BIN" "$APP_BUNDLE/Contents/MacOS/$APP_NAME"
  chmod +x "$APP_BUNDLE/Contents/MacOS/$APP_NAME"

  cat > "$APP_BUNDLE/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>Tri-Model AI Studio</string>
  <key>CFBundleDisplayName</key>
  <string>Tri-Model AI Studio</string>
  <key>CFBundleIdentifier</key>
  <string>io.github.obelisk121.trimodel.studio</string>
  <key>CFBundleVersion</key>
  <string>${APP_VERSION}</string>
  <key>CFBundleShortVersionString</key>
  <string>${APP_VERSION}</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>CFBundleExecutable</key>
  <string>${APP_NAME}</string>
  <key>CFBundleIconFile</key>
  <string>TriModel.icns</string>
  <key>LSMinimumSystemVersion</key>
  <string>12.0</string>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSSupportsAutomaticGraphicsSwitching</key>
  <true/>
</dict>
</plist>
EOF

  if command -v codesign >/dev/null 2>&1; then
    codesign --force --sign - "$APP_BUNDLE/Contents/MacOS/$APP_NAME" >/dev/null 2>&1 || true
    codesign --force --deep --sign - "$APP_BUNDLE" >/dev/null 2>&1 || true
  fi
fi

BIN_SIZE="$(du -h "$OUT_BIN" | awk '{print $1}')"
echo "==> SUCCESS! Pure-Rust native desktop binary ($BIN_SIZE, zero JVM required) ready at:"
echo "    $OUT_BIN"
echo "    Launch desktop window: ./scripts/run-app.sh"
echo "    Package native OS app (.app / .dmg / Linux bundle): ./scripts/package-desktop-app.sh"
