cmake_minimum_required(VERSION 3.22.1)
project(kinox_license LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(kinox_license SHARED
    rs256_core.cpp
    kinox_license_jni.cpp
)

target_compile_options(kinox_license PRIVATE
    -O2
    -fvisibility=hidden
    -Wall
    -Wextra
)

find_library(log-lib log)
target_link_libraries(kinox_license ${log-lib})
