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

if [[ "$(uname -s)" == "Darwin" ]] && command -v codesign >/dev/null 2>&1; then
  codesign --force --sign - "$OUT_BIN" >/dev/null 2>&1 || true
fi

BIN_SIZE="$(du -h "$OUT_BIN" | awk '{print $1}')"
echo "==> SUCCESS! Pure-Rust native desktop binary ($BIN_SIZE, zero JVM required) ready at:"
echo "    $OUT_BIN"
echo "    Launch desktop window: ./scripts/run-app.sh"
echo "    Package native OS app (.app / .dmg / Linux bundle): ./scripts/package-desktop-app.sh"
