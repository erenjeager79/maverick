# DlxApp — minimal Android app around the dlx engine

**There is no APK in this folder and none can be built in the Arena sandbox**
(no Android SDK, no NDK, no Gradle, no rustup). This project builds one on your
machine in about 10 minutes.

## What you get

One screen: URL field, Probe, Download, Cancel, status line. Progress appears in a
foreground-service notification. Multi-connection engine, resume after kill,
checksum verification — all wired to the Rust binary.

## Build it (in order)

```bash
# 1. cross-compile the engine  (needs the Android NDK)
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973
cd ../dlx
./android/build_android.sh                 # -> android/out/arm64-v8a/dlx

# 2. stage the binary into this app
cd ../DlxApp
./stage-engine.sh                          # copies it to app/src/main/assets/arm64-v8a/dlx

# 3. build the APK
gradle wrapper --gradle-version 8.7        # once, if ./gradlew does not exist
./gradlew assembleDebug

# 4. install
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Or skip steps 3–4 entirely:** open this folder in Android Studio, press Run.

## Why each piece exists

| File | Why it is not optional |
|---|---|
| `engine/DlxEngine.kt` | Assets are not executable on Android. This copies the binary to `filesDir` and `chmod 755`s it, version-stamped so an APK update replaces a stale binary. |
| `engine/DownloadService.kt` | A download in an Activity dies on rotation, on backgrounding, and in Doze. It must be a foreground service. |
| `AndroidManifest.xml` | `foregroundServiceType="dataSync"` is mandatory on API 34+. `extractNativeLibs="true"` is mandatory or the binary will not exec. |
| `packaging { jniLibs { useLegacyPackaging = true } }` | Without it, a native file inside the APK cannot be executed — you get `Permission denied` at runtime. |
| `POST_NOTIFICATIONS` request | API 33+. Without it the notification is dropped and the service is killed for having nothing visible. |

## Known limits of this scaffold

- **arm64-v8a only.** Fine for any phone from ~2017. Drop `arm64-v8a` from `abiFilters` if you disagree.
- **No file picker.** Downloads land in `filesDir/downloads`. Phase 2 copies to MediaStore after `{"event":"done"}`.
- **No queue, no history, no sniffer, no adblock.** Deliberate — this is the running core, not the product.
- **`--verify` is always on.** It costs one read-back of the file and catches corruption.

## What to check first after installing

1. Paste a direct file URL (any big `.zip`/`.iso`) → Probe → it should report size and "multi-connection OK".
2. Download → notification shows MB/s.
3. Hit Cancel mid-way, then Download again → it resumes, does not restart.
4. If it says "cannot start engine" → the binary was not staged (step 2), or `useLegacyPackaging` is missing.
