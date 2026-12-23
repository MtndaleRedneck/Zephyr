#!/usr/bin/env python3
"""Add raw status solely for fixed target/Paused witness; preserve the full ordinary runner."""
from pathlib import Path
import re
import runpy
import sys

HERE = Path(__file__).parent
ALL = runpy.run_path(str(HERE / 'ordinary-qualification-output.py'))
TARGET = runpy.run_path(str(HERE / 'diagnose-ordinary-tail.py'))
ORDER = tuple(c.decode('ascii') for c in ALL['CLASSES'])
REQUIRED_SAF = tuple(k.decode('ascii') for k in sorted(ALL['REQUIRED_SAF']))
AGGREGATE_OK = re.compile(rb"OK \(([1-9][0-9]{0,2}) tests?\)")
FULL_BOUND = 40 * 1024 * 1024
WITHDRAWAL = re.compile(
    rb"(?:^|[ :])(ZE_ORDINARY_WITHDRAWAL observed=TIMEOUT;rows=(READABLE|UNREADABLE);"
    rb"solo=(?:PRESENT|ABSENT|UNKNOWN);stream=(?:PRESENT|ABSENT|UNKNOWN);other=(?:PRESENT|ABSENT|UNKNOWN);"
    rb"controlsAlive=(?:YES|NO|UNKNOWN);streamServing=(?:YES|NO|UNKNOWN);streamOwned=(?:YES|NO|UNKNOWN))$"
)

HANDOFF = re.compile(
    rb"(?:^|[ :])(ZE_ORDINARY_PHONE_HANDOFF phase=(BEFORE_LATE_REPLY|AFTER_EARLY|AFTER_LATE);"
    rb"origin=(?:PC|PHONE|UNKNOWN);folder=(?:EMPTY|CONFIGURED|UNKNOWN);"
    rb"selector=(?:UNIQUE|MISSING|AMBIGUOUS|UNREADABLE);prompt=(?:PRESENT|ABSENT|UNKNOWN);"
    rb"newerRows=(?:PRESENT|ABSENT|UNKNOWN))$"
)


def fixed_handoff(raw):
    candidates = {}
    if raw is not None:
        for row in raw.splitlines():
            if m := HANDOFF.search(row.strip()):
                candidates.setdefault(m[2], []).append(m[1])
    for phase in (b'BEFORE_LATE_REPLY', b'AFTER_EARLY', b'AFTER_LATE'):
        lines = candidates.get(phase, [])
        if len(lines) == 1:
            yield lines[0].decode('ascii')
        else:
            yield 'ZE_ORDINARY_PHONE_HANDOFF phase=' + phase.decode('ascii') + ';observation=' + ('AMBIGUOUS' if lines else 'NOT_CAPTURED')


def fixed_withdrawal(raw):
    rows = [] if raw is None else [r[1] for line in raw.splitlines() if (r := WITHDRAWAL.search(line.strip()))]
    if len(rows) == 1:
        return rows[0].decode('ascii')
    return 'ZE_ORDINARY_WITHDRAWAL observed=' + ('AMBIGUOUS' if rows else 'NOT_CAPTURED')



def prepare(destination):
    original = Path('scripts/instrumented.sh').read_text()
    classes = re.search(r'^CLASSES="\n(.*?)\n"$', original, re.M | re.S)
    if classes is None or tuple(classes[1].splitlines()) != ORDER or len(set(ORDER)) != len(ORDER):
        raise SystemExit(2)
    for klass, expected in TARGET['METHODS'].items():
        name = klass.split('.')[-1]
        text = Path(f'android/src/androidTest/java/com/bingemote/{name}.kt').read_text()
        if tuple(re.findall(r'@Test\s+fun\s+(\w+)\(', text)) != expected:
            raise SystemExit(2)
    anchor = 'com.zephyr.remote.StreamControlsCardTest) RAWFLAG='
    if original.count(anchor) != 1 or original.count('ORDINARY CLASS DRIVER: transport failure') != 1:
        raise SystemExit(2)
    replacement = 'com.zephyr.remote.StreamControlsCardTest|' + '|'.join(TARGET['METHODS']) + ') RAWFLAG='
    logger = 'FgBindBackground:I AndroidRuntime:E'
    if original.count(logger) != 1:
        raise SystemExit(2)
    Path(destination).write_text(original.replace(anchor, replacement, 1)
                                .replace(logger, logger + ' ZephyrWaitProbe:I ZephyrMoviesProbe:I', 1))


