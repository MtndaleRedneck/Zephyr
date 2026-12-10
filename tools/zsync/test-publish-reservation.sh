#!/usr/bin/env bash
# Secrets-free test of the ACTUAL "Publish reviewed build" bash block in
# .github/workflows/release.yml, extracted from the workflow file itself and run under the
# same shell options (the block's own set -euo pipefail). Covers:
#   - fresh tag:     definitively absent tag is reserved post-verification and published
#   - same-SHA:      tag already at the gated commit publishes without delete or overwrite
#   - wrong-SHA:     tag at another commit refuses, gh is never called
#   - annotated:     an annotated tag AT the gated commit still refuses (lightweight-only
#                    contract: its tag-object SHA never equals the commit), gh is never called
#   - inconclusive:  a failing lookup refuses with a printed reason, gh is never called
# No secrets anywhere: origin is a local bare repo, gh is a PATH stub that records calls.
set -uo pipefail
cd "$(dirname "$0")/../.."
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
P=0; F=0
ok() { if [ "$2" = "$3" ]; then P=$((P+1)); echo "ok   $1"; else F=$((F+1)); echo "FAIL $1 (got $2 want $3)"; fi; }

# --- extract the publish-android "Publish reviewed build" run block from release.yml ---
awk '
  /^  publish-android:/ { injob=1 }
  injob && /- name: Publish reviewed build/ { instep=1 }
  instep && /run: \|/ { inrun=1; next }
  inrun && /^          / { print substr($0, 11); next }
  inrun && /^$/ { next }
  inrun { exit }
' .github/workflows/release.yml > "$W/block.sh"
grep -q 'set -euo pipefail' "$W/block.sh" || { echo "FAIL could not extract the publish block"; exit 1; }
grep -q 'gh release create' "$W/block.sh" || { echo "FAIL extracted block is not the publish step"; exit 1; }

# --- fixture: work repo with origin = local bare repo; gh stub ---
mkdir "$W/bin"
cat > "$W/bin/gh" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$GH_CALLS"
STUB
chmod +x "$W/bin/gh"
git init -q --bare "$W/remote.git"
git init -q "$W/work"
cd "$W/work"
git -c user.name=t -c user.email=t@t commit -q --allow-empty -m c1
SHA1=$(git rev-parse HEAD)
git -c user.name=t -c user.email=t@t commit -q --allow-empty -m c2
SHA2=$(git rev-parse HEAD)
git checkout -q "$SHA1"
git remote add origin "$W/remote.git"
git push -q origin HEAD:refs/heads/test-head
echo x > app.apk
echo "v9.9.9 test notes" > release-notes-app.md
export PATH="$W/bin:$PATH" GH_CALLS="$W/gh-calls" TAG=zephyr-android-v9.9.9 GITHUB_SHA="$SHA1" APK=app.apk GH_TOKEN=dummy
: > "$GH_CALLS"

# --- case 1: fresh tag - ordinary absence must NOT trip errexit/pipefail ---
out=$(bash "$W/block.sh" 2>&1); rc=$?
ok "fresh tag: publish block completes" "$rc" 0
tsha=$(git ls-remote --tags "$W/remote.git" "refs/tags/$TAG" | awk '{print $1}')
ok "fresh tag: reserved post-verification at gated SHA" "$tsha" "$SHA1"
ok "fresh tag: gh release create called" "$(grep -c 'release create' "$GH_CALLS")" 1
printf '%s' "$out" | grep -q 'tag reserved after artifact verification'; ok "fresh tag: reservation reported" "$?" 0

# --- case 2: same-SHA retry - tag already at the gated commit, no delete or overwrite ---
: > "$GH_CALLS"
out=$(bash "$W/block.sh" 2>&1); rc=$?
ok "same-SHA: publish block completes" "$rc" 0
printf '%s' "$out" | grep -q 'same-SHA retry'; ok "same-SHA: retry path reported" "$?" 0
ok "same-SHA: gh release create still called" "$(grep -c 'release create' "$GH_CALLS")" 1
tsha=$(git ls-remote --tags "$W/remote.git" "refs/tags/$TAG" | awk '{print $1}')
ok "same-SHA: tag untouched at gated SHA" "$tsha" "$SHA1"

# --- case 3: wrong-SHA tag refuses, gh never called ---
git push -q "$W/remote.git" ":refs/tags/$TAG"
git tag -d "$TAG" >/dev/null
git tag "$TAG" "$SHA2"
git push -q "$W/remote.git" "refs/tags/$TAG:refs/tags/$TAG"
git tag -d "$TAG" >/dev/null
: > "$GH_CALLS"
out=$(bash "$W/block.sh" 2>&1); rc=$?
ok "wrong-SHA: publish block refuses" "$rc" 1
printf '%s' "$out" | grep -q 'REFUSED'; ok "wrong-SHA: refusal is explicit" "$?" 0
ok "wrong-SHA: gh never called" "$(grep -c 'release create' "$GH_CALLS")" 0
git push -q "$W/remote.git" ":refs/tags/$TAG"

# --- case 3b: annotated tag AT the gated commit refuses (lightweight-only contract), gh never called ---
git tag -a -m annotated "$TAG" "$SHA1"
git push -q "$W/remote.git" "refs/tags/$TAG:refs/tags/$TAG"
git tag -d "$TAG" >/dev/null
: > "$GH_CALLS"
out=$(bash "$W/block.sh" 2>&1); rc=$?
ok "annotated: publish block refuses (lightweight-only contract)" "$rc" 1
printf '%s' "$out" | grep -q 'REFUSED'; ok "annotated: refusal is explicit" "$?" 0
ok "annotated: gh never called" "$(grep -c 'release create' "$GH_CALLS")" 0
git push -q "$W/remote.git" ":refs/tags/$TAG"

# --- case 4: inconclusive lookup refuses with a printed reason, gh never called ---
git remote set-url origin "$W/does-not-exist.git"
: > "$GH_CALLS"
out=$(bash "$W/block.sh" 2>&1); rc=$?
ok "inconclusive: publish block refuses" "$rc" 1
printf '%s' "$out" | grep -q 'REFUSED: could not verify tag state'; ok "inconclusive: refusal names the failed lookup" "$?" 0
ok "inconclusive: gh never called" "$(grep -c 'release create' "$GH_CALLS")" 0

echo "RESULT: $P PASS $F FAIL"
[ $F -eq 0 ]
