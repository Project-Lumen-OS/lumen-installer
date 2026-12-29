#!/system/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# lumen_installer.sh: the root side of Lumen Installer, one job per run.
#
# How it runs: the app copies this file and job.conf into its own files dir, sets
#   vendor.xgimi.system.debug.cmd = "/system/bin/sh <files>/root/lumen_installer.sh"
# and starts XGIMI's stock `debugserver` service (init.xgimi.common.rc: user root, oneshot, seclabel logserver; its
# debugserver.sh ends with `cmd=$(getprop vendor.xgimi.system.debug.cmd); ${cmd}`). The stock
# firmwares are SELinux permissive, so an ordinary app may set that property and start the service. Which route a
# projector has is the signed catalog's (catalog-v3.json "root"; the app knows no maker): such a stock init service, or
# the stock system's own debugging over the network (core/AdbShell starts this script through that adbd as root), with
# the same job.conf either way. The script knows no maker either: the properties and files it checks come in job.conf.
#
# Jobs (job.conf: ACTION=, NONCE=, then the parameters the app computed; parsed, never sourced):
#   probe    read only: what an app cannot see (root, gsi_tool, /metadata/gsi, a trial installed or running, a
#            pending A/B update and what a finished one left, what a failed install left, free space of /data in KiB,
#            size of super in KiB).
#   install  `cat IMG TAIL | gsi_tool install --gsi-size TOTAL --userdata-size USERDATA --no-reboot`, then
#            `gsi_tool enable --single-boot`; writes only the trial's own files (under /data/gsi and /metadata/gsi).
#            Any failure: `gsi_tool wipe`, nothing stays armed. MODEL: the model code the app found in the signed
#            list of projectors; the job runs only when the projector reports that code itself in MODEL_PROP (the
#            property the catalog's match rule named it in).
#   (probe   PRODUCT_PROP: the property of the stock product name, CONFIG_FILE: the model's own config file, when the
#            catalog row checks them; trial_userdata: the bytes of the installed trial's own userdata, gsi_keep: the
#            stock gsi_tool can put a trial system in place alone)
#   replace  the installed trial's system replaced in place, its userdata (the apps and settings made in Lumen OS
#            Live) kept: `cat IMG TAIL | gsi_tool create-partition --partition-name system --size TOTAL` (AOSP
#            gsi_tool's partition install: it deletes the old system_gsi and writes the new one, userdata_gsi, its
#            row in the trial's lp_metadata and its key file stay; `install` makes userdata_gsi anew), then
#            `gsi_tool enable --single-boot`. Only over a trial whose userdata is USERDATA bytes. A failure after the
#            old system went: `gsi_tool wipe` (the unfinished trial goes at its next start anyway).
#   next     what Lumen OS Live asked for (its update screen's "Restart and reinstall", release/ota/image/lumen_ota.sh
#            next): /metadata/lumen_live_next (version=, models=) read as KV and removed; with SHOW (the app's screen,
#            package/activity) that screen opens (am start) when a request was there
#   enable   arm an installed trial for one more boot (MODEL as for install)
#            After install and enable armed the trial: lumen_carry.sh save (the app writes it next to this script,
#            vendors/xgimi/image/lumen_carry.sh): the user's picture settings of this XGIMI system, read only, into
#            /metadata/lumen_carry for Lumen OS Live's first start (KV carry=saved|none, never a failure of the job).
#   remove   gsi_tool wipe (refused while the trial runs), and a request Lumen OS Live left (next) goes with it
#   reboot   sync + reboot (only when the user pressed Restart)
#   dump     read only: the stock system info the user agreed to send (a few MB in the zip, the app adds the stock
#            settings app without its media for a firmware the catalog does not know). Runs every line of dump_table below (getprop, the partition table, dumpsys of every
#            service we study a unit with, pm lists, logcat -b all and the last boot's log, dmesg, lpdump and the super
#            metadata, slots, the trial's and update_engine's state, recovery logs, /proc and /sys reads, the vendor and XGIMI config
#            text files, the stock settings app's own settings), one output file each in $HERE/dump (capped, readable
#            by the app), plus commands.txt (name, exit code, bytes, seconds, command) and errors.txt (every line that
#            failed, ran out of time or gave nothing, with its last output lines). SETTINGS_PKG: the stock settings
#            app the app found (its settings files are read). Partition CONTENT is read only for the sha256 of the A/B
#            firmware partitions of DUMP_HASH (an XGIMI update writes them the same on every unit); a partition in one
#            copy (persist, uenv, tvcertificate, xgimicri, xgimisps, xgimidatabase, project_id ...) is the unit's own
#            and only listed with its size. Never Wi-Fi, accounts, keys, DRM or HDCP material, calibration data. The
#            app removes personal data before anything leaves. The full firmware copy to a USB stick is LumenDump's
#            (apps/LumenDump, apps/core/lumen-dump), not this app's.
# It never reboots on its own and never writes a partition, misc, uenv or vbmeta.
#
# Output (status.txt, tailed by the app): LUMENINST_START <nonce>, KV k=v, LOG text, LUMENINST_DONE <nonce> or
# LUMENINST_FAIL <nonce> <code> [detail].
#
# Portability: Android's sh is mksh with toybox; some projectors have a 32-bit userspace, so the shell never does arithmetic on
# byte counts (only KiB, and byte counts are compared as strings). Paths are overridable for the host tests
# (LI_* variables; the stock init service passes none of them).

HERE=${LI_HERE:-$(cd "$(dirname "$0")" && pwd)}
JOB=$HERE/job.conf
STATUS=${LI_STATUS:-$HERE/status.txt}
METADATA=${LI_METADATA:-/metadata}
DATA=${LI_DATA:-/data}
BYNAME=${LI_BYNAME:-/dev/block/by-name}
SYSBLOCK=${LI_SYSBLOCK:-/sys/class/block}
XGIMICONFIG=${LI_XGIMICONFIG:-/mnt/vendor/xgimiconfig}
MAPPER=${LI_MAPPER:-/dev/block/mapper}
MOUNTS=${LI_MOUNTS:-/proc/mounts}
CACHE=${LI_CACHE:-/cache}
PSTORE=${LI_PSTORE:-/sys/fs/pstore}
# the root of the file system the catalog's paths are on (CONFIG_FILE); the host tests' fake projector tree
FSROOT=${LI_ROOT:-}

# The script knows no model: which models may take a trial is the signed list of projectors' (checked by the app).
# A write job carries the model code the app checked (MODEL) and runs only on a projector that reports that code.

NONCE=
ACTION=
for k in IMG TAIL IMG_SIZE TAIL_SIZE TOTAL USERDATA IMG_SHA TAIL_SHA NEED_KIB MODEL MODEL_PROP PRODUCT_PROP CONFIG_FILE SETTINGS_PKG SHOW JUMP_MODULE JUMP_SHA JUMP_ARGS JUMP_KERNELS JUMP_KEEP JUMP_META; do eval "J_$k="; done

out() { echo "$*" >>"$STATUS" 2>/dev/null; }
kv() { out "KV $1=$2"; }
say() { out "LOG $*"; }
done_() { sync; out "LUMENINST_DONE $NONCE"; exit 0; }
fail() { c=$1; shift; out "LUMENINST_FAIL $NONCE $c $*"; sync; exit 1; }

