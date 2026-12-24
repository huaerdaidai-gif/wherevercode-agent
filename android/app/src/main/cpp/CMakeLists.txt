# WhereverCode Agent — 本地模型席 B 的 llama.cpp JNI 桥构建说明件。
#
# 当前 Gradle 构建不引用本文件（app/build.gradle.kts 无
# externalNativeBuild），CI 不编 native。集成席打包时：
#   1. 钉版 llama.cpp 源码放到 LLAMA_CPP_DIR（或以子模块引入）；
#   2. cmake -DLLAMA_CPP_DIR=<llama.cpp 路径> -DANDROID_ABI=arm64-v8a
#      用 NDK toolchain 编出 libwherevercode_llama.so；
#   3. 放进 android/app/src/main/jniLibs/arm64-v8a/ 并核 APK 内含该库
#      （ELF/ABI 实查，勿只看文件存在）；
#   4. 真机验证加载闲置内存、判断推理、关开关释放后再标已验。
# 在此之前运行时如实报 UNAVAILABLE（NOT_RUN）。

cmake_minimum_required(VERSION 3.22)
project(wherevercode_llama)

if(NOT DEFINED LLAMA_CPP_DIR)
    message(FATAL_ERROR "请传 -DLLAMA_CPP_DIR=<钉版 llama.cpp 源码路径>")
endif()

set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
add_subdirectory(${LLAMA_CPP_DIR} llama-cpp-build)

add_library(wherevercode_llama SHARED llama_jni.cpp)
target_link_libraries(wherevercode_llama PRIVATE llama ggml log)
