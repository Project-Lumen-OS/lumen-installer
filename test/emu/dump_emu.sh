#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# dump_emu.sh: the root dump job of assets/lumen_installer.sh on an Android emulator, the way the stock debugserver
# service runs it: the real sh (mksh) and toybox, root, an init-like environment (no TMPDIR, init's PATH), the job dir
# inside a data folder. Then checks what the app would collect: one commands.txt line and one file per table line, the
# logs, the partition table, super's metadata byte for byte, slots, the Live and update state, errors.txt, and that an
# app uid can read every file.
#   sh test/emu/dump_emu.sh SERIAL [SCRIPT]       SERIAL must be an emulator (emulator-NNNN), never a projector
# Ends with EMU_DUMP_GREEN, exit 0. The script of 1.0.11 ends RED on the same emulator: commands.txt of 0 bytes.
set -eu
S=${1:?emulator serial}
case "$S" in emulator-[0-9]*) ;; *) echo "not an emulator: $S (this test never runs on a projector)"; exit 2 ;; esac
HERE=$(cd "$(dirname "$0")/.." && pwd)
SCRIPT=${2:-$HERE/../assets/lumen_installer.sh}
A="adb -s $S"
T=$(mktemp -d "${TMPDIR:-/tmp}/li_emu_dump.XXXXXX")
: "${T:?}"
trap 'rm -rf "$T"' EXIT INT TERM
$A root >/dev/null 2>&1 || true
$A wait-for-device
[ "$($A shell id -u | tr -d '\r')" = 0 ] || { echo "no root on $S (use a google_apis image)"; exit 1; }
R=/data/local/tmp/li_emu/root
$A shell "rm -rf /data/local/tmp/li_emu; mkdir -p $R"
$A push "$SCRIPT" "$R/lumen_installer.sh" >/dev/null
$A shell "printf 'ACTION=dump\nNONCE=00112233445566aa\n' > $R/job.conf"
$A shell "env -i PATH=/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin ANDROID_DATA=/data ANDROID_ROOT=/system /system/bin/sh $R/lumen_installer.sh; echo rc=\$?" >"$T/run.txt" 2>&1
$A shell "cat $R/status.txt" >"$T/status.txt"
$A pull "$R/dump" "$T/dump" >/dev/null 2>&1 || mkdir -p "$T/dump"
# an app uid (shell, 2000) reads every file the job made
$A shell "su 2000 sh -c 'for f in $R/dump/*; do head -c 1 \"\$f\" >/dev/null || echo UNREADABLE \$f; done'" >"$T/perm.txt" 2>&1
# super's metadata area as the device has it (the length the job wrote on its first line)
L=$(sed -n '1s/^super metadata: .*bytes 0-\([0-9]*\), base64$/\1/p' "$T/dump/super_head.txt" 2>/dev/null || true)
DEV_SHA=
[ -n "$L" ] && DEV_SHA=$($A shell "dd if=/dev/block/by-name/super bs=512 count=$((L / 512)) 2>/dev/null | sha256sum" | awk '{print $1}')
$A shell "rm -rf /data/local/tmp/li_emu"
python3 -B - "$SCRIPT" "$T" "$DEV_SHA" <<'EOF'
import base64, hashlib, os, re, sys
script, t, dev_sha = sys.argv[1], sys.argv[2], sys.argv[3]
src = open(script).read()
tb = src[src.index("  dump_table() {"):src.index("    for v in $DUMPSYS; do")]
names = re.findall(r"\n      '([a-z0-9_]+)\|", tb)
ds = src[src.index("  DUMPSYS='") + 11:]
for v in ds[:ds.index("'")].split():
    names.append("dumpsys_" + (v if v.startswith("activity_") else v.replace(".", "_").lower()))
d = os.path.join(t, "dump")
bad = []
def need(c, what):
    print(("ok   " if c else "FAIL ") + what)
    if not c: bad.append(what)
status = open(os.path.join(t, "status.txt")).read()
need("LUMENINST_DONE 00112233445566aa" in status, "the job ends DONE")
cmds = open(os.path.join(d, "commands.txt")).read().splitlines() if os.path.exists(os.path.join(d, "commands.txt")) else []
need(len(cmds) == len(names), "commands.txt: %d lines for %d table lines" % (len(cmds), len(names)))
need(all(i < len(cmds) and cmds[i].startswith(n + " rc=") for i, n in enumerate(names)), "commands.txt in table order")
missing = [n for n in names if not os.path.exists(os.path.join(d, n + ".txt"))]
need(not missing, "one file per table line (missing: %s)" % missing[:8])
size = lambda n: os.path.getsize(os.path.join(d, n + ".txt")) if os.path.exists(os.path.join(d, n + ".txt")) else 0
for n in ("getprop", "root_env", "logcat", "dmesg", "partitions", "by_name", "lpdump_json", "super_head", "slots", "gsi_status", "live", "update_engine", "df"):
    need(size(n) > 0, "%s.txt has %d bytes" % (n, size(n)))
need(size("logcat") > 100000, "logcat -b all is the whole log (%d bytes)" % size("logcat"))
need(os.path.exists(os.path.join(d, "errors.txt")), "errors.txt is there")
errs = open(os.path.join(d, "errors.txt")).read() if os.path.exists(os.path.join(d, "errors.txt")) else ""
fails = [l for l in errs.splitlines() if re.match(r"^[a-z0-9_]+ rc=-?[0-9]+: ", l)]
need(("KV dump_failed=%d" % len(fails)) in status and ("KV dump_cmds=%d" % len(names)) in status, "the job counts %d lines, %d failed or empty" % (len(names), len(fails)))
for l in fails:
    print("     errors.txt: " + l[:160])
env = open(os.path.join(d, "root_env.txt")).read() if size("root_env") else ""
need("MIRBSD KSH" in env and "context u:r:" in env, "root_env names the shell and the context")
sh = open(os.path.join(d, "super_head.txt")).read() if size("super_head") else ""
m = re.match(r"super metadata: metadata_max_size (\d+) slots (\d+), bytes 0-(\d+), base64\n", sh)
need(bool(m), "super_head first line")
if m:
    got = base64.b64decode("".join(sh.split("\n", 1)[1].split()))
    need(len(got) == int(m.group(3)) and hashlib.sha256(got).hexdigest() == dev_sha, "super's metadata area byte for byte (%d bytes)" % len(got))
need(open(os.path.join(t, "perm.txt")).read().strip() == "", "an app uid reads every file: " + open(os.path.join(t, "perm.txt")).read().strip()[:200])
print("EMU_DUMP_GREEN" if not bad else "EMU_DUMP_RED: %d" % len(bad))
sys.exit(1 if bad else 0)
EOF
