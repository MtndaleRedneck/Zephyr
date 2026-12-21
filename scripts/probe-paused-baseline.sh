#!/usr/bin/env bash
set -euo pipefail
mkdir -p evidence
adb install subject/android/build/outputs/apk/debug/app-debug.apk
adb install subject/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
adb logcat -c
adb logcat -b events -c
adb shell am instrument -w -r -e class com.zephyr.remote.PausedBaselineComparisonTest com.zephyr.remote.debug.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/instrumentation.txt
adb logcat -d -s PausedCompare:I > evidence/probe.txt
adb logcat -b events -d -s notification_canceled | grep -F com.zephyr.remote > evidence/cancellations.txt || true
grep -F 'OK (1 test)' evidence/instrumentation.txt
grep -F 'observed firstAbsentMs=' evidence/probe.txt
