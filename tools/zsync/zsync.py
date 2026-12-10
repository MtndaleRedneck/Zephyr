#!/usr/bin/env python3
"""zsync: copy code between BingeMote and Zephyr by hand, and always know which side is newer.

Newer is decided three-way: each file has a reference point (what both sides looked like when they were
last in step, from SYNC-LOG.tsv). A side that moved since then is newer. Both moved = CONFLICT (never copied).
Commit dates are only a hint. Nothing here commits, pushes or touches app ids, updaters, manifests or CI.

  check [--all] [--csv] [--ci] [--touched FILE]   list shared files, UI first, in copy order
  baseline [--write]                               first marking pass (dry run unless --write)
  copy FILE [--hunks 1,3] [--apply] [--direction bm->zp|zp->bm] [--force]
  prepare-set OUTDIR [--with-tests]                patches for every one-sided file, in order, plus CONFLICTS.md
  mark FILE --note TEXT [--pin]                    record "in step" (or --pin: accepted difference)
  summary                                          markdown drift summary (weekly job)
Checkouts: --bm/--zp or env BM/ZP. Log: SYNC-LOG.tsv beside this script (override with --log or env ZSYNC_LOG).
"""
import argparse, os, subprocess, sys, re, hashlib, datetime, json

HERE = os.path.dirname(os.path.abspath(__file__))
POL = json.load(open(os.path.join(HERE, "zsync-policy.json")))
UI = re.compile(POL["ui_regex"], re.I)
NSS = POL["namespaces"]
COLS = "when\tfile\tevent\tbm_ref\tzp_ref\tbm_sha\tzp_sha\tnote"
EVENTS = {"sync", "base", "pin", "partial"}

def sh(*a, cwd=None):
    return subprocess.run(a, cwd=cwd, capture_output=True)

def roots(a):
    bm = os.path.abspath(a.bm or os.environ.get("BM") or os.path.join(HERE, "..", "bm"))
    zp = os.path.abspath(a.zp or os.environ.get("ZP") or os.path.join(HERE, "..", "zp"))
    for r in (bm, zp):
        g = os.path.join(r, ".git")
        ok = os.path.isdir(g) or os.path.isfile(g)  # a .git file means a linked worktree
        if not ok: sys.exit(f"Not a git checkout: {r}")
    return bm, zp

def logpath(a): return os.path.abspath(getattr(a, "log", None) or os.environ.get("ZSYNC_LOG") or os.path.join(HERE, "SYNC-LOG.tsv"))

def norm(b, name):
    b = b.replace(b"\r\n", b"\n")
    if name.endswith((".cs", ".xaml")):
        out = []
        for ln in b.decode("utf-8", "replace").split("\n"):
            if re.match(r"\s*(namespace|using|xmlns)\b", ln) or "clr-namespace" in ln or "x:Class" in ln:
                for k in NSS: ln = ln.replace(k, "__NS__")
            out.append(ln)
        b = "\n".join(out).encode()
    return b
def h(b, name): return hashlib.sha1(norm(b, name)).hexdigest()[:10]
def fhash(p): return h(open(p, "rb").read(), p)

def walk(repo, root, exts):
    base = os.path.join(repo, root); out = {}
    for d, _, fs in os.walk(base):
        for f in fs:
            if f.endswith(tuple(exts)):
                p = os.path.join(d, f); out[os.path.relpath(p, base)] = p
    return out

def head(repo): return sh("git", "rev-parse", "--short", "HEAD", cwd=repo).stdout.decode().strip()
def last_commit(repo, path):
    t = sh("git", "log", "-1", "--format=%ct|%h", "--", os.path.relpath(path, repo), cwd=repo).stdout.decode().strip().split("|")
    return (int(t[0]), t[1]) if len(t) == 2 and t[0] else (0, "")
def history_hashes(repo, path):
    rel = os.path.relpath(path, repo); out = []
    for c in sh("git", "log", "--format=%H", "--", rel, cwd=repo).stdout.decode().split():
        r = sh("git", "show", f"{c}:{rel}", cwd=repo)
        if r.returncode == 0: out.append(h(r.stdout, rel))
    return out  # newest first

def rule_for(key, rules):
    return next(r for r in rules if re.search(r["pattern"], key))

def read_log(p):
    res = {}
    if os.path.exists(p):
        for i, line in enumerate(open(p), 1):
            if line.startswith("#") or not line.strip(): continue
            c = line.rstrip("\n").split("\t")
            if len(c) < 7 or c[2] not in EVENTS: print(f"::warning::SYNC-LOG line {i} is malformed", file=sys.stderr); continue
            res[c[1]] = c
    return res

