// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import org.lumen.download.HttpError;
import org.lumen.download.ParallelDownload;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * HTTPS only (GitHub release URLs redirect to a short-lived CDN URL: the redirects are followed by hand, at most five,
 * and every hop is checked before it is connected, ParallelDownload.request: the switch "No contact with Lumen
 * servers" and the allowed address). The host tests use a local fake GitHub on
 * http://127.0.0.1, allowed only when the engine is built with {@code allowLocalHttp} (never in the app). Only a
 * User-Agent is sent, no device id. It opens the connections of the shared parallel download (apps/core/lumen-download)
 * that brings the images and app updates.
 */
public final class Http implements ParallelDownload.Opener {
    public static final String USER_AGENT = "LumenInstaller/1.0";
    static final String NO_CONTACT = "no contact with Lumen servers: ";
    private final boolean allowLocalHttp;
    /** the switch "No contact with Lumen servers" (Engine.noContact), asked before every connection: while it is on no
     *  connection is opened at all (every server this app reads is Lumen's) */
    private final java.util.function.BooleanSupplier noContact;

    public Http(boolean allowLocalHttp, java.util.function.BooleanSupplier noContact) {
        this.allowLocalHttp = allowLocalHttp;
        this.noContact = noContact;
    }

    @Override public boolean allowed(URL u) {
        if (noContact.getAsBoolean()) return false;
        if ("https".equals(u.getProtocol())) return true;
        return allowLocalHttp && "http".equals(u.getProtocol()) && "127.0.0.1".equals(u.getHost());
    }

    @Override public HttpURLConnection open(String url) throws IOException {
        if (noContact.getAsBoolean()) throw new IOException(NO_CONTACT + url);
        URL u = new URL(url);
        if (!allowed(u)) throw new IOException("not https: " + url);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setInstanceFollowRedirects(false);   // by hand, hop by hop (ParallelDownload.request)
        org.lumen.privacy.OneConnection.apply(c);   // one connection per request: no hidden resend
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    public byte[] fetch(String url, int maxBytes) throws IOException {
        HttpURLConnection c = ParallelDownload.request(this, url, x -> { }, null);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new HttpError(code, "HTTP " + code + " for " + url);
            try (InputStream in = c.getInputStream()) {
                return Bytes.read(in, maxBytes);
            }
        } finally {
            c.disconnect();
        }
    }

    /** Size of a remote file, from a one-byte range request (or the Content-Length of a plain answer). */
    public long size(String url) throws IOException {
        HttpURLConnection c = ParallelDownload.request(this, url, x -> x.setRequestProperty("Range", "bytes=0-0"), null);
        try {
            int code = c.getResponseCode();
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");
                int slash = cr == null ? -1 : cr.lastIndexOf('/');
                if (slash < 0) throw new IOException("no Content-Range total");
                return Long.parseLong(cr.substring(slash + 1).trim());
            }
            if (code == 200) {
                long n = c.getContentLengthLong();
                if (n <= 0) throw new IOException("no Content-Length");
                return n;
            }
            throw new HttpError(code, "HTTP " + code + " for " + url);
        } finally {
            c.disconnect();
        }
    }
}
