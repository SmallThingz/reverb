#!/bin/bash
# Linux, JDK 21, Kotlin/JVM and the project's pinned Rust nightly.
set -euo pipefail
cd "$(dirname "$0")/../../.."
out=$(mktemp -d)
echo "Trace: $out/trace.tsv"
core=native/capture
src=app/src/main/java/app/smallthingz/reverb
rustup run nightly-2025-09-18 cargo build --release --frozen --target-dir "$out" \
    --manifest-path "$core/Cargo.toml"
"${CC:-cc}" -std=c11 -O2 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" "$core/tests/bridge.c" \
    "$out/release/libreverb_capture.a" -Wl,--exclude-libs,ALL,--no-undefined -o "$out/probe.so"
# Optionally use the unmodified pre-migration queue as an independent oracle.
if [[ -n "${REVERB_BASELINE:-}" ]]; then
    for file in CaptureControlMailbox CaptureReadIdentity CapturePcmRing; do
        git show "$REVERB_BASELINE:$src/$file.kt" > "$out/$file.kt"
    done
    src=$out
else
    scripts/build-host-jni.sh "$out"
    export LD_LIBRARY_PATH="$out${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
files=("$src"/{CaptureControlMailbox,CaptureReadIdentity,CapturePcmRing}.kt)
if grep -q 'transferToWriter(packet: Packet, target:' "$src/CapturePcmRing.kt"; then
    cat > "$out/OriginalScratch.kt" <<'KT'
package app.smallthingz.reverb
// The original API required caller-owned scratch. The fixture runs one writer at a time.
private val scratch = ByteArray(786_432)
internal fun CapturePcmRing.transferToWriter(packet: CapturePcmRing.Packet): ByteArray {
    transferToWriter(packet, scratch)
    return scratch
}
KT
    files+=("$out/OriginalScratch.kt")
fi
"${KOTLINC:-kotlinc}" "${files[@]}" "$core/tests/Replay.kt" -d "$out/classes"
"${KOTLIN:-kotlin}" -cp "$out/classes" app.smallthingz.reverb.ReplayKt "$out/probe.so" > "$out/trace.tsv"
wc -l "$out/trace.tsv"
sha256sum "$out/trace.tsv"
