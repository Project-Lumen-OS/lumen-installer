// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.test;

import org.lumen.installer.core.Bytes;
import org.lumen.installer.core.Host;
import org.lumen.installer.core.Props;
import org.lumen.installer.core.Root;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A fake stock projector for the host tests: a temp tree (/data, /metadata/gsi, by-name/super, sysfs size) with stub
 * tools (getprop, gsi_tool, df, id, sha256sum, reboot, sync) first on PATH, and the REAL root script
 * (assets/lumen_installer.sh) run under /bin/sh (or the shell a test names: mksh is the stock sh) with the LI_* path
 * overrides. The stub gsi_tool keeps what it was
 * fed on stdin in data/gsi/dsu/system_gsi.img, so a test can check the exact stream gsid would have installed.
 * In the room of lumen_jump.sh the trial service is that of Android 11 at its worst: gsid answers one client and is gone
 * for the next one, which then gets one that init has started outside the room (it sees no /metadata: an install fails,
 * a wipe says that all is well and removes nothing).
 */
final class FakeProjector implements Host {
    final File root, files, bin, calls;
    final Map<String, String> props = new LinkedHashMap<>();
    long appFree = 100L << 30;
    boolean rootAvailable = true;
    final List<String> rootActions = new ArrayList<>();
    /** when the last root job returned (System.nanoTime), so a wait after it is measured without the job's own time */
    volatile long rootReturnedNs;
    /** an installed Lumen OS: its apps (Host.app), what the system installer answers, and the files it was given (the
     *  sha256 of each); installKeepsOld = it says ok but the installed app stays the old one */
    final Map<String, Host.App> apps = new LinkedHashMap<>();
    String installAnswer = "ok";
    boolean installKeepsOld;
    /** extra environment of the root script (the dump time limits of a test) */
    final Map<String, String> extraEnv = new LinkedHashMap<>();
    final List<String> installs = new ArrayList<>();
    final String script;
    /** the shell the root script runs under, also the sh its table commands get (the stock sh is mksh) */
    String shell = "/bin/sh";
    /** "No contact with Lumen servers" of this system (Host.noContact); noContactFails: reading it throws */
    volatile boolean noContact, noContactFails;
    /** called with each root job's action before it runs (a test turns a switch on mid-task) */
    java.util.function.Consumer<String> onRoot;

    @Override public boolean noContact() {
        if (noContactFails) throw new IllegalStateException("the setting cannot be read");
        return noContact;
    }

    FakeProjector(File base, String script) throws IOException {
        this.script = script;
        root = new File(base, "fake");
        files = new File(base, "files");
        bin = new File(root, "bin");
        calls = new File(root, "calls");
        for (File d : new File[] { files, bin, new File(root, "data/gsi/dsu"), new File(root, "metadata/gsi/dsu"),
                new File(root, "metadata/ota"), new File(root, "dev/block/by-name"), new File(root, "sys/class/block/mmcblk0p20") }) {
            if (!d.isDirectory() && !d.mkdirs()) throw new IOException("mkdir " + d);
        }
        File dev = new File(root, "dev/block/mmcblk0p20");
        Bytes.writeFile(dev, new byte[0]);
        Files.createSymbolicLink(new File(root, "dev/block/by-name/super").toPath(), dev.toPath());
        superKib(3383296);          // the HB's 3,464,495,104 bytes
        dfKib(40L << 20);           // 40 GiB free
        stubs();
    }

    /** a device-mapper device first stage made (dev/block/mapper/name -> dev/block/dm-N, sys/class/block/dm-N/size) */
    void mapped(String name, int n, long sectors) throws IOException {
        File dev = new File(root, "dev/block/dm-" + n), m = new File(root, "dev/block/mapper/" + name);
        File size = new File(root, "sys/class/block/dm-" + n + "/size");
        dev.getParentFile().mkdirs();
        m.getParentFile().mkdirs();
        size.getParentFile().mkdirs();
        Bytes.writeFile(dev, new byte[0]);
        Files.createSymbolicLink(m.toPath(), dev.toPath());
        Bytes.writeFile(size, Bytes.utf8(sectors + "\n"));
    }

