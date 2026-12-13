#!/bin/sh
# Linux x86_64, Kotlin 2.x and Rust 1.90+. No Android or recording data required.
set -eu
cd "$(dirname "$0")/../.."
case "$(uname -sm)" in
  'Linux x86_64') ;;
  *) echo "This host CPU timer requires Linux x86_64" >&2; exit 2 ;;
esac
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
kt=app/src/test/java/app/smallthingz/reverb/AudioVisualizationAnalyzer.kt
rs=app/src/main/rust/visualization.rs
sha256sum "$kt" "$rs" scripts/visualization/Oracle.kt scripts/visualization/compare.rs
# Check the exact source under no_std as required by the Android static library.
printf '#![no_std]\n#[path="%s/%s"] pub mod visualization;\n' "$PWD" "$rs" > "$d/no_std.rs"
rustc --edition=2021 --crate-type=lib -C opt-level=s "$d/no_std.rs" -o "$d/check.rlib"
rustc --edition=2021 -C opt-level=3 scripts/visualization/compare.rs -o "$d/compare"
"${KOTLINC:-kotlinc}" "$kt" "app/src/main/java/app/smallthingz/reverb/RustVisualization.kt" scripts/visualization/Oracle.kt -d "$d/kotlin"
"${KOTLIN:-kotlin}" -classpath "$d/kotlin" app.smallthingz.reverb.OracleKt "$d/cases.bin" > "$d/kotlin.log"
"$d/compare" "$d/cases.bin" > "$d/rust.log"
cat "$d/kotlin.log" "$d/rust.log"
test "$(tail -1 "$d/kotlin.log")" = "$(tail -1 "$d/rust.log")"
