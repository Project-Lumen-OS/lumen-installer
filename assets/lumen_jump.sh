#!/system/bin/sh
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
# lumen_jump.sh: Lumen OS Live on a projector whose own system cannot start a trial system, because its boot image knows
# no /metadata (one half, Android 11). lumen_installer.sh reads this file when the signed list gives the projector a
# start of the kind "jump" (Catalog.Start; the facts about it come from there, none is written here):
#
#   JUMP_MODULE  the kernel module that starts another kernel from the running one (its source, GPL-2.0:
#                vendors/xgimi/kernel/lumen_kexec in lumen-os), downloaded and checked by the app
#   JUMP_SHA     its sha256
#   JUMP_ARGS    its parameters for this projector
#   JUMP_KERNELS sha256 of the maker's kernels that it was tried with, joined by commas
#   JUMP_KEEP    services that must not end before the start, joined by commas: the one that runs this script, and
#                whoever feeds the watchdog
#   JUMP_META    the partition that stands in for /metadata: an ext4 one of the maker's that is nearly empty
#
# jump_room    the whole of lumen_installer.sh again in a mount namespace of its own, whose root has /metadata. There the
#              trial service of the maker's system does what it does elsewhere. Nothing outside sees these mounts.
# jump_start   in place of the restart: the maker's own kernel and ramdisk once more, the ramdisk with one line more in
#              its fstab, for /metadata. No partition is written. Any later restart brings the maker's system back.

ROOM=/mnt/lumen_room

jump_room() {
  LI_ROOM=1 exec unshare -m sh -c '
    mount -o rslave none / && ! grep -q shared: /proc/self/mountinfo || { echo "LUMENINST_FAIL - room mounts" >>"$2"; exit 1; }
    R=$1; mkdir -p "$R" && mount -t tmpfs -o mode=755 tmpfs "$R" || exit 1
    # mount does not take along what is mounted inside a folder here, so each one is bound by itself. Of /mnt only what the maker has mounted there: the settings of the model
    P=$(while read -r a b c d m r; do echo "$m"; done </proc/self/mountinfo | grep -E "^/(vendor|mnt/vendor|data|dev|proc|sys|apex|linkerconfig|cache|config|acct|storage)(/|$)")
    for d in system vendor data dev proc sys apex linkerconfig cache mnt odm config acct storage; do [ -d "/$d" ] && mkdir "$R/$d"; done
    mount -o bind /system "$R/system" || exit 1
    for m in $P; do case $m in /mnt/*) mkdir -p "$R$m" ;; esac; [ -e "$R$m" ] || continue; mount -o bind "$m" "$R$m" || { echo "LUMENINST_FAIL - room $m" >>"$2"; exit 1; }; done
    for l in bin etc product system_ext; do [ -e "/$l" ] && ln -s "$(readlink "/$l")" "$R/$l"; done
    M=$(while read -r dev at rest; do [ "$(readlink -f "$dev")" = "$(readlink -f "$3")" ] && { echo "$at"; break; }; done </proc/mounts)
    [ -n "$M" ] && mkdir "$R/metadata" && mount -o bind "$M" "$R/metadata" || { echo "LUMENINST_FAIL - room metadata" >>"$2"; exit 1; }
    mkdir -p "$R/metadata/gsi/dsu" /data/gsi/dsu
    # Android deletes this mark at each start of the maker system, but the first stage of this one has no /metadata to do it in
    [ "$(getprop ro.gsid.image_running)" = 1 ] || rm -f "$R/metadata/gsi/dsu/booted"
    chroot "$R" /system/bin/sh "$4"; rc=$?
    # the trial service of the last call may still run (gsid_fresh)
    for p in $(pidof gsid); do [ "$(readlink "/proc/$p/root")" = "$R" ] && kill "$p"; done
    exit $rc
  ' room "$ROOM" "$STATUS" "$BYNAME/$J_JUMP_META" "$1"
}

# The trial service of Android 11 ends by itself: every 5 seconds the service manager looks whether it still has a client,
# and it ends when the last one has gone. The next call of the trial tool then gets one that init starts, outside the room,
# where there is no /metadata (1.0.18 failed that way: a question for the state, then the sum of the image, then the
# install). One that has had no client yet does not end. So in the room every call of the tool gets a new one that nobody
# has asked before.
#   before its start: the old one is dead and its name out of the list of services, or the new one is refused and crashes
#   after it: its thread for calls is there, which comes when it is registered. "service check" must not ask it: that
#   counts as a client
gsid_fresh() (
  for try in 1 2 3; do
    setprop ctl.stop gsid
    n=0
    while old=$(pidof gsid); [ -n "$old" ] || service check gsiservice | grep -q ': found'; do
      [ $n -lt 50 ] || exit 1
      # shellcheck disable=SC2046,SC2086 # several numbers
      [ -z "$old" ] || kill $([ $n -lt 25 ] || echo -9) $old
      sleep 0.1; n=$((n + 1))
    done
    gsid </dev/null >/dev/null 2>&1 & g=$!
    n=0
    while [ $n -lt 50 ] && kill -0 $g; do
      grep -q '^Binder:' "${LI_PROC:-/proc}/$g/task/"*/comm && exit 0
      sleep 0.1; n=$((n + 1))
    done
    kill -9 $g
  done
  exit 1
)
# the code of a trial tool that was not even started, because the trial service of the room does not answer
NO_GSID=90
if [ -n "${LI_ROOM:-}" ] && have gsi_tool; then
  gsi_tool() {
    gsid_fresh </dev/null >/dev/null 2>&1 || { echo "the trial service does not answer" >&2; return $NO_GSID; }
    command gsi_tool "$@"
  }
