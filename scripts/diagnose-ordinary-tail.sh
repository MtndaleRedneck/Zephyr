#!/usr/bin/env bash
# Isolated nonpublishing diagnosis only. Nothing in the normal suite is edited.
set -uo pipefail
umask 077
scratch=$(mktemp -d "${RUNNER_TEMP:-/tmp}/zephyr-tail.XXXXXXXX") || exit 2
trap 'rm -rf -- "$scratch" instrument-results' EXIT
if ! python3 scripts/diagnose-ordinary-tail.py prepare "$scratch/runner.sh" > "$scratch/output" 2>&1; then
    printf '%s\n' 'ZE_ORDINARY_TAIL overall=SETUP_FAIL'
    exit 2
fi
bash "$scratch/runner.sh" > "$scratch/output" 2>&1
original=$?
python3 scripts/diagnose-ordinary-tail.py project "$scratch/output" > "$scratch/fixed" 2>> "$scratch/output"
diag=$?
case "$original" in
    0) printf '%s\n' 'ZE_ORDINARY_CONDITION script=PASS' ;;
    1) printf '%s\n' 'ZE_ORDINARY_CONDITION script=FAIL' ;;
    *) printf '%s\n' 'ZE_ORDINARY_CONDITION script=PROCESS_ERROR' ;;
esac
if [ "$diag" -eq 0 ] || [ "$diag" -eq 3 ]; then cat -- "$scratch/fixed"; fi
if [ "$original" -eq 0 ] && [ "$diag" -eq 0 ]; then
    printf '%s\n' 'ZE_ORDINARY_TAIL overall=PASS'
    exit 0
fi
printf '%s\n' 'ZE_ORDINARY_TAIL overall=FAIL'
if [ "$original" -ne 0 ]; then exit "$original"; fi
exit 3
