cmake_minimum_required(VERSION 3.16)
project(obfuscator_native LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
find_package(JNI REQUIRED)
add_library(obfuscator_native SHARED
{{SOURCES}}
)
set_target_properties(obfuscator_native PROPERTIES
    OUTPUT_NAME "library"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}"
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}"
)
target_include_directories(obfuscator_native PRIVATE ${JNI_INCLUDE_DIRS})
if(MSVC)
    target_compile_options(obfuscator_native PRIVATE /O2 /fp:precise)
    if(CMAKE_CXX_COMPILER_ID MATCHES "Clang")
        target_compile_options(obfuscator_native PRIVATE /clang:-O3 /clang:-ffp-contract=off)
    endif()
else()
    target_compile_options(obfuscator_native PRIVATE -O3 -ffp-contract=off -fno-fast-math)
endif()

option(NGEN_ENABLE_AVX2 "Use AVX2 on CPUs and operating systems that support it" OFF)
if(NGEN_ENABLE_AVX2)
    if(MSVC)
        target_compile_options(obfuscator_native PRIVATE /arch:AVX2)
    else()
        target_compile_options(obfuscator_native PRIVATE -mavx2)
    endif()
endif()
