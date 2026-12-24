#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_JAR="$ROOT_DIR/build/distributions/tri-model-studio-1.6.3.jar"

REBUILD=false
PASSTHROUGH_ARGS=()
for arg in "$@"; do
  if [[ "$arg" == "--rebuild" ]]; then
    REBUILD=true
  else
    PASSTHROUGH_ARGS+=("$arg")
  fi
done

if [[ "$REBUILD" == "true" || ! -f "$APP_JAR" ]]; then
  "$ROOT_DIR/scripts/build-app.sh"
fi

find_java_bin() {
  local cand
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] && "$JAVA_HOME/bin/java" -version >/dev/null 2>&1; then
    echo "$JAVA_HOME/bin/java"
    return 0
  fi
  if [[ -x "/usr/libexec/java_home" ]]; then
    cand="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
    if [[ -n "$cand" && -x "$cand/bin/java" ]] && "$cand/bin/java" -version >/dev/null 2>&1; then
      echo "$cand/bin/java"
      return 0
    fi
  fi
  for cand in \
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java" \
    "/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home/bin/java" \
    "/opt/homebrew/opt/openjdk@21/bin/java" \
    "/opt/homebrew/opt/openjdk/bin/java" \
    "/usr/local/opt/openjdk@21/bin/java" \
    "/usr/local/opt/openjdk/bin/java" \
    "${PYCHARM_APP:-/Applications/PyCharm.app}/Contents/jbr/Contents/Home/bin/java" \
    "$HOME/Applications/PyCharm.app/Contents/jbr/Contents/Home/bin/java"; do
    if [[ -x "$cand" ]] && "$cand" -version >/dev/null 2>&1; then
      echo "$cand"
      return 0
    fi
  done
  if command -v java >/dev/null 2>&1 && java -version >/dev/null 2>&1; then
    command -v java
    return 0
  fi
  return 1
}

JAVA_BIN="$(find_java_bin || true)"
if [[ -z "$JAVA_BIN" ]]; then
  echo "ERROR: Java 21+ runtime not found. Install OpenJDK 21 (e.g. 'brew install openjdk@21') or PyCharm 2024.2+." >&2
  exit 1
fi

JVM_FLAGS=("-Xmx512m")
if [[ "$(uname -s)" == "Darwin" ]]; then
  JVM_FLAGS+=("-Xdock:name=Tri-Model AI Studio" "-Dapple.laf.useScreenMenuBar=true")
fi

exec "$JAVA_BIN" "${JVM_FLAGS[@]}" -jar "$APP_JAR" ${PASSTHROUGH_ARGS[@]+"${PASSTHROUGH_ARGS[@]}"}
