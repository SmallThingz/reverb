# NativeComponents.cmake selects the Android Rust target, pinned compiler and RISC-V std build.
get_filename_component(range_root "${CMAKE_CURRENT_LIST_DIR}/../rust/range-playhead" ABSOLUTE)
set(range_cargo "${CMAKE_CURRENT_BINARY_DIR}/range-playhead-cargo")
set(range_archive "${range_cargo}/${rust_target}/release/libreverb_range_playhead.a")
# Apply target and source remaps to the path dependency as well as the shim.
string(ASCII 31 range_flag_separator)
string(JOIN "${range_flag_separator}" range_rustflags
    "--remap-path-prefix=${component_root}=/reverb/native-components"
    "--remap-path-prefix=${range_root}=/reverb/range-playhead"
    "-Clink-arg=--target=${CMAKE_C_COMPILER_TARGET}")
add_custom_command(
    OUTPUT "${range_archive}"
    COMMAND "${CMAKE_COMMAND}" -E env
        "CARGO_TARGET_${cargo_target}_LINKER=${CMAKE_C_COMPILER}"
        "CARGO_ENCODED_RUSTFLAGS=${range_rustflags}"
        "CC_${cc_target}=${CMAKE_C_COMPILER}"
        "CFLAGS_${cc_target}=--target=${CMAKE_C_COMPILER_TARGET}"
        "AR_${cc_target}=${CMAKE_AR}"
        "${RUSTUP_EXECUTABLE}" run "${rust_toolchain}" cargo build ${build_std}
        --locked --release --lib --target "${rust_target}" --target-dir "${range_cargo}"
        --manifest-path "${range_root}/Cargo.toml"
    WORKING_DIRECTORY "${range_root}"
    DEPENDS "${range_root}/Cargo.toml" "${range_root}/Cargo.lock" "${component_root}/Cargo.toml"
    DEPFILE "${range_cargo}/${rust_target}/release/libreverb_range_playhead.d"
    COMMENT "Building the Range Export playhead for ${ANDROID_ABI}"
    VERBATIM)
add_custom_target(reverb_range_playhead_rust DEPENDS "${range_archive}")
add_library(reverb_range_playhead_jni SHARED reverb_range_playhead_jni.c)
add_dependencies(reverb_range_playhead_jni reverb_range_playhead_rust)
target_compile_features(reverb_range_playhead_jni PRIVATE c_std_11)
target_compile_options(reverb_range_playhead_jni PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    "-fdebug-prefix-map=${CMAKE_CURRENT_LIST_DIR}=/reverb/native-src"
    "-fdebug-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=/reverb/native-build"
    "-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/android-ndk")
target_link_options(reverb_range_playhead_jni PRIVATE "-Wl,--gc-sections,--exclude-libs,ALL,--no-undefined"
    "-Wl,-z,max-page-size=16384,-z,common-page-size=16384")
target_link_libraries(reverb_range_playhead_jni PRIVATE "${range_archive}" dl m log)
