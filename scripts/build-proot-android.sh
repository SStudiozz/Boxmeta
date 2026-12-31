#!/usr/bin/env bash
set -euo pipefail

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to the installed Android NDK}"

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${RUNNER_TEMP:-/tmp}/boxmeta-proot-build"
REPO_URL="https://github.com/green-green-avk/build-proot-android.git"
PINNED_COMMIT="01f83b8841358450c78333d1b33ab30d4943bec4"
DEST_DIR="$ROOT_DIR/Android/src/app/src/main/jniLibs/arm64-v8a"

rm -rf "$WORK_DIR"
git clone --quiet "$REPO_URL" "$WORK_DIR"
git -C "$WORK_DIR" checkout --quiet --detach "$PINNED_COMMIT"

python3 - "$WORK_DIR/config" "$ANDROID_NDK_HOME" <<'PY'
from pathlib import Path
import re
import sys

config = Path(sys.argv[1])
ndk = sys.argv[2]
text = config.read_text()
text, arch_count = re.subn(r"(?m)^ARCHS=.*$", "ARCHS='aarch64'", text, count=1)
text, ndk_count = re.subn(r"(?m)^NDK=.*$", f'NDK="{ndk}"', text, count=1)
if arch_count != 1 or ndk_count != 1:
    raise SystemExit("Could not configure the pinned PRoot Android builder.")
config.write_text(text)
PY

cd "$WORK_DIR"
chmod +x ./*.sh
./get-talloc.sh
./get-proot.sh

# talloc 2.1.14 bundles a Python-2-era Waf. Convert its build helpers before
# invoking configure/make under the Python 3.12 toolchain used by Android CI.
TALLOC_DIR="$WORK_DIR/build/talloc-2.1.14"
mapfile -d '' WAF_PY_FILES < <(find "$TALLOC_DIR/third_party/waf" -type f -name '*.py' -print0)
python3 -m lib2to3 -x import -w -n "$TALLOC_DIR/buildtools/bin/waf" "${WAF_PY_FILES[@]}"

./make-talloc-static.sh
./make-proot-for-apk.sh

OUTPUT_DIR="$WORK_DIR/build/root-aarch64/root-apk/bin"
test -s "$OUTPUT_DIR/libproot-userland.so"
test -s "$OUTPUT_DIR/libproot-loader.so"

mkdir -p "$DEST_DIR"
rm -f "$DEST_DIR"/libproot-*.so
cp -v "$OUTPUT_DIR"/libproot-*.so "$DEST_DIR"/

test -s "$DEST_DIR/libproot-userland.so"
test -s "$DEST_DIR/libproot-loader.so"
file "$DEST_DIR"/libproot-*.so
