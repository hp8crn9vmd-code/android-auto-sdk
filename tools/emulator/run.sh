#!/usr/bin/env bash
# Installs the example app on a running emulator and tests it from this computer. Needs adb and ffmpeg.
# Build first: ./gradlew :emulator:installDist :example:assembleDebug
# EXAMPLE_VARIANT=release tests the R8-minified build (:example:assembleRelease).
set -euo pipefail
cd "$(dirname "$0")/../.."
variant=${EXAMPLE_VARIANT:-debug}
adb wait-for-device
adb uninstall auto.phone.example > /dev/null 2>&1 || true
adb install "example/build/outputs/apk/$variant/example-$variant.apk"
echo "Example app: $variant build"
status=0
timeout 1200s tools/emulator/build/install/emulator/bin/emulator || status=$?
if (( status )); then
    echo "Emulator test FAILED; app log:"
    adb logcat -d -v time | grep -E 'AutoExample|AndroidRuntime' | tail -100 || true
    echo "System log:"
    adb logcat -d -v time | grep -E 'ACodec|MediaCodec|CCodec|OMXNode|AudioPolicy|AudioRecord|MediaProjection|VirtualDisplay|OpenGLRenderer|libEGL|EGL_emulation.*error|BufferQueue' | tail -80 || true
fi
exit "$status"
