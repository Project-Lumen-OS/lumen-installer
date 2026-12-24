#!/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# release_test.sh: tools/release.sh against a fake gh, aapt2 and apksigner, downloads from a local folder (file://).
#   sh test/release_test.sh       exit 0 only if every case passes. No network, no keys, a few seconds.
# Proves: a release gets the .apk, the .apk1 with the same bytes and SHA256SUMS listing both, and is refused or
# reported red when the version, the signer or the tag is wrong, when the .apk1 is missing or differs after the upload,
# or when releases/latest is another tag.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(cd "$HERE/.." && pwd)
REL=$APP/tools/release.sh
T=$(mktemp -d "${TMPDIR:-/tmp}/li_reltest.XXXXXX")
trap 'rm -rf "$T"' EXIT INT TERM
PIN=$(sed -n 's/^PIN=//p' "$APP/build.sh")
VER=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml" | head -1)
N=lumen-installer-$VER
PASS=0; FAIL=0
mkdir -p "$T/bin"

# gh: release view TAG / release view --json tagName (latest) / release create TAG ... FILES, kept in $T/gh/TAG
cat > "$T/bin/gh" <<'EOF'
#!/bin/sh
D=$FAKE_GH
[ "$1 $2" = "release view" ] && [ "$3" = --repo ] && { cat "$D/latest" 2>/dev/null; exit 0; }
[ "$1 $2" = "release view" ] && { [ -d "$D/$3" ]; exit; }
[ "$1 $2" = "release create" ] || exit 2
TAG=$3; shift 3
mkdir -p "$D/$TAG"
skip=0
for a in "$@"; do
  [ $skip = 1 ] && { skip=0; continue; }
  case $a in --repo|--target|--title|--notes-file) skip=1; continue ;; -*) continue ;; esac
  b=$(basename "$a")
  case "${FAKE_GH_MODE:-}:$b" in
    drop_apk1:*.apk1) continue ;;
    corrupt_apk1:*.apk1) { cat "$a"; echo x; } > "$D/$TAG/$b"; continue ;;
  esac
  cp "$a" "$D/$TAG/$b"
done
[ "${FAKE_GH_MODE:-}" = not_latest ] || echo "$TAG" > "$D/latest"
EOF
cat > "$T/bin/aapt2" <<'EOF'
#!/bin/sh
echo "package: name='${FAKE_PKG:-org.lumen.installer}' versionCode='1' versionName='$FAKE_VER' platformBuildVersionName='14'"
EOF
cat > "$T/bin/apksigner" <<'EOF'
#!/bin/sh
echo "Signer #1 certificate DN: CN=Lumen Installer"
echo "Signer #1 certificate SHA-256 digest: $FAKE_DIGEST"
EOF
chmod +x "$T/bin/gh" "$T/bin/aapt2" "$T/bin/apksigner"
head -c 4096 /dev/urandom > "$T/app.apk"
echo "Lumen Installer test notes" > "$T/notes.md"

run() {  # name expect(0|1) env... -- release.sh args
  name=$1; want=$2; shift 2
  rm -rf "$T/gh"; mkdir -p "$T/gh"
  env FAKE_GH="$T/gh" FAKE_VER="$VER" FAKE_DIGEST="$PIN" LI_GH="$T/bin/gh" LI_AAPT2="$T/bin/aapt2" \
    LI_APKSIGNER="$T/bin/apksigner" LI_DL_BASE="file://$T/gh" LI_RETRY_SLEEP=0 TMPDIR="$T" "$@" > "$T/out" 2>&1
  rc=$?
  green=0; grep -q '^RELEASE_GREEN$' "$T/out" && green=1
  if { [ "$want" = 0 ] && [ $rc = 0 ] && [ $green = 1 ]; } || { [ "$want" = 1 ] && [ $rc != 0 ] && [ $green = 0 ]; }; then
    return 0
  fi
  echo "FAIL $name: rc $rc, green $green"; sed 's/^/    /' "$T/out"; return 1
}
ok() { PASS=$((PASS + 1)); echo "ok $1"; }
bad() { FAIL=$((FAIL + 1)); echo "FAIL $1"; }

