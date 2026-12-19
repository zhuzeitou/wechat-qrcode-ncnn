#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

aar=${1:?Usage: verify-aar.sh <release.aar>}
entries=$(unzip -Z1 "$aar")
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

verify_abi() {
    local abi=$1 machine=$2 lib entry header dynamic
    for lib in libzzt_qrcode.so libzzt_qrcode_jni.so; do
        entry="jni/$abi/$lib"
        if [[ $(grep -Fxc "$entry" <<< "$entries") != 1 ]]; then
            echo "$aar: expected exactly one $entry" >&2
            return 1
        fi
        unzip -p "$aar" "$entry" > "$tmp/$lib"
        header=$(readelf -h "$tmp/$lib")
        if ! grep -Eq '^ *Type: +DYN ' <<< "$header" || ! grep -Eq "^ *Machine: +$machine$" <<< "$header"; then
            echo "$aar: $entry is not a shared object for $abi" >&2
            return 1
        fi
    done
    dynamic=$(readelf -d "$tmp/libzzt_qrcode_jni.so")
    if ! grep -Eq '\(NEEDED\).*\[libzzt_qrcode\.so\]$' <<< "$dynamic"; then
        echo "$aar: $abi JNI library does not depend on libzzt_qrcode.so" >&2
        return 1
    fi
}

verify_abi arm64-v8a AArch64
verify_abi armeabi-v7a ARM
verify_abi x86 'Intel 80386'
verify_abi x86_64 'Advanced Micro Devices X86-64'
echo "Verified Core and JNI for all four ABIs in $aar"
