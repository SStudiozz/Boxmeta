cmake_minimum_required(VERSION 3.22.1)
project("smollm")

# llama.cpp must be cloned at the project root as a submodule.
# KleidiAI adds runtime-dispatched ARM microkernels for quantized matrix operations.
if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "Enable ARM KleidiAI kernels" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "Disable host-native tuning for Android cross builds" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "Use ggml native threadpool on Android" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "Disable unsupported llamafile backend on Android" FORCE)
    # Statically register Vulkan in ggml; the loader itself is provided by Android.
    set(GGML_VULKAN ON CACHE BOOL "Enable Vulkan backend on Android ARM64" FORCE)
    set(GGML_BACKEND_DL OFF CACHE BOOL "Use static backend registration" FORCE)
    message(STATUS "Box: Vulkan backend enabled for Android arm64-v8a")
else()
    set(GGML_VULKAN OFF CACHE BOOL "Disable Vulkan outside Android ARM64" FORCE)
endif()
add_subdirectory(../../../../llama.cpp llama.cpp)

# Provide the official, pinned Khronos C++ and SPIR-V headers to ggml-vulkan.
# Android's NDK supplies the Vulkan loader and C API, but this llama.cpp
# revision also includes Vulkan-Hpp and SPIR-V C++ headers at compile time.
if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(BOX_VULKAN_HEADERS_INCLUDE_DIR
        "${CMAKE_CURRENT_LIST_DIR}/../../../../vulkan-headers/include")
    set(BOX_SPIRV_HEADERS_INCLUDE_DIR
        "${CMAKE_CURRENT_LIST_DIR}/../../../../spirv-headers/include")

    if(NOT TARGET ggml-vulkan)
        message(FATAL_ERROR
            "GGML_VULKAN is enabled, but llama.cpp did not create the ggml-vulkan target.")
    endif()

    target_include_directories(
        ggml-vulkan
        SYSTEM PRIVATE
        "${BOX_VULKAN_HEADERS_INCLUDE_DIR}"
        "${BOX_SPIRV_HEADERS_INCLUDE_DIR}"
    )
endif()
set(LLAMA_DIR_RELATIVE "../../../../llama.cpp")
get_filename_component(LLAMA_DIR ${LLAMA_DIR_RELATIVE} ABSOLUTE)

set(GGML_DIR ${LLAMA_DIR}/ggml)
set(COMMON_DIR ${LLAMA_DIR}/common)
set(VENDOR_DIR ${LLAMA_DIR}/vendor)

target_compile_options(
        llama
        PUBLIC
        -fvisibility=hidden -fvisibility-inlines-hidden
)
target_compile_options(
        llama
        PUBLIC
        -ffunction-sections -fdata-sections
)
target_link_options(
        llama
        PRIVATE
        -Wl,--gc-sections -flto
        -Wl,--exclude-libs,ALL
)

function(build_library target_name)
    add_library(
            ${target_name}
            SHARED
            LLMInference.cpp
            smollm.cpp
    )
    target_include_directories(
            ${target_name}
            PUBLIC
            ${COMMON_DIR}
            ${GGML_DIR}/include
            ${GGML_DIR}/src
            ${GGML_DIR}/src/ggml-cpu
            ${LLAMA_DIR}/include
            ${VENDOR_DIR}
    )
    target_compile_options(
            ${target_name}
            PUBLIC
            -fvisibility=hidden -fvisibility-inlines-hidden
    )
    target_compile_options(
            ${target_name}
            PUBLIC
            -ffunction-sections -fdata-sections
    )
    target_link_libraries(
            ${target_name}
            android log llama common
    )
    target_link_options(
            ${target_name}
            PRIVATE
            -Wl,--gc-sections -flto
            -Wl,--exclude-libs,ALL
    )
endfunction()

build_library("smollm")
target_compile_options(smollm PRIVATE -O3)

# GGUFReader library
set(TARGET_NAME_GGUF_READER ggufreader)
add_library(${TARGET_NAME_GGUF_READER} SHARED GGUFReader.cpp)
target_include_directories(
        ${TARGET_NAME_GGUF_READER}
        PUBLIC
        ${GGML_DIR}/include
)
target_compile_options(
        ${TARGET_NAME_GGUF_READER}
        PUBLIC
        -fvisibility=hidden -fvisibility-inlines-hidden -ffunction-sections -fdata-sections
)
target_link_libraries(
        ${TARGET_NAME_GGUF_READER}
        ggml
)
target_link_options(
        ${TARGET_NAME_GGUF_READER}
        PRIVATE
        -Wl,--gc-sections -flto
        -Wl,--exclude-libs,ALL
)
