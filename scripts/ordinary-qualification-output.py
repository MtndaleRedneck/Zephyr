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
# Keep in sync with the exact authored CLASSES inventory in instrumented.sh.
CLASSES = (
    b"com.bingemote.ZephyrAutoPairTest",
    b"com.bingemote.TopBarParityTest",
    b"com.bingemote.HeaderGeometryTest",
    b"com.bingemote.ScrollNavigationTest",
    b"com.bingemote.AutoSetupCheckTest",
    b"com.bingemote.StoreMigrationTest",
    b"com.bingemote.LegacyRepairAfterMigrationTest",
    b"com.bingemote.NoticeTokenResetTest",
    b"com.zephyr.remote.StreamServerAndroidTest",
    b"com.zephyr.remote.StreamServiceRefusalAndroidTest",
    b"com.bingemote.SeekGestureTest",
    b"com.bingemote.CancelGestureTest",
    b"com.bingemote.MouseCadenceTest",
    b"com.bingemote.InputRoutingTest",
    b"com.zephyr.remote.PhonePickerStorageTest",
    b"com.zephyr.remote.PhonePickerGrantTest",
    b"com.zephyr.remote.PhoneMoviesAndroidTest",
    b"com.zephyr.remote.StreamServiceLifecycleTest",
    b"com.bingemote.UnpairedCardRoutingTest",
    b"com.zephyr.remote.StreamServiceNoWifiTest",
    b"com.zephyr.remote.ZephyrWireTest",
    b"com.zephyr.remote.ZephyrDiscoveryTest",
    b"com.bingemote.StreamTargetTest",
    b"com.bingemote.SubtitleClientTest",
    b"com.bingemote.SourceSwitchSubtitleTest",
    b"com.zephyr.remote.StreamServiceBackgroundBindAndroidTest",
    b"com.bingemote.MoviesStaleLoadTest",
    b"com.bingemote.SubtitleJournalTest",
    b"com.bingemote.ZephyrCaptionDeliveryTest",
    b"com.bingemote.SubtitleSheetTest",
    b"com.bingemote.HapticTickTest",
    b"com.bingemote.ImmediateFlipTest",
    b"com.bingemote.NotificationTapMatrixTest",
    b"com.bingemote.OwnershipNotificationTest",
    b"com.bingemote.PlaybackRoutingTest",
    b"com.zephyr.remote.StreamControlsCardTest",
    b"com.zephyr.remote.HostedShadeWriterLifecycleTest",
    b"com.bingemote.DisconnectedPlaybackTest",
    b"com.bingemote.BarActionsTest",
    b"com.bingemote.BarSpacingTest",
    b"com.bingemote.AutomaticOnlySetupTest",
    b"com.bingemote.ModernizationUiTest",
    b"com.bingemote.RefinementsUiTest",
    b"com.bingemote.ReleaseIdentityTest",
    b"com.bingemote.ZephyrFollowTlsTest",
    b"com.bingemote.AnrDialogGateTest",
)
HEADER = re.compile(rb"=== (com\.(?:bingemote|zephyr)\.[A-Za-z0-9_.]+) ===")
OK = re.compile(rb"OK \(([1-9][0-9]{0,2}) tests?\)")
FAILED = re.compile(rb"Tests run: ([1-9][0-9]{0,2}),\s+Failures: ([1-9][0-9]{0,2})")
FIELD = re.compile(rb"INSTRUMENTATION_STATUS: (class|test)=(.*)")
STATUS = re.compile(rb"INSTRUMENTATION_STATUS_CODE: (-?[0-9]{1,2})")
FINAL = re.compile(rb"INSTRUMENTATION_CODE: (-?[0-9]{1,2})")
REQUIRED_SAF = {
    b"com.zephyr.remote.PhonePickerGrantTest#pickerGrantListsMoviesAsApp",
    b"com.zephyr.remote.PhoneMoviesAndroidTest#listsFoldersThenMoviesWithSidecars",
    b"com.zephyr.remote.PhoneMoviesAndroidTest#subfolderIsNotRoot",
    b"com.zephyr.remote.PhonePickerStorageTest#realPickerGrantsSharedStorageFolderAndListsIt",
}
SAF_CLASSES = {n.split(b"#", 1)[0] for n in REQUIRED_SAF}
MISSING_SAF = b"REQUIRED NOT PASSED: "


