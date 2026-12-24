// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.lumen.installer.core.Bytes;
import org.lumen.installer.core.Engine;
import org.lumen.installer.core.InstallStep;
import org.lumen.installer.core.Msg;
import org.lumen.installer.core.Release;
import org.lumen.installer.core.StepStatus;
import org.lumen.installer.core.Task;

import java.io.IOException;
import java.io.InputStream;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the engine off the UI thread, in the foreground (a 1 GB download must survive the screen going to the
 * launcher). One task at a time ({@link Task}, started by the screen behind {@link Snap#gate}, which this service opens
 * again when the task ends); the activity reads {@link Snap}.
 *   catalog  download the signed catalog of builds again (at the app's start and on Try again)
 *   prepare  check + download + verify + prepare (never writes outside the app's own dir on /data)
 *   start    the same (each step returns at once when already done) + start: gsi_tool install + enable
 *   replace  the new Lumen OS Live in place of the installed one, its apps and settings kept when the projector can
 *            (gsi_tool create-partition); replace_keep never erases them, replace may when the user agreed
 *   next     at the system's start (NextReceiver): the request Lumen OS Live left, then replace_keep for that build
 *   again    gsi_tool enable --single-boot for an installed trial
 *   remove   gsi_tool wipe
 *   restart  reboot (only from the Restart button), returns only when the projector did not go down
 *   app_update  an installed Lumen OS: the catalog's update of one of its apps, the system installer asks the user
 *   dump     the stock system info the user agreed to send (Engine.dump), read only
 *   stop     pause the running task (the download keeps what it has)
 */
public class WorkService extends Service {
    static final String CH = "lumeninstaller";
    static Engine engine;
    private static Thread worker;

    static Intent task(Context c, String t) { return new Intent(c, WorkService.class).setAction(t); }

    static synchronized Engine engine(Context c) {
        if (engine == null) {
            final Context app = c.getApplicationContext();
            Engine.Config cfg = new Engine.Config();
            cfg.catalogCerts = catalogCerts(app);
            // the language the app's own texts resolved to (a language the app is not fully translated into reads
            // English), so a catalog note never mixes into a screen of another language
            cfg.lang = app.getString(R.string.ui_lang);
            // a release build sends the stock system info only to Lumen names, whatever a property of the unit says
            cfg.debugBuild = (app.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            try {
                cfg.appVersion = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {
                // the summary says nothing then
            }
            engine = new Engine(new AndroidHost(app), cfg, new Engine.Listener() {
                @Override public void step(InstallStep s, StepStatus st) { Snap.I.step(s, st); }
                @Override public void message(Msg m, String... args) { Snap.I.message(m, args); }
                @Override public void progress(InstallStep s, long d, long t) { Snap.I.progress(s, d, t, 0); }
                @Override public void progress(InstallStep s, long d, long t, long speed) { Snap.I.progress(s, d, t, speed); }
                @Override public void log(String line) { Snap.I.log(line); }
            });
        }
        return engine;
    }

    /** The certificates of the signed catalog (assets/index/*.x509.pem): the only certificates in the app.
     *  Every model's own certificates come from its entry in the catalog. Empty = nothing verifies. */
    static List<X509Certificate> catalogCerts(Context app) {
        List<byte[]> pems = new ArrayList<>();
        try {
            String[] names = app.getAssets().list("index");
            if (names != null) {
                java.util.Arrays.sort(names);
                for (String n : names) {
                    if (!n.endsWith(".x509.pem")) continue;
                    try (InputStream in = app.getAssets().open("index/" + n)) { pems.add(Bytes.read(in, 64 * 1024)); }
                }
            }
            return Release.certs(pems);
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        final String a = intent == null ? "" : String.valueOf(intent.getAction());
        final Engine e = engine(this);
        if ("stop".equals(a)) {
            e.stop();
            if (!Snap.I.busy) stopSelf();
            return START_NOT_STICKY;
        }
        // started with startForegroundService: go foreground at once, even when a task already runs
        startForeground(1, notification());
        final Task t = Task.of(a);
        synchronized (WorkService.class) {
            // the request of Lumen OS Live comes at the start of the system, not from a button: it takes the gate as a
            // press would (the screen it brings up shows the task's busy button), or waits for the next start
            if (t == Task.NEXT && !Snap.I.busy) Snap.I.gate.press(t, () -> { });
            if (t == null || Snap.I.busy) {
                // not run: give the screen its buttons back (the task that runs keeps the gate)
                if (t != null && t != Snap.I.task) Snap.I.gate.end(t);
                Snap.I.seq++;
                if (!Snap.I.busy) { stopForeground(true); stopSelf(); }
                return START_NOT_STICKY;
            }
            Snap.I.busy = true;
            Snap.I.task = t;
        }
        worker = new Thread(new Runnable() { @Override public void run() { work(e, t); } }, "lumeninstaller");
        worker.start();
        return START_NOT_STICKY;
    }

    private void work(Engine e, Task t) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumeninstaller:work");
        wl.acquire(3 * 60 * 60 * 1000L);
        try {
            e.resetStop();
            Snap.I.det = e.detect();
            if (t == Task.CATALOG) {
                e.refreshCatalog();
                Snap.I.det = e.detect();
                e.staleNote();
            } else if (t == Task.PREPARE) {
                Snap.I.resetSteps();
                Snap.I.prepared = e.prepareAll();
                if (Snap.I.prepared && e.trialOnly()) Snap.I.message(e.trialOnlyMsg(), e.trialOnlyArgs());
            } else if (t == Task.START) {
                Snap.I.armed = e.startNewest();
                Snap.I.prepared = !Snap.I.armed && e.prepared();
            } else if (t == Task.REPLACE || t == Task.REPLACE_KEEP) {
                // the apps and settings of Lumen OS Live stay when they can; REPLACE: the user read that they may go
                Snap.I.resetSteps();
                Snap.I.armed = e.replaceTrial(t == Task.REPLACE);
                Snap.I.prepared = false;
            } else if (t == Task.NEXT) {
                // Lumen OS Live asked for a newer build before this start (NextReceiver): this screen comes up and that
                // build takes its place, its apps and settings kept; nothing is erased without the user's word
                Snap.I.resetSteps();
                if (e.liveNext(getPackageName() + "/" + MainActivity.class.getName()) == Engine.Next.OK) {
                    Snap.I.armed = e.replaceTrial(false);
                    Snap.I.prepared = false;
                }
            } else if (t == Task.AGAIN) {
                Snap.I.armed = e.enableAgain();
            } else if (t == Task.REMOVE) {
                if (e.removeTrial()) { Snap.I.resetSteps(); Snap.I.armed = false; }
            } else if (t == Task.RESTART) {
                e.reboot();
            } else if (t == Task.DUMP) {
                Snap.I.resetSteps();
                e.dump();
            } else if (t == Task.APP_UPDATE) {
                Snap.I.resetSteps();
                Snap.I.appUpdated = e.updateApp();
                Snap.I.appPkg = e.updatedPkg;
            }
            Snap.I.trial = e.trial;
            Snap.I.keep = e.keep;
            Snap.I.stale = e.imageStale();
            Snap.I.newer = e.newerBuild();
            Snap.I.offline = e.catalogOffline;
            Snap.I.canStart = e.canStart();
            Snap.I.trialOnly = e.trialOnly();
            Snap.I.closed = e.closed();
            Snap.I.need = e.state("need.bytes");
            Snap.I.free = e.state("free.bytes");
            Snap.I.channel = e.channel();
            if (Snap.I.prepared) Snap.I.handover = e.handover();
        } catch (RuntimeException ex) {
            Snap.I.message(Msg.ERROR, new String[] { String.valueOf(ex) });
        } finally {
            try { wl.release(); } catch (RuntimeException ignored) { }
            stopForeground(true);
            stopSelf();
            Snap.I.busy = false;
            // the task ended, done or failed: the screen's buttons work again (a restart that went through never
            // gets here)
            Snap.I.gate.end(t);
            Snap.I.seq++;
        }
    }

    private Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CH, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setContentTitle(getString(R.string.app_name)).setContentText(getString(R.string.working))
                .setSmallIcon(android.R.drawable.stat_sys_download).setOngoing(true).build();
    }
}
