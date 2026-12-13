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

All Android builds require the [pinned Rust compiler, rust-src and offline Cargo
cache](docs/rust-shuttle.md) as well as the Android SDK and NDK. Prepare them first.

```bash
python3 scripts/bootstrap-native-ui.py
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

The native UI library is a separate Git repository pinned as `native-ui`, with
`https://github.com/SmallThingz/kotlin-ui.git` as its upstream locator.
The bootstrap command verifies and restores it from the committed offline bundle;
it does not fetch from a network or overwrite local library changes. Use the same
step after a plain clone, in a fresh CI checkout or in a source archive. Standard
Git submodule commands use the upstream network locator; the bootstrap remains
the offline alternative. See [Native UI](docs/native-ui.md).
