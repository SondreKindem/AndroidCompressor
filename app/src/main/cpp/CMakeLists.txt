cmake_minimum_required(VERSION 3.22)
project(videotools C CXX)
include(FetchContent)

FetchContent_Declare(svtav1
    URL https://gitlab.com/AOMediaCodec/SVT-AV1/-/archive/v4.3.0/SVT-AV1-v4.3.0.tar.gz
    URL_HASH SHA256=95ce8fc2381ba707e65ac8b9b2e165915bfbe9cd4d2f7b0f58d64ce31bd98f6d)
# SOURCE_SUBDIR points at a folder without a CMakeLists: libvmaf only ships a Meson build, replaced below.
FetchContent_Declare(vmaf
    URL https://github.com/Netflix/vmaf/archive/refs/tags/v3.2.1.tar.gz
    URL_HASH SHA256=5df7386911bc15fd1ca783132528748d219768ae4fc5f8e0b61184f041648092
    SOURCE_SUBDIR libvmaf)

set(BUILD_APPS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SVT_AV1_LTO OFF CACHE BOOL "" FORCE)
set(REPRODUCIBLE_BUILDS ON CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "x86_64")
    # Emulators only. The x86 assembly would add NASM as a build requirement.
    set(COMPILE_C_ONLY ON CACHE BOOL "" FORCE)
endif()
# With Clang, SVT-AV1 swaps the NDK's archiver for whatever llvm-ar is on PATH. An empty, already
# cached result turns that search off.
foreach(tool LLVM_LD_EXE LLVM_AR_EXE LLVM_RANLIB_EXE)
    set(${tool} "" CACHE STRING "" FORCE)
endforeach()
FetchContent_MakeAvailable(svtav1 vmaf)

set(V ${vmaf_SOURCE_DIR}/libvmaf)
file(GLOB VMAF_SOURCES
    ${V}/src/*.c ${V}/src/*.cpp ${V}/src/feature/*.c ${V}/src/feature/iqa/*.c
    ${V}/src/feature/common/*.c ${V}/src/feature/third_party/xiph/*.c)
list(FILTER VMAF_SOURCES EXCLUDE REGEX "_avx")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    file(GLOB VMAF_NEON ${V}/src/arm/*.c ${V}/src/feature/arm64/*.c)
    set(ARM64 1)
else()
    set(ARM64 0)
endif()
file(WRITE ${CMAKE_BINARY_DIR}/vmafconf/config.h "#pragma once
#define ARCH_AARCH64 ${ARM64}
#define ARCH_ARM 0
#define ARCH_X86 0
#define ARCH_X86_64 0
#define ARCH_X86_32 0
#define HAVE_ASM ${ARM64}
#define HAVE_AVX512 0
#define VMAF_FLOAT_FEATURES 0
#define VMAF_BUILT_IN_MODELS 0
")
file(WRITE ${CMAKE_BINARY_DIR}/vmafconf/vcs_version.h "#define VMAF_VERSION \"3.2.1\"\n")
add_library(vmaf STATIC ${VMAF_SOURCES} ${VMAF_NEON})
target_include_directories(vmaf
    PRIVATE ${CMAKE_BINARY_DIR}/vmafconf ${V}/src/feature ${V}/src/feature/common
    PUBLIC ${V}/include ${V}/src)
target_compile_definitions(vmaf PRIVATE _GNU_SOURCE)
target_compile_options(vmaf PRIVATE -O3 -w)

add_library(videotools SHARED videotools.cpp)
target_include_directories(videotools PRIVATE ${svtav1_SOURCE_DIR}/Source/API)
target_compile_options(videotools PRIVATE -O3 -Wall)
target_link_libraries(videotools PRIVATE SvtAv1Enc vmaf log)
target_link_options(videotools PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
