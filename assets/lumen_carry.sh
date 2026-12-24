#!/system/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# lumen_carry.sh: the picture settings the user made in the XGIMI system go with them into Lumen OS Live.
#
# Where XGIMI keeps them (the same on every XGIMI line with Lumen OS Live):
# - the vendor service keeps every picture value the user sets in its own database on the userdata partition,
#   /data/xgimidisp.db with its write-ahead log: tables disp_settings (owner = window-input-mode-video_type: picture
#   mode, brightness, contrast, colour, sharpness, colour temperature, gamma, dynamic contrast, black level, the light
#   level and the rest, per input, picture mode and signal type) and disp_pic_mode_mapping (libxgimi strings
#   xgimipq.db, /data, xgimidisp.db; the SELinux lines of the vendor service in the problem reports;
#   research/devices/g0082/HDMI_PARITY.md B.1, apps/core/lumen-menu/src/org/lumen/menu/InputCopy.java);
# - the names of the user's own picture modes are the Android setting customize_data_key (newsettings
#   CustomizeDataManager, Lumen CustomModes.SETTING);
# - what the vendor keeps on its own partitions (eye protection, sound effects, keystone, zoom, CEC wake, eARC, lens
#   memory: xgimicri, xgimidatabase) is one store for both systems already and is not touched here.
# A system with its own userdata (Lumen OS Live) starts from the factory table, so the user found every picture
# setting reset. This script carries the vendor's own file over, so the vendor opens the user's values as its own.
#
#   save    on the XGIMI system, as root, run by Lumen Installer right before it starts Lumen OS Live: copies the
#           database and the listed Android settings read only into /metadata/lumen_carry (a new folder of about the
#           database's size, written whole or not at all). Nothing of the XGIMI system changes.
#   load    on Lumen OS, init at post-fs-data (before the vendor service opens its database): puts the copy in place
#           when this system has no database of its own yet (its first start), every file of the copy is whole
#           (sha256, size, SQLite header), it is of this model and of this vendor build, and nothing has the database
#           open. A system with a database of its own keeps it. The copy is deleted after every load.
#   apply   on Lumen OS, at boot completed: writes the carried Android settings that are still unset, once.
#   choice  on Lumen OS, init at post-fs-data before any app: the statistics choice the user made before this system
#           started (2026-12-15, apps/core/lumen-privacy Choice): Lumen OS Live reads /metadata/lumen_choice
#           (Lumen OS Live's app on the XGIMI system writes it), the installed system reads the 64 bytes at misc +
#           48 KiB (the permanent install writes them; the recovery wipe clears /data and /metadata, not misc), else
#           that file. The value becomes persist.lumen.choice.stats, the default of the statistics switch and of
#           automatic problem reports, so a "no" holds from the first start. Every source read is removed or zeroed:
#           it is read once. result chosen 0|1 / none.
#
# The last line of every run is "result <word> [detail]" (save: saved / none; load: imported / kept / skipped / none;
# apply: applied / none). load also sets sys.lumen.carry to that word and keeps the last result in /data/lumen_carry;
# every start after the one that met a copy says that kept result again in sys.lumen.carry_first ("imported MODEL",
# "kept own_database", ...), so a problem report of any later day shows whether the picture came over and why not
# (a forum report on stock 1.3.44: every Live report read sys.lumen.carry none, the first start's word was gone).
# Portability: Android's sh (mksh) with toybox, 32-bit userspaces too: no arithmetic on byte counts above 8 digits.
# Paths are overridable for the host tests (LC_*; init and the installer pass none of them).

DATA=${LC_DATA:-/data}
METADATA=${LC_METADATA:-/metadata}
MISC=${LC_MISC:-/dev/block/by-name/misc}
# the choice block in misc (lumen-privacy Choice.MISC_OFFSET, MISC_SIZE): 64 bytes at 48 KiB = block 768 of 64 bytes
CHOICE_BLOCK=768
CHOICE_MAGIC=LUMEN-CHOICE-V1
PROC=${LC_PROC:-/proc}
SNAP=$METADATA/lumen_carry
STATE=$DATA/lumen_carry

# The vendor's user picture store and the Android settings that belong to it (namespace:key).
DB=xgimidisp.db
FILES="$DB $DB-wal"
SETTINGS="system:customize_data_key"
# a database of many megabytes is not a picture store: refuse it (bytes; the stores seen are well under 1 MiB)
CAP=16777216
FORMAT=1

