# WeChat QRCode NCNN

![C++](https://img.shields.io/badge/language-C++-blue.svg)
![Windows](https://img.shields.io/badge/platform-Windows-blue.svg)
![Linux](https://img.shields.io/badge/platform-Linux-orange.svg)
![macOS](https://img.shields.io/badge/platform-macOS-lightgrey.svg)
![Android](https://img.shields.io/badge/platform-Android-green.svg)
![iOS](https://img.shields.io/badge/platform-iOS-lightgrey.svg)
![Unity](https://img.shields.io/badge/platform-Unity-black.svg)
![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)
![CI](https://github.com/zhuzeitou/wechat-qrcode-ncnn/actions/workflows/main-ci.yml/badge.svg)

A high-performance WeChat QRCode recognition library based on [ncnn](https://github.com/Tencent/ncnn). This project is ported from [OpenCV WeChat QRCode](https://github.com/opencv/opencv_contrib/tree/master/modules/wechat_qrcode), but completely removes the OpenCV dependency by using **ncnn** for inference and **ncnn**'s **simpleocv** module for image processing. Additionally, the result point coordinates have been reordered to be consistent with [ZXing](https://github.com/zxing/zxing): 3 points (bottom-left, top-left, top-right) for Version 1, or 4 points (bottom-left, top-left, top-right, alignment) for higher versions.

This makes the library significantly more lightweight and easier to integrate into various platforms, especially for mobile and game development.

## Features

*   **High Performance**: Powered by ncnn, optimized for mobile platforms.
*   **Lightweight**: No heavy OpenCV dependencies. The entire image processing pipeline is implemented using ncnn's `simpleocv`.
*   **Self-Contained**: All neural network models (SSD detector + super-resolution) are pre-converted to ncnn format and embedded as C arrays at compile time. No external model files needed at runtime.
*   **Easy Integration**: Pure C API (`extern "C"`) for seamless FFI integration across languages.
*   **Thread-Safe**: Handle-based architecture with read-write locks ensures safe concurrent access.
*   **Robust**: Inherits the excellent detection capabilities of WeChat QRCode for complex scenarios (blurred, small, non-standard QRCodes).
*   **Cross-Platform**: Supports Windows, macOS, Linux, Android, iOS, and Unity (via C/C++ API).

## Prerequisites

To build this project, you need:

*   **CMake** (3.20 or higher)
*   **Ninja** (Recommended build tool)
*   **C++ Compiler** (supporting C++17)
*   **Android NDK** (for Android build)
*   **Xcode / macOS** (for macOS and iOS build)
*   **Visual Studio** or **MinGW** (for Windows build)

## Build Instructions

> **Note**: This repository does **not** provide pre-compiled binaries. You need to build the libraries from source for your target platform.
> We strongly recommend using `cmake --install <build_dir> --prefix <output_dir>` to extract the compiled artifacts to a clean directory.

### Quick Start (Standard Build)

This is the standard native build method. It works out-of-the-box for **Linux**, **macOS** (building for your current host architecture), and **Windows** (if running inside a VS Developer Command Prompt or MSYS2 environment).

```bash
# Clone the repository with submodules
git clone --recursive https://github.com/zhuzeitou/wechat-qrcode-ncnn.git
cd wechat-qrcode-ncnn

# standard cmake build (uses default generator, e.g., Make, Ninja, or MSBuild)
cmake -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build -j 4

# install artifacts (headers and library) to ./install_output
cmake --install build --prefix ./install_output
```

### Windows

The following architectures are supported: **x64**, **x86**, and **arm64** (cross-compilation).

**Option 1: Visual Studio Solution**

1.  Generate the solution:
    ```cmd
    # For x64 (default):
    cmake -B build -A x64
    # For x86:
    cmake -B build -A Win32
    # For arm64 (cross-compilation):
    cmake -B build -A ARM64
    ```
2.  Build via command line (or open `.sln` in VS):
    ```cmd
    cmake --build build --config Release -j 4
    ```
3.  Install artifacts:
    ```cmd
    cmake --install build --prefix ./install_output
    ```

**Option 2: Ninja (Fast)**

1.  Open **x64 Native Tools Command Prompt for VS 20xx**.
2.  Run the following commands:
    ```cmd
    cmake -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DZZT_BUILD_TESTS=ON
    cmake --build build -j 4
    cmake --install build --prefix ./install_output
    ```

**Option 3: MSYS2 (MinGW)**

1.  Open **MSYS2 UCRT64** (or CLANG64) terminal.
2.  Install dependencies:
    ```bash
    pacman -S mingw-w64-ucrt-x86_64-cmake mingw-w64-ucrt-x86_64-toolchain
    ```
3.  Run the following commands:
    ```bash
    cmake -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DZZT_BUILD_TESTS=ON
    cmake --build build -j 4
    cmake --install build --prefix ./install_output
    ```

> **Note**:
> After installation, you can find the generated library `zzt_qrcode.dll` in `install_output/bin/` and headers in `install_output/include/`. On Windows, `.dll` files are installed to the `bin/` directory alongside executables.

### macOS

For macOS, you should build the `x86_64` and `arm64` architectures separately and then merge them. 

**1. Use the iOS Toolchain for Cross-Compilation**

When building for an architecture different from your host (e.g., building `x86_64` on Apple Silicon), relying solely on `-DCMAKE_OSX_ARCHITECTURES` is insufficient as CMake may still use the host's processor for configuration, leading to incorrect instruction set detection.
Instead, it is **highly recommended** to explicitly use the `ios.toolchain.cmake` provided by the `ncnn` submodule (originally maintained by [leetal/ios-cmake](https://github.com/leetal/ios-cmake)). This toolchain correctly configures the environment under the hood to ensure `ncnn` enables the proper optimizations for the target architecture.

**2. Avoid Universal Binaries in CMake**

Do **not** attempt to compile a Universal Fat Library in a single CMake pass (e.g., using `-DCMAKE_OSX_ARCHITECTURES="x86_64;arm64"` or the toolchain's `MAC_UNIVERSAL` platform). Due to `ncnn`'s reliance on CPU instruction set detection (like ARM NEON and Intel AVX) during the configuration stage, a multi-architecture target will cause these detection macros to fail, resulting in the loss of all hardware-accelerated optimizations.

Configure, build, and install each architecture separately using the toolchain, then merge them using `lipo`:

```bash
# 1. Build and install for x86_64
cmake -B build-mac-x86_64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=core/third_party/ncnn/toolchains/ios.toolchain.cmake \
    -DPLATFORM=MAC
cmake --build build-mac-x86_64 -j 4
cmake --install build-mac-x86_64 --prefix ./install_mac/x86_64

# 2. Build and install for arm64 (Apple Silicon)
cmake -B build-mac-arm64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=core/third_party/ncnn/toolchains/ios.toolchain.cmake \
    -DPLATFORM=MAC_ARM64
cmake --build build-mac-arm64 -j 4
cmake --install build-mac-arm64 --prefix ./install_mac/arm64

# 3. Create a Universal Fat Library
mkdir -p ./install_mac/universal/lib
lipo -create \
    ./install_mac/x86_64/lib/libzzt_qrcode.dylib \
    ./install_mac/arm64/lib/libzzt_qrcode.dylib \
    -output ./install_mac/universal/lib/libzzt_qrcode.dylib
```

### iOS (XCFramework / Framework)

Build from source on macOS with Xcode 15+, CMake, Ninja and Python 3.9+.
The Swift package requires Swift tools 5.9+ and targets iOS 13 or later.
Run the commands from the repository root after cloning with submodules
as shown in [Quick Start](#quick-start-standard-build).

#### Build the native XCFramework

For a device-only `.framework`, stop after step 1. For Swift, Unity or
the C API with device and simulator support, complete all four steps.
Use the same version and build number for all three slices. The CMake
defaults are `-DZZT_QRCODE_IOS_VERSION=1.0.0 -DZZT_QRCODE_IOS_BUILD=1`.

```bash
# 1. Build for iOS Device (arm64)
cmake -B build-ios-os64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=core/third_party/ncnn/toolchains/ios.toolchain.cmake \
    -DPLATFORM=OS64 -DDEPLOYMENT_TARGET=13.0
cmake --build build-ios-os64 -j 4
cmake --install build-ios-os64 --prefix ./install_ios/os64

# 2. Build for iOS Simulator (Apple Silicon)
cmake -B build-ios-sim-arm64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=core/third_party/ncnn/toolchains/ios.toolchain.cmake \
    -DPLATFORM=SIMULATORARM64 -DDEPLOYMENT_TARGET=13.0
cmake --build build-ios-sim-arm64 -j 4
cmake --install build-ios-sim-arm64 --prefix ./install_ios/sim-arm64

# 3. Build for iOS Simulator (Intel)
cmake -B build-ios-sim-x64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=core/third_party/ncnn/toolchains/ios.toolchain.cmake \
    -DPLATFORM=SIMULATOR64 -DDEPLOYMENT_TARGET=13.0
cmake --build build-ios-sim-x64 -j 4
cmake --install build-ios-sim-x64 --prefix ./install_ios/sim-x64

# 4. Merge simulator slices, create and inspect the XCFramework.
# Use fresh output paths; the packaging script refuses to overwrite artifacts.
bash ios/Distribution/Scripts/package-xcframework.sh \
    --os64-framework install_ios/os64/zzt_qrcode.framework \
    --sim-arm64-framework install_ios/sim-arm64/zzt_qrcode.framework \
    --sim-x86-64-framework install_ios/sim-x64/zzt_qrcode.framework \
    --xcframework-dir install_ios \
    --expected-version 1.0.0 --expected-build 1
```

The native library is now at `install_ios/zzt_qrcode.xcframework`.
For Unity or the C API, use it directly. For Swift, choose one of the
two local package options below.

#### Option A: Build a standalone Swift SDK for your app

Package the XCFramework and Swift sources together so your app does not
depend on this checkout. Use a new or empty output directory:

```bash
scripts=ios/Distribution/Scripts
python3 "$scripts/prepare-sdk.py" \
    --xcframework install_ios/zzt_qrcode.xcframework \
    --output-dir install_ios/swift-sdk \
    --framework-version 1.0.0 --framework-build-version 1
python3 "$scripts/verify-sdk.py" --sdk-dir install_ios/swift-sdk \
    --expected-framework-version 1.0.0 --expected-build-version 1 \
    --expected-source-commit "$(git rev-parse HEAD)" --require-swift-dump
```

Keep `install_ios/swift-sdk/ZZTQRCode/` intact. You can copy this directory
into your app repository. The adjacent `sdk-metadata.json` records the source
commit, build and checksums for verification; your app does not need it.

- **Xcode:** Choose **File → Add Package Dependencies… → Add Local…**,
  select the `ZZTQRCode/` directory containing `Package.swift`, and link the
  `ZZTQRCode` product to your app target.
- **Swift Package Manager:** Add `.package(path: "../path/to/ZZTQRCode")`
  to your package dependencies and `.product(name: "ZZTQRCode", package: "zztqrcode")`
  to your target dependencies. Adjust the path relative to your `Package.swift`.

Use `import ZZTQRCode` and follow the [Swift examples](#ios-swift).

When redistributing the SDK, retain [LICENSE](LICENSE) and
[THIRD_PARTY_NOTICES](ios/Distribution/THIRD_PARTY_NOTICES). The notices cover
WeChat QRCode and its models, ZXing, ncnn (BSD-3-Clause), its zlib-licensed
math headers, and `stb_image`/`stb_image_write`. Each slice includes
`zzt_qrcode.framework/PrivacyInfo.xcprivacy`. Recognition runs on device;
your app is responsible for how it uses or shares images and decoded data.

#### Option B: Develop and test the Swift package in this checkout

To edit the Swift sources directly, copy the XCFramework into the repository's
local package instead of building the standalone SDK:

```bash
mkdir -p ios/Frameworks
cp -R install_ios/zzt_qrcode.xcframework ios/Frameworks/
```

Add `ios/` as a local package in Xcode and link `ZZTQRCode` to your app
target. To run the package tests, choose an installed iPhone simulator
from `xcrun simctl list devices available` and set `SIM_UDID` to its identifier:

```bash
cd ios
xcodebuild test -scheme ZZTQRCode -destination "platform=iOS Simulator,id=$SIM_UDID"
```

### Android

**Option 1: Android Studio (Recommended)**

The Android integration consists of two parts:

*   **`android-jni/`** (project root): Android-specific JNI C wrapper that bridges the core library to the Java/Kotlin layer.
*   **`android/`**: Gradle project containing two library modules:
    *   **`zzt_qrcode_kotlin`**: (Recommended) Kotlin implementation with coroutine support.
    *   **`zzt_qrcode_java`**: Java implementation.
    *   **`zzt_qrcode_native/`**: Shared native build configuration for both modules.

1.  Open the `android/` directory in **Android Studio**.
2.  Sync Gradle.
3.  Build the desired module (e.g., `:zzt_qrcode_kotlin:assembleRelease` or `:zzt_qrcode_java:assembleRelease`).

Both modules use `zzt_qrcode_native/native.gradle.kts` and its CMake project. By default, they select native inputs per ABI from `android/zzt_qrcode_native/prebuilt/<abi>/lib/`:

*   No `libzzt_qrcode.so`: build Core and JNI from source.
*   Only `libzzt_qrcode.so`: build JNI against the prebuilt Core.
*   Both `libzzt_qrcode.so` and `libzzt_qrcode_jni.so`: package the pair directly without recompiling it.

To use the CMake outputs below, copy the ABI directories from `install_android/` into `android/zzt_qrcode_native/prebuilt/` before syncing Gradle.

To ignore all prebuilt libraries and rebuild Core and JNI from source, run `./gradlew -PZZT_USE_PREBUILT=OFF :zzt_qrcode_kotlin:assembleRelease` from `android/` (or use `:zzt_qrcode_java:assembleRelease`). The same option can be set as `ZZT_USE_PREBUILT=OFF` in `gradle.properties`.

> **Note on 16k Page Size**:
> Android 15 introduces support for 16KB page sizes. The shared `native.gradle.kts` passes `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` to CMake.
> If you are building manually via command line, you should add `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`.

**Option 2: CMake Command Line**

You can also build the `.so` files manually using the NDK toolchain file.

```bash
# Set your NDK path
export ANDROID_NDK=/path/to/android-ndk

# Build and Install for arm64-v8a
cmake -B build-android-arm64 -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI="arm64-v8a" \
    -DANDROID_PLATFORM=android-24 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DZZT_BUILD_ANDROID_JNI=ON
cmake --build build-android-arm64 -j 4
cmake --install build-android-arm64 --prefix ./install_android/arm64-v8a

# Build and Install for armeabi-v7a
cmake -B build-android-armv7 -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI="armeabi-v7a" \
    -DANDROID_ARM_NEON=ON \
    -DANDROID_PLATFORM=android-24 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DZZT_BUILD_ANDROID_JNI=ON
cmake --build build-android-armv7 -j 4
cmake --install build-android-armv7 --prefix ./install_android/armeabi-v7a

# Build and Install for x86
cmake -B build-android-x86 -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI="x86" \
    -DANDROID_PLATFORM=android-24 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DZZT_BUILD_ANDROID_JNI=ON
cmake --build build-android-x86 -j 4
cmake --install build-android-x86 --prefix ./install_android/x86

# Build and Install for x86_64
cmake -B build-android-x86_64 -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI="x86_64" \
    -DANDROID_PLATFORM=android-24 \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DZZT_BUILD_ANDROID_JNI=ON
cmake --build build-android-x86_64 -j 4
cmake --install build-android-x86_64 --prefix ./install_android/x86_64
```

> After the installation is complete, you can find the isolated artifacts for each architecture in `install_android/<abi>/lib/` (e.g., `libzzt_qrcode.so` and `libzzt_qrcode_jni.so`).

### Unity

To use this library in Unity, you need to compile the native plugins (`.dll` / `.so` / `.dylib`) yourself and place them into the Unity project.

1.  **Build for Windows (x64 + x86)**:
    *   Build `zzt_qrcode.dll` using the instructions in the [Windows](#windows) section above for each architecture.
    *   Copy the generated `install_output/bin/zzt_qrcode.dll` to the corresponding Unity plugin folders:
        *   x64 -> `unity/xyz.zhuzeitou.qrcode/Plugins/Windows/x86_64/`
        *   x86 -> `unity/xyz.zhuzeitou.qrcode/Plugins/Windows/x86/`

2.  **Build for macOS (arm64 + x86_64)**:
    *   Build `libzzt_qrcode.dylib` for each architecture separately using the [macOS](#macos) section above (do **not** merge into a universal binary).
    *   Copy the generated `libzzt_qrcode.dylib` from each `install_mac/<arch>/lib/` to the corresponding Unity plugin folders:
        *   arm64 -> `unity/xyz.zhuzeitou.qrcode/Plugins/macOS/arm64/`
        *   x86_64 -> `unity/xyz.zhuzeitou.qrcode/Plugins/macOS/x86_64/`

3.  **Build for Linux (x86_64)**:
    *   Build `libzzt_qrcode.so` using the standard build instructions.
    *   Copy the generated `install_output/lib/libzzt_qrcode.so` to `unity/xyz.zhuzeitou.qrcode/Plugins/Linux/x86_64/`.

4.  **Build for Android (Multi-Architecture)**:
    *   Build and install all ABIs using the CMake commands in the [Android](#android) section above.
    *   Copy the generated `libzzt_qrcode.so` files from their respective `install_android/<abi>/lib/` folders to the corresponding Unity plugin folders:
        *   `arm64-v8a` -> `unity/xyz.zhuzeitou.qrcode/Plugins/Android/arm64-v8a/`
        *   `armeabi-v7a` -> `unity/xyz.zhuzeitou.qrcode/Plugins/Android/armeabi-v7a/`
        *   `x86` -> `unity/xyz.zhuzeitou.qrcode/Plugins/Android/x86/`
        *   `x86_64` -> `unity/xyz.zhuzeitou.qrcode/Plugins/Android/x86_64/`

5.  **Build for iOS (XCFramework / Framework)**:
    *   **Option A (XCFramework)**: [Build the native XCFramework](#build-the-native-xcframework) and copy `install_ios/zzt_qrcode.xcframework` to `unity/xyz.zhuzeitou.qrcode/Plugins/iOS/zzt_qrcode.xcframework`.
    *   **Option B (.framework)**: If you only need a single architecture (e.g., for device testing), you can just copy the individual `zzt_qrcode.framework` from `install_ios/<arch>/` to `unity/xyz.zhuzeitou.qrcode/Plugins/iOS/zzt_qrcode.framework`. **Note**: Since the project only provides a `.meta` file for the XCFramework, you will need to manually configure the platform settings (iOS, Add to Embedded Binaries: true) for the `.framework` in the Unity Inspector.

## Usage

### C/C++

For raw frames, `zzt_qrcode_detect_and_decode_pixels` assumes top-down
rows. Use `zzt_qrcode_detect_and_decode_pixels_ex` with
`ZZT_QRCODE_ROW_ORDER_BOTTOM_UP` for bottom-up buffers such as Unity
textures. Pass the start of the buffer, a nonnegative byte stride (zero
means packed), and keep the bytes unchanged until return. Coordinates
always start at the image's top left. Packed top-down Gray8 is borrowed
directly; other layouts are normalized while producing grayscale pixels.

To scan a region of interest (ROI), pass the **full** image and its stride.
The caller guarantees enough readable bytes for the full image through
the last active pixel (no final row padding required).

```c
const zzt_qrcode_region_t region = {640, 220, 640, 640}; // x, y, width, height
zzt_qrcode_result_h matches = NULL;
if (zzt_qrcode_detect_and_decode_pixels_roi(detector, pixels, ZZT_QRCODE_PIXEL_GRAY,
        1920, 1080, stride, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &region, &matches) == ZZT_QRCODE_OK) {
    // Read texts and points here. Points already include the region origin.
    zzt_qrcode_release_result(matches);
}
```

`NULL` selects the full frame. Across all wrappers, regions use integer
pixels from the top left, excluding the right and bottom edges. Empty or
out-of-bounds rectangles are rejected, not clipped. Only pixels inside the
region are decoded; there is no automatic expansion or full-frame retry.
Allow quiet space around the code. A partially cropped code may still decode.
Returned points always use full-image coordinates, independent of row order.
Map preview rotation, scaling and cropping to image pixels in the app.

Desktop builds with `-DZZT_BUILD_TESTS=ON` include `qrcodebenchmark`.
Run `qrcodebenchmark --warmup 5 --iterations 20 --json results.json` for synthetic
workloads; use `--row-order bottom-up` to select bottom-up inputs or
`--scenario roi --include-4k` to compare regions with full frames.
Use `--scenario inference` for fixed, alternating and difficult inputs. For
alternating inputs, frame metadata describes the last measured frame.
Build with `-DZZT_ENABLE_INFERENCE_PROFILING=ON` to collect `profile` stage
times (ms) and workload counts averaged over measured calls only. Check
`sr_calls` for actual super-resolution use. Leave profiling off (default)
for end-to-end latency comparisons.

```cpp
#include "zzt_qrcode/qrcode.h"

// Initialize detector
zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();

// Detect from file
zzt_qrcode_result_h result = nullptr;
zzt_qrcode_error_t err = zzt_qrcode_detect_and_decode_path_u8(detector, "path/to/qrcode.jpg", &result);
if (err != ZZT_QRCODE_OK) {
    printf("Detection failed: %d\n", err);
    zzt_qrcode_release_detector(detector);
    return;
}

// Get results
int size = 0;
zzt_qrcode_get_result_size(result, &size);
for (int i = 0; i < size; ++i) {
    // Get decoded text
    int len;
    zzt_qrcode_get_result_text(result, i, nullptr, &len);
    char text[len] = {0};
    zzt_qrcode_get_result_text(result, i, text, &len);
    printf("QRCode[%d]: %s\n", i, text);

    // Get vertex coordinates (ZXing-consistent order: bottom-left, top-left, top-right, [alignment])
    // 3 points (6 floats) for Version 1, or 4 points (8 floats) for higher versions
    int point_count;
    zzt_qrcode_get_result_points(result, i, nullptr, &point_count);
    float points[point_count] = {0};
    zzt_qrcode_get_result_points(result, i, points, &point_count);
    for (int j = 0; j < point_count / 2; ++j) {
        printf("  Point[%d]: (%.1f, %.1f)\n", j, points[j*2], points[j*2+1]);
    }
}

// Cleanup
zzt_qrcode_release_result(result);
zzt_qrcode_release_detector(detector);
```

Native logging is opt-in and uses independent runtime sinks. Each sink has its own
minimum level, so changing or removing one sink never changes another consumer.

The level ABI is ordered `Verbose=0`, `Debug=1`, `Info=2`, `Warn=3`, and
`Error=4`; a sink receives events at or above its configured minimum. Select
the tier by expected volume:

- `Verbose`: successful completion summaries plus internal decode-phase timings.
- `Debug`: exactly one completion summary for each successful public decode,
  including a valid no-QR completion with `result_count=0`.
- `Info`: successful detector creation and release only.
- `Warn`: caller-correctable input, state, handle, index, format, stride, and
  decode failures.
- `Error`: allocation failures and caught native exceptions.

The default sink configuration remains `Warn`. Set `Debug` to observe ordinary
successful decodes, or `Verbose` when per-phase timing is required.


```c
#include <stdio.h>
#include <stdlib.h>
#include "zzt_qrcode/qrcode.h"

struct app_log_context {
    FILE *stream;
};

static void ZZT_QRCODE_CALLBACK on_qrcode_log(
        const zzt_qrcode_log_event_t *event, void *user_data) {
    struct app_log_context *context = user_data;
    // operation and message are NUL-terminated UTF-8 only for this callback.
    // Copy either field before returning if it must outlive this call.
    fprintf(context->stream, "[%d] %.*s: %.*s\n",
            event->level, (int)event->operation_len, event->operation,
            (int)event->message_len, event->message);
}

static void ZZT_QRCODE_CALLBACK destroy_app_log_context(void *user_data) {
    free(user_data);
}

struct app_log_context *context = malloc(sizeof(*context));
context->stream = stderr;
zzt_qrcode_log_sink_options_t sink_options =
        ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
sink_options.callback = on_qrcode_log;
sink_options.user_data = context;
sink_options.destroy_user_data = destroy_app_log_context;
sink_options.min_level = ZZT_QRCODE_LOG_LEVEL_WARN;

zzt_qrcode_log_sink_id_t sink_id = 0;
if (zzt_qrcode_add_runtime_log_sink(&sink_options, &sink_id) != ZZT_QRCODE_OK) {
    free(context); // The caller retains user_data after a failed registration.
} else {
    // ... use the library ...
    zzt_qrcode_remove_runtime_log_sink(sink_id);
    // Removal waits until this sink is quiescent, then calls destroy_app_log_context once.
}
```

The library takes ownership of `user_data` only after a successful add. Log and
destroy callbacks can run synchronously on arbitrary threads and can be reentrant;
they must not throw across the C boundary. Removing a sink prevents future
delivery, waits for callbacks already using it to finish when called externally,
and invokes `destroy_user_data` exactly once after that quiescence. Do not free
successful-registration user data yourself.

For detector-specific logging, create a logger and attach it through detector
options. A custom logger overrides runtime sinks by default; set
`ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME` to write to the custom logger
first and then to runtime sinks.

```c
struct app_log_context *custom_context = malloc(sizeof(*custom_context));
custom_context->stream = stderr;

zzt_qrcode_logger_h logger = NULL;
if (zzt_qrcode_create_logger(&logger) != ZZT_QRCODE_OK) {
    free(custom_context);
} else {
    zzt_qrcode_log_sink_id_t custom_sink_id = 0;
    zzt_qrcode_log_sink_options_t custom_sink =
            ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    custom_sink.callback = on_qrcode_log;
    custom_sink.user_data = custom_context;
    custom_sink.destroy_user_data = destroy_app_log_context;
    custom_sink.min_level = ZZT_QRCODE_LOG_LEVEL_INFO;

    if (zzt_qrcode_logger_add_sink(logger, &custom_sink, &custom_sink_id)
            != ZZT_QRCODE_OK) {
        free(custom_context); // still owned by the caller on failure
        zzt_qrcode_release_logger(logger);
    } else {
        zzt_qrcode_detector_options_t detector_options =
                ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
        detector_options.logger = logger;
        // Omit this assignment for custom-only logging.
        detector_options.log_flags =
                ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;

        zzt_qrcode_detector_h detector = NULL;
        if (zzt_qrcode_create_detector_with_options(&detector_options, &detector)
                == ZZT_QRCODE_OK) {
            // ... use and release detector ...
            zzt_qrcode_release_detector(detector);
        }
        zzt_qrcode_logger_remove_sink(logger, custom_sink_id);
        zzt_qrcode_release_logger(logger);
    }
}
```

Releasing a public logger handle does not stop routes already retained by
detectors or results; remove its sinks first when immediate silence is required.
`zzt_qrcode_create_detector_with_options(NULL, &detector)` uses runtime logging
only. A null `logger` with the propagation flag is also runtime-only.

### Structured logging in Android and Unity

**Breaking change:** rebuild consumers against the updated wrapper. Android's
`QrcodeLogCallback` now receives one `QrcodeLogEvent` instead of `(level, message)`.
In Unity, replace `LogMessageHandler`, `OnLogMessage` and `OnLogMessageMainThread`
with `LogEventHandler`, `OnLogEvent` and `OnLogEventMainThread`. The C ABI is unchanged.

Events contain `level`, `errorCode`, `operation`, `message`, `detectorId` and
`resultId` (Java getters, PascalCase properties in C#). Strings are copied before
the native callback returns. IDs are diagnostic, **not handles**. Zero means no
associated object; successful decode summaries have a detector ID but no result ID.
Android `Long`/`long` preserves all 64 bits. Wrapper-only diagnostics use zero IDs.
Severity and status are independent: model fallback can emit `WARN` with `OK`.
Unknown status codes map to `ERROR_UNKNOWN` / `ErrorUnknown`.

- `QrcodeDetector()` uses the static `QrcodeLog` runtime destination. Without
  a custom logger, enabling propagation still delivers to runtime only once.
- With `QrcodeDetectorOptions(logger)`, only that logger receives events.
  Set `propagateToRuntime` to `true` to deliver to the custom logger first,
  then runtime. Each filters independently. Android wrapper diagnostics follow
  the detector's route as well.
- Each destination defaults to `WARN` and registers a native sink only while
  it has listeners. Use `DEBUG` for successful decode summaries, `INFO` for
  detector creation/release, or `VERBOSE` for phase timings.
- Direct listeners run synchronously, possibly concurrently on different threads.
  Keep them short. Removing a listener or closing its logger cancels its pending
  main-thread deliveries, even if you add the same listener again.
- The caller owns `QrcodeLogger` and can share it across detectors. Closing a
  detector does not close its logger. `close()` / `Dispose()` is idempotent.
  Outside a callback, removal of the native sink can wait for in-flight callbacks.
  Inside a callback, cleanup is deferred. Do not block a callback waiting for
  another thread to finish closing its logger.
- Closing the logger silences that destination without disabling detection or
  changing the original propagation setting. Existing detectors do not switch
  to runtime. A new detector using the closed logger throws
  `QrcodeInitializationException` with `ERROR_INVALID_HANDLE` / `ErrorInvalidHandle`.

### Android

**Kotlin** (Recommended — with Coroutine support)

```kotlin
import android.util.Log
import xyz.zhuzeitou.qrcode.*

lifecycleScope.launch {
    val listener = QrcodeLogCallback { event ->
        Log.w("QRCode", "${event.operation} (${event.errorCode}): ${event.message}")
    }
    QrcodeLog.setMinimumLevel(LogLevel.WARN)
    QrcodeLog.add(listener)
    try {
        QrcodeLogger(LogLevel.DEBUG).use { camera ->
            camera.add { event ->
                Log.d("Camera", "[${event.detectorId}] ${event.operation}: ${event.message}")
            }
            val options = QrcodeDetectorOptions(camera, propagateToRuntime = true)
            QrcodeDetector(options).use { detector ->
                val results = detector.detectQRCode(bitmap)
                // Alternatively: detector.detectQRCode("/path/to/image.jpg")
                if (results.errorCode == QrcodeResults.QrcodeErrorCode.OK) {
                    Log.d("Camera", "Detected ${results.qrcodeResults?.size ?: 0} QR codes")
                }
            }
        }
    } finally {
        QrcodeLog.remove(listener)
    }
}
```

For UI listeners, pair `addMainThread` with `removeMainThread` on `QrcodeLog`
or `QrcodeLogger`. Delivery uses the main `Handler`. Synchronous
`detectQRCodeSync(bitmap)` and callback-based `detectQRCode(bitmap) { results -> ... }`
are also available.

**Java**

```java
import android.util.Log;
import xyz.zhuzeitou.qrcode.*;

QrcodeLogCallback listener = event ->
        Log.w("QRCode", event.getOperation() + ": " + event.getMessage());
QrcodeLog.setMinimumLevel(LogLevel.WARN);
QrcodeLog.add(listener);
try (QrcodeLogger camera = new QrcodeLogger(LogLevel.DEBUG)) {
    camera.add(event -> Log.d("Camera",
            "[" + event.getDetectorId() + "] " + event.getMessage()));
    QrcodeDetectorOptions options = new QrcodeDetectorOptions(camera, true);
    try (QrcodeDetector detector = new QrcodeDetector(options)) {
        QrcodeResults results = detector.detectQRCodeSync(bitmap);
        // Alternatively: detector.detectQRCodeSync("/path/to/image.jpg")
        if (results.errorCode == QrcodeResults.QrcodeErrorCode.OK) {
            Log.d("Camera", "Detected " + results.qrcodeResults.length + " QR codes");
        }
    }
} finally {
    QrcodeLog.remove(listener);
}
```

For asynchronous `detector.detectQRCode(bitmap, results -> { ... })`, keep
the detector and logger open until the callback completes.

#### Streaming camera frames

Both wrappers accept direct `ByteBuffer` windows (`position` to `limit`)
without moving the cursor. For a camera Y plane use `GRAY`, pixel stride 1,
and the plane's row stride. Use `byte[]` for heap-backed input. For one
frame, `detectQRCodeSync(buffer, format, width, height, stride)` borrows the
pixels until it returns. Keep the image open for that duration.

For a scan window, pass a `QrcodeRegion(x, y, width, height)` after the
stride, or use `detector.detectQRCodeSync(bitmap, region)`. Java and Kotlin
return points in the original image's top-left coordinates. Omit the region
to scan the entire image. For asynchronous pixel input, `COPY` takes a
packed snapshot of just the selected rows and columns; `BORROW` keeps the
original frame. Android's `Bitmap.copyPixelsToBuffer` fallback still copies
the whole bitmap.

For a stream, keep one processor per detector. The SDK does not require
CameraX; this example uses a CameraX `ImageProxy` in the app:

```kotlin
val frames = QrcodeFrameProcessor(detector, QrcodeFrameProcessorOptions(maxFps = 10.0)) {
    results -> Log.d("Camera", "Decode status: ${results.errorCode}")
}

fun analyze(image: androidx.camera.core.ImageProxy) {
    val y = image.planes[0] // YUV_420_888
    // Example: scan the central half, in unrotated image pixels.
    val region = QrcodeRegion(image.width / 4, image.height / 4, image.width / 2, image.height / 2)
    if (y.pixelStride != 1 || !frames.submit(
            y.buffer, QrcodeDetector.PixelFormat.GRAY, image.width, image.height,
            y.rowStride, region, QrcodeDetector.InputOwnership.BORROW, Runnable { image.close() }
        ).isAccepted) image.close()
}
```

The default `DROP_IF_BUSY` rejects new work during decoding. `KEEP_LATEST`
keeps at most one waiting frame. `maxFps = 0` disables throttling. Only
accepted submissions transfer release responsibility: `BORROW` releases
after reading or discarding the frame, `COPY` before `submit` returns.
Use `COPY` when the capture source needs its buffer back immediately.
Results run on the worker unless a `callbackExecutor` is supplied. Stop
capture, close the processor, then close the detector separately.

### Unity (C#)

```csharp
using UnityEngine;
using ZZT.QRCode;

QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Warn);
QrcodeLog.LogEventHandler listener = e =>
    Debug.LogWarning($"{e.Operation} ({e.ErrorCode}): {e.Message}");
QrcodeLog.OnLogEventMainThread += listener;
try
{
    using var camera = new QrcodeLogger(QrcodeLog.LogLevel.Debug);
    camera.OnLogEventMainThread += e =>
        Debug.Log($"[{e.DetectorId}] {e.Operation}: {e.Message}");
    var options = new QrcodeDetectorOptions(camera, propagateToRuntime: true);
    using var detector = new QrcodeDetector(options);
    var results = await detector.DetectAndDecode(texture);
    if (results.Error == QrcodeResults.ErrorCode.OK)
    {
        foreach (var result in results.Results)
            Debug.Log($"Decoded QR text length: {result.Text.Length}");
    }
}
finally
{
    QrcodeLog.OnLogEventMainThread -= listener;
}
```

Use `OnLogEvent` for synchronous delivery without Unity API calls. Use
`OnLogEventMainThread` for Unity's main thread and keep the subscription alive
until the posted events have run.

#### Texture and camera input

Call texture APIs on the main thread. `DetectAndDecodeSync(texture)` borrows
readable mip 0 for supported formats; `DetectAndDecode(texture)` snapshots
it before returning. Neither modifies the texture. For `NativeArray<byte>`,
synchronous calls borrow the data and asynchronous calls default to `Copy`.
Only borrow persistent, worker-readable memory across an asynchronous call.
Pass `RowOrder.BottomUp` for raw Unity texture data. The wrapper and native
plugin must be updated together.

To scan part of a frame, pass a `QrcodeRegion` in full-image top-left pixels.
Regions exclude the right and bottom edges; empty or out-of-bounds rectangles
are rejected rather than clipped, so leave quiet space around the code.
Returned points remain in full-image coordinates. `Copy` snapshots only the
region; `Borrow` keeps the full frame and passes the region to native.

```csharp
var region = new QrcodeRegion(640, 220, 640, 640);
var results = detector.DetectAndDecodeSync(texture, region);
var task = detector.DetectAndDecode(cameraBytes, QrcodeDetector.PixelFormat.Gray,
    width, height, stride, region);
```

For a live processor, call `frames.Submit(webCam, region)`.
`WebCamTexture` still uploads the full frame to `GetPixels32`; the region
limits native decoding only. ROI camera submissions follow the same release
and drop rules below.

For a live camera, retain one processor and call `frames.Submit(webCam)`
from `Update`. Create it on the Unity main thread:

```csharp
var frames = new QrcodeFrameProcessor(detector, new QrcodeFrameProcessorOptions {
    BackpressureStrategy = QrcodeFrameBackpressureStrategy.KeepLatest,
    MaxFps = 10,
    DeliverOnMainThread = true
}, results => Debug.Log($"Decoded {results.Results.Length} codes"));
```

Unchanged camera frames are skipped by default. `DropIfBusy` (default)
rejects work during decoding; `KeepLatest` replaces the one waiting frame.
Camera buffers are reused. Vertical mirroring is accounted for, but preview
rotation is not. `GetStats()` reports processing time and frame counts.
Dispose the processor before the detector. For raw arrays, only an accepted
submission invokes `onRelease`: before returning for `Copy`, after use or
discard for `Borrow`.

### iOS (Swift)

Use `detect` to keep inference off the main thread. An image with no QR codes
returns `[]`; an unreadable or corrupt image throws `QrcodeError.decodeFailed`.

```swift
import Foundation
import ZZTQRCode

func scan(_ image: Data) async throws -> [QrcodeResult] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    do {
        return try await detector.detect(data: image)
    } catch let error as QrcodeError {
        print("Detection failed (\(error.rawCode)): \(error.localizedDescription)")
        throw error
    }
}
```

Reuse a detector across requests. The synchronous overloads below take encoded
image bytes, a local file URL, or raw pixels. `stride` is bytes per row (`0`
means tightly packed); padding after the last row is optional.

```swift
func scanBatch(encoded: Data, file: URL, gray: Data, width: Int, height: Int,
               bytesPerRow: Int) throws -> [[QrcodeResult]] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    return try [
        detector.detectSync(data: encoded),
        detector.detectSync(fileURL: file),
        detector.detectSync(pixels: gray, format: .gray, width: width,
                            height: height, stride: bytesPerRow)
    ]
}
```

- `resultPoints` are ZXing localization points in image pixels, not outline
  corners. Version 1 has three finder centers: `bottomLeft`, `topLeft`,
  `topRight`. A fourth point on Version 2+ is an optional `alignmentPattern`.
- Each detector serializes requests. `close()` is idempotent and does not wait
  for active detection. New and still-queued requests fail with `.invalidHandle`.
- Task cancellation skips queued work. In-flight native inference finishes
  before the call throws `CancellationError`. Keep files and externally backed
  `Data(bytesNoCopy:...)` valid and unchanged until the call returns.
  `UnsafeRawBufferPointer` input is synchronous only.

#### Structured logging

Use `QrcodeLog` for process-wide events or share a `QrcodeLogger` across
detectors. Both default to `.warn`. Select `.debug` for one summary per
successful decode (including no matches), `.info` for detector creation and
release, or `.verbose` for phase timings.

```swift
import ZZTQRCode

@MainActor
final class Scanner {
    let detector: QrcodeDetector
    private let logger: QrcodeLogger
    private var subscriptions: [QrcodeLogSubscription] = []
    private(set) var lastMessage = ""

    init() throws {
        let camera = try QrcodeLogger(minimumLevel: .debug)
        logger = camera
        detector = try QrcodeDetector(options: .init(logger: camera, propagateToRuntime: true))
        subscriptions = try [
            QrcodeLog.subscribe { event in print(event.operation, event.errorCode) },
            camera.subscribeOnMainActor { [weak self] event in
                self?.lastMessage = event.message
            }
        ]
    }

    func close() {
        subscriptions.forEach { $0.cancel() }
        detector.close()
        logger.close()
    }
}
```

Keep each token alive while listening. `cancel()` and token deallocation stop future delivery,
including queued MainActor events. Direct handlers run synchronously and
can overlap on different threads. Keep them short; never wait for another
thread to remove a sink from inside a callback. Same-thread recursion into
the same destination is suppressed.

Without a custom logger, events go to runtime once. With one, propagation
is off by default. When enabled, the custom logger receives events first;
each destination filters independently. Closing a detector does not close
its logger. Closing a logger silences it without changing propagation or
stopping existing detectors. New detectors reject a closed logger.

`QrcodeLogEvent.error` is independent of severity. A fallback warning can
have no error. `detectorID` and `resultID` are diagnostic IDs, not handles;
Swift-only diagnostics use zero IDs. The SDK omits QR contents, image bytes
and file paths from diagnostics. Task cancellation is not a log event.

#### Photos and camera frames

Pass `UIImage` or `CGImage` directly; no PNG/JPEG encoding is required. Both
`detect` and `detectSync` composite transparency over white. `CGImage` uses
its stored pixels. `UIImage` applies all eight orientations, including mirrors,
and accepts a `CIImage` with a finite, nonempty extent. Keep external image
storage unchanged until detection returns.

```swift
import UIKit
import CoreVideo
import ZZTQRCode

func scanPhoto(_ image: UIImage, using detector: QrcodeDetector) async throws -> [QrcodeResult] {
    try await detector.detect(image: image)
}

func scanBitmap(_ image: CGImage, using detector: QrcodeDetector) throws -> [QrcodeResult] {
    try detector.detectSync(cgImage: image)
}
```

Coordinates start at the top left of the resulting image in **actual pixels**,
not UIKit points. `UIImage.scale` does not change them. `CVPixelBuffer` uses
raw buffer coordinates, without preview rotation or mirroring.

Camera input accepts `32BGRA`, `OneComponent8`, and NV12 (`420f` or `420v`).
For NV12, only the Y plane is used, without range expansion. Other formats
throw `QrcodeError.invalidArgument`. On a dedicated capture queue, either
detect synchronously or take a snapshot **before** returning the frame:

```swift
func scanFrame(_ buffer: CVPixelBuffer, using detector: QrcodeDetector) throws -> [QrcodeResult] {
    try detector.detectSync(pixelBuffer: buffer)
}

func submitFrame(_ buffer: CVPixelBuffer, using detector: QrcodeDetector) throws -> Task<[QrcodeResult], Error> {
    let snapshot = try QrcodePixelSnapshot(copying: buffer)
    return Task { try await detector.detect(snapshot: snapshot) }
}

func scanAsync(_ buffer: CVPixelBuffer, using detector: QrcodeDetector,
               ownership: QrcodePixelBufferOwnership = .borrow) async throws -> [QrcodeResult] {
    try await detector.detect(pixelBuffer: buffer, ownership: ownership)
}
```

- `.borrow` (default) retains the frame for reading on the detector queue.
  Do not modify it until the call returns. Swift passes the locked pixels
  directly to native code. Packed Gray8 and packed NV12 luma need no
  additional grayscale copy.
- `.copy` copies active rows without padding (only Y for NV12) when the async
  method **starts**, before it queues detection. Creating a `Task` does not
  guarantee that copying has happened. For immediate buffer reuse or transfer
  across actors, use `QrcodePixelSnapshot` as shown above.
- Cancelling queued detection releases its captured inputs without waiting
  for earlier requests. Bound outstanding requests to avoid exhausting the
  camera buffer pool or accumulating snapshots.

For continuous capture, retain one `QrcodeFrameProcessor` and submit from
the capture callback instead of creating a `Task` per frame:

```swift
let frames = try QrcodeFrameProcessor(
    detector: detector,
    options: .init(backpressureStrategy: .keepLatest, maxFps: 10),
    onMainActorResult: { result in print(result) }
)
let status = frames.submit(pixelBuffer: buffer)
```

The default `.dropIfBusy` rejects frames while decoding. `.keepLatest`
retains at most one waiting frame, replacing its predecessor. Borrowed
buffers must stay immutable; `ownership: .copy` takes a snapshot during
submission, after admission checks. `frames.stats` reports processed,
dropped, replaced and failed frames. `frames.close()` discards pending
work without closing the detector.

#### Regions of interest

Pass a `QrcodeRegion(x:y:width:height:)` in full-image top-left pixel
coordinates to limit reporting to a rectangle strictly inside the input.
`resultPoints` remain in full-image coordinates. Omitting the region or
passing `nil` decodes the whole image.

```swift
func scanFrameRegion(_ buffer: CVPixelBuffer, using detector: QrcodeDetector,
                     region: QrcodeRegion) async throws -> [QrcodeResult] {
    try await detector.detect(pixelBuffer: buffer, region: region, ownership: .borrow)
}

func scanSnapshotRegion(_ buffer: CVPixelBuffer,
                        region: QrcodeRegion) throws -> Task<[QrcodeResult], Error> {
    let snapshot = try QrcodePixelSnapshot(copying: buffer, region: region)
    return Task {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        return try await detector.detect(snapshot: snapshot)
    }
}
```

Raw pixel overloads accept the same `region:`. Snapshots cropped with
`QrcodePixelSnapshot(copying:region:)` copy only the region and record its
origin, and `ownership: .copy` frame submissions do the same.
`QrcodeFrameProcessor.submit(pixelBuffer:region:ownership:)` and
`submit(pixels:format:width:height:stride:region:)` apply the region per
frame. Invalid regions throw `QrcodeError.invalidArgument`, or return
`.rejectedInvalidArgument` from `submit`.

### NCNN Dependency Configuration

By default, this project uses a Git submodule to integrate `ncnn` and links it statically. This ensures a self-contained library without external dependencies.

*   **Default Behavior**: STATIC linking, git submodule in `core/third_party/ncnn`.
*   **Required Options**: The internal ncnn is compiled with `-DNCNN_SIMPLEOCV=ON` to provide `cv::Mat` implementations without OpenCV.

If you wish to use a system-wide `ncnn` or a shared library:

1.  Modify `core/CMakeLists.txt` to enable `find_package(ncnn)` or change the linking logic.
2.  **Crucial**: Your external `ncnn` **MUST** be compiled with `-DNCNN_SIMPLEOCV=ON`. Otherwise, you will encounter missing symbol errors (e.g., `cv::Mat`). On Windows, also compile external `ncnn` with `-DSTBI_WINDOWS_UTF8` so UTF-8/UTF-16 file paths work across all code pages.

## Architecture

```
┌──────────────────────────────────────────────────┐
│                    Application                   │
├─────────────┬───────────┬───────────┬────────────┤
│   Android   │    iOS    │   Unity   │   Direct   │
│ Kotlin/Java │   Swift   │    C#     │   C/C++    │
│     JNI     │  SwiftPM  │ P/Invoke  │            │
├─────────────┴───────────┴───────────┴────────────┤
│              Core C API (qrcode.h)               │
│          DLL / .so / .dylib / XCFramework        │
├──────────────────────────────────────────────────┤
│  WeChat QRCode Engine (SSD Detector + Zxing)     │
│  ncnn (inference) + simpleocv (image processing) │
│  Models embedded as C arrays (no external files) │
└──────────────────────────────────────────────────┘
```

The project is organized into the following directories:

*   **`core/`**: C++ core library with the public C API, WeChat QRCode engine, and ncnn as a Git submodule.
*   **`android-jni/`**: Android-specific JNI C wrapper that bridges the core library to Java/Kotlin.
*   **`android/`**: Android Gradle project with platform wrappers (`zzt_qrcode_kotlin`, `zzt_qrcode_java`).
    *   **`zzt_qrcode_native/`**: CMake sub-project for native library management (source build or prebuilt import).
*   **`ios/`**: Local `ZZTQRCode` Swift package, XCTest suite, `Distribution/` XCFramework and SDK packaging tools, and `IntegrationTests/ConsumerSmoke/` external consumer.
*   **`tests/`**: Test programs for the core library.
*   **`unity/`**: Unity Package with C# wrappers and native plugin folders.

## Roadmap

*   [x] **Windows**: Tested and supported.
*   [x] **Linux**: Tested and supported.
*   [x] **Android**: Tested and supported.
*   [x] **macOS**: Tested and supported.
*   [x] **iOS**: XCFramework and local Swift package for synchronous and async detection from files, encoded data and raw pixels.
*   [x] **iOS image adapters**: `CGImage`, oriented `UIImage` with `CIImage` fallback, and `CVPixelBuffer` (BGRA, Gray8, NV12 luma; borrow, copy and snapshots).
*   [x] **Swift logging**: Structured events, runtime and per-detector loggers, and MainActor delivery.
*   [x] **iOS Swift SDK packaging**: Build and verify a standalone local `ZZTQRCode/` Swift package with the XCFramework, third-party notices and `PrivacyInfo.xcprivacy`.

## Acknowledgements

This project stands on the shoulders of giants:

*   **[Tencent/ncnn](https://github.com/Tencent/ncnn)**: For the high-performance neural network inference framework.
*   **[OpenCV WeChat QRCode](https://github.com/opencv/opencv_contrib/tree/master/modules/wechat_qrcode)**: For the original WeChat QRCode algorithm and models.
*   **[EdVince/QRCode-NCNN](https://github.com/EdVince/QRCode-NCNN)**: This project was inspired by `QRCode-NCNN`. While `QRCode-NCNN` replaced the DNN inference backend with ncnn, this project goes a step further by using ncnn's `simpleocv` to completely remove the OpenCV dependency, resulting in a more streamlined library.

## License

[Apache License 2.0](LICENSE)
