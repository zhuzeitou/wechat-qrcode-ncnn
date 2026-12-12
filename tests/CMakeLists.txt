set(CMAKE_THREAD_PREFER_PTHREAD TRUE)
set(THREADS_PREFER_PTHREAD_FLAG TRUE)
find_package(Threads REQUIRED)

add_executable(qrcodetest main.cpp)
target_compile_features(qrcodetest PRIVATE cxx_std_17)
target_link_libraries(qrcodetest PRIVATE zzt_qrcode)

add_executable(qrcode_validation_test validation.cpp)
target_compile_features(qrcode_validation_test PRIVATE cxx_std_17)
target_link_libraries(qrcode_validation_test PRIVATE zzt_qrcode Threads::Threads)

add_test(NAME qrcode_validation_test COMMAND qrcode_validation_test)

# Compile a private core variant so failure injection is never part of the shipped library.
set(core_dir "${CMAKE_CURRENT_SOURCE_DIR}/../core")
file(GLOB_RECURSE wechat_sources "${core_dir}/src/wechat_qrcode/src/*.cpp")
add_executable(qrcode_model_fallback_test model_fallback_test.cpp
        "${core_dir}/src/qrcode.cpp" "${core_dir}/src/logger.cpp" "${core_dir}/src/qrcode_result.cpp"
        ${wechat_sources})
target_compile_features(qrcode_model_fallback_test PRIVATE cxx_std_17)
target_include_directories(qrcode_model_fallback_test PRIVATE
        "${core_dir}/include" "${core_dir}/src" "${core_dir}/src/wechat_qrcode/include"
        "${core_dir}/src/wechat_qrcode/src")
target_compile_definitions(qrcode_model_fallback_test PRIVATE
        ZZT_QRCODE_EXPORT DETECT_USE_OPT_MODEL SR_USE_OPT_MODEL ZZT_QRCODE_ENABLE_MODEL_FALLBACK_TEST)
target_link_libraries(qrcode_model_fallback_test PRIVATE ncnn Threads::Threads)
if ((WIN32 AND NOT MSVC) OR APPLE)
    target_link_libraries(qrcode_model_fallback_test PRIVATE iconv)
endif ()
add_test(NAME qrcode_model_fallback_test COMMAND qrcode_model_fallback_test)

set_target_properties(qrcodetest qrcode_validation_test qrcode_model_fallback_test PROPERTIES
    MACOSX_BUNDLE OFF
)
set_target_properties(qrcodetest qrcode_validation_test PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY $<TARGET_FILE_DIR:zzt_qrcode>
)

if (CMAKE_BUILD_TYPE STREQUAL "Release")
    set_target_properties(qrcodetest qrcode_validation_test PROPERTIES
            C_VISIBILITY_PRESET hidden
            CXX_VISIBILITY_PRESET hidden
            VISIBILITY_INLINES_HIDDEN ON)

    if (APPLE)
        target_link_options(qrcodetest PRIVATE "LINKER:-x")
        target_link_options(qrcode_validation_test PRIVATE "LINKER:-x")
    endif ()

    if (UNIX AND NOT APPLE)
        target_link_options(qrcodetest PRIVATE "LINKER:--exclude-libs,ALL")
        target_link_options(qrcodetest PRIVATE "-s")
        target_link_options(qrcode_validation_test PRIVATE "LINKER:--exclude-libs,ALL")
        target_link_options(qrcode_validation_test PRIVATE "-s")
    endif ()

    if (WIN32 AND NOT MSVC)
        target_link_options(qrcodetest PRIVATE "LINKER:--exclude-all-symbols")
        target_link_options(qrcodetest PRIVATE "-s")
        target_link_options(qrcode_validation_test PRIVATE "LINKER:--exclude-all-symbols")
        target_link_options(qrcode_validation_test PRIVATE "-s")
    endif ()
endif ()

# --- Installation Configuration ---
include(GNUInstallDirs)

install(TARGETS qrcodetest qrcode_validation_test
        RUNTIME
            DESTINATION ${CMAKE_INSTALL_BINDIR}
            COMPONENT tests
            EXCLUDE_FROM_ALL
)

if (APPLE)
    set_target_properties(qrcodetest qrcode_validation_test PROPERTIES
            BUILD_RPATH "@executable_path"
            INSTALL_RPATH "@executable_path/../lib"
    )
elseif (UNIX AND NOT ANDROID)
    set_target_properties(qrcodetest qrcode_validation_test PROPERTIES
            BUILD_RPATH "\$ORIGIN"
            INSTALL_RPATH "\$ORIGIN/../lib"
    )
endif ()
