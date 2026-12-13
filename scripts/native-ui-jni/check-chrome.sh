#!/bin/sh
# Linux with JDK, Kotlin, JUnit 4 and the pinned wasm32 Rust target.
set -eu
cd "$(dirname "$0")/../.."
: "${JUNIT_CP:?set JUNIT_CP to JUnit 4 and Hamcrest}"
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
scripts/build-host-jni.sh "$d"
j=app/src/main/java/app/smallthingz/reverb
"${KOTLINC:-kotlinc}" -classpath "$JUNIT_CP" "$j/LibraryRouter.kt" "$j/nativeui/LibraryChrome.kt" "$j/nativeui/SettingsChrome.kt" \
    app/src/reference/java/app/smallthingz/reverb/LibraryEmptyStateReference.kt \
    app/src/test/java/app/smallthingz/reverb/nativeui/LibraryChromeTest.kt app/src/test/java/app/smallthingz/reverb/nativeui/NativeSettingsTopBarGeometryTest.kt \
    scripts/native-ui-jni/ChromeTrace.kt -d "$d/classes"
export LD_LIBRARY_PATH="$d"
"${KOTLIN:-kotlin}" -classpath "$d/classes:$JUNIT_CP" org.junit.runner.JUnitCore app.smallthingz.reverb.nativeui.LibraryChromeTest app.smallthingz.reverb.nativeui.NativeSettingsTopBarGeometryTest
"${KOTLIN:-kotlin}" -classpath "$d/classes" app.smallthingz.reverb.ChromeTraceKt > "$d/android.txt"
rustup run nightly-2025-09-18 cargo build --manifest-path ui/reverb-ui/wasm/Cargo.toml --frozen \
    --target wasm32-unknown-unknown --release --target-dir "$d/wasm"
wasm="$d/wasm/wasm32-unknown-unknown/release/reverb_library_chrome.wasm"
"${NODE:-node}" - "$wasm" <<'JS' > "$d/wasm.txt"
const fs = require("node:fs");
const module = new WebAssembly.Module(fs.readFileSync(process.argv[2]));
if (WebAssembly.Module.imports(module).length) throw Error("Unexpected Wasm import");
const exports = new WebAssembly.Instance(module).exports;
const functions = Object.keys(exports).filter(name => typeof exports[name] === "function");
if (functions.sort().join() !== "activity,curve_controls,curve_drag,drag,home_clock,home_poses,home_snapshot,home_surface,incident,layout,library_binding,library_chrome,library_delta,library_host,library_lookup,library_pending,library_progress,library_publication,library_reopen,library_undo,main_layers,main_navigate,main_surfaces,onboarding_chrome,onboarding_page,player_binding,player_chrome,player_controls,player_source,recording_menu,retention_amount,retention_form,seek,settings_actions,settings_chrome,settings_picker,settings_reconcile,settings_sections,tile_editor,tile_section,touch_axis") throw Error("Unexpected callable export");
for (const count of [-1, 0, 1, 2, 2147483647]) {
    for (let flags = 0; flags < 2048; flags++) console.log(exports.library_chrome(count, flags));
}
for (let flags = 0; flags < 128; flags++) console.log(exports.library_pending(flags));
for (let flags = 0; flags < 32; flags++) for (const sample of [-1, 0, .3, .7, 1, 3, NaN, Infinity])
    console.log(exports.library_progress(.5, sample, flags).toString());
for (let flags = 0; flags < 64; flags++) console.log(exports.recording_menu(flags));
for (let flags = 0; flags < 1024; flags++) console.log(exports.settings_chrome(flags));
for (let flags = 0; flags < 8192; flags++) console.log(exports.settings_sections(flags));
for (let flags = 0; flags < 128; flags++) console.log(exports.settings_actions(flags));
for (let flags = 0; flags < 144; flags++) console.log(exports.settings_picker(flags));
for (let flags = 0; flags < 32768; flags++) console.log(exports.settings_reconcile(flags));
for (let flags = 0; flags < 4096; flags++) console.log(exports.onboarding_chrome(flags));
for (let flags = 0; flags < 4096; flags++) console.log(exports.onboarding_page(flags));
for (let pager = 0; pager < 2048; pager++) console.log(exports.onboarding_chrome((pager << 12) | 5));
for (const count of [-1, 0, 7, 8]) for (let flags = 0; flags < 256; flags++)
    console.log(exports.tile_section(count, 8, flags));
