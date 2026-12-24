// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.stats;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.function.Predicate;

/**
 * The one sender of a statistics ping, plain Java (Lumen OS's StatsClient and both Lumen OS Live apps): one HTTPS POST
 * of the JSON body, no redirect followed, no cache, short timeouts; a non-2xx answer is an IOException.
 */
public final class Post {
    private Post() {}

    /** POST the body; localHttp: the host tests' server on http://127.0.0.1 (never in a build). */
    public static void json(String url, byte[] body, int timeoutMs, boolean localHttp) throws IOException {
        if (!(url.startsWith("https://") || localHttp && url.startsWith("http://127.0.0.1:"))) throw new IOException("not https: " + url);
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code + " for " + url);
        } finally {
            c.disconnect();
        }
    }

    /**
     * The body to the first address that takes it, in order; an address the gate refuses (the switch "No contact with
     * Lumen servers") ends the send: nothing after it is tried. True when a server took it.
     */
    public static boolean first(String[] urls, byte[] body, int timeoutMs, boolean localHttp, Predicate<String> gate) {
        for (String url : urls) {
            if (!gate.test(url)) return false;
            try {
                json(url, body, timeoutMs, localHttp);
                return true;
            } catch (IOException | RuntimeException e) {
                // the next address
            }
        }
        return false;
    }
}
