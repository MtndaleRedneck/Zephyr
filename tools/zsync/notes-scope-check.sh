#!/usr/bin/env bash
# Release-notes scope check, the single validator shared by publish-guard.sh and the
# release.yml publish-readiness job so the two can never disagree.
#
# Scope, stated plainly: no shell check can prove the prose belongs to this release.
# This enforces format and the version token only. Heading recognition is the canonical
# ATX form '^## ' at column zero, outside fenced (```) code regions; other Markdown
# heading forms (setext underline, '##x', indented) are not headings here - the house
# notes format is the canonical one.
#
# Contract: <tag> must already be validated release-tag syntax by the caller
# (zephyr-android-vX.Y.Z or vlc-remote-vX.Y.Z). Passes (rc 0) when the notes file is
# non-empty and carries EXACTLY ONE canonical '## ' version heading that names the tag's
# version as an exact dotted token (1.2.4 does not match 1.2.40, 1.2.4.5, 11.2.4, or
# 1.2.4-rc1). Refuses (rc 1, reason on stderr) otherwise.
set -euo pipefail
tag="${1:?tag required}"
notes="${2:?notes file required}"
if [ ! -s "$notes" ]; then
  echo "$notes missing or empty at this ref - add the notes for this version before releasing" >&2
  exit 1
fi
ver="${tag##*-v}"
ver_re="${ver//./\\.}"
h2s=$(awk '/^```/{f=!f;next} !f&&/^## /{n++} END{print n+0}' "$notes")
first_h2=$(awk '/^```/{f=!f;next} !f&&/^## /{print;exit}' "$notes")
if [ "$h2s" != "1" ]; then
  echo "$notes has $h2s '## ' version headings - each release's notes carry only their own single section" >&2
  exit 1
fi
if ! printf '%s\n' "$first_h2" | grep -Eq "(^|[[:space:]])v?${ver_re}([[:space:]]|$)"; then
  echo "$notes '## ' heading (${first_h2:-none}) does not name tag version $ver as an exact token" >&2
  exit 1
fi
