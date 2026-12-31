#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
EXE_EXT=""
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE_EXT=".exe" ;;
esac

DIST_BIN="$ROOT_DIR/build/distributions/tri-model-studio${EXE_EXT}"
TARGET_BIN="$ROOT_DIR/target/release/tri-model-studio${EXE_EXT}"

REBUILD=false
PASSTHROUGH_ARGS=()
for arg in "$@"; do
  if [[ "$arg" == "--rebuild" ]]; then
    REBUILD=true
  else
    PASSTHROUGH_ARGS+=("$arg")
  fi
done

APP_BIN=""
if [[ "$REBUILD" == "false" ]]; then
  if [[ -x "$TARGET_BIN" ]]; then
    APP_BIN="$TARGET_BIN"
  elif [[ -x "$DIST_BIN" ]]; then
    APP_BIN="$DIST_BIN"
  fi
fi

if [[ -z "$APP_BIN" ]]; then
  "$ROOT_DIR/scripts/build-app.sh"
  APP_BIN="$DIST_BIN"
fi

# Ensure common CLI directories (Homebrew, Cargo, npm global, local bin) are on PATH
export PATH="/opt/homebrew/bin:/usr/local/bin:$HOME/.cargo/bin:$HOME/.local/bin:$HOME/.npm-global/bin:$PATH"

exec "$APP_BIN" ${PASSTHROUGH_ARGS[@]+"${PASSTHROUGH_ARGS[@]}"}
