# Reverb native branch

Reverb pins [native-ui](https://github.com/SmallThingz/native-ui) and
[native-ui-components](https://github.com/SmallThingz/native-ui-components) by
commit. Initialize them with `git submodule update --init --recursive`. For a
checkout with local work, `python3 scripts/bootstrap-native-ui.py` checks the
pins and preserves modified submodules. Add `--check` to verify an existing checkout.

## Android build

Use the Gradle wrapper, JDK 21, Android SDK 37, Build Tools 37.0.0, NDK
29.0.14206865, CMake 3.22.1 and Rustup. Install the Rust targets for a universal APK.

```sh
rustup toolchain install 1.94.0 --profile minimal
rustup target add --toolchain 1.94.0 aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
rustup toolchain install nightly-2026-03-05 --profile minimal --component rust-src
./gradlew :app:assembleDebug
```

The RISC-V target builds its standard library from the pinned nightly sources.
The normal Gradle build generates the Android bridge JAR from the pinned
renderer checkout and packages the Rust library through the Android NDK.
Gradle's release signing safeguards still apply.

## Where changes belong

- `MainActivity` owns the Android window, navigation, result registration, and
  restoration of screen owners. Recording and save ownership stay with the
  existing service and persistence code.
- `app/src/nativeAndroid/java/app/smallthingz/reverb` connects screen actions
  to Android permissions, the recorder, storage and playback. The screen
  publishes labels, values and enabled actions to the renderer.
- `app/src/main/rust/reverb-ui` lays out the screens in the measured window,
  mounts controls using the native-ui Android backend, and binds the shared
  component palette and Reverb graphics.
- `app/src/nativeCompatibility` provides the legacy Parcelable names needed
  when Android recreates a task saved by a previous version.

## Verification

Run `./gradlew :app:testDebugUnitTest` for the Android host tests and
`cargo +1.94.0 test --locked --manifest-path app/src/main/rust/reverb-ui/Cargo.toml`
for the Rust tests. Check a packaged universal APK with
`python3 scripts/check_native_apk.py --help` for SDK tool paths and options.

Use Reverb main at `142bae7419055ffc219f0336822dc866c1435549` as the behavior
and appearance reference for this migration. Compare the same recording,
window dimensions, theme and device animation settings. Handset checks cover
recording and save recovery, overlays, keyboard and accessibility input,
playback and scrubbing, and foreground and background memory.
