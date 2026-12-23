cmake_minimum_required(VERSION 3.20)
project(zzt_qrcode)

option(ZZT_ENABLE_INFERENCE_PROFILING "Enable internal inference profiling" OFF)

set(CMAKE_CXX_STANDARD 17)

if (WIN32)
    set(CMAKE_SHARED_LIBRARY_PREFIX "")
endif ()

if (NOT TARGET ncnn)
    if (EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ncnn/CMakeLists.txt")
        set(NCNN_VULKAN OFF CACHE BOOL "" FORCE)
        set(NCNN_STDIO OFF CACHE BOOL "" FORCE)
        set(NCNN_STRING OFF CACHE BOOL "" FORCE)
        set(NCNN_C_API OFF CACHE BOOL "" FORCE)
        set(NCNN_PLATFORM_API OFF CACHE BOOL "" FORCE)
        set(NCNN_DISABLE_RTTI OFF CACHE BOOL "" FORCE)
        set(NCNN_DISABLE_EXCEPTION OFF CACHE BOOL "" FORCE)
        set(NCNN_SIMPLEOCV ON CACHE BOOL "" FORCE)
        set(NCNN_OPENMP OFF CACHE BOOL "" FORCE)
        set(NCNN_INT8 OFF CACHE BOOL "" FORCE)
        set(NCNN_BF16 OFF CACHE BOOL "" FORCE)
        set(NCNN_WEIGHT_QUANT OFF CACHE BOOL "" FORCE)
        set(NCNN_BATCH OFF CACHE BOOL "" FORCE)
        set(NCNN_VALIDATION OFF CACHE BOOL "" FORCE)
        set(NCNN_PIXEL_ROTATE OFF CACHE BOOL "" FORCE)
        set(NCNN_PIXEL_AFFINE OFF CACHE BOOL "" FORCE)
        set(NCNN_PIXEL_DRAWING OFF CACHE BOOL "" FORCE)
        
        set(NCNN_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
        set(NCNN_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
        set(NCNN_BUILD_BENCHMARK OFF CACHE BOOL "" FORCE)

        # No embedded model uses Interp. SuperScale handles 2x bicubic directly;
        # ncnn's Mat resize helpers would require re-enabling that layer.
        set(_zzt_ncnn_required_layers
            batchnorm
            cast
            concat
            convolution
            convolutiondepthwise
            crop
            deconvolution
            deconvolutiondepthwise
            detectionoutput
            eltwise
            flatten
            gemm
            innerproduct
            input
            packing
            padding
            permute
            pooling
            priorbox
            relu
            reshape
            scale
            softmax
            split
        )
        file(STRINGS "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ncnn/src/CMakeLists.txt" _zzt_ncnn_layer_lines
             REGEX "ncnn_add_layer\\(")
        foreach(_line IN LISTS _zzt_ncnn_layer_lines)
            if(_line MATCHES "ncnn_add_layer\\(([A-Za-z0-9_]+)")
                string(TOLOWER "${CMAKE_MATCH_1}" _layer_name)
                if(_layer_name IN_LIST _zzt_ncnn_required_layers)
                    set(WITH_LAYER_${_layer_name} ON CACHE BOOL "" FORCE)
                else()
                    set(WITH_LAYER_${_layer_name} OFF CACHE BOOL "" FORCE)
                endif()
            endif()
        endforeach()

        add_subdirectory(third_party/ncnn EXCLUDE_FROM_ALL)
        if (WIN32)
            target_compile_definitions(ncnn PRIVATE STBI_WINDOWS_UTF8)
        endif ()
    else()
        message(FATAL_ERROR "NCNN submodule not found! Please run: git submodule update --init --recursive")
    endif()
endif()

# Probe the target compiler rather than the host CPU (cross and universal builds).
# Keep the optimized kernel outside the source glob and the baseline LTO unit.
function(zzt_configure_gaussian)
    if (MSVC)
        set(flags /arch:AVX2 /fp:precise)
    elseif (CMAKE_CXX_COMPILER_ID MATCHES "GNU|Clang")
        set(flags -mavx2 -mno-fma -ffp-contract=off)
    else ()
        return()
    endif ()

    include(CheckCXXSourceCompiles)
    string(JOIN " " CMAKE_REQUIRED_FLAGS ${flags})
    set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)
    check_cxx_source_compiles("
        #if !defined(__AVX2__) || defined(_M_ARM64EC)
        #error Not an AVX2 target
        #endif
        int main() { return 0; }" ZZT_CAN_BUILD_GAUSSIAN_AVX2)
    if (ZZT_CAN_BUILD_GAUSSIAN_AVX2)
        add_library(zzt_gaussian_avx2 STATIC src/simd/gaussian_avx2.cpp)
        set_target_properties(zzt_gaussian_avx2 PROPERTIES
                POSITION_INDEPENDENT_CODE ON INTERPROCEDURAL_OPTIMIZATION FALSE
                CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
        target_compile_options(zzt_gaussian_avx2 PRIVATE ${flags})
        target_compile_definitions(zzt_gaussian_avx2 PUBLIC ZZT_HAVE_GAUSSIAN_AVX2=1)
    endif ()
endfunction()
zzt_configure_gaussian()

file(GLOB_RECURSE wechat_qrcode_srcs src/wechat_qrcode/src/*.cpp)

add_library(zzt_qrcode SHARED
        src/qrcode.cpp
        src/logger.cpp
        src/ncnn_pool_allocator.cpp
        src/qrcode_result.cpp
        ${wechat_qrcode_srcs}
)

if (ZZT_ENABLE_INFERENCE_PROFILING)
    target_sources(zzt_qrcode PRIVATE src/inference_profile.cpp)
    target_compile_definitions(zzt_qrcode PRIVATE ZZT_ENABLE_INFERENCE_PROFILING=1)
endif ()

target_include_directories(zzt_qrcode PUBLIC
    $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}/include>
    $<INSTALL_INTERFACE:include>
)

target_include_directories(zzt_qrcode PRIVATE 
    src/wechat_qrcode/include
    src
)

target_compile_definitions(zzt_qrcode PRIVATE ZZT_QRCODE_EXPORT)
target_compile_definitions(zzt_qrcode PRIVATE DETECT_USE_OPT_MODEL)
target_compile_definitions(zzt_qrcode PRIVATE SR_USE_OPT_MODEL)

target_link_libraries(zzt_qrcode PRIVATE ncnn)
if (TARGET zzt_gaussian_avx2)
    target_link_libraries(zzt_qrcode PRIVATE zzt_gaussian_avx2)
endif ()

if ((WIN32 AND NOT MSVC) OR APPLE)
    target_link_libraries(zzt_qrcode PRIVATE iconv)
endif ()

if (ANDROID)
    target_link_libraries(zzt_qrcode PRIVATE log)
endif ()

if (CMAKE_BUILD_TYPE STREQUAL "Release")
    set_target_properties(zzt_qrcode PROPERTIES
            C_VISIBILITY_PRESET hidden
            CXX_VISIBILITY_PRESET hidden
            VISIBILITY_INLINES_HIDDEN ON)

    if (APPLE)
        target_link_options(zzt_qrcode PRIVATE "LINKER:-x")
    endif()

    if (UNIX AND NOT APPLE)
        target_link_options(zzt_qrcode PRIVATE "LINKER:--exclude-libs,ALL")
        target_link_options(zzt_qrcode PRIVATE "-s")
    endif ()

    if (WIN32 AND NOT MSVC)
        target_link_options(zzt_qrcode PRIVATE "LINKER:--exclude-all-symbols")
        target_link_options(zzt_qrcode PRIVATE "-s")
    endif ()

    if (NOT ANDROID OR CMAKE_ANDROID_NDK_VERSION)
        set_target_properties(zzt_qrcode PROPERTIES INTERPROCEDURAL_OPTIMIZATION TRUE)
    endif ()
endif ()

if (IOS)
    set(ZZT_QRCODE_IOS_VERSION "1.0.0" CACHE STRING "iOS framework marketing version (MAJOR.MINOR.PATCH)")
    set(ZZT_QRCODE_IOS_BUILD "1" CACHE STRING "iOS framework build version (1-3 dot-separated integers)")
    if (NOT ZZT_QRCODE_IOS_VERSION MATCHES "^[0-9]+[.][0-9]+[.][0-9]+$")
        message(FATAL_ERROR "ZZT_QRCODE_IOS_VERSION must be numeric MAJOR.MINOR.PATCH, got '${ZZT_QRCODE_IOS_VERSION}'")
    endif ()
    if (NOT ZZT_QRCODE_IOS_BUILD MATCHES "^[1-9][0-9]*([.](0|[1-9][0-9]*))?([.](0|[1-9][0-9]*))?$")
        message(FATAL_ERROR "ZZT_QRCODE_IOS_BUILD must be 1 to 3 dot-separated integers starting with a positive number, got '${ZZT_QRCODE_IOS_BUILD}'")
    endif ()

    if (CMAKE_OSX_DEPLOYMENT_TARGET)
        set(ZZT_QRCODE_IOS_MINIMUM_OS_VERSION "${CMAKE_OSX_DEPLOYMENT_TARGET}")
    elseif (DEPLOYMENT_TARGET)
        set(ZZT_QRCODE_IOS_MINIMUM_OS_VERSION "${DEPLOYMENT_TARGET}")
    else ()
        set(ZZT_QRCODE_IOS_MINIMUM_OS_VERSION "13.0")
    endif ()
    if (NOT ZZT_QRCODE_IOS_MINIMUM_OS_VERSION MATCHES "^[0-9]+[.][0-9]+([.][0-9]+)?$")
        message(FATAL_ERROR "Invalid minimum iOS version: '${ZZT_QRCODE_IOS_MINIMUM_OS_VERSION}'")
    endif ()
    if (SDK_NAME STREQUAL "iphonesimulator" OR CMAKE_OSX_SYSROOT MATCHES "iphonesimulator|iPhoneSimulator"
            OR PLATFORM MATCHES "^SIMULATOR")
        set(ZZT_QRCODE_IOS_SUPPORTED_PLATFORM "iPhoneSimulator")
    else ()
        set(ZZT_QRCODE_IOS_SUPPORTED_PLATFORM "iPhoneOS")
    endif ()

    file(GLOB_RECURSE zzt_public_headers ${CMAKE_CURRENT_SOURCE_DIR}/include/*.h)
    foreach(_header ${zzt_public_headers})
        file(RELATIVE_PATH _rel_path "${CMAKE_CURRENT_SOURCE_DIR}/include" "${_header}")
        get_filename_component(_rel_dir "${_rel_path}" DIRECTORY)
        if(_rel_dir STREQUAL "")
            set_source_files_properties("${_header}" PROPERTIES MACOSX_PACKAGE_LOCATION "Headers")
        else()
            set_source_files_properties("${_header}" PROPERTIES MACOSX_PACKAGE_LOCATION "Headers/${_rel_dir}")
        endif()
    endforeach()
    set(zzt_ios_modulemap "${CMAKE_CURRENT_SOURCE_DIR}/ios/module.modulemap")
    set_source_files_properties("${zzt_ios_modulemap}" PROPERTIES MACOSX_PACKAGE_LOCATION "Modules")
    set(zzt_ios_privacy_manifest "${CMAKE_CURRENT_SOURCE_DIR}/ios/PrivacyInfo.xcprivacy")
    set_source_files_properties("${zzt_ios_privacy_manifest}" PROPERTIES MACOSX_PACKAGE_LOCATION "Resources")
    target_sources(zzt_qrcode PRIVATE ${zzt_public_headers} "${zzt_ios_modulemap}" "${zzt_ios_privacy_manifest}")
    set_target_properties(zzt_qrcode PROPERTIES
            FRAMEWORK TRUE
            MACOSX_RPATH TRUE
            INSTALL_NAME_DIR "@rpath"
            MACOSX_FRAMEWORK_IDENTIFIER "xyz.zhuzeitou.qrcode"
            MACOSX_FRAMEWORK_INFO_PLIST "${CMAKE_CURRENT_SOURCE_DIR}/ios/Info.plist.in"
            MACOSX_FRAMEWORK_BUNDLE_VERSION "${ZZT_QRCODE_IOS_BUILD}"
            MACOSX_FRAMEWORK_SHORT_VERSION_STRING "${ZZT_QRCODE_IOS_VERSION}"
            XCODE_ATTRIBUTE_CODE_SIGNING_ALLOWED "NO"
    )
endif ()

# --- Installation Configuration ---
if (IOS)
    install(TARGETS zzt_qrcode
            EXPORT zzt_qrcode_Targets
            FRAMEWORK DESTINATION .
    )
else ()
    include(GNUInstallDirs)

    install(TARGETS zzt_qrcode
            EXPORT zzt_qrcode_Targets
            RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR}
            LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}
            ARCHIVE DESTINATION ${CMAKE_INSTALL_LIBDIR}
    )

    install(DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}/include/
            DESTINATION ${CMAKE_INSTALL_INCLUDEDIR}
            FILES_MATCHING PATTERN "*.h"
    )
endif ()
