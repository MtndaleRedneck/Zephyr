#!/usr/bin/env python3
"""Synthetic self-test of paused-control-validate.py. Rows use the Android 14 threadtime epoch/usec shape:
epoch seconds right-aligned in 19 columns. No device needed."""
import os, subprocess, sys, tempfile

PKG = "com.zephyr.remote.debug"
V = os.path.join(os.path.dirname(os.path.abspath(__file__)), "paused-control-validate.py")
BASE = 1766480000


def row(sec_off, usec, pid, tid, tag, msg, pri="I"):
    return "%19d.%06d %5d %5d %s %-22s: %s" % (BASE + sec_off, usec, pid, tid, pri, tag, msg)


def ev(sec_off, usec, key, reason, tail="10,10,0,-1,-1,NULL"):
    return row(sec_off, usec, 900, 910, "notification_canceled", "[%s,%s,%s]" % (key, reason, tail))


KEY = "0|%s|4101|null|10123" % PKG
GOOD_INSTRUMENT = "\ncom.zephyr.remote.PausedShadeAccessibilityControlTest:.\n\nTime: 2.345\n\nOK (1 test)\n\n\nINSTRUMENT_EXIT=0\n"


def good(case_dir):
    w = lambda n, t: open(os.path.join(case_dir, n), "w", newline="").write(t)
    w("instrument.out", GOOD_INSTRUMENT)
    for e in ("instrument.err", "main.err", "events.err"):
        w(e, "")
    main = ["--------- beginning of main",
            row(2, 100000, 50, 60, "PausedShadeControl", "phase=BEGIN;uid=10123"),
            row(2, 150000, 50, 60, "PausedShadeControl", "phase=ACTION_RETURN;handled=true"),
            row(2, 400000, 50, 60, "PausedShadeControl", "phase=END;receipt=EXACT;ledger=AT_SELECTED"),
            "PausedControl remote=main:OK"]
    events = ["--------- beginning of events", ev(2, 200000, KEY, 2), "PausedControl remote=events:OK"]
    w("main.txt", "\n".join(main) + "\n")
    w("events.txt", "\n".join(events) + "\n")


def lines(case_dir, name):
    return open(os.path.join(case_dir, name)).read().split("\n")[:-1]


def put(case_dir, name, rows):
    open(os.path.join(case_dir, name), "w", newline="").write("\n".join(rows) + "\n")


results = []


def run(name, mutate, verdict, rc, ist="0", mst="0", est="0"):
    d = tempfile.mkdtemp()
    good(d)
    mutate(d)
    p = subprocess.run([sys.executable, V, "--raw", d, "--out", d + "/out", "--pkg", PKG, "--t0", "%d.0" % BASE,
                        "--t1", "%d.0" % (BASE + 10), "--instrument-status", ist, "--main-status", mst,
                        "--events-status", est], capture_output=True)
    got = open(d + "/out").readline().strip() if os.path.exists(d + "/out") else "NOFILE"
    ok = got == "VERDICT=" + verdict and p.returncode == rc and not p.stdout and not p.stderr
    results.append(ok)
    if not ok:
        print("FAIL", name, got, p.returncode, p.stderr[:200])


def ev_only(new):
    def f(d):
        put(d, "events.txt", ["--------- beginning of events"] + new + ["PausedControl remote=events:OK"])
    return f


def sub(name, a, b):
    def f(d):
        t = open(os.path.join(d, name)).read()
        assert a in t
        open(os.path.join(d, name), "w", newline="").write(t.replace(a, b, 1))
    return f


