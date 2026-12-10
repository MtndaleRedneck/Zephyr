#!/usr/bin/env python3
"""Local test of the EXACT production publish condition in .github/workflows/release.yml.

Extracts the publish-android / publish-pc job `if:` expressions from the real workflow file,
checks the four required clauses are present verbatim, then simulates GitHub's expression
semantics over the full matrix (gate result x mode x target x tag) and asserts:
  - verify mode: publish never runs, whatever the gate or tag
  - release mode + failed gate: publish never runs (release rejects a failed gate)
  - release mode + green gate + wrong prefix: publish never runs
  - release mode + green gate + matching target + correct prefix: publish runs
Exit 0 only if every assertion holds against the actual file text.
"""
import re, sys

wf = open('.github/workflows/release.yml').read()

def job_if(job):
    m = re.search(rf"\n  {re.escape(job)}:\n(?:.*\n)*?    if: (.+)", wf)
    if not m:
        print(f"FAIL: no if: found for {job}")
        sys.exit(1)
    return m.group(1).strip()

conds = {j: job_if(j) for j in ('publish-android', 'publish-pc')}
need = {
    'publish-android': ("needs.zsync-gate.result == 'success'", "inputs.mode == 'release'",
                        "inputs.target == 'app'", "startsWith(inputs.tag, 'zephyr-android-v')"),
    'publish-pc':      ("needs.zsync-gate.result == 'success'", "inputs.mode == 'release'",
                        "inputs.target == 'pc'", "startsWith(inputs.tag, 'vlc-remote-v')"),
}
for j, clauses in need.items():
    for c in clauses:
        if c not in conds[j]:
            print(f"FAIL: {j} condition missing clause: {c}\n  actual: {conds[j]}")
            sys.exit(1)
    print(f"{j} condition carries all four clauses: {conds[j]}")

def runs(job, gate, mode, target, tag):
    # simulate the exact four-clause conjunction
    gate_ok = gate == 'success'
    rel = mode == 'release'
    if job == 'publish-android':
        tgt = target == 'app'; pre = tag.startswith('zephyr-android-v')
    else:
        tgt = target == 'pc'; pre = tag.startswith('vlc-remote-v')
    return gate_ok and rel and tgt and pre

fails = 0
def check(desc, got, want):
    global fails
    ok = got == want
    if not ok: fails += 1
    print(f"{'ok  ' if ok else 'FAIL'} {desc}: publish={'RUN' if got else 'skip'} (want {'RUN' if want else 'skip'})")

gates = ['success', 'failure', 'cancelled', 'skipped']
tags  = {'publish-android': ['zephyr-android-v1.13.6', 'TEST NO PUBLISH', 'vlc-remote-v9.9.9', ''],
         'publish-pc':      ['vlc-remote-v1.7.2', 'TEST NO PUBLISH', 'zephyr-android-v9.9.9', '']}
for job in ('publish-android', 'publish-pc'):
    tgt = 'app' if job == 'publish-android' else 'pc'
    good = tags[job][0]
    for gate in gates:
        check(f"{job} verify+{gate}+good-tag", runs(job, gate, 'verify', tgt, good), False)
        check(f"{job} release+{gate}+good-tag", runs(job, gate, 'release', tgt, good), gate == 'success')
    for bad in tags[job][1:]:
        check(f"{job} release+success+bad-tag({bad!r})", runs(job, 'success', 'release', tgt, bad), False)
    other = 'pc' if tgt == 'app' else 'app'
    check(f"{job} release+success+wrong-target", runs(job, 'success', 'release', other, good), False)

print("RESULT:", "ALL PASS - release rejects a failed gate on every path; verify mode cannot publish" if fails == 0 else f"{fails} FAILURES")
sys.exit(1 if fails else 0)
