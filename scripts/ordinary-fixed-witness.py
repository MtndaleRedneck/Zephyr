#!/usr/bin/env python3
"""Project one fixed Zephyr witness from a runner-local transcript. No raw output."""
import re
import sys

PREFIX = b"java.lang.AssertionError: leased controls disappear from the actual shade | "
TFU = b"(true|false|unknown)"
WITNESS = re.compile(
    rb"ZE_ZSWIPE1 reason2=(PARSED_ONE|UNKNOWN);exactReceiptObservedByFailure=" + TFU +
    rb";sameFrame=" + TFU + rb";dismissActionAtFailure=" + TFU + rb";preClearable=" + TFU +
    rb";preForeground=" + TFU + rb";preNoClear=" + TFU
)


def summarize(lines):
    findings = set()
    for row in lines:
        if len(row) > 32768:
            continue
        row = row.strip()
        if not row.startswith(PREFIX):
            continue
        match = WITNESS.fullmatch(row[len(PREFIX):])
        if match:
            findings.add(match.groups())
    if len(findings) != 1:
        return "ZE_ZSWIPE1 witness_summary=UNAVAILABLE"
    # All output values are restricted to the fixed symbols in WITNESS.
    values = tuple(x.decode("ascii") for x in findings.pop())
    return ("ZE_ZSWIPE1 reason2=%s;exactReceiptObservedByFailure=%s;sameFrame=%s;"
            "dismissActionAtFailure=%s;preClearable=%s;preForeground=%s;preNoClear=%s") % values


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as transcript:
        print(summarize(transcript))