fi

# u32 little endian at byte $2 of file $1
u32() { od -An -tu4 -j"$2" -N4 "$1" | tr -d ' '; }

# the kernel and the ramdisk of the boot image into $1, the ramdisk with the line for /metadata
jump_files() {
  b=$BYNAME/boot
  ks=$(u32 "$b" 8); rs=$(u32 "$b" 16); ps=$(u32 "$b" 36)
  [ "$ps" = 2048 ] || [ "$ps" = 4096 ] || fail jump_boot "page size $ps"
  kp=$(((ks + ps - 1) / ps)); rp=$(((rs + ps - 1) / ps))
  dd if="$b" bs="$ps" skip=1 count="$kp" 2>/dev/null | head -c "$ks" >"$1/kernel"
  dd if="$b" bs="$ps" skip=$((1 + kp)) count="$rp" 2>/dev/null | head -c "$rs" >"$1/ramdisk"
  s=$(sha "$1/kernel")
  case ",$J_JUMP_KERNELS," in *",$s,"*) ;; *) fail jump_kernel "$s" ;; esac
  mkdir -p "$1/r" && (cd "$1/r" && gzip -dc ../ramdisk 2>/dev/null | cpio -i -d 'fstab.*' 2>/dev/null)
  f=$(cd "$1/r" && ls fstab.* 2>/dev/null)
  [ -n "$f" ] && [ -f "$1/r/$f" ] || fail jump_ramdisk "no fstab"
  grep -qE '^[^#]+[[:space:]]/metadata[[:space:]]' "$1/r/$f" && fail jump_ramdisk "it has /metadata already"
  # the way in which the maker's own lines name a partition
  way=$(sed -n 's#^\(/dev/block/[^[:space:]]*/by-name/\)misc[[:space:]].*#\1#p' "$1/r/$f" | head -n 1)
  [ -n "$way" ] || fail jump_ramdisk "no by-name"
  echo "$way$J_JUMP_META /metadata ext4 noatime,nosuid,nodev wait,first_stage_mount" >>"$1/r/$f"
  chmod 640 "$1/r/$f"
  (cd "$1/r" && echo "$f" | cpio -o -H newc 2>/dev/null | gzip) >"$1/more" && [ -s "$1/more" ] || fail jump_ramdisk "cpio"
  cat "$1/ramdisk" "$1/more" >"$1/initrd"
}

# a trial is written and waits for its one start: only then the restart is a jump
jump_armed() {
  m=$(while read -r dev at rest; do [ "$(readlink -f "$dev")" = "$(readlink -f "$BYNAME/$J_JUMP_META")" ] && { echo "$at"; break; }; done </proc/mounts)
  [ -n "$m" ] && [ -e "$m/gsi/dsu/one_shot_boot" ] && [ "$(cat "$m/gsi/dsu/install_status" 2>/dev/null)" = 0 ]
}

