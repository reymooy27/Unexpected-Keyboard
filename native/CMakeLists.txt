cmake_minimum_required(VERSION 3.22)
project(local_whisper C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)

add_subdirectory(whisper.cpp)

add_library(local_whisper SHARED whisper_jni.cpp)
target_link_libraries(local_whisper PRIVATE whisper)
target_link_options(local_whisper PRIVATE -static-openmp -Wl,-z,max-page-size=16384)
target_compile_options(local_whisper PRIVATE -O3 -fvisibility=hidden)
