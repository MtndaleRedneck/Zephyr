#!/usr/bin/env python3
"""Run the authored contiguous tail and report only bounded target method states."""
import re
import sys
from pathlib import Path

MOVIES = "com.bingemote.MoviesStaleLoadTest"
MATRIX = "com.bingemote.NotificationTapMatrixTest"
ORDER = (
    "com.zephyr.remote.StreamServiceBackgroundBindAndroidTest",
    MOVIES,
    "com.bingemote.SubtitleJournalTest",
    "com.bingemote.ZephyrCaptionDeliveryTest",
    "com.bingemote.SubtitleSheetTest",
    "com.bingemote.HapticTickTest",
    "com.bingemote.ImmediateFlipTest",
    MATRIX,
)
METHODS = {
    MOVIES: ("lateOlderPcListingNeverOverwritesTheNewerPcListing",),
    MATRIX: (
        "startupAndStoppedPollDoNotPostUntilPlaybackIsVerified",
        "playingCardRestoresAfterRemovalButPausedDoesNot",
        "optimisticPauseTokenSurvivesConfirmationForTheSameItem",
        "optimisticPauseTokenCannotActOnAReplacementItem",
        "optimisticPauseCarryExpiresOnAReplacementCommit",
        "optimisticPauseDoesNotCarryPastItsPredecessorDeadline",
        "optimisticPauseDoesNotCarryAcrossInterveningPausedCommit",
        "newerPlaySupersedesCarriedPauseBeforeWireHandoff",
        "delayedDeleteEvidenceSurvivesServiceTeardown",
        "silentPlayingPostSuppressionDoesNotRetireTheOldDelete",
        "silentlyShedUpdateKeepsTheEarlierVisibleRowsActionsLive",
        "backgroundItemChangeReplacesAnIncompatibleRowWithoutStoppingDiscovery",
        "capPreservesTheCompatibleRetainedRowAndItsAction",
        "delayedOldDeleteWithdrawsAReplacementPausedCard",
        "normalServiceShutdownDoesNotConcealPausedPlaybackAfterRestart",
        "connectedAllFiveAcknowledgeOnce",
        "lostConnectionWithdrawsCardAndLeaksNothing",
        "cardExpiresDuringAStalledPoll",
        "oldVolumeReadCannotWriteAfterDismissalAndPlayingRepost",
        "coldBackgroundActionDoesNotStartControls",
        "appOffSuppressesAllFive",
        "systemOffSuppressesAllFive",
        "unknownAndStartNeverAcknowledge",
    ),
}
MOVIE_CATEGORIES = {
    b"Home Movies button": "HOME_CONTROL",
    b"request A is in flight (held by the stub)": "OLDER_REQUEST_IN_FLIGHT",
    b"PC | Phone selector shows Phone": "SOURCE_SWITCH",
    b"PC | Phone selector shows PC": "SOURCE_SWITCH",
    b"B's success reached the loader": "NEWER_RESULT",
    b"B accepted": "NEWER_RESULT",
    b"exactly A and B were requested": "REQUEST_COUNT",
    b"A has not answered yet": "ORDER_BOUNDARY",
    b"A's reply was written to the app": "OLDER_REPLY",
    b"B's rows are on screen": "NEWER_RENDER",
    b"A's late SUCCESS reached the loader (a timeout would leave no record)": "OLDER_SUCCESS",
    b"loader kind": "LOADER_KIND",
    b"A's record was written after the release, not before": "ORDER_BOUNDARY",
    b"the gate REJECTED A's late success": "STALE_RESULT_REJECTION",
    b"A is the older generation": "ORDER_BOUNDARY",
    b"the late older listing must not replace the newer one": "STALE_RESULT_RENDER",
    b"the newer listing is still shown": "NEWER_RENDER",
    b"Phone state shown": "PHONE_RENDER",
}
MATRIX_CATEGORIES = {
    b"Timed out: rendered controls card posted": "CARD_RENDER",
    b"Timed out: no playback notification": "CARD_WITHDRAWAL",
    b"Timed out: expired foreground controls": "CARD_EXPIRED",
    b"Timed out: confirmed delete persisted": "DELETE_RECEIPT",
    b"Timed out: rendered notification body resumed MainActivity": "BODY_OPEN",
    b"physical tap on the actual notification body": "BODY_TAP",
    b"old Playing was sampled before the swipe": "HELD_POLL",
    b"the pre-swipe response is still held at expiry": "HELD_POLL",
    b"held poll completed": "HELD_POLL",
    b"render-first detection cannot use a pre-swipe Playing sample": "STALE_PLAYING",
    b"paused after swipe must not repost": "PAUSED_SUPPRESSION",
    b"changed key cannot repost paused controls": "PAUSED_SUPPRESSION",
    b"observed poll": "POLL_OBSERVED",
    b"the earlier optimistic Pause reaches real SystemUI": "OPTIMISTIC_PRESENTATION",
    b"old Pause reaches ordinary admission immediately after Paused": "STALE_ACTION",
    b"the ordinary path also rejects the consumed Pause": "STALE_ACTION",
    b"first command finished": "COMMAND_COMPLETION",
    b"first fresh reconciliation committed": "RECONCILIATION",
}
FIELD = re.compile(rb"INSTRUMENTATION_STATUS: (class|test|stack)=(.*)")
CODE = re.compile(rb"INSTRUMENTATION_STATUS_CODE: (-?[0-9]{1,2})")
FINAL = re.compile(rb"INSTRUMENTATION_CODE: (-?[0-9]{1,2})")
BOUND = 3 * 1024 * 1024
ORDINARY_TEST_FAILURE = re.compile(rb"Tests run: [0-9]{1,3},\s*Failures: [1-9][0-9]{0,2}")



