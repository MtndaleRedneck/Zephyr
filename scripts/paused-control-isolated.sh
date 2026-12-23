#!/usr/bin/env bash
# Isolated one-test diagnostic. Raw streams stay on the runner under $RAW (never uploaded).
# Only paused-control-out/categories.txt (fixed-field verdict written by the validator) is uploaded.
set -uo pipefail
PKG=com.zephyr.remote.debug
TESTPKG=com.zephyr.remote.debug.test
RUNNER=androidx.test.runner.AndroidJUnitRunner
SEL=com.zephyr.remote.PausedShadeAccessibilityControlTest#samePausedLeaseAccessibilityDismissControl
OUT=paused-control-out
RAW=$(mktemp -d)
mkdir -p "$OUT"
rm -f "$OUT/categories.txt"
fail() { echo "VERDICT=INCOMPLETE:$1" > "$OUT/categories.txt"; echo "isolated run invalid: $1"; exit 1; }
adb install -r android/build/outputs/apk/debug/app-debug.apk || fail INSTALL_APP
adb install -r android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || fail INSTALL_TEST
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || fail GRANT
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
adb shell input keyevent KEYCODE_HOME
adb logcat -b all -c || fail LOGCAT_CLEAR
T0=$(adb shell date +%s.%N | tr -d '\r') || fail CLOCK
timeout 300 adb shell am instrument -w -e class "$SEL" -e paused_accessibility_control isolated_api34 -e listener com.bingemote.StubVlcTransportListener "$TESTPKG/$RUNNER" > "$RAW/instrument.out" 2> "$RAW/instrument.err"
IST=$?
T1=$(adb shell date +%s.%N | tr -d '\r') || fail CLOCK
timeout 20 adb logcat -b main -d -v epoch -v threadtime -s PausedShadeControl:I > "$RAW/main.txt" 2> "$RAW/main.err"; MST=$?
timeout 20 adb logcat -b events -d -v epoch > "$RAW/events.txt" 2> "$RAW/events.err"; EST=$?
python3 scripts/paused-control-validate.py --raw "$RAW" --out "$OUT/categories.txt" --pkg "$PKG" \
  --t0 "$T0" --t1 "$T1" --instrument-status "$IST" --main-status "$MST" --events-status "$EST"
VST=$?
rm -rf "$RAW"
exit $VST
