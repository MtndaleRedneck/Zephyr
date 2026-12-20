"""Verify active system records, not the app-facing pending/snoozed view."""
import pathlib
import re
import sys

phase = int(sys.argv[1])
headline, sep, tail = pathlib.Path(sys.argv[2]).read_text().partition("  Notification List:")
if not sep:
    raise SystemExit("Could not identify the active notification list")

# AOSP API 34 dumps each active NotificationRecord at a deeper indent than
# the service-level sections that follow. Do not inspect those later sections.
active = re.split(r"\n  \S", tail, maxsplit=1)[0]
packages = {"com.bingemote", "com.zephyr.remote.debug"}
rows = {pkg: [] for pkg in packages}
for line in active.splitlines():
    m = re.match(r"    NotificationRecord\([^:]+: pkg=([^ ]+)\b.*?\bid=(\d+)\b.*? flags=0x([a-fA-F0-9]+)", line)
    if m and m[1] in rows and m[2] in {"101", "4101"}:
        rows[m[1]].append((int(m[2]), bool(int(m[3], 16) & 0x2)))
print(f"Phase {phase} active system rows (id, ongoing): {rows}")
if phase == 3:
    ok = not any(rows.values())
else:
    ok = rows == {"com.bingemote": [(101, phase == 1)], "com.zephyr.remote.debug": [(101, phase == 2)]}
raise SystemExit(0 if ok else 1)