prop() { getprop "$1" 2>/dev/null; }
have() { command -v "$1" >/dev/null 2>&1; }
free_kib() { df -k "$1" 2>/dev/null | awk 'NR==2 {print $4}'; }
fsize() { ls -lnL "$1" 2>/dev/null | awk '{print $5}'; }   # -L: the size of the file a link points to
sha() { sha256sum "$1" 2>/dev/null | awk '{print $1}'; }
blk_kib() {
  dev=$(readlink -f "$BYNAME/$1" 2>/dev/null) || return 1
  n=${dev##*/}
  [ -r "$SYSBLOCK/$n/size" ] || return 1
  s=$(cat "$SYSBLOCK/$n/size") || return 1
  echo $((s / 2))
}
# the model code as the projector reports it, in the property the catalog's match rule named (none given: unknown)
model() { [ -n "$J_MODEL_PROP" ] && prop "$J_MODEL_PROP"; }

# ---- job.conf: only known keys, only safe characters
[ -r "$JOB" ] || { : >"$STATUS"; echo "LUMENINST_FAIL - bad_job no job.conf" >>"$STATUS"; exit 1; }
while IFS='=' read -r k v; do
  case "$v" in *[!A-Za-z0-9._/,=-]*) continue ;; esac
  case "$k" in
    ACTION) case "$v" in probe|install|replace|next|enable|remove|reboot|dump) ACTION=$v ;; esac ;;
    NONCE) case "$v" in [0-9a-f]*) NONCE=$v ;; esac ;;
    IMG|TAIL|IMG_SIZE|TAIL_SIZE|TOTAL|USERDATA|IMG_SHA|TAIL_SHA|NEED_KIB|MODEL|MODEL_PROP|PRODUCT_PROP|CONFIG_FILE|SETTINGS_PKG|SHOW|STATS|JUMP_MODULE|JUMP_SHA|JUMP_ARGS|JUMP_KERNELS|JUMP_KEEP|JUMP_META) eval "J_$k=\$v" ;;
  esac
done <"$JOB"
[ -n "$NONCE" ] || NONCE=-
if [ -z "${LI_ROOM:-}" ]; then
  : >"$STATUS" 2>/dev/null
  chmod 666 "$STATUS" 2>/dev/null
  out "LUMENINST_START $NONCE"
fi
[ -n "$ACTION" ] || fail bad_job "no action"
[ "$(id -u 2>/dev/null)" = 0 ] || fail not_root "uid $(id -u 2>/dev/null)"
# a projector that cannot start a trial by itself (lumen_jump.sh): all of this script runs in a room that has /metadata
if [ -n "$J_JUMP_META" ]; then
  . "$HERE/lumen_jump.sh"
  if [ -z "${LI_ROOM:-}" ] && [ "$ACTION" != reboot ]; then jump_room "$0"; fi
fi

