#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
"""copies.py: the files of this repository that lumen-os owns (COPIES.tsv, the rows "copy").

    python3 tools/copies.py check LUMEN_OS             which copies differ, exit 1 if any does
    python3 tools/copies.py update LUMEN_OS [HERE...]  take the files of that checkout, all or the named rows
"""
import filecmp
import glob
import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def rows():
    with open(os.path.join(ROOT, "COPIES.tsv"), encoding="utf-8") as f:
        for line in f:
            if line.strip() and not line.startswith("#"):
                here, kind, there, _ = line.rstrip("\n").split("\t")
                if kind == "copy":
                    yield here, there


def pairs(here, there, lumen_os):
    """(name here, file here, file in lumen-os) of a row: one file, a folder with everything below it, or a pattern"""
    p = os.path.join(ROOT, here)
    if os.path.isdir(p):
        files = [os.path.join(d, n) for d, _, names in os.walk(p) for n in names]
        base = p
    elif "*" in here:
        files, base = glob.glob(p), os.path.dirname(p)
    else:
        files, base = [p], None
    if not files:
        raise SystemExit("copies: nothing here for " + here)
    for f in sorted(files):
        src = os.path.join(lumen_os, there) if base is None else os.path.join(lumen_os, there, os.path.relpath(f, base))
        yield os.path.relpath(f, ROOT), f, src


def main(argv):
    if len(argv) < 3 or argv[1] not in ("check", "update"):
        raise SystemExit(__doc__)
    lumen_os, only = argv[2], argv[3:]
    known = list(rows())
    wrong = set(only) - {h for h, _ in known}
    if wrong:
        raise SystemExit("copies: no row for " + ", ".join(sorted(wrong)))
    n = differ = gone = 0
    for here, there in known:
        if only and here not in only:
            continue
        for name, f, src in pairs(here, there, lumen_os):
            n += 1
            if not os.path.isfile(src):
                gone += 1
                print("not in lumen-os any more: " + name)
            elif not filecmp.cmp(f, src, shallow=False):
                differ += 1
                print(("differs: " if argv[1] == "check" else "updated: ") + name)
                if argv[1] == "update":
                    shutil.copyfile(src, f)
    print("copies: %d files, %d %s, %d gone" % (n, differ, "differ" if argv[1] == "check" else "updated", gone))
    return 1 if gone or (differ and argv[1] == "check") else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
