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

set(mobilemoe_link_libraries llama_runner executorch)

if(TARGET optimized_native_cpu_ops_lib)
    list(APPEND mobilemoe_link_libraries
        optimized_native_cpu_ops_lib optimized_kernels portable_kernels cpublas eigen_blas)
    if(COMMAND executorch_target_link_options_shared_lib)
        executorch_target_link_options_shared_lib(optimized_native_cpu_ops_lib)
    endif()
else()
    if(TARGET portable_ops_lib)
        list(APPEND mobilemoe_link_libraries portable_ops_lib portable_kernels)
        if(COMMAND executorch_target_link_options_shared_lib)
            executorch_target_link_options_shared_lib(portable_ops_lib)
        endif()
    endif()
endif()

if(TARGET quantized_ops_lib)
    list(APPEND mobilemoe_link_libraries quantized_ops_lib quantized_kernels)
    if(COMMAND executorch_target_link_options_shared_lib)
        executorch_target_link_options_shared_lib(quantized_ops_lib)
    endif()
endif()

if(TARGET custom_ops)
    list(APPEND mobilemoe_link_libraries custom_ops)
    if(COMMAND executorch_target_link_options_shared_lib)
        executorch_target_link_options_shared_lib(custom_ops)
    endif()
endif()

if(TARGET torchao_ops_executorch)
    list(APPEND mobilemoe_link_libraries torchao_ops_executorch)
    if(COMMAND executorch_target_link_options_shared_lib)
        executorch_target_link_options_shared_lib(torchao_ops_executorch)
    endif()
endif()

if(TARGET extension_threadpool)
    list(APPEND mobilemoe_link_libraries extension_threadpool)
endif()
if(TARGET pthreadpool)
    list(APPEND mobilemoe_link_libraries pthreadpool)
endif()
if(TARGET cpuinfo)
    list(APPEND mobilemoe_link_libraries cpuinfo)
endif()

if(TARGET xnnpack_backend)
    list(APPEND mobilemoe_link_libraries
        xnnpack_backend XNNPACK xnnpack-microkernels-prod)
    if(TARGET kleidiai)
        list(APPEND mobilemoe_link_libraries kleidiai)
    endif()
    if(COMMAND executorch_target_link_options_shared_lib)
        executorch_target_link_options_shared_lib(xnnpack_backend)
    endif()
endif()

target_link_libraries(mobilemoe PRIVATE ${mobilemoe_link_libraries})

find_library(android_log log REQUIRED)
target_link_libraries(mobilemoe PRIVATE ${android_log})
target_compile_options(mobilemoe PRIVATE -O3 -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(mobilemoe PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