def captures(klass):
    p = Path('instrument-results') / (klass + '.txt')
    if p.is_file() and p.stat().st_size <= TARGET['BOUND']:
        return p.read_bytes()
    return None


def project(path):
    trace = Path(path)
    if not trace.is_file() or trace.stat().st_size > FULL_BOUND:
        print('ZE_ORDINARY_FULL witness=TRACE_UNAVAILABLE')
        return 3
    rows = trace.read_bytes().splitlines()
    clean = [row.strip() for row in rows]
    old_report, old_green = ALL['summarize'](rows)
    print(old_report)
    passed = old_green
    headings = {b'=== ' + k.encode('ascii') + b' ===': k for k in ORDER}
    sequence = tuple(headings[row] for row in clean if row in headings)
    order_ok = sequence == ORDER
    passed &= order_ok
    print('ZE_ORDINARY_FULL inventory=' + ('EXACT' if order_ok else 'MISMATCH') + f';expected={len(ORDER)};started={len(sequence)}')
    transport = set()
    aggregate = set()
    active = None
    for line in clean:
        if line in headings:
            active = headings[line]
        elif active is not None:
            if line == b'ORDINARY CLASS DRIVER: transport failure':
                transport.add(active)
            if line == b'SUITE FAIL: ' + active.encode('ascii'):
                aggregate.add(active)
    for klass in ORDER:
        raw = captures(klass)
        total = 'NA'
        n = sequence.count(klass)
        if n != 1:
            verdict = 'CLASS_NOT_RUN' if n == 0 else 'DUPLICATE_CLASS'
        elif klass in transport:
            verdict = 'TRANSPORT_AND_AGGREGATE' if klass in aggregate else 'TRANSPORT'
        elif raw is None:
            verdict = 'CAPTURE_UNAVAILABLE'
        else:
            lines = [r.strip() for r in raw.splitlines()]
            explicit = any(r == b'FAILURES!!!' or TARGET['ORDINARY_TEST_FAILURE'].fullmatch(r) for r in lines)
            driver = any(r.startswith((b'INSTRUMENTATION_FAILED', b'INSTRUMENTATION_RESULT: shortMsg=', b'Process crashed')) for r in lines)
            counts = [int(m[1]) for r in lines if (m := AGGREGATE_OK.fullmatch(r))]
            if explicit:
                verdict = 'TEST_FAILURE_AGGREGATE'
            elif driver:
                verdict = 'RUNNER_FAILURE_AGGREGATE'
            elif klass in aggregate or len(counts) != 1:
                verdict = 'MISSING_OR_AMBIGUOUS_OK'
            else:
                verdict, total = 'PASS', str(counts[0])
        print(f'ZE_ORDINARY_FULL class={klass};ordinary={verdict};count={total}')
        passed &= verdict == 'PASS'
    for full in REQUIRED_SAF:
        expected = b'REQUIRED PASSED: ' + full.encode('ascii')
        done = clean.count(expected) == 1
        passed &= done
        print(f'ZE_ORDINARY_FULL saf={full};result=' + ('PASS' if done else 'NOT_CONFIRMED'))
    for klass in TARGET['METHODS']:
        raw = captures(klass)
        result, method, category = (TARGET['summarize'](klass, raw, klass in transport) if raw is not None else ('FAIL', 'NONE', 'NAMED_START'))
        passed &= result == 'PASS'
        print(f'ZE_ORDINARY_FULL target={klass};result={result};method={method};category={category}')
    print(fixed_withdrawal(captures(TARGET['MATRIX'])))
    for line in fixed_handoff(captures(TARGET['MOVIES'])):
        print(line)
    return 0 if passed else 3


if __name__ == '__main__':
    action, target = sys.argv[1:]
    if action == 'prepare':
        prepare(target)
    elif action == 'project':
        sys.exit(project(target))
    else:
        sys.exit(2)
