#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_VERSION="1.6.3"
JAR_NAME="tri-model-studio-${APP_VERSION}.jar"
OUT_DIR="$ROOT_DIR/build/native-app"
STAGE_INPUT="$ROOT_DIR/build/studio/jpackage-input"
ICON_PNG="$ROOT_DIR/build/studio/tri-model-icon-256.png"

PACKAGE_TYPE="${1:-app-image}" # app-image (default), dmg, pkg, exe, msi, deb, rpm

is_java_21_plus() {
  local bin="$1"
  [[ -x "$bin" ]] || return 1
  local ver major
  ver="$("$bin" -version 2>&1 | head -n 1 || true)"
  major="$(printf '%s\n' "$ver" | sed -E 's/^[^0-9]*([0-9]+).*/\1/' || true)"
  [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 ))
}

is_jpackage_21_plus() {
  local bin="$1"
  [[ -x "$bin" ]] || return 1
  local ver major
  ver="$("$bin" --version 2>&1 | head -n 1 || true)"
  major="$(printf '%s\n' "$ver" | sed -E 's/^[^0-9]*([0-9]+).*/\1/' || true)"
  [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 ))
}

find_java21_home() {
  local cand
  if [[ -n "${JAVA_HOME:-}" ]] && is_java_21_plus "$JAVA_HOME/bin/java"; then
    echo "$JAVA_HOME"
    return 0
  fi
  if [[ -x "/usr/libexec/java_home" ]]; then
    cand="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
    if [[ -n "$cand" ]] && is_java_21_plus "$cand/bin/java"; then
      echo "$cand"
      return 0
    fi
  fi
  for cand in \
    "${PYCHARM_APP:-/Applications/PyCharm.app}/Contents/jbr/Contents/Home" \
    "/Applications/PyCharm CE.app/Contents/jbr/Contents/Home" \
    "$HOME/Applications/PyCharm.app/Contents/jbr/Contents/Home" \
    "$HOME/Applications/PyCharm CE.app/Contents/jbr/Contents/Home" \
    "/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home" \
    "/Applications/IntelliJ IDEA CE.app/Contents/jbr/Contents/Home" \
    "/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk" \
    "/opt/homebrew/opt/openjdk@21" \
    "/usr/local/opt/openjdk" \
    "/usr/local/opt/openjdk@21" \
    /Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/.sdkman/candidates/java/*; do
    if [[ -d "$cand" ]] && is_java_21_plus "$cand/bin/java"; then
      echo "$cand"
      return 0
    fi
  done
  if command -v java >/dev/null 2>&1 && is_java_21_plus "$(command -v java)"; then
    cand="$(command -v java)"
    if command -v python3 >/dev/null 2>&1; then
      python3 -c 'import os,sys; print(os.path.dirname(os.path.dirname(os.path.realpath(sys.argv[1]))))' "$cand"
      return 0
    fi
    echo "$(cd "$(dirname "$cand")/.." && pwd)"
    return 0
  fi
  return 1
}

DETECTED_JAVA_HOME="$(find_java21_home || true)"
if [[ -z "$DETECTED_JAVA_HOME" ]]; then
  echo "ERROR: Java 21+ not found. Install OpenJDK 21+ (e.g. 'brew install openjdk@21') or PyCharm 2024.2+." >&2
  exit 1
fi

JAVA_BIN="$DETECTED_JAVA_HOME/bin/java"
JPACKAGE=""
for jp_cand in \
  "$DETECTED_JAVA_HOME/bin/jpackage" \
  "/opt/homebrew/opt/openjdk/bin/jpackage" \
  "/opt/homebrew/opt/openjdk@21/bin/jpackage" \
  "/usr/local/opt/openjdk/bin/jpackage" \
  "/usr/local/opt/openjdk@21/bin/jpackage" \
  "$(command -v jpackage 2>/dev/null || true)"; do
  if [[ -n "$jp_cand" ]] && is_jpackage_21_plus "$jp_cand"; then
    JPACKAGE="$jp_cand"
    break
  fi
done

"$ROOT_DIR/scripts/build-app.sh"

rm -rf "$STAGE_INPUT" "$OUT_DIR"
mkdir -p "$STAGE_INPUT" "$OUT_DIR"
cp "$ROOT_DIR/build/distributions/$JAR_NAME" "$STAGE_INPUT/$JAR_NAME"

# Generate 256x256 PNG application icon directly from DesktopTheme vector renderer
"$JAVA_BIN" -Djava.awt.headless=true -jar "$STAGE_INPUT/$JAR_NAME" --export-icon "$ICON_PNG"

UNAME_S="$(uname -s)"
APP_DISPLAY_NAME="Tri-Model AI Studio"
ICON_ARGS=()
ICNS_OUT="$ROOT_DIR/build/studio/TriModel.icns"

if [[ "$UNAME_S" == "Linux" && -f "$ICON_PNG" ]]; then
  APP_DISPLAY_NAME="tri-model-studio"
  ICON_ARGS=(--icon "$ICON_PNG")
elif [[ "$UNAME_S" == "Darwin" ]]; then
  if command -v sips >/dev/null 2>&1 && command -v iconutil >/dev/null 2>&1; then
    ICONSET_DIR="$ROOT_DIR/build/studio/TriModel.iconset"
    rm -rf "$ICONSET_DIR" "$ICNS_OUT"
    mkdir -p "$ICONSET_DIR"
    for sz in 16 32 128 256; do
      sips -z "$sz" "$sz" "$ICON_PNG" --out "$ICONSET_DIR/icon_${sz}x${sz}.png" >/dev/null
      sz2=$((sz * 2))
      sips -z "$sz2" "$sz2" "$ICON_PNG" --out "$ICONSET_DIR/icon_${sz}x${sz}@2x.png" >/dev/null
    done
    iconutil -c icns "$ICONSET_DIR" -o "$ICNS_OUT"
    ICON_ARGS=(--icon "$ICNS_OUT")
  fi
fi

if [[ -n "$JPACKAGE" ]]; then
  echo "==> Packaging native standalone desktop application ($PACKAGE_TYPE) with jpackage ($("$JPACKAGE" --version 2>&1 | head -n 1))..."
  "$JPACKAGE" \
    --type "$PACKAGE_TYPE" \
    --name "$APP_DISPLAY_NAME" \
    --app-version "$APP_VERSION" \
    --vendor "Oto Abaiadze" \
    --description "Native desktop multi-model AI engineering studio for Claude, ChatGPT, and Gemini" \
    --input "$STAGE_INPUT" \
    --main-jar "$JAR_NAME" \
    --main-class "io.github.obelisk121.trimodel.app.TriModelStudioApp" \
    --add-modules "java.base,java.desktop,java.net.http,java.logging,jdk.httpserver,jdk.crypto.ec" \
    --java-options "-Xms32m -Xmx256m -XX:+UseG1GC -XX:+UseStringDeduplication -XX:G1PeriodicGCInterval=15000 -XX:G1PeriodicGCSystemLoadThreshold=0.0 -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:ReservedCodeCacheSize=48m -Xss512k" \
    --dest "$OUT_DIR" \
    ${ICON_ARGS[@]+"${ICON_ARGS[@]}"}
elif [[ "$UNAME_S" == "Darwin" ]]; then
  # Fallback macOS native .app bundle builder when running on PyCharm's bundled JBR 21+ (which omits jpackage)
  echo "==> Building native macOS application bundle ($APP_DISPLAY_NAME.app)..."
  APP_BUNDLE="$OUT_DIR/$APP_DISPLAY_NAME.app"
  mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Resources"
  cp "$STAGE_INPUT/$JAR_NAME" "$APP_BUNDLE/Contents/Resources/$JAR_NAME"
  if [[ -f "$ICNS_OUT" ]]; then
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
  <string>TriModelAIStudio</string>
  <key>CFBundleIconFile</key>
  <string>TriModel.icns</string>
  <key>NSHighResolutionCapable</key>
  <true/>
</dict>
</plist>
EOF

  cat > "$APP_BUNDLE/Contents/MacOS/TriModelAIStudio" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
CONTENTS_DIR="$(cd "$(dirname "$0")/.." && pwd)"
RES_DIR="$CONTENTS_DIR/Resources"
JAR_FILE="$(ls "$RES_DIR"/tri-model-studio-*.jar | head -n 1)"

# Ensure common macOS CLI install paths (Homebrew, npm global, local bin) are visible when launched from Finder
export PATH="/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin:$HOME/.npm-global/bin:$PATH"

is_java_21_plus() {
  local bin="$1"
  [[ -x "$bin" ]] || return 1
  local ver major
  ver="$("$bin" -version 2>&1 | head -n 1 || true)"
  major="$(printf '%s\n' "$ver" | sed -E 's/^[^0-9]*([0-9]+).*/\1/' || true)"
  [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 ))
}

