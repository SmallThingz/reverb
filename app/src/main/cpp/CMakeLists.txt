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

if(ANDROID)
    if(NOT EXISTS "${CMAKE_CURRENT_LIST_DIR}/../../../../native-components/Cargo.toml" OR
       NOT EXISTS "${CMAKE_CURRENT_LIST_DIR}/../../../../native-components/Cargo.lock" OR
       NOT EXISTS "${CMAKE_CURRENT_LIST_DIR}/../../../../native-components/platform/android/CMakeLists.txt")
        message(FATAL_ERROR "The native branch requires the pinned native-components checkout. Run git submodule update --init --recursive -- native-components from the repository root.")
    endif()
    include("${CMAKE_CURRENT_LIST_DIR}/NativeComponents.cmake")
    include("${CMAKE_CURRENT_LIST_DIR}/ReverbRangePlayhead.cmake")
    target_sources(smallthingz_inspection_jni PRIVATE "${CMAKE_CURRENT_LIST_DIR}/reverb_grain.c")
    target_link_libraries(smallthingz_inspection_jni PRIVATE jnigraphics)
endif()