def analyse(bm, zp, log, infer=False):
    rows = []
    for m in POL["maps"]:
        b, z = walk(bm, m["bm"], m["ext"]), walk(zp, m["zp"], m["ext"])
        for rel in sorted(set(b) & set(z)):
            key = f"{m['label']}:{rel}"; bh, zh = fhash(b[rel]), fhash(z[rel])
            rule = rule_for(key, POL["rules"]); cls = rule["class"]
            bt, zt = last_commit(bm, b[rel]), last_commit(zp, z[rel])
            lg = log.get(key); base = None
            if bh == zh: status = "same"
            elif lg:
                bmv, zpv = bh != lg[3], zh != lg[4]
                status = "CONFLICT" if bmv and zpv else "BM-NEWER" if bmv else "ZP-NEWER" if zpv else "PINNED"
            else:
                status = "UNBASED"
                if infer:
                    bs, zs = set(history_hashes(bm, b[rel])), history_hashes(zp, z[rel])
                    base = next((x for x in zs if x in bs), None)
                    if base:
                        bmv, zpv = bh != base, zh != base
                        status = "CONFLICT" if bmv and zpv else "BM-NEWER" if bmv else "ZP-NEWER" if zpv else "same"
            hint = "BM" if bt[0] > zt[0] else "ZP"
            rows.append(dict(key=key, label=m["label"], rel=rel, bp=b[rel], zp=z[rel], bm_root=m["bm"], zp_root=m["zp"],
                             ui=bool(UI.search(rel)), cls=cls, why=rule["why"], status=status, bh=bh, zh=zh, base=base,
                             bd=datetime.date.fromtimestamp(bt[0]).isoformat() if bt[0] else "?",
                             zd=datetime.date.fromtimestamp(zt[0]).isoformat() if zt[0] else "?", hint=hint))
    return sorted(rows, key=order_key)

def order_key(r):
    name = os.path.splitext(os.path.basename(r["rel"]))[0]
    if any(x in name for x in POL["copy_last"]): g = 3
    elif name in POL["copy_order"]: g = 0
    elif r["ui"]: g = 1
    else: g = 2
    pos = POL["copy_order"].index(name) if name in POL["copy_order"] else 99
    return (r["cls"] == "tests", g, pos, r["key"])

def only_side(bm, zp):
    bo, zo = [], []
    for m in POL["maps"]:
        b, z = walk(bm, m["bm"], m["ext"]), walk(zp, m["zp"], m["ext"])
        bo += [f"{m['label']}:{r}" for r in sorted(set(b) - set(z))]
        zo += [f"{m['label']}:{r}" for r in sorted(set(z) - set(b))]
    return bo, zo

def counts(rows):
    c = lambda s: sum(r["status"] == s for r in rows)
    d = [r for r in rows if r["status"] != "same"]
    return (f"SHARED {len(rows)} | SAME {c('same')} | DIFFER {len(d)} (look/UI {sum(r['ui'] for r in d)}) | "
            f"BingeMote newer {c('BM-NEWER')} | Zephyr newer {c('ZP-NEWER')} | CONFLICT {c('CONFLICT')} | "
            f"pinned {c('PINNED')} | no base yet {c('UNBASED')} | never-copy {sum(r['cls']=='never' for r in d)}")

def append_log(p, rows):
    new = not os.path.exists(p)
    with open(p, "a") as f:
        if new: f.write("# " + COLS + "\n# event: sync=identical now, base=inferred common ancestor, pin=accepted difference, partial=some hunks copied\n")
        for r in rows: f.write("\t".join(map(str, r)) + "\n")

def row_for(key, rows): 
    m = [r for r in rows if r["key"] == key or r["key"].endswith(key) or r["rel"].endswith(key)]
    if len(m) != 1: sys.exit(f"'{key}' matches {len(m)} files: {[r['key'] for r in m][:6]}. Use the full key from check.")
    return m[0]


def row_touched(r, touched, side=None):
    """Exact line-safe match: a touched path must equal the shared file's full
    repo-relative path on the released side (or on either side when --side is
    not given). No substring or suffix matching."""
    paths = [f"{r['bm_root']}/{r['rel']}", f"{r['zp_root']}/{r['rel']}"]
    if side == "bm": paths = paths[:1]
    elif side == "zp": paths = paths[1:]
    return any(t == p or t == "./" + p for t in touched for p in paths)

