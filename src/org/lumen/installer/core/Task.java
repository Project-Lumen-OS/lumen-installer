// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import java.util.Locale;

/** The work a button of the screen hands to the app's service, one at a time behind {@link ActionGate}. */
public enum Task {
    /** download the signed catalog of builds again (at the app's start and on Try again) */
    CATALOG(false, true),
    /** check, download, verify, prepare */
    PREPARE(true, true),
    /** the trial goes into the projector's memory and one boot is armed */
    START(false, false),
    /** remove the old trial, prepare the new image, start it: the user agreed that its apps and settings may go (they
     *  stay when the projector can keep them, Engine.Keep) */
    REPLACE(true, true),
    /** the new image in place of the old trial, its apps and settings kept; nothing is removed when they cannot be
     *  kept (the screen asks again with the reason) */
    REPLACE_KEEP(true, true),
    /** at the start of the projector's own system (NextReceiver): what Lumen OS Live asked for in its update screen,
     *  then that build in place of it with its apps and settings kept (as REPLACE_KEEP) */
    NEXT(true, true),
    /** arm the installed trial for one more boot */
    AGAIN(false, false),
    /** remove the trial */
    REMOVE(false, false),
    /** restart the projector */
    RESTART(false, false),
    /** an installed Lumen OS: download, check and install the catalog's update of one of its apps (1.0.6) */
    APP_UPDATE(false, false),
    /** the stock system info: the stock settings app and read-only root commands, a zip without personal data, sent
     *  to our server in parts (StockDump, Engine.dump); a break leaves it to go on with the next press */
    DUMP(false, false);

    /** Pause is offered while it runs (it downloads) */
    public final boolean pausable;
    /** BACK leaves the screen while it runs (a download goes on in the background); during root work and the
     *  restart request BACK does nothing */
    public final boolean backLeaves;

    Task(boolean pausable, boolean backLeaves) {
        this.pausable = pausable;
        this.backLeaves = backLeaves;
    }

    /** the name in the service's intent */
    public String id() { return name().toLowerCase(Locale.ROOT); }

    /** the task of an intent's name, null for anything else */
    public static Task of(String id) {
        for (Task t : values()) if (t.id().equals(id)) return t;
        return null;
    }
}
