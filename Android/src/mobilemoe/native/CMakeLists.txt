cmake_minimum_required(VERSION 3.24)
project(mobilemoe_android LANGUAGES C CXX)

if(NOT DEFINED EXECUTORCH_ROOT OR NOT EXISTS "${EXECUTORCH_ROOT}/examples/models/llama/runner/runner.h")
    message(FATAL_ERROR "EXECUTORCH_ROOT must point to the pinned ExecuTorch source tree")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Import the same linker helper functions used by ExecuTorch's own runner build.
include("${EXECUTORCH_ROOT}/tools/cmake/Utils.cmake")

# Cross-compile lookup mirrors ExecuTorch's own Android Llama runner build.
list(APPEND CMAKE_FIND_ROOT_PATH "${CMAKE_PREFIX_PATH}")
find_package(executorch CONFIG REQUIRED FIND_ROOT_PATH_BOTH)
executorch_target_link_options_shared_lib(executorch)

# Build the exact upstream Llama tokenizer/runner wrapper used by llama_main.
add_subdirectory(
    "${EXECUTORCH_ROOT}/examples/models/llama/runner"
    "${CMAKE_CURRENT_BINARY_DIR}/llama_runner"
)

add_library(mobilemoe SHARED mobilemoe_jni.cpp)
target_include_directories(mobilemoe PRIVATE "${EXECUTORCH_ROOT}/..")

set(mobilemoe_link_libraries executorch)

if(TARGET optimized_native_cpu_ops_lib)
    list(APPEND mobilemoe_link_libraries
        optimized_native_cpu_ops_lib optimized_kernels portable_kernels cpublas eigen_blas)
    executorch_target_link_options_shared_lib(optimized_native_cpu_ops_lib)
else()
    list(APPEND mobilemoe_link_libraries portable_ops_lib portable_kernels)
    executorch_target_link_options_shared_lib(portable_ops_lib)
endif()

if(TARGET quantized_ops_lib)
    list(APPEND mobilemoe_link_libraries quantized_kernels quantized_ops_lib)
    get_target_property(_quantized_imported quantized_ops_lib IMPORTED)
    if(NOT _quantized_imported)
        executorch_target_link_options_shared_lib(quantized_ops_lib)
    endif()
endif()

if(TARGET custom_ops)
    executorch_target_link_options_shared_lib(custom_ops)
    list(APPEND mobilemoe_link_libraries custom_ops)
endif()

if(TARGET torchao_ops_executorch)
    executorch_target_link_options_shared_lib(torchao_ops_executorch)
    list(APPEND mobilemoe_link_libraries torchao_ops_executorch)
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
    set(xnnpack_backend_libs xnnpack_backend XNNPACK xnnpack-microkernels-prod)
    if(TARGET kleidiai)
        list(APPEND xnnpack_backend_libs kleidiai)
    endif()
    list(APPEND mobilemoe_link_libraries ${xnnpack_backend_libs})
    executorch_target_link_options_shared_lib(xnnpack_backend)
endif()

if(ANDROID)
    list(APPEND mobilemoe_link_libraries log)
endif()

# The runner is static on Android; its dependencies are linked into this JNI .so.
target_link_libraries(mobilemoe PRIVATE llama_runner ${mobilemoe_link_libraries})
target_compile_options(mobilemoe PRIVATE -O3 -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(mobilemoe PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