c=publish_ships_apk_and_apk1
if run $c 0 sh "$REL" publish "$T/app.apk" "$T/notes.md" \
  && cmp -s "$T/gh/v$VER/$N.apk" "$T/app.apk" && cmp -s "$T/gh/v$VER/$N.apk1" "$T/app.apk" \
  && [ "$(awk '{print $2}' "$T/gh/v$VER/SHA256SUMS" | tr '\n' ' ')" = "$N.apk $N.apk1 " ] \
  && ( cd "$T/gh/v$VER" && shasum -a 256 -c SHA256SUMS >/dev/null ) \
  && [ "$(ls "$T/gh/v$VER" | wc -l | tr -d ' ')" = 3 ]; then ok $c; else bad $c; fi

c=verify_published_release
cp -R "$T/gh" "$T/keep"
if run $c 0 sh -c "cp -R '$T/keep/.' '$T/gh/' && sh '$REL' verify $VER"; then ok $c; else bad $c; fi

c=verify_release_without_apk1_line
if run $c 1 sh -c "cp -R '$T/keep/.' '$T/gh/' && grep -v 'apk1\$' '$T/gh/v$VER/SHA256SUMS' > '$T/s' && mv '$T/s' '$T/gh/v$VER/SHA256SUMS' && sh '$REL' verify $VER"
then ok $c; else bad $c; fi

c=verify_release_without_apk1_file
if run $c 1 sh -c "cp -R '$T/keep/.' '$T/gh/' && rm '$T/gh/v$VER/$N.apk1' && sh '$REL' verify $VER"; then ok $c; else bad $c; fi

c=verify_files_not_in_sums
if run $c 1 sh -c "cp -R '$T/keep/.' '$T/gh/' && echo x >> '$T/gh/v$VER/$N.apk' && echo x >> '$T/gh/v$VER/$N.apk1' && sh '$REL' verify $VER"
then ok $c; else bad $c; fi

c=verify_other_signer
if run $c 1 env FAKE_DIGEST=1111111111111111111111111111111111111111111111111111111111111111 \
  sh -c "cp -R '$T/keep/.' '$T/gh/' && sh '$REL' verify $VER"; then ok $c; else bad $c; fi

c=verify_apk1_other_app
if run $c 1 sh -c "cp -R '$T/keep/.' '$T/gh/' && cd '$T/gh/v$VER' && echo x >> '$N.apk1' && shasum -a 256 '$N.apk' '$N.apk1' > SHA256SUMS && sh '$REL' verify $VER"
then ok $c; else bad $c; fi

c=upload_without_apk1_is_red
if run $c 1 env FAKE_GH_MODE=drop_apk1 sh "$REL" publish "$T/app.apk" "$T/notes.md"; then ok $c; else bad $c; fi

c=apk1_other_bytes_is_red
if run $c 1 env FAKE_GH_MODE=corrupt_apk1 sh "$REL" publish "$T/app.apk" "$T/notes.md"; then ok $c; else bad $c; fi

c=not_latest_is_red
if run $c 1 env FAKE_GH_MODE=not_latest sh "$REL" publish "$T/app.apk" "$T/notes.md"; then ok $c; else bad $c; fi

c=wrong_signer_refused_before_upload
if run $c 1 env FAKE_DIGEST=0000000000000000000000000000000000000000000000000000000000000000 \
  sh "$REL" publish "$T/app.apk" "$T/notes.md" && [ ! -d "$T/gh/v$VER" ]; then ok $c; else bad $c; fi

c=version_not_manifest_refused
if run $c 1 env FAKE_VER=9.9.9 sh "$REL" publish "$T/app.apk" "$T/notes.md" && [ -z "$(ls "$T/gh")" ]; then ok $c; else bad $c; fi

c=other_package_refused
if run $c 1 env FAKE_PKG=org.example sh "$REL" publish "$T/app.apk" "$T/notes.md" && [ -z "$(ls "$T/gh")" ]; then ok $c; else bad $c; fi

c=existing_tag_refused
if run $c 1 sh -c "mkdir -p '$T/gh/v$VER' && sh '$REL' publish '$T/app.apk' '$T/notes.md'" \
  && [ -z "$(ls "$T/gh/v$VER")" ]; then ok $c; else bad $c; fi

echo "release.sh: $PASS passed, $FAIL failed"
[ $FAIL = 0 ]
