// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The statistics ping of Lumen OS Live's XGIMI side (lumen-stats Ping, event live_prepare), sent by the shared sender
 * (lumen-stats Post): first address that answers 2xx wins, short timeouts (it runs right before the restart the user
 * asked for). Sent fields: a fresh random id, the unit (lumen-privacy UnitId, never the serial), the model code, the
 * Lumen OS version that starts and its version code, trial true, the event. Nothing is kept.
 */
public final class LivePing {
    private LivePing() {}

    static final int TIMEOUT_MS = 5000;

    /** The body of the ping (the shared one of every Lumen client). */
    static String body(String event, String unit, String model, String version) {
        String code = model == null ? "" : model.trim();
        return org.lumen.stats.Ping.body(org.lumen.stats.Ping.newId(), unit, code.toLowerCase(Locale.ROOT),
                code.toUpperCase(Locale.ROOT), version, org.lumen.stats.Ping.versionCode(version), "", true, "", 0, "", event);
    }

    /** Send the ping; true when a server took it. localHttp: the host tests' server on http://127.0.0.1. noContact: the
     *  switch "No contact with Lumen servers" (Engine.noContact), asked again before each address: on = nothing goes. */
    public static boolean send(String[] urls, String event, String unit, String model, String version, boolean localHttp,
                               java.util.function.BooleanSupplier noContact) {
        byte[] b = body(event, unit, model, version).getBytes(StandardCharsets.UTF_8);
        return org.lumen.stats.Post.first(urls, b, TIMEOUT_MS, localHttp, u -> !noContact.getAsBoolean());
    }
}