    void superKib(long kib) throws IOException { Bytes.writeFile(new File(root, "sys/class/block/mmcblk0p20/size"), Bytes.utf8((kib * 2) + "\n")); }

    void dfKib(long kib) throws IOException { Bytes.writeFile(new File(root, "df_kib"), Bytes.utf8(kib + "\n")); }

    void flag(String name, boolean on) throws IOException {
        File f = new File(root, name);
        if (on) Bytes.writeFile(f, new byte[0]); else f.delete();
    }

    File gsiImage() { return new File(root, "data/gsi/dsu/system_gsi.img"); }

    String calls() throws IOException { return calls.exists() ? Bytes.utf8(Bytes.readFile(calls, 1 << 20)) : ""; }

    static void exe(File f, String text) throws IOException {
        Bytes.writeFile(f, Bytes.utf8(text));
        if (!f.setExecutable(true)) throw new IOException("chmod " + f);
    }

    private void stubs() throws IOException {
        exe(new File(bin, "getprop"), "#!/bin/sh\n"
                + "if [ $# -eq 0 ]; then sed 's/^\\([^=]*\\)=\\(.*\\)$/[\\1]: [\\2]/' \"$FAKE/props.txt\"; exit 0; fi\n"
                + "grep \"^$1=\" \"$FAKE/props.txt\" | head -n 1 | cut -d= -f2-\n");
        exe(new File(bin, "id"), "#!/bin/sh\n[ -f \"$FAKE/uid\" ] && cat \"$FAKE/uid\" || echo 0\n");
        exe(new File(bin, "df"), "#!/bin/sh\n# df -k PATH\n"
                + "k=$(cat \"$FAKE/df_kib\")\n"
                // df_trial: the files of a trial take their room from it
                + "[ -e \"$FAKE/df_trial\" ] && k=$((k - $(du -sk \"$FAKE/data/gsi/dsu\" | awk '{print $1}')))\n"
                + "echo 'Filesystem 1K-blocks Used Available Use% Mounted on'\n"
                + "echo \"/dev/block/mmcblk0p37 60000000 1000 $k 1% $2\"\n");
        exe(new File(bin, "sha256sum"), "#!/bin/sh\nexec shasum -a 256 \"$@\"\n");
        // the room of assets/lumen_jump.sh: its mounts need a real root, so the fake runs only the end of its text: the script a second time and what comes after it
        exe(new File(bin, "unshare"), "#!/bin/sh\necho \"room $6 $8\" >>\"$FAKE/calls\"\n"
                + "end=$(printf '%s\\n' \"$4\" | sed -n '/^ *chroot .* \\/system\\/bin\\/sh /,$p')\n[ -n \"$end\" ] || exit 1\n"
                + "exec sh -c \"R=\\$1; $end\" \"$5\" \"$6\" \"$7\" \"$8\" \"$9\"\n");
        // the waits for the trial service are of 0.1 s: here a hundredth, and none for one that never answers
        exe(new File(bin, "sleep"), "#!/bin/sh\n[ \"$1\" = 0.1 ] && { [ -e \"$FAKE/gsid_dumb\" ] && exit 0; set -- 0.01; }\n"
                + "for s in /usr/bin/sleep /bin/sleep; do [ -x $s ] && exec $s \"$@\"; done\n");
        exe(new File(bin, "chroot"), "#!/bin/sh\nshift; [ \"$1\" = /system/bin/sh ] && shift\nexec sh \"$@\"\n");
        exe(new File(bin, "setprop"), "#!/bin/sh\necho \"setprop $*\" >>\"$FAKE/calls\"\n");
        // gsid.pids: every one that was started; proc/PID/task: its threads, the one for calls when it is registered
        // (gsid_dumb: never); gsid.fresh: registered and nobody has asked it yet; gsid.listed: its name is in the list of
        // services, for that many more questions after its death. A start under a listed name is refused and crashes, with
        // the thread of the crash handler (gsid_crash_once: the first start does so in any case)
        exe(new File(bin, "gsid"), "#!/bin/sh\nF=$FAKE; T=$F/proc/$$/task\necho $$ >>\"$F/gsid.pids\"\nmkdir -p \"$T/$$\" \"$T/2\"; echo gsid >\"$T/$$/comm\"\n"
                + "if [ -e \"$F/gsid.listed\" ] || [ -e \"$F/gsid_crash_once\" ]; then rm -f \"$F/gsid_crash_once\"; echo gsid >\"$T/2/comm\"; echo 'gsid crashed' >>\"$F/calls\"; exit 134; fi\n"
                + "[ -e \"$F/gsid_dumb\" ] || { echo 2 >\"$F/gsid.listed\"; echo $$ >\"$F/gsid.fresh\"; echo \"Binder:$$_1\" >\"$T/2/comm\"; }\nexec sleep 60\n");
        exe(new File(bin, "service"), "#!/bin/sh\nF=$FAKE\n[ \"$*\" = 'check gsiservice' ] || exit 1\nrm -f \"$F/gsid.fresh\"\n"
                + "[ -e \"$F/gsid.listed\" ] || { echo 'Service gsiservice: not found'; exit 0; }\necho 'Service gsiservice: found'\n"
                + "pidof gsid >/dev/null && exit 0\nn=$(cat \"$F/gsid.listed\"); [ \"$n\" -gt 1 ] && echo $((n - 1)) >\"$F/gsid.listed\" || rm \"$F/gsid.listed\"\n");
        exe(new File(bin, "pidof"), "#!/bin/sh\n[ \"$1\" = gsid ] || exit 1\nr=1\n"
                + "for p in $(cat \"$FAKE/gsid.pids\" 2>/dev/null); do case $(ps -o stat= -p \"$p\" 2>/dev/null) in ''|Z*) ;; *) echo \"$p\"; r=0 ;; esac; done\nexit $r\n");
        // the root of a gsid: the room, or that of the system for the one named in gsid.outside
        exe(new File(bin, "readlink"), "#!/bin/sh\ncase \"$*\" in\n"
                + "/proc/*/root) p=${1#/proc/}; grep -qx \"${p%/root}\" \"$FAKE/gsid.outside\" 2>/dev/null && echo / || echo /mnt/lumen_room ;;\n"
                + "*) for r in /usr/bin/readlink /bin/readlink; do [ -x $r ] && exec $r \"$@\"; done ;;\nesac\n");
        exe(new File(bin, "reboot"), "#!/bin/sh\necho \"reboot $*\" >>\"$FAKE/calls\"\n");
        // the activity manager: what the root job asked it to open
        exe(new File(bin, "am"), "#!/bin/sh\necho \"am $*\" >>\"$FAKE/calls\"\n");
        // the script's sync (every done and fail line): the fake partitions are files, nothing to flush. Never the host's
        // sync: it flushes every disk of the host and waited minutes for writeback on a busy CI host
        exe(new File(bin, "sync"), "#!/bin/sh\nexit 0\n");
        // the Android settings the picture copy reads (lumen_carry.sh save): one file per key under settings/
        exe(new File(bin, "settings"), "#!/bin/sh\nf=\"$FAKE/settings/$2.$3\"\n"
                + "case \"$1\" in get) if [ -f \"$f\" ]; then cat \"$f\"; else echo null; fi ;; "
                + "put) mkdir -p \"$FAKE/settings\"; printf '%s' \"$4\" >\"$f\" ;; esac\n");
        exe(new File(bin, "gsi_tool"), "#!/bin/sh\n"
                + "F=$FAKE; D=$F/data/gsi/dsu; M=$F/metadata/gsi/dsu\n"
                + "echo \"gsi_tool $*\" >>\"$F/calls\"\n"
                + "if [ -n \"${LI_ROOM:-}\" ]; then\n"
                + "  if [ -e \"$F/gsid.fresh\" ] && [ \"$(pidof gsid)\" = \"$(cat \"$F/gsid.fresh\")\" ]; then rm \"$F/gsid.fresh\"\n"
                + "  else\n"
                + "    echo \"outside $1\" >>\"$F/calls\"\n"
                + "    case \"$1\" in status) echo normal ;; wipe) echo 'successfully removed' ;; *) echo 'Could not open DSU installation: error code 1' >&2; exit 1 ;; esac\n"
                + "    exit 0\n"
                + "  fi\n"
                + "fi\n"
                // in the room it is that of Android 11: the image comes by descriptor 1, and the install arms one start itself
                + "[ -n \"${LI_ROOM:-}\" ] && [ \"$1\" = install ] && exec 0<&1 1>/dev/null\n"
                + "case \"$1\" in\n"
                + "status)\n"
                + "  if [ -e \"$M/install_status\" ]; then echo installed; [ -e \"$M/one_shot_boot\" ] && echo enabled || echo disabled;\n"
                + "  else echo normal; fi ;;\n"
                + "install)\n"
                // fail_half: with a part of the files there already, in the words of that file when it has any
                + "  if [ -e \"$F/fail_half\" ]; then echo half >\"$D/userdata_gsi.img.0000\"; cat >/dev/null; if [ -s \"$F/fail_half\" ]; then cat \"$F/fail_half\"; else echo 'half an install'; fi >&2; exit 74; fi\n"
                + "  if [ -e \"$F/fail_install\" ]; then cat >/dev/null; echo 'injected install failure' >&2; exit 1; fi\n"
                + "  shift; size=; ud=; nr=0\n"
                + "  while [ $# -gt 0 ]; do case \"$1\" in --gsi-size) size=$2; shift ;; --userdata-size) ud=$2; shift ;; --no-reboot) nr=1 ;; esac; shift; done\n"
                + "  [ \"$nr\" = 1 ] || { echo 'would reboot' >&2; exit 9; }\n"
                + "  mkdir -p \"$D\" \"$M\"\n"
                + "  cat >\"$D/system_gsi.img\"\n"
                + "  got=$(wc -c <\"$D/system_gsi.img\" | tr -d ' ')\n"
                + "  [ \"$got\" = \"$size\" ] || { echo \"stream $got != --gsi-size $size\" >&2; rm -f \"$D\"/*; exit 1; }\n"
                + "  echo \"$ud\" >\"$D/userdata_size\"\n"
                // the trial's userdata as gsid keeps it (a header naming its part, the part: sparse here) and what the
                // user makes in Lumen OS Live (userdata_content): install always makes it anew
                + "  printf 'userdata_gsi.img.0000\\n' >\"$D/userdata_gsi.img\"\n"
                + "  rm -f \"$D/userdata_gsi.img.0000\"; dd if=/dev/null of=\"$D/userdata_gsi.img.0000\" bs=1 seek=\"$ud\" 2>/dev/null\n"
                + "  echo fresh >\"$D/userdata_content\"\n"
                + "  echo ok >\"$M/install_status\"\n"
                + "  [ -n \"${LI_ROOM:-}\" ] && { echo 0 >\"$M/install_status\"; echo 1 >\"$M/one_shot_boot\"; echo dsu >\"$M/active\"; }\n"
                + "  echo 'Install finished' ;;\n"
                // AOSP gsi_tool create-partition: the system alone, the userdata stays (no_create_partition: a gsi_tool
                // without the command; fail_replace: gsid fails after it deleted the old system)
                + "create-partition)\n"
                + "  if [ -e \"$F/no_create_partition\" ]; then echo 'Unrecognized command: create-partition' >&2; exit 64; fi\n"
                + "  shift; name=; size=0\n"
                + "  while [ $# -gt 0 ]; do case \"$1\" in --partition-name) name=$2; shift ;; --size) size=$2; shift ;; esac; shift; done\n"
                + "  [ \"$size\" -gt 0 ] 2>/dev/null || { echo \"Partition size must be greater than zero: $size\" >&2; exit 64; }\n"
                + "  [ \"$name\" = system ] || { echo \"the fake writes only system, not $name\" >&2; exit 2; }\n"
                + "  rm -f \"$D/system_gsi.img\"\n"
                + "  if [ -e \"$F/fail_replace\" ]; then cat >/dev/null; echo 'injected replace failure' >&2; exit 1; fi\n"
                + "  mkdir -p \"$D\" \"$M\"\n"
                + "  cat >\"$D/system_gsi.img\"\n"
                + "  got=$(wc -c <\"$D/system_gsi.img\" | tr -d ' ')\n"
                + "  [ \"$got\" = \"$size\" ] || { echo \"stream $got != --size $size\" >&2; rm -f \"$D/system_gsi.img\"; exit 1; }\n"
                + "  echo ok >\"$M/install_status\"\n"
                + "  echo 'Enabled DSU slot: dsu' ;;\n"
                + "enable)\n"
                + "  [ -e \"$M/install_status\" ] || { echo 'no installed image' >&2; exit 1; }\n"
                + "  [ -e \"$F/enable_no_flag\" ] && exit 0\n"
                + "  [ \"$2\" = --single-boot ] && echo 1 >\"$M/one_shot_boot\"\n"
                + "  echo 'Live image enabled' ;;\n"
                // the wipe of Android 11 leaves the name of the last trial
                + "wipe) if [ -e \"$F/wipe_nothing\" ]; then :; elif [ -e \"$F/wipe_once_nothing\" ]; then rm \"$F/wipe_once_nothing\"; elif [ -n \"${LI_ROOM:-}\" ]; then find \"$D\" \"$M\" -type f ! -name active -exec rm {} +; else rm -f \"$D\"/* \"$M\"/*; fi; echo 'wiped' ;;\n"
                + "*) echo \"unknown $1\" >&2; exit 2 ;;\n"
                + "esac\n");
    }

