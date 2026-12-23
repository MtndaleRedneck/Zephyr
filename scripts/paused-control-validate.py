#!/usr/bin/env python3
"""Validate and classify the isolated Paused control run on the runner. Fail closed.
Reads raw files from --raw, writes only fixed-vocabulary lines to --out. Never echoes raw text.
Exit 0 only for COMPLETE_POSITIVE. Exit 1 otherwise (including valid-but-negative categories)."""
import argparse, os, re, sys

MAX_BYTES = 1 << 20      # per stream
MAX_ROWS = 20000
LINE = re.compile(r'^\s*(\d{10}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEF])\s+([A-Za-z0-9_.]+)\s*:\s(.*)$')
BEGIN = re.compile(r'phase=BEGIN;uid=(\d+)')
RET = re.compile(r'phase=ACTION_RETURN;handled=(true|false)')
END = re.compile(r'phase=END;receipt=(EXACT|NONE_RECORDED|MULTIPLE|DIFFERENT);ledger=(AT_SELECTED|BELOW_SELECTED|ABOVE_SELECTED)')

def main():
    a = argparse.ArgumentParser()
    for k in ('raw', 'out', 'pkg', 't0', 't1', 'instrument-status', 'main-status', 'events-status'):
        a.add_argument('--' + k, required=True)
    o = a.parse_args()
    lines = []
    def done(verdict, **extra):
        lines.append('VERDICT=' + verdict)
        for k, v in extra.items():
            lines.append('%s=%s' % (k, v))
        with open(o.out, 'w') as f:
            f.write('\n'.join(lines) + '\n')
        sys.exit(0 if verdict == 'COMPLETE_POSITIVE' else 1)
    def bad(code):
        done('INCOMPLETE:' + code)
    try:
        t0, t1 = float(o.t0), float(o.t1)
    except ValueError:
        bad('CLOCK')
    if o.instrument_status != '0' and o.instrument_status != '1':
        bad('INSTRUMENT_TIMEOUT_OR_ADB')
    if o.main_status != '0' or o.events_status != '0':
        bad('DUMP_STATUS')
    def read(name):
        p = os.path.join(o.raw, name)
        if not os.path.isfile(p):
            bad('MISSING_' + name.split('.')[0].upper())
        if os.path.getsize(p) >= MAX_BYTES:
            bad('CLIPPED_' + name.split('.')[0].upper())
        data = open(p, 'rb').read()
        if b'\x00' in data:
            bad('NUL_' + name.split('.')[0].upper())
        rows = data.decode('utf-8', 'replace').splitlines()
        if len(rows) >= MAX_ROWS:
            bad('CLIPPED_' + name.split('.')[0].upper())
        return rows
    for e in ('main.err', 'events.err', 'instrument.err'):
        p = os.path.join(o.raw, e)
        if os.path.isfile(p) and os.path.getsize(p) > 0:
            bad('STDERR_' + e.split('.')[0].upper())
    ins = read('instrument.out')
    ok1 = [l for l in ins if l.strip() == 'OK (1 test)']
    fails = [l for l in ins if l.startswith('FAILURES!!!') or 'INSTRUMENTATION_FAILED' in l or 'Process crashed' in l]
    main_rows = read('main.txt')
    ev_rows = read('events.txt')
    # main: parse only PausedShadeControl rows. Any row that does not parse or has another tag is malformed.
    recs = []
    for l in main_rows:
        if not l.strip() or l.startswith('--------- beginning'):
            continue
        m = LINE.match(l)
        if not m or m.group(5) != 'PausedShadeControl':
            bad('MAIN_MALFORMED')
        recs.append((float(m.group(1)), m.group(2), m.group(3), m.group(6)))
    for r in recs:
        if not (t0 - 1 <= r[0] <= t1 + 1):
            bad('MAIN_OUT_OF_WINDOW')
    phases = []
    for ts, pid, tid, msg in recs:
        for kind, rx in (('BEGIN', BEGIN), ('RET', RET), ('END', END)):
            m = rx.fullmatch(msg)
            if m:
                phases.append((kind, ts, pid, tid, m.groups()))
                break
        else:
            if msg.startswith('phase=UNEXERCISED') or msg == 'phase=ACTION_EXCEPTION':
                done('NOT_EXERCISED_OR_ACTION_EXCEPTION')
            bad('MAIN_UNKNOWN_PHASE')
    kinds = [p[0] for p in phases]
    if kinds != ['BEGIN', 'RET', 'END']:
        bad('PHASE_SEQUENCE')
    if len({(p[2], p[3]) for p in phases}) != 1 or not (phases[0][1] <= phases[1][1] <= phases[2][1]):
        bad('PHASE_THREAD_OR_ORDER')
    uid = phases[0][4][0]
    handled = phases[1][4][0]
    receipt, ledger = phases[2][4]
    ts_begin, ts_end = phases[0][1], phases[2][1]
    # events: only notification_canceled rows for this package and uid, inside [BEGIN, END].
    key_rx = re.compile(r'^\[(\d+)\|' + re.escape(o.pkg) + r'\|(-?\d+)\|null\|' + re.escape(uid) + r',(\d+),')
    in_window, other_in_window = [], 0
    for l in ev_rows:
        if not l.strip() or l.startswith('--------- beginning'):
            continue
        m = LINE.match(l)
        if not m:
            bad('EVENTS_MALFORMED')
        if m.group(5) != 'notification_canceled':
            continue
        ts = float(m.group(1))
        km = key_rx.match(m.group(6))
        if not km:
            continue
        if ts_begin <= ts <= ts_end:
            in_window.append(km.group(3))
    if len(in_window) > 1 and len(set(in_window)) > 1:
        reason2 = 'COMPETING'
    elif in_window.count('2') == 1 and len(in_window) == 1:
        reason2 = 'ONE'
    elif len(in_window) == 0:
        reason2 = 'NONE_RECORDED'
    elif in_window.count('2') > 1:
        reason2 = 'MULTIPLE'
    else:
        reason2 = 'OTHER_REASON_ONLY'
    app_ok = (handled == 'true' and receipt == 'EXACT' and ledger == 'AT_SELECTED' and len(ok1) == 1 and not fails)
    extra = dict(handled=handled, receipt=receipt, ledger=ledger, reason2_in_window=reason2,
                 instrument='OK_1_TEST' if len(ok1) == 1 and not fails else 'NOT_OK')
    if app_ok and reason2 == 'ONE':
        done('COMPLETE_POSITIVE', **extra)
    if app_ok:
        done('APP_POSITIVE_NATIVE_' + reason2, **extra)
    done('APP_NOT_ESTABLISHED', **extra)

if __name__ == '__main__':
    main()
