#!/usr/bin/env bash
# Compile in a fresh network namespace with the runner's existing SDK.
set -euo pipefail
cd "$(dirname "$0")"
here=$PWD
root=${1:?Expected the absolute staging directory}
ndk="$ANDROID_HOME/ndk/29.0.14206865"
sdk="$ANDROID_HOME/cmake/4.1.2/bin"
python3 -c 'import socket, sys; sys.exit([name for _, name in socket.if_nameindex()] != ["lo"])'
python3 -B -m unittest test_build
(cd "$root/speech-core" && git apply --no-index "$here/speech-core.patch")
bash test-ownership.sh "$root"

"$sdk/cmake" -S ../src/main/cpp -B "$root/build" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$sdk/ninja" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_shared \
    -DSPEECH_CORE_DIR="$root/speech-core" -DORT_DIR="$root" -DLITERT_DIR="$root/lib" \
    -DFETCHCONTENT_FULLY_DISCONNECTED=ON -DCMAKE_DISABLE_FIND_PACKAGE_utf8proc=TRUE \
    -DFETCHCONTENT_SOURCE_DIR_UTF8PROC="$root/utf8proc" -DBUILD_SHARED_LIBS=OFF \
    -DCMAKE_SKIP_RPATH=ON -DCMAKE_SHARED_LINKER_FLAGS="-L$root/lib/arm64-v8a -Wl,--no-undefined"
"$sdk/cmake" --build "$root/build" --target speech_android --parallel 2
python3 -B verify.py "$root"
