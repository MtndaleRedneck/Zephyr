#!/usr/bin/env bash
# Exact source qualification from the ordinary rig, with only fixed public output.
set -uo pipefail
export PYTHONDONTWRITEBYTECODE=1
umask 077
scratch=$(mktemp -d "${RUNNER_TEMP:-/tmp}/zephyr-full.XXXXXXXX") || exit 2
trap 'rm -rf -- "$scratch" instrument-results' EXIT
if ! python3 scripts/qualify-ordinary-full.py prepare "$scratch/runner.sh" > "$scratch/private" 2>&1; then
    printf '%s\n' 'ZE_ORDINARY_FULL overall=SETUP_FAIL'
    exit 2
fi
bash "$scratch/runner.sh" > "$scratch/private" 2>&1
original=$?
python3 scripts/qualify-ordinary-full.py project "$scratch/private" > "$scratch/fixed" 2> "$scratch/projector-errors"
observer=$?
case "$original" in
    0) printf '%s\n' 'ZE_ORDINARY_FULL script=PASS' ;;
    1) printf '%s\n' 'ZE_ORDINARY_FULL script=FAIL' ;;
    *) printf '%s\n' 'ZE_ORDINARY_FULL script=PROCESS_ERROR' ;;
esac
if [ "$observer" -eq 0 ] || [ "$observer" -eq 3 ]; then cat -- "$scratch/fixed"; fi
if [ "$original" -eq 0 ] && [ "$observer" -eq 0 ]; then
    printf '%s\n' 'ZE_ORDINARY_FULL overall=PASS'
    exit 0
fi
printf '%s\n' 'ZE_ORDINARY_FULL overall=FAIL'
if [ "$original" -ne 0 ]; then exit "$original"; fi
exit 3