def prepare(destination):
    original = Path("scripts/instrumented.sh").read_text()
    classes = re.search(r'^CLASSES="\n(.*?)\n"$', original, re.M | re.S)
    if classes is None:
        raise SystemExit(2)
    normal = tuple(classes[1].splitlines())
    at = normal.index(ORDER[0])
    if normal[at:at + len(ORDER)] != ORDER:
        raise SystemExit(2)
    for klass, expected in METHODS.items():
        name = klass.split(".")[-1]
        text = Path(f"android/src/androidTest/java/com/bingemote/{name}.kt").read_text()
        if tuple(re.findall(r"@Test\s+fun\s+(\w+)\(", text)) != expected:
            raise SystemExit(2)
    raw = '|'.join(METHODS)
    before = "com.zephyr.remote.StreamControlsCardTest) RAWFLAG="
    saf = "# Named results for the real-picker SAF tests:"
    if original.count(before) != 1 or original.count(saf) != 1:
        raise SystemExit(2)
    trimmed = original[:classes.start(1)] + "\n".join(ORDER) + original[classes.end(1):]
    trimmed = trimmed.replace(before, "com.zephyr.remote.StreamControlsCardTest|" + raw + ") RAWFLAG=")
    # SAF sits outside this diagnostic slice. Its original required gate remains unedited.
    trimmed = trimmed.split(saf, 1)[0] + "adb shell wm size reset; adb shell wm density reset\nexit $FAIL\n"
    Path(destination).write_text(trimmed)


def categorize(klass, stack):
    match = re.match(rb"(?:java\.lang\.AssertionError|junit\.framework\.AssertionFailedError): (.*)", stack)
    if not match:
        return "FIXTURE_EXCEPTION"
    mapping = MOVIE_CATEGORIES if klass == MOVIES else MATRIX_CATEGORIES
    for prefix, phase in mapping.items():
        if match[1] == prefix or match[1].startswith(prefix + b" expected"):
            return phase
    if klass == MATRIX and match[1].startswith(b"Timed out: service ready"):
        return "SERVICE_READY"
    return "UNCLASSIFIED_ASSERTION"


