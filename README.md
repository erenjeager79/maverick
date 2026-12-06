# DlxApp — minimal Android app around the dlx engine

**There is no APK committed here.** It is built either by GitHub Actions (one
click, no local install) or on a machine with the Android SDK + NDK (~10 min).

## What you get

One screen: URL field, Probe, Download, Cancel, status line, plus a Recent
history list. Progress appears in a foreground-service notification.
Multi-connection engine, resume after kill, checksum verification — all wired to
the Rust binary.

## Build it — pick ONE

### A) GitHub Actions (nothing to install)

Nothing to run here. `.github/workflows/android.yml` cross-compiles the engine,
stages it, runs the engine test suite, and builds the APK:

```
Actions -> android -> Run workflow -> artifact: dlx-debug-apk
```

The artifact is a `.zip`; inside it is `app-debug.apk`. Install that on the phone.

### B) Local machine (needs Android SDK + NDK)

```bash
# 1. cross-compile the engine
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973
cd ../dlx
./android/build_android.sh                 # -> android/out/arm64-v8a/dlx

# 2. stage the binary into this app
cd ../DlxApp
./stage-engine.sh                          # -> app/src/main/assets/arm64-v8a/dlx

# 3. build the APK
gradle wrapper --gradle-version 8.7        # once, if ./gradlew does not exist
./gradlew assembleDebug

# 4. install
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Or skip steps 3–4:** open this folder in Android Studio and press Run.

## Why each piece exists

| File | Why it is not optional |
|---|---|
| `engine/DlxEngine.kt` | Assets are not executable on Android. This copies the binary to `filesDir` and `chmod 755`s it, version-stamped so an APK update replaces a stale binary. |
| `engine/DownloadService.kt` | A download in an Activity dies on rotation, on backgrounding, and in Doze. It must be a foreground service. |
| `AndroidManifest.xml` | `foregroundServiceType="dataSync"` is mandatory on API 34+. Without a matching `FOREGROUND_SERVICE_DATA_SYNC` permission the service cannot start. |
| `packaging { jniLibs { useLegacyPackaging = true } }` | Without it, a native file inside the APK cannot be executed — you get `Permission denied` at runtime. This is the real mechanism. `extractNativeLibs` is the older manifest equivalent and is **not used here**, because the engine lives in `assets/` and is copied to `filesDir` at runtime. |
| `POST_NOTIFICATIONS` request | API 33+. Without it the notification is dropped and the service is killed for having nothing visible. |

## Known limits of this scaffold

- **arm64-v8a only.** Fine for any phone from ~2017. Drop `arm64-v8a` from `abiFilters` if you disagree.
- **No file picker.** Downloads land in `filesDir/downloads`. Phase 2 copies to MediaStore after `{"event":"done"}`.
- **No queue, no sniffer, no adblock in the app.** The engine has them (`dlx batch`, `dlx queue`, `dlx history`); the UI does not surface them yet.
- **`--verify` is always on.** It costs one read-back of the file and catches corruption.

## What to check first after installing

1. Paste a direct file URL (any big `.zip`/`.iso`) → Probe → it should report size and "multi-connection OK".
2. Download → notification shows MB/s.
3. Hit Cancel mid-way, then Download again → it resumes, does not restart.
4. If it says "cannot start engine" → the binary was not staged (step 2), or `useLegacyPackaging` is missing.

## If the CI run goes red

| Red step | What it means |
|---|---|
| `Install NDK 27` | the runner could not fetch that exact NDK version |
| `Build engine for Android` | cargo-ndk flag or linker path |
| `assembleDebug` | a Kotlin compile error — the `e: file:line` lines name it |

Paste the last 30 lines of the failing step; that is enough to fix it.