gsi_installed() {
  [ -e "$METADATA/gsi/dsu/install_status" ] && return 0
  gsi_tool status 2>/dev/null | grep -qx 'installed' && return 0
  return 1
}
ota_pending() {
  [ -e "$METADATA/ota/snapshot-boot" ] && return 0
  ls "$METADATA/ota/snapshots" 2>/dev/null | grep -q . && return 0
  return 1
}
# What a stock update left, for the app's early word (core/StockUpdate judges it like the trial's Snapshots.java):
# the state file as hex, the files libsnapshot's RemoveAllUpdateState deletes besides snapshot-boot, every *-cow device
# first stage mapped from the running table (name:KiB) and libsnapshot's snapshot devices. Read only.
ota_state_hex() { [ -f "$METADATA/ota/state" ] && od -An -tx1 -v "$METADATA/ota/state" 2>/dev/null | tr -d ' \n'; }
ota_markers() {
  for f in rollback-indicator allow-forward-merge old-partition-metadata snapshot-boot-without-slot-switch; do
    [ -e "$METADATA/ota/$f" ] && printf '%s,' "$f"
  done
}
cow_parts() {
  for d in "$MAPPER"/*-cow; do
    [ -e "$d" ] || continue
    k=$(readlink -f "$d" 2>/dev/null); k=${k##*/}
    s=$(cat "$SYSBLOCK/$k/size" 2>/dev/null)
    case "$s" in ''|*[!0-9]*) s=0 ;; esac
    printf '%s:%s,' "${d##*/}" "$((s / 2))"
  done
}
snap_devs() {
  for d in "$MAPPER"/*; do
    case "${d##*/}" in *-base|*-src|*-cow-img|*-user-cow|*-user-cow-init) printf '%s,' "${d##*/}" ;; esac
  done
}
now() { date '+%m-%d %H:%M:%S.000' 2>/dev/null; }   # as logcat -t takes it
CR=$(printf '\r'); PLAIN=$(printf '\033[0m')
# what a command left in $t: every line as LOG with its name $1, the last words in SAID. gsi_tool draws its bar again and
# again in one line, each time behind a carriage return and with the end of its colours last; its error comes right behind it
cmd_said() {
  SAID=
  while IFS= read -r l; do
    [ -n "$l" ] || continue
    say "$1: $l"
    l=${l##*"$CR"}; l=${l##*"$PLAIN"}
    [ -z "$l" ] || SAID=$l
  done <"$t"
  rm -f "$t"
}
log_cmd() {  # run a command, every output line as LOG, its exit code in RC, its last line in SAID, its start in SINCE
  t=$HERE/cmd.out; SINCE=$(now)
  "$@" >"$t" 2>&1
  RC=$?
  cmd_said "$1"
}
# why the last gsi_tool failed, for the FAIL line: its code and its last line. The trial service itself says more, but only
# in the log of the system: its last error since then, when there is one
gsi_why() {
  if have logcat; then
    t=$HERE/cmd.out; tool=$SAID
    $(have timeout && echo timeout 10) logcat -d -v raw -t "$SINCE" -s gsid:E 2>/dev/null | grep -v '^--------- ' | tail -n 20 >"$t"
    cmd_said gsid
    [ -n "$SAID" ] || SAID=$tool
  fi
  echo "rc $RC${SAID:+, $SAID}"
}
# the word for it: $1, or that the room has no trial service (lumen_jump.sh)
gsi_word() { [ "$RC" = "${NO_GSID:-}" ] && echo gsid_room || echo "$1"; }
# Files of a trial that is not installed. Only a room looks: a trial service outside of it says "successfully removed" too
# and has seen nothing. The file "active" with the name of the last trial always stays, it is no trial
trial_left() {
  [ -n "${LI_ROOM:-}" ] || return 1
  t=$HERE/cmd.out
  find "$DATA/gsi/dsu" "$METADATA/gsi/dsu" -type f ! -name active >"$t" 2>/dev/null
  cmd_said left
  [ -n "$SAID" ]
}
# The end of a job that has begun to write a trial: word, detail (none given: what gsi_tool said, asked before the wipe has
# its own code and words). KV trial_left 1: the wipe did not remove everything (empty: nothing seen, also after a 1 before)
gsi_fail() {
  w=$(gsi_word "$1"); why=${2:-$(gsi_why)}
  log_cmd gsi_tool wipe
  trial_left && kv trial_left 1 || kv trial_left ""
  fail "$w" "$why"
}
# the user's picture settings for Lumen OS Live (lumen_carry.sh save): its lines as LOG, its word as KV carry; a
# missing script or any refusal only means Lumen OS Live starts from the factory picture, as before
carry_save() {
  c=$HERE/lumen_carry.sh
  [ -f "$c" ] || { kv carry none; return 0; }
  t=$HERE/carry.out
  LC_DATA=$DATA LC_METADATA=$METADATA sh "$c" save >"$t" 2>&1
  while IFS= read -r l; do [ -n "$l" ] && say "carry: $l"; done <"$t"
  w=$(sed -n 's/^result \([a-z_]*\).*/\1/p' "$t" | tail -n 1)
  rm -f "$t"
  kv carry "${w:-none}"
}
# the statistics choice of the app's screen for Lumen OS Live's first start (lumen-privacy Choice): one small file
# /metadata/lumen_choice, read and removed by the image's lumen_carry.sh choice before anything could be sent;
# KV choice=saved|none, never a failure of the job
choice_save() {
  case "${J_STATS:-}" in 0|1) ;; *) kv choice none; return 0 ;; esac
  t=$METADATA/lumen_choice.tmp
  if printf 'LUMEN-CHOICE-V1\nstats=%s\n' "$J_STATS" >"$t" 2>/dev/null && chmod 600 "$t" && mv -f "$t" "$METADATA/lumen_choice"; then
    kv choice saved
  else
    rm -f "$t"
    kv choice none
  fi
}
# a write job only for the model the app checked: MODEL must be a model code (a capital letter and 3 to 11 capitals or
# digits, Catalog.java CODE) and the projector must report it
write_allowed() {
  m=$(model)
  case "$J_MODEL" in ''|*[!A-Z0-9]*|[!A-Z]*|?|??|???|?????????????*) return 1 ;; esac
  [ -n "$m" ] && [ "$m" = "$J_MODEL" ]
}
# the bytes of the installed trial's own userdata, empty when there is none: the trial keeps an image in parts that its
# header file names one per line (libfiemap SplitFiemap; a real unit: userdata_gsi.img lists userdata_gsi.img.0000 of
# 8589934592 bytes). awk adds them up: a 32-bit shell cannot hold the count
trial_userdata() {
  h=$DATA/gsi/dsu/userdata_gsi.img
  [ -f "$h" ] || return 0
  while IFS= read -r p; do
    case "$p" in ''|.*|*[!A-Za-z0-9._-]*) continue ;; esac
    ls -lnL "$DATA/gsi/dsu/$p" 2>/dev/null
  done <"$h" | awk '{ s += $5; n++ } END { if (n) printf "%.0f\n", s }'
}
# the stock gsi_tool can put a trial system in place alone (AOSP gsi_tool create-partition): asked without a size it
# stops at once with its own words and writes nothing (it returns before an install opens); a gsi_tool without
# the command answers "Unrecognized command"
gsi_keep() {
  have gsi_tool || return 1
  gsi_tool create-partition 2>&1 | grep -q 'Partition size must be greater than zero'
}
# the checks of a job that writes a trial (install, replace): the model, every key, an unlocked boot, the stock
# trial tool, no trial running
write_checks() {
  write_allowed || fail not_allowed "model $(model), job ${J_MODEL:-none}"
  for k in IMG TAIL IMG_SIZE TAIL_SIZE TOTAL USERDATA IMG_SHA TAIL_SHA NEED_KIB MODEL; do
    eval "v=\$J_$k"; [ -n "$v" ] || fail bad_job "missing $k"
  done
  [ "$(prop ro.boot.verifiedbootstate)" = orange ] || fail not_orange "$(prop ro.boot.verifiedbootstate)"
  have gsi_tool || fail no_gsi_tool
  [ -d "$METADATA/gsi" ] || fail no_metadata_gsi
  [ "$(prop ro.gsid.image_running)" = 1 ] && fail trial_running
  return 0
}
# ... then no stock update pending, the image and its tail whole (size, sha256) and the free space the app computed
image_checks() {
  ota_pending && fail ota_pending
  say "image $J_IMG"
  [ -r "$J_IMG" ] && [ -r "$J_TAIL" ] || fail files "image or tail missing"
  [ "$(fsize "$J_IMG")" = "$J_IMG_SIZE" ] || fail files "image size $(fsize "$J_IMG") != $J_IMG_SIZE"
  [ "$(fsize "$J_TAIL")" = "$J_TAIL_SIZE" ] || fail files "tail size $(fsize "$J_TAIL") != $J_TAIL_SIZE"
  f=$(free_kib "$DATA")
  [ -n "$f" ] && [ "$f" -ge "$J_NEED_KIB" ] || fail no_space "free ${f:-?} KiB, need $J_NEED_KIB KiB"
  say "checking the tail and the image (sha256)"
  [ "$(sha "$J_TAIL")" = "$J_TAIL_SHA" ] || fail sha "tail"
  [ "$(sha "$J_IMG")" = "$J_IMG_SHA" ] || fail sha "image"
}
# arms one start of the trial, the exit code in RC. The gsi_tool of Android 11 arms it with the install itself and has nothing to enable then
arm_once() {
  RC=0
  [ -e "$METADATA/gsi/dsu/one_shot_boot" ] && [ "$(cat "$METADATA/gsi/dsu/install_status" 2>/dev/null)" = 0 ] || log_cmd gsi_tool enable --single-boot
}
# the trial written: one boot armed (removed again when that fails), the picture settings for its first start
arm_trial() {
  arm_once
  [ "$RC" = 0 ] || gsi_fail gsi_enable
  [ -e "$METADATA/gsi/dsu/one_shot_boot" ] || gsi_fail one_shot_missing "no $METADATA/gsi/dsu/one_shot_boot: not armed, removed"
  log_cmd gsi_tool status
  kv armed 1
  carry_save
  choice_save
}
# a gsi_tool run fed with the image and its tail, every output line as LOG, its exit code in RC
feed_gsi() {
  t=$HERE/cmd.out; SINCE=$(now)
  if [ -n "$J_JUMP_META" ]; then
    # the gsi_tool of Android 11 reads the image from its standard output, which adb makes one with the input
    cat "$J_IMG" "$J_TAIL" | gsi_tool "$@" 1<&0 2>"$t"
  else
    cat "$J_IMG" "$J_TAIL" | gsi_tool "$@" >"$t" 2>&1
  fi
  RC=$?
  cmd_said gsi_tool
}

