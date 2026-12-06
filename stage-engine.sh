#!/usr/bin/env bash
# Stage the cross-compiled engine into the APK's assets.
#
# Two things this script fixes that a hand-rolled copy does not:
#
#  1. It builds the .so itself when it is missing, instead of telling you to go
#     run another script in another directory. Half of all "why is the APK empty"
#     reports are this one step being skipped.
#  2. It refuses to stage the wrong architecture. Pushing the x86_64 Linux binary
#     into assets/arm64-v8a produces an APK that installs and then dies with
#     "exec format error" on a phone, which reads like a code bug and is not.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
dlx_dir="${DLX_DIR:-$here/../dlx}"
SRC="${1:-$dlx_dir/android/out/arm64-v8a/dlx}"
DEST="$here/app/src/main/assets/arm64-v8a/dlx"

if [ ! -f "$SRC" ]; then
  echo "== engine .so not found at $SRC"
  if [ -x "$dlx_dir/android/build_android.sh" ]; then
    echo "== building it now (needs ANDROID_NDK_HOME)"
    ( cd "$dlx_dir" && ./android/build_android.sh )
  else
    echo "!! $dlx_dir/android/build_android.sh missing; cannot build the engine" >&2
    exit 1
  fi
fi

if [ ! -f "$SRC" ]; then
  echo "!! build_android.sh ran but produced no binary at $SRC" >&2
  exit 1
fi

# Architecture gate: a Linux x86_64 binary in an arm64 assets folder is the
# single most expensive mistake to debug on a device.
if command -v file >/dev/null 2>&1; then
  info="$(file -b "$SRC" || true)"
  case "$info" in
    *aarch64*|*ARM64*|*"ARM aarch64"*) : ;;
    *)
      echo "!! $SRC is not an arm64 Android executable:" >&2
      echo "   $info" >&2
      echo "   Rebuild with dlx/android/build_android.sh (needs the NDK)." >&2
      exit 1
      ;;
  esac
fi

mkdir -p "$(dirname "$DEST")"
cp "$SRC" "$DEST"
chmod 755 "$DEST"
echo "staged $(ls -lh "$DEST" | awk '{print $5}') ($(file -b "$DEST" 2>/dev/null | cut -c1-40)) -> $DEST"
