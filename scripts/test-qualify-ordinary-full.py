#!/usr/bin/env python3
"""Check actual generated runner and fixed qualification against synthetic ADB sessions."""
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent
full = runpy.run_path(str(ROOT / 'scripts/qualify-ordinary-full.py'))
expected = full['ORDER']
sample = (b'ZE_ORDINARY_PHONE_HANDOFF phase=AFTER_LATE;origin=PHONE;folder=EMPTY;selector=UNIQUE;'
          b'prompt=PRESENT;newerRows=ABSENT')
assert list(full['fixed_handoff'](b'I ZephyrMoviesProbe: ' + sample))[-1] == sample.decode()
assert list(full['fixed_handoff'](sample + b' extra raw output'))[-1].endswith('NOT_CAPTURED')
assert list(full['fixed_handoff'](sample + b'\n' + sample))[-1].endswith('AMBIGUOUS')
truth = (b'ZE_ORDINARY_WITHDRAWAL observed=TIMEOUT;rows=READABLE;solo=ABSENT;stream=PRESENT;other=ABSENT;'
         b'controlsAlive=NO;streamServing=YES;streamOwned=YES')
assert full['fixed_withdrawal'](b'I ZephyrWaitProbe: ' + truth) == truth.decode()
assert full['fixed_withdrawal'](b'I ZephyrWaitProbe: ' + truth + b' raw-detail').endswith('NOT_CAPTURED')
assert full['fixed_withdrawal'](truth + b'\n' + truth).endswith('AMBIGUOUS')
named = {k: list(names) for k, names in full['TARGET']['METHODS'].items()}
paused = full['ALL']['CLASS'].decode()
named[paused] = [n.decode() for n in full['ALL']['NAMES']]
for required in full['REQUIRED_SAF']:
    klass, method = required.split('#')
    named.setdefault(klass, []).append(method)
FAKE = '''import json, os, sys
from pathlib import Path
args = sys.argv[1:]
klass = args[args.index('class')+1]
with open(os.environ['CALLS'], 'a') as f: f.write(klass+'\\n')
manifest = json.loads(Path(os.environ['MANIFEST']).read_text())
if klass in manifest:
    assert '-r' in args
    for test in manifest[klass]:
        for code in (1, 0):
            print('INSTRUMENTATION_STATUS: class='+klass)
            print('INSTRUMENTATION_STATUS: test='+test)
            print('INSTRUMENTATION_STATUS_CODE: '+str(code))
    print('INSTRUMENTATION_CODE: -1')
else:
    assert '-r' not in args
print('MOCK_PRIVATE_CONTENT_NEVER_EMITTED')
if klass == os.environ.get('AGGREGATE_FAIL'):
    print('FAILURES!!!')
    print('Tests run: 1, Failures: 1')
else:
    n = 14 if klass == 'com.zephyr.remote.HostedShadeWriterLifecycleTest' else len(manifest.get(klass, ['method']))
    print('OK (' + str(n) + (' tests)' if n != 1 else ' test)'))
'''
with tempfile.TemporaryDirectory(prefix='zephyr-check-full-') as d:
    base = Path(d)
    sources = [
        'scripts/instrumented.sh', 'scripts/qualify-ordinary-full.sh', 'scripts/qualify-ordinary-full.py',
        'scripts/ordinary-qualification-output.py', 'scripts/diagnose-ordinary-tail.py',
        *(f'android/src/androidTest/java/com/bingemote/{klass.split(".")[-1]}.kt' for klass in full['TARGET']['METHODS']),
    ]
    for rel in sources:
        path = base / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / rel, path)
    mock = base / 'fake.py'
    mock.write_text(FAKE)
    (base / 'adb').write_text('#!/bin/sh\nif [ "$1 $2 $3" = "shell am instrument" ]; then exec python3 "$MOCK" "$@"; fi\nexit 0\n')
    (base / 'adb').chmod(0o700)
    (base / 'sleep').write_text('#!/bin/sh\nexit 0\n')
    (base / 'sleep').chmod(0o700)
    manifest = base / 'manifest.json'
    manifest.write_text(json.dumps(named))
    calls = base / 'calls.txt'
    prior_failure = expected[4]
    for fault in ('', prior_failure):
        calls.write_text('')
        env = dict(os.environ, PATH=str(base) + ':' + os.environ['PATH'], RUNNER_TEMP=str(base),
                   CALLS=str(calls), MANIFEST=str(manifest), MOCK=str(mock), AGGREGATE_FAIL=fault)
        proc = subprocess.run(['bash', 'scripts/qualify-ordinary-full.sh'], env=env, cwd=base,
                              capture_output=True, text=True, timeout=40)
        assert tuple(calls.read_text().splitlines()) == expected
        assert proc.returncode == (1 if fault else 0), (proc.returncode, proc.stdout)
        assert proc.stderr == ''
        assert 'MOCK_PRIVATE_CONTENT_NEVER_EMITTED' not in proc.stdout
        lines = proc.stdout.splitlines()
        class_lines = [line for line in lines if line.startswith('ZE_ORDINARY_FULL class=')]
        assert len(class_lines) == len(expected)
        assert all(f'class={klass};ordinary=' + ('TEST_FAILURE_AGGREGATE' if klass == fault else 'PASS') in line
                   for klass, line in zip(expected, class_lines))
        assert f'inventory=EXACT;expected={len(expected)};started={len(expected)}' in proc.stdout
        assert len([line for line in lines if line.startswith('ZE_ORDINARY_FULL saf=') and line.endswith('result=PASS')]) == len(full['REQUIRED_SAF'])
        assert 'stopRecovery=PASS;boundedDetach=PASS;exactReceipt=PASS' in proc.stdout
        assert len([line for line in lines if line.startswith('ZE_ORDINARY_FULL target=') and 'result=PASS;method=ALL;' in line]) == 2
        assert 'ZE_ORDINARY_WITHDRAWAL observed=NOT_CAPTURED' in lines
        assert len([line for line in lines if line.startswith('ZE_ORDINARY_PHONE_HANDOFF phase=') and line.endswith('NOT_CAPTURED')]) == 3
        assert lines[-1] == ('ZE_ORDINARY_FULL overall=FAIL' if fault else 'ZE_ORDINARY_FULL overall=PASS')
        assert not (base / 'instrument-results').exists()
        assert not list(base.glob('zephyr-full.*'))
print(f'Full runner fake-ADB: {len(expected)} ordered classes, four SAF targets, three Paused targets, two named classes; pass and aggregate fail closed with no raw output.')
