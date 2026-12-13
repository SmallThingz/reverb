# Android shuttle FIR

The default build, including F-Droid, needs no Rust compiler. The opt-in backend
replaces only the PCM16 shuttle filter in the existing JNI library, not Android
capture, file movement, playback lifecycle or web UI. Only one kernel is linked.
The Kotlin fallback still handles unavailable libraries and unsupported geometry.

RISC-V Android needs a source build of core. Explicitly provision the pinned
compiler and its build-std cache first (Linux example):

    rustup toolchain install nightly-2025-09-18 --profile minimal --component rust-src
    cargo +nightly-2025-09-18 build --manifest-path app/src/main/rust/Cargo.toml --locked -Zbuild-std=core --release --target riscv64-linux-android --target-dir app/build/rust-prefetch
    python3 scripts/bootstrap-native-ui.py
    ./gradlew -PreverbRust=true :app:assembleDebug

CMake uses frozen Cargo builds, no implicit toolchain install. The release static
library has no third-party crate dependencies. C validates dimensions, owns
the scratch buffer, calls admission every 128 frames and publishes 2305-frame
blocks. Rust borrows raw PCM and output only during each tile. It extends edge
samples once per grain to remove tap clamps. Float subtraction and tap order
must match Kotlin; do not enable fast math.

Host checks with JDK headers under JAVA_HOME, Linux GCC/gcov and Clang:

    scripts/test_native_shuttle_host.sh --output-dir app/build/check-c
    REVERB_RUST_SHUTTLE=1 scripts/test_native_shuttle_host.sh --output-dir app/build/check-rust
    CC=clang scripts/benchmark_shuttle_host.sh

The benchmark requires the baseline commit in local Git history. It compares
all result bytes across five alternating process-CPU trials using mock JNI.
Unity tests the low-level boundary only; production bypasses JNI there.
The sanitizer harness instruments C, not the Rust archive. Before removing C,
verify both packaged builds on Android, including five ABI ELF alignment/load,
RangePreviewContinuityReliability raw float and PCM equivalence, cancellation,
storage rename, release size and real-device preview CPU. Host timings say
nothing about background recording power.
