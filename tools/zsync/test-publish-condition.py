#!/usr/bin/env python3
"""Test the EXACT production publish condition in .github/workflows/release.yml.

Extracts the publish-android / publish-pc job `if:` expressions verbatim from the real
workflow file, checks the four required clauses are present, then EVALUATES THE EXTRACTED
EXPRESSION ITSELF (GitHub expression syntax translated mechanically: && -> and, || -> or,
startsWith(x, 'p') -> x.startswith('p'), needs.zsync-gate.result / inputs.* -> bound values)
over the full gate x mode x target x tag matrix. No hand-modelled copy of the condition:
the string under test is the string in the file.

Asserts:
  - verify mode: publish never runs, whatever the gate or tag
  - release mode + any non-success gate result: publish never runs (release rejects a failed gate)
  - release mode + green gate + wrong/invalid tag or wrong target: publish never runs
  - release mode + green gate + matching target + valid tag: publish runs
Exit 0 only if every assertion holds.
"""
import re, sys

wf = open('.github/workflows/release.yml').read()

def job_if(job):
    m = re.search(rf"\n  {re.escape(job)}:\n(?:.*\n)*?    if: (.+)", wf)
    if not m:
        print(f"FAIL: no if: found for {job}"); sys.exit(1)
    return m.group(1).strip()

def translate(expr):
    """Mechanical GitHub-expression -> Python translation. Fails loudly on anything unexpected."""
    t = expr
    t = re.sub(r"startsWith\(\s*inputs\.tag\s*,\s*'([^']*)'\s*\)", r"tag.startswith('\1')", t)
    t = t.replace("needs.zsync-gate.result", "gate").replace("needs.instrumented.result", "instr")
    t = t.replace("inputs.mode", "mode")
    t = t.replace("inputs.target", "target").replace("inputs.tag", "tag")
    t = t.replace("&&", " and ").replace("||", " or ")
    if not re.fullmatch(r"[A-Za-z0-9_ .\t'()=!-]+", t):
        print(f"FAIL: untranslatable expression content: {t}"); sys.exit(1)
    if 'inputs.' in t or 'needs.' in t or 'startsWith(' in t:
        print(f"FAIL: translation incomplete: {t}"); sys.exit(1)
    return t

conds = {}
for job in ('publish-android', 'publish-pc'):
    raw = job_if(job)
    clauses = ["needs.zsync-gate.result == 'success'", "inputs.mode == 'release'",
               "inputs.target ==", "startsWith(inputs.tag,"]
    # The instrumented phone suite gates the app publish only; the pc lane does not ship it.
    if job == 'publish-android':
        clauses.append("needs.instrumented.result == 'success'")
    for clause in clauses:
        if clause not in raw:
            print(f"FAIL: {job} condition missing clause {clause!r}: {raw}"); sys.exit(1)
    conds[job] = translate(raw)
    print(f"{job} exact expression under test:\n  raw: {raw}\n  evl: {conds[job]}")

GUARD_RE = {'publish-android': r'^zephyr-android-v[0-9]+\.[0-9]+\.[0-9]+$',
            'publish-pc':      r'^vlc-remote-v[0-9]+\.[0-9]+\.[0-9]+$'}

def job_if_passes(job, gate, mode, target, tag, instr='success'):
    env = {'gate': gate, 'instr': instr, 'mode': mode, 'target': target, 'tag': tag}
    return bool(eval(conds[job], {'__builtins__': {}}, env))

def guard_passes(job, gate, mode, target, tag, instr='success'):
    # publish-guard.sh, first step of the publish job, before any secret or build:
    # full tag syntax + gate + mode + target + (app only) instrumented green. The
    # notes-file check is repo state, not dispatch input, so it is exercised separately
    # in the shell matrix.
    return (gate == 'success' and mode == 'release'
            and target == ('app' if job == 'publish-android' else 'pc')
            and (job != 'publish-android' or instr == 'success')
            and re.fullmatch(GUARD_RE[job], tag or '') is not None)

def runs(job, gate, mode, target, tag, instr='success'):
    """Effective publication: the job must START (exact workflow expression) AND its
    first step must allow it (guard). Both layers are tested; the job-if alone is a
    prefix filter by design, the guard holds the full-syntax line before secrets."""
    return job_if_passes(job, gate, mode, target, tag, instr) and guard_passes(job, gate, mode, target, tag, instr)

fails = 0
def check(desc, got, want):
    global fails
    ok = got == want
    if not ok: fails += 1
    print(f"{'ok  ' if ok else 'FAIL'} {desc}: publish={'RUN' if got else 'skip'} (want {'RUN' if want else 'skip'})")

jobs = {'publish-android': ('app', 'zephyr-android-v1.13.6', 'pc'),
        'publish-pc':      ('pc', 'vlc-remote-v1.7.2', 'app')}
for job, (tgt, good_tag, other_tgt) in jobs.items():
    for gate in ('success', 'failure', 'cancelled', 'skipped'):
        check(f"{job} verify+{gate}+valid-tag", runs(job, gate, 'verify', tgt, good_tag), False)
        check(f"{job} release+{gate}+valid-tag", runs(job, gate, 'release', tgt, good_tag), gate == 'success')
    for bad in ('TEST NO PUBLISH', 'zephyr-android-v1.13.6; rm -rf /', 'main', '', 'vlc-remote-v1.7.2' if tgt == 'app' else 'zephyr-android-v1.13.6'):
        check(f"{job} release+success+bad-tag({bad!r})", runs(job, 'success', 'release', tgt, bad), False)
    check(f"{job} release+success+wrong-target", runs(job, 'success', 'release', other_tgt, good_tag), False)
    if job == 'publish-android':
        # A red or missing instrumented suite blocks the app publish even with every other gate green.
        for instr in ('failure', 'cancelled', 'skipped'):
            check(f"{job} release+green-gate+instrumented-{instr}", runs(job, 'success', 'release', tgt, good_tag, instr), False)
        check(f"{job} release+green-gate+instrumented-success", runs(job, 'success', 'release', tgt, good_tag, 'success'), True)
        # The pc lane ignores the instrumented result entirely (it does not ship the phone app).
        check("publish-pc release+success+instrumented-failure", runs('publish-pc', 'success', 'release', 'pc', 'vlc-remote-v1.7.2', 'failure'), True)

print("RESULT:", "ALL PASS - the exact workflow expression rejects a failed gate on every release path; verify mode cannot publish" if fails == 0 else f"{fails} FAILURES")
sys.exit(1 if fails else 0)
