# zsync

Keeps two separate apps (BingeMote and Zephyr) in step by hand. Works both ways.

Daily use: `python3 tools/zsync/zsync.py --bm <BingeMote checkout> --zp <Zephyr checkout> check` shows, per shared file, who is newer.
`copy FILE --hunks 1,3 --apply` moves the change across and logs it.

- Newer is three-way. SYNC-LOG.tsv holds what each side looked like when last in step. A side that moved since then is newer, in either direction. Both moved = CONFLICT, never auto-copied.
- No log entry yet: the tool infers the last common version from both git histories (`--infer`, `baseline`).
- `never` class (app id, updater, manifest, build, CI, signing) is refused by `copy`.
- C# namespace lines are normalised for compare and re-targeted on copy.
- The CI check only warns. The weekly job writes a drift summary to the run page.
- Nothing here commits or pushes. Keep names, accounts and personal data out of the log notes.
