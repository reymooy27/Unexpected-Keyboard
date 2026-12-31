cmake_minimum_required(VERSION 3.22)
project(tinyasr_jni CXX)

# Builds libtinyasr_jni.so out of the Rust static library, for libs/<abi>/:
#
#   cd $TINYASR_DIR && cargo ndk -t arm64-v8a build --release --features c-api
#   cmake -B build-native -DANDROID_ABI=arm64-v8a \
#     -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
#     -DTINYASR_DIR=$TINYASR_DIR native
#   cmake --build build-native && cp build-native/libtinyasr_jni.so libs/arm64-v8a/

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(TINYASR_DIR "$ENV{TINYASR_DIR}" CACHE PATH "Path to the tinyasr checkout")
if(TINYASR_DIR STREQUAL "")
  message(FATAL_ERROR "Set TINYASR_DIR (env or -D) to the tinyasr checkout, or build the .so by hand with NDK clang++")
endif()
set(TINYASR_A "${TINYASR_DIR}/target/aarch64-linux-android/release/libtinyasr.a" CACHE FILEPATH "libtinyasr.a from cargo ndk (arm64-v8a only)")

add_library(tinyasr_jni SHARED tinyasr_jni.cpp)
target_include_directories(tinyasr_jni PRIVATE "${TINYASR_DIR}/include")
target_link_libraries(tinyasr_jni PRIVATE "${TINYASR_A}" log)
target_link_options(tinyasr_jni PRIVATE -static-libstdc++ -Wl,-z,max-page-size=16384 -Wl,--build-id=none)
target_compile_options(tinyasr_jni PRIVATE -O3 -fvisibility=hidden)
