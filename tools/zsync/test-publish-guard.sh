#!/usr/bin/env bash
# Secrets-free regression for the publication invariants:
#   - publish-guard.sh refuses on: red gate, non-release mode, target mismatch, junk tag,
#     pre-existing tag, missing notes, notes whose single '## ' heading does not name the
#     tag version, notes carrying old history under a correct heading, and an
#     INCONCLUSIVE remote lookup (fail closed)
#   - tag reservation is create-only and exact-SHA: a second reservation of the same name
#     fails, and publication verification accepts only the reserved tag at the gated SHA
# Uses only local git by path (no network, no secrets, no tokens, no remote config changes).
set -uo pipefail
GUARD="$(cd "$(dirname "$0")" && pwd)/publish-guard.sh"
P=0; F=0
ok()  { if [ "$2" = "$3" ]; then P=$((P+1)); echo "ok   $1"; else F=$((F+1)); echo "FAIL $1: got $2 want $3"; fi; }
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
git init --bare -q "$W/remote.git"
git init -q "$W/work" && cd "$W/work"
git -c user.name=t -c user.email=t@t commit -q --allow-empty -m c1
SHA1=$(git rev-parse HEAD)
printf -- '## Zephyr VLC Remote 9.9.9\n\n- notes for this version\n' > release-notes-pc.md
printf -- '## v9.9.9\n\n- notes for this version\n' > release-notes-app.md
R="$W/remote.git"

TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "happy path (notes+free tag)" $? 0
TAG_REMOTE="$R" GATE_RESULT=failure MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "red gate refuses" $? 1
TAG_REMOTE="$R" GATE_RESULT=success MODE=verify TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "verify mode refuses" $? 1
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=app TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "target mismatch refuses" $? 1
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG='vlc-remote-v1.0.0; rm -rf /' bash "$GUARD" pc >/dev/null 2>&1; ok "injection tag refuses" $? 1
TAG_REMOTE="$W/does-not-exist.git" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "inconclusive lookup refuses (fail closed)" $? 1
mv release-notes-pc.md "$W/rn"; TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "missing notes refuses" $? 1; mv "$W/rn" release-notes-pc.md

# release-notes scope: exactly one '## ' heading, naming the tag version
printf -- '## Zephyr VLC Remote 8.0.0\n\n- old notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "stale version heading refuses" $? 1
printf -- '## Zephyr VLC Remote 9.9.9\n\n- this version\n\n## Zephyr VLC Remote 8.0.0\n\n- old history\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "old history under a correct heading refuses (the 1.16.0 shape)" $? 1
printf -- '- bullets only, no version heading\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "no version heading refuses" $? 1
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=app TAG=zephyr-android-v9.9.9 INSTRUMENTED_RESULT=success bash "$GUARD" app >/dev/null 2>&1; ok "app lane happy path (v-prefixed heading)" $? 0

# exact version token: longer dotted versions and suffixed forms must not match
printf -- '## Zephyr VLC Remote 9.9.90\n\n- notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "longer dotted version 9.9.90 refuses for tag 9.9.9" $? 1
printf -- '## Zephyr VLC Remote 9.9.9.1\n\n- notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "extra dotted component 9.9.9.1 refuses" $? 1
printf -- '## Zephyr VLC Remote 9.9.9-rc1\n\n- notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "suffixed 9.9.9-rc1 refuses" $? 1
printf -- '## v19.9.9\n\n- notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "embedded 19.9.9 refuses for tag 9.9.9" $? 1
# canonical-format scope: '## ' lines inside fenced code are not headings
printf -- '## Zephyr VLC Remote 9.9.9\n\n- notes\n\n```\n## not a heading (example)\n```\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "heading-like line inside a fence is ignored" $? 0
printf -- '```\n## only a fenced heading\n```\n\n- notes\n' > release-notes-pc.md
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "only fenced heading refuses (zero real headings)" $? 1
printf -- '## Zephyr VLC Remote 9.9.9\n\n- notes for this version\n' > release-notes-pc.md

# reservation semantics, create-only exact-SHA (mirrors the post-verification reservation in the release.yml publish step)
git tag vlc-remote-v9.9.9 "$SHA1"
git push -q "$R" "refs/tags/vlc-remote-v9.9.9:refs/tags/vlc-remote-v9.9.9" 2>/dev/null; ok "first reservation succeeds" $? 0
git -c user.name=t -c user.email=t@t commit -q --allow-empty -m c2
SHA2=$(git rev-parse HEAD)
git tag -f vlc-remote-v9.9.9 "$SHA2" >/dev/null 2>&1
git push -q "$R" "refs/tags/vlc-remote-v9.9.9:refs/tags/vlc-remote-v9.9.9" 2>/dev/null; ok "re-reservation of same name fails (create-only)" $? 1
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v9.9.9 bash "$GUARD" pc >/dev/null 2>&1; ok "guard refuses already-reserved tag at a different commit" $? 1

# same-SHA retry: a tag already AT this checkout's commit is allowed (no delete, no overwrite)
printf -- '## Zephyr VLC Remote 1.2.4\n\n- notes\n' > release-notes-pc.md
git tag vlc-remote-v1.2.4 "$SHA2"
git push -q "$R" "refs/tags/vlc-remote-v1.2.4:refs/tags/vlc-remote-v1.2.4" 2>/dev/null
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v1.2.4 bash "$GUARD" pc >/dev/null 2>&1; ok "guard allows same-SHA retry tag" $? 0
git push -q "$R" ":refs/tags/vlc-remote-v1.2.4" 2>/dev/null

# annotated tag AT this checkout's commit is refused by design (lightweight-only contract:
# its tag-object SHA never equals the commit, so it reads as taken)
printf -- '## Zephyr VLC Remote 1.2.5\n\n- notes\n' > release-notes-pc.md
git tag -a -m annotated vlc-remote-v1.2.5 "$SHA2"
git push -q "$R" "refs/tags/vlc-remote-v1.2.5:refs/tags/vlc-remote-v1.2.5" 2>/dev/null
TAG_REMOTE="$R" GATE_RESULT=success MODE=release TARGET=pc TAG=vlc-remote-v1.2.5 bash "$GUARD" pc >/dev/null 2>&1; ok "annotated tag at same commit refuses (lightweight-only contract)" $? 1
git push -q "$R" ":refs/tags/vlc-remote-v1.2.5" 2>/dev/null
git tag -d vlc-remote-v1.2.5 >/dev/null

# publication verification accepts only the reserved tag at the gated SHA (mirrors publish step)
tout=$(git ls-remote --tags "$R" "refs/tags/vlc-remote-v9.9.9" 2>/dev/null); trc=$?
tsha=$(printf '%s' "$tout" | awk '{print $1}')
[ $trc -eq 0 ] && [ "$tsha" = "$SHA1" ]; ok "publication verify: reserved tag still at gated SHA" $? 0
[ "$tsha" != "$SHA2" ]; ok "publication verify: not the later commit" $? 0

echo "RESULT: $P PASS $F FAIL"
[ $F -eq 0 ]
