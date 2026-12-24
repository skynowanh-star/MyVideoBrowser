cmake_minimum_required(VERSION 3.22.1)
project(kinox_license LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(KINOX_EXPECTED_CERT_SHA256 "" CACHE STRING "Expected APK signing cert SHA-256 (64 lowercase hex chars)")
string(LENGTH "${KINOX_EXPECTED_CERT_SHA256}" _kinox_cert_len)
if(NOT _kinox_cert_len EQUAL 64 OR NOT KINOX_EXPECTED_CERT_SHA256 MATCHES "^[0-9a-f]+$")
    message(FATAL_ERROR "FAIL-CLOSED: KINOX_EXPECTED_CERT_SHA256 must be 64 lowercase hex chars.")
endif()

add_library(kinox_license SHARED
    rs256_core.cpp
    kinox_license_jni.cpp
)

target_compile_definitions(kinox_license PRIVATE
    KINOX_EXPECTED_CERT_SHA256="${KINOX_EXPECTED_CERT_SHA256}"
)

target_compile_options(kinox_license PRIVATE
    -O2
    -fvisibility=hidden
    -Wall
    -Wextra
)

find_library(log-lib log)
target_link_libraries(kinox_license ${log-lib})
