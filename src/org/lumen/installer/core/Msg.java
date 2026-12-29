// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

/**
 * Every user-facing message of the engine, by code. The app shows res/values{,-ru}/strings.xml entry "msg_" + the
 * lower-case name with the args (%1$s ...); a host test checks that every code has an English and a Russian text with
 * the right number of arguments, and the catalog texts in every language of the app.
 */
public enum Msg {
    // detection (no root, no network): the projector's props against its entry of the signed catalog of builds
    SUPPORTED(0), NO_BUILD(2), BOARD_MISMATCH(2), ALREADY_LUMEN(1), IN_TRIAL(0),
    NOT_ORANGE(1), STOCK_UNSUPPORTED(2), MODEL_STOCK_UNSUPPORTED(3),
    // the user ticked "start the trial anyway" on a stock version the catalog does not list (stock, build version)
    FORCED(2),
    // the stock system info (StockDump, Engine.dump): collecting, without the root part, too little free memory (free
    // MB, needed MB), going on with the zip made before (MB), sending (sent MB, total MB), sent (code), not sent and
    // dropped (why), not sent yet and kept to go on with the next press (why)
    DUMP_COLLECTING(0), DUMP_NO_ROOT(0), DUMP_NO_SPACE(2), DUMP_RESUMING(1), DUMP_SENDING(2), DUMP_SENT(1), DUMP_FAILED(1),
    DUMP_PAUSED(1),
    // an installed Lumen OS whose app the catalog updates (1.0.6): offered, confirm on the system screen, done, the
    // file is not that app (why), the system installer did not take it (why)
    APP_UPDATE_OFFERED(1), APP_UPDATE_CONFIRM(0), APP_UPDATED(0), APP_UPDATE_BAD(1), APP_UPDATE_FAILED(1),
    // the signed catalog: not there yet, bad signature or content, older than one already seen, offline (the kept
    // one's day); CATALOG_NOTE shows the catalog's own text for this model in the user's language
    CATALOG_MISSING(0), CATALOG_BAD_SIG(0), CATALOG_BAD(1), CATALOG_OLD(2), CATALOG_NOTE(1), CATALOG_LOADING(0), CATALOG_OFFLINE(1),
    // "No contact with Lumen servers" is on in this system (Engine.noContact): nothing is asked, downloaded or sent
    NO_CONTACT(0),
    // root side: the stock firmware is this model code's own (one firmware may serve several model codes)
    PRODUCT_MISMATCH(3), MODEL_CONFIG_MISSING(1),
    // root side (ROOT_DEBUG_UNAVAILABLE: the stock debugging over the network did not answer, Catalog root adb)
    ROOT_UNAVAILABLE(0), ROOT_DEBUG_UNAVAILABLE(0), ROOT_TIMEOUT(0), ROOT_FAILED(1), NO_TRIAL_TOOL(0), OTA_PENDING(0), TRIAL_INSTALLED(1),
    TRIAL_INSTALLED_OTHER(0), CHECK_OK(1),
    // what a finished XGIMI update left (StockUpdate): cleared by this build's install / this build does not clear
    // them (the trial only) / unusual, the XGIMI recovery stick first (MB)
    CHECK_OK_LEFTOVERS(2), CHECK_OK_LEFTOVERS_KEPT(2), LEFTOVERS_STICK(1),
    // the build (network): its signed SHA256SUMS and the file on the server against the catalog
    NET_FAILED(1), SUMS_BAD_SIG(0), SUMS_NO_IMAGE(1), CATALOG_MISMATCH(1), IMAGE_SIZE_BAD(1), RELEASE_FOUND(2),
    // space: what the projector's memory must hold (need, free, trial system, trial data, reserve, download, margin)
    NO_SPACE(2), SPACE_PLAN(7),
    // download / verify / prepare
    DOWNLOAD_INTERRUPTED(1), DOWNLOADED(1), SHA_MISMATCH(0), VERIFIED(0), HANDOVER_YES(0), HANDOVER_NO(1), HANDOVER_NO_STOCK(3), HANDOVER_NO_LEFTOVERS(2),
    PREPARED(0), PREPARE_FAILED(1),
    // start / trial management (START_FAILED_LEFT: the root script saw files of the trial that the removal has left)
    // the catalog has a newer build than the prepared image or the installed Lumen OS Live / names another one now
    NEWER_BUILD(1), BUILD_CHANGED(1),
    // replacing the installed Lumen OS Live (Engine.Keep): its apps and settings stay / it cannot keep them this time
    // and nothing went (the screen asks with the reason) / Lumen OS Live asked for this build itself (its version)
    REPLACE_KEEPS(0), REPLACE_ERASES(0), NEXT_ASKED(1),
    TRIAL_ONLY(1), TRIAL_ONLY_STOCK(3), TRIAL_ONLY_LEFTOVERS(2), NOT_READY(0), START_FAILED(1), START_FAILED_LEFT(1), STARTED(0), REMOVED(0), REMOVE_FAILED(1), REBOOTING(0),
    REBOOT_FAILED(0), STOPPED(0), ERROR(1);

    public final int args;

    Msg(int args) { this.args = args; }

    public String key() { return "msg_" + name().toLowerCase(java.util.Locale.ROOT); }
}
