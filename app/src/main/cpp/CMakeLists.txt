# SPDX-License-Identifier: GPL-3.0-only
# libsloop.so: SLOOP's firmware sources (sloop/, unchanged) in one unit (port/sloop_core.c) + the Android side
cmake_minimum_required(VERSION 3.18)
project(sloop C)

add_library(sloop SHARED port/sloop_core.c port/sloop_android.c)
target_include_directories(sloop PRIVATE port sloop/gen sloop/firmware/src)
set_source_files_properties(port/sloop_core.c PROPERTIES COMPILE_OPTIONS
    "-w;-fno-strict-aliasing;-fwrapv")             # the firmware's two's complement DSP idioms, as on the FM-1
target_compile_options(sloop PRIVATE -O2 -std=gnu11)
target_link_libraries(sloop aaudio log)
# Android 15+ devices with 16 KB pages need 16 KB-aligned LOAD segments (NDK 27 does it by default; 25 does not)
target_link_options(sloop PRIVATE "-Wl,-z,max-page-size=16384")
