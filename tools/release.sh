#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# release.sh: publish and check a release of Lumen OS Live on Project-Lumen-OS/lumen-installer (gh logged in as a maintainer).
#   sh tools/release.sh publish APK NOTES    APK = sh build.sh in a clean clone of main, signed with the published key
#   sh tools/release.sh verify VERSION       only the download-back check of a published release
# A release holds the app twice with the same bytes: lumen-installer-<ver>.apk (adb install) and
# lumen-installer-<ver>.apk1 (the XGIMI file manager opens this ending, the README sends users to it), plus SHA256SUMS
# listing both. publish refuses an APK whose version is not the one in AndroidManifest.xml, whose signer is not the
# published key (PIN in build.sh), or whose tag exists. After the upload every file is downloaded back from the public
# URL: sha256 against SHA256SUMS, .apk and .apk1 equal the local APK, the signer, releases/latest is the new tag.
# Ends with RELEASE_GREEN. Test hooks (test/release_test.sh): LI_GH, LI_AAPT2, LI_APKSIGNER, LI_DL_BASE, LI_RETRY_SLEEP.
set -eu
HERE=$(cd "$(dirname "$0")/.." && pwd)
REPO=Project-Lumen-OS/lumen-installer
BT=${BUILD_TOOLS:-${ANDROID_SDK:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}/build-tools/36.0.0}
GH=${LI_GH:-gh}
AAPT2=${LI_AAPT2:-$BT/aapt2}
APKSIGNER=${LI_APKSIGNER:-$BT/apksigner}
DL_BASE=${LI_DL_BASE:-https://github.com/$REPO/releases/download}
RETRY_SLEEP=${LI_RETRY_SLEEP:-5}
PIN=$(sed -n 's/^PIN=//p' "$HERE/build.sh")
T=$(mktemp -d "${TMPDIR:-/tmp}/li_release.XXXXXX")
trap 'rm -rf "$T"' EXIT INT TERM
die() { echo "release: $*" >&2; exit 1; }
log() { echo "release: $*"; }
[ ${#PIN} = 64 ] || die "no certificate PIN in $HERE/build.sh"

asset() { echo "lumen-installer-$1"; }
signer() { "$APKSIGNER" verify --print-certs "$1" 2>/dev/null | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1; }

fetch() {  # url out: a fresh upload can take a moment to appear on the download URL
  i=0
  while [ $i -lt 5 ]; do
    curl -fsSL --retry 3 -o "$2" "$1" 2>/dev/null && return 0
    i=$((i + 1)); sleep "$RETRY_SLEEP"
  done
  return 1
}

verify() {  # VERSION [LOCAL_APK]
  N=$(asset "$1"); B=$T/back-$1
  rm -rf "$B"; mkdir -p "$B"
  for f in "$N.apk" "$N.apk1" SHA256SUMS; do
    fetch "$DL_BASE/v$1/$f" "$B/$f" || die "v$1: $f cannot be downloaded from $DL_BASE/v$1/"
  done
  [ "$(awk '{print $2}' "$B/SHA256SUMS" | sort | tr '\n' ' ')" = "$N.apk $N.apk1 " ] \
    || die "v$1: SHA256SUMS must list exactly $N.apk and $N.apk1"
  ( cd "$B" && shasum -a 256 -c SHA256SUMS >/dev/null 2>&1 ) || die "v$1: a downloaded file does not match SHA256SUMS"
  cmp -s "$B/$N.apk" "$B/$N.apk1" || die "v$1: $N.apk1 is not the same file as $N.apk"
  if [ $# -gt 1 ]; then cmp -s "$B/$N.apk" "$2" || die "v$1: the downloaded $N.apk is not the local $2"; fi
  [ "$(signer "$B/$N.apk1")" = "$PIN" ] || die "v$1: $N.apk1 is not signed with the published key"
  log "v$1: $N.apk and $N.apk1 downloaded back, same bytes, in SHA256SUMS, signer $PIN"
}

publish() {  # APK NOTES
  [ -f "$1" ] || die "no APK $1"
  [ -f "$2" ] || die "no release notes $2"
  BADGING=$("$AAPT2" dump badging "$1" 2>/dev/null) || die "aapt2 cannot read $1"
  PKG=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
  V=$(echo "$BADGING" | sed -n "s/^package: .* versionName='\([^']*\)'.*/\1/p")
  MV=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$HERE/AndroidManifest.xml" | head -1)
  [ "$PKG" = org.lumen.installer ] || die "$1 is not Lumen Installer ($PKG)"
  case $V in ''|*[!0-9.]*) die "odd version '$V' in $1" ;; esac
  [ "$V" = "$MV" ] || die "$1 is version $V, AndroidManifest.xml says $MV"
  [ "$(signer "$1")" = "$PIN" ] || die "$1 is not signed with the published key ($PIN)"
  ! "$GH" release view "v$V" --repo "$REPO" >/dev/null 2>&1 || die "v$V already exists on $REPO"
  N=$(asset "$V"); S=$T/stage
  mkdir -p "$S"
  cp "$1" "$S/$N.apk"
  cp "$1" "$S/$N.apk1"
  ( cd "$S" && shasum -a 256 "$N.apk" "$N.apk1" > SHA256SUMS )
  log "v$V: $N.apk, $N.apk1, SHA256SUMS"
  "$GH" release create "v$V" --repo "$REPO" --target main --title "Lumen OS Live $V" --notes-file "$2" --latest \
    "$S/$N.apk" "$S/$N.apk1" "$S/SHA256SUMS" || die "gh release create v$V failed"
  verify "$V" "$1"
  L=$("$GH" release view --repo "$REPO" --json tagName -q .tagName 2>/dev/null || true)
  [ "$L" = "v$V" ] || die "v$V is published but releases/latest is '$L'"
  log "releases/latest is v$V"
}

case ${1:-} in
  publish) [ $# = 3 ] || die "usage: release.sh publish APK NOTES"; publish "$2" "$3" ;;
  verify) [ $# = 2 ] || die "usage: release.sh verify VERSION"; verify "$2" ;;
  *) die "usage: release.sh publish APK NOTES | verify VERSION" ;;
esac
echo RELEASE_GREEN
