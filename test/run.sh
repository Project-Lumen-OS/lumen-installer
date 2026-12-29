#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# run.sh: the tests of Lumen OS Live. They need no projector, no emulator and no signing key. Exit 0 only if all pass.
#   sh test/run.sh [APK]       default: the APK that ./gradlew assemble or sh build.sh has made in build/
# Needs a JDK 17 or newer, Python 3, openssl, mkfs.erofs (erofs-utils) and mksh, the shell of the projector (without it:
# LI_NO_MKSH=1). The first run downloads avbtool of Android into build/tools (LI_AVBTOOL=<file> takes your own).
# Optional (about 1 GB of temp space): the image of a real release through the whole chain up to the start, with its
# SHA256SUMS and SHA256SUMS.sig beside it
#   LI_REAL_IMAGE=/path/system_dsu.img LI_REAL_MODEL=G0155 sh test/run.sh
# LI_ONLY="replace:,next:" runs only the tests whose names start so.
# What runs: the catalog, the core classes (real signatures with the catalog's certificates, the AVB footer byte-equal
# with avbtool), the real root script on a fake projector (stub gsi_tool / getprop / df), the whole engine against a
# fake GitHub (fake_github.py: redirects, Range, truncation, wrong signatures, a catalog that says otherwise, low
# space), the APK, and the two tools tools/release.sh and tools/audit.py.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(cd "$HERE/.." && pwd)
RC=0
JH=${JAVA_HOME:-$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home -v 17 2>/dev/null || true)}
[ -z "$JH" ] && command -v javac >/dev/null 2>&1 && JH=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
[ -n "$JH" ] && [ -x "$JH/bin/javac" ] || { echo "no JDK 17+"; exit 1; }
for c in mkfs.erofs openssl python3 shasum curl; do
  command -v "$c" >/dev/null 2>&1 || { echo "$c missing (README.md, For developers)"; exit 1; }
done
T=$(mktemp -d "${TMPDIR:-/tmp}/li_test.XXXXXX")
case "$T" in *[!A-Za-z0-9._/-]*) echo "temp dir path has unusual characters: $T"; exit 1 ;; esac
SRV=
cleanup() { [ -n "$SRV" ] && kill "$SRV" 2>/dev/null; rm -rf "$T"; }
trap cleanup EXIT INT TERM

echo "== avbtool (AOSP external/avb, MIT licence, android-14.0.0_r67)"
AVBTOOL=${LI_AVBTOOL:-$APP/build/tools/avbtool.py}
AVB_URL='https://android.googlesource.com/platform/external/avb/+/refs/tags/android-14.0.0_r67/avbtool.py?format=TEXT'
AVB_SHA=6f5ba8590b01dfd03430ecc02f3e583de18c2a2469be5746992c8ed417aebe1d
if [ -z "${LI_AVBTOOL:-}" ] && [ ! -f "$AVBTOOL" ]; then
  mkdir -p "$APP/build/tools"
  curl -fsSL --retry 3 "$AVB_URL" | python3 -c 'import base64, sys; sys.stdout.buffer.write(base64.b64decode(sys.stdin.read()))' >"$T/avbtool.py" \
    || { echo "cannot download $AVB_URL"; exit 1; }
  [ "$(shasum -a 256 <"$T/avbtool.py" | cut -c1-64)" = "$AVB_SHA" ] || { echo "avbtool.py from $AVB_URL has another sha256"; exit 1; }
  mv "$T/avbtool.py" "$AVBTOOL"
fi
[ -f "$AVBTOOL" ] || { echo "no $AVBTOOL"; exit 1; }

echo "== test keys (temporary, never kept)"
mkkey() {  # name bits subject
  openssl genpkey -algorithm RSA -pkeyopt "rsa_keygen_bits:$2" -out "$T/$1.pem" 2>/dev/null
  openssl pkcs8 -topk8 -inform PEM -outform DER -nocrypt -in "$T/$1.pem" -out "$T/$1.pk8"
  openssl req -new -x509 -key "$T/$1.pem" -days 30 -subj "/CN=$3" -out "$T/$1.x509.pem" 2>/dev/null
}
mkkey ota 2048 "test ota" && mkkey ota2 2048 "test other" && mkkey avb 4096 "test avb" && mkkey index 2048 "test list" \
  || { echo "openssl failed"; exit 1; }

echo "== fake GitHub"
mkdir -p "$T/gh"
python3 "$HERE/fake_github.py" "$T/gh" "$T/port" &
SRV=$!
i=0; while [ ! -s "$T/port" ] && [ $i -lt 50 ]; do sleep 0.1; i=$((i + 1)); done
[ -s "$T/port" ] || { echo "fake GitHub did not start"; exit 1; }
echo "   on 127.0.0.1:$(cat "$T/port")"

echo "== javac (the engine, the shared parts without Android, the tests)"
mkdir -p "$T/cls"
{ find "$APP/src/org/lumen/installer/core" "$APP/src/org/lumen/snapshot" "$APP/src/org/lumen/download" \
    "$APP/src/org/lumen/report" "$APP/src/org/lumen/about" "$APP/src/org/lumen/stats" "$APP/src/org/lumen/privacy" \
    "$APP/src/org/lumen/contrib" -name '*.java' ! -name NoContact.java ! -name KeystoreSigner.java
  # NoContact and KeystoreSigner ask Android: the made-up projector and a test signer answer for them
  echo "$APP/src/org/lumen/installer/NoContactTransport.java"
  find "$HERE" -maxdepth 1 -name '*.java'; } | sed 's/.*/"&"/' > "$T/srcs.txt"
