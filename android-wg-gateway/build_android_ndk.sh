#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
JNILIBS_DIR="${ROOT_DIR}/app/src/main/jniLibs"

GO_BIN="${GO_BIN:-/usr/local/go/bin/go}"
if ! command -v "${GO_BIN}" >/dev/null 2>&1; then
  GO_BIN="$(command -v go)"
fi

NDK_ROOT="${ANDROID_NDK_ROOT:-${ANDROID_SDK_ROOT:-/opt/android/sdk}/ndk/28.2.13676358}"
TOOLCHAIN="${NDK_ROOT}/toolchains/llvm/prebuilt/linux-x86_64/bin"

if [[ ! -d "${TOOLCHAIN}" ]]; then
  echo "Android NDK toolchain not found at ${TOOLCHAIN}" >&2
  exit 1
fi

cd "${SCRIPT_DIR}"
"${GO_BIN}" mod tidy

build_abi() {
  local abi="$1"
  local goarch="$2"
  local goarm="$3"
  local cc="$4"

  echo "==> Building libnexlink_wg.so for ${abi} (GOARCH=${goarch})..."
  mkdir -p "${JNILIBS_DIR}/${abi}"
  env \
    GOOS=android \
    GOARCH="${goarch}" \
    GOARM="${goarm}" \
    CGO_ENABLED=1 \
    CC="${TOOLCHAIN}/${cc}" \
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
    "${GO_BIN}" build -buildmode=c-shared -trimpath -ldflags="-s -w" \
      -o "${JNILIBS_DIR}/${abi}/libnexlink_wg.so" .
  rm -f "${JNILIBS_DIR}/${abi}/libnexlink_wg.h"
}

build_abi "arm64-v8a"   "arm64" ""  "aarch64-linux-android24-clang"
build_abi "armeabi-v7a" "arm"   "7" "armv7a-linux-androideabi24-clang"
build_abi "x86_64"      "amd64" ""  "x86_64-linux-android24-clang"
build_abi "x86"         "386"   ""  "i686-linux-android24-clang"

echo "Built native libraries:"
ls -lh "${JNILIBS_DIR}"/*/libnexlink_wg.so
