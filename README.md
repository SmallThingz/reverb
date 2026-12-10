<h1>
  <img src="app/src/main/icon.svg" alt="Reverb app icon" width="52" valign="middle" />
  Reverb
</h1>

![android](https://img.shields.io/badge/android-28%2B-3ddc84?logo=android&logoColor=0f172a)
![kotlin](https://img.shields.io/badge/kotlin-2.3.0-7c3aed?logo=kotlin&logoColor=ffffff)
![native](https://img.shields.io/badge/ui-Native%20Views-2563eb)

[<img src="https://f-droid.org/badge/get-it-on.svg" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/app.smallthingz.reverb/)

Rolling audio buffer recorder for Android. Keeps recent audio alive, survives restarts, and exports past audio fast.

Forked from `Echo`, now reworked and shipped as `Reverb`.

## ✨ Highlights

- Rolling buffer with disk-backed restore
- Material audio blob driven live from the recorder, with visualization work disabled when the capture UI is not visible
- Streamed WAV export without loading the whole history into memory
- In-app player, rename, delete, and move flows
- Hardware-aware sample format, rate, source, route, and channel selection

## Screenshots

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1-capture.jpg" width="230" alt="Capture screen with One-shot and Looping buffers" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2-library.jpg" width="230" alt="Library with saved recordings" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3-trim.jpg" width="230" alt="Buffer range selection and waveform export controls" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4-settings.jpg" width="230" alt="Retention limits and audio settings" />
</p>

*Current full-screen screenshots from Reverb 0.1.3-rc5, captured at 1080 × 2400 and compressed as JPEGs.*

## 📦 App

- Package: `app.smallthingz.reverb`
- Module: `app`

## 🛠️ Build

On Linux, set `JAVA_HOME` to JetBrains JDK 21 and point `ANDROID_HOME` (or
`sdk.dir` in `local.properties`) at the Android SDK. From the root of a clean
`native` checkout, run the commands below with Python 3, `sdkmanager`, and
`rustup` on `PATH`. The bootstrap restores the pinned Kotlin UI from the
committed `native-ui` bundle. Fetching `native-components` requires Git read
access to the private `SmallThingz/native-ui-components` repository.

```bash
python3 scripts/bootstrap-native-ui.py
git submodule update --init --recursive -- native-components
sdkmanager 'platforms;android-37.0' 'build-tools;37.0.0' 'ndk;29.0.14206865' 'cmake;3.22.1'
rustup toolchain install nightly-2025-11-01 --profile minimal --component rust-src
rustup target add --toolchain nightly-2025-11-01 \
  armv7-linux-androideabi aarch64-linux-android i686-linux-android x86_64-linux-android

./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

The Gradle 9.7.1 wrapper and Android Gradle Plugin 9.4.0 build `armeabi-v7a`,
`arm64-v8a`, `x86`, and `x86_64` for API 28, plus `riscv64` for API 35.
For `riscv64-linux-android`, CMake builds the Rust standard library from
`rust-src`. A first build needs network access or populated caches for the
toolchain, Gradle dependencies, and Cargo crates. Release APKs are unsigned
unless signing is configured.

Through JNI, Rust measures the Cancel and Delete buttons in the Quick Settings
tile deletion sheet and computes the range-export playhead line and whether
it needs another frame. Android Views draw the controls, and Kotlin handles
tile deletion. See [Native UI](docs/native-ui.md).
