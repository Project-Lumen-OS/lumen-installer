// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.privacy;

import java.net.URI;
import java.util.Locale;

/**
 * Lumen's own servers: what the switch "No contact with Lumen servers" (NoContact) cuts, and the one place that names
 * the server every client of statistics and reports sends to. The published list of every endpoint, with its purpose,
 * payload and switch, is docs/privacy/endpoints.tsv (checked by kt net-endpoints, the guard guardNetEndpoints); the
 * rows of owner "lumen" there are exactly these domains and paths. Every Lumen server is a name under lumen-os.net.
 */
public final class LumenServers {
    private LumenServers() {}

    /** Domains (and every name below them) that are Lumen's own servers. */
    public static final String[] DOMAINS = {"lumen-os.net"};
    /**
     * The statistics and report server (tools/stats/server): the statistics ping, problem reports, the stock system
     * info of Lumen Installer and the HDMI reports go to this address plus their route (Ping, ReportUrl, Upload).
     */
    public static final String STATS = "https://stats.lumen-os.net/lumen/v1/";
    /** Lumen's own files on GitHub (releases, update manifests, the installer catalog): host and path prefix. */
    public static final String[][] PATHS = {
            {"github.com", "/Project-Lumen-OS/"},
            {"api.github.com", "/repos/Project-Lumen-OS/"},
            {"raw.githubusercontent.com", "/Project-Lumen-OS/"},
    };

    /** Is url (http or https) one of Lumen's servers; anything that does not parse counts as Lumen's (fail closed). */
    public static boolean isLumen(String url) {
        String host, path;
        try {
            URI u = new URI(url == null ? "" : url.trim());
            host = u.getHost();
            path = u.getRawPath() == null ? "/" : u.getRawPath();
        } catch (Exception e) {
            return true;
        }
        if (host == null || host.isEmpty()) return true;
        host = norm(host);
        if (onDomain(host)) return true;
        for (String[] p : PATHS) if (host.equals(p[0]) && path.startsWith(p[1])) return true;
        return false;
    }

    /**
     * Is url an https address of a name under a Lumen domain (DOMAINS): the only addresses a Lumen client takes from
     * data it did not compile in (a signed catalog's report list). Anything that does not parse is not (fail closed:
     * nothing is sent there).
     */
    public static boolean isLumenName(String url) {
        try {
            URI u = new URI(url == null ? "" : url.trim());
            return "https".equals(u.getScheme()) && u.getHost() != null && onDomain(norm(u.getHost()));
        } catch (Exception e) {
            return false;
        }
    }

    private static String norm(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    private static boolean onDomain(String host) {
        for (String d : DOMAINS) if (host.equals(d) || host.endsWith("." + d)) return true;
        return false;
    }

    /** May a call to url go out: never to a Lumen server while the switch is on (noContact). */
    public static boolean allowed(String url, boolean noContact) {
        return !(noContact && isLumen(url));
    }
}