    /**
     * The stock tools of the dump table that a host lacks, as stubs with recorded-looking output: logcat (-L = the last
     * boot), dmesg, lpdump (fails with lpdump's own words when the file lpdump_fail exists), bootctl, update_engine_client,
     * snapshotctl and a timeout that runs its command. A tool named in missing is left out (the table must say so).
     */
    void dumpTools(String... missing) throws IOException {
        java.util.Set<String> gone = new java.util.HashSet<>(Arrays.asList(missing));
        String[][] t = {
            { "logcat", "case \" $* \" in *' -L '*) echo 'LAST-BOOT-LOG 11-28 08:30:00.000 I init: last boot' ;; *) echo \"LOGCAT-ALL $*\"; echo '11-28 08:41:00.000  1000  1000 I ActivityManager: Start proc' ;; esac\n" },
            { "dmesg", "echo '[    0.000000] DMESG-KERNEL Booting Linux on physical CPU 0x0'\n" },
            { "lpdump", "[ -e \"$FAKE/lpdump_fail\" ] && { echo 'Failed to read metadata.' >&2; exit 66; }\n"
                    + "case \"$1\" in -j) echo '{\"partitions\":[{\"name\":\"system_a\",\"group_name\":\"group_oem_a\"}]}' ;;\n"
                    + "*) echo 'Slot 0:'; echo 'Metadata version: 10.2'; echo 'Partition table:'; echo '  Name: system_a'; echo '  Group: group_oem_a';\n"
                    + "   [ \"$1\" = --all ] && { echo 'Slot 1:'; echo '  Name: system_b'; } ;; esac\nexit 0\n" },
            { "bootctl", "case \"$1\" in get-number-slots) echo 2 ;; get-current-slot) echo 0 ;; get-suffix) [ \"$2\" = 1 ] && echo _b || echo _a ;;\n"
                    + "get-active-boot-slot) echo 0 ;; get-snapshot-merge-status) echo none ;; *) exit 0 ;; esac\n" },
            { "update_engine_client", "echo '[INFO:update_engine_client_android.cc(91)] onStatusUpdate(IDLE (0), 0)'\n" },
            { "snapshotctl", "echo 'Update state: none'\n" },
            { "timeout", "shift\nexec \"$@\"\n" },
        };
        for (String[] e : t) if (!gone.contains(e[0])) exe(new File(bin, e[0]), "#!/bin/sh\n" + e[1]);
    }

