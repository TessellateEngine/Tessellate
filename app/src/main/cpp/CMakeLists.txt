cmake_minimum_required(VERSION 3.22.1)

project("tessellate_oboe")

add_library(tessellate_oboe SHARED
    oboe_jni.cpp
)

target_compile_features(tessellate_oboe PRIVATE cxx_std_17)

find_package(oboe REQUIRED CONFIG)

target_link_libraries(tessellate_oboe
    PRIVATE
    oboe::oboe
    log
)

# Android 15/16 16KB page-size alignment
target_link_options(tessellate_oboe PRIVATE "-Wl,-z,max-page-size=16384")

# TDD-035d ARM64 NEON batch SIMD kernels (dispatched via pooled direct buffers)
add_library(tessellate_simd SHARED
    simd_jni.cpp
)

target_compile_features(tessellate_simd PRIVATE cxx_std_17)

target_link_options(tessellate_simd PRIVATE "-Wl,-z,max-page-size=16384")
