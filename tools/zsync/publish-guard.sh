#!/usr/bin/env bash
# Fail-closed publication guard. Runs as the FIRST step of every publish job, before any
# secret is materialised or any artifact is built. It never prints secrets, and every input
# arrives through the environment and is only ever read as data (never evaluated).
# Publication may proceed only when ALL of these hold:
#   1. the zsync shared-code gate job succeeded (GATE_RESULT=success),
#   2. the dispatch is a real release (mode=release; verify mode never reaches here),
#   3. the dispatch target matches this job,
#   4. the tag is fully valid release-tag syntax for this platform
#      (app: zephyr-android-vX.Y.Z, pc: vlc-remote-vX.Y.Z; nothing else, no extra characters),
#   5. the platform's release-notes file exists at the checked-out ref,
#   6. the tag is definitively absent on the remote (free) or already points at this exact
#      commit (same-SHA retry; nothing is deleted or overwritten),
#   7. (app only) the instrumented phone suite passed on this exact ref
#      (INSTRUMENTED_RESULT=success; the pc lane does not ship the phone app and skips it).
# Release tags are lightweight by contract: the workflow creates them with plain git tag,
# and an annotated tag is refused by design - its tag-object SHA never equals the commit,
# so it reads as taken. Same-SHA recovery covers lightweight tags only.
# Any miss refuses with a printed reason and a non-zero exit, stopping the job.
set -euo pipefail
job="${1:?job (app|pc) required}"
gate="${GATE_RESULT:-missing}"
mode="${MODE:-missing}"
target="${TARGET:-missing}"
tag="${TAG:-}"
instr="${INSTRUMENTED_RESULT:-missing}"
remote="${TAG_REMOTE:-origin}"
case "$job" in
  app) re='^zephyr-android-v[0-9]+\.[0-9]+\.[0-9]+$'; notes='release-notes-app.md' ;;
  pc)  re='^vlc-remote-v[0-9]+\.[0-9]+\.[0-9]+$';      notes='release-notes-pc.md' ;;
  *)   echo "REFUSED: unknown job '$job'"; exit 1 ;;
esac
tag_ok=no;  [ -n "$tag" ] && printf '%s' "$tag" | grep -Eq "$re" && tag_ok=yes
# Notes validity comes from the single shared validator (existence + scope), so the
# guard and publish-readiness can never disagree. Scope is checkable only with a
# well-formed tag; with a bad tag, existence alone is reported and the tag refuses below.
notes_ok=no
if [ "$tag_ok" = yes ]; then
  if notes_msg=$("$(dirname "$0")/notes-scope-check.sh" "$tag" "$notes" 2>&1); then
    notes_ok=yes
  else
    notes_refuse="$notes_msg"
  fi
elif [ -s "$notes" ]; then
  notes_ok=yes
fi
# Tag state on the remote, three-way and fail-closed: only rc=0 with NO matching ref is a
# definitive absence (free); a ref at THIS run's checked-out commit is a same-SHA retry
# (retry: allowed, nothing is deleted or overwritten); any other lookup result refuses.
tag_state=unknown
if [ "$tag_ok" = yes ]; then
  tlookup=$(git ls-remote --tags "$remote" "refs/tags/$tag" 2>/dev/null; echo "rc=$?")
  trc="${tlookup##*rc=}"
  tbody=$(printf '%s' "$tlookup" | grep 'refs/tags/' | grep -v '\^{}' || true)
  if [ "$trc" != "0" ]; then
    echo "REFUSED: could not verify tag state on the remote (lookup rc=$trc) - failing closed"
    tag_state=unknown
  elif [ -z "$tbody" ]; then
    tag_state=free
  else
    tsha=$(printf '%s' "$tbody" | awk 'NR==1{print $1}')
    head_sha=$(git rev-parse HEAD 2>/dev/null || echo unknown)
    if [ "$tsha" = "$head_sha" ]; then tag_state=retry; else tag_state=taken; fi
  fi
fi
echo "publish guard: gate=$gate mode=$mode target=$target job=$job tag-syntax-ok=$tag_ok tag-state=$tag_state notes-file=$notes present=$notes_ok"
fail=0
if [ "$gate" != "success" ]; then echo "REFUSED: zsync gate did not succeed ($gate)"; fail=1; fi
if [ "$mode" != "release" ]; then echo "REFUSED: not a release dispatch (mode=$mode)"; fail=1; fi
if [ "$target" != "$job" ]; then echo "REFUSED: target '$target' does not match job '$job'"; fail=1; fi
if [ "$tag_ok" != "yes" ]; then echo "REFUSED: tag is not valid $job release-tag syntax"; fail=1; fi
if [ "$notes_ok" != "yes" ]; then echo "REFUSED: ${notes_refuse:-$notes missing or empty at this ref - add the notes for this version before releasing}"; fail=1; fi
if [ "$tag_state" = "taken" ]; then echo "REFUSED: tag already exists on the remote at a DIFFERENT commit - refusing to bind a release to a pre-existing ref"; fail=1; fi
if [ "$tag_state" = "unknown" ]; then echo "REFUSED: tag state on the remote is unverified - failing closed"; fail=1; fi
if [ "$job" = app ] && [ "$instr" != success ]; then echo "REFUSED: the instrumented phone suite is not green on this ref (instrumented=$instr)"; fail=1; fi
if [ "$fail" != "0" ]; then exit 1; fi
echo "publish guard: all conditions hold; publication may proceed"