prop() { getprop "$1" 2>/dev/null; }
have() { command -v "$1" >/dev/null 2>&1; }
sha() { sha256sum "$1" 2>/dev/null | awk '{print $1}'; }
fsize() { ls -lnL "$1" 2>/dev/null | awk '{print $5}'; }
model() { m=$(prop ro.boot.xgimi.modelname); [ -n "$m" ] || m=$(prop ro.xgimi.modelname); echo "$m"; }
vendor_build() { prop ro.vendor.build.fingerprint; }
result() { echo "result $*"; }
# a size we accept: digits only, at most 8 of them (32-bit safe), not above CAP
size_ok() {
  case "$1" in ''|*[!0-9]*) return 1 ;; esac
  [ ${#1} -le 8 ] && [ "$1" -le "$CAP" ]
}
# the first 15 bytes of an SQLite 3 database
sqlite_file() { [ "$(head -c 15 "$1" 2>/dev/null)" = "SQLite format 3" ]; }
# name:sha256 of every listed file present in folder $1, one line
sums() {
  for f in $FILES; do
    [ -f "$1/$f" ] && printf '%s:%s ' "$f" "$(sha "$1/$f")"
  done
  echo
}
allowed() {
  for s in $SETTINGS; do [ "$s" = "$1" ] && return 0; done
  return 1
}

save() {
  m=$(model)
  case "$m" in [A-Z][0-9][0-9][0-9][0-9]) ;; *) result none no_model; return 0 ;; esac
  fp=$(vendor_build)
  case "$fp" in ''|*[!A-Za-z0-9._:/+-]*) result none no_vendor_build; return 0 ;; esac
  [ -f "$DATA/$DB" ] || { result none no_database; return 0; }
  sqlite_file "$DATA/$DB" || { result none not_sqlite; return 0; }
  for f in $FILES; do
    [ -f "$DATA/$f" ] || continue
    size_ok "$(fsize "$DATA/$f")" || { result none too_big "$f"; return 0; }
  done
  NEW=$METADATA/.lumen_carry.new
  rm -rf "$NEW"
  mkdir -p "$NEW" && chmod 700 "$NEW" || { result none no_folder; return 0; }
  # a copy the vendor did not write to meanwhile: the same sums before, of the copy and after (three tries)
  ok=
  for try in 1 2 3; do
    for f in $FILES; do rm -f "$NEW/$f"; done
    a=$(sums "$DATA")
    for f in $FILES; do
      [ -f "$DATA/$f" ] || continue
      cp "$DATA/$f" "$NEW/$f" 2>/dev/null || { rm -rf "$NEW"; result none copy_failed "$f"; return 0; }
    done
    b=$(sums "$NEW")
    c=$(sums "$DATA")
    if [ "$a" = "$b" ] && [ "$b" = "$c" ]; then ok=1; break; fi
    sleep 1
  done
  [ -n "$ok" ] || { rm -rf "$NEW"; result none busy; return 0; }
  {
    echo "format=$FORMAT"
    echo "model=$m"
    echo "vendor=$fp"
    for f in $FILES; do
      [ -f "$NEW/$f" ] && echo "file=$f $(sha "$NEW/$f") $(fsize "$NEW/$f")"
    done
    if have settings && have base64; then
      for s in $SETTINGS; do
        v=$(settings get "${s%%:*}" "${s#*:}" 2>/dev/null)
        [ -n "$v" ] && [ "$v" != null ] || continue
        echo "set=$s $(printf '%s' "$v" | base64 | tr -d '\n')"
      done
    fi
  } >"$NEW/carry.conf" || { rm -rf "$NEW"; result none no_space; return 0; }
  # whole or not at all: the previous copy goes, the new folder takes its name
  rm -rf "$SNAP"
  mv "$NEW" "$SNAP" || { rm -rf "$NEW"; result none no_folder; return 0; }
  sync
  result saved "$(sums "$SNAP")"
}

