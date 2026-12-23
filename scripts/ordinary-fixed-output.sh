#!/usr/bin/env bash
# Preserve original suite failures; the named Paused proof also fails closed.
# Expose no runner-local log/image/dump; only the whitelisted witness and overall status.
set -uo pipefail
case "${1:-}" in
  instrumented|screenshots|upgrade-prior) suite=$1 ;;
  *) printf '%s\n' 'ordinary diagnostic: invalid suite'; exit 2 ;;
esac
umask 077
capture=$(mktemp "${RUNNER_TEMP:-/tmp}/zephyr-ordinary.XXXXXXXX") || exit 2
trap 'rm -f -- "$capture"' EXIT
bash "scripts/$suite.sh" > "$capture" 2>&1
status=$?
if [ "$suite" = instrumented ]; then
  python3 scripts/ordinary-qualification-output.py "$capture" 2> "$capture.stderr"
  gate_status=$?
  rm -f -- "$capture.stderr"
  if [ "$gate_status" -ne 0 ]; then
    if [ "$gate_status" -ne 3 ]; then printf '%s\n' 'ZE_PAUSED_APP_GATE summary=UNAVAILABLE'; fi
    if [ "$status" -eq 0 ]; then status=3; fi
  fi
fi
if [ "$status" -eq 0 ]; then
  printf 'ordinary %s: PASS\n' "$suite"
else
  printf 'ordinary %s: FAIL\n' "$suite"
fi
exit "$status"
