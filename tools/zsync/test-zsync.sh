#!/usr/bin/env bash
# zsync self-test: fabricates two mini repos (bm/zp) and asserts the tool's core behaviors.
# Private test harness; nothing here touches the real repos or the real SYNC-LOG.
set -u
Z="$(cd "$(dirname "$0")" && pwd)/zsync.py"
T=/tmp/zsync-selftest
rm -rf "$T"; mkdir -p "$T"
BM=$T/bm; ZP=$T/zp
mkdir -p "$BM/app/src/main/java/com/bingemote" "$ZP/android/src/main/java/com/bingemote"
mkdir -p "$BM/helper/BingeMoteHelper" "$ZP/windows/ZephyrVlcRemote"

# 1) a shared Kotlin file, byte-identical on both sides
printf 'package com.bingemote\nobject Theme { val bg = 0xFF000000 }\n' \
  | tee "$BM/app/src/main/java/com/bingemote/Theme.kt" > "$ZP/android/src/main/java/com/bingemote/Theme.kt"
# 2) a shared C# file differing ONLY in the namespace line (must count as same)
printf 'using System;\nnamespace BingeMoteHelper { class Widget { int x = 1; } }\n' > "$BM/helper/BingeMoteHelper/Widget.cs"
printf 'using System;\nnamespace ZephyrVlcRemote { class Widget { int x = 1; } }\n' > "$ZP/windows/ZephyrVlcRemote/Widget.cs"
# 3) a never-class file, deliberately different on both sides
printf 'package com.bingemote\nobject Updater { val tag = "android-v" }\n' > "$BM/app/src/main/java/com/bingemote/Updater.kt"
printf 'package com.bingemote\nobject Updater { val tag = "zephyr-android-v" }\n' > "$ZP/android/src/main/java/com/bingemote/Updater.kt"

for r in "$BM" "$ZP"; do
  git -C "$r" init -q
  git -C "$r" add -A
  git -C "$r" -c user.email=test@test -c user.name=test commit -qm init
done

LOG=$T/SYNC-LOG.tsv
run() { python3 "$Z" --bm "$BM" --zp "$ZP" --log "$LOG" "$@"; }
pass=0; fail=0
ok()  { if [ "$1" = "$2" ]; then pass=$((pass+1)); else fail=$((fail+1)); echo "FAIL: $3 (want [$2] got [$1])"; fi }
has() { echo "$1" | grep -q "$2"; }

# -- baseline: identical files are in step, namespace-only difference is same --
run baseline --write > /dev/null
out=$(run check --infer --csv --all)
row=$(echo "$out" | grep 'Theme.kt')
ok "$(echo "$row" | cut -d, -f4)" "same" "identical shared file is same"
row=$(echo "$out" | grep 'Widget.cs')
ok "$(echo "$row" | cut -d, -f4)" "same" "namespace-only difference is same"

# -- one-sided change is flagged with the changed side newer --
printf '\n// bm only change\n' >> "$BM/app/src/main/java/com/bingemote/Theme.kt"
git -C "$BM" add -A; git -C "$BM" -c user.email=test@test -c user.name=test commit -qm bm-change
row=$(run check --infer --csv | grep 'Theme.kt')
ok "$(echo "$row" | cut -d, -f4)" "BM-NEWER" "one-sided change flags the changed side"

# -- CI mode warns for a touched drifted file, exit 0 (warn-only) --
printf 'app/src/main/java/com/bingemote/Theme.kt\n' > "$T/touched.txt"
out=$(run check --ci --infer --touched "$T/touched.txt"); rc=$?
has "$out" 'zsync::android:com/bingemote/Theme.kt changed in this change' && ok 1 1 "CI warns on touched drifted file" || ok 0 1 "CI warns on touched drifted file"
ok "$rc" "0" "CI mode is warn-only"

# -- both sides changed = CONFLICT --
printf '\n// zp only change\n' >> "$ZP/android/src/main/java/com/bingemote/Theme.kt"
git -C "$ZP" add -A; git -C "$ZP" -c user.email=test@test -c user.name=test commit -qm zp-change
row=$(run check --infer --csv | grep 'Theme.kt')
ok "$(echo "$row" | cut -d, -f4)" "CONFLICT" "both-sides change is CONFLICT"
out=$(run copy android:com/bingemote/Theme.kt); rc=$?
ok "$rc" "1" "copy refuses a CONFLICT without --force --direction"

# -- pin accepts an intentional difference --
run mark android:com/bingemote/Theme.kt --pin --note 'accepted difference, self-test' > /dev/null
row=$(run check --infer --csv --all | grep 'Theme.kt')
ok "$(echo "$row" | cut -d, -f4)" "PINNED" "pin records an accepted difference"
: > "$T/touched.txt"
out=$(run check --ci --infer --touched "$T/touched.txt")
has "$out" 'Theme.kt' && ok 0 1 "pinned file left untouched stays quiet in CI" || ok 1 1 "pinned file left untouched stays quiet in CI"

# -- release mode: hard check over only the touched shared files --
# Theme.kt is PINNED at this point; Updater.kt differs and is never-class.
printf 'app/src/main/java/com/bingemote/Theme.kt\n' > "$T/touched.txt"
out=$(run check --release --infer --touched "$T/touched.txt"); rc=$?
ok "$rc" "0" "release mode passes a touched pinned file"
printf 'app/src/main/java/com/bingemote/Updater.kt\n' > "$T/touched.txt"
out=$(run check --release --infer --touched "$T/touched.txt"); rc=$?
ok "$rc" "0" "release mode ignores never-class files"
printf 'helper/BingeMoteHelper/Widget.cs\n' > "$T/touched.txt"
out=$(run check --release --infer --touched "$T/touched.txt"); rc=$?
ok "$rc" "0" "release mode passes an in-step touched file"
# unpin Theme.kt back to drift by editing one side again; release must fail on it
printf '\n// bm drifts again\n' >> "$BM/app/src/main/java/com/bingemote/Theme.kt"
git -C "$BM" add -A; git -C "$BM" -c user.email=test@test -c user.name=test commit -qm bm-drift-again
printf 'app/src/main/java/com/bingemote/Theme.kt\n' > "$T/touched.txt"
out=$(run check --release --infer --touched "$T/touched.txt" 2>&1); rc=$?
ok "$rc" "1" "release mode fails a touched drifted unpinned file"
has "$out" 'zsync release::android:com/bingemote/Theme.kt' && ok 1 1 "release mode names the unresolved file" || ok 0 1 "release mode names the unresolved file"
printf 'docs/readme.md\n' > "$T/touched.txt"
out=$(run check --release --infer --touched "$T/touched.txt"); rc=$?
ok "$rc" "0" "release mode lets unrelated fixes pass despite outstanding drift"

# -- never-class copies are refused --
out=$(run copy android:com/bingemote/Updater.kt --direction 'bm->zp' 2>&1); rc=$?
ok "$rc" "1" "never-class copy refused"
has "$out" 'Refused' && ok 1 1 "never-class refusal names the rule" || ok 0 1 "never-class refusal names the rule"

echo "PASS $pass FAIL $fail"
[ "$fail" = 0 ]