# the value of key $1 in the copy's carry.conf (first line only)
conf() { sed -n "s/^$1=//p" "$SNAP/carry.conf" 2>/dev/null | head -n 1; }
# something has a file of the vendor's database open
in_use() {
  for l in "$PROC"/[0-9]*/fd/*; do
    t=$(readlink "$l" 2>/dev/null) || continue
    case "$t" in "$DATA/$DB"|"$DATA/$DB"-*) return 0 ;; esac
  done
  return 1
}
# the kept result of the start that met a copy, as sys.lumen.carry_first (letters, digits, space, _ . - only)
first() {
  l=$(head -n 1 "$STATE/last" 2>/dev/null | tr -cd 'A-Za-z0-9_ .-' | cut -c1-80)
  [ -n "$l" ] && have setprop && setprop sys.lumen.carry_first "$l" 2>/dev/null
  return 0
}
loaded() {  # word detail: the last line, the property and the kept result
  mkdir -p "$STATE" 2>/dev/null && chmod 700 "$STATE" 2>/dev/null
  echo "$1 $2" >"$STATE/last" 2>/dev/null
  have setprop && setprop sys.lumen.carry "$1" 2>/dev/null
  first
  rm -rf "$SNAP"
  result "$1" "$2"
}

load() {
  [ -f "$SNAP/carry.conf" ] || { [ -d "$SNAP" ] && rm -rf "$SNAP"; have setprop && setprop sys.lumen.carry none 2>/dev/null; first; result none no_copy; return 0; }
  [ "$(conf format)" = "$FORMAT" ] || { loaded skipped format; return 0; }
  [ "$(conf model)" = "$(model)" ] || { loaded skipped other_model; return 0; }
  [ -n "$(conf vendor)" ] && [ "$(conf vendor)" = "$(vendor_build)" ] || { loaded skipped other_vendor_build; return 0; }
  for f in $FILES; do
    [ -e "$DATA/$f" ] && { loaded kept own_database; return 0; }
  done
  in_use && { loaded skipped in_use; return 0; }
  # every listed file of the copy: whole, and the database itself is there and is a database
  grep -q "^file=$DB " "$SNAP/carry.conf" || { loaded skipped no_database; return 0; }
  sed -n 's/^file=//p' "$SNAP/carry.conf" >"$SNAP/files" 2>/dev/null
  while read -r f s n; do
    case " $FILES " in *" $f "*) ;; *) loaded skipped unknown_file; return 0 ;; esac
    size_ok "$n" && [ "$(fsize "$SNAP/$f")" = "$n" ] && [ "$(sha "$SNAP/$f")" = "$s" ] || { loaded skipped damaged; return 0; }
  done <"$SNAP/files"
  sqlite_file "$SNAP/$DB" || { loaded skipped not_sqlite; return 0; }
  # into place as the vendor keeps it (root:system 0600): a temporary name first, then a hard link that never
  # replaces a file (the log before the database, so the database is never there without its log)
  placed=
  for f in "$DB-wal" "$DB"; do
    grep -q "^file=$f " "$SNAP/carry.conf" || continue
    t=$DATA/.lumen_carry.$f
    rm -f "$t"
    cp "$SNAP/$f" "$t" && chown root:system "$t" && chmod 600 "$t" || { rm -f "$t"; for p in $placed; do rm -f "$DATA/$p"; done; loaded skipped copy_failed; return 0; }
    if ! ln "$t" "$DATA/$f" 2>/dev/null; then
      rm -f "$t"
      for p in $placed; do rm -f "$DATA/$p"; done
      loaded skipped vendor_first
      return 0
    fi
    rm -f "$t"
    placed="$placed $f"
  done
  for p in $placed; do have restorecon && restorecon "$DATA/$p" 2>/dev/null; done
  mkdir -p "$STATE" && chmod 700 "$STATE"
  grep '^set=' "$SNAP/carry.conf" >"$STATE/settings.pending" 2>/dev/null || rm -f "$STATE/settings.pending"
  sync
  loaded imported "$(conf model)"
}

apply() {
  p=$STATE/settings.pending
  [ -f "$p" ] || { result none no_settings; return 0; }
  have settings && have base64 || { result none no_settings_tool; return 0; }
  n=0
  while IFS= read -r l; do
    case "$l" in set=*) ;; *) continue ;; esac
    v=${l#set=}
    key=${v%% *}
    b=${v#* }
    allowed "$key" || continue
    case "$b" in ''|*[!A-Za-z0-9+/=]*) continue ;; esac
    ns=${key%%:*}
    k=${key#*:}
    cur=$(settings get "$ns" "$k" 2>/dev/null)
    [ -z "$cur" ] || [ "$cur" = null ] || continue
    val=$(printf '%s' "$b" | base64 -d 2>/dev/null)
    [ -n "$val" ] || continue
    settings put "$ns" "$k" "$val" >/dev/null 2>&1 && n=$((n + 1))
  done <"$p"
  rm -f "$p"
  result applied "$n"
}

# the value of a choice text (the magic line, then stats=0|1, NUL padding taken out first), "" for anything else
choice_of() {
  t=$(tr -d '\000' 2>/dev/null)
  case "$t" in
    "$CHOICE_MAGIC
stats=0") echo 0 ;;
    "$CHOICE_MAGIC
stats=1") echo 1 ;;
  esac
}

choice() {
  v=""
  f=$METADATA/lumen_choice
  if [ "$(prop ro.gsid.image_running)" != 1 ] && [ -e "$MISC" ]; then
    v=$(dd if="$MISC" bs=64 skip=$CHOICE_BLOCK count=1 2>/dev/null | choice_of)
    # read once: the block is zeroed (only a block that held a choice: misc is the boot loader's too)
    [ -z "$v" ] || dd if=/dev/zero of="$MISC" bs=64 seek=$CHOICE_BLOCK count=1 conv=notrunc 2>/dev/null \
      || echo "the choice in misc could not be cleared"
  fi
  if [ -f "$f" ]; then
    w=$(choice_of <"$f")
    [ -n "$v" ] || v=$w
    rm -f "$f"
  fi
  [ -n "$v" ] || { result none; return 0; }
  setprop persist.lumen.choice.stats "$v"
  result chosen "$v"
}

case "${1:-}" in
  save) save ;;
  load) load ;;
  apply) apply ;;
  choice) choice ;;
  *) echo "usage: lumen_carry.sh save|load|apply|choice" >&2; exit 2 ;;
esac
exit 0
