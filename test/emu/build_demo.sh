#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# build_demo.sh: a DEMO build of Lumen Installer for the Android emulator only (never for a projector): a copy of the
# app in a temp dir with test/emu/AndroidHost.java in place of the real one (a stock Z9X HB with a simulated root
# side), with DEMO after its name. Everything else is the real code: real GitHub, real download, sha256, the
# AVB footer, the UI.
#   sh test/emu/build_demo.sh OUT_APK
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(cd "$HERE/../.." && pwd)
OUT=${1:?OUT_APK}
T=$(mktemp -d "${TMPDIR:-/tmp}/li_demo.XXXXXX")
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/app"
cp -R "$APP/AndroidManifest.xml" "$APP/res" "$APP/assets" "$APP/src" "$T/app/"
cp "$HERE/AndroidHost.java" "$T/app/src/org/lumen/installer/AndroidHost.java"
cp "$APP/R_EXTRA_PACKAGES" "$T/app/"
N=$T/app/res/values/strings_nt.xml
sed 's|\(<string name="app_name"[^>]*>[^<]*\)</string>|\1 DEMO</string>|' "$N" >"$T/strings.xml"
grep -q ' DEMO</string>' "$T/strings.xml" || { echo "no app_name in $N"; exit 1; }
mv "$T/strings.xml" "$N"
K=${LI_KEY_DIR:?LI_KEY_DIR, a folder with a test key: README.md, For developers}
# the font of the real build (build.sh fetches and checks it into build/fonts)
[ -f "$APP/build/fonts/Onest-Variable.ttf" ] || { echo "build the app once first (./gradlew assemble)"; exit 1; }
mkdir -p "$T/app/assets/fonts"
cp "$APP/build/fonts/Onest-Variable.ttf" "$APP/build/fonts/OFL-Onest.txt" "$T/app/assets/fonts/"
KEY_PK8=$K/installerkey.pk8 KEY_PEM=$K/installerkey.x509.pem MIN_SDK=29 TARGET_SDK=29 BUILD_DIR=$T/build \
  sh "$APP/tools/build_apk.sh" "$T/app" "$OUT"
