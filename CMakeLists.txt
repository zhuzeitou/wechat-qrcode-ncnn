cmake_minimum_required(VERSION 3.20)

if(NOT DEFINED CMAKE_INSTALL_PREFIX)
    set(CMAKE_INSTALL_PREFIX "${CMAKE_BINARY_DIR}/install" CACHE PATH "Installation Directory")
endif()

project("wechat_qrcode_ncnn")

add_subdirectory(core)

option(ZZT_BUILD_TESTS "Build test programs" OFF)
option(ZZT_BUILD_ANDROID_JNI "Build Android JNI bridge library" OFF)

if (ZZT_BUILD_TESTS)
    if (ANDROID OR IOS)
        message(WARNING "Building tests is unsupported on Android or iOS, skipping 'tests' subdirectory")
    else ()
        enable_testing()
        add_subdirectory(tests)
    endif ()
endif ()

if (ZZT_BUILD_ANDROID_JNI)
    if (NOT ANDROID)
        message(WARNING "Building Android JNI bridge library requires Android platform, skipping 'android-jni' subdirectory")
    else ()
        add_subdirectory(android-jni)
    endif ()
endif ()
