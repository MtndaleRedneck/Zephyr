#!/usr/bin/env bash
# Isolated one-test diagnostic. Raw streams stay on the runner under $RAW (never uploaded).
# Only paused-control-out/categories.txt (fixed-field verdict written by the validator) is uploaded.
set -uo pipefail
PKG=com.zephyr.remote.debug
TESTPKG=com.zephyr.remote.debug.test
RUNNER=androidx.test.runner.AndroidJUnitRunner
SEL=com.zephyr.remote.PausedShadeAccessibilityControlTest#samePausedLeaseAccessibilityDismissControl
OUT=paused-control-out
RAW=$(mktemp -d) || { echo "isolated run invalid: mktemp"; exit 1; }
[ -d "$RAW" ] || { echo "isolated run invalid: raw dir"; exit 1; }
mkdir -p "$OUT" || { echo "isolated run invalid: mkdir"; exit 1; }
[ -d "$OUT" ] || { echo "isolated run invalid: out dir"; exit 1; }
rm -f "$OUT/categories.txt" || { echo "isolated run invalid: stale verdict"; exit 1; }
[ ! -e "$OUT/categories.txt" ] || { echo "isolated run invalid: stale verdict remains"; exit 1; }
fail() { echo "VERDICT=INCOMPLETE:$1" > "$OUT/categories.txt"; echo "isolated run invalid: $1"; exit 1; }
adb install -r android/build/outputs/apk/debug/app-debug.apk || fail INSTALL_APP
adb install -r android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || fail INSTALL_TEST
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || fail GRANT
adb shell settings put global hide_error_dialogs 1 || fail SETTINGS
adb shell settings get global hide_error_dialogs | tr -d '\r' | grep -qx 1 || fail SETTINGS_READBACK
adb shell wm size 1080x2310 || fail WM_SIZE
adb shell wm density 480 || fail WM_DENSITY
adb shell wm size | tr -d '\r' | grep -qx 'Override size: 1080x2310' || fail WM_SIZE_READBACK
adb shell wm density | tr -d '\r' | grep -qx 'Override density: 480' || fail WM_DENSITY_READBACK
adb shell input keyevent KEYCODE_HOME || fail HOME
adb logcat -b all -c || fail LOGCAT_CLEAR
T0=$(adb shell date +%s.%N | tr -d '\r') || fail CLOCK
[ -n "$T0" ] || fail CLOCK
# Device-side exit status is recorded in-band; the host pipe status alone is not trusted.
timeout 300 adb shell -n -T "am instrument -w -e class $SEL -e paused_accessibility_control isolated_api34 -e listener com.bingemote.StubVlcTransportListener $TESTPKG/$RUNNER; echo INSTRUMENT_EXIT=\$?" > "$RAW/instrument.out" 2> "$RAW/instrument.err"
IST=$?
T1=$(adb shell date +%s.%N | tr -d '\r') || fail CLOCK
# Android 14 on-device formatter, pinned. Same remote receipt discipline as the Binge native window helper.
dump() { # buffer tags...
  b=$1; shift
  timeout 20 adb shell -n -T "export ANDROID_LOG_TAGS= ANDROID_PRINTF_LOG=threadtime; if logcat -b $b -d -v threadtime -v epoch -v usec $* '*:S'; then printf '%s\n' 'PausedControl remote=$b:OK'; else exit \$?; fi" > "$RAW/$b.txt" 2> "$RAW/$b.err"
  echo $?
}
MST=$(dump main PausedShadeControl:I)
EST=$(dump events notification_canceled:I)
python3 scripts/paused-control-validate.py --raw "$RAW" --out "$OUT/categories.txt" --pkg "$PKG" \
  --t0 "$T0" --t1 "$T1" --instrument-status "$IST" --main-status "$MST" --events-status "$EST"
VST=$?
rm -rf "$RAW"
exit $VST