def summarize(klass, raw, transport):
    if transport:
        return "FAIL", "NONE", "TRANSPORT"
    allowed = {n.encode(): n for n in METHODS[klass]}
    exact = klass.encode()
    named = {}
    fields = {}
    final = []
    first = None
    driver = False
    for line in raw.splitlines():
        if line.startswith((b"INSTRUMENTATION_FAILED", b"INSTRUMENTATION_RESULT: shortMsg=")) or line == b"Process crashed.":
            driver = True
        if m := FIELD.fullmatch(line):
            if m[1] in fields:
                return "FAIL", "NONE", "DRIVER_PROTOCOL"
            fields[m[1]] = m[2]
        elif m := CODE.fullmatch(line):
            method = allowed.get(fields.get(b"test"))
            if fields.get(b"class") != exact or method is None:
                return "FAIL", "NONE", "DRIVER_PROTOCOL"
            code = int(m[1]); named.setdefault(method, []).append(code)
            if first is None and code in (-1, -2, -3, -4):
                first = ("NOT_EXERCISED" if code in (-3, -4) else "FAIL", method,
                         "ASSUMPTION" if code in (-3, -4) else categorize(klass, fields.get(b"stack", b"")))
            fields.clear()
        elif m := FINAL.fullmatch(line):
            final.append(int(m[1]))
    if driver or final != [-1] or fields:
        return "FAIL", "NONE", "NAMED_FINISH" if named else "NAMED_START"
    if first is not None:
        return first
    for method in METHODS[klass]:
        if named.get(method) != [1, 0]:
            return "FAIL", method, "NAMED_RESULT"
    return "PASS", "ALL", "NONE"


def project(path):
    wrapper = Path(path)
    if wrapper.stat().st_size > BOUND:
        return 3
    active = None
    transport = set()
    suite_failed = set()
    seen = {klass: 0 for klass in ORDER}
    headers = {b"=== " + klass.encode() + b" ===": klass for klass in ORDER}
    for line in wrapper.read_bytes().splitlines():
        if line in headers:
            active = headers[line]
            seen[active] += 1
            continue
        if active is None:
            continue
        if line == b"ORDINARY CLASS DRIVER: transport failure":
            transport.add(active)
        if line == b"SUITE FAIL: " + active.encode():
            suite_failed.add(active)
    passed = True
    for klass in ORDER:
        stem = klass.split(".")[-1]
        record = Path("instrument-results") / (klass + ".txt")
        if seen[klass] != 1:
            state = "CLASS_NOT_RUN" if seen[klass] == 0 else "DUPLICATE_CLASS"
        elif klass in transport:
            state = "TRANSPORT_AND_AGGREGATE" if klass in suite_failed else "TRANSPORT"
        elif not record.exists() or record.stat().st_size > BOUND:
            state = "CAPTURE_UNAVAILABLE"
        elif klass in suite_failed:
            rows = record.read_bytes().splitlines()
            if any(ORDINARY_TEST_FAILURE.fullmatch(row.strip()) or row.strip() == b"FAILURES!!!" for row in rows):
                state = "TEST_FAILURE_AGGREGATE"
            elif any(row.startswith((b"INSTRUMENTATION_FAILED", b"INSTRUMENTATION_RESULT: shortMsg=")) for row in rows):
                state = "RUNNER_FAILURE_AGGREGATE"
            else:
                state = "MISSING_OK_AGGREGATE"
        else:
            rows = record.read_bytes().splitlines()
            state = "PASS" if any(row.startswith(b"OK (") for row in rows) else "INCONSISTENT_AGGREGATE"
        print(f"ZE_ORDINARY_CONDITION class={stem};ordinary={state}")
        passed &= state == "PASS"
    for klass in METHODS:
        stem = klass.split(".")[-1]
        record = Path("instrument-results") / (klass + ".txt")
        if record.exists() and record.stat().st_size <= BOUND:
            result, method, category = summarize(klass, record.read_bytes(), klass in transport)
        else:
            result, method, category = "FAIL", "NONE", "NAMED_START"
        print(f"ZE_ORDINARY_TAIL class={stem};result={result};method={method};category={category}")
        passed &= result == "PASS"
    return 0 if passed else 3


if __name__ == "__main__":
    action, path = sys.argv[1:]
    if action == "prepare":
        prepare(path)
    elif action == "project":
        sys.exit(project(path))
    else:
        sys.exit(2)