JAVA_EXEC=""
if [[ -n "${JAVA_HOME:-}" ]] && is_java_21_plus "$JAVA_HOME/bin/java"; then
  JAVA_EXEC="$JAVA_HOME/bin/java"
elif [[ -x "/usr/libexec/java_home" ]]; then
  JH="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
  if [[ -n "$JH" ]] && is_java_21_plus "$JH/bin/java"; then
    JAVA_EXEC="$JH/bin/java"
  fi
fi
if [[ -z "$JAVA_EXEC" ]]; then
  for cand in \
    "/Applications/PyCharm.app/Contents/jbr/Contents/Home" \
    "/Applications/PyCharm CE.app/Contents/jbr/Contents/Home" \
    "$HOME/Applications/PyCharm.app/Contents/jbr/Contents/Home" \
    "$HOME/Applications/PyCharm CE.app/Contents/jbr/Contents/Home" \
    "/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home" \
    "/Applications/IntelliJ IDEA CE.app/Contents/jbr/Contents/Home" \
    "/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk" \
    "/opt/homebrew/opt/openjdk@21" \
    "/usr/local/opt/openjdk" \
    "/usr/local/opt/openjdk@21" \
    /Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/.sdkman/candidates/java/*; do
    if [[ -d "$cand" ]] && is_java_21_plus "$cand/bin/java"; then
      JAVA_EXEC="$cand/bin/java"
      break
    fi
  done
fi
if [[ -z "$JAVA_EXEC" ]] && command -v java >/dev/null 2>&1 && is_java_21_plus "$(command -v java)"; then
  JAVA_EXEC="$(command -v java)"
fi
if [[ -z "$JAVA_EXEC" ]]; then
  osascript -e 'display alert "Java 21+ Required" message "Install OpenJDK 21+ (brew install openjdk@21) or PyCharm 2024.2+ to run Tri-Model AI Studio."' >/dev/null 2>&1 || true
  exit 1
fi

ICON_FLAG=()
if [[ -f "$RES_DIR/TriModel.icns" ]]; then
  ICON_FLAG=("-Xdock:icon=$RES_DIR/TriModel.icns")
fi

JVM_MEM_FLAGS=(
  "-Xms32m"
  "-Xmx256m"
  "-XX:+UseG1GC"
  "-XX:+UseStringDeduplication"
  "-XX:G1PeriodicGCInterval=15000"
  "-XX:G1PeriodicGCSystemLoadThreshold=0.0"
  "-XX:MinHeapFreeRatio=10"
  "-XX:MaxHeapFreeRatio=30"
  "-XX:MaxMetaspaceSize=96m"
  "-XX:CompressedClassSpaceSize=32m"
  "-XX:ReservedCodeCacheSize=48m"
  "-Xss512k"
)

exec "$JAVA_EXEC" "${JVM_MEM_FLAGS[@]}" "-Xdock:name=Tri-Model AI Studio" -Dapple.laf.useScreenMenuBar=true ${ICON_FLAG[@]+"${ICON_FLAG[@]}"} -jar "$JAR_FILE" "$@"
EOF
  chmod +x "$APP_BUNDLE/Contents/MacOS/TriModelAIStudio"

  if [[ "$PACKAGE_TYPE" == "dmg" ]] && command -v hdiutil >/dev/null 2>&1; then
    DMG_OUT="$OUT_DIR/Tri-Model-AI-Studio-${APP_VERSION}.dmg"
    rm -f "$DMG_OUT"
    hdiutil create -volname "Tri-Model AI Studio" -srcfolder "$APP_BUNDLE" -ov -format UDZO "$DMG_OUT" >/dev/null
  fi
else
  echo "ERROR: 'jpackage' (JDK 21+) not found. Install a full OpenJDK 21+ distribution." >&2
  exit 1
fi

echo "==> SUCCESS! Native standalone desktop application created under:"
ls -1d "$OUT_DIR"/*
