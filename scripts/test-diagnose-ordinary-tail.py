#!/usr/bin/env python3
"""Verify the actual slice wrapper, runner files, and fixed projection using fake ADB."""
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

SOURCE = Path(__file__).resolve().parent.parent
os.environ['PYTHONDONTWRITEBYTECODE'] = '1'
import sys
sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location('projector', SOURCE / 'scripts/diagnose-ordinary-tail.py')
projector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(projector)

ADB = '''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
args = sys.argv[1:]
if args[:3] != ['shell', 'am', 'instrument']:
    sys.exit(0)
name = args[args.index('class') + 1]
with open(os.environ['CALLS'], 'a') as out:
    out.write(name + '\\n')
manifest = json.loads(Path(os.environ['MANIFEST']).read_text())
if name not in manifest:
    assert '-r' not in args
    if name == os.environ.get('FAKE_PREDECESSOR'):
        print('FAILURES!!!')
        print('Tests run: 1,  Failures: 1')
    else:
        print('OK (1 test)')
    sys.exit(0)
assert '-r' in args
for method in manifest[name]:
    for code in [1, -2 if method == os.environ.get('FAKE_FAILURE') else 0]:
        print('INSTRUMENTATION_STATUS: class=' + name)
        print('INSTRUMENTATION_STATUS: test=' + method)
        if code == -2:
            print('INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: B accepted')
            print('UNSAFE_RAW_MARKER')
        print('INSTRUMENTATION_STATUS_CODE: ' + str(code))
print('INSTRUMENTATION_CODE: -1')
if os.environ.get('FAKE_FAILURE') in manifest[name]:
    print('FAILURES!!!')
else:
    print('OK (%s)' % ('1 test' if len(manifest[name]) == 1 else f'{len(manifest[name])} tests'))
'''

with tempfile.TemporaryDirectory(prefix='zephyr-verify-slice-') as d:
    import json
    base = Path(d)
    for rel in (
        'scripts/instrumented.sh', 'scripts/diagnose-ordinary-tail.sh', 'scripts/diagnose-ordinary-tail.py',
        *(f'android/src/androidTest/java/com/bingemote/{klass.split(".")[-1]}.kt' for klass in projector.METHODS),
    ):
        dest = base / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(SOURCE / rel, dest)
    (base / 'adb').write_text(ADB)
    (base / 'adb').chmod(0o700)
    (base / 'sleep').write_text('#!/bin/sh\nexit 0\n')
    (base / 'sleep').chmod(0o700)
    manifest = base / 'manifest.json'
    manifest.write_text(json.dumps(projector.METHODS))
    calls = base / 'calls.txt'
    env = dict(os.environ, PATH=str(base) + ':' + os.environ['PATH'], RUNNER_TEMP=str(base),
               CALLS=str(calls), MANIFEST=str(manifest))
    movie_method = projector.METHODS[projector.MOVIES][0]
    predecessor = projector.ORDER[4]
    for fail, precursor in (('', ''), (movie_method, ''), ('', predecessor)):
        calls.write_text('')
        result = subprocess.run(['bash', 'scripts/diagnose-ordinary-tail.sh'], env=dict(env, FAKE_FAILURE=fail, FAKE_PREDECESSOR=precursor),
                                cwd=base, capture_output=True, text=True, timeout=20)
        assert tuple(calls.read_text().splitlines()) == projector.ORDER
        assert result.returncode == (1 if fail or precursor else 0), (result.returncode, result.stdout)
        movie = f'result=FAIL;method={movie_method};category=NEWER_RESULT' if fail else 'result=PASS;method=ALL;category=NONE'
        red = bool(fail or precursor)
        states = ['ZE_ORDINARY_CONDITION script=' + ('FAIL' if red else 'PASS')]
        for klass in projector.ORDER:
            condition = 'TEST_FAILURE_AGGREGATE' if klass == precursor or (fail and klass == projector.MOVIES) else 'PASS'
            states.append('ZE_ORDINARY_CONDITION class=' + klass.split('.')[-1] + ';ordinary=' + condition)
        assert result.stdout.splitlines() == states + [
            'ZE_ORDINARY_TAIL class=MoviesStaleLoadTest;' + movie,
            'ZE_ORDINARY_TAIL class=NotificationTapMatrixTest;result=PASS;method=ALL;category=NONE',
            'ZE_ORDINARY_TAIL overall=' + ('FAIL' if red else 'PASS'),
        ]
        assert result.stderr == ''
        assert not (base / 'instrument-results').exists()
        assert not tuple(base.glob('zephyr-tail.*'))
print('Exact slice runner fake-ADB pass and named failure projection verified')
