#!/usr/bin/env bash
set -euo pipefail
out="$PWD/swipe-proof-results"
mkdir -p "$out"
pkg=com.zephyr.remote.debug
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
clazz=com.zephyr.remote.StreamControlsCardTest
collect() {
  local st=$? name
  adb logcat -d -s SwipeProof TestRunner ActivityTaskManager > "$out/trace.txt" || true
  adb logcat -b events -d -s notification_visibility notification_canceled notification_clicked > "$out/system-events.txt" || true
  for name in retained leased unanswered; do
    for f in "$name.png" "$name.xml" "$name-focus.txt"; do
      if adb shell "run-as $pkg test -f files/swipe-proof/$f"; then
        adb exec-out run-as "$pkg" cat "files/swipe-proof/$f" > "$out/$f" || true
      fi
    done
  done
  exit "$st"
}
trap collect EXIT
adb install -r android/build/outputs/apk/debug/app-debug.apk
adb install -r android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
failed=0
for method in playingSharedControlsStayOrReturnAfterPhysicalSwipe unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls aSwipedSharedCardRestoresOnlyTheStreamStopWhenPaused exactSharedClearRetiresTheLeaseBeforeAnyLaterNegative; do
  if ! adb shell am instrument -w -r -e class "$clazz#$method" "$runner" | tee "$out/$method.txt"; then failed=1; fi
  grep -Eq '^[[:space:]]*OK \(1 test\)[[:space:]]*$' "$out/$method.txt" || failed=1
done
exit "$failed"
