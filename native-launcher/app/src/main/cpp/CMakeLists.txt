cmake_minimum_required(VERSION 3.22)
project(gostex_voice LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_C_VISIBILITY_PRESET hidden)

# SHIELD's Cortex-A57 lacks dot-product and FP16 arithmetic extensions.
set(GGML_CPU_ARM_ARCH armv8-a CACHE STRING "")
foreach(flag BUILD_SHARED_LIBS GGML_NATIVE GGML_OPENMP GGML_BLAS GGML_BACKEND_DL
             WHISPER_BUILD_TESTS WHISPER_BUILD_EXAMPLES WHISPER_BUILD_SERVER WHISPER_CURL)
    set(${flag} OFF CACHE BOOL "")
endforeach()
add_subdirectory("${WHISPER_SOURCE_DIR}" whisper EXCLUDE_FROM_ALL)
add_library(gostex_whisper SHARED agent_whisper.cpp)
target_link_libraries(gostex_whisper PRIVATE whisper android log)
target_link_options(gostex_whisper PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
