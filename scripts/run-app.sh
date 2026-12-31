#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
EXE_EXT=""
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) EXE_EXT=".exe" ;;
esac

DIST_BIN="$ROOT_DIR/build/distributions/tri-model-studio${EXE_EXT}"

REBUILD=false
PASSTHROUGH_ARGS=()
for arg in "$@"; do
  if [[ "$arg" == "--rebuild" ]]; then
    REBUILD=true
  else
    PASSTHROUGH_ARGS+=("$arg")
  fi
done

NEEDS_BUILD="$REBUILD"
if [[ ! -x "$DIST_BIN" ]]; then
  NEEDS_BUILD=true
elif [[ -n "$(find "$ROOT_DIR/rust" "$ROOT_DIR/Cargo.toml" -newer "$DIST_BIN" -print -quit 2>/dev/null || true)" ]]; then
  NEEDS_BUILD=true
fi

if [[ "$NEEDS_BUILD" == "true" ]]; then
  "$ROOT_DIR/scripts/build-app.sh"
fi

# Ensure common CLI directories (Homebrew, Cargo, npm global, local bin) are on PATH
export PATH="/opt/homebrew/bin:/usr/local/bin:$HOME/.cargo/bin:$HOME/.local/bin:$HOME/.npm-global/bin:$PATH"

exec "$DIST_BIN" ${PASSTHROUGH_ARGS[@]+"${PASSTHROUGH_ARGS[@]}"}
