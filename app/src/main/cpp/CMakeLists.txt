cmake_minimum_required(VERSION 3.22.1)
project(astro_isp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(astro_isp SHARED
    live_stacker.cpp
    astro_isp_jni.cpp
    ser_writer.cpp
    ser_writer_jni.cpp
)

target_include_directories(astro_isp PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_definitions(astro_isp PRIVATE
    _FILE_OFFSET_BITS=64
)

target_compile_options(astro_isp PRIVATE
    -Wall
    -Wextra
    -fvisibility=hidden
    $<$<OR:$<CONFIG:Release>,$<CONFIG:RelWithDebInfo>>:-O3 -ffast-math -fno-rtti>
    $<$<CONFIG:Debug>:-O1 -g>
)

if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(astro_isp PRIVATE -mfpu=neon)
endif()

# Mandatory 16 KB ELF page alignment for Android 15/16+ & Google Play
target_link_options(astro_isp PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_library(log-lib log)
find_library(gles3-lib GLESv3)

target_link_libraries(astro_isp PRIVATE
    ${log-lib}
    ${gles3-lib}
)
