# Required Android Rust build

Every app variant uses Rust for shuttle FIR, Library row gesture decisions and
display analysis. There is no backend switch. Kotlin still owns Android Views,
capture lifecycle, frame publication and the shared coefficient table. C
validates JNI bounds and manages scratch and admission. The app loads one
`libreverb_file_move.so` per ABI.

## Prerequisites

Prepare JDK, SDK 37, NDK 29.0.14206865 and CMake 3.22.1. Explicitly provision
Rust and the matching build-std cache **before** building, including for CI and
F-Droid. The following optional provisioning commands require network access;
alternatively restore the same prepopulated Rust toolchain and Cargo cache.

    rustup toolchain install nightly-2025-09-18 --profile minimal --component rust-src
    rustup run nightly-2025-09-18 cargo build --manifest-path app/src/main/rust/Cargo.toml --locked -Zbuild-std=core --release --target riscv64-linux-android --target-dir app/build/rust-prefetch

With cached Gradle distribution and dependencies:

    python3 scripts/bootstrap-native-ui.py
    ./gradlew --offline :app:assembleDebug

CMake runs the pinned compiler via rustup without auto-install and uses Cargo
`--frozen`. Missing inputs are build failures. All five ABIs compile core from
source because riscv64 Android lacks prebuilt standard libraries. The Android
linker is supplied by the NDK. Do not enable fast math: tap order and float
subtraction precision are part of PCM compatibility.

## Qualification

Linux host checks require JAVA_HOME (JDK headers), Kotlin 2.x, GCC/gcov and
rustup on PATH. Gradle unit tests build the Linux host JNI library too.

    scripts/test-rust-jni.sh
    scripts/visualization/check-jni.sh
    scripts/test_native_shuttle_host.sh --output-dir app/build/check-rust
    CC=gcc scripts/benchmark_shuttle_host.sh

The first check exercises the production JNI boundary against 512 gesture
cases and raw Kotlin scalar FIR values. The sanitizer covers C, not Rust.
The benchmark compares five alternating trials byte-for-byte with a pre-Rust
commit available in local Git history. The 6,913-source-frame, step ≤6 limit
is for bounded shuttle grains, not the general file-rate converter. Unmodified
forward playback still avoids filtering. Reverse and decimated grains use Rust.

Host parity and ELF links do not qualify the APK. Test release shrinking, APK
alignment, actual load and symbol resolution, UI gestures, visualization detach
and reconnect, RangePreviewContinuityReliability, cancellation, storage rename
and per-device CPU and memory before release. No background savings follow
from a display or preview benchmark.