# Ends everything that has memory of the video hardware, this app too: each process gives its own back. What it leaves
# behind the module keeps out of the new kernel (its parameter for that is in JUMP_ARGS), but only a little of it. The
# network, the storage and the secure services stay, and so do the services of JUMP_KEEP, whatever they have open.
jump_quiet() {
  /system/bin/stop
  for v in $(getprop | sed -n 's/^\[init\.svc\.\(.*\)\]: \[running\]$/\1/p'); do
    case $v in
      adbd|console|ueventd|logd|lmkd|vold|netd|tombstoned|optee|keystore*|gatekeeperd|*servicemanager|*keymaster*|*gatekeeper*|*wifi*|wificond|wpa_supplicant) ;;
      *) case ",$J_JUMP_KEEP," in *",$v,"*) ;; *) setprop ctl.stop "$v" ;; esac ;;
    esac
  done
  stay=" $$ $(for v in $(echo "$J_JUMP_KEEP" | tr ',' ' '); do getprop "init.svc_debug_pid.$v"; done | tr '\n' ' ') "
  sleep 4   # a service that is killed before init has stopped it comes back
  t=0
  while [ $t -lt 15 ]; do
    left=
    for o in /proc/[0-9]*; do
      ls -l "$o/fd" 2>/dev/null | grep -qE '/dev/(mma|ion)|dmabuf' || grep -qE '/dev/(mma|ion)|dmabuf' "$o/maps" 2>/dev/null || continue
      case "$stay" in *" ${o#/proc/} "*) continue ;; esac
      left=1; kill -9 "${o#/proc/}" 2>/dev/null
    done
    [ -z "$left" ] && break
    sleep 1; t=$((t + 1))
  done
  sleep 2
}

jump_start() {
  k=/sys/module/lumen_kexec/parameters
  [ "$(getenforce 2>/dev/null)" = Permissive ] || fail jump_selinux "$(getenforce 2>/dev/null)"
  [ "$(sha "$J_JUMP_MODULE")" = "$J_JUMP_SHA" ] || fail sha "module"
  j=$HERE/jump; rm -rf "$j"; mkdir -p "$j" || fail files "jump"
  jump_files "$j"
  misc=${way}misc; [ -L "$misc" ] || misc=
  [ -d /sys/module/lumen_kexec ] && rmmod lumen_kexec 2>/dev/null
  args=$(echo "$J_JUMP_ARGS" | tr ',' ' ')
  # first only a look: a kernel that the module does not know must not cost the running system
  # shellcheck disable=SC2086 # the parameters are words of the signed list
  n=$(dmesg | grep -c 'lumen_kexec: ')
  insmod "$J_JUMP_MODULE" probe=1 $args >/dev/null 2>&1
  [ "$(dmesg | grep -c 'lumen_kexec: ')" != "$n" ] || fail jump_module "it does not load here"
  out "LUMENINST_DONE $NONCE"
  sync
  jump_quiet
  # from here on the picture is gone, so whatever goes wrong ends in the usual restart
  n=0
  # shellcheck disable=SC2086
  until insmod "$J_JUMP_MODULE" kernel="$j/kernel" initrd="$j/initrd" $args \
      "append=\"androidboot.init_fatal_panic=true lumen.start=jump\"" >"$j/out" 2>&1; do
    say "jump_load $(tail -n 1 "$j/out")"
    [ $n -lt 4 ] || { sync; reboot; exit 1; }
    jump_quiet; n=$((n + 1))
  done
  was=$(cat /proc/sys/kernel/panic)
  jump_back() {
    echo 0 >$k/offline; rmmod lumen_kexec; echo "$was" >/proc/sys/kernel/panic
    [ -n "$misc" ] && [ -L "$misc.lumen" ] && mv "$misc.lumen" "$misc"
    say "$@"; sync; reboot; exit 1
  }
  echo 1 >$k/tee_off || jump_back jump_tee
  # a stop on the way must not count as a panic of the maker's system: its note goes to misc
  echo 40 >/proc/sys/kernel/panic
  [ -n "$misc" ] && mv "$misc" "$misc.lumen"
  sync
  echo 1 >$k/offline || jump_back jump_cpus
  sync
  echo 1 >$k/start
  jump_back jump_refused
}