run("positive", lambda d: None, "COMPLETE_POSITIVE", 0)
run("none recorded", ev_only([]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("other reason only", ev_only([ev(2, 200000, KEY, 8)]), "APP_POSITIVE_NATIVE_OTHER_REASON_ONLY", 1)
run("one with other rows", ev_only([ev(2, 200000, KEY, 2), ev(2, 250000, KEY, 8)]), "APP_POSITIVE_NATIVE_ONE_WITH_OTHER_ROWS", 1)
run("multiple reason2", ev_only([ev(2, 200000, KEY, 2), ev(2, 250000, KEY, 2)]), "APP_POSITIVE_NATIVE_MULTIPLE_REASON2", 1)
run("multiple other reasons", ev_only([ev(2, 200000, KEY, 8), ev(2, 250000, KEY, 10)]), "APP_POSITIVE_NATIVE_MULTIPLE_OTHER_REASONS", 1)
run("wrong uid ignored", ev_only([ev(2, 200000, "0|%s|4101|null|99999" % PKG, 2)]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("wrong user ignored", ev_only([ev(2, 200000, "10|%s|4101|null|10123" % PKG, 2)]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("wrong notification id ignored", ev_only([ev(2, 200000, "0|%s|7|null|10123" % PKG, 2)]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("tagged key ignored", ev_only([ev(2, 200000, "0|%s|4101|tag|10123" % PKG, 2)]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("outside window", ev_only([ev(5, 200000, KEY, 2)]), "APP_POSITIVE_NATIVE_NONE_RECORDED", 1)
run("tie with BEGIN", ev_only([ev(2, 100000, KEY, 2)]), "INCOMPLETE:EVENT_TIMESTAMP_TIE", 1)
run("tie with END", ev_only([ev(2, 400000, KEY, 2)]), "INCOMPLETE:EVENT_TIMESTAMP_TIE", 1)
run("truncated valid prefix", ev_only([row(2, 200000, 900, 910, "notification_canceled", "[%s,2," % KEY)]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("truncated target payload", ev_only([row(2, 200000, 900, 910, "notification_canceled", "[%s,2,10,10,0,-1,-1]" % KEY)]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("extra tuple field", ev_only([row(2, 200000, 900, 910, "notification_canceled", "[%s,2,10,10,0,-1,-1,99,L]" % KEY)]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("oversize int", ev_only([ev(2, 200000, KEY, 2, "10,10,0,-1,-2147483649,NULL")]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("unpadded header rejected", sub("events.txt", "%19d." % (BASE + 2), "%d." % (BASE + 2)), "INCOMPLETE:MALFORMED_EVENTS", 1)
run("brief format rejected", ev_only(["I/notification_canceled( 900): [%s,2,10,10,0,-1,-1,NULL]" % KEY]), "INCOMPLETE:MALFORMED_EVENTS", 1)
run("wrong tag in events", ev_only([row(2, 200000, 900, 910, "PausedShadeControl", "phase=BEGIN;uid=1")]), "INCOMPLETE:MALFORMED_EVENTS", 1)
run("wrong header", sub("events.txt", "beginning of events", "beginning of main"), "INCOMPLETE:WRONG_HEADER_EVENTS", 1)
run("no remote receipt", sub("main.txt", "PausedControl remote=main:OK", "x"), "INCOMPLETE:NO_REMOTE_RECEIPT_MAIN", 1)
run("unhandled", sub("main.txt", "handled=true", "handled=false"), "APP_NOT_ESTABLISHED", 1)
run("receipt different", sub("main.txt", "receipt=EXACT", "receipt=DIFFERENT"), "APP_NOT_ESTABLISHED", 1)
run("ledger below", sub("main.txt", "AT_SELECTED", "BELOW_SELECTED"), "APP_NOT_ESTABLISHED", 1)
run("tid mismatch", sub("main.txt", " 50    60 I PausedShadeControl    : phase=ACTION_RETURN", " 50    61 I PausedShadeControl    : phase=ACTION_RETURN"), "INCOMPLETE:PHASE_THREAD", 1)
run("missing phase", lambda d: put(d, "main.txt", lines(d, "main.txt")[:2] + lines(d, "main.txt")[3:]), "INCOMPLETE:PHASE_SEQUENCE", 1)
run("duplicate BEGIN", lambda d: put(d, "main.txt", lines(d, "main.txt")[:2] + lines(d, "main.txt")[1:2] + lines(d, "main.txt")[2:]), "INCOMPLETE:PHASE_SEQUENCE", 1)
run("unknown phase", sub("main.txt", "phase=END;", "phase=END2;"), "INCOMPLETE:MAIN_UNKNOWN_PHASE", 1)
run("uid with trailing junk", sub("main.txt", "uid=10123", "uid=10123x"), "INCOMPLETE:MAIN_UNKNOWN_PHASE", 1)
run("unexercised", sub("main.txt", "phase=ACTION_RETURN;handled=true", "phase=UNEXERCISED;reason=X"), "NOT_EXERCISED_OR_ACTION_EXCEPTION", 1)
run("garbage main row", lambda d: put(d, "main.txt", lines(d, "main.txt")[:-1] + ["garbage", "PausedControl remote=main:OK"]), "INCOMPLETE:MALFORMED_MAIN", 1)
run("missing main", lambda d: os.remove(os.path.join(d, "main.txt")), "INCOMPLETE:MISSING_MAIN", 1)
run("missing main stderr file", lambda d: os.remove(os.path.join(d, "main.err")), "INCOMPLETE:MISSING_STDERR_MAIN", 1)
run("stderr nonempty", lambda d: open(os.path.join(d, "events.err"), "w").write("x"), "INCOMPLETE:STDERR_EVENTS", 1)
run("NUL byte", lambda d: open(os.path.join(d, "events.txt"), "ab").write(b"\x00"), "INCOMPLETE:NUL_EVENTS", 1)
run("invalid utf8", lambda d: open(os.path.join(d, "events.txt"), "ab").write(b"\xff\n"), "INCOMPLETE:INVALID_UTF8_EVENTS", 1)
run("clipped bytes", lambda d: open(os.path.join(d, "events.txt"), "ab").write(b"a" * (1 << 20)), "INCOMPLETE:CLIPPED_EVENTS", 1)
run("row cap", lambda d: put(d, "events.txt", ["--------- beginning of events"] * 20001), "INCOMPLETE:CLIPPED_EVENTS", 1)
run("no final LF", lambda d: open(os.path.join(d, "events.txt"), "a").write("x"), "INCOMPLETE:NO_FINAL_LF_EVENTS", 1)
run("instrument status 1", lambda d: None, "INCOMPLETE:INSTRUMENT_STATUS", 1, ist="1")
run("instrument timeout", lambda d: None, "INCOMPLETE:INSTRUMENT_STATUS", 1, ist="124")
run("dump status", lambda d: None, "INCOMPLETE:DUMP_STATUS", 1, mst="1")
run("instrument exit nonzero in band", sub("instrument.out", "INSTRUMENT_EXIT=0", "INSTRUMENT_EXIT=1"), "APP_NOT_ESTABLISHED", 1)
run("failure line before OK", sub("instrument.out", "\nOK (1 test)", "\nFAILURES!!!\nOK (1 test)"), "APP_NOT_ESTABLISHED", 1)
run("abort marker after OK", sub("instrument.out", "\nOK (1 test)", "\nOK (1 test)\nINSTRUMENTATION_ABORTED: System has crashed."), "APP_NOT_ESTABLISHED", 1)
run("prefixed bare FAILURES", sub("instrument.out", "\nOK (1 test)", "\nxFAILURES\nOK (1 test)"), "APP_NOT_ESTABLISHED", 1)
run("status bundle shortMsg", sub("instrument.out", "\nOK (1 test)", "\nOK (1 test)\nINSTRUMENTATION_RESULT: shortMsg=Process crashed."), "APP_NOT_ESTABLISHED", 1)
run("stray benign line", sub("instrument.out", "\nOK (1 test)", "\nwarning\nOK (1 test)"), "APP_NOT_ESTABLISHED", 1)
run("valid envelope row with package prefix only", ev_only([ev(2, 200000, KEY, 2), row(2, 250000, 900, 910, "notification_canceled", "[0|%s" % PKG)]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("garbage payload in events", ev_only([ev(2, 200000, KEY, 2), row(2, 250000, 900, 910, "notification_canceled", "[x")]), "INCOMPLETE:MALFORMED_EVENT_ENVELOPE", 1)
run("failure line anywhere", sub("instrument.out", "\nOK (1 test)", "\nOK (1 test)\nProcess crashed"), "APP_NOT_ESTABLISHED", 1)
run("locale comma time", sub("instrument.out", "Time: 2.345", "Time: 2,345"), "COMPLETE_POSITIVE", 0)
run("no leading blank", sub("instrument.out", "\ncom.zephyr", "com.zephyr"), "COMPLETE_POSITIVE", 0)
run("three post-OK blank rows", sub("instrument.out", "OK (1 test)\n\n\n", "OK (1 test)\n\n\n\n"), "APP_NOT_ESTABLISHED", 1)
run("many post-OK blank rows", sub("instrument.out", "OK (1 test)\n\n\n", "OK (1 test)\n" + "\n" * 10), "APP_NOT_ESTABLISHED", 1)
run("zero post-OK blank rows", sub("instrument.out", "OK (1 test)\n\n\n", "OK (1 test)\n"), "APP_NOT_ESTABLISHED", 1)
run("one post-OK blank row", sub("instrument.out", "OK (1 test)\n\n\n", "OK (1 test)\n\n"), "APP_NOT_ESTABLISHED", 1)
run("all CRLF", lambda d: open(os.path.join(d, "instrument.out"), "w", newline="").write(GOOD_INSTRUMENT.replace("\n", "\r\n")), "COMPLETE_POSITIVE", 0)
run("mixed LF and CRLF", lambda d: open(os.path.join(d, "instrument.out"), "w", newline="").write(GOOD_INSTRUMENT.replace("Time: 2.345\n", "Time: 2.345\r\n")), "APP_NOT_ESTABLISHED", 1)
run("double CR", lambda d: open(os.path.join(d, "instrument.out"), "w", newline="").write(GOOD_INSTRUMENT.replace("\n", "\r\r\n")), "APP_NOT_ESTABLISHED", 1)
run("lone CR inside a line", sub("instrument.out", "Time: 2.345", "Time: 2.\r345"), "APP_NOT_ESTABLISHED", 1)
run("missing time line", sub("instrument.out", "Time: 2.345\n\n", ""), "APP_NOT_ESTABLISHED", 1)
run("wrong class label", sub("instrument.out", "PausedShadeAccessibilityControlTest:.", "OtherTest:."), "APP_NOT_ESTABLISHED", 1)
run("two dots", sub("instrument.out", "ControlTest:.", "ControlTest:.."), "APP_NOT_ESTABLISHED", 1)
run("duplicate OK", sub("instrument.out", "OK (1 test)\n", "OK (1 test)\nOK (1 test)\n"), "APP_NOT_ESTABLISHED", 1)
run("OK after exit frame", sub("instrument.out", "INSTRUMENT_EXIT=0\n", "INSTRUMENT_EXIT=0\nOK (1 test)\n"), "INCOMPLETE:INSTRUMENT_EXIT_FRAME", 1)
run("second exit frame", sub("instrument.out", "INSTRUMENT_EXIT=0\n", "INSTRUMENT_EXIT=0\nINSTRUMENT_EXIT=0\n"), "INCOMPLETE:INSTRUMENT_EXIT_FRAME", 1)
run("two tests", sub("instrument.out", "OK (1 test)", "OK (2 tests)"), "APP_NOT_ESTABLISHED", 1)
run("missing exit frame", sub("instrument.out", "INSTRUMENT_EXIT=0\n", ""), "INCOMPLETE:INSTRUMENT_EXIT_FRAME", 1)
run("main out of run window", sub("main.txt", "%19d." % (BASE + 2), "%19d." % (BASE + 50)), "INCOMPLETE:OUT_OF_RUN_WINDOW", 1)

print("selftest pass=%d fail=%d" % (sum(results), len(results) - sum(results)))
sys.exit(0 if all(results) else 1)
