#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_VERSION="2.0.0"
APP_BIN_NAME="tri-model-studio"
APP_DISPLAY_NAME="Tri-Model AI Studio"
OUT_DIR="$ROOT_DIR/build/native-app"
STAGE_DIR="$ROOT_DIR/build/studio"
ICON_PNG="$STAGE_DIR/tri-model-icon-512.png"
PACKAGE_TYPE="${1:-app-image}" # app-image (default) or dmg (macOS)

"$ROOT_DIR/scripts/build-app.sh"

NATIVE_BIN="$ROOT_DIR/build/distributions/$APP_BIN_NAME"
rm -rf "$STAGE_DIR" "$OUT_DIR"
mkdir -p "$STAGE_DIR" "$OUT_DIR"

echo "==> Exporting high-DPI 512x512 PNG application icon from Pure-Rust binary..."
"$NATIVE_BIN" --export-icon "$ICON_PNG" 512

UNAME_S="$(uname -s)"

if [[ "$UNAME_S" == "Darwin" ]]; then
  echo "==> Assembling native macOS application bundle ($APP_DISPLAY_NAME.app — 100% Pure Rust Mach-O, zero Java)..."
  APP_BUNDLE="$OUT_DIR/$APP_DISPLAY_NAME.app"
  rm -rf "$APP_BUNDLE"
  mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"

  rm -f "$APP_BUNDLE/Contents/MacOS/$APP_BIN_NAME"
  cp "$NATIVE_BIN" "$APP_BUNDLE/Contents/MacOS/$APP_BIN_NAME"
  chmod +x "$APP_BUNDLE/Contents/MacOS/$APP_BIN_NAME"

  ICNS_OUT="$STAGE_DIR/TriModel.icns"
  if command -v sips >/dev/null 2>&1 && command -v iconutil >/dev/null 2>&1; then
    ICONSET_DIR="$STAGE_DIR/TriModel.iconset"
    mkdir -p "$ICONSET_DIR"
    for sz in 16 32 128 256; do
      sips -z "$sz" "$sz" "$ICON_PNG" --out "$ICONSET_DIR/icon_${sz}x${sz}.png" >/dev/null
      sz2=$((sz * 2))
      sips -z "$sz2" "$sz2" "$ICON_PNG" --out "$ICONSET_DIR/icon_${sz}x${sz}@2x.png" >/dev/null
    done
    iconutil -c icns "$ICONSET_DIR" -o "$ICNS_OUT"
    cp "$ICNS_OUT" "$APP_BUNDLE/Contents/Resources/TriModel.icns"
  fi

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
  <string>${APP_BIN_NAME}</string>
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
    codesign --force --sign - "$APP_BUNDLE/Contents/MacOS/$APP_BIN_NAME" >/dev/null 2>&1 || true
    codesign --force --deep --sign - "$APP_BUNDLE" >/dev/null 2>&1 || true
  fi

  if [[ "$PACKAGE_TYPE" == "dmg" ]] && command -v hdiutil >/dev/null 2>&1; then
    DMG_OUT="$OUT_DIR/Tri-Model-AI-Studio-${APP_VERSION}.dmg"
    rm -f "$DMG_OUT"
    hdiutil create -volname "Tri-Model AI Studio" -srcfolder "$APP_BUNDLE" -ov -format UDZO "$DMG_OUT" >/dev/null
  fi
else
  echo "==> Assembling native Linux desktop bundle ($OUT_DIR/$APP_BIN_NAME — 100% Pure Rust ELF, zero Java)..."
  BUNDLE_DIR="$OUT_DIR/$APP_BIN_NAME"
  mkdir -p "$BUNDLE_DIR"
  rm -f "$BUNDLE_DIR/$APP_BIN_NAME"
  cp "$NATIVE_BIN" "$BUNDLE_DIR/$APP_BIN_NAME"
  chmod +x "$BUNDLE_DIR/$APP_BIN_NAME"
  cp "$ICON_PNG" "$BUNDLE_DIR/$APP_BIN_NAME.png"

  cat > "$BUNDLE_DIR/$APP_BIN_NAME.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Tri-Model AI Studio
Comment=Pure-Rust native desktop multi-model AI orchestrator for Claude, ChatGPT, and Gemini
Exec=${BUNDLE_DIR}/${APP_BIN_NAME}
Icon=${BUNDLE_DIR}/${APP_BIN_NAME}.png
Terminal=false
Categories=Development;IDE;
EOF
  chmod +x "$BUNDLE_DIR/$APP_BIN_NAME.desktop"
fi

echo "==> SUCCESS! Pure-Rust native desktop package ready under:"
ls -1d "$OUT_DIR"/*