    /** super's first bytes as liblp writes them (4 KiB reserved, geometry at 4096 with metadata_max_size and the slot
     *  count, a backup geometry, then a primary and a backup metadata copy per slot) and partition bytes right after:
     *  returns the length of the metadata area */
    int superHead(int maxSize, int slots) throws IOException {
        int end = 12288 + 2 * maxSize * slots;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(end + 8192).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.position(4096);
        b.putInt(0x616c4467).putInt(52);
        for (int i = 0; i < 32; i++) b.put((byte) (0x40 + i));
        b.putInt(maxSize).putInt(slots).putInt(4096);
        for (int at = 12288; at < end; at += 4096) { b.position(at); b.put(Bytes.utf8("LPMETA@" + at)); }
        b.position(end);
        b.put(Bytes.utf8("PARTITION-DATA-NEVER-READ"));
        Bytes.writeFile(new File(root, "dev/block/mmcblk0p20"), b.array());
        return end;
    }

    void writeProps() throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : props.entrySet()) b.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        Bytes.writeFile(new File(root, "props.txt"), Bytes.utf8(b.toString()));
    }

    // --------------------------------------------------------------------------------------------- Host
    @Override public Map<String, String> props() {
        try {
            writeProps();
            // the same parser the app uses on real `getprop` output
            ProcessBuilder pb = new ProcessBuilder(new File(bin, "getprop").getAbsolutePath()).redirectErrorStream(true);
            pb.environment().put("FAKE", root.getAbsolutePath());
            Process q = pb.start();
            byte[] out = Bytes.read(q.getInputStream(), 1 << 20);
            q.waitFor();
            return Props.parse(Bytes.utf8(out));
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    @Override public File workDir() { return files; }

    @Override public long freeBytes(File dir) {
        return appFree;
    }

    /** the root route of every job asked (Root.Job.route) and the last job.conf written */
    final List<String> routes = new ArrayList<>();
    String lastConf = "";

    @Override public Root.Result root(Root.Job job, LineSink sink, long timeoutMs) throws IOException {
        if (onRoot != null) onRoot.accept(job.action);
        rootActions.add(job.action);
        routes.add(job.route == null ? "none" : job.route.route);
        lastConf = job.conf();
        if (!rootAvailable) return new Root.Result();
        if (job.route == null && !job.conf().contains("MODEL_PROP=")) job.put("MODEL_PROP", "ro.boot.xgimi.modelname");
        writeProps();
        File rd = new File(files, "root");
        if (!rd.isDirectory() && !rd.mkdirs()) throw new IOException("mkdir " + rd);
        File sc = new File(rd, "lumen_installer.sh");
        Files.copy(new File(script).toPath(), sc.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(new File(new File(script).getAbsoluteFile().getParentFile(), "lumen_jump.sh").toPath(), new File(rd, "lumen_jump.sh").toPath(), StandardCopyOption.REPLACE_EXISTING);
        // as the app: the picture copy script (assets/lumen_carry.sh) next to it
        File carry = new File(rd, "lumen_carry.sh");
        File carrySrc = new File(new File(script).getAbsoluteFile().getParentFile(), "lumen_carry.sh");
        if (withCarry && carrySrc.isFile()) Files.copy(carrySrc.toPath(), carry.toPath(), StandardCopyOption.REPLACE_EXISTING);
        else carry.delete();
        String conf = job.conf();
        Bytes.writeFile(new File(rd, "job.conf"), Bytes.utf8(conf));
        File status = new File(rd, "status.txt");
        Bytes.writeFile(status, new byte[0]);
        Root.Result r = runScript(sc, status, job.nonce, sink);
        rootReturnedNs = System.nanoTime();
        return r;
    }

    /** a fake APK: the package manager of the fake reads these lines (Host.appFile) */
    static byte[] fakeApk(String pkg, long versionCode, String signers) {
        return Bytes.utf8("FAKEAPK\npkg=" + pkg + "\nvc=" + versionCode + "\nsigners=" + signers + "\n");
    }

    @Override public Host.App app(String pkg) { return apps.get(pkg); }

    /** the APK files of the fake's apps (apkFiles.put(pkg, files)) */
    final Map<String, List<File>> apkFiles = new HashMap<>();
    /** the app staged lumen_carry.sh next to the root script (false: an APK without it) */
    boolean withCarry = true;
    /** what answers the Settings screen ("" none) */
    String settingsActivity = "";

    @Override public List<File> apkFiles(String pkg) { return apkFiles.getOrDefault(pkg, new ArrayList<>()); }

    @Override public String settingsActivityPackage() { return settingsActivity; }

    /** the kernel release the fake projector runs (Host.kernel) */
    String kernel = "5.15.167-android14-11-g6af14f615a75-dirty";

    /** a system file as the app reads it: the same path under the fake projector's root, null when absent */
    @Override public String file(String path) {
        File f = new File(root, path.startsWith("/") ? path.substring(1) : path);
        try {
            return f.isFile() ? new String(Bytes.read(new java.io.FileInputStream(f), 64 * 1024), java.nio.charset.StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    @Override public String kernel() { return kernel; }

    /** the projector HAL's light engine line (Host.dlpImageVersion), null: no HAL; dlpAsked counts the questions */
    String dlpImage;
    int dlpAsked;

    @Override public String dlpImageVersion() {
        dlpAsked++;
        return dlpImage;
    }

    @Override public Host.App appFile(File apk) {
        try {
            String[] l = Bytes.utf8(Bytes.readFile(apk, 1 << 20)).split("\n");
            if (l.length < 4 || !"FAKEAPK".equals(l[0])) return null;
            return new Host.App(l[1].substring(4), Long.parseLong(l[2].substring(3)), l[3].substring(8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** the system installer: takes the file only over an app of the same signature, as Android does */
    @Override public String installApp(File apk, LineSink sink, long timeoutMs) {
        try {
            installs.add(Bytes.sha256File(apk, null, null));
        } catch (IOException e) {
            return "unreadable";
        }
        if (!"ok".equals(installAnswer)) return installAnswer;
        Host.App a = appFile(apk), have = a == null ? null : apps.get(a.pkg);
        if (a == null) return "status 4 not an app";
        if (have != null && !have.signers.equals(a.signers)) return "status 4 signatures do not match";
        if (!installKeepsOld) apps.put(a.pkg, a);
        return "ok";
    }

    Root.Result runScript(File sc, File status, String nonce, LineSink sink) throws IOException {
        File sh = new File(bin, "sh");
        if (!"/bin/sh".equals(shell) && !Files.isSymbolicLink(sh.toPath())) Files.createSymbolicLink(sh.toPath(), new File(shell).toPath());
        ProcessBuilder pb = new ProcessBuilder(shell, sc.getAbsolutePath()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("FAKE", root.getAbsolutePath());
        env.put("PATH", bin.getAbsolutePath() + ":/usr/bin:/bin:/usr/sbin:/sbin");
        env.put("LI_METADATA", new File(root, "metadata").getAbsolutePath());
        env.put("LI_DATA", new File(root, "data").getAbsolutePath());
        env.put("LI_BYNAME", new File(root, "dev/block/by-name").getAbsolutePath());
        env.put("LI_SYSBLOCK", new File(root, "sys/class/block").getAbsolutePath());
        env.put("LI_XGIMICONFIG", new File(root, "mnt/vendor/xgimiconfig").getAbsolutePath());
        env.put("LI_ROOT", root.getAbsolutePath());
        env.put("LI_MAPPER", new File(root, "dev/block/mapper").getAbsolutePath());
        env.put("LI_MOUNTS", new File(root, "proc_mounts").getAbsolutePath());
        env.put("LI_CACHE", new File(root, "cache").getAbsolutePath());
        env.put("LI_PSTORE", new File(root, "sys/fs/pstore").getAbsolutePath());
        env.put("LI_PROC", new File(root, "proc").getAbsolutePath());
        env.putAll(extraEnv);
        try {
            Process p = pb.start();
            byte[] out = Bytes.read(p.getInputStream(), 16 << 20);
            p.waitFor();
            String o = Bytes.utf8(out).trim();
            if (!o.isEmpty() && sink != null) sink.line("[sh] " + o);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        Root.Result r = Root.parse(Bytes.utf8(Bytes.readFile(status, 16 << 20)), nonce);
        if (sink != null) for (String l : r.log) sink.line(l);
        return r;
    }
}
