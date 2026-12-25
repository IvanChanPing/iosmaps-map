cmake_minimum_required(VERSION 3.22.1)
project(apple_buildings LANGUAGES CXX)
# Apple 3D buildings decoder for the web map (Claude 2026-12-01): bldg142 copied unchanged from
# iosmaps-rea/renderer-core (checked equal to Apple's own decoder on Manhattan/SF/London/Tokyo tiles).
add_library(apple_buildings SHARED bldg142.cpp apple_buildings_jni.cpp)
target_compile_features(apple_buildings PRIVATE cxx_std_17)
# Always optimised: renderer-core measured -O0 ~700-800 ms vs -O2 ~100 ms per tile, byte-identical output.
target_compile_options(apple_buildings PRIVATE -O2)
target_link_libraries(apple_buildings PRIVATE z)
# Shared UI policies use their own thin JNI library; the existing buildings decoder is unchanged.
add_subdirectory(smallissues)
