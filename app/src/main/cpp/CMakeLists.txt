cmake_minimum_required(VERSION 3.22.1)
project(reverb_file_move LANGUAGES C)
add_library(reverb_file_move SHARED no_replace_file_move.c shuttle_pcm.c)
set_source_files_properties(shuttle_pcm.c PROPERTIES
    COMPILE_OPTIONS "-fno-fast-math;-fno-associative-math;-ffp-contract=off")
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

option(REVERB_RUST_SHUTTLE "Use the Rust shuttle FIR instead of the C compatibility kernel" OFF)
option(REVERB_RUST_VISUALIZATION "Opt in to display-only Rust analyzer" OFF)
if(REVERB_RUST_SHUTTLE)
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
    target_sources(reverb_file_move PRIVATE library_route.c)
    set(cargo_dir "${CMAKE_CURRENT_BINARY_DIR}/cargo")
    if(REVERB_RUST_VISUALIZATION)
        target_sources(reverb_file_move PRIVATE visualization.c)
        string(APPEND cargo_dir "-visual")
        set(visual_args --features visualization)
        set(visual_sources "${src}/visualization.rs" "${src}/visualization_ffi.rs")
    endif()
    set(lib "${cargo_dir}/${triple}/release/libreverb_shuttle.a")
    # RISC-V Android is Tier 3. Build core from the same pinned compiler for every ABI.
    add_custom_command(OUTPUT "${lib}"
        COMMAND "${CMAKE_COMMAND}" -E env "RUSTFLAGS=--remap-path-prefix=${src}=/reverb/rust --remap-path-prefix=${ui}=/reverb/ui"
            "${RUSTUP}" run nightly-2025-09-18 cargo build --frozen -Zbuild-std=core
            --release ${visual_args} --target "${triple}" --target-dir "${cargo_dir}"
        WORKING_DIRECTORY "${src}"
        DEPENDS ${visual_sources} "${src}/Cargo.toml" "${src}/Cargo.lock" "${src}/shuttle.rs" "${src}/library.rs"
            "${ui}/Cargo.toml" "${ui}/src/lib.rs" VERBATIM)
    add_custom_target(build_rust_shuttle DEPENDS "${lib}")
    add_dependencies(reverb_file_move build_rust_shuttle)
    target_compile_definitions(reverb_file_move PRIVATE REVERB_RUST_SHUTTLE)
    target_link_libraries(reverb_file_move PRIVATE "${lib}")
    target_link_options(reverb_file_move PRIVATE "-Wl,--exclude-libs,libreverb_shuttle.a")
endif()
