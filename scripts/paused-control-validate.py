#!/usr/bin/env python3
"""Validate and classify the isolated Paused control run on the runner. Fail closed.
Reads raw files from --raw, writes only fixed-vocabulary lines to --out. Never echoes raw text.
Exit 0 only for COMPLETE_POSITIVE. Exit 1 otherwise (including valid but negative categories)."""
import argparse, os, re, sys
from decimal import Decimal

MAX_BYTES = 1 << 20
MAX_ROWS = 20000
USER = "0"
NOTIF_ID = "4101"
# Android 14 threadtime with epoch and usec: epoch seconds field is exactly 19 columns (%19lld), then 6 decimals.
ROW = re.compile(r"^(?=[ 0-9]{19}\.) *([1-9][0-9]{8,11}\.[0-9]{6}) +([0-9]+) +([0-9]+) +([VDIWEF]) +(PausedShadeControl|notification_canceled) *: ([^\r\n]*)$")
HEADER = re.compile(r"--------- (?:beginning of|switch to) (main|events)")
TRANSCRIPT = re.compile(r"\n?com\.zephyr\.remote\.PausedShadeAccessibilityControlTest:\.\n\nTime: [0-9]+(?:[.,][0-9]+)?\n\nOK \(1 test\)\n\n\nINSTRUMENT_EXIT=0")
RECEIPT = "PausedControl remote=%s:OK"
BEGIN = re.compile(r"phase=BEGIN;uid=(0|[1-9][0-9]{0,9})")
RET = re.compile(r"phase=ACTION_RETURN;handled=(true|false)")
END = re.compile(r"phase=END;receipt=(EXACT|NONE_RECORDED|MULTIPLE|DIFFERENT);ledger=(AT_SELECTED|BELOW_SELECTED|ABOVE_SELECTED)")
I32 = r"(?:0|-?[1-9][0-9]{0,9})"
CANCELED = re.compile(r"\[([^,\[\]\r\n]+)," + ",".join("(%s)" % I32 for _ in range(6)) + r",([^,\[\]\r\n]+)\]")


