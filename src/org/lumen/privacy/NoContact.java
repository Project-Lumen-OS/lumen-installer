// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.privacy;

import android.content.Context;
import android.provider.Settings;

/**
 * The switch "No contact with Lumen servers": one Android setting (Settings.Global lumen_no_contact = 1) that every
 * Lumen client reads before it calls a Lumen server (LumenServers): statistics, problem reports, the Store, update
 * checks, the catalogs. The menu row writes it (lumen-menu FeatureId.SETTINGS_NO_CONTACT); any app may read it.
 * A setting that cannot be read counts as on: then nothing goes to a Lumen server (fail closed).
 */
public final class NoContact {
    private NoContact() {}

    public static final String SETTING = "lumen_no_contact";

    /** Is the switch on. */
    public static boolean on(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(), SETTING, 0) == 1;
        } catch (Throwable t) {
            return true;
        }
    }

    /** May this app call url now. */
    public static boolean allows(Context c, String url) {
        return LumenServers.allowed(url, LumenServers.isLumen(url) && on(c));
    }

    /** Turn the switch on or off (needs WRITE_SECURE_SETTINGS: the projector app). */
    public static boolean set(Context c, boolean on) {
        try {
            return Settings.Global.putInt(c.getContentResolver(), SETTING, on ? 1 : 0);
        } catch (Throwable t) {
            return false;
        }
    }
}
