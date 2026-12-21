#!/usr/bin/env bash
set -euo pipefail
mkdir -p evidence
adb install subject/android/build/outputs/apk/debug/app-debug.apk
adb install subject/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
pkg=com.zephyr.remote.debug
failed=0
for mode in motion accessibility; do
  adb shell pm clear "$pkg" | grep -F Success
  adb logcat -c
  adb logcat -b events -c
  adb shell am instrument -w -r -e swipeDiagnostic "$mode" -e class com.zephyr.remote.PausedBaselineComparisonTest "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "evidence/$mode-instrumentation.txt" || failed=1
  adb logcat -d -s PausedCompare:I > "evidence/$mode-probe.txt"
  adb logcat -b events -d -s notification_canceled | grep -F "$pkg" > "evidence/$mode-cancellations.txt" || true
  if [ "$mode" = motion ]; then
    for row in paused stock ordinary; do
      for phase in before mid after; do
        name="$row-$phase.jpg"
        if adb shell "run-as $pkg test -f files/swipe-discriminator/$name"; then
          adb exec-out run-as "$pkg" cat "files/swipe-discriminator/$name" > "evidence/$name"
        fi
      done
    done
  fi
  grep -F 'OK (1 test)' "evidence/$mode-instrumentation.txt" || failed=1
  grep -F 'ordinary-finish' "evidence/$mode-probe.txt" || failed=1
done
exit "$failed"