def cmd_check(a):
    bm, zp = roots(a); log = read_log(logpath(a)); rows = analyse(bm, zp, log, infer=a.infer)
    diff = [r for r in rows if r["status"] != "same"]
    bo, zo = only_side(bm, zp)
    if a.csv:
        print("file,ui,class,status,bm_date,zp_date,note")
        for r in (rows if a.all else diff): print(",".join(map(str, [r["key"], r["ui"], r["cls"], r["status"], r["bd"], r["zd"], '"%s"' % r["why"]])))
        return
    if a.release:
        # Release mode: hard check, but ONLY over the shared files this candidate touches
        # in the released target's maps. Old drift elsewhere never blocks an unrelated fix.
        # Documented intentional differences (policy class diverged/never, SYNC-LOG pins) pass.
        touched = set(l.strip() for l in open(a.touched).read().splitlines() if l.strip()) if a.touched else set()
        maps = set(a.maps.split(",")) if a.maps else None
        bad = [r for r in rows
               if (maps is None or r["label"] in maps)
               and r["cls"] not in ("never", "diverged")
               and r["status"] not in ("same", "PINNED")
               and row_touched(r, touched, a.side)]
        for r in bad:
            print(f"::error title=zsync release::{r['key']} differs from the other app ({r['status']}). Copy it across and mark, or pin it with --pin and a note.")
        if bad:
            print(f"zsync release check FAILED: {len(bad)} touched shared file(s) unresolved")
            sys.exit(1)
        print("zsync release check OK: every touched shared file is in step or a documented difference")
        return
    if a.ci:
        print(counts(rows) + f" | only-BM {len(bo)} | only-ZP {len(zo)}")
        touched = set(l.strip() for l in open(a.touched).read().splitlines() if l.strip()) if a.touched else set()
        for r in rows:
            if r["status"] == "CONFLICT": print(f"::warning title=zsync conflict::{r['key']} changed on both sides since last sync. Pick hunks by hand.")
            elif r["status"] != "same" and r["cls"] != "never" and row_touched(r, touched, a.side):
                print(f"::warning title=zsync::{r['key']} changed in this change and now differs from the other app ({r['status']}). Run zsync check, then copy or pin.")
        return  # warn only: always exit 0
    print(counts(rows) + f" | only-BM {len(bo)} | only-ZP {len(zo)}")
    print("Newer is three-way from SYNC-LOG.tsv (or inferred common ancestor with --infer). 'no base yet' = run baseline. Dates are hints only.\n")
    print(f"{'UI':2} {'STATUS':9} {'CLASS':9} {'BM date':10} {'ZP date':10}  FILE")
    for r in diff:
        print(f"{'**' if r['ui'] else '  '} {r['status']:9} {r['cls']:9} {r['bd']:10} {r['zd']:10}  {r['key']}" + (f"   [{r['why']}]" if r['why'] and r['cls'] != 'shared' else ""))
    if a.all: print("\nSAME:"); [print("   ", r["key"]) for r in rows if r["status"] == "same"]

def cmd_baseline(a):
    bm, zp = roots(a); lp = logpath(a); log = read_log(lp); rows = analyse(bm, zp, log, infer=True)
    bs, zs = head(bm), head(zp); now = str(datetime.date.today()); out = []; tally = {}
    for r in rows:
        if r["key"] in log: continue
        if r["status"] == "same":
            ev, ref = "sync", (r["bh"], r["zh"]); note = "identical at first marking pass"
        elif r["base"]:
            ev, ref = "base", (r["base"], r["base"]); note = "inferred common ancestor from git history of both repos"
        else:
            tally["no-base"] = tally.get("no-base", 0) + 1; continue
        tally[ev] = tally.get(ev, 0) + 1
        out.append([now, r["key"], ev, ref[0], ref[1], bs, zs, note])
    print("baseline would log:", tally)
    if a.write: append_log(lp, out); print("Wrote", lp)
    else: print("(dry run, use --write)")

def retarget_ns(text, to_ns):
    out = []
    for ln in text.split("\n"):
        if re.match(r"\s*(namespace|using|xmlns)\b", ln) or "clr-namespace" in ln or "x:Class" in ln:
            for k in NSS: ln = ln.replace(k, to_ns)
        out.append(ln)
    return "\n".join(out)
def ns_of(root): return "BingeMoteHelper" if "BingeMoteHelper" in root else "ZephyrVlcRemote"

