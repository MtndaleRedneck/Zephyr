#!/usr/bin/env bash
# Diagnostic ref: preserve the original test command, environment and process exit.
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
  if ! python3 scripts/ordinary-qualification-output.py "$capture" 2> "$capture.stderr"; then
    printf '%s\n' 'ZE_PAUSED_APP_GATE summary=UNAVAILABLE'
  fi
  rm -f -- "$capture.stderr"
fi
if [ "$status" -eq 0 ]; then
  printf 'ordinary %s: PASS\n' "$suite"
else
  printf 'ordinary %s: FAIL\n' "$suite"
fi
exit "$status"
