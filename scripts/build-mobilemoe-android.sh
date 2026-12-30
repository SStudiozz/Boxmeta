#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ANDROID_DIR="$ROOT_DIR/Android/src"
EXECUTORCH_ROOT="${EXECUTORCH_ROOT:-$ANDROID_DIR/executorch}"
EXECUTORCH_BUILD="$ROOT_DIR/.build/mobilemoe/executorch-android"
EXECUTORCH_INSTALL="$EXECUTORCH_BUILD/install"
JNI_BUILD="$ROOT_DIR/.build/mobilemoe/jni-android"
NDK_VERSION="28.2.13676358"
EXECUTORCH_COMMIT="4776f71b6f0daa5dfc7d758d5836fc1cc0d40154"

: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-}}"
if [[ -z "$ANDROID_HOME" ]]; then
  echo "ANDROID_HOME or ANDROID_SDK_ROOT must point to the Android SDK" >&2
  exit 2
fi
ANDROID_NDK="$ANDROID_HOME/ndk/$NDK_VERSION"
if [[ ! -f "$ANDROID_NDK/build/cmake/android.toolchain.cmake" ]]; then
  echo "Android NDK $NDK_VERSION is required at $ANDROID_NDK" >&2
  exit 2
fi

if [[ ! -d "$EXECUTORCH_ROOT/.git" ]]; then
  rm -rf "$EXECUTORCH_ROOT"
  git clone --recursive --depth 1 --branch v1.6.0 \
    https://github.com/pytorch/executorch.git "$EXECUTORCH_ROOT"
fi
ACTUAL_COMMIT="$(git -C "$EXECUTORCH_ROOT" rev-parse HEAD)"
if [[ "$ACTUAL_COMMIT" != "$EXECUTORCH_COMMIT" ]]; then
  echo "ExecuTorch source mismatch: expected $EXECUTORCH_COMMIT, got $ACTUAL_COMMIT" >&2
  exit 3
fi

python -m pip install --upgrade pip
python -m pip install torch==2.15.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install executorch==1.6.0 cmake==3.31.10

TORCH_CMAKE="$(python -c 'import torch; print(torch.utils.cmake_prefix_path)')"
TORCH_LIB="$(python -c 'import torch, pathlib; print(pathlib.Path(torch.__file__).parent / "lib" / "libtorch.so")')"
PYTHON_EXECUTABLE="$(command -v python)"

cmake -S "$EXECUTORCH_ROOT" -B "$EXECUTORCH_BUILD" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-23 \
  -DCMAKE_INSTALL_PREFIX="$EXECUTORCH_INSTALL" \
  -DCMAKE_BUILD_TYPE=Release \
  -DPYTHON_EXECUTABLE="$PYTHON_EXECUTABLE" \
  -DEXECUTORCH_BUILD_EXTENSION_DATA_LOADER=ON \
  -DEXECUTORCH_BUILD_EXTENSION_FLAT_TENSOR=ON \
  -DEXECUTORCH_BUILD_EXTENSION_MODULE=ON \
  -DEXECUTORCH_BUILD_EXTENSION_TENSOR=ON \
  -DEXECUTORCH_BUILD_EXTENSION_NAMED_DATA_MAP=ON \
  -DEXECUTORCH_BUILD_EXTENSION_LLM=ON \
  -DEXECUTORCH_BUILD_EXTENSION_LLM_RUNNER=ON \
  -DEXECUTORCH_ENABLE_LOGGING=ON \
  -DEXECUTORCH_BUILD_XNNPACK=ON \
  -DEXECUTORCH_BUILD_KERNELS_OPTIMIZED=ON \
  -DEXECUTORCH_BUILD_KERNELS_QUANTIZED=ON \
  -DEXECUTORCH_BUILD_KERNELS_LLM=ON \
  -DEXECUTORCH_BUILD_KERNELS_TORCHAO=ON \
  -DEXECUTORCH_BUILD_KERNELS_LLM_QUANTIZED_MOE_OPTIMIZED=ON \
  -DTorch_DIR="$TORCH_CMAKE/Torch" \
  -DCaffe2_DIR="$TORCH_CMAKE/Caffe2" \
  -DTORCH_LIBRARY="$TORCH_LIB"

cmake --build "$EXECUTORCH_BUILD" --parallel 2 --target install --config Release

cmake -S "$ANDROID_DIR/mobilemoe/native" -B "$JNI_BUILD" \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-23 \
  -DCMAKE_BUILD_TYPE=Release \
  -DPYTHON_EXECUTABLE="$PYTHON_EXECUTABLE" \
  -DEXECUTORCH_ROOT="$EXECUTORCH_ROOT" \
  -DCMAKE_PREFIX_PATH="$EXECUTORCH_INSTALL" \
  -DCMAKE_FIND_ROOT_PATH="$EXECUTORCH_INSTALL" \
  -DSUPPORT_REGEX_LOOKAHEAD=ON

cmake --build "$JNI_BUILD" --parallel 2 --target mobilemoe --config Release

LIBRARY="$JNI_BUILD/libmobilemoe.so"
if [[ ! -s "$LIBRARY" ]]; then
  LIBRARY="$(find "$JNI_BUILD" -type f -name libmobilemoe.so -print -quit)"
fi
if [[ -z "${LIBRARY:-}" || ! -s "$LIBRARY" ]]; then
  echo "MobileMoE JNI library was not produced" >&2
  exit 4
fi

DEST="$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST"
install -m 0644 "$LIBRARY" "$DEST/libmobilemoe.so"
echo "Staged $DEST/libmobilemoe.so"