def make_patch(r, direction):
    sp, dp, droot = (r["bp"], r["zp"], r["zp_root"]) if direction == "bm->zp" else (r["zp"], r["bp"], r["bm_root"])
    droot_full = os.path.relpath(dp, dp.split(droot)[0])
    src = open(sp, "rb").read().decode("utf-8", "replace").replace("\r\n", "\n")
    dst = open(dp, "rb").read()
    if r["label"] == "pc": src = retarget_ns(src, ns_of(droot))
    crlf = b"\r\n" in dst
    if crlf: src = src.replace("\n", "\r\n")
    import tempfile
    with tempfile.NamedTemporaryFile("wb", delete=False, suffix=os.path.splitext(dp)[1]) as t: t.write(src.encode())
    d = sh("git", "diff", "--no-index", "--no-color", "-U3", dp, t.name).stdout.decode("utf-8", "replace"); os.unlink(t.name)
    parts = re.split(r"(?m)^(?=@@ )", d); hunks = parts[1:]
    return hunks, droot_full

def cmd_copy(a):
    bm, zp = roots(a); lp = logpath(a); log = read_log(lp); rows = analyse(bm, zp, log, infer=True)
    r = row_for(a.file, rows)
    if r["cls"] == "never" and not a.force: sys.exit("Refused: " + r["why"])
    if r["status"] == "same": sys.exit("Already in step.")
    if r["status"] == "CONFLICT" and not (a.force and a.direction): sys.exit("CONFLICT: both sides changed since they were last in step. Not copying. Choose hunks by hand with --force --direction.")
    direction = a.direction or {"BM-NEWER": "bm->zp", "ZP-NEWER": "zp->bm"}.get(r["status"])
    if not direction: sys.exit(f"Status {r['status']}: pass --direction explicitly.")
    hunks, droot = make_patch(r, direction)
    if a.hunks: want = {int(x) for x in a.hunks.split(",")}; sel = [x for i, x in enumerate(hunks, 1) if i in want]
    else:
        sel = hunks; print(f"{len(hunks)} hunk(s), {direction}. --hunks N,M to pick:", file=sys.stderr)
        for i, x in enumerate(hunks, 1): print(f"  hunk {i}: {x.splitlines()[0]}", file=sys.stderr)
    dst_repo = zp if direction == "bm->zp" else bm
    dst_rel = os.path.relpath(r["zp"] if direction == "bm->zp" else r["bp"], dst_repo)
    body = f"diff --git a/{dst_rel} b/{dst_rel}\n--- a/{dst_rel}\n+++ b/{dst_rel}\n" + "".join(sel)
    pdir = os.path.join(os.getcwd(), "zsync-patches"); os.makedirs(pdir, exist_ok=True)
    pf = os.path.join(pdir, re.sub(r"[^A-Za-z0-9]+", "_", r["key"]) + "." + direction.replace(">", "") + ".patch")
    open(pf, "w", newline="").write(body)
    print(f"Patch: {pf}\nApply in the {'Zephyr' if dst_repo == zp else 'BingeMote'} checkout: git apply {pf}")
    if a.apply:
        t = sh("git", "apply", "--ignore-whitespace", pf, cwd=dst_repo)
        if t.returncode: sys.exit("git apply failed:\n" + t.stderr.decode())
        rows2 = analyse(bm, zp, log); r2 = row_for(r["key"], rows2)
        ev = "sync" if r2["bh"] == r2["zh"] else "partial"
        append_log(lp, [[str(datetime.date.today()), r["key"], ev, r2["bh"], r2["zh"], head(bm), head(zp), (a.note or f"copied {direction}") + ("" if ev == "sync" else f" (hunks {a.hunks or 'all'}, still differs)")]])
        print(f"Applied to working tree only (not committed). Logged as {ev}.")

def cmd_mark(a):
    bm, zp = roots(a); lp = logpath(a); rows = analyse(bm, zp, read_log(lp)); r = row_for(a.file, rows)
    if r["bh"] != r["zh"] and not a.pin: sys.exit("Files differ. Use --pin to record an accepted difference.")
    append_log(lp, [[str(datetime.date.today()), r["key"], "pin" if r["bh"] != r["zh"] else "sync", r["bh"], r["zh"], head(bm), head(zp), a.note]])
    print("Logged.")