def summarize(lines):
    known = {}
    failed_saf = set()
    active = None
    for row in lines:
        if len(row) > 32768:
            continue
        row = row.strip()
        head = HEADER.fullmatch(row)
        if head and head[1] in CLASSES:
            active = head[1]
            known.setdefault(active, []).append({"terminal": set(), "named": {}, "fields": {}, "final": [], "aborted": False})
            continue
        if row.startswith(MISSING_SAF) and row[len(MISSING_SAF):] in REQUIRED_SAF:
            failed_saf.add(row[len(MISSING_SAF):].split(b"#", 1)[0])
            continue
        if active is None:
            continue
        current = known[active][-1]
        if done := OK.fullmatch(row):
            current["terminal"].add(("PASS", int(done.group(1))))
        elif done := FAILED.fullmatch(row):
            current["terminal"].add(("FAIL", int(done.group(1))))
        elif (row == b"ORDINARY CLASS DRIVER: transport failure" or
              any(token in row for token in (b"INSTRUMENTATION_FAILED", b"Process crashed")) or
              (active in SAF_CLASSES and b"PICKER UNVERIFIED" in row)):
            current["aborted"] = True
        elif active == CLASS:
            fields = current["fields"]
            if field := FIELD.fullmatch(row):
                if field[1] in fields:
                    current["aborted"] = True
                fields[field[1]] = field[2]
            elif status := STATUS.fullmatch(row):
                case = fields.get(b"test")
                if fields.get(b"class") == CLASS and case in NAMES:
                    current["named"].setdefault(case, []).append(int(status[1]))
                fields.clear()
            elif final := FINAL.fullmatch(row):
                current["final"].append(int(final[1]))
    stream = "UNAVAILABLE"
    states = ["UNKNOWN"] * len(NAMES)
    if len(known.get(CLASS, [])) == 1:
        record = known[CLASS][0]
        terminal, named = record["terminal"], record["named"]
        if not record["aborted"] and not record["fields"] and len(terminal) == 1 and record["final"] == [-1]:
            outcome, _ = next(iter(terminal))
            stream = outcome
            for i, name in enumerate(NAMES):
                codes = named.get(name, [])
                if codes == [1, 0]:
                    states[i] = "PASS"
                elif any(code in (-1, -2) for code in codes):
                    states[i] = "FAIL"
                elif any(code in (-3, -4) for code in codes):
                    states[i] = "NOT_EXERCISED"
    independent = "UNKNOWN"
    failed = tuple(k for k in CLASSES if k != CLASS and (k in failed_saf or any(
        r["aborted"] or any(state == "FAIL" for state, _ in r["terminal"])
        for r in known.get(k, ()))))
    if failed:
        independent = "FAILURE_SEEN"
    summary = ("ZE_PAUSED_APP_GATE streamClass=%s;stopRecovery=%s;boundedDetach=%s;exactReceipt=%s;"
            "independentClass=%s") % (stream, *states, independent)
    # Emit at most eight authored class names, in declared order. Never relay raw names,
    # status text, exception strings, ad-hoc lines or per-device data.
    failed_classes = ",".join(k.decode("ascii") for k in failed[:8]) or "NONE_PROJECTED"
    independent_detail = "ZE_ORDINARY_CLASS_FAILURES count=%d;classes=%s" % (len(failed), failed_classes)
    return summary + "\n" + independent_detail, not failed and stream == "PASS" and all(state == "PASS" for state in states)


if __name__ == "__main__":
    with open(sys.argv[1], "rb") as transcript:
        summary, proved = summarize(transcript)
        print(summary)
    sys.exit(0 if proved else 3)
