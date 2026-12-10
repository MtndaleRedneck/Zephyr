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
#   5. the platform's release-notes file exists at the checked-out ref.
# Any miss refuses with a printed reason and a non-zero exit, stopping the job.
set -euo pipefail
job="${1:?job (app|pc) required}"
gate="${GATE_RESULT:-missing}"
mode="${MODE:-missing}"
target="${TARGET:-missing}"
tag="${TAG:-}"
remote="${TAG_REMOTE:-origin}"
case "$job" in
  app) re='^zephyr-android-v[0-9]+\.[0-9]+\.[0-9]+$'; notes='release-notes-app.md' ;;
  pc)  re='^vlc-remote-v[0-9]+\.[0-9]+\.[0-9]+$';      notes='release-notes-pc.md' ;;
  *)   echo "REFUSED: unknown job '$job'"; exit 1 ;;
esac
tag_ok=no;  [ -n "$tag" ] && printf '%s' "$tag" | grep -Eq "$re" && tag_ok=yes
notes_ok=no; [ -s "$notes" ] && notes_ok=yes
# The tag must not already exist on the remote: a pre-existing tag could point at a
# different commit than the one this run checked out, built and gated.
tag_free=no
if [ "$tag_ok" = yes ]; then
  tlookup=$(git ls-remote --tags "$remote" "refs/tags/$tag" 2>/dev/null; echo "rc=$?")
  trc="${tlookup##*rc=}"
  if [ "$trc" = "0" ] && printf '%s' "$tlookup" | grep -q 'refs/tags/'; then
    tag_free=no
  elif [ "$trc" = "0" ] || [ "$trc" = "2" ]; then
    tag_free=yes
  else
    echo "REFUSED: could not verify whether tag exists on the remote (lookup failed, rc=$trc) - failing closed"
    tag_free=no
  fi
fi
echo "publish guard: gate=$gate mode=$mode target=$target job=$job tag-syntax-ok=$tag_ok tag-free=$tag_free notes-file=$notes present=$notes_ok"
fail=0
if [ "$gate" != "success" ]; then echo "REFUSED: zsync gate did not succeed ($gate)"; fail=1; fi
if [ "$mode" != "release" ]; then echo "REFUSED: not a release dispatch (mode=$mode)"; fail=1; fi
if [ "$target" != "$job" ]; then echo "REFUSED: target '$target' does not match job '$job'"; fail=1; fi
if [ "$tag_ok" != "yes" ]; then echo "REFUSED: tag is not valid $job release-tag syntax"; fail=1; fi
if [ "$notes_ok" != "yes" ]; then echo "REFUSED: $notes missing or empty at this ref - add the notes for this version before releasing"; fail=1; fi
if [ "$tag_free" != "yes" ]; then echo "REFUSED: tag already exists on the remote - refusing to bind a release to a pre-existing ref"; fail=1; fi
if [ "$fail" != "0" ]; then exit 1; fi
echo "publish guard: all conditions hold; publication may proceed"
