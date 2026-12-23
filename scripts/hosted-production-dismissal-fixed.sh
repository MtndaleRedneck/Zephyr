#!/usr/bin/env bash
# Scoped named proof for an intentionally separate, production-flag debug build.
# The runner emits only a fixed verdict. Never emit APKs, adb output or stacks.
set -euo pipefail
umask 077
capture=$(mktemp "${RUNNER_TEMP:-/tmp}/zephyr-hosted.XXXXXXXX")
trap 'rm -f -- "$capture"' EXIT
fail() { printf 'ZE_HOSTED_PRODUCTION_GATE result=FAIL;phase=%s\n' "$1"; exit 1; }
app=android/build/outputs/apk/debug/app-debug.apk
test=android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
class=com.zephyr.remote.HostedNativeProductionDismissalTest
method=nativeWireIdentityAndSystemUiDismissalReachProductionWriter
runner=com.zephyr.remote.debug.test/androidx.test.runner.AndroidJUnitRunner
install_exact() {
    adb install -r "$1" > "$capture" 2>&1 && tr -d '\r' < "$capture" | grep -x 'Success' >/dev/null
}
install_exact "$app" || fail INSTALL_APP
install_exact "$test" || fail INSTALL_TEST
transport=0
timeout 160 adb shell -n -T am instrument -w -r -e class "${class}#${method}" \
    -e hosted_production_dismissal isolated_api34 "$runner" > "$capture" 2>&1 || transport=$?
# Interpret only the exact named driver status and a finite phase enum from its
# first stack line. Actual script stderr, stacks and incidental text stay private.
phase=$(python3 - "$capture" "$class" "$method" "$transport" 2>> "$capture" <<'B4RP'
import re
import sys
from pathlib import Path
path, klass, method, transport = sys.argv[1:]
source = Path(path)
if source.stat().st_size > 512 * 1024:
    print("NAMED_PROTOCOL")
    raise SystemExit
raw = source.read_bytes()
expected = klass.encode(), method.encode()
fields = {}
statuses = []
run = []
invalid = False
driver_failure = False
for row in raw.splitlines():
    if row.startswith((b"INSTRUMENTATION_FAILED", b"INSTRUMENTATION_RESULT: shortMsg=")):
        driver_failure = True
    if m := re.fullmatch(rb"INSTRUMENTATION_STATUS: (class|test|stack)=(.*)", row):
        if m[1] in fields:
            invalid = True
        fields[m[1]] = m[2]
    elif m := re.fullmatch(rb"INSTRUMENTATION_STATUS_CODE: (-?[0-9]+)", row):
        if (fields.get(b"class"), fields.get(b"test")) != expected:
            invalid = True
        else:
            statuses.append((int(m[1]), fields.get(b"stack", b"")))
        fields.clear()
    elif m := re.fullmatch(rb"INSTRUMENTATION_CODE: (-?[0-9]+)", row):
        run.append(int(m[1]))
codes = [s[0] for s in statuses]
if not raw:
    print("NAMED_START")
elif invalid or fields or not raw.endswith(b"\n"):
    print("NAMED_PROTOCOL")
elif (codes == [-3] or codes in ([1, -3], [1, -4])) and run == [-1] and not driver_failure:
    print("NOT_EXERCISED")
elif not codes or codes[0] != 1:
    print("NAMED_START")
elif len(codes) != 2 or run != [-1] or driver_failure:
    print("NAMED_FINISH")
elif codes[1] in (-1, -2):
    marker = re.fullmatch(rb"java\.lang\.AssertionError: ZE_HOSTED_TEST_PHASE/(SETUP|IDENTITY_HANDOFF|SHADE_READY|SELECT_LEASE|DISPATCH|RETIRE|OS_REASON|RECEIPT|RECOVERY|CLEANUP)", statuses[1][1])
    print(marker[1].decode() if marker else "NAMED_ASSERTION")
elif codes == [1, 0] and not any(s[1] for s in statuses) and transport == "0" and b"FAILURES!!!" not in raw:
    print("PASS")
else:
    print("NAMED_FINISH")
B4RP
) || fail NAMED_PROTOCOL
case "$phase" in
  PASS) printf '%s\n' 'ZE_HOSTED_PRODUCTION_GATE result=PASS' ;;
  NAMED_PROTOCOL|NOT_EXERCISED|NAMED_START|NAMED_FINISH|NAMED_ASSERTION|SETUP|IDENTITY_HANDOFF|SHADE_READY|SELECT_LEASE|DISPATCH|RETIRE|OS_REASON|RECEIPT|RECOVERY|CLEANUP) fail "$phase" ;;
  *) fail NAMED_PROTOCOL ;;
esac
