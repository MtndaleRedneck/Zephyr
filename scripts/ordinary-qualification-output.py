#!/usr/bin/env python3
"""Project fixed ordinary CI summaries without returning raw test output."""
import re
import sys

CLASS = b"com.zephyr.remote.StreamControlsCardTest"
NAMES = (
    b"aSystemDismissedSharedCardRestoresOnlyTheStreamStopWhenPaused",
    b"unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls",
    b"exactSharedClearRetiresTheLeaseBeforeAnyLaterNegative",
)
HEADER = re.compile(rb"=== (com\.(?:bingemote|zephyr)\.[A-Za-z0-9_.]+) ===")
OK = re.compile(rb"OK \(([1-9][0-9]{0,2}) tests?\)")
FAILED = re.compile(rb"Tests run: ([1-9][0-9]{0,2}),\s+Failures: ([1-9][0-9]{0,2})")
FAIL_ID = re.compile(rb"[1-9][0-9]{0,2}\) ([A-Za-z0-9_]+)\(com\.zephyr\.remote\.StreamControlsCardTest\)")


def summarize(lines):
    known = {}
    active = None
    for row in lines:
        if len(row) > 32768:
            continue
        row = row.strip()
        head = HEADER.fullmatch(row)
        if head:
            active = head.group(1)
            known.setdefault(active, []).append([set(), set(), False])
            continue
        if active is None:
            continue
        terminal, ids, aborted = known[active][-1]
        if done := OK.fullmatch(row):
            terminal.add(("PASS", int(done.group(1))))
        elif done := FAILED.fullmatch(row):
            terminal.add(("FAIL", int(done.group(1))))
        elif active == CLASS and (failed := FAIL_ID.fullmatch(row)):
            ids.add(failed.group(1))
        elif any(token in row for token in (b"INSTRUMENTATION_FAILED", b"Process crashed", b"PICKER UNVERIFIED")):
            known[active][-1][2] = True
    stream = "UNAVAILABLE"
    states = ["UNKNOWN"] * len(NAMES)
    if len(known.get(CLASS, [])) == 1:
        terminal, ids, aborted = known[CLASS][0]
        if not aborted and len(terminal) == 1:
            outcome, count = next(iter(terminal))
            stream = outcome
            if outcome == "PASS" and count == 20 and not ids:
                states = ["PASS"] * len(NAMES)
            elif outcome == "FAIL":
                states = ["FAIL" if n in ids else "UNKNOWN" for n in NAMES]
    independent = "UNKNOWN"
    others = [v for k, v in known.items() if k != CLASS]
    if any(any(aborted or any(state == "FAIL" for state, _ in statuses)
               for statuses, _, aborted in runs) for runs in others):
        independent = "FAILURE_SEEN"
    return ("ZE_PAUSED_APP_GATE streamClass=%s;stopRecovery=%s;boundedDetach=%s;exactReceipt=%s;"
            "independentClass=%s") % (stream, *states, independent)


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as transcript:
        print(summarize(transcript))