def main():
    a = argparse.ArgumentParser()
    for k in ("raw", "out", "pkg", "t0", "t1", "instrument-status", "main-status", "events-status"):
        a.add_argument("--" + k, required=True)
    o = a.parse_args()
    lines = []

    def done(verdict, **extra):
        lines.append("VERDICT=" + verdict)
        for k, v in extra.items():
            lines.append("%s=%s" % (k, v))
        with open(o.out, "w") as f:
            f.write("\n".join(lines) + "\n")
        sys.exit(0 if verdict == "COMPLETE_POSITIVE" else 1)

    def bad(code):
        done("INCOMPLETE:" + code)

    try:
        t0, t1 = Decimal(o.t0), Decimal(o.t1)
    except Exception:
        bad("CLOCK")
    if o.instrument_status != "0":
        bad("INSTRUMENT_STATUS")
    if o.main_status != "0" or o.events_status != "0":
        bad("DUMP_STATUS")

    def read(name):
        stem = name.split(".")[0].upper()
        p = os.path.join(o.raw, name)
        if not os.path.isfile(p):
            bad("MISSING_" + stem)
        if os.path.getsize(p) >= MAX_BYTES:
            bad("CLIPPED_" + stem)
        data = open(p, "rb").read()
        if b"\x00" in data:
            bad("NUL_" + stem)
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            bad("INVALID_UTF8_" + stem)
        rows = text.split("\n")
        if rows and rows[-1] == "":
            rows.pop()
        elif rows:
            bad("NO_FINAL_LF_" + stem)
        if len(rows) >= MAX_ROWS:
            bad("CLIPPED_" + stem)
        return rows

    for e in ("main.err", "events.err", "instrument.err"):
        p = os.path.join(o.raw, e)
        if not os.path.isfile(p):
            bad("MISSING_STDERR_" + e.split(".")[0].upper())
        if os.path.getsize(p) > 0:
            bad("STDERR_" + e.split(".")[0].upper())

    ins_raw = read("instrument.out")
    # Line endings: either every row is LF-terminated, or every row is CRLF-terminated. Anything else is not clean output.
    crlf = any(l.endswith("\r") for l in ins_raw)
    if crlf and not all(l.endswith("\r") for l in ins_raw):
        ending_ok = False
    else:
        ending_ok = True
    ins = [l[:-1] if crlf else l for l in ins_raw]
    if any("\r" in l for l in ins):
        ending_ok = False
    exit_rows = [l for l in ins if l.startswith("INSTRUMENT_EXIT=")]
    if len(exit_rows) != 1 or ins[-1:] != exit_rows:
        bad("INSTRUMENT_EXIT_FRAME")
    # Ordered, source-derived transcript of a clean single-test pretty `am instrument -w` run (AndroidX runner 1.6.2, JUnit 4.13.2):
    # optional blank, class label with the success dot, blank, locale-formatted Time line, blank, OK summary, exactly two blank rows (JUnit TextListener and AOSP Instrument each add one), exit frame.
    instrument_ok = ending_ok and TRANSCRIPT.fullmatch("\n".join(ins)) is not None

    def framed(rows, buf, tag):
        rows = [r.rstrip("\r") if False else r for r in rows]
        if not rows or rows[-1] != RECEIPT % buf:
            bad("NO_REMOTE_RECEIPT_" + buf.upper())
        rows = rows[:-1]
        out = []
        for r in rows:
            if not r:
                bad("EMPTY_ROW_" + buf.upper())
            h = HEADER.fullmatch(r)
            if h:
                if h[1] != buf:
                    bad("WRONG_HEADER_" + buf.upper())
                continue
            m = ROW.fullmatch(r)
            if not m or m[5] != tag:
                bad("MALFORMED_" + buf.upper())
            out.append((Decimal(m[1]), m[2], m[3], m[6]))
        return out

    main_rows = framed(read("main.txt"), "main", "PausedShadeControl")
    event_rows = framed(read("events.txt"), "events", "notification_canceled")
    for r in main_rows + event_rows:
        if not (t0 - 1 <= r[0] <= t1 + 1):
            bad("OUT_OF_RUN_WINDOW")
    phases = []
    for ts, pid, tid, msg in main_rows:
        for kind, rx in (("BEGIN", BEGIN), ("RET", RET), ("END", END)):
            m = rx.fullmatch(msg)
            if m:
                phases.append((kind, ts, pid, tid, m.groups()))
                break
        else:
            if msg.startswith("phase=UNEXERCISED;reason=") or msg == "phase=ACTION_EXCEPTION":
                done("NOT_EXERCISED_OR_ACTION_EXCEPTION")
            bad("MAIN_UNKNOWN_PHASE")
    if [p[0] for p in phases] != ["BEGIN", "RET", "END"]:
        bad("PHASE_SEQUENCE")
    if len({(p[2], p[3]) for p in phases}) != 1:
        bad("PHASE_THREAD")
    if not (phases[0][1] < phases[1][1] <= phases[2][1]):
        bad("PHASE_ORDER_OR_TIE")
    uid = phases[0][4][0]
    handled = phases[1][4][0]
    receipt, ledger = phases[2][4]
    ts_begin, ts_end = phases[0][1], phases[2][1]
    exact_key = "%s|%s|%s|null|%s" % (USER, o.pkg, NOTIF_ID, uid)
    window_reasons = []
    for ts, pid, tid, msg in event_rows:
        m = CANCELED.fullmatch(msg)
        if not m or any(not -(2 ** 31) <= int(v) < 2 ** 31 for v in m.groups()[1:7]):
            bad("MALFORMED_EVENT_ENVELOPE")
        if m[1] != exact_key:
            continue  # a complete, valid row for some other key (any package) is never counted
        if ts in (ts_begin, ts_end):
            bad("EVENT_TIMESTAMP_TIE")
        if ts_begin < ts < ts_end:
            window_reasons.append(m[2])
    n2 = window_reasons.count("2")
    if not window_reasons:
        reason2 = "NONE_RECORDED"
    elif len(window_reasons) == 1:
        reason2 = "ONE" if n2 == 1 else "OTHER_REASON_ONLY"
    elif n2 == 1:
        reason2 = "ONE_WITH_OTHER_ROWS"
    elif n2 > 1:
        reason2 = "MULTIPLE_REASON2"
    else:
        reason2 = "MULTIPLE_OTHER_REASONS"
    app_ok = handled == "true" and receipt == "EXACT" and ledger == "AT_SELECTED" and instrument_ok
    extra = dict(handled=handled, receipt=receipt, ledger=ledger, reason2_in_window=reason2,
                 instrument="OK_1_TEST" if instrument_ok else "NOT_OK")
    if app_ok and reason2 == "ONE":
        done("COMPLETE_POSITIVE", **extra)
    if app_ok:
        done("APP_POSITIVE_NATIVE_" + reason2, **extra)
    done("APP_NOT_ESTABLISHED", **extra)


if __name__ == "__main__":
    main()
