#!/usr/bin/env bash
# Cross-compile the frost-core UniFFI cdylib for Android ABIs into jniLibs.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_SDK_ROOT"/ndk/* | head -1)}"
echo "NDK: $ANDROID_NDK_HOME"
ABIS="${ABIS:-x86_64}"
cd "$HERE/../frost-core"
cargo ndk -t "$ABIS" -o "$HERE/app/src/main/jniLibs" build --release --features wallet
ls -la "$HERE"/app/src/main/jniLibs/*/
