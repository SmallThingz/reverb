# Native component qualification

Run these commands in Bash at the root of the `native` worktree. The Linux host needs a JDK with JNI headers, a C/C++ compiler, Python 3, rustup, Android NDK 29.0.14206865 and SDK CMake 3.22.1. The first RISC-V build also needs the crates used by the pinned standard library in Cargo's cache or access to the public registry.

```bash
set -eu
git submodule update --init --recursive -- native-components
test "$(git rev-parse HEAD:native-components)" = "$(git -C native-components rev-parse HEAD)"
tc=nightly-2025-11-01
rustup toolchain install "$tc" --profile minimal --component rust-src
rustup target add --toolchain "$tc" armv7-linux-androideabi aarch64-linux-android i686-linux-android x86_64-linux-android
: "${JAVA_HOME:?Set JAVA_HOME to a Linux JDK}" "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
ndk="$ANDROID_HOME/ndk/29.0.14206865"
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$JAVA_HOME/bin:$PATH"
out=$(mktemp -d /dev/shm/reverb-native-test.XXXXXXXX)
export TMPDIR="$out/tmp" CARGO_TARGET_DIR="$out/host"
mkdir "$TMPDIR"
(
    cd native-components
    cargo +"$tc" test --locked --offline --all-features
    cargo +"$tc" test --locked --offline --no-default-features
    python3 -B tests/translations.py
    cargo +"$tc" build --locked --offline --release --no-default-features
    sh tests/android/standalone.sh "$CARGO_TARGET_DIR/release/libsmallthingz_native_ui.so"
    cargo +"$tc" build --locked --offline --release --all-features
    lib="$CARGO_TARGET_DIR/release"
    cc -std=c11 -Iplatform/common/include -c tests/abi_layout.c -o "$out/abi_layout.o"
    for test in mail_chart mail_handle_types storage_overview; do
        cc -std=c11 -Iplatform/common/include -Iapp/mail/common/include "tests/$test.c" \
            -L"$lib" -lsmallthingz_native_ui -pthread -lm -o "$out/$test"
        LD_LIBRARY_PATH="$lib" "$out/$test"
    done
    cmake -S platform/android -B "$out/mail-host" -DSTUI_MAIL_MENU=ON \
        -DSTUI_RUST_LIB="$lib/libsmallthingz_native_ui.so" \
        "-DCMAKE_CXX_FLAGS=-I\"$JAVA_HOME/include\" -I\"$JAVA_HOME/include/linux\""
    cmake --build "$out/mail-host" --target smallthingz_mail_menu_jni
    mkdir "$out/classes"
    javac -d "$out/classes" app/mail/android/NativeAccountMenu.java tests/android/AccountMenuBridgeCheck.java
    LD_LIBRARY_PATH="$lib:$out/mail-host" java "-Djava.library.path=$out/mail-host" \
        -cp "$out/classes" org.smallthingz.ui.AccountMenuBridgeCheck
)
```

For the app's Android native targets, build from its own CMake entry point. Use API 28 for armeabi-v7a, arm64-v8a, x86 and x86_64. NDK r29 raises the native API to 35 for riscv64 even though the manifest minimum remains 28. This ABI needs its standard library built from source with the pinned nightly and `rust-src`.

```bash
for abi in armeabi-v7a arm64-v8a x86 x86_64 riscv64; do
    cmake -S app/src/main/cpp -B "$out/$abi" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-28 -DCMAKE_BUILD_TYPE=Release
    cmake --build "$out/$abi"
done
```

For a supplied universal APK, set `APK` to its absolute path. Verify the actual ZIP entries, ELF machine and load alignment for each ABI. The app's release check also requires stored native libraries. Record the candidate commit, APK SHA-256 and output with the results.

```bash
: "${APK:?Set APK to the universal candidate APK}"
sha256sum "$APK"
"$ANDROID_HOME/build-tools/37.0.0/zipalign" -c -P 16 4 "$APK"
python3 -B - "$APK" <<'PY'
from pathlib import Path
import sys
from zipfile import ZipFile

sys.path.insert(0, str(Path("scripts").resolve()))
from verify_release import verify_native_libraries

with ZipFile(sys.argv[1]) as apk:
    for abi in verify_native_libraries(apk):
        print(abi, "passed")
PY
```

### App JVM tests and the Range Export playhead

Run `./gradlew :app:testDebugUnitTest` in the coordinator's normal build environment. The app's host unit tests depend on `:app:buildHostComponentJni`. It builds the two production JNI libraries and the Rust shared library for the test JVM architecture. The test worker gets their directory through `java.library.path`. For the focused Robolectric run use `./gradlew :app:testDebugUnitTest --tests 'app.smallthingz.reverb.nativeui.NativeSettingsTileDeleteScrollTest'`.

Commit `0aa943a1` supplies the bridge missing from the pinned crate. The app's `app.smallthingz.reverb.nativeui.RangePlayheadJni` loads `libreverb_range_playhead_jni.so`. Its five native methods are `open`, `bind`, `lineAt`, `needsFrameAt` and `close`. The Rust wrapper statically links `reverb::RangePlayhead`. `lineAt` fills five JVM integers with the raw bits of x, top, bottom and stroke width, followed by ARGB. The app's `RustRangePlayheadView` draws the line on an Android Canvas. The inspection JNI separately loads the Rust shared library by basename. The universal APK must carry both JNI libraries, the shared Rust library and `libreverb_file_move.so` in each ABI.

To exercise the Kotlin bridge separately, set `ANDROIDX_ANNOTATION_JAR` to the AndroidX annotation JVM jar, put `kotlinc` on the path, and run `bash scripts/test-range-playhead-jni.sh` with the pinned Rust toolchain active. To reuse a Gradle host build, set `RANGE_PLAYHEAD_JNI_DIR` to the absolute `native-components/host/lib` directory under the app's build directory.

Use the same input vector on the host and through the actual JVM native methods. Bind a one-second duration with a ready snapshot and interaction, a playing transport at 100 ms sampled at 200 ms, and bounds 0–1000 ms. At time 600 ms with a 100 × 50 px waveform, density 2 and marker `0x40345678`, expect x = 50, top = 0.75, bottom = 49.25, width = 2 and ARGB = `0xa0345678`. At 1100 ms expect x = 99 and no further frame. Also exercise hidden/unready input, stale samples, transport replacement, detach and owner release. A single visible timeline owns its retained playhead. Its Android host supplies elapsed realtime and the current theme color, draws the line and schedules frames.

On each available test device record the serial, supported ABIs, SDK and page size. Select a listed ABI explicitly. Use an assigned test device and a candidate signed compatibly with any installed copy.

```bash
: "${ANDROID_SERIAL:?Select the test device}" "${ABI:?Select an ABI listed by that device}"
adb="$ANDROID_HOME/platform-tools/adb"
"$adb" -s "$ANDROID_SERIAL" shell getprop ro.product.cpu.abilist
"$adb" -s "$ANDROID_SERIAL" shell getprop ro.build.version.sdk
"$adb" -s "$ANDROID_SERIAL" shell getconf PAGE_SIZE
"$adb" -s "$ANDROID_SERIAL" install --abi "$ABI" -r "$APK"
"$adb" -s "$ANDROID_SERIAL" shell am start -W -n app.smallthingz.reverb/.MainActivity
```

Open range export on a test recording, play and pause, scrub to both ends, hide and reopen the timeline, and switch theme during playback. Compare the line position, color, visibility and frame scheduling with main on the same device and fixture. Record separately which ABIs only cross-linked and which ran the JNI vector and rendered the timeline on Android.
