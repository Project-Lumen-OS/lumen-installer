// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.report;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The upload addresses, tried in order (ReportUploader.uploadAny). By default our own server (the statistics server,
 * tools/stats/server/lumen_reports.py, at lumen-privacy LumenServers.STATS) straight, without Cloudflare: networks in
 * Russia freeze every connection to a Cloudflare address after about 20 KB, and a report is minutes of log.
 * ro.lumen.report.url holds one or more https addresses separated by spaces or commas, or "off" (any value with an
 * address that is not https) to switch problem reports off on that image; persist.lumen.report.url overrides it on one
 * projector (tests). Lumen Installer uses the same rule on the XGIMI system (no ro.lumen.report.url there: its signed
 * catalog's "reports" list takes that place, only its addresses under a Lumen domain, see ours). Plain Java.
 */
public final class ReportUrl {
    /** Our report server. */
    public static final String SERVER = org.lumen.privacy.LumenServers.STATS + "report";
    public static final List<String> DEFAULTS = Collections.singletonList(SERVER);

    private ReportUrl() {}

    /** The addresses to try, in order; empty when problem reports are off. */
    public static List<String> choose(String debug, String image) {
        String d = debug == null ? "" : debug.trim(), i = image == null ? "" : image.trim();
        String v = !d.isEmpty() ? d : i;
        if (v.isEmpty()) return DEFAULTS;
        List<String> out = new ArrayList<>();
        for (String u : v.split("[\\s,]+")) {
            if (!u.startsWith("https://") || u.length() == "https://".length()) return Collections.emptyList();
            if (!out.contains(u)) out.add(u);
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * The addresses of a list that are names under a Lumen domain (lumen-privacy LumenServers.isLumenName), in their
     * order: a signed catalog published before a server name changed may still list an address that is no Lumen name,
     * and a client never sends there.
     */
    public static List<String> ours(List<String> urls) {
        List<String> out = new ArrayList<>();
        if (urls != null) for (String u : urls) if (org.lumen.privacy.LumenServers.isLumenName(u)) out.add(u);
        return Collections.unmodifiableList(out);
    }
}
