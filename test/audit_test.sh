#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# audit_test.sh: tools/audit.py passes a clean tree and finds each thing that must not be in this repository.
#   sh test/audit_test.sh       exit 0 only if every case passes. No network, no keys, a second.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
AUDIT=$(cd "$HERE/.." && pwd)/tools/audit.py
T=$(mktemp -d "${TMPDIR:-/tmp}/li_audit.XXXXXX")
: "${T:?}"
trap 'rm -rf "$T"' EXIT INT TERM
PASS=0; FAIL=0
ok() { PASS=$((PASS + 1)); echo "ok   $1"; }
bad() { FAIL=$((FAIL + 1)); echo "FAIL $1"; }

refused() {  # case file text words-of-the-finding
  mkdir -p "$T/$1/$(dirname "$2")"
  printf '%s\n' "$3" > "$T/$1/$2"
  if python3 -B "$AUDIT" "$T/$1" | grep -q "^audit: $2.* $4"; then ok "$1"; else bad "$1 passes the audit"; fi
}

mkdir -p "$T/clean/src" "$T/clean/test"
echo 'Lumen OS Live, stock 6.16.24.1' > "$T/clean/README.md"
echo 'run("gsi_tool status");   // asks the system for its state' > "$T/clean/src/A.java"
echo 'a stock G0130' > "$T/clean/test/T.java"
if python3 -B "$AUDIT" "$T/clean" >/dev/null; then ok "a clean tree passes"; else bad "a clean tree is refused"; fi
# put together here, so that this file has none of them
refused home_directory notes.txt "cp app.apk /ho""me/me/x" private
refused private_address notes.txt "adb connect 192.1""68.1.7" private
refused private_key a.pem "-----BEGIN PRIV""ATE KEY-----" private
refused key_file installerkey.pk8 x "a key"
refused readme_system_name README.md "it uses the D""SU" "public text"
refused readme_semicolon README.md "one""; two" "public text"
refused long_dash docs/DESIGN.md "$(printf 'a \342\200\224 b')" "long dash"
refused comment_system_name src/A.java "// asks gs""id" comment
refused model_in_app src/A.java "// only the G01""30" "model in the app"
refused model_in_script assets/a.sh "# the Z9""X" "model in the app"
echo "audit_test: $PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
