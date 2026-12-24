// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.privacy;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * One request, one connection: the TLS sockets of a single HttpsURLConnection. The JDK (and Android's URLConnection)
 * resends a request by itself on a new connection when the first one ends before an answer (for the JDK any GET, even
 * on a connection it had just opened) and the caller never sees it. A Lumen client that promises "No contact with
 * Lumen servers" cannot allow that: the switch may have gone on between the two, and the caller's own check never runs
 * for the resend. This factory hands out the first socket of its connection and refuses every later one, so the hidden
 * resend fails inside the library (an IOException the caller sees) and the next try goes through the caller's own
 * checks (the switch, the address). Plain Java, one factory per request, never shared.
 */
public final class OneConnection extends SSLSocketFactory {
    private final SSLSocketFactory d;
    private int asked;

    /** d: the real factory (HttpsURLConnection.getDefaultSSLSocketFactory()). */
    public OneConnection(SSLSocketFactory d) {
        this.d = d;
    }

    /**
     * Makes c a one-connection request: an https connection gets this factory, any connection says Connection: close
     * (no keep-alive, so no connection of an earlier request is reused either). Call it before the request is sent.
     */
    public static void apply(HttpURLConnection c) {
        if (c instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(new OneConnection(h.getSSLSocketFactory()));
        }
        c.setRequestProperty("Connection", "close");
    }

    /** before every socket: the one connection of this request */
    private synchronized void permit() throws IOException {
        if (++asked > 1) throw new SocketException("a second connection for one request is refused");
    }

    @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        permit();
        return d.createSocket(s, host, port, autoClose);
    }
    @Override public Socket createSocket() throws IOException { permit(); return d.createSocket(); }
    @Override public Socket createSocket(String h, int p) throws IOException { permit(); return d.createSocket(h, p); }
    @Override public Socket createSocket(String h, int p, InetAddress la, int lp) throws IOException {
        permit();
        return d.createSocket(h, p, la, lp);
    }
    @Override public Socket createSocket(InetAddress h, int p) throws IOException { permit(); return d.createSocket(h, p); }
    @Override public Socket createSocket(InetAddress h, int p, InetAddress la, int lp) throws IOException {
        permit();
        return d.createSocket(h, p, la, lp);
    }
    @Override public String[] getDefaultCipherSuites() { return d.getDefaultCipherSuites(); }
    @Override public String[] getSupportedCipherSuites() { return d.getSupportedCipherSuites(); }
}