case "$ACTION" in
probe)
  kv model "$(model)"
  # the serial stays on the unit: the Sparks card sends only its hash (apps/core/lumen-contrib)
  kv serial "$(prop ro.serialno)"
  kv board "$(prop ro.boot.hardware)"
  kv stock "$(prop ro.vendor.build.version.incremental)"
  # the stock product name and the model's own config file, when the catalog row checks them (one firmware may serve
  # several model codes; a firmware without the file of this code is another model's)
  [ -n "$J_PRODUCT_PROP" ] && kv product "$(prop "$J_PRODUCT_PROP")"
  if [ -n "$J_CONFIG_FILE" ]; then
    case "$J_CONFIG_FILE" in *..*) kv model_config 0 ;; *) [ -f "$FSROOT$J_CONFIG_FILE" ] && kv model_config 1 || kv model_config 0 ;; esac
  else
    kv model_config 0
  fi
  kv vbstate "$(prop ro.boot.verifiedbootstate)"
  kv slot "$(prop ro.boot.slot_suffix)"
  [ "$(prop ro.virtual_ab.enabled)" = true ] && kv virtual_ab 1 || kv virtual_ab 0
  have gsi_tool && kv gsi_tool 1 || kv gsi_tool 0
  [ -d "$METADATA/gsi" ] && kv metadata_gsi 1 || kv metadata_gsi 0
  [ "$(prop ro.gsid.image_running)" = 1 ] && kv trial_running 1 || kv trial_running 0
  if have gsi_tool; then
    log_cmd gsi_tool status
  fi
  if gsi_installed; then
    kv trial_installed 1
  else
    kv trial_installed 0
    # what a failed install has left: the next one removes it first, so the app counts it as free
    trial_left && kv trial_left_kib "$(du -sk "$DATA/gsi/dsu" 2>/dev/null | awk '{print $1}')"
  fi
  [ -e "$METADATA/gsi/dsu/one_shot_boot" ] && kv trial_one_shot 1 || kv trial_one_shot 0
  # what a replacement of the installed trial may keep (replace): its userdata's size and the tool's command
  kv trial_userdata "$(trial_userdata)"
  gsi_keep && kv gsi_keep 1 || kv gsi_keep 0
  ota_pending && kv ota_pending 1 || kv ota_pending 0
  kv ota_state "$(ota_state_hex)"
  kv ota_markers "$(ota_markers)"
  kv cow_parts "$(cow_parts)"
  kv snap_devs "$(snap_devs)"
  kv data_free_kib "$(free_kib "$DATA")"
  kv super_kib "$(blk_kib super)"
  done_
  ;;

install)
  write_checks
  gsi_installed && fail trial_installed "remove the installed trial first"
  # what a failed one has left takes the room that this one needs. What stays even so is said when this one fails too
  if trial_left; then
    log_cmd gsi_tool wipe
    trial_left && kv trial_left 1
  fi
  image_checks
  say "gsi_tool install --gsi-size $J_TOTAL --userdata-size $J_USERDATA --no-reboot"
  feed_gsi install --gsi-size "$J_TOTAL" --userdata-size "$J_USERDATA" --no-reboot
  [ "$RC" = 0 ] || gsi_fail gsi_install
  arm_trial
  done_
  ;;

replace)
  write_checks
  gsi_installed || fail not_installed "no trial to replace"
  # its userdata stays as it is: only one of the size this app gives a trial (8 GiB), never resized
  u=$(trial_userdata)
  [ -n "$u" ] && [ "$u" = "$J_USERDATA" ] || fail keep_size "trial userdata ${u:-none} B, job $J_USERDATA B"
  gsi_keep || fail keep_tool "gsi_tool has no create-partition"
  image_checks
  say "gsi_tool create-partition --partition-name system --size $J_TOTAL (userdata kept)"
  feed_gsi create-partition --partition-name system --size "$J_TOTAL"
  # the old system went first: an unfinished trial never stays (it goes at its next start anyway)
  [ "$RC" = 0 ] || gsi_fail gsi_replace
  u=$(trial_userdata)
  [ "$u" = "$J_USERDATA" ] || gsi_fail keep_lost "trial userdata ${u:-none} B after the replace"
  kv kept 1
  arm_trial
  done_
  ;;

