cmake_minimum_required(VERSION 3.22.1)

project(bettboxhidevpn C)

add_library(bettboxhidevpn SHARED hidevpn_native.c)

target_compile_features(bettboxhidevpn PRIVATE c_std_11)
target_compile_options(bettboxhidevpn PRIVATE -Wall -Wextra)
target_link_libraries(bettboxhidevpn log dl)

if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(bettboxhidevpn PRIVATE "-Wl,-z,max-page-size=16384")
endif()

# Keep native_init reachable even when GC sections are enabled.
target_link_options(bettboxhidevpn PRIVATE "-Wl,--undefined=native_init")
