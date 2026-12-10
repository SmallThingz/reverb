# Included by the app's Android CMake project. Cargo supplies the archive; the
# NDK shared target is visible to AGP's per-ABI packaging and symbol stripping.
if(NOT ANDROID)
    message(FATAL_ERROR "Reverb's Android UI requires the Android NDK toolchain")
endif()
get_filename_component(reverb_repo "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
set(reverb_crate "${reverb_repo}/app/src/main/rust/reverb-ui")
foreach(manifest IN ITEMS native-ui/crates/native-ui/Cargo.toml native-ui/third_party/jni-macros/Cargo.toml native-components/Cargo.toml)
    if(NOT EXISTS "${reverb_repo}/${manifest}")
        message(FATAL_ERROR "Missing ${manifest}. Initialize the pinned native-ui and native-components submodules.")
    endif()
endforeach()

set(reverb_target_armeabi-v7a armv7-linux-androideabi)
set(reverb_target_arm64-v8a aarch64-linux-android)
set(reverb_target_x86 i686-linux-android)
set(reverb_target_x86_64 x86_64-linux-android)
set(reverb_target_riscv64 riscv64-linux-android)
set(reverb_triple "${reverb_target_${ANDROID_ABI}}")
if(NOT reverb_triple OR NOT CMAKE_C_COMPILER_TARGET)
    message(FATAL_ERROR "Missing Rust target or NDK clang target for ${ANDROID_ABI}")
endif()
find_program(REVERB_RUSTUP rustup REQUIRED)
set(reverb_toolchain 1.94.0)
set(reverb_std_flags)
if(ANDROID_ABI STREQUAL "riscv64")
    # Tier 3 has no distributed rust-std. This nightly meets the 1.94 MSRV.
    set(reverb_toolchain nightly-2026-03-05)
    set(reverb_std_flags -Zbuild-std=std,panic_abort)
endif()
string(REPLACE "-" "_" reverb_cc_suffix "${reverb_triple}")
string(TOUPPER "${reverb_cc_suffix}" reverb_cargo_suffix)
set(reverb_cargo_dir "${CMAKE_CURRENT_BINARY_DIR}/reverb-ui-cargo")
set(reverb_archive "${reverb_cargo_dir}/${reverb_triple}/release/libreverb_ui.a")
string(ASCII 31 reverb_separator)
string(JOIN "${reverb_separator}" reverb_rustflags
    "--remap-path-prefix=${reverb_repo}=/reverb"
    "-Clink-arg=--target=${CMAKE_C_COMPILER_TARGET}")
# Keep the crate version, source file and line in Rust diagnostics across build hosts.
set(reverb_cargo_home "$ENV{CARGO_HOME}")
if(NOT reverb_cargo_home AND DEFINED ENV{HOME})
    set(reverb_cargo_home "$ENV{HOME}/.cargo")
endif()
if(reverb_cargo_home)
    get_filename_component(reverb_registry "${reverb_cargo_home}/registry/src" ABSOLUTE
        BASE_DIR "${reverb_crate}")
    string(APPEND reverb_rustflags "${reverb_separator}--remap-path-prefix=${reverb_registry}=/cargo")
endif()
add_custom_command(OUTPUT "${reverb_archive}"
    COMMAND "${CMAKE_COMMAND}" -E env
        "CARGO_TARGET_${reverb_cargo_suffix}_LINKER=${CMAKE_C_COMPILER}"
        "CARGO_ENCODED_RUSTFLAGS=${reverb_rustflags}"
        "CC_${reverb_cc_suffix}=${CMAKE_C_COMPILER}"
        "CFLAGS_${reverb_cc_suffix}=--target=${CMAKE_C_COMPILER_TARGET}"
        "AR_${reverb_cc_suffix}=${CMAKE_AR}"
        "${REVERB_RUSTUP}" run "${reverb_toolchain}" cargo build ${reverb_std_flags}
        --locked --release --lib --target "${reverb_triple}" --target-dir "${reverb_cargo_dir}"
        --manifest-path "${reverb_crate}/Cargo.toml"
    WORKING_DIRECTORY "${reverb_crate}"
    DEPENDS "${reverb_crate}/Cargo.toml" "${reverb_crate}/Cargo.lock"
        "${reverb_repo}/native-ui/Cargo.toml" "${reverb_repo}/native-ui/crates/native-ui/Cargo.toml"
        "${reverb_repo}/native-components/Cargo.toml"
    DEPFILE "${reverb_cargo_dir}/${reverb_triple}/release/libreverb_ui.d"
    COMMENT "Building Reverb Android Views for ${ANDROID_ABI}"
    VERBATIM)
add_custom_target(reverb_ui_rust DEPENDS "${reverb_archive}")
set(reverb_stub "${CMAKE_CURRENT_BINARY_DIR}/reverb_ui.c")
file(GENERATE OUTPUT "${reverb_stub}" CONTENT "/* JNI entry points are defined in the Rust archive. */\n")
set(reverb_exports "${CMAKE_CURRENT_BINARY_DIR}/reverb_ui.exports")
file(GENERATE OUTPUT "${reverb_exports}" CONTENT "{ global: Java_app_smallthingz_reverb_*; stui_v1_inspection_color; stui_v1_grain_strip; stui_v1_reader_page_ink; local: *; };\n")
add_library(reverb_ui SHARED "${reverb_stub}")
set_property(TARGET reverb_ui APPEND PROPERTY LINK_DEPENDS "${reverb_exports}")
add_dependencies(reverb_ui reverb_ui_rust)
target_link_libraries(reverb_ui PRIVATE "-Wl,--whole-archive" "${reverb_archive}" "-Wl,--no-whole-archive" dl m log)
target_link_options(reverb_ui PRIVATE "-Wl,--version-script=${reverb_exports},--gc-sections,--no-undefined"
    "-Wl,-z,max-page-size=16384,-z,common-page-size=16384")

# NativeSurfaceMaterial loads this library by name before probing colorNative.
enable_language(CXX)
set(surface_platform "${reverb_repo}/native-components/platform")
add_library(smallthingz_ui_jni SHARED "${surface_platform}/android/surface_material.cpp")
target_include_directories(smallthingz_ui_jni PRIVATE "${surface_platform}/common/include")
target_compile_options(smallthingz_ui_jni PRIVATE -fno-exceptions -fno-rtti)
target_link_libraries(smallthingz_ui_jni PRIVATE reverb_ui)
target_link_options(smallthingz_ui_jni PRIVATE "-Wl,--exclude-libs,ALL,--gc-sections,--no-undefined"
    "-Wl,-z,max-page-size=16384,-z,common-page-size=16384")
