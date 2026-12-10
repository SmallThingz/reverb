<h1>
  <img src="app/src/main/icon.svg" alt="Reverb app icon" width="52" valign="middle" />
  Reverb
</h1>

![android](https://img.shields.io/badge/android-28%2B-3ddc84?logo=android&logoColor=0f172a)
![rust](https://img.shields.io/badge/rust-application%20%2B%20tooling-7c3aed?logo=rust&logoColor=ffffff)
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
- Application: `crates/reverb-android`; shared logic/UI: `crates/reverb-core`, `crates/reverb-ui`
- Maintained tooling: `xtask` (Rust); Android manifest/resources remain under `app`

## 🛠️ Build

The Rust rewrite is under a **source-only hold**: do not run builds, checks, tests,
SDK commands or the tooling below until the complete rewrite and legacy-source
retirement are declared by the project owner. The new source is not yet runtime-validated.
The reviewed `Cargo.lock` must be retained before using the locked build route.

After that hold is lifted, use Rust `nightly-2026-06-01` with `rust-src`, Android
SDK platform `android-37.0`, Build Tools `37.0.0`, and NDK `29.0.14206865`.
Install that toolchain's `armv7-linux-androideabi`, `aarch64-linux-android`,
`i686-linux-android` and `x86_64-linux-android` standard libraries. RISC-V uses
`rust-src` rather than a prebuilt standard library.

```sh
cargo +nightly-2026-06-01 run --locked -p xtask -- bootstrap-ui
cargo +nightly-2026-06-01 run --locked -p xtask -- apk \
  --sdk "$ANDROID_SDK_ROOT" --out build/reverb-unsigned.apk
```

The APK route compiles all five baseline ABIs from Rust source, emits the small
Android/JNI and legacy saved-state DEX ABI from Rust, packages resources and
produces an unsigned, non-debuggable APK. It does not compile Gradle, Kotlin,
Java or C/C++ application sources. Output paths must not already exist. APK
provenance requires the actual Git checkout root; an archive inside another
repository cannot borrow that repository's revision.

The shared resource reference is a separate Git repository pinned as `native-ui`, with
`https://github.com/SmallThingz/kotlin-ui.git` as its upstream locator.
The bootstrap command verifies and restores it from the committed offline bundle;
it does not fetch from a network or overwrite local library changes. Use the same
step after a plain clone or in a fresh CI checkout. Bootstrap also supports a source
archive, but that alone does not provide Git provenance for an APK. Standard
Git submodule commands use the upstream network locator; the bootstrap remains
the offline alternative. The Rust build consumes its resource inputs, not its JVM
implementation. Run bootstrap before brand generation.

For exact-tag signing, independent unsigned-build signature replay and the pending
0.1.4/code 11 F-Droid Rust recipe, see the [release gate](scripts/README-release.md).
That recipe still requires a reviewed lockfile and an actual scanner-compatible
resource-only child pin; its source migration is not F-Droid build acceptance.
