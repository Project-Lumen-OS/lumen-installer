// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import org.lumen.installer.core.ActionGate;
import org.lumen.installer.core.Engine;
import org.lumen.installer.core.InstallStep;
import org.lumen.installer.core.Msg;
import org.lumen.installer.core.ReleaseChannel;
import org.lumen.installer.core.StepStatus;
import org.lumen.installer.core.Task;
import org.lumen.installer.core.TrialState;

import java.util.ArrayList;
import java.util.List;

/** What the screen shows, written by the worker thread, read by the activity every few hundred ms. */
final class Snap {
    static final Snap I = new Snap();

    static final class Line {
        final Msg msg;
        final String[] args;
        Line(Msg m, String[] a) { msg = m; args = a; }
    }

    volatile int seq;
    /** the service runs {@link #task} */
    volatile boolean busy;
    volatile Task task;
    /** one task at a time from the screen: taken by the first press, opened by the service when the task ends */
    final ActionGate gate = new ActionGate();
    final StepStatus[] steps = new StepStatus[InstallStep.values().length];
    volatile int curStep = -1;
    volatile long done, total;
    /** the download's speed over the last seconds, bytes/s (0: not known, or not a download) */
    volatile long speed;
    volatile Line last;
    final List<Line> lines = new ArrayList<>();
    final List<String> log = new ArrayList<>();
    /** set by the worker after a task: what the buttons offer next */
    volatile boolean prepared, armed, canStart, trialOnly;
    /** why the install from the trial is closed (null: open), set with trialOnly */
    volatile Engine.Closed closed;
    volatile TrialState trial = TrialState.NONE;
    /** what replacing the installed Lumen OS Live would keep (Engine.keep after the last task; null: not judged): the
     *  confirmation of Prepare the new Lumen OS Live says it before the user decides */
    volatile Engine.Keep keep;
    volatile Engine.Detection det;
    volatile String need = "", free = "";
    /** Version: Stable or Beta (a model with a stable and a beta build) */
    volatile ReleaseChannel channel = ReleaseChannel.STABLE;
    /** after each task: the prepared image is not the catalog's build (never started while the catalog can be read),
     *  the catalog's newer build (null: none), the catalog could not be downloaded (offline, a kept one in use) */
    volatile boolean stale, offline;
    volatile String newer;
    /** does the build install itself from the trial on this stock version: 1 yes, 0 no, -1 not checked yet */
    volatile int handover = -1;
    /** an installed Lumen OS: the catalog's app update went in, the package of that app (its update screen opens) */
    volatile boolean appUpdated;
    volatile String appPkg = "";

    Snap() { resetSteps(); }

    synchronized void resetSteps() {
        for (int i = 0; i < steps.length; i++) steps[i] = StepStatus.WAITING;
        curStep = -1;
        done = total = speed = 0;
        lines.clear();
        last = null;
        seq++;
    }

    synchronized void step(InstallStep s, StepStatus st) {
        steps[s.ordinal()] = st;
        curStep = s.ordinal();
        if (st != StepStatus.RUNNING) { done = 0; total = 0; speed = 0; }
        seq++;
    }

    /** s null: work outside the five steps (the USB stick copy), the bar alone shows it. sp: a download's speed. */
    synchronized void progress(InstallStep s, long d, long t, long sp) {
        if (s != null) curStep = s.ordinal();
        done = d;
        total = t;
        speed = sp;
        seq++;
    }

    synchronized void message(Msg m, String[] a) {
        last = new Line(m, a);
        lines.add(last);
        if (lines.size() > 40) lines.remove(0);
        seq++;
    }

    synchronized void log(String s) {
        log.add(s);
        if (log.size() > 300) log.remove(0);
        seq++;
    }

    synchronized List<String> tail(int n) {
        return new ArrayList<>(log.subList(Math.max(0, log.size() - n), log.size()));
    }

    synchronized List<Line> messages() { return new ArrayList<>(lines); }
}
