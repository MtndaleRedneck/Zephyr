#!/usr/bin/env bash
# zsync release gate: every shared file this release touches must be in step with the
# other app, or a documented difference (policy diverged/never class, or a SYNC-LOG pin).
# Fail closed: if the comparison cannot run (missing tool, log, or checkout), the release stops.
#
# Usage: release-check.sh --side bm|zp --target app|pc --bm PATH --zp PATH [--log PATH]
# Run with the releasing repo checked out at the exact release candidate commit.
# The other repo's checkout should be at the commit it will ship (usually its main).
set -euo pipefail

side=""; target=""; bm=""; zp=""; log=""
while [ $# -gt 0 ]; do
  case "$1" in
    --side) side="$2"; shift 2;;
    --target) target="$2"; shift 2;;
    --bm) bm="$2"; shift 2;;
    --zp) zp="$2"; shift 2;;
    --log) log="$2"; shift 2;;
    *) echo "unknown argument: $1" >&2; exit 2;;
  esac
done
[ -n "$side" ] && [ -n "$target" ] && [ -n "$bm" ] && [ -n "$zp" ] || { echo "need --side bm|zp --target app|pc --bm PATH --zp PATH" >&2; exit 2; }

# Which repo is releasing, and which tag family marks its previous release of this target.
case "$side/$target" in
  bm/app) self="$bm"; pat='android-v*'; maps='android,android-test';;
  bm/pc)  self="$bm"; pat='pc-v*'; maps='pc,pc-test';;
  zp/app) self="$zp"; pat='zephyr-android-v*'; maps='android,android-test';;
  zp/pc)  self="$zp"; pat='vlc-remote-v*'; maps='pc,pc-test';;
  *) echo "bad --side/--target combination: $side/$target" >&2; exit 2;;
esac

# The comparison tool and its log must be present, or nothing may ship.
tool="$zp/tools/zsync/zsync.py"
[ -f "$tool" ] || { echo "RELEASE CHECK CANNOT RUN: $tool missing" >&2; exit 1; }
[ -n "$log" ] || log="$zp/tools/zsync/SYNC-LOG.tsv"
[ -f "$log" ] || { echo "RELEASE CHECK CANNOT RUN: $log missing" >&2; exit 1; }

# Files this release touches: everything since the previous release tag of this target.
base=$(git -C "$self" describe --tags --match "$pat" --abbrev=0 2>/dev/null) || {
  echo "RELEASE CHECK CANNOT RUN: no prior '$pat' tag in $self" >&2; exit 1; }
touched=$(mktemp)
trap 'rm -f "$touched"' EXIT
git -C "$self" diff --name-only "$base"..HEAD > "$touched"
echo "zsync release gate: $side/$target, base $base, $(wc -l < "$touched") files touched since then"
python3 "$tool" --bm "$bm" --zp "$zp" --log "$log" check --release --infer --maps "$maps" --touched "$touched" --side "$side"