"$JH/bin/javac" -encoding UTF-8 -source 17 -target 17 -Xlint:-options -d "$T/cls" @"$T/srcs.txt" || { echo "javac failed"; exit 1; }
# the same without the tests, against the classes of Java 8: a stock Android 10 to 12 has little of what came later, and one
# missing method ends the app there (1.0.18 closed itself on a Play 6 instead of sending the system info)
grep -v "^\"$HERE/" "$T/srcs.txt" >"$T/app.txt"
mkdir -p "$T/cls8"
"$JH/bin/javac" -encoding UTF-8 --release 8 -Xlint:-options -d "$T/cls8" @"$T/app.txt" \
  || { echo "FAIL: the app calls what an older Android may not have"; RC=1; }

echo "== tests"
LI_TMP=$T LI_GH_ROOT=$T/gh LI_PORT=$(cat "$T/port") LI_SCRIPT=$APP/assets/lumen_installer.sh LI_APP=$APP \
LI_AVBTOOL=$AVBTOOL LI_OTA_KEY=$T/ota.pk8 LI_OTA_CERT=$T/ota.x509.pem \
LI_OTA2_KEY=$T/ota2.pk8 LI_OTA2_CERT=$T/ota2.x509.pem LI_AVB_KEY_DER=$T/avb.pk8 LI_AVB_KEY_PEM=$T/avb.pem \
LI_INDEX_KEY=$T/index.pk8 LI_INDEX_CERT=$T/index.x509.pem LI_CATALOG_SRC=$HERE/fixtures/catalog-v3.json \
  "$JH/bin/java" -cp "$T/cls" org.lumen.installer.test.LiTests || RC=1

APK=${1:-}
if [ -z "$APK" ]; then
  for f in "$APP/build/LumenInstaller-unsigned.apk" "$APP/build/LumenInstaller.apk"; do [ -f "$f" ] && { APK=$f; break; }; done
fi
if [ -n "$APK" ] && [ -f "$APK" ]; then
  echo "== APK contents ($(basename "$APK"))"
  BT=${BUILD_TOOLS:-${ANDROID_SDK:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}/build-tools/36.0.0}
  L=$(unzip -l "$APK" | awk '{print $4}')
  for f in assets/lumen_installer.sh assets/lumen_carry.sh assets/index/index.x509.pem classes.dex; do
    echo "$L" | grep -qx "$f" || { echo "FAIL: $f missing in the APK"; RC=1; }
  done
  for f in assets/lumen_installer.sh assets/lumen_carry.sh assets/index/index.x509.pem; do
    [ "$(unzip -p "$APK" "$f" | shasum -a 256 | cut -c1-64)" = "$(shasum -a 256 <"$APP/$f" | cut -c1-64)" ] \
      || { echo "FAIL: $f in the APK differs from the tree (rebuild)"; RC=1; }
  done
  # the app copies no firmware to a USB stick
  echo "$L" | grep -q 'stick_dump' && { echo "FAIL: a USB stick copy is in the APK"; RC=1; }
  # the app knows no model: no model certificates, only the list's
  case "$L" in *assets/certs/*) echo "FAIL: model certificates in the APK"; RC=1 ;; esac
  N=$(echo "$L" | grep -c '\.pem$')
  [ "$N" = 1 ] || { echo "FAIL: $N certificates in the APK (only the list's)"; RC=1; }
  if [ -x "$BT/aapt2" ]; then
    "$BT/aapt2" dump badging "$APK" 2>/dev/null | grep -E "^package:|uses-permission:|sdkVersion|targetSdk" | sed 's/^/  /'
    "$BT/aapt2" dump badging "$APK" 2>/dev/null | grep -q "sharedUserId" && { echo "FAIL: sharedUserId"; RC=1; }
  else
    echo "no $BT/aapt2: permissions and signer not looked at (ANDROID_HOME)"
  fi
  if [ -x "$BT/apksigner" ]; then
    "$BT/apksigner" verify --print-certs "$APK" 2>/dev/null | grep -E 'Signer #1 certificate DN' | sed 's/^/  /'
    "$BT/apksigner" verify --print-certs "$APK" 2>/dev/null | grep -q 'CN=Android' && { echo "FAIL: signed with the platform test key"; RC=1; }
  fi
else
  echo "no APK in build/: contents not checked (./gradlew assemble first)"; RC=1
fi
echo "== tools/release.sh: .apk + .apk1 + SHA256SUMS, download-back check (fake gh)"
sh "$HERE/release_test.sh" || RC=1
echo "== tools/audit.py: what must not be in this repository"
sh "$HERE/audit_test.sh" || RC=1
python3 -B "$APP/tools/audit.py" "$APP" || RC=1
[ $RC = 0 ] && echo "ALL LUMEN OS LIVE TESTS PASSED" || echo "LUMEN OS LIVE TESTS FAILED"
exit $RC
