// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.lumen.installer.core.Engine;
import org.lumen.installer.core.Task;

import java.io.File;

/**
 * At the start of the projector's own system: Lumen OS Live may have asked for a newer build of itself just before the
 * restart (its update screen's "Restart and reinstall with VERSION": release/ota/image/lumen_ota.sh next writes
 * /metadata/lumen_live_next, the one store both systems share). Only when this app installed the Lumen OS Live of this
 * projector and that file is there (a look without root) does the service run Task.NEXT: the root job reads and removes
 * the request and brings this app's screen up, then that build takes the place of the installed one with its apps and
 * settings kept (nothing is erased without the user's word). Every other start costs one look at the state file.
 */
public class NextReceiver extends BroadcastReceiver {
    /** where Lumen OS Live leaves its request (written by root, readable by everyone) */
    static final String REQUEST = "/metadata/lumen_live_next";

    @Override public void onReceive(Context c, Intent i) {
        if (i == null || !Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) return;
        Engine e = WorkService.engine(c);
        if (e.state("trial.version").isEmpty() || !new File(REQUEST).exists()) return;
        Intent t = WorkService.task(c, Task.NEXT.id());
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(t); else c.startService(t);
    }
}