def cmd_prepare(a):
    bm, zp = roots(a); log = read_log(logpath(a)); rows = analyse(bm, zp, log, infer=True)
    os.makedirs(a.outdir, exist_ok=True); n = 0; lines = ["# First copy set\n", "Order: look files first, SetupScreen last. Patches are NOT applied. Build and test each before landing.\n"]
    conflicts, skipped, rest = [], [], []
    for r in rows:
        if r["status"] in ("same", "PINNED"): continue
        if r["cls"] == "never": skipped.append(r); continue
        if r["cls"] == "tests" and not a.with_tests: skipped.append(r); continue
        if r["status"] == "CONFLICT": conflicts.append(r); continue
        if r["status"] == "UNBASED": rest.append(r); continue
        d = "bm->zp" if r["status"] == "BM-NEWER" else "zp->bm"
        hunks, droot = make_patch(r, d)
        if not hunks: continue
        n += 1; dst_repo = zp if d == "bm->zp" else bm
        dst_rel = os.path.relpath(r["zp"] if d == "bm->zp" else r["bp"], dst_repo)
        pf = f"{n:02d}_{re.sub(r'[^A-Za-z0-9]+', '_', r['key'])}.{d.replace('>', '')}.patch"
        open(os.path.join(a.outdir, pf), "w", newline="").write(f"diff --git a/{dst_rel} b/{dst_rel}\n--- a/{dst_rel}\n+++ b/{dst_rel}\n" + "".join(hunks))
        lines.append(f"{n}. {r['key']}  {d}  {len(hunks)} hunk(s){'  UI' if r['ui'] else ''}{'  [' + r['cls'] + ': ' + r['why'] + ']' if r['cls'] == 'diverged' else ''}  -> {pf}")
    open(os.path.join(a.outdir, "COPY-SET.md"), "w").write("\n".join(lines) + "\n")
    c = ["# Conflicts (both sides changed since last in step). Not copied. Pick by hand.\n"] + [f"- {r['key']}  (BM {r['bd']}, ZP {r['zd']}, ui={r['ui']})" for r in conflicts]
    c += ["\n# No common base found (needs a human look)\n"] + [f"- {r['key']}  (BM {r['bd']}, ZP {r['zd']})" for r in rest]
    c += ["\n# Skipped (never-copy or tests)\n"] + [f"- {r['key']} [{r['cls']}]" for r in skipped]
    open(os.path.join(a.outdir, "CONFLICTS.md"), "w").write("\n".join(c) + "\n")
    print(f"{n} patches, {len(conflicts)} conflicts, {len(rest)} no-base, {len(skipped)} skipped -> {a.outdir}")

def cmd_summary(a):
    bm, zp = roots(a); rows = analyse(bm, zp, read_log(logpath(a)), infer=True); bo, zo = only_side(bm, zp)
    print("## Drift summary\n"); print("`" + counts(rows) + f" | only-BM {len(bo)} | only-ZP {len(zo)}`\n")
    for title, st in (("Conflicts", "CONFLICT"), ("BingeMote newer", "BM-NEWER"), ("Zephyr newer", "ZP-NEWER"), ("No base yet", "UNBASED")):
        L = [r for r in rows if r["status"] == st and r["cls"] != "never"]
        print(f"### {title} ({len(L)})"); [print(f"- {'**UI** ' if r['ui'] else ''}{r['key']}") for r in L]; print()

ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
ap.add_argument("--bm"); ap.add_argument("--zp"); ap.add_argument("--log")
sp = ap.add_subparsers(dest="cmd", required=True)
c = sp.add_parser("check"); c.add_argument("--all", action="store_true"); c.add_argument("--csv", action="store_true"); c.add_argument("--ci", action="store_true"); c.add_argument("--release", action="store_true", help="hard check over only the touched shared files; exit 1 unless each is in step or a documented difference"); c.add_argument("--maps", help="with --release: only these map labels, e.g. android,android-test or pc,pc-test (the released target's scope)"); c.add_argument("--touched"); c.add_argument("--side", choices=["bm", "zp"], help="with --touched: exact-match touched paths against this repo side only"); c.add_argument("--infer", action="store_true", help="infer common ancestor from git history"); c.set_defaults(f=cmd_check)
c = sp.add_parser("baseline"); c.add_argument("--write", action="store_true"); c.set_defaults(f=cmd_baseline)
c = sp.add_parser("copy"); c.add_argument("file"); c.add_argument("--hunks"); c.add_argument("--apply", action="store_true"); c.add_argument("--note"); c.add_argument("--direction", choices=["bm->zp", "zp->bm"]); c.add_argument("--force", action="store_true"); c.set_defaults(f=cmd_copy)
c = sp.add_parser("mark"); c.add_argument("file"); c.add_argument("--note", required=True); c.add_argument("--pin", action="store_true"); c.set_defaults(f=cmd_mark)
c = sp.add_parser("prepare-set"); c.add_argument("outdir"); c.add_argument("--with-tests", action="store_true"); c.set_defaults(f=cmd_prepare)
c = sp.add_parser("summary"); c.set_defaults(f=cmd_summary)
a = ap.parse_args(); a.f(a)
