#!/bin/bash
# Build UniCam and install it on the phone over USB or wireless debugging.
#   ./load.sh                       build + install on the connected phone
#   ./load.sh connect 41234         first connect to the port shown on the Wireless debugging screen
#   ./load.sh pair 37087            pair this Mac once (asks for the 6-digit code)
#   ./load.sh log                   follow the app's log
set -euo pipefail
cd "$(dirname "$0")"
PHONE="${PHONE:-pixel-10-pro-fold}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"

case "${1:-}" in
    pair) exec adb pair "$PHONE:${2:?Give the port from the pairing dialog}" ;;
    log) exec adb logcat -v color -s UniCam.Camera UniCam.Audio UniCam.Recorder UniCam.Thermal UniCam.Usb UniCam.Compositor AndroidRuntime ;;
    connect) adb connect "$PHONE:${2:?Give the port from the Wireless debugging screen}" ;;
    "") ;;
    *) sed -n '2,6p' "$0"; exit 1 ;;
esac

if ! adb get-state >/dev/null 2>&1; then
    echo "No single phone is connected. Turn on Wireless debugging and run: ./load.sh connect <port>" >&2
    adb devices >&2
    exit 1
fi
./gradlew --console=plain -q assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.github.fughilli.unicam.debug/dev.unicam.MainActivity
