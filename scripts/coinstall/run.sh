#!/usr/bin/env bash
set -euo pipefail
binge_dir=${1:?BingeMote checkout required}
artifacts="$PWD/coinstall-results"
mkdir -p "$artifacts"
binge=com.bingemote
zephyr=com.zephyr.remote.debug
phase_file=$(mktemp)
host_pid= binge_pid= zephyr_pid=
cleanup() {
  local rc=$?
  adb logcat -d -t 500 -s AndroidRuntime TestRunner > "$artifacts/logcat.txt" || true
  adb reverse --remove tcp:47891 || true
  for pid in "$host_pid" "$binge_pid" "$zephyr_pid"; do
    if [[ -n "$pid" ]]; then kill "$pid" 2>&1 || true; fi
  done
  rm -f "$phase_file" "$phase_file.next"
  exit "$rc"
}
trap cleanup EXIT
for p in "$binge_dir/app/build/outputs/apk/debug/app-debug.apk" \
         "$binge_dir/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" \
         android/build/outputs/apk/debug/app-debug.apk \
         android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk; do
  adb install -r "$p"
done
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell input keyevent KEYCODE_HOME
adb shell pm list instrumentation | tee "$artifacts/instrumentation.txt"
for pkg in "$binge" "$zephyr"; do
  adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
  adb shell "run-as $pkg mkdir -p files/shared-pc-proof"
done
adb reverse tcp:47891 tcp:47891
printf '1\n' > "$phase_file"
asset_dir=android/src/androidTest/assets
python3 scripts/coinstall/shared_pc.py "$phase_file" "$asset_dir/fakehelper-test.crt" "$asset_dir/fakehelper-test.key" > "$artifacts/endpoint.txt" 2>&1 &
host_pid=$!
for _ in {1..30}; do
  if grep -qx READY "$artifacts/endpoint.txt"; then break; fi
  kill -0 "$host_pid"
  sleep 1
done
grep -qx READY "$artifacts/endpoint.txt"
runner=androidx.test.runner.AndroidJUnitRunner
class=com.bingemote.SharedPcNotificationProof
adb shell am instrument -w -r -e class "$class" -e role binge "$binge.test/$runner" > "$artifacts/binge.txt" 2>&1 &
binge_pid=$!
adb shell am instrument -w -r -e class "$class" -e role zephyr "$zephyr.test/$runner" > "$artifacts/zephyr.txt" 2>&1 &
zephyr_pid=$!
advance() {
  local phase=$1 pkg
  printf '%s\n' "$phase" > "$phase_file.next"
  mv "$phase_file.next" "$phase_file"
  for pkg in "$binge" "$zephyr"; do
    adb shell "run-as $pkg sh -c 'echo $phase > files/shared-pc-proof/temp && mv files/shared-pc-proof/temp files/shared-pc-proof/phase'"
  done
}
for phase in 1 2 3; do
  advance "$phase"
  ready=0
  for _ in {1..55}; do
    kill -0 "$binge_pid" "$zephyr_pid"
    if [[ $(adb shell "run-as $binge cat files/shared-pc-proof/binge-$phase" 2>&1) == verified &&
          $(adb shell "run-as $zephyr cat files/shared-pc-proof/zephyr-$phase" 2>&1) == verified ]]; then
      ready=1
      break
    fi
    sleep 1
  done
  [[ $ready == 1 ]]
  ready=0
  for _ in {1..16}; do
    kill -0 "$binge_pid" "$zephyr_pid"
    if ! adb shell dumpsys window | grep -E 'mCurrentFocus=.*NotificationShade' > "$artifacts/shade-focus-$phase.txt"; then
      adb shell cmd statusbar expand-notifications
      sleep 0.5
      continue
    fi
    adb shell dumpsys notification > "$artifacts/notification-$phase.txt"
    if python3 scripts/coinstall/require_system_rows.py "$phase" "$artifacts/notification-$phase.txt"; then
      adb exec-out screencap -p > "$artifacts/shade-$phase.png"
      adb shell dumpsys notification > "$artifacts/notification-after-$phase.txt"
      if adb shell dumpsys window | grep -E 'mCurrentFocus=.*NotificationShade' > "$artifacts/shade-after-$phase.txt" &&
         python3 scripts/coinstall/require_system_rows.py "$phase" "$artifacts/notification-after-$phase.txt"; then
        ready=1
        break
      fi
    fi
    sleep 0.5
  done
  [[ $ready == 1 ]]
  for role in binge zephyr; do
    grep -Fx "$phase $role status.json" "$artifacts/endpoint.txt"
    if [[ $phase != 3 ]]; then grep -Fx "$phase $role playlist.json" "$artifacts/endpoint.txt"; fi
  done
  printf 'Both apps verified in phase %s\n' "$phase" | tee -a "$artifacts/summary.txt"
done
advance 4
wait "$binge_pid"
wait "$zephyr_pid"
binge_pid= zephyr_pid=
for role in binge zephyr; do
  cat "$artifacts/$role.txt"
  grep -Eq '^[[:space:]]*OK \(1 test\)[[:space:]]*$' "$artifacts/$role.txt"
  ! grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' "$artifacts/$role.txt"
done
