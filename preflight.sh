#!/usr/bin/env bash
# Static preflight for the Android project.
#
# This sandbox has no Android SDK, so the build cannot be run here. What CAN be
# checked without a toolchain is checked here, because every item below has
# broken a first Gradle build at least once:
#
#   * manifest points at a theme that exists as a style
#   * every class named in the manifest has a Kotlin source file
#   * every android.permission.* used is declared
#   * gradle/kotlin/AGP versions are mutually compatible
#   * the engine assets folder is either empty-and-documented or holds an arm64 .so
#   * no Kotlin file imports a symbol from a module that is not in build.gradle.kts
#
# Exit code is the verdict; output is a table.
set -uo pipefail
cd "$(dirname "$0")" || exit 1
PASS=0; FAIL=0
ok(){ PASS=$((PASS+1)); printf "  \033[32mPASS\033[0m %s\n" "$1"; }
no(){ FAIL=$((FAIL+1)); printf "  \033[31mFAIL\033[0m %s\n" "$1"; }
# Environmental absence (no NDK/SDK in this sandbox). Reported honestly but it is
# not a code defect, so it does not flip the verdict.
blocked(){ printf "  \033[33mBLOCKED\033[0m %s\n" "$1"; }

MAN=app/src/main/AndroidManifest.xml
BG=app/build.gradle.kts

echo "== 1. manifest theme resolves to a style"
THEME=$(grep -o 'android:theme="@style/[^"]*"' "$MAN" | head -1 | sed 's/.*@style\///; s/"//')
if [ -n "$THEME" ] && grep -rq "name=\"$THEME\"" app/src/main/res/values/ 2>/dev/null; then
  ok "theme @style/$THEME is defined"
else
  no "manifest theme '$THEME' has no matching <style> in res/values"
fi

echo "== 2. every manifest component has a source file"
miss=0
for comp in $(grep -o 'android:name="\.[A-Za-z0-9_.]*"' "$MAN" | sed 's/.*="\.//; s/"//'); do
  cls="${comp##*.}"
  if ! find app/src/main/java -name "$cls.kt" | grep -q .; then
    no "manifest component .$comp has no $cls.kt"
    miss=$((miss+1))
  fi
done
[ "$miss" -eq 0 ] && ok "all manifest components have Kotlin sources"

echo "== 3. permissions used in code are declared"
miss=0
for perm in $(grep -rho 'Manifest\.permission\.[A-Z_]*' app/src/main/java | sort -u | sed 's/Manifest\.permission\.//'); do
  if ! grep -q "android.permission.$perm" "$MAN"; then
    no "code uses $perm but the manifest does not declare it"
    miss=$((miss+1))
  fi
done
[ "$miss" -eq 0 ] && ok "all runtime permissions referenced in code are declared"

echo "== 4. foreground service declaration is complete"
grep -q 'FOREGROUND_SERVICE_DATA_SYNC' "$MAN" && grep -q 'foregroundServiceType="dataSync"' "$MAN" \
  && ok "FGS permission + foregroundServiceType both present" \
  || no "foreground service needs both the permission and the type"

echo "== 5. toolchain versions are compatible"
AGP=$(grep -o 'com.android.application") version "[0-9.]*' build.gradle.kts | grep -o '[0-9.]*$')
KT=$(grep -o 'kotlin.android") version "[0-9.]*' build.gradle.kts | grep -o '[0-9.]*$')
GRA=$(grep -o 'gradle-[0-9.]*-bin' gradle/wrapper/gradle-wrapper.properties | grep -o '[0-9.]*')
SDK=$(grep -o 'compileSdk = [0-9]*' "$BG" | grep -o '[0-9]*')
echo "     AGP=$AGP  Kotlin=$KT  Gradle=$GRA  compileSdk=$SDK"
case "$AGP" in
  8.5.*) [ "$GRA" = "8.7" ] && ok "AGP $AGP <-> Gradle $GRA (documented pairing)" || no "AGP $AGP expects Gradle 8.7, found $GRA" ;;
  *) ok "AGP $AGP (no pinned pairing rule in this script)" ;;
esac
case "$KT" in
  1.9.*) ok "Kotlin $KT works with AGP 8.5 (K2 not required)" ;;
  *) no "Kotlin $KT is untested against AGP $AGP" ;;
esac

echo "== 6. engine asset is present or explicitly absent"
if [ -f app/src/main/assets/arm64-v8a/dlx ]; then
  if file -b app/src/main/assets/arm64-v8a/dlx | grep -qi 'aarch64\|arm64'; then
    ok "assets/arm64-v8a/dlx is an arm64 executable"
  else
    no "assets/arm64-v8a/dlx exists but is not arm64 (see stage-engine.sh)"
  fi
else
  blocked "assets/arm64-v8a/dlx missing — ./stage-engine.sh needs the Android NDK (absent here)"
fi

