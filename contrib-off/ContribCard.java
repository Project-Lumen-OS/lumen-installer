// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import android.app.Activity;
import android.widget.LinearLayout;

/** No Sparks card: a build with the switch LI_CONTRIB=0 (build.sh) puts this class in place of the
 *  one in src/. Nothing is asked or sent, the report button keeps its plain label and place. */
final class ContribCard {
    ContribCard(Activity a, LinearLayout card, Runnable changed) { }

    void render(Snap s) { }

    boolean reportFirst() { return false; }

    String dumpLabel(String plain) { return plain; }
}
