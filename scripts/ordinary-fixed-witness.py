#!/usr/bin/env python3
"""Project one fixed pair of Zephyr witnesses from a runner-local transcript."""
import re
import sys

PREFIX = b"java.lang.AssertionError: leased controls disappear from the actual shade | "
TFU = b"(?:true|false|unknown)"
WITNESS = re.compile(
    rb"(ZE_ZSWIPE1 reason2=(?:PARSED_ONE|UNKNOWN);exactReceiptObservedByFailure=" + TFU +
    rb";sameFrame=" + TFU + rb";dismissActionAtFailure=" + TFU + rb";preClearable=" + TFU +
    rb";preForeground=" + TFU + rb";preNoClear=" + TFU + rb") \| " +
    rb"(ZE_ZSWIPE2 row=(?:VISIBLE_FLAG_ENTRY_DISMISSIBLE|VISIBLE_FLAG_ENTRY_NOT_DISMISSIBLE|HIDDEN_OR_REMOVED|UNKNOWN)" +
    rb";stackSection=(?:SEEN|UNKNOWN);logSection=(?:SEEN|UNKNOWN)" +
    rb";localDismiss=(?:SEEN|UNKNOWN);reason2Removal=(?:SEEN|UNKNOWN);postAfterRemoval=(?:SEEN|UNKNOWN))"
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
        return "ZE_ZSWIPE1 witness_summary=UNAVAILABLE\nZE_ZSWIPE2 witness_summary=UNAVAILABLE"
    return "\n".join(value.decode("ascii") for value in findings.pop())


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as transcript:
        print(summarize(transcript))
