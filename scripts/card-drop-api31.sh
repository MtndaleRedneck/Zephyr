#!/usr/bin/env bash
# Focused API-31 (minSdk) run of the serving-card drop/repost test. API 31 is the
# Android 12 line, where the background foreground-service launch restriction
# landed, so the controls-stop -> minimal-card-returns transition must be proven
# there as well as on the API-34 target run.
set -uo pipefail
PKG=com.zephyr.remote.debug
TESTPKG=com.zephyr.remote.debug.test
RUNNER=androidx.test.runner.AndroidJUnitRunner
mkdir -p instrument-results-api31
adb install -r android/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
adb shell am instrument -w -r -e class com.zephyr.remote.StreamServiceCardDropTest $TESTPKG/$RUNNER | tee instrument-results-api31/tests.txt || true
awk '/INSTRUMENTATION_STATUS: class=/{c=$0; sub(/.*class=/,"",c)} /INSTRUMENTATION_STATUS: test=/{t=$0; sub(/.*test=/,"",t)} /INSTRUMENTATION_STATUS_CODE: /{k=$0; sub(/.*CODE: /,"",k); print c "#" t " " k}' instrument-results-api31/tests.txt | tee instrument-results-api31/test-results.txt
grep -q "StreamServiceCardDropTest#cardDropsWhenControlsComeUpAndStreamKeepsServing 0" instrument-results-api31/test-results.txt || { echo "FAIL: the API-31 card-drop test did not pass"; exit 1; }
