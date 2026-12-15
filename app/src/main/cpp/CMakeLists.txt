cmake_minimum_required(VERSION 3.22.1)
project(reverb_file_move LANGUAGES C)
# This unit asserts SDK layout only; it contributes no runtime symbols.
add_library(reverb_file_move SHARED ndk_abi_checks.c)
target_link_libraries(reverb_file_move PRIVATE m)
set_target_properties(reverb_file_move PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED YES)
# Stable debug paths keep the linker-generated build ID independent of checkout location.
target_compile_options(reverb_file_move PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    "-fdebug-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=/reverb/native-src"
    "-fdebug-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=/reverb/native-build")
if(CMAKE_ANDROID_NDK AND IS_DIRECTORY "${CMAKE_ANDROID_NDK}")
    target_compile_options(reverb_file_move PRIVATE
        "-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/android-ndk")
endif()
target_link_options(reverb_file_move PRIVATE
    "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" "-Wl,--no-undefined")

set(triple_armeabi-v7a armv7-linux-androideabi)
set(triple_arm64-v8a aarch64-linux-android)
set(triple_x86 i686-linux-android)
set(triple_x86_64 x86_64-linux-android)
set(triple_riscv64 riscv64-linux-android)
set(triple "${triple_${ANDROID_ABI}}")
if(NOT triple)
    message(FATAL_ERROR "No Rust target mapping for ${ANDROID_ABI}")
endif()
find_program(RUSTUP rustup REQUIRED)
get_filename_component(src "${CMAKE_CURRENT_SOURCE_DIR}/../rust" REALPATH)
get_filename_component(ui "${src}/../../../../ui/reverb-ui" REALPATH)
set(jni_map "${CMAKE_CURRENT_SOURCE_DIR}/jni_exports.map")
set_property(TARGET reverb_file_move APPEND PROPERTY LINK_DEPENDS "${jni_map}")
target_compile_options(reverb_file_move PRIVATE -include "${CMAKE_CURRENT_SOURCE_DIR}/jni_layout.h")
set(cargo_dir "${CMAKE_CURRENT_BINARY_DIR}/cargo")
set(lib "${cargo_dir}/${triple}/release/libreverb_shuttle.a")
# RISC-V Android is Tier 3. Build core from the same pinned compiler for every ABI.
add_custom_command(OUTPUT "${lib}"
    COMMAND "${CMAKE_COMMAND}" -E env RUSTUP_AUTO_INSTALL=0 CARGO_NET_OFFLINE=true
        "RUSTFLAGS=--remap-path-prefix=${src}=/reverb/rust --remap-path-prefix=${ui}=/reverb/ui"
        "${RUSTUP}" run nightly-2025-09-18 cargo build --frozen -Zbuild-std=core
        --release --target "${triple}" --target-dir "${cargo_dir}"
    WORKING_DIRECTORY "${src}"
    DEPENDS "${src}/visualization.rs" "${src}/visualization_ffi.rs" "${src}/Cargo.toml" "${src}/Cargo.lock" "${src}/shuttle.rs" "${src}/library.rs"
        "${src}/recorder.rs"
        "${src}/silence.rs"
        "${src}/gate_packet.rs"
        "${src}/retention_scheduler.rs"
        "${src}/retention_recovery.rs"
        "${src}/sample_window.rs" "${src}/boot_receiver.rs" "${src}/recording_open.rs"
        "${src}/input_observation.rs"
        "${src}/clear_work.rs"
        "${src}/save_publication.rs"
        "${src}/capture_policy.rs" "${src}/playback.rs"
        "${src}/consent.rs"
        "${src}/deletion_wire.rs"
        "${src}/journal_wire.rs"
        "${src}/receipts.rs"
        "${src}/receipts/settlement.rs"
        "${src}/receipts/selection.rs"
        "${src}/catalog.rs"
        "${src}/service_command.rs"
        "${src}/capture_mailbox.rs"
        "${src}/capture_ring_jni.rs" "${src}/../../../../native/capture/ring.rs"
        "${src}/capture_writer.rs" "${src}/capture_writer_jni.rs"
        "${src}/index_stream.rs" "${src}/timeline.rs" "${src}/retirement.rs"
        "${src}/store_boundary.rs"
        "${src}/save_manifest.rs" "${src}/pcm_reference.rs" "${src}/recording_name.rs"
        "${src}/recording_path.rs"
        "${src}/incident_marker.rs"
        "${src}/incident_plan.rs"
        "${src}/incident_history.rs"
        "${src}/cleanup_replay.rs"
        "${src}/provider_identity.rs"
        "${src}/utf16.rs" "${src}/quick_tiles.rs"
        "${src}/no_replace.rs"
        "${src}/flac.rs"
        "${src}/wav.rs" "${src}/wav_jni.rs" "${src}/jni.rs" "${src}/library_jni.rs"
        "${src}/pcm.rs" "${src}/pcm_jni.rs"
        "${src}/shuttle_jni.rs"
        "${src}/grain.rs"
        "${src}/phase.rs"
        "${ui}/Cargo.toml" "${ui}/src/lib.rs" "${ui}/src/onboarding.rs"
        "${ui}/src/quick_tiles.rs" "${ui}/src/layout.rs"
        "${ui}/src/incidents.rs" "${ui}/src/gesture.rs" "${ui}/src/layers.rs" "${ui}/src/seek.rs" "${ui}/src/range.rs"
        "${ui}/src/curve.rs" "${ui}/src/retention.rs" "${ui}/src/home.rs"
        "${ui}/src/library_rows.rs" "${src}/waveform.rs" VERBATIM)
add_custom_target(build_rust_shuttle DEPENDS "${lib}")
add_dependencies(reverb_file_move build_rust_shuttle)
target_link_libraries(reverb_file_move PRIVATE "${lib}")
target_link_options(reverb_file_move PRIVATE "-Wl,--version-script=${jni_map}")
set(jni_roots "${CMAKE_CURRENT_SOURCE_DIR}/jni_rust_symbols")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${jni_roots}")
file(STRINGS "${jni_roots}" rust_jni_symbols)
foreach(symbol IN LISTS rust_jni_symbols)
    target_link_options(reverb_file_move PRIVATE "-Wl,-u,${symbol}")
endforeach()
