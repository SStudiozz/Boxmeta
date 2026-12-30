cmake_minimum_required(VERSION 3.22.1)
project("smollm")

# Optional Rust implementation for the batch-policy boundary. C++ remains the
# default fallback until the Android Rust target is installed and verified.
option(BOX_ENABLE_RUST_BATCH_POLICY "Use the Rust batch-size policy library" OFF)
if (BOX_ENABLE_RUST_BATCH_POLICY)
    find_program(CARGO_EXECUTABLE cargo REQUIRED)
    if (ANDROID_ABI STREQUAL "arm64-v8a")
        set(BOX_RUST_TARGET "aarch64-linux-android")
    elseif (ANDROID_ABI STREQUAL "armeabi-v7a")
        set(BOX_RUST_TARGET "armv7-linux-androideabi")
    elseif (ANDROID_ABI STREQUAL "x86_64")
        set(BOX_RUST_TARGET "x86_64-linux-android")
    elseif (ANDROID_ABI STREQUAL "x86")
        set(BOX_RUST_TARGET "i686-linux-android")
    else()
        message(FATAL_ERROR "No Rust target mapping for Android ABI: ${ANDROID_ABI}")
    endif()

    if (CMAKE_HOST_SYSTEM_NAME STREQUAL "Linux")
        set(BOX_NDK_HOST_TAG "linux-x86_64")
    elseif (CMAKE_HOST_SYSTEM_NAME STREQUAL "Darwin")
        set(BOX_NDK_HOST_TAG "darwin-x86_64")
    elseif (CMAKE_HOST_SYSTEM_NAME STREQUAL "Windows")
        set(BOX_NDK_HOST_TAG "windows-x86_64")
    else()
        message(FATAL_ERROR "Unsupported host for Rust Android cross-compilation: ${CMAKE_HOST_SYSTEM_NAME}")
    endif()
    if (ANDROID_ABI STREQUAL "arm64-v8a")
        set(BOX_RUST_LINKER_ABI "aarch64-linux-android")
    elseif (ANDROID_ABI STREQUAL "armeabi-v7a")
        set(BOX_RUST_LINKER_ABI "armv7a-linux-androideabi")
    elseif (ANDROID_ABI STREQUAL "x86_64")
        set(BOX_RUST_LINKER_ABI "x86_64-linux-android")
    else()
        set(BOX_RUST_LINKER_ABI "i686-linux-android")
    endif()
    set(BOX_RUST_LINKER "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/${BOX_NDK_HOST_TAG}/bin/${BOX_RUST_LINKER_ABI}${CMAKE_SYSTEM_VERSION}-clang")
    if (CMAKE_HOST_SYSTEM_NAME STREQUAL "Windows")
        set(BOX_RUST_LINKER "${BOX_RUST_LINKER}.cmd")
    endif()
    if (NOT EXISTS "${BOX_RUST_LINKER}")
        message(FATAL_ERROR "Rust Android linker not found: ${BOX_RUST_LINKER}")
    endif()
    string(TOUPPER "${BOX_RUST_TARGET}" BOX_RUST_TARGET_ENV)
    string(REPLACE "-" "_" BOX_RUST_TARGET_ENV "${BOX_RUST_TARGET_ENV}")

    set(BOX_RUST_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../rust/batch_policy")
    set(BOX_RUST_MANIFEST "${BOX_RUST_DIR}/Cargo.toml")
    set(BOX_RUST_TARGET_DIR "${CMAKE_CURRENT_BINARY_DIR}/rust-target")
    set(BOX_RUST_LIBRARY "${BOX_RUST_TARGET_DIR}/${BOX_RUST_TARGET}/release/libbox_batch_policy.a")
    add_custom_command(
        OUTPUT "${BOX_RUST_LIBRARY}"
        COMMAND ${CMAKE_COMMAND} -E env
            CARGO_TARGET_DIR=${BOX_RUST_TARGET_DIR}
            CARGO_TARGET_${BOX_RUST_TARGET_ENV}_LINKER=${BOX_RUST_LINKER}
            ${CARGO_EXECUTABLE} build --manifest-path ${BOX_RUST_MANIFEST}
            --target ${BOX_RUST_TARGET} --release
        DEPENDS "${BOX_RUST_DIR}/Cargo.toml" "${BOX_RUST_DIR}/src/lib.rs"
        WORKING_DIRECTORY "${BOX_RUST_DIR}"
        VERBATIM
    )
    add_custom_target(box_batch_policy_rust_build DEPENDS "${BOX_RUST_LIBRARY}")
    add_library(box_batch_policy STATIC IMPORTED GLOBAL)
    set_target_properties(box_batch_policy PROPERTIES IMPORTED_LOCATION "${BOX_RUST_LIBRARY}")
    add_dependencies(box_batch_policy box_batch_policy_rust_build)
endif()

# llama.cpp must be cloned at the project root as a submodule
# git submodule add https://github.com/ggerganov/llama.cpp.git
add_subdirectory(../../../../llama.cpp llama.cpp)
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
    if (BOX_ENABLE_RUST_BATCH_POLICY)
        target_compile_definitions(${target_name} PRIVATE BOX_USE_RUST_BATCH_POLICY=1)
        target_link_libraries(${target_name} box_batch_policy)
    endif()
    target_link_options(
            ${target_name}
            PRIVATE
            -Wl,--gc-sections -flto
            -Wl,--exclude-libs,ALL
    )
endfunction()

function(build_library_arm64 target_name cpu_flags)
    build_library(${target_name})
    target_compile_options(
            ${target_name}
            PUBLIC
            -DGGML_USE_CPU -DGGML_USE_CPU_AARCH64 ${cpu_flags} -O3
    )
endfunction()

function(build_library_universal target_name)
    build_library(${target_name})
    target_compile_options(
            ${target_name}
            PUBLIC
            -DGGML_USE_CPU -O3
    )
endfunction()

build_library_universal("smollm")
if (${ANDROID_ABI} STREQUAL "arm64-v8a")
    build_library_arm64("smollm_v8" "-march=armv8-a")
    build_library_arm64("smollm_v8_2_fp16" "-march=armv8.2-a+fp16")
    build_library_arm64("smollm_v8_2_fp16_dotprod" "-march=armv8.2-a+fp16+dotprod")
    build_library_arm64("smollm_v8_4_fp16_dotprod" "-march=armv8.4-a+fp16+dotprod")
    build_library_arm64("smollm_v8_4_fp16_dotprod_sve" "-march=armv8.4-a+fp16+dotprod+sve")
    build_library_arm64("smollm_v8_4_fp16_dotprod_i8mm" "-march=armv8.4-a+fp16+dotprod+i8mm")
    build_library_arm64("smollm_v8_4_fp16_dotprod_i8mm_sve" "-march=armv8.4-a+fp16+dotprod+i8mm+sve")
endif()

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
