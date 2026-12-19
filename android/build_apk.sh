#!/usr/bin/env bash
# Build the debug APK with the local JDK17 + Gradle 8.7 (no system installs).
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/Android/jdk17}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
export GRADLE="$HOME/Android/gradle/gradle-8.7/bin/gradle"
"$GRADLE" --no-daemon -p . assembleDebug