for (let slot = 0; slot < 8; slot++) for (let facts = 0; facts < 2048; facts++)
    console.log(exports.tile_section(8, 8, (facts & 255) | ((facts & 768) << (2 * slot)) | ((facts & 1024) << (14 + slot))));
for (const limit of [-1, 0, 59, 60, 120]) for (let flags = 0; flags < 512; flags++)
    console.log(exports.tile_editor(60, limit, flags | (Math.max(1, limit) << 9)));
for (let start = -99; start <= 100; start++) for (const outside of [0, 1])
    console.log(exports.touch_axis(start, start + 48, 96, 48, outside).toString());
for (let slot = 0; slot <= 10; slot++) for (const width of [0, 199, 1081]) for (const height of [0, 421, 2321])
    for (const density of [1, 1.5, 2.625, 3.5]) for (const child of [-1, 0, 100, 201])
        console.log(exports.layout(slot, width, height, density, 3, 91, 4, 89, 128, child, 95).toString());
for (const x of [0, 13, 50, 87, 100]) {
    const start = exports.drag(0, 0n, 0, x, 100);
    console.log(start.toString());
    const first = exports.drag(1, start, 0, 0, 10);
    for (const delta of [-15, 3, 10, 74]) {
        const moved = exports.drag(1, first, 0, delta, 10);
        console.log(moved.toString());
        for (let flags = 0; flags <= 8; flags++) console.log(exports.drag(1, moved, flags, 1, 64).toString());
    }
}
for (let delta = -200; delta <= 600; delta++) console.log(exports.drag(2, 0n, 80, 120, delta).toString());
const rawBits = new DataView(new ArrayBuffer(4));
for (let raw = 0; raw <= 100; raw++) {
    rawBits.setFloat32(0, raw / 100);
    console.log(exports.drag(3, 0n, rawBits.getInt32(0), 0.25, 0.4).toString());
}
for (let mode = 0n; mode <= 1n; mode++) for (let flags = 0; flags < 32; flags++)
    for (const pose of [0, .2, .5, 1]) {
        rawBits.setFloat32(0, pose);
        console.log(exports.drag(4, BigInt(rawBits.getInt32(0)) << 32n | mode, flags, .5, .2).toString());
    }
for (let flags = 0; flags < 256; flags++) console.log(exports.drag(5, 0n, flags, 0, 0).toString());
for (let route = 0; route < 8; route++) for (let delta = -50; delta <= 50; delta++)
    console.log(exports.drag(6, 0x3e8000003f000000n, route, delta, 100).toString());
for (let flags = 0n; flags < 16n; flags++) for (let event = 0; event <= 8; event++)
    for (const pose of [0, .2, .5, 1])
        console.log(exports.drag(7, 0x3f40000000000000n | flags, event, pose, .3).toString());
for (let facts = 0; facts < 1024; facts++) console.log(exports.activity(facts));
for (let facts = 0; facts < 2048; facts++) console.log(exports.main_layers(facts).toString());
for (let facts = 0; facts < 2048; facts++) {
    const geometry = Number(exports.main_layers(facts) & 0x3ffe0n);
    for (const density of [1, 1.25, 2.625, 3.5])
        for (const inset of [0, 89]) for (const child of [-2, -1, 1084])
            console.log(exports.layout(11, 1081, 2321, density, 3, 91, 4, inset, geometry, child, 100).toString());
}
for (let event = 0; event < 9; event++) for (let target = 0; target < 3; target++)
    for (const duration of [0, 41, 50, 1000, 2147483647])
        for (const value of [-2147483648, -1, 0, 17, 80, 0x3f000000, 2147483647])
            console.log(exports.seek(event * 4 + target, duration, 10, 75, value, 0x3f800000).toString());
