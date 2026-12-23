#!/usr/bin/env bash
# Scoped named proof for an intentionally separate, production-flag debug build.
# Build both APKs with -PhostedShadeProduction=true, then invoke on the stock API 34 runner.
set -euo pipefail
umask 077
capture=$(mktemp "${RUNNER_TEMP:-/tmp}/zephyr-hosted.XXXXXXXX")
trap 'rm -f -- "$capture"' EXIT
fail() { printf '%s\n' 'ZE_HOSTED_PRODUCTION_GATE result=FAIL'; exit 1; }
app=android/build/outputs/apk/debug/app-debug.apk
test=android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
class=com.zephyr.remote.HostedNativeProductionDismissalTest
method=nativeWireIdentityAndSystemUiDismissalReachProductionWriter
runner=com.zephyr.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
{
  adb install -r "$app" && adb install -r "$test"
} > "$capture" 2>&1 || fail
# Use a fresh raw status stream for this exact test, never upload it or print it.
if ! timeout 160 adb shell -n -T am instrument -w -r -e class "${class}#${method}" \
    -e hosted_production_dismissal isolated_api34 "$runner" > "$capture" 2>&1; then
  fail
fi
if ! python3 - "$capture" "$class" "$method" <<'B4RP'
import re
import sys
from pathlib import Path
path, name, method = sys.argv[1:]
source = Path(path)
if source.stat().st_size > 512 * 1024:
    raise SystemExit(1)
raw = source.read_bytes()
if not raw.endswith(b"\n"):
    raise SystemExit(1)
expected = name.encode(), method.encode()
fields = {}
finished = []
run = []
for row in raw.splitlines():
    if b"INSTRUMENTATION_FAILED" in row or b"INSTRUMENTATION_RESULT: shortMsg=" in row or b"FAILURES!!!" in row:
        raise SystemExit(1)
    if m := re.fullmatch(rb"INSTRUMENTATION_STATUS: (class|test)=(.*)", row):
        if m[1] in fields:
            raise SystemExit(1)
        fields[m[1]] = m[2]
    elif m := re.fullmatch(rb"INSTRUMENTATION_STATUS_CODE: (-?[0-9]+)", row):
        if (fields.get(b"class"), fields.get(b"test")) != expected:
            raise SystemExit(1)
        finished.append(int(m[1]))
        fields.clear()
    elif m := re.fullmatch(rb"INSTRUMENTATION_CODE: (-?[0-9]+)", row):
        run.append(int(m[1]))
if fields or finished != [1, 0] or run != [-1]:
    raise SystemExit(1)
B4RP
then
  fail
fi
printf '%s\n' 'ZE_HOSTED_PRODUCTION_GATE result=PASS'
