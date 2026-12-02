#!/usr/bin/env bash
# Builds the Rust SIP/RTP core for the Android ABIs shipped in the APK.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  if [[ -n "${ANDROID_NDK_ROOT:-}" ]]; then
    export ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
  elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk/27.0.12077973" ]]; then
    export ANDROID_NDK_HOME="${ANDROID_SDK_ROOT}/ndk/27.0.12077973"
  else
    echo "ANDROID_NDK_HOME is not set" >&2
    exit 1
  fi
fi

cd "$HERE/sip-core"
cargo ndk -t arm64-v8a -t armeabi-v7a -p 26 -o "$ROOT/app/src/main/jniLibs" build --release
