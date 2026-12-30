cmake_minimum_required(VERSION 3.24)
project(mobilemoe_android LANGUAGES C CXX)

if(NOT DEFINED EXECUTORCH_ROOT OR NOT EXISTS "${EXECUTORCH_ROOT}/examples/models/llama/runner/runner.h")
    message(FATAL_ERROR "EXECUTORCH_ROOT must point to the pinned ExecuTorch source tree")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

find_package(executorch CONFIG REQUIRED FIND_ROOT_PATH_BOTH)

# Reuse the official ExecuTorch Llama runner and Hugging Face tokenizer adapter.
add_subdirectory(
    "${EXECUTORCH_ROOT}/examples/models/llama/runner"
    "${CMAKE_CURRENT_BINARY_DIR}/llama_runner"
)

if(COMMAND executorch_target_link_options_shared_lib)
    executorch_target_link_options_shared_lib(executorch)
endif()

add_library(mobilemoe SHARED mobilemoe_jni.cpp)
target_include_directories(mobilemoe PRIVATE
    "${EXECUTORCH_ROOT}/.."
    "${EXECUTORCH_ROOT}/examples/models/llama/runner"
)

target_link_libraries(mobilemoe PRIVATE llama_runner executorch)

# Ensure model operator registrations are retained in the final JNI library.
foreach(kernel_target IN ITEMS
    optimized_native_cpu_ops_lib
    optimized_kernels
    portable_ops_lib
    portable_kernels
    cpublas
    eigen_blas
    quantized_ops_lib
    quantized_kernels
    torchao_ops_executorch
    extension_threadpool
    pthreadpool
    cpuinfo
    xnnpack_backend
    XNNPACK
    xnnpack-microkernels-prod
    kleidiai
)
    if(TARGET ${kernel_target})
        target_link_libraries(mobilemoe PRIVATE ${kernel_target})
        if(COMMAND executorch_target_link_options_shared_lib)
            executorch_target_link_options_shared_lib(${kernel_target})
        endif()
    endif()
endforeach()

find_library(android_log log REQUIRED)
target_link_libraries(mobilemoe PRIVATE ${android_log})
target_compile_options(mobilemoe PRIVATE -O3 -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(mobilemoe PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
