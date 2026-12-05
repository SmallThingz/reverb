#!/usr/bin/env bash
# Build and validate the Linux JVM test library from this checkout's production sources.
set -euo pipefail
export LC_ALL=C
if [[ $# != 2 || $1 != --output-dir || -z $2 ]]; then
    echo "usage: $0 --output-dir DIR" >&2
    exit 2
fi
: "${JAVA_HOME:?set JAVA_HOME to a Linux JDK}"
root=$(cd -- "$(dirname -- "$0")/.." && pwd)
src=$root/native-components/app/reverb/android
java=$src/java/app/smallthingz/nativecomponents/reverb
mkdir -p -- "$2"
out=$(cd -- "$2" && pwd)
tmp=$(mktemp -d "$out/.native-core.XXXXXXXX")
trap 'rm -r -- "$tmp"' EXIT
trap 'exit 1' HUP INT TERM

classes=(NoReplaceMoveJni ShuttlePcmJni NativeRouteStack CaptureBatchClock OnboardingViewport VisualizationFft AboutBrandJni LibraryRefreshJni PlayerTime TrimGeometry PlayerTimestampMeasure HomeRangeMath CatalogScrollMotionJni WaveformEnvelope)
units=(cpp/no_replace_file_move.c cpp/shuttle_pcm.c route_policy.c capture_batch_clock.cpp onboarding_viewport.cpp cpp/visualization_fft.c cpp/about_brand.cpp cpp/library_refresh.cpp cpp/player_time.cpp cpp/trim_geometry.cpp cpp/timestamp_measure.cpp cpp/home_range_math.cpp cpp/catalog_scroll_motion.cpp cpp/waveform_envelope.c)
classes+=(ExportPcmTile)
units+=(cpp/export_pcm_tile.c)
sources=("$java/ReverbNativeLibraries.java" "$java/EntryPolicy.java")
classes+=(FeedbackTimeout HomeBufferMotion)
units+=(cpp/feedback_timeout.cpp cpp/home_buffer_motion.cpp)
classes+=(FeedbackVisibilityMotion LibraryToolbarMotion SettingsSavePolicy AboutBackdrop)
units+=(cpp/feedback_visibility_motion.cpp cpp/library_toolbar_motion.cpp cpp/settings_save_policy.cpp cpp/about_backdrop.cpp)
classes+=(LibraryAttachPlayback)
units+=(cpp/library_attach_playback.cpp)
classes+=(AboutRoute)
units+=(cpp/about_route.cpp)
classes+=(SettingsCurve)
units+=(cpp/settings_curve.cpp)
projection=(HomeProjectionIds NativeHomeBufferProjection NativeHomeGlyphDrawable)
for cls in "${classes[@]}" "${projection[@]}"; do sources+=("$java/$cls.java"); done
: "${ANDROID_JAR:?set ANDROID_JAR to the compile SDK platform android.jar}"
[[ -r $ANDROID_JAR ]] || { echo "cannot read Android platform jar: $ANDROID_JAR" >&2; exit 1; }
"$JAVA_HOME/bin/javac" -classpath "$ANDROID_JAR" -proc:none -h "$tmp" -d "$tmp" "${sources[@]}"

flags=(-O2 -fPIC -fvisibility=hidden -Wall -Wextra -Werror
       -fno-fast-math -fno-associative-math -ffp-contract=off
       "-I$JAVA_HOME/include" "-I$JAVA_HOME/include/linux")
for i in "${!units[@]}"; do
    case ${units[i]} in
        *.cpp) compiler=("${CXX:-c++}" -std=c++17) ;;
        *.c)   compiler=("${CC:-cc}" -std=c11 -D_GNU_SOURCE) ;;
    esac
    headers=(-include "$tmp/app_smallthingz_nativecomponents_reverb_${classes[i]}.h")
    if [[ ${units[i]} == route_policy.c ]]; then
        headers+=(-include "$tmp/app_smallthingz_nativecomponents_reverb_EntryPolicy.h")
    fi
    "${compiler[@]}" "${flags[@]}" "${headers[@]}" \
        -c "$src/${units[i]}" -o "$tmp/$i.o"
done
"${CXX:-c++}" -std=c++17 "${flags[@]}" -include "$tmp/app_smallthingz_nativecomponents_reverb_ShuttlePcmJni.h" \
    -c "$src/cpp/shuttle_phase.cpp" -o "$tmp/shuttle_phase.o"
headers=()
for cls in "${projection[@]}"; do headers+=(-include "$tmp/app_smallthingz_nativecomponents_reverb_${cls}.h"); done
"${CXX:-c++}" -std=c++17 "${flags[@]}" "${headers[@]}" -c "$src/cpp/home_projection.cpp" -o "$tmp/home_projection.o"
lib=libreverb_file_move.so
"${CXX:-c++}" -shared -Wl,-z,defs "-Wl,-soname,$lib" "$tmp"/*.o -lm -o "$tmp/$lib"
awk '/^JNIEXPORT / {print $4}' "$tmp"/*.h | sort > "$tmp/expected"
"${NM:-nm}" -D --defined-only "$tmp/$lib" | awk '$2 == "T" && $3 ~ /^Java_/ {print $3}' | sort > "$tmp/actual"
diff -u "$tmp/expected" "$tmp/actual"
mv -fT -- "$tmp/$lib" "$out/$lib"
printf '%s\n' "$out/$lib"
