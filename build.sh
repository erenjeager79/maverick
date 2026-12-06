#!/usr/bin/env bash
# Assemble the debug APK with the SDK build-tools directly: aapt2, javac, d8,
# zipalign, apksigner. No Gradle, no AGP, no AndroidX, no Kotlin.
#
# Why not Gradle: it needs ~400 MB of downloads and a JVM with more headroom than
# this machine has, and it is one more moving part between "the code compiles"
# and "there is an APK". aapt2/d8 do the same job in seconds.
#
# Usage:
#   ./build.sh                    # uses assets/dlx if present
#   ./build.sh path/to/engine     # stage that binary as the engine
set -euo pipefail
cd "$(dirname "$0")"

SDK=${ANDROID_SDK_ROOT:-/home/user/androidsdk}
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
[ -x "$BT/aapt2" ] || { echo "!! aapt2 not found in $BT" >&2; exit 1; }
[ -f "$PLATFORM" ] || { echo "!! android.jar not found at $PLATFORM" >&2; exit 1; }

APP=dev.dlx.app
OUT=build
rm -rf "$OUT"
mkdir -p "$OUT"/{gen,cls,dex,res,apk}

say() { printf '\033[36m==\033[0m %s\n' "$1"; }

# ---- 0. engine ------------------------------------------------------------
ENGINE_SRC=${1:-assets/dlx}
if [ -f "$ENGINE_SRC" ]; then
  file -b "$ENGINE_SRC" | grep -qi 'aarch64\|arm64' \
    || { echo "!! $ENGINE_SRC is not an aarch64 executable:"; file -b "$ENGINE_SRC"; exit 1; }
  cp "$ENGINE_SRC" "$OUT/apk/dlx"
  chmod 755 "$OUT/apk/dlx"
  say "engine staged: $(stat -c%s "$OUT/apk/dlx") bytes"
else
  # A build with no engine installs and then cannot download anything. Refuse
  # rather than produce an APK that looks fine and fails at runtime.
  echo "!! no engine binary. Build one with:" >&2
  echo "     cd ../dlx && ./android/build_android.sh" >&2
  echo "   or pass a path: ./build.sh /path/to/dlx" >&2
  exit 1
fi

# ---- 1. resources ---------------------------------------------------------
say "aapt2 compile"
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"

say "aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 1 --version-name 0.1 \
  -A assets \
  "$OUT/res.zip"

# ---- 2. java --------------------------------------------------------------
say "javac"
# `javac` on PATH here is 11; JDK 21 is installed alongside it. Prefer a JDK that
# supports --release 17 rather than failing on whichever one is first.
JAVAC=$(command -v javac)
for cand in /usr/lib/jvm/java-21-openjdk-amd64/bin/javac /usr/lib/jvm/java-17-openjdk-amd64/bin/javac; do
  [ -x "$cand" ] && JAVAC=$cand && break
done
echo "     using $JAVAC"
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -nowarn \
  -bootclasspath "$PLATFORM" \
  -classpath "$PLATFORM" \
  -d "$OUT/cls" \
  $(find src "$OUT/gen" -name '*.java')

say "d8"
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" \
  $(find "$OUT/cls" -name '*.class')

# ---- 3. package -----------------------------------------------------------
say "package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT/dex" && zip -q -X "../unsigned.apk" classes.dex )
( cd "$OUT/apk" && zip -q -X "../unsigned.apk" assets/dlx 2>/dev/null || true )

# assets/ comes in via aapt2 -A assets, so a staged engine is already inside.
# The zip above is a belt-and-braces for the case where aapt2 skipped it.
if ! unzip -l "$OUT/unsigned.apk" | grep -q "assets/dlx"; then
  ( cd "$OUT" && mkdir -p assets && cp apk/dlx assets/dlx && zip -q -X unsigned.apk assets/dlx )
fi

# ---- 4. align + sign ------------------------------------------------------
say "zipalign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="$OUT/debug.keystore"
if [ ! -f "$KS" ]; then
  say "generating debug keystore (androiddebugkey, not for release)"
  keytool -genkeypair -v \
    -keystore "$KS" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

say "apksigner"
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --min-sdk-version 26 \
  --out "$OUT/dlx-debug.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify --min-sdk-version 26 --print-certs "$OUT/dlx-debug.apk" | head -4

say "APK: $PWD/$OUT/dlx-debug.apk ($(du -h "$OUT/dlx-debug.apk" | cut -f1))"
"$BT/aapt2" dump badging "$OUT/dlx-debug.apk" | head -6 || true
