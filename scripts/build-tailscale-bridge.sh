#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd -P)"
bridge_dir="${repo_root}/tailscaleBridge"
platform="${1:-}"

if [[ -z "${platform}" ]]; then
  echo "Usage: $0 <windows|macos|linux|android|ios> [arch]" >&2
  exit 1
fi

cd "${bridge_dir}"
export GOWORK=off

echo "Resolving Go dependencies for tailscaleBridge..."
go mod tidy

case "${platform}" in
  windows)
    arch="${2:-amd64}"
    out="${repo_root}/composeApp/src/desktopMain/native/windows/tailscale/nuvio-tsbridge.exe"
    mkdir -p "$(dirname "${out}")"
    # Keep Go symbol/DWARF info on Windows (omit -s -w) to reduce Windows Defender heuristic false positives.
    GOOS=windows GOARCH="${arch}" CGO_ENABLED=0 go build -trimpath -ldflags="-H windowsgui" -o "${out}" ./cmd/nuvio-tsbridge
    ls -lh "${out}"
    ;;

  macos)
    arch="${2:-$(uname -m)}"
    case "${arch}" in
      arm64|aarch64) goarch="arm64" ;;
      x86_64|amd64) goarch="amd64" ;;
      *) echo "Unsupported macOS arch: ${arch}" >&2; exit 1 ;;
    esac
    out="${repo_root}/composeApp/src/desktopMain/native/macos/tailscale/nuvio-tsbridge"
    mkdir -p "$(dirname "${out}")"
    GOOS=darwin GOARCH="${goarch}" CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o "${out}" ./cmd/nuvio-tsbridge
    chmod +x "${out}"
    ls -lh "${out}"
    ;;

  linux)
    arch="${2:-$(uname -m)}"
    case "${arch}" in
      arm64|aarch64) goarch="arm64" ;;
      x86_64|amd64) goarch="amd64" ;;
      *) echo "Unsupported Linux arch: ${arch}" >&2; exit 1 ;;
    esac
    out="${repo_root}/composeApp/src/desktopMain/native/linux/tailscale/nuvio-tsbridge"
    mkdir -p "$(dirname "${out}")"
    GOOS=linux GOARCH="${goarch}" CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o "${out}" ./cmd/nuvio-tsbridge
    chmod +x "${out}"
    ls -lh "${out}"
    ;;

  android)
    ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
    if [[ -z "${ndk}" ]] && [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
      ndk="$(find "${ANDROID_HOME}/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -n 1)"
    fi
    if [[ -z "${ndk}" || ! -d "${ndk}" ]]; then
      echo "ANDROID_NDK_HOME (or ANDROID_HOME/ndk) is required to build Android Tailscale bridge." >&2
      exit 1
    fi
    host_tag="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
    case "${host_tag}" in
      darwin-arm64) prebuilt="${ndk}/toolchains/llvm/prebuilt/darwin-x86_64/bin"
        [[ -d "${ndk}/toolchains/llvm/prebuilt/darwin-arm64/bin" ]] && prebuilt="${ndk}/toolchains/llvm/prebuilt/darwin-arm64/bin" ;;
      darwin-x86_64) prebuilt="${ndk}/toolchains/llvm/prebuilt/darwin-x86_64/bin" ;;
      linux-*) prebuilt="${ndk}/toolchains/llvm/prebuilt/linux-x86_64/bin" ;;
      *) echo "Unsupported NDK host: ${host_tag}" >&2; exit 1 ;;
    esac

    build_android_abi() {
      local abi="$1" goarch="$2" goarm="$3" cc_bin="$4"
      local out_dir="${repo_root}/composeApp/src/full/jniLibs/${abi}"
      mkdir -p "${out_dir}"
      local out_so="${out_dir}/libnuvio_tsbridge.so"
      echo "Building Android ${abi} -> ${out_so}"
      CC="${cc_bin}" \
      GOOS=android \
      GOARCH="${goarch}" \
      GOARM="${goarm}" \
      CGO_ENABLED=1 \
      CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
      go build -trimpath -ldflags="-s -w" -buildmode=c-shared -o "${out_so}" ./cbridge
      rm -f "${out_dir}/libnuvio_tsbridge.h"
      ls -lh "${out_so}"
    }

    build_android_abi "arm64-v8a" "arm64" "" "${prebuilt}/aarch64-linux-android24-clang"
    build_android_abi "armeabi-v7a" "arm" "7" "${prebuilt}/armv7a-linux-androideabi24-clang"
    build_android_abi "x86_64" "amd64" "" "${prebuilt}/x86_64-linux-android24-clang"
    build_android_abi "x86" "386" "" "${prebuilt}/i686-linux-android24-clang"
    ;;

  ios)
    sdk_path="$(xcrun --sdk iphoneos --show-sdk-path)"
    cc_path="$(xcrun --sdk iphoneos --find clang)"
    out_dir="${bridge_dir}/build/ios/ios-arm64"
    mkdir -p "${out_dir}"
    echo "Building iOS arm64 static library -> ${out_dir}/libnuvio_tsbridge.a"
    CC="${cc_path}" \
    CGO_CFLAGS="-isysroot ${sdk_path} -miphoneos-version-min=16.1" \
    CGO_LDFLAGS="-isysroot ${sdk_path} -miphoneos-version-min=16.1" \
    GOOS=ios \
    GOARCH=arm64 \
    CGO_ENABLED=1 \
    go build -tags ios -trimpath -ldflags="-s -w" -buildmode=c-archive -o "${out_dir}/libnuvio_tsbridge.a" ./cbridge
    ls -lh "${out_dir}/libnuvio_tsbridge.a"
    ;;

  *)
    echo "Unknown platform: ${platform}" >&2
    exit 1
    ;;
esac
