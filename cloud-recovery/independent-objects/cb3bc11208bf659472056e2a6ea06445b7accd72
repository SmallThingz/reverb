# Each AGP ABI/variant gets its own Cargo outputs under the corresponding Ninja build.
get_filename_component(component_root "${CMAKE_CURRENT_LIST_DIR}/../../../../native-components" ABSOLUTE)
set(android_rust_armeabi-v7a armv7-linux-androideabi)
set(android_rust_arm64-v8a aarch64-linux-android)
set(android_rust_x86 i686-linux-android)
set(android_rust_x86_64 x86_64-linux-android)
set(android_rust_riscv64 riscv64-linux-android)
set(rust_target "${android_rust_${ANDROID_ABI}}")
if(NOT rust_target OR NOT ANDROID OR NOT CMAKE_C_COMPILER_TARGET)
    message(FATAL_ERROR "No Android Rust backend configured for ABI '${ANDROID_ABI}' and Clang target '${CMAKE_C_COMPILER_TARGET}'")
endif()

# RISC-V Android has no distributed Rust std. Use the same compiler for every ABI.
# Install with: rustup toolchain install nightly-2025-11-01 --profile minimal --component rust-src
# rustup target add --toolchain nightly-2025-11-01 armv7-linux-androideabi aarch64-linux-android i686-linux-android x86_64-linux-android
set(rust_toolchain nightly-2025-11-01)
find_program(RUSTUP_EXECUTABLE rustup REQUIRED)
if(ANDROID_ABI STREQUAL "riscv64")
    # The locally built std and its registry dependencies otherwise embed developer paths.
    set(build_std -Zbuild-std=std,panic_abort -Ztrim-paths --config "profile.release.trim-paths='all'")
endif()

set(cargo_dir "${CMAKE_CURRENT_BINARY_DIR}/cargo")
set(rust_lib libsmallthingz_native_ui.so)
set(STUI_RUST_LIB "${cargo_dir}/${rust_target}/release/${rust_lib}")
string(REPLACE "-" "_" cc_target "${rust_target}")
string(TOUPPER "${cc_target}" cargo_target)
add_custom_command(
    OUTPUT "${STUI_RUST_LIB}"
    COMMAND "${CMAKE_COMMAND}" -E env
        "CARGO_TARGET_${cargo_target}_LINKER=${CMAKE_C_COMPILER}"
        "CC_${cc_target}=${CMAKE_C_COMPILER}"
        "CFLAGS_${cc_target}=--target=${CMAKE_C_COMPILER_TARGET}"
        "AR_${cc_target}=${CMAKE_AR}"
        "${RUSTUP_EXECUTABLE}" run "${rust_toolchain}" cargo rustc ${build_std}
        --locked --release --lib --no-default-features --features reverb
        --target "${rust_target}" --target-dir "${cargo_dir}"
        --manifest-path "${component_root}/Cargo.toml" --
        "--remap-path-prefix=${component_root}=/reverb/native-components"
        "-Clink-arg=--target=${CMAKE_C_COMPILER_TARGET}"
        "-Clink-arg=-Wl,-soname,${rust_lib},-z,max-page-size=16384,-z,common-page-size=16384,--no-undefined"
    WORKING_DIRECTORY "${component_root}"
    DEPENDS "${component_root}/Cargo.toml" "${component_root}/Cargo.lock"
    DEPFILE "${cargo_dir}/${rust_target}/release/libsmallthingz_native_ui.d"
    COMMENT "Building ${rust_lib} for ${ANDROID_ABI} (${rust_target})"
    VERBATIM)
add_custom_target(reverb_component_rust DEPENDS "${STUI_RUST_LIB}")
# The standalone target uses -lsmallthingz_native_ui for cdylibs without a SONAME.
# Declare our SONAME before Cargo runs so clean CMake models have the .so file
# in their link inputs. AGP uses those inputs to package runtime dependencies.
add_library(reverb_component_core SHARED IMPORTED GLOBAL)
set_target_properties(reverb_component_core PROPERTIES
    IMPORTED_LOCATION "${STUI_RUST_LIB}" IMPORTED_SONAME "${rust_lib}")
add_subdirectory("${component_root}/platform/android" native-components)
add_dependencies(smallthingz_inspection_jni reverb_component_rust)
set_property(TARGET smallthingz_inspection_jni PROPERTY LINK_LIBRARIES reverb_component_core)
target_compile_options(smallthingz_inspection_jni PRIVATE
    "-fdebug-prefix-map=${component_root}=/reverb/native-components"
    "-fdebug-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=/reverb/native-build"
    "-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/android-ndk")
target_link_options(smallthingz_inspection_jni PRIVATE "-Wl,--no-undefined")
