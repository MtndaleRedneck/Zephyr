#!/usr/bin/env bash
# Synthetic self-test of the validator. No device.
set -u
V=scripts/paused-control-validate.py; PKG=com.zephyr.remote.debug; pass=0; failc=0
run() { # name expected_verdict_prefix expected_exit  ; uses $D
  python3 $V --raw $D --out $D/out --pkg $PKG --t0 1766480000.000 --t1 1766480010.000 --instrument-status ${IST:-0} --main-status ${MST:-0} --events-status 0 >/dev/null 2>&1; rc=$?
  v=$(head -1 $D/out 2>/dev/null)
  if [ "$v" = "$2" ] && [ $rc = $3 ]; then pass=$((pass+1)); else failc=$((failc+1)); echo "FAIL $1: got '$v' rc=$rc want '$2' rc=$3"; fi
}
mk() { D=$(mktemp -d); : > $D/instrument.err; : > $D/main.err; : > $D/events.err
  echo "OK (1 test)" > $D/instrument.out
  printf '1766480002.100  50  60 I PausedShadeControl: phase=BEGIN;uid=10123\n1766480002.150  50  60 I PausedShadeControl: phase=ACTION_RETURN;handled=true\n1766480002.400  50  60 I PausedShadeControl: phase=END;receipt=EXACT;ledger=AT_SELECTED\n' > $D/main.txt
  printf '1766480002.200  900  910 I notification_canceled: [0|%s|7|null|10123,2,5,0,0,1,0,]\n' $PKG > $D/events.txt; }
IST=0; MST=0
mk; run positive "VERDICT=COMPLETE_POSITIVE" 0
mk; : > $D/events.txt; run none "VERDICT=APP_POSITIVE_NATIVE_NONE_RECORDED" 1
mk; echo "1766480002.250  900  910 I notification_canceled: [0|$PKG|7|null|10123,8,5,0,0,1,0,]" >> $D/events.txt; run competing "VERDICT=APP_POSITIVE_NATIVE_COMPETING" 1
mk; printf '1766480002.200  900  910 I notification_canceled: [0|%s|7|null|10123,8,5,0,0,1,0,]\n' $PKG > $D/events.txt; run other8 "VERDICT=APP_POSITIVE_NATIVE_OTHER_REASON_ONLY" 1
mk; printf '1766480002.200  900  910 I notification_canceled: [0|%s|7|null|99999,2,5,0,0,1,0,]\n' $PKG > $D/events.txt; run wronguid "VERDICT=APP_POSITIVE_NATIVE_NONE_RECORDED" 1
mk; printf '1766480005.200  900  910 I notification_canceled: [0|%s|7|null|10123,2,5,0,0,1,0,]\n' $PKG > $D/events.txt; run outside "VERDICT=APP_POSITIVE_NATIVE_NONE_RECORDED" 1
mk; sed -i 's/handled=true/handled=false/' $D/main.txt; run unhandled "VERDICT=APP_NOT_ESTABLISHED" 1
mk; sed -i 's/EXACT/DIFFERENT/' $D/main.txt; run receipt "VERDICT=APP_NOT_ESTABLISHED" 1
mk; sed -i '2d' $D/main.txt; run missingphase "VERDICT=INCOMPLETE:PHASE_SEQUENCE" 1
mk; sed -i '2s/ 60 / 61 /' $D/main.txt; run tid "VERDICT=INCOMPLETE:PHASE_THREAD_OR_ORDER" 1
mk; echo "garbage" >> $D/main.txt; run malformed "VERDICT=INCOMPLETE:MAIN_MALFORMED" 1
mk; echo "1766480002.500  50  60 I PausedShadeControl: phase=BEGIN;uid=10123x" >> $D/main.txt; run extra "VERDICT=INCOMPLETE:MAIN_UNKNOWN_PHASE" 1
mk; rm $D/main.txt; run missingmain "VERDICT=INCOMPLETE:MISSING_MAIN" 1
mk; head -c 1100000 /dev/zero | tr '\0' 'a' > $D/events.txt; run clipped "VERDICT=INCOMPLETE:CLIPPED_EVENTS" 1
mk; echo oops > $D/main.err; run stderr "VERDICT=INCOMPLETE:STDERR_MAIN" 1
mk; IST=124 run timeout "VERDICT=INCOMPLETE:INSTRUMENT_TIMEOUT_OR_ADB" 1
mk; MST=1 run dumpstatus "VERDICT=INCOMPLETE:DUMP_STATUS" 1
mk; echo "FAILURES!!!" >> $D/instrument.out; run instfail "VERDICT=APP_NOT_ESTABLISHED" 1
mk; printf '1766480002.100  50  60 I PausedShadeControl: phase=UNEXERCISED;reason=X\n' > $D/main.txt; run unexercised "VERDICT=NOT_EXERCISED_OR_ACTION_EXCEPTION" 1
echo "selftest pass=$pass fail=$failc"; [ $failc = 0 ]
