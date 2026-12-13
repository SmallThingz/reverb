#!/bin/bash
# Linux host CPU time through mock JNI. Not a device or battery benchmark.
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
echo "Raw results: $out"
: "${JAVA_HOME:?set JAVA_HOME to a JDK}"
git show "${REVERB_BASELINE:-142bae7419055ffc219f0336822dc866c1435549}:app/src/main/cpp/shuttle_pcm.c" > "$out/base.c"
RUSTUP_AUTO_INSTALL=0 rustup run nightly-2025-09-18 cargo build --release --frozen \
    --target-dir "$out/cargo" --manifest-path app/src/main/rust/Cargo.toml
for mode in base rust; do
    source=$PWD/app/src/main/cpp/shuttle_pcm.c
    args=()
    case "$mode" in
        base) source=$out/base.c; args=(-DLEGACY_RAW_FIR) ;;
        rust) args=("$out/cargo/release/libreverb_shuttle.a") ;;
    esac
    "${CC:-clang}" -O3 -std=c11 -Wall -Wextra -Werror \
        -fno-fast-math -fno-associative-math -ffp-contract=off \
        -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -DPRODUCTION_SOURCE="\"$source\"" \
        app/src/test/cpp/shuttle_jni_bench.c "${args[@]}" -Wl,--gc-sections -Wl,--wrap=malloc -lm -o "$out/$mode"
done
cd "$out"
for run in 1 2 3 4 5; do
    modes="base rust"
    if ((run % 2 == 0)); then modes="rust base"; fi
    for mode in $modes; do
        "./$mode" "$mode.$run.bin" > "$mode.$run.txt"
        cmp base.1.bin "$mode.$run.bin"
    done
done
sha256sum base.1.bin
python3 - <<'PY'
from collections import defaultdict
from statistics import median
def timings(mode):
    values = defaultdict(list)
    for run in range(1, 6):
        for line in open(f'{mode}.{run}.txt'):
            *key, us = line.split()
            values[tuple(map(int, key))].append(float(us))
    return {key: median(times) for key, times in values.items()}

base = timings('base')
for mode in ('rust',):
    groups = defaultdict(list)
    for key, us in timings(mode).items():
        channels, reverse, src, dst = key
        group = 'unity' if src == dst else 'fractional' if (src-1) % (dst-1) else 'integer'
        groups[group, channels].append(100 * (us / base[key] - 1))
    for key, changes in sorted(groups.items()):
        print(mode, key, f'median cpu delta {median(changes):+.1f}%, worst {max(changes):+.1f}%')
PY
