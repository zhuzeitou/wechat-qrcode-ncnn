set(CMAKE_THREAD_PREFER_PTHREAD TRUE)
set(THREADS_PREFER_PTHREAD_FLAG TRUE)
find_package(Threads REQUIRED)

add_executable(qrcodetest main.cpp)
target_compile_features(qrcodetest PRIVATE cxx_std_17)
target_link_libraries(qrcodetest PRIVATE zzt_qrcode)

add_executable(qrcode_validation_test validation.cpp c_abi_test.c)
target_compile_features(qrcode_validation_test PRIVATE c_std_11 cxx_std_17)
target_link_libraries(qrcode_validation_test PRIVATE zzt_qrcode Threads::Threads)

add_test(NAME qrcode_validation_test COMMAND qrcode_validation_test)

add_executable(qrcodebenchmark benchmark.cpp)
target_compile_features(qrcodebenchmark PRIVATE cxx_std_17)
target_link_libraries(qrcodebenchmark PRIVATE zzt_qrcode)
if (ZZT_ENABLE_INFERENCE_PROFILING)
    target_include_directories(qrcodebenchmark PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../core/src")
    target_compile_definitions(qrcodebenchmark PRIVATE ZZT_ENABLE_INFERENCE_PROFILING=1)
endif ()
add_test(NAME qrcode_benchmark_smoke COMMAND qrcodebenchmark --smoke)

set(public_test_programs qrcodetest qrcode_validation_test qrcodebenchmark)

# Keep failure injection private and exercise both profiling modes even in default builds.
set(core_dir "${CMAKE_CURRENT_SOURCE_DIR}/../core")
file(GLOB_RECURSE wechat_sources "${core_dir}/src/wechat_qrcode/src/*.cpp")
add_executable(qrcode_model_fallback_test model_fallback_test.cpp)
add_executable(qrcode_inference_profile_test inference_profile_test.cpp "${core_dir}/src/inference_profile.cpp")
target_compile_definitions(qrcode_inference_profile_test PRIVATE ZZT_ENABLE_INFERENCE_PROFILING=1)

add_executable(qrcode_porting_consistency_test porting_consistency_test.cpp "${core_dir}/src/inference_profile.cpp")
target_compile_definitions(qrcode_porting_consistency_test PRIVATE
        ZZT_ENABLE_INFERENCE_PROFILING=1 ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS=1)

add_executable(qrcode_ncnn_pool_test ncnn_pool_test.cpp)
target_compile_definitions(qrcode_ncnn_pool_test PRIVATE ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS=1)

set(private_test_programs qrcode_model_fallback_test qrcode_inference_profile_test
        qrcode_porting_consistency_test qrcode_ncnn_pool_test)
foreach(program IN LISTS private_test_programs)
    target_sources(${program} PRIVATE
            "${core_dir}/src/qrcode.cpp" "${core_dir}/src/logger.cpp" "${core_dir}/src/qrcode_result.cpp"
            "${core_dir}/src/ncnn_pool_allocator.cpp"
            ${wechat_sources})
    target_compile_features(${program} PRIVATE cxx_std_17)
    target_include_directories(${program} PRIVATE
            "${core_dir}/include" "${core_dir}/src" "${core_dir}/src/wechat_qrcode/include"
            "${core_dir}/src/wechat_qrcode/src")
    target_compile_definitions(${program} PRIVATE
            ZZT_QRCODE_EXPORT DETECT_USE_OPT_MODEL SR_USE_OPT_MODEL ZZT_QRCODE_ENABLE_MODEL_FALLBACK_TEST)
    target_link_libraries(${program} PRIVATE ncnn Threads::Threads)
    if (TARGET zzt_gaussian_avx2)
        target_link_libraries(${program} PRIVATE zzt_gaussian_avx2)
    endif ()
    if ((WIN32 AND NOT MSVC) OR APPLE)
        target_link_libraries(${program} PRIVATE iconv)
    endif ()
    add_test(NAME ${program} COMMAND ${program})
endforeach()

option(ZZT_BUILD_PORTING_EVAL "Build internal porting consistency evaluation probe" OFF)
if (ZZT_BUILD_PORTING_EVAL)
    # Only these two translation units depend on the embedded model and blob IDs.
    set(eval_wechat_sources ${wechat_sources})
    list(FILTER eval_wechat_sources EXCLUDE REGEX "(detector/ssd_detector|scale/super_scale)\\.cpp$")
    add_library(zzt_porting_eval_common OBJECT
            "${core_dir}/src/qrcode.cpp" "${core_dir}/src/logger.cpp" "${core_dir}/src/qrcode_result.cpp"
            "${core_dir}/src/ncnn_pool_allocator.cpp"
            "${core_dir}/src/inference_profile.cpp" ${eval_wechat_sources})
    target_compile_features(zzt_porting_eval_common PUBLIC cxx_std_17)
    target_include_directories(zzt_porting_eval_common PUBLIC
            "${core_dir}/include" "${core_dir}/src" "${core_dir}/src/wechat_qrcode/include"
            "${core_dir}/src/wechat_qrcode/src")
    target_compile_definitions(zzt_porting_eval_common PUBLIC ZZT_QRCODE_EXPORT
            ZZT_ENABLE_INFERENCE_PROFILING=1 ZZT_QRCODE_ENABLE_MODEL_FALLBACK_TEST
            ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS=1)
    target_link_libraries(zzt_porting_eval_common PUBLIC ncnn Threads::Threads)
    if (TARGET zzt_gaussian_avx2)
        target_link_libraries(zzt_porting_eval_common PUBLIC zzt_gaussian_avx2)
    endif ()
    if ((WIN32 AND NOT MSVC) OR APPLE)
        target_link_libraries(zzt_porting_eval_common PUBLIC iconv)
    endif ()

    function(add_porting_probe target variant)
        add_executable(${target} porting_eval_probe.cpp
                "${core_dir}/src/wechat_qrcode/src/detector/ssd_detector.cpp"
                "${core_dir}/src/wechat_qrcode/src/scale/super_scale.cpp")
        target_link_libraries(${target} PRIVATE zzt_porting_eval_common)
        target_compile_definitions(${target} PRIVATE ZZT_PORTING_MODEL_VARIANT="${variant}" ${ARGN})
        set_target_properties(${target} PROPERTIES MACOSX_BUNDLE OFF)
    endfunction()
    add_porting_probe(qrcode_porting_eval opt_opt DETECT_USE_OPT_MODEL SR_USE_OPT_MODEL)
    add_porting_probe(qrcode_porting_eval_plain_ssd plain_opt SR_USE_OPT_MODEL)
    add_porting_probe(qrcode_porting_eval_plain_sr opt_plain DETECT_USE_OPT_MODEL)
    add_porting_probe(qrcode_porting_eval_plain_both plain_plain)
    add_test(NAME qrcode_porting_eval_smoke COMMAND qrcode_porting_eval --smoke)
endif ()

set_target_properties(${public_test_programs} ${private_test_programs} PROPERTIES
    MACOSX_BUNDLE OFF
)
set_target_properties(${public_test_programs} PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY $<TARGET_FILE_DIR:zzt_qrcode>
)

if (CMAKE_BUILD_TYPE STREQUAL "Release")
    set_target_properties(${public_test_programs} PROPERTIES
            C_VISIBILITY_PRESET hidden
            CXX_VISIBILITY_PRESET hidden
            VISIBILITY_INLINES_HIDDEN ON)

    foreach(program IN LISTS public_test_programs)
        if (APPLE)
            target_link_options(${program} PRIVATE "LINKER:-x")
        elseif (UNIX)
            target_link_options(${program} PRIVATE "LINKER:--exclude-libs,ALL" "-s")
        elseif (WIN32 AND NOT MSVC)
            target_link_options(${program} PRIVATE "LINKER:--exclude-all-symbols" "-s")
        endif ()
    endforeach()
endif ()

# --- Installation Configuration ---
include(GNUInstallDirs)

install(TARGETS ${public_test_programs}
        RUNTIME
            DESTINATION ${CMAKE_INSTALL_BINDIR}
            COMPONENT tests
            EXCLUDE_FROM_ALL
)

if (APPLE)
    set_target_properties(${public_test_programs} PROPERTIES
            BUILD_RPATH "@executable_path"
            INSTALL_RPATH "@executable_path/../lib"
    )
elseif (UNIX AND NOT ANDROID)
    set_target_properties(${public_test_programs} PROPERTIES
            BUILD_RPATH "\$ORIGIN"
            INSTALL_RPATH "\$ORIGIN/../lib"
    )
endif ()
