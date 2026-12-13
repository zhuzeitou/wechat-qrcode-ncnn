#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: package-xcframework.sh \
  --os64-framework <path> \
  --sim-arm64-framework <path> \
  --sim-x86-64-framework <path> \
  --xcframework-dir <dir> \
  --archive-dir <dir> \
  --expected-version <version> \
  --expected-build <build> \
  [--expected-min-os <version>] \
  [--github-output <path>]
EOF
}


os64_framework=""
sim_arm64_framework=""
sim_x86_64_framework=""
xcframework_dir=""
archive_dir=""
expected_version=""
expected_build=""
expected_min_os="13.0"
github_output=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --os64-framework) os64_framework="${2:?}" ;;
    --sim-arm64-framework) sim_arm64_framework="${2:?}" ;;
    --sim-x86-64-framework) sim_x86_64_framework="${2:?}" ;;
    --xcframework-dir) xcframework_dir="${2:?}" ;;
    --archive-dir) archive_dir="${2:?}" ;;
    --expected-version) expected_version="${2:?}" ;;
    --expected-build) expected_build="${2:?}" ;;
    --expected-min-os) expected_min_os="${2:?}" ;;
    --github-output) github_output="${2:?}" ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift 2
done

for var_name in \
  os64_framework \
  sim_arm64_framework \
  sim_x86_64_framework \
  xcframework_dir \
  archive_dir \
  expected_version \
  expected_build; do
  if [ -z "${!var_name}" ]; then
    echo "Missing required option for $var_name" >&2
    usage >&2
    exit 2
  fi
done

mkdir -p "$xcframework_dir" "$archive_dir"
xcframework_path="$xcframework_dir/zzt_qrcode.xcframework"
zip_path="$archive_dir/zzt_qrcode.xcframework.zip"
checksum_path="$zip_path.sha256"
if [[ -e "$xcframework_path" || -e "$zip_path" || -e "$checksum_path" ]]; then
  echo "Use fresh output directories; refusing to overwrite existing artifacts" >&2
  exit 1
fi
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
inspect_py="$script_dir/framework_inspect.py"

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/package-xcframework.XXXXXX")"
trap 'rm -rf "$tmp_dir"' EXIT
versions=(--expected-version "$expected_version" --expected-build "$expected_build" --expected-min-os "$expected_min_os")

check_binary_metadata() {
  local binary_path="$1"
  local expected_archs="$2"

  local install_names
  install_names="$(otool -D "$binary_path" | sed '/:$/d' | sort -u)"
  if [ "$install_names" != "@rpath/zzt_qrcode.framework/zzt_qrcode" ]; then
    echo "Unexpected install name for $binary_path: $install_names" >&2
    exit 1
  fi

  local actual_archs
  actual_archs="$(lipo -archs "$binary_path" | tr ' ' '\n' | sed '/^$/d' | sort | paste -sd ' ' -)"
  if [ "$actual_archs" != "$expected_archs" ]; then
    echo "Unexpected architectures for $binary_path: '$actual_archs' (expected '$expected_archs')" >&2
    exit 1
  fi
}

validate_slice() {
  local binary="$1/zzt_qrcode"
  python3 "$inspect_py" check-framework "$1" "${versions[@]}" --expected-platform "$2"
  check_binary_metadata "$binary" "$3"
  otool -l "$binary" | python3 "$inspect_py" check-otool \
    --expected-platform "$2" --arch "$3" --expected-min-os "$expected_min_os"
  # The bundled privacy manifest declares no required-reason APIs.
  nm -g -u -j "$binary" | python3 "$inspect_py" check-symbols
}

validate_slice "$os64_framework" iPhoneOS arm64
validate_slice "$sim_arm64_framework" iPhoneSimulator arm64
validate_slice "$sim_x86_64_framework" iPhoneSimulator x86_64

universal_fw="$tmp_dir/zzt_qrcode.framework"
cp -R "$sim_arm64_framework" "$universal_fw"
lipo -create "$sim_x86_64_framework/zzt_qrcode" "$sim_arm64_framework/zzt_qrcode" \
  -output "$universal_fw/zzt_qrcode"
chmod 755 "$universal_fw/zzt_qrcode"

check_binary_metadata "$universal_fw/zzt_qrcode" "arm64 x86_64"

xcodebuild -create-xcframework \
  -framework "$os64_framework" \
  -framework "$universal_fw" \
  -output "$xcframework_path"

# Actions' artifact transport resets binary permissions to 0644.
chmod 755 "$xcframework_path"/*/zzt_qrcode.framework/zzt_qrcode
python3 "$inspect_py" check-xcframework "$xcframework_path" "${versions[@]}"

ditto -c -k --norsrc --noextattr --noqtn --keepParent "$xcframework_path" "$zip_path"

swift_checksum="$(swift package compute-checksum "$zip_path")"
shasum_checksum="$(shasum -a 256 "$zip_path" | awk '{print $1}')"

if ! [[ "$swift_checksum" =~ ^[0-9a-f]{64}$ ]]; then
  echo "Invalid SwiftPM checksum: $swift_checksum" >&2
  exit 1
fi
if [ "$swift_checksum" != "$shasum_checksum" ]; then
  echo "Checksum mismatch: swift='$swift_checksum' shasum='$shasum_checksum'" >&2
  exit 1
fi

printf '%s  zzt_qrcode.xcframework.zip\n' "$swift_checksum" > "$checksum_path"
(cd "$archive_dir" && shasum -a 256 -c "zzt_qrcode.xcframework.zip.sha256")

python3 "$inspect_py" check-zip "$zip_path" "${versions[@]}"

extract_dir="$tmp_dir/extract"
mkdir -p "$extract_dir"
ditto -x -k "$zip_path" "$extract_dir"
if [ ! -f "$extract_dir/zzt_qrcode.xcframework/Info.plist" ]; then
  echo "Extracted archive missing zzt_qrcode.xcframework/Info.plist at root" >&2
  exit 1
fi

if [ -n "$github_output" ]; then
  printf 'xcframework_checksum=%s\n' "$swift_checksum" >> "$github_output"
fi
