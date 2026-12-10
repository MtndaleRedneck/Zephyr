#!/usr/bin/env bash
# Fail-closed publication guard. Runs as the FIRST step of every publish job, before any
# secret is materialised or any artifact is built. It never prints secrets.
# Publication may proceed only when ALL of these hold:
#   1. the zsync shared-code gate job succeeded (GATE_RESULT=success),
#   2. the dispatch is a real release (mode=release; verify mode never reaches here),
#   3. the dispatch target matches this job,
#   4. the tag carries the required release prefix for this platform.
# Any miss refuses with a printed reason and a non-zero exit, stopping the job.
set -euo pipefail
job="${1:?job (app|pc) required}"
gate="${GATE_RESULT:-missing}"
mode="${MODE:-missing}"
target="${TARGET:-missing}"
tag="${TAG:-}"
prefix_ok=no
case "$job:$tag" in
  app:zephyr-android-v*) prefix_ok=yes ;;
  pc:vlc-remote-v*)      prefix_ok=yes ;;
esac
echo "publish guard: gate=$gate mode=$mode target=$target job=$job tag-prefix-ok=$prefix_ok"
fail=0
if [ "$gate" != "success" ]; then echo "REFUSED: zsync gate did not succeed ($gate)"; fail=1; fi
if [ "$mode" != "release" ]; then echo "REFUSED: not a release dispatch (mode=$mode)"; fail=1; fi
if [ "$target" != "$job" ]; then echo "REFUSED: target '$target' does not match job '$job'"; fail=1; fi
if [ "$prefix_ok" != "yes" ]; then echo "REFUSED: tag does not carry the required release prefix for $job"; fail=1; fi
if [ "$fail" != "0" ]; then exit 1; fi
echo "publish guard: all conditions hold; publication may proceed"
