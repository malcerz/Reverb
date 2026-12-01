cmake_minimum_required(VERSION 3.22.1)
project(reverb_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(JNILIBS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
set(ET_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/include")
set(VERBALIS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/verbalis")

# Build Software Mansion's Verbalis C++20 text normalizer (Polish, English, German, French, Spanish, Italian, Portuguese)
set(VERBALIS_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(VERBALIS_INSTALL OFF CACHE BOOL "" FORCE)
add_subdirectory(${VERBALIS_DIR} ${CMAKE_BINARY_DIR}/verbalis)

# Tiny preloader with ZERO dependency on libexecutorch.so so it can dlopen libexecutorch.so
# for the very first time in the process with RTLD_GLOBAL (setting DF_1_GLOBAL in Android Bionic).
add_library(reverb_preloader SHARED
    reverb_preloader.cpp
)
target_link_libraries(reverb_preloader
    dl
    log
)

# Import prebuilt ExecuTorch runtime (includes HFTokenizer)
add_library(executorch SHARED IMPORTED)
set_target_properties(executorch PROPERTIES
    IMPORTED_LOCATION "${JNILIBS_DIR}/libexecutorch.so"
)

add_library(reverb_jni SHARED
    reverb_jni.cpp
)

target_include_directories(reverb_jni PRIVATE
    "${ET_INCLUDE_DIR}"
    "${ET_INCLUDE_DIR}/executorch/extension/llm/tokenizers/include"
    "${VERBALIS_DIR}/include"
)

target_link_options(reverb_jni PRIVATE -fopenmp -static-openmp)

target_link_libraries(reverb_jni
    executorch
    verbalis
    vulkan
    dl
    log
    z
)
