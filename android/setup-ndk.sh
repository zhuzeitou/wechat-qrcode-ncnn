#!/usr/bin/env bash
set -euo pipefail

version=$(sed -n 's/\r$//; s/^zztNdkVersion=//p' "$(dirname "$0")/gradle.properties")
ndk_home="$ANDROID_HOME/ndk/${version:?Missing zztNdkVersion in gradle.properties}"
if [[ ! -f "$ndk_home/build/cmake/android.toolchain.cmake" ]]; then
    "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;$version"
fi

echo "ANDROID_NDK_VERSION=$version" >> "$GITHUB_ENV"
echo "ANDROID_NDK_HOME=$ndk_home" >> "$GITHUB_ENV"