next)
  f=$METADATA/lumen_live_next
  if [ ! -f "$f" ]; then kv next_version ""; done_; fi
  v=$(sed -n 's/^version=\([A-Za-z0-9._-]*\)$/\1/p' "$f" | head -n 1)
  m=$(sed -n 's/^models=\([A-Z0-9,]*\)$/\1/p' "$f" | head -n 1)
  # one request, one answer: it goes whatever the app decides
  rm -f "$f"
  kv next_version "$v"
  kv next_models "$m"
  say "Lumen OS Live asked for ${v:-nothing} (models ${m:-none}), request removed"
  case "$J_SHOW" in
    ''|*..*|*[!A-Za-z0-9._/]*) ;;
    */*) [ -n "$v" ] && am start -n "$J_SHOW" >/dev/null 2>&1 && kv shown 1 ;;
  esac
  done_
  ;;

enable)
  write_allowed || fail not_allowed "model $(model), job ${J_MODEL:-none}"
  [ "$(prop ro.gsid.image_running)" = 1 ] && fail trial_running
  gsi_installed || fail not_installed
  arm_once
  [ "$RC" = 0 ] || fail "$(gsi_word gsi_enable)" "$(gsi_why)"
  [ -e "$METADATA/gsi/dsu/one_shot_boot" ] || fail one_shot_missing
  kv armed 1
  carry_save
  choice_save
  done_
  ;;

remove)
  [ "$(prop ro.gsid.image_running)" = 1 ] && fail trial_running "restart to the XGIMI system first"
  rm -f "$METADATA/lumen_live_next"
  log_cmd gsi_tool wipe
  [ "$RC" = 0 ] || fail "$(gsi_word wipe)" "$(gsi_why)"
  gsi_installed && fail wipe "still installed"
  done_
  ;;

reboot)
  say "restarting"
  sync
  [ -n "$J_JUMP_META" ] && jump_armed && jump_start
  out "LUMENINST_DONE $NONCE"
  sleep 1
  reboot
  exit 0
  ;;
dump)
  D=$HERE/dump
  rm -rf "$D"; mkdir -p "$D" && chmod 777 "$D" || fail dump_dir "$D"
  # said first: the app takes what is there even when the job does not end in its time
  kv dump_dir "$D"
  # Time limits (LR-ARDG4Z, Lumen OS Live 1.0.12: 143 s of root work, 65 s of it in the tvconfig tree, and the
  # functions of the table had no limit at all): a command line at most ROW_S, a table function at most FN_S (stopped
  # with its children), the whole table at most BUDGET_S. Lines left when the budget is used up are listed in
  # errors.txt as skipped. The slow parts (config trees, the settings app, permissions) come last.
  ROW_S=${LI_DUMP_ROW_S:-25}; FN_S=${LI_DUMP_FN_S:-40}; BUDGET_S=${LI_DUMP_BUDGET_S:-110}
  T=; have timeout && T="timeout $ROW_S"
  case "$J_SETTINGS_PKG" in *[!A-Za-z0-9._]*|.*|*..*) J_SETTINGS_PKG= ;; esac
  # what never leaves: Wi-Fi, accounts, keys, DRM, HDCP, calibration (a name with one of these is never read)
  NEVER='wifi|wpa|account|keystore|keybox|widevine|playready|drm|hdcp|attest|cert|secure|private|password|token|cali|persist'
  # the services we read with dumpsys when we study a unit; never wifi, account, keystore, notification, location,
  # clipboard, user, backup, credential, device policy, media.drm and other DRM services
  DUMPSYS='activity_activities activity_services activity_processes alarm audio battery bluetooth_manager cpuinfo
deviceidle display dropbox gfxinfo gpu hardware_properties hdmi_control input input_method jobscheduler lights
media.audio_flinger media.audio_policy media.camera media.extractor media.player media.resource_manager
media_router media_session meminfo overlay package power role sensorservice SurfaceFlinger thermalservice tv_input
uimode usb webviewupdate window diskstats devicestoragemonitor color_display media.metrics statusbar'
  # one line per output file: name|command (the command runs under sh -c, its output is capped by cap_of). What a
  # stock-side case needs most comes first (logs, partition table, trial and update state), so a dump that runs out
  # of time still carries it. Written with printf, not a here-document (a shell writes those to a temp file, and the
  # root route may have no /tmp).
  dump_table() {
    printf '%s\n' \
      'getprop|getprop' \
      'root_env|@env' \
      'logcat|logcat -d -b all -v threadtime || logcat -d -b main,system,crash,events -v threadtime' \
      'logcat_last|logcat -L -d -b all -v threadtime' \
      'pstore|@pstore' \
      'lumen_left|@lumen_left' \
      'misc|@misc' \
      'dmesg|dmesg' \
      'partitions|cat /proc/partitions' \
      'by_name|@by_name' \
      'lpdump|lpdump' \
      'lpdump_all|lpdump --all' \
      'lpdump_json|lpdump -j' \
      'super_head|@super_head' \
      'slots|for p in ro.boot.slot_suffix ro.boot.slot ro.virtual_ab.enabled ro.virtual_ab.retrofit ro.virtual_ab.compression.enabled ro.boot.dynamic_partitions ro.boot.dynamic_partitions_retrofit ro.boot.verifiedbootstate ro.boot.vbmeta.device_state ro.boot.bootreason sys.boot.reason persist.sys.boot.reason.history ro.product.ab_ota_partitions; do printf "%s=%s\n" "$p" "$(getprop $p)"; done' \
      'bootctl|bootctl get-number-slots && bootctl get-current-slot && for s in 0 1; do printf "slot %s suffix %s bootable %s successful %s\n" "$s" "$(bootctl get-suffix $s)" "$(bootctl is-slot-bootable $s >/dev/null 2>&1; echo $?)" "$(bootctl is-slot-marked-successful $s >/dev/null 2>&1; echo $?)"; done; bootctl get-active-boot-slot; bootctl get-snapshot-merge-status' \
      'gsi_status|gsi_tool status' \
      'live|@live' \
      'update_engine|@update_engine' \
      'updates|ls -lR /metadata/ota /data/ota_package /data/misc/update_engine_log; for f in $(ls -t /data/misc/update_engine_log 2>/dev/null | head -2); do echo "== $f"; tail -c 1048576 "/data/misc/update_engine_log/$f"; done; echo; getprop | grep -E '\''ota|update|slot'\''' \
      'recovery|@recovery' \
      'df|df -k' \
      'mounts|cat /proc/mounts; echo; cat /proc/swaps' \
      'cmdline|cat /proc/cmdline; echo; cat /proc/bootconfig' \
      'kernel|cat /proc/version; uname -a; echo; cat /proc/modules; echo; getenforce; echo; cat /proc/filesystems' \
      'slot_hashes|@slot_hashes' \
      'cpu|cat /proc/cpuinfo; echo; cat /proc/meminfo; echo; cat /proc/loadavg /proc/uptime; for c in /sys/devices/system/cpu/cpu[0-9]*; do echo "$c $(cat $c/cpufreq/scaling_cur_freq $c/cpufreq/scaling_max_freq $c/cpufreq/scaling_governor 2>/dev/null | tr '\''\n'\'' '\'' '\'')"; done' \
      'proc|for f in interrupts devices iomem misc buddyinfo vmstat zoneinfo asound/cards asound/pcm asound/devices bus/input/devices; do echo "== /proc/$f"; cat /proc/$f; done' \
      'sys|@sys' \
      'packages|pm list packages -f -U -i --show-versioncode; echo; echo disabled:; pm list packages -d; echo; pm list features; echo; pm list libraries; echo; pm list instrumentation' \
      'services|service list; echo; dumpsys -l; echo; lshal; echo; lshal -itrpc --neat' \
      'processes|ps -A -o USER,PID,PPID,VSZ,RSS,WCHAN,NAME; echo; ps -A -T -o PID,TID,NAME' \
      'xgimi_packages|for p in $(pm list packages | sed -n '\''s/^package:\(com\.xgimi\..*\)$/\1/p'\''); do echo "== $p"; dumpsys package "$p" | head -c 262144; done' \
      'settings|for n in global system secure; do echo "== $n"; settings list $n; done' \
      'build_props|for f in /system/build.prop /vendor/build.prop /odm/build.prop /odm/etc/build.prop /vendor/odm/etc/build.prop /product/etc/build.prop /system_ext/etc/build.prop /vendor_dlkm/etc/build.prop /vendor/etc/xgimimodelname/*/build.prop; do [ -f "$f" ] && { echo "== $f"; cat "$f"; }; done' \
      'init|ls -lR /system/etc/init /vendor/etc/init /odm/etc/init /product/etc/init /system_ext/etc/init; for f in /system/etc/init/hw/*.rc /system/etc/init/*.rc /vendor/etc/init/*.rc /vendor/etc/init/hw/*.rc /odm/etc/init/*.rc /product/etc/init/*.rc /system_ext/etc/init/*.rc; do [ -f "$f" ] && { echo "== $f"; cat "$f"; }; done' \
      'vintf|for f in /vendor/etc/vintf/*.xml /vendor/etc/vintf/manifest/*.xml /odm/etc/vintf/*.xml /odm/etc/vintf/manifest/*.xml /system/etc/vintf/*.xml /system/etc/vintf/manifest/*.xml; do [ -f "$f" ] && { echo "== $f"; cat "$f"; }; done' \
      'net|ip -br link; echo; ip link' \
      'audio_mixer|tinymix -D 0' \
      'anr|ls -l /data/anr /data/tombstones; for f in $(ls -t /data/anr 2>/dev/null | head -4); do echo "== /data/anr/$f"; head -c 2097152 "/data/anr/$f"; done'
    for v in $DUMPSYS; do
      case "$v" in
        activity_*) echo "dumpsys_$v|dumpsys -t 15 activity ${v#activity_}" ;;
        dropbox) echo "dumpsys_dropbox|dumpsys -t 15 dropbox --print" ;;
        *) echo "dumpsys_$(echo "$v" | tr '.A-Z' '_a-z')|dumpsys -t 15 $v" ;;
      esac
    done
    # the slow ones last: what the budget leaves out is the least needed
    printf '%s\n' \
      'permissions|pm list permissions -g -f' \
      'settings_app|@settings_app' \
      'vendor_configs|@configs /vendor/etc /odm/etc /system/etc/permissions /system/etc/sysconfig /product/etc/permissions /product/etc/sysconfig /system_ext/etc/permissions' \
      'tvconfig|@tvconfig' \
      'xgimiconfig|@xgimiconfig' \
      'xgimi_files|awk '\''$2 ~ /xgimi|tvconfig|tvservice/ {print $2}'\'' /proc/mounts | sort -u | while read -r m; do echo "== $m"; ls -lR "$m"; done'
  }
  cap_of() {   # bytes one output file may keep (its end)
    case "$1" in
      # the newest part of the log is what helps, configs and the package list a little more: a few MB in the zip
      dumpsys_package|vendor_configs|tvconfig|xgimiconfig|logcat) echo 16777216 ;;
      *) echo 8388608 ;;
    esac
  }
  # who runs the table and with what: the shell, the path, the security context, the tools the table calls
  dump_env() {
    printf 'shell %s\nKSH_VERSION=%s\nPATH=%s\nTMPDIR=%s\nid %s\ncontext %s\nselinux %s\n' "$0" "${KSH_VERSION:-}" "$PATH" \
      "${TMPDIR:-}" "$(id 2>&1)" "$(cat /proc/self/attr/current 2>/dev/null | tr -d '\0')" "$(getenforce 2>&1)"
    for t in getprop logcat dmesg lpdump bootctl gsi_tool snapshotctl update_engine_client dumpsys pm settings service lshal \
        df timeout base64 od dd sha256sum strings awk sed find tinymix ip ps; do
      printf '%s %s\n' "$t" "$(command -v "$t" 2>/dev/null || echo 'NOT FOUND')"
    done
  }
  # the kernel and Android logs the last boot left (pmsg is read by logcat -L)
  dump_pstore() {
    ls -la "$PSTORE" 2>&1
    for f in "$PSTORE"/* /proc/last_kmsg; do
      [ -f "$f" ] || continue
      case "${f##*/}" in pmsg*) continue ;; esac
      echo "== $f"; tail -c 2097152 "$f"; echo
    done
  }
  # what a Lumen OS start left when it did not finish (read only): the kernel log of the start before this one as stock
  # saved it at its next start (dropbox SYSTEM_LAST_KMSG, recovery logs), the records the Lumen image keeps in /metadata
  # (boot rescue lumen_rescue, update gate lumen_ota_v1 / lumen_ota, Google add-on lumen_gapps_addon), Lumen's own persistent log in
  # /data/misc/lumen_logs (the two newest starts) and the boot records of bootstat. LR-ARDG4Z: the one proof of how the
  # installed Lumen OS ended was a SYSTEM_LAST_KMSG entry inside dumpsys dropbox.
  dump_lumen_left() {
    for f in $(ls -t "$DATA"/system/dropbox/SYSTEM_LAST_KMSG@* "$DATA"/system/dropbox/SYSTEM_RECOVERY_LOG@* \
        "$DATA"/system/dropbox/SYSTEM_RECOVERY_KMSG@* "$DATA"/system/dropbox/SYSTEM_BOOT@* 2>/dev/null | head -12); do
      [ -f "$f" ] || continue
      case "$f" in
        *.gz) echo "== $f (gzip, base64)"; head -c 262144 "$f" | base64 ;;
        *) echo "== $f"; tail -c 262144 "$f" ;;
      esac
      echo
    done
    for d in "$METADATA"/lumen_rescue "$METADATA"/lumen_ota_v1 "$METADATA"/lumen_gapps_addon "$METADATA"/lumen_uires "$METADATA"/lumen_ota \
        "$METADATA"/z9x_rescue "$METADATA"/z9x_ota "$METADATA"/z9x_gapps "$METADATA"/z9x_uires; do   # lumen-compat(3.0): images before the rename
      [ -d "$d" ] || continue
      echo "== ls -laR $d"; ls -laR "$d" 2>&1
      find "$d" -type f -size -1048577c 2>/dev/null | sort | while read -r f; do echo "== $f"; tail -c 262144 "$f"; echo; done
    done
    L=$DATA/misc/lumen_logs
    if [ -d "$L" ]; then
      echo "== ls -laR $L"; ls -laR "$L" 2>&1 | head -c 65536
      for st in $(ls -t "$L" 2>/dev/null | head -2); do
        for f in "$L/$st"/*; do [ -f "$f" ] && { echo "== $f"; tail -c 1048576 "$f"; echo; }; done
      done
    fi
    echo "== $DATA/misc/bootstat"
    for f in "$DATA"/misc/bootstat/*; do [ -f "$f" ] && echo "${f##*/} $(head -c 128 "$f" | tr '\n' ' ')"; done
    return 0
  }
  # misc as MBOOT and recovery read it, without bootctl (some stock systems have none): the bootloader message (command,
  # status, recovery arguments: text), the A/B block at 2 KiB and the virtual A/B message at 32 KiB (hex)
  dump_misc() {
    m=$BYNAME/misc
    [ -e "$m" ] || { echo "no $m"; return 1; }
    echo "== bootloader message (0-2047): command, status, recovery"
    dd if="$m" bs=32 count=1 2>/dev/null | tr -d '\0'; echo
    dd if="$m" bs=32 skip=1 count=1 2>/dev/null | tr -d '\0'; echo
    dd if="$m" bs=64 skip=1 count=12 2>/dev/null | tr -d '\0'; echo
    echo "== non-zero bytes in 0-2047: $(dd if="$m" bs=2048 count=1 2>/dev/null | tr -d '\0' | wc -c | tr -d ' ')"
    echo "== A/B block (2048, 32 bytes)"; dd if="$m" bs=32 skip=64 count=1 2>/dev/null | od -An -tx1
    echo "== virtual A/B message (32768, 64 bytes)"; dd if="$m" bs=64 skip=512 count=1 2>/dev/null | od -An -tx1
  }
  # a process and everything it started, children first (pgrep -P: toybox on the projector)
  killtree() {
    for kc in $(pgrep -P "$1" 2>/dev/null); do killtree "$kc"; done
    kill -9 "$1" 2>/dev/null
  }
  # a table function in the background, stopped with its children after the given seconds (rc 124 then)
  bounded() {
    # the end is told by a marker file, never by kill -0: a finished child that its shell has not reaped yet still
    # answers kill -0
    bs=$1; bo=$2; shift 2
    rm -f "$bo.rc"
    { "$@" >"$bo" 2>&1 </dev/null; echo $? >"$bo.rc"; } &
    bp=$!; bn=0
    while [ ! -s "$bo.rc" ]; do
      if [ "$bn" -ge $((bs * 5)) ]; then
        killtree "$bp"; wait "$bp" 2>/dev/null; rm -f "$bo.rc"
        printf '\n(stopped after %s s)\n' "$bs" >>"$bo"; return 124
      fi
      sleep 0.2; bn=$((bn + 1))
    done
    wait "$bp" 2>/dev/null
    br=$(cat "$bo.rc"); rm -f "$bo.rc"
    return "${br:-1}"
  }

  # every by-name entry: name, target, size in KiB (no content)
  dump_by_name() {
    for e in "$BYNAME"/*; do
      [ -e "$e" ] || continue
      n=${e##*/}
      echo "$n $(readlink -f "$e" 2>/dev/null) $(blk_kib "$n" 2>/dev/null || echo ?)K"
    done
  }
  # the dynamic partition table as super keeps it, base64: the bytes from 0 to the end of the metadata area (4 KiB
  # reserved, two geometry copies, a primary and a backup copy per slot; liblp's LpMetadataGeometry at 4096 has
  # metadata_max_size and metadata_slot_count as its 11th and 12th 32-bit word). Never a byte of a partition.
  dump_super_head() {
    s=$BYNAME/super
    [ -e "$s" ] || { echo "no $s"; return 1; }
    g=$(dd if="$s" bs=4096 skip=1 count=1 2>/dev/null | od -An -tu4 -v | tr -s ' \n' '  ')
    set -- $g
    [ "${1:-}" = 1634485351 ] || { echo "no LP geometry at 4096 (first word ${1:-none})"; return 1; }
    max=${11:-}; slots=${12:-}
    case "$max:$slots" in *[!0-9:]*|:*|*:) echo "geometry unreadable: $max $slots"; return 1 ;; esac
    [ "$max" -gt 0 ] && [ "$max" -le 1048576 ] && [ "$slots" -gt 0 ] && [ "$slots" -le 4 ] \
      || { echo "geometry out of range: metadata_max_size $max slots $slots"; return 1; }
    end=$((12288 + max * slots * 2))
    printf 'super metadata: metadata_max_size %s slots %s, bytes 0-%s, base64\n' "$max" "$slots" "$end"
    dd if="$s" bs=512 count=$((end / 512)) 2>/dev/null | base64
  }
  # the trial's state: its files and markers (names, sizes, short text files), the system props it keeps
  dump_live() {
    getprop | grep -E 'gsid|gsi\.|dsu'
    for d in "$METADATA/gsi" "$DATA/gsi"; do echo "== ls -laR $d"; ls -laR "$d" 2>&1; done
    find "$METADATA/gsi" -type f 2>/dev/null | sort | while read -r f; do
      s=$(fsize "$f")
      case "$s" in ''|*[!0-9]*) continue ;; esac
      [ "${#s}" -gt 4 ] && { echo "== $f ($s bytes, left out)"; continue; }
      echo "== $f"; od -c "$f" | head -40
    done
    [ -d "$METADATA/gsi" ]
  }
  # the A/B update state: update_engine's own status (10 s of --follow show the current state; it only listens),
  # the snapshot state, update_engine's small prefs files
  dump_update_engine() {
    if have timeout; then
      echo "== update_engine_client --follow (10 s)"; timeout 10 update_engine_client --follow 2>&1; echo "rc=$?"
      echo "== snapshotctl dump"; timeout 30 snapshotctl dump 2>&1; echo "rc=$?"
    fi
    echo "== dumpsys android.os.UpdateEngineService"; dumpsys -t 10 android.os.UpdateEngineService 2>&1
    echo "== ls -laR $DATA/misc/update_engine"; ls -laR "$DATA/misc/update_engine" 2>&1
    for f in "$DATA"/misc/update_engine/prefs/*; do
      [ -f "$f" ] && printf '%s=%s\n' "${f##*/}" "$(head -c 256 "$f" | tr '\n' ' ')"
    done
    [ -d "$DATA/misc/update_engine" ]
  }
  # what recovery and the stock updates left: the folders and the newest logs
  dump_recovery() {
    n=0
    for d in "$CACHE/recovery" "$DATA/misc/recovery" "$DATA/cache/recovery"; do
      [ -d "$d" ] || { echo "== $d: none"; continue; }
      n=1
      echo "== ls -la $d"; ls -la "$d" 2>&1
      # every rotated copy (last_log.4 is the oldest run), the end of each: finish, BCB clear and reboot come last
      for f in "$d"/last_install* "$d"/last_log "$d"/last_log.[0-9]* "$d"/last_kmsg "$d"/last_kmsg.[0-9]* "$d"/last_locale \
          "$d"/command "$d"/log; do
        [ -f "$f" ] && { echo "== $f ($(fsize "$f") bytes)"; tail -c 524288 "$f"; echo; }
      done
    done
    [ "$n" = 1 ]
  }
  # the A/B firmware partitions only: sha256, and the kernel banner of boot
  DUMP_HASH="boot dtbo vbmeta vbmeta_system mboot bootdata tvconfig tvservice optee"
  dump_slot_hashes() {
    for p in $DUMP_HASH; do
      for s in _a _b; do
        e=$BYNAME/$p$s
        [ -e "$e" ] || continue
        [ -e "$BYNAME/${p}_a" ] && [ -e "$BYNAME/${p}_b" ] || continue
        echo "$p$s $(sha "$e")"
        [ "$p" = boot ] && dd if="$e" bs=1048576 count=64 2>/dev/null | strings 2>/dev/null | grep -m2 -E 'Linux version|vermagic='
      done
    done
  }
  # text files under the folders given (config, permission and feature files), each at most 512 KiB, names on NEVER
  # left out and listed
  text_files() {
    # one find per folder (a grep and an ls per file made one tvconfig tree take 65 s): the readable ones at most
    # 512 KiB, then the names of the bigger ones; names on NEVER are listed, never read
    for top in "$@"; do
      [ -d "$top" ] || continue
      find "$top" -type f \( -name '*.xml' -o -name '*.conf' -o -name '*.cfg' -o -name '*.json' -o -name '*.ini' \
          -o -name '*.txt' -o -name '*.prop' -o -name '*.rc' -o -name '*.csv' -o -name '*.tbl' -o -name '*.idc' \
          -o -name '*.kl' -o -name '*.kcm' \) 2>/dev/null | sort >"$D/tf.list"
      grep -iE "$NEVER" "$D/tf.list" | sed 's/^\(.*\)$/== \1 (left out)/'
      find "$top" -type f -size +524288c 2>/dev/null | sort >"$D/tf.big"
      grep -viE "$NEVER" "$D/tf.list" | grep -vxF -f "$D/tf.big" >"$D/tf.read"
      grep -xF -f "$D/tf.list" "$D/tf.big" | sed 's/^\(.*\)$/== \1 (more than 512 KiB, left out)/'
      while read -r f; do echo "== $f"; cat "$f"; echo; done <"$D/tf.read"
      rm -f "$D/tf.list" "$D/tf.read" "$D/tf.big"
    done
  }
  dump_sys() {
    echo "== /sys/class"; ls /sys/class
    echo "== drivers"; for b in /sys/bus/*/drivers; do echo "$b: $(ls "$b" | tr '\n' ' ')"; done
    echo "== thermal"; for z in /sys/class/thermal/thermal_zone*; do echo "$z $(cat $z/type 2>/dev/null) $(cat $z/temp 2>/dev/null)"; done
    echo "== usb"; for u in /sys/bus/usb/devices/*; do [ -f "$u/idVendor" ] && echo "${u##*/} $(cat $u/idVendor):$(cat $u/idProduct) $(cat $u/manufacturer 2>/dev/null) $(cat $u/product 2>/dev/null)"; done
    echo "== input"; for i in /sys/class/input/input*; do echo "${i##*/} $(cat $i/name 2>/dev/null)"; done
    echo "== leds"; ls /sys/class/leds
    echo "== drm"; for c in /sys/class/drm/*; do [ -f "$c/status" ] && echo "${c##*/} $(cat $c/status) $(head -3 $c/modes 2>/dev/null | tr '\n' ' ')"; done
    echo "== power_supply"; for c in /sys/class/power_supply/*; do echo "${c##*/} $(cat $c/type 2>/dev/null) $(cat $c/status 2>/dev/null) $(cat $c/capacity 2>/dev/null)"; done
    echo "== mmc"; for c in /sys/block/mmcblk*/device; do echo "$c $(cat $c/name $c/type $c/manfid $c/oemid $c/fwrev 2>/dev/null | tr '\n' ' ')"; done
    echo "== block"; for b in /sys/block/*; do echo "${b##*/} $(cat $b/size 2>/dev/null)"; done
    echo "== devicetree"; cat /sys/firmware/devicetree/base/model 2>/dev/null; echo; tr '\0' ' ' </sys/firmware/devicetree/base/compatible 2>/dev/null; echo
    echo "== wakeup"; cat /sys/power/state /sys/kernel/wakeup_reasons/last_resume_reason /sys/mtk_pm/wakeup_source 2>/dev/null
    echo "== modules with parameters"; ls /sys/module/*/parameters 2>/dev/null | head -c 1048576
  }
  # the stock settings app: where its files are, its package dump, its own settings files (names, sizes, and the
  # shared_prefs texts; the app removes values of keys that name a network, an account, an id or a place)
  dump_settings_app() {
    p=$J_SETTINGS_PKG
    [ -n "$p" ] || { echo "no stock settings app named"; return 0; }
    echo "== package $p"; pm path "$p"; dumpsys package "$p" | head -c 4194304
    for d in "$DATA/data/$p" "$DATA/user_de/0/$p"; do
      [ -d "$d" ] || continue
      echo "== files $d"; ls -lR "$d" 2>/dev/null | head -c 1048576
      for f in "$d"/shared_prefs/*.xml; do
        [ -f "$f" ] || continue
        if echo "${f##*/}" | grep -qiE "$NEVER"; then echo "== $f (left out)"; continue; fi
        echo "== $f"; head -c 1048576 "$f"; echo
      done
    done
  }
  # the MTK TV config: its mounted folders' text files
  dump_tvconfig() {
    awk '$2 ~ /tvconfig/ {print $2}' "$MOUNTS" | sort -u | while read -r m; do text_files "$m"; done
    [ -d /vendor/tvconfig ] && text_files /vendor/tvconfig
  }
  # the XGIMI model config: the top files and the folder of this model code, never another model's, never cali
  dump_xgimiconfig() {
    m=$(model)
    case "$m" in [A-Z][0-9][0-9][0-9][0-9]) ;; *) echo "no model code"; return 0 ;; esac
    ls -l "$XGIMICONFIG" 2>/dev/null
    for f in "$XGIMICONFIG"/*; do [ -f "$f" ] && text_files_one "$f"; done
    text_files "$XGIMICONFIG/$m"
  }
  text_files_one() { case "$1" in *.ini|*.xml|*.json|*.txt|*.cfg|*.conf) echo "$1" | grep -qiE "$NEVER" || { echo "== $1"; head -c 524288 "$1"; echo; } ;; esac; }
  # commands.txt: one line per table line (name, exit code, bytes, seconds, command); errors.txt: every line that
  # failed, ran out of time, found no tool or gave nothing, with its last output lines, so a missing part has its
  # reason in the dump. The table is read from a file, not a pipe, and split with a quoted | (mksh, the stock sh,
  # reads an unquoted | in ${line%%|*} as "or": every name came out empty and every line was skipped, up to
  # Installer 1.0.11). printf, not echo: mksh's echo turns the \n of a command into a line break.
  C=$D/commands.txt; E=$D/errors.txt
  : >"$C"; : >"$E"
  dump_table >"$D/table.tmp" 2>>"$E"
  start_s=$(date +%s 2>/dev/null); skipped=0
  while IFS= read -r line; do
    name=${line%%"|"*}; cmd=${line#*"|"}
    case "$name" in
      *[!a-z0-9_]*|'') printf 'table line skipped (bad name): %s\n' "$line" >>"$E"; continue ;;
    esac
    t0=$(date +%s 2>/dev/null)
    if [ -n "$t0" ] && [ -n "$start_s" ] && [ $((t0 - start_s)) -ge "$BUDGET_S" ]; then
      printf '%s skipped: the %s s of the whole table were used up | %s\n' "$name" "$BUDGET_S" "$cmd" >>"$E"
      skipped=$((skipped + 1)); continue
    fi
    case "$cmd" in
      @env) bounded "$FN_S" "$D/$name.tmp" dump_env; rc=$? ;;
      @pstore) bounded "$FN_S" "$D/$name.tmp" dump_pstore; rc=$? ;;
      @lumen_left) bounded "$FN_S" "$D/$name.tmp" dump_lumen_left; rc=$? ;;
      @misc) bounded "$FN_S" "$D/$name.tmp" dump_misc; rc=$? ;;
      @by_name) bounded "$FN_S" "$D/$name.tmp" dump_by_name; rc=$? ;;
      @super_head) bounded "$FN_S" "$D/$name.tmp" dump_super_head; rc=$? ;;
      @live) bounded "$FN_S" "$D/$name.tmp" dump_live; rc=$? ;;
      @update_engine) bounded "$FN_S" "$D/$name.tmp" dump_update_engine; rc=$? ;;
      @recovery) bounded "$FN_S" "$D/$name.tmp" dump_recovery; rc=$? ;;
      @slot_hashes) bounded "$FN_S" "$D/$name.tmp" dump_slot_hashes; rc=$? ;;
      @sys) bounded "$FN_S" "$D/$name.tmp" dump_sys; rc=$? ;;
      @settings_app) bounded "$FN_S" "$D/$name.tmp" dump_settings_app; rc=$? ;;
      @configs\ *) bounded "$FN_S" "$D/$name.tmp" text_files ${cmd#@configs }; rc=$? ;;
      @tvconfig) bounded "$FN_S" "$D/$name.tmp" dump_tvconfig; rc=$? ;;
      @xgimiconfig) bounded "$FN_S" "$D/$name.tmp" dump_xgimiconfig; rc=$? ;;
      @*) printf 'unknown table function\n' >"$D/$name.tmp"; rc=2 ;;
      gsi_tool\ *) bounded "$FN_S" "$D/$name.tmp" $cmd; rc=$? ;;   # by this shell: in a room it is a function (lumen_jump.sh)
      *) $T sh -c "$cmd" >"$D/$name.tmp" 2>&1 </dev/null; rc=$? ;;
    esac
    tail -c "$(cap_of "$name")" "$D/$name.tmp" >"$D/$name.txt" 2>/dev/null
    rm -f "$D/$name.tmp"
    chmod 666 "$D/$name.txt" 2>/dev/null
    t1=$(date +%s 2>/dev/null)
    b=$(fsize "$D/$name.txt")
    printf '%s rc=%s bytes=%s s=%s | %s\n' "$name" "$rc" "$b" "$((${t1:-0} - ${t0:-0}))" "$cmd" >>"$C"
    why=
    case "$rc" in
      0) [ "${b:-0}" = 0 ] && why="no output" ;;
      124) why="ran out of time" ;;
      126|127) why="tool not found or not runnable" ;;
      *) why="exit code $rc" ;;
    esac
    [ -n "$why" ] && { printf '%s rc=%s: %s | %s\n' "$name" "$rc" "$why" "$cmd"; tail -n 4 "$D/$name.txt" 2>/dev/null | cut -c1-300 | sed 's/^/    /'; } >>"$E"
  done <"$D/table.tmp"
  rm -f "$D/table.tmp" "$D"/tf.list "$D"/tf.read "$D"/tf.big
  chmod 666 "$C" "$E" 2>/dev/null
  kv dump_cmds "$(grep -c ' rc=' "$C" 2>/dev/null)"
  kv dump_failed "$(grep -c '^[a-z0-9_]* rc=[0-9]*: ' "$E" 2>/dev/null)"
  kv dump_skipped "$skipped"
  kv dump_files "$(ls "$D" | wc -l | tr -d ' ')"
  done_
  ;;
esac
fail bad_job "unknown action"
