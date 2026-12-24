#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_NAME="tri-model-studio"
APP_VERSION="1.6.3"

is_javac_21_plus() {
  local bin="$1"
  [[ -x "$bin" ]] || return 1
  local ver major
  ver="$("$bin" -version 2>&1 | head -n 1 || true)"
  major="$(printf '%s\n' "$ver" | sed -E 's/^[^0-9]*([0-9]+).*/\1/' || true)"
  [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 ))
}

find_java21_home() {
  local cand
  if [[ -n "${JAVA_HOME:-}" ]] && is_javac_21_plus "$JAVA_HOME/bin/javac"; then
    echo "$JAVA_HOME"
    return 0
  fi
  if [[ -x "/usr/libexec/java_home" ]]; then
    cand="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
    if [[ -n "$cand" ]] && is_javac_21_plus "$cand/bin/javac"; then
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
    if [[ -d "$cand" ]] && is_javac_21_plus "$cand/bin/javac"; then
      echo "$cand"
      return 0
    fi
  done
  if command -v javac >/dev/null 2>&1 && is_javac_21_plus "$(command -v javac)"; then
    cand="$(command -v javac)"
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
  echo "ERROR: Java 21+ compiler (javac >= 21) was not found." >&2
  echo "Install OpenJDK 21+ (e.g. 'brew install openjdk@21') or ensure PyCharm 2024.2+ is at /Applications/PyCharm.app." >&2
  exit 1
fi

JAVAC="$DETECTED_JAVA_HOME/bin/javac"
echo "==> Using Java 21+ toolchain: $("$JAVAC" -version 2>&1 | head -n 1) ($DETECTED_JAVA_HOME)"

if [[ -x "$DETECTED_JAVA_HOME/bin/jar" ]] && "$DETECTED_JAVA_HOME/bin/jar" --version >/dev/null 2>&1; then
  JAR_BIN="$DETECTED_JAVA_HOME/bin/jar"
else
  JAR_BIN=""
fi

# Resolve Gson JAR locally first (Maven/Gradle/PyCharm/system), falling back to Maven Central once
resolve_gson_jar() {
  if [[ -n "${GSON_JAR:-}" && -f "$GSON_JAR" ]]; then
    echo "$GSON_JAR"
    return 0
  fi
  local cached="$ROOT_DIR/build/deps/gson-2.13.2.jar"
  if [[ -f "$cached" ]]; then
    echo "$cached"
    return 0
  fi
  local cand
  for dir in \
    /usr/share/apache-maven-*/lib \
    /usr/share/maven/lib \
    /usr/share/java \
    /opt/homebrew/Cellar/maven/*/libexec/lib \
    "${PYCHARM_APP:-/Applications/PyCharm.app}/Contents/lib" \
    "/Applications/PyCharm CE.app/Contents/lib" \
    "$HOME/Applications/PyCharm.app/Contents/lib" \
    "$HOME/.m2/repository/com/google/code/gson/gson" \
    "$HOME/.gradle/caches/modules-2/files-2.1/com.google.code.gson/gson"; do
    if [[ -d "$dir" ]]; then
      cand="$(find "$dir" -name 'gson*.jar' ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | sort | tail -n 1 || true)"
      if [[ -n "$cand" && -f "$cand" ]]; then
        echo "$cand"
        return 0
      fi
    fi
  done

  mkdir -p "$ROOT_DIR/build/deps"
  echo "==> Downloading gson-2.13.2.jar from Maven Central..." >&2
  curl -fsSL "https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.13.2/gson-2.13.2.jar" -o "$cached"
  echo "$cached"
}

GSON_PATH="$(resolve_gson_jar)"

BUILD_DIR="$ROOT_DIR/build/studio"
CLASSES_DIR="$BUILD_DIR/classes"
DIST_DIR="$ROOT_DIR/build/distributions"
OUT_JAR="$DIST_DIR/${APP_NAME}-${APP_VERSION}.jar"

rm -rf "$BUILD_DIR"
mkdir -p "$CLASSES_DIR" "$DIST_DIR"

echo "==> Unpacking Gson dependency ($(basename "$GSON_PATH"))..."
if [[ -n "$JAR_BIN" ]]; then
  (
    cd "$CLASSES_DIR"
    "$JAR_BIN" xf "$GSON_PATH"
    rm -rf META-INF/maven META-INF/*.SF META-INF/*.DSA META-INF/*.RSA module-info.class
  )
else
  python3 - "$GSON_PATH" "$CLASSES_DIR" <<'PYEOF'
import os, sys, zipfile
gson_jar, out_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(gson_jar, "r") as zf:
    for info in zf.infolist():
        n = info.filename
        if n.endswith("/") or n == "module-info.class" or n.startswith("META-INF/maven/"):
            continue
        if n.startswith("META-INF/") and n.endswith((".SF", ".DSA", ".RSA", "MANIFEST.MF")):
            continue
        dest = os.path.realpath(os.path.join(out_dir, n))
        if dest.startswith(os.path.realpath(out_dir) + os.sep):
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "wb") as f:
                f.write(zf.read(n))
PYEOF
fi

echo "==> Compiling Tri-Model AI Studio standalone desktop Java 21 sources..."
APP_SOURCES=()
for pkg in auth model orchestration provider app app/desktop; do
  while IFS= read -r f; do
    APP_SOURCES+=("$f")
  done < <(find "$ROOT_DIR/src/main/java/io/github/obelisk121/trimodel/$pkg" -maxdepth 1 -name '*.java' | sort)
done
APP_SOURCES+=(
  "$ROOT_DIR/src/main/java/io/github/obelisk121/trimodel/ide/WorkspacePathService.java"
  "$ROOT_DIR/src/main/java/io/github/obelisk121/trimodel/settings/OrchestratorSettingsView.java"
  "$ROOT_DIR/src/main/java/io/github/obelisk121/trimodel/settings/ProviderConfig.java"
  "$ROOT_DIR/src/main/java/io/github/obelisk121/trimodel/settings/SecretStorageService.java"
)

"$JAVAC" --release 21 -encoding UTF-8 -Xlint:deprecation -cp "$GSON_PATH" -d "$CLASSES_DIR" "${APP_SOURCES[@]}"

echo "==> Bundling desktop resources..."
mkdir -p "$CLASSES_DIR/webapp" "$CLASSES_DIR/META-INF"
if [[ -d "$ROOT_DIR/src/main/resources/webapp" ]]; then
  cp -R "$ROOT_DIR/src/main/resources/webapp/"* "$CLASSES_DIR/webapp/"
fi

MANIFEST_FILE="$BUILD_DIR/MANIFEST.MF"
cat > "$MANIFEST_FILE" <<'EOF'
Manifest-Version: 1.0
Main-Class: io.github.obelisk121.trimodel.app.TriModelStudioApp
Implementation-Title: Tri-Model AI Studio
Implementation-Version: 1.6.3

EOF

rm -f "$OUT_JAR"
if [[ -n "$JAR_BIN" ]]; then
  "$JAR_BIN" cfm "$OUT_JAR" "$MANIFEST_FILE" -C "$CLASSES_DIR" .
else
  cp "$MANIFEST_FILE" "$CLASSES_DIR/META-INF/MANIFEST.MF"
  python3 - "$CLASSES_DIR" "$OUT_JAR" <<'PYEOF'
import os, sys, zipfile
classes_dir, out_jar = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out_jar, "w", zipfile.ZIP_DEFLATED) as zf:
    manifest_path = os.path.join(classes_dir, "META-INF", "MANIFEST.MF")
    zf.write(manifest_path, "META-INF/MANIFEST.MF")
    for root, _, files in os.walk(classes_dir):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, classes_dir).replace(os.sep, "/")
            if rel != "META-INF/MANIFEST.MF":
                zf.write(full, rel)
PYEOF
fi

echo "==> SUCCESS! Standalone desktop application JAR ready at:"
echo "    $OUT_JAR"
echo "    Launch desktop window: ./scripts/run-app.sh"
echo "    Package native OS app (.app / .dmg / .exe / Linux binary): ./scripts/package-desktop-app.sh"
