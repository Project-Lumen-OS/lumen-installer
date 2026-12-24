#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
"""audit.py: what must not be in this repository (part of the tests; exit 1 on any finding).

  - README files: plain words, no names of the system parts behind the app, no long dashes, no semicolons (commands in a
    ``` block are not judged)
  - every file: no home directory, no address of a private network, no private key, no token
  - code comments and texts (.java, .sh, .xml): the system parts by what they do, not by their names. The names that the
    code must call (gsi_tool, /metadata/gsi/dsu, ro.gsid.image_running, the image paths) stay on code lines
  - no model in the app (codes of any line, boards, names), comments included: the signed catalog knows the models. The
    tests, their recorded data and docs/ may name them
Names of people and computers have no list here: a public list would tell what it protects.
    python3 tools/audit.py DIR [--commit-message TEXT]
"""
import os
import re
import subprocess
import sys

WORDS = re.compile(r"\bDSU\b|\bgsid\b|gsi_tool|vbmeta|Dynamic System", re.I)
PROSE_BAD = re.compile("[\u2013\u2014;]")
DASH = re.compile("[\u2013\u2014]")
# each pattern is written so that it does not match its own text
PRIVATE = re.compile(r"(?<![\w.])/(?:home|Users)/\w|"
                     r"(?<![\w.])(?:10\.\d{1,3}|192\.168|172\.(?:1[6-9]|2\d|3[01])|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7]))(?:\.\d{1,3}){2}(?![\w.])|"
                     r"-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY|\bgh[opsru]_[A-Za-z0-9]{30}|\bgithub_pat_\w{40}|\bAKIA[0-9A-Z]{16}\b|\bAIza[\w-]{35}|"
                     r"\b[\w.-]+\.(?:lan|ts\.net)\b")
KEY_FILES = re.compile(r".*\.(?:pk8|jks|keystore|p12|pfx|key)$|.*\.apk1?$|^\.env$")
COMMENT_BAD = re.compile(r"\bDSU\b|\bgsid\b|Dynamic System", re.I)
MODELS = re.compile(r"G0(?!000)[0-9]{3}|H0(?!000)[0-9]{3}|mt9[0-9]{3}|mt5[0-9]{3}|horse_popular|goat_elegant|dragon_healthy|"
                    r"\bZ9X\b|\bX50\b|\bTITAN\b|\bRS ?30\b|Play 6")
APP = ("src/", "res/", "assets/", "contrib-off/", "AndroidManifest.xml")
# not made here: the licence texts, the Gradle wrapper
FOREIGN = ("LICENSE", "LICENSES/", "gradlew", "gradle/wrapper/")


def comment_part(path, line):
    s = line.strip()
    if path.endswith(".sh"):
        return s if s.startswith("#") else (s.split(" # ", 1)[1] if " # " in s else "")
    if path.endswith(".java"):
        if s.startswith(("*", "/*", "//")):
            return s
        return s.split("//", 1)[1] if "//" in s and "://" not in s.split("//", 1)[0][-1:] + "//" else ""
    if path.endswith(".xml"):
        return s if "<!--" in s or not s.startswith("<") else re.sub(r"<[^>]*>", "", s)
    return s


def one(rel, text):
    app, block = rel.startswith(APP), False
    for n, line in enumerate(text.splitlines(), 1):
        where = "%s:%d" % (rel, n)
        m = PRIVATE.search(line)
        if m:
            yield where + " private"   # the text is not repeated: the log of a run is public too
        if DASH.search(line) and not app and not rel.startswith("test/"):
            yield where + " long dash"
        if line.startswith("```"):
            block = not block
        if rel.startswith("README") and not block:
            for rx in (WORDS, PROSE_BAD):
                m = rx.search(line)
                if m:
                    yield where + " public text: %r" % m.group(0)
        elif app and rel.endswith((".java", ".sh", ".xml")):
            m = COMMENT_BAD.search(comment_part(rel, line))
            if m:
                yield where + " comment: %r" % m.group(0)
            m = MODELS.search(line)
            if m:
                yield where + " model in the app: " + m.group(0)


def files_of(d):
    """what Git has of DIR (a note or a log that lies beside it is not in the repository), else every file"""
    if os.path.exists(os.path.join(d, ".git")):
        out = subprocess.run(["git", "-C", d, "ls-files", "-z"], capture_output=True, text=True, check=True).stdout
        return [f for f in out.split("\0") if f and os.path.isfile(os.path.join(d, f))]
    return sorted(os.path.relpath(os.path.join(root, f), d) for root, _, files in os.walk(d) for f in files
                  if os.path.relpath(root, d).split(os.sep)[0] not in (".gradle", "build"))


def main(argv):
    d = argv[1]
    found = []
    for rel in files_of(d):
        if rel.startswith(FOREIGN):
            continue
        if KEY_FILES.match(os.path.basename(rel)):
            found.append(rel + " a key or a built thing")
        try:
            with open(os.path.join(d, rel), encoding="utf-8") as t:
                found += one(rel, t.read())
        except UnicodeDecodeError:
            continue
    if "--commit-message" in argv:
        msg = argv[argv.index("--commit-message") + 1]
        for rx in (WORDS, PROSE_BAD, PRIVATE):
            if rx.search(msg):
                found.append("commit message: %r" % rx.search(msg).group(0))
    for x in found:
        print("audit: " + x)
    print("audit: %d findings" % len(found))
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