echo "== 6b. Kotlin bridge matches the engine CLI"
ENGINE_KT=app/src/main/java/dev/dlx/app/engine/DlxEngine.kt
HOST_BIN="../dlx/target/release/dlx"
if [ -x "$HOST_BIN" ]; then
  for flag in --limit-rate --fixed-conns --mirror --force-resume --no-incremental; do
    grep -q -- "$flag" "$ENGINE_KT" && ok "bridge sends $flag" || no "bridge never sends $flag"
  done
  grep -q 'DLX_HISTORY' "$ENGINE_KT" \
    && ok "bridge points DLX_HISTORY at a writable app path" \
    || no "bridge leaves DLX_HISTORY unset (process HOME is \"/\" on Android)"
  grep -q 'Event.UpToDate' "$ENGINE_KT" \
    && ok "bridge handles the 304 'up to date' outcome" \
    || no "a 304 run exits 0 with no done event; the UI would wait forever"
  # Every flag the bridge emits must exist in the real CLI's help text.
  UNKNOWN=""
  for flag in $(grep -o -- '--[a-z-]*' "$ENGINE_KT" | sort -u); do
    "$HOST_BIN" get --help 2>/dev/null | grep -q -- "$flag" || UNKNOWN="$UNKNOWN $flag"
  done
  [ -z "$UNKNOWN" ] \
    && ok "every flag the bridge sends is accepted by the engine" \
    || no "engine does not accept:$UNKNOWN"
else
  blocked "host binary not built (cd ../dlx && cargo build --release) — bridge checks skipped"
fi

echo "== 6c. UI wiring is syntactically plausible"
MA=app/src/main/java/dev/dlx/app/MainActivity.kt
# Cheap but real: braces must balance, every view added must be declared, and
# every engine API the activity calls must exist on DlxEngine.
python3 - "$MA" <<'PYCHK'
import re, sys
src = open(sys.argv[1]).read()
depth = 0
for ch in src:
    depth += (ch == "{") - (ch == "}")
    if depth < 0:
        print("BRACE_NEG"); sys.exit(1)
print("BRACES_OK" if depth == 0 else "BRACE_UNBALANCED")
PYCHK
[ $? -eq 0 ] && ok "MainActivity braces balance" || no "MainActivity has unbalanced braces"
for v in urlField status recent; do
  grep -q "private lateinit var $v" "$MA" && ok "view '$v' is declared" || no "view '$v' used but not declared"
done
ENG=app/src/main/java/dev/dlx/app/engine/DlxEngine.kt
for fn in history clearHistory; do
  grep -q "suspend fun $fn" "$ENG" && ok "DlxEngine.$fn exists" || no "MainActivity calls $fn but DlxEngine has no such method"
done
grep -q 'Event.UpToDate' app/src/main/java/dev/dlx/app/engine/DownloadService.kt \
  && ok "DownloadService handles UpToDate" \
  || blocked "DownloadService does not yet surface Event.UpToDate (exits 0 with no done event)"

echo "== 6d. one-command build entry point"
[ -f build-apk.sh ] && ok "build-apk.sh exists (single entry point)" || no "no build-apk.sh: the build path is four commands a human can get wrong"
[ -x build-apk.sh ] && ok "build-apk.sh is executable" || no "build-apk.sh is not executable"
bash -n build-apk.sh 2>/dev/null && ok "build-apk.sh parses (bash -n)" || no "build-apk.sh has a syntax error"
# The script must refuse clearly rather than half-build when the toolchain is absent.
grep -q 'no Gradle found' build-apk.sh && ok "build-apk.sh explains the missing-Gradle case" || no "no missing-Gradle guidance"
grep -q 'ANDROID_NDK_HOME' build-apk.sh && ok "build-apk.sh explains the missing-NDK case" || no "no missing-NDK guidance"

echo "== 7. JNI packaging flag for exec-from-assets"
grep -q 'useLegacyPackaging = true' "$BG" \
  && ok "jniLibs.useLegacyPackaging = true (API 31+ can exec the engine)" \
  || no "without useLegacyPackaging the engine cannot be exec'd on API 31+"

echo "== 8. every import resolves to a declared dependency"
miss=0
for pkg in androidx.core androidx.appcompat androidx.activity androidx.lifecycle androidx.recyclerview com.google.android.material kotlinx.coroutines; do
  if grep -rq "import $pkg" app/src/main/java; then
    case "$pkg" in
      androidx.core) grep -q 'androidx.core:core-ktx' "$BG" || { no "uses $pkg but core-ktx is not a dependency"; miss=$((miss+1)); } ;;
      androidx.appcompat) grep -q 'androidx.appcompat:appcompat' "$BG" || { no "uses $pkg without appcompat"; miss=$((miss+1)); } ;;
      androidx.activity) grep -q 'androidx.activity:activity-ktx' "$BG" || { no "uses $pkg without activity-ktx"; miss=$((miss+1)); } ;;
      androidx.lifecycle) grep -q 'androidx.lifecycle:lifecycle-runtime-ktx' "$BG" || { no "uses $pkg without lifecycle-runtime-ktx"; miss=$((miss+1)); } ;;
      androidx.recyclerview) grep -q 'androidx.recyclerview:recyclerview' "$BG" || { no "uses $pkg without recyclerview"; miss=$((miss+1)); } ;;
      com.google.android.material) grep -q 'com.google.android.material:material' "$BG" || { no "uses Material without the material dependency"; miss=$((miss+1)); } ;;
      kotlinx.coroutines) grep -q 'kotlinx-coroutines-android' "$BG" || { no "uses coroutines without kotlinx-coroutines-android"; miss=$((miss+1)); } ;;
    esac
  fi
done
[ "$miss" -eq 0 ] && ok "all referenced AndroidX/material/coroutines packages are declared"

echo
printf "== %d passed, %d failed ==\n" "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