const sec = value => { rawBits.setFloat32(0, value); return rawBits.getInt32(0); };
for (const op of [36, 37, 40, 41, 44, 45, 48, 49])
    for (const duration of [0, .02, 10, 16777216])
        for (const request of [-1, .05, 4, duration])
            console.log(exports.seek(op, sec(duration), sec(1), sec(5), sec(request), sec(.05)).toString());
for (let f = 0; f < 4096; f++) console.log(exports.player_source(f));
for (let f = 0; f < 512; f++) console.log(exports.player_controls((f & 63) | ((f & 64) << 1) | ((f & 384) << 6)));
for (let facts = 0; facts < 8192; facts++) console.log(exports.player_chrome(facts));
for (let word = 0; word < 512; word++) console.log(exports.player_binding((word & 7) | ((word >> 3) << 13)));
for (const hz of [20, 21, 999, 19999, 20000]) for (let db = -96; db <= 0; db++)
    console.log(exports.curve_controls(hz === 20 ? 0 : 20, hz, hz === 20000 ? 0 : 20000, db).toString());
for (let dx = -190; dx <= 190; dx++) for (const dy of [-111, -4, 0, 81])
    console.log(exports.curve_drag(217, 132, dx, dy, 8, 37, 31, 360, 192).toString());
for (const size of [0, 1]) for (const value of [-1, 0, 1.5, 35791395, Number.MAX_VALUE])
    console.log(exports.retention_amount(size, value).toString());
for (let flags = 0; flags < 32; flags++) for (const rate of [0, 48000]) for (const time of [-1, 0, 3])
    for (const bytes of [-1n, 0n, 1n, 4097n, 9223372036854775807n])
        console.log(exports.retention_form(flags, rate, 4, time, 0, bytes, 0n));
console.log(exports.home_poses());
for (let flags = 0; flags < 16384; flags++) console.log(exports.home_surface(flags));
for (let flags = 0; flags < 32; flags++) console.log(exports.home_clock(flags));
for (let flags = 0; flags < 16384; flags++) for (const sequence of [-1n, 0n, 1n])
    console.log(exports.home_snapshot(1n, 1n, sequence, 0n, flags));
for (let saved = 0n; saved < 16n; saved++) {
    const initial = exports.main_navigate(saved, 0, -1, 0, 0);
    for (const event of [0, 1, 2, 4, 8, 1001, 1002, 1003, 1004]) {
        const state = exports.main_navigate(initial, event, -1, 52, 100);
        console.log(state.toString());
        for (let bits = 0; bits < 64; bits++)
            console.log(exports.main_surfaces(state, (bits & 15) | ((bits & 48) << 4)));
    }
}
for (let flags = 0; flags < 256; flags++) for (const elapsed of [-1n, 0n, 1n, 1001n, 9223372036854775807n])
    console.log(exports.incident(0, flags, elapsed).toString());
for (let flags = 0; flags < 32; flags++) console.log(exports.incident(1, flags, 0n).toString());
for (const delay of [500n, 1000n, 16000n, 30000n]) console.log(exports.incident(2, 0, delay).toString());
for (let flags = 0; flags < 256; flags++) console.log(exports.library_host(flags));
for (let flags = 0; flags < 512; flags++) console.log(exports.library_binding(flags));
for (const old of [0, 48, 57, 80, 255]) for (let holder = 0; holder < 64; holder++) for (const facts of [0, 3, 12, 16, 511])
    console.log(exports.library_binding((old << 16) | (holder << 10) | 512 | facts));
for (let flags = 0; flags < 512; flags++) console.log(exports.library_publication(flags));
for (let word = 0; word < 256; word++) console.log(exports.library_undo(word));
for (const rows of [0, 1, 5, 512, 65535]) for (const owners of [0, 1, 2, 3, 255, 256, 65535])
    console.log(exports.library_lookup((rows << 16) | owners));
for (let flags = 0; flags < 8192; flags++) {
    console.log(exports.library_delta(flags));
    console.log(exports.library_reopen(flags));
}
JS
cmp "$d/android.txt" "$d/wasm.txt"
printf 'Matched %s chrome projections in JNI and Wasm\n' "$(wc -l < "$d/wasm.txt")"
printf 'UI-only Wasm: %s bytes\n' "$(wc -c < "$wasm")"
