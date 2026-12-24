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

is_java_21_plus() {
  local bin="$1"
  [[ -x "$bin" ]] || return 1
  local ver major
  ver="$("$bin" -version 2>&1 | head -n 1 || true)"
  major="$(printf '%s\n' "$ver" | sed -E 's/^[^0-9]*([0-9]+).*/\1/' || true)"
  [[ "$major" =~ ^[0-9]+$ ]] && (( major >= 21 ))
}

find_java21_bin() {
  local cand
  if [[ -n "${JAVA_HOME:-}" ]] && is_java_21_plus "$JAVA_HOME/bin/java"; then
    echo "$JAVA_HOME/bin/java"
    return 0
  fi
  if [[ -x "/usr/libexec/java_home" ]]; then
    cand="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
    if [[ -n "$cand" ]] && is_java_21_plus "$cand/bin/java"; then
      echo "$cand/bin/java"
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
      echo "$cand/bin/java"
      return 0
    fi
  done
  if command -v java >/dev/null 2>&1 && is_java_21_plus "$(command -v java)"; then
    command -v java
    return 0
  fi
  return 1
}

JAVA_BIN="$(find_java21_bin || true)"
if [[ -z "$JAVA_BIN" ]]; then
  echo "ERROR: Java 21+ runtime not found. Install OpenJDK 21+ (e.g. 'brew install openjdk@21') or PyCharm 2024.2+." >&2
  exit 1
fi

JVM_FLAGS=(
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
if [[ "$(uname -s)" == "Darwin" ]]; then
  JVM_FLAGS+=("-Xdock:name=Tri-Model AI Studio" "-Dapple.laf.useScreenMenuBar=true")
fi

exec "$JAVA_BIN" "${JVM_FLAGS[@]}" -jar "$APP_JAR" ${PASSTHROUGH_ARGS[@]+"${PASSTHROUGH_ARGS[@]}"}
