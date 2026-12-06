// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The root route of a stock system whose own debugging over the network answers without a key (catalog row
 * "root": "adb"): the adb wire protocol (AOSP packages/modules/adb/protocol.txt) to the projector's own adbd, as a
 * computer's adb talks to it. Only what the route needs: connect (CNXN), run one service and read its output until the
 * daemon closes it (OPEN, WRTE, CLSE), and "root:" (the adbd of a userdebug firmware restarts itself as root). A daemon
 * that asks for a key (AUTH) is refused: such a stock system wants the person at the projector to allow a computer, and
 * this app is none.
 */
public final class AdbShell {
    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f, CLSE = 0x45534c43,
            WRTE = 0x45545257;
    /** the protocol version that skips the data checksum (adb 1.0.32 and later); the checksum is sent anyway */
    static final int VERSION = 0x01000001, MAX_DATA = 256 * 1024;
    static final int MAX_OUTPUT = 1 << 20;

    /** the daemon wants a key: this stock system's debugging is not open without the person at the projector */
    public static final class KeyNeeded extends IOException {
        KeyNeeded() { super("the debugging over the network asks for a key"); }
    }

    private final String host;
    private final int port, ioTimeoutMs;

    public AdbShell(String host, int port, int ioTimeoutMs) {
        this.host = host;
        this.port = port;
        this.ioTimeoutMs = ioTimeoutMs;
    }

    static final class Packet {
        int cmd, arg0, arg1;
        byte[] data;
    }

    /** One service on a new connection (\"shell:CMD\", \"root:\"): its output until the daemon closes the stream or the
     *  connection, at most MAX_OUTPUT bytes; waitMs bounds the whole run. */
    public String run(String service, long waitMs) throws IOException {
        long end = System.currentTimeMillis() + waitMs;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), ioTimeoutMs);
            s.setSoTimeout(ioTimeoutMs);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            send(out, CNXN, VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.US_ASCII));
            Packet p = read(in);
            while (p.cmd != CNXN) {
                if (p.cmd == AUTH) throw new KeyNeeded();
                p = read(in);
            }
            final int local = 1;
            send(out, OPEN, local, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            while (true) {
                if (System.currentTimeMillis() > end) throw new SocketTimeoutException(service + ": no end in " + waitMs + " ms");
                try {
                    p = read(in);
                } catch (EOFException e) {
                    break;   // the daemon went away (root: restarts it): what it said is the answer
                }
                if (p.cmd == WRTE && p.arg1 == local) {
                    if (got.size() < MAX_OUTPUT) got.write(p.data, 0, Math.min(p.data.length, MAX_OUTPUT - got.size()));
                    send(out, OKAY, local, p.arg0, new byte[0]);
                } else if (p.cmd == CLSE && p.arg1 == local) {
                    if (p.arg0 != 0) send(out, CLSE, local, p.arg0, new byte[0]);
                    break;
                }
            }
            return new String(got.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** The uid the next shell of this daemon runs as, \"\" when it does not say. */
    public String uid() throws IOException {
        return run("shell:id -u", 15_000).trim();
    }

    /**
     * A daemon that runs as root, within waitMs: when its shell is not uid 0, \"root:\" (a userdebug firmware restarts adbd
     * as root; a user firmware answers that it cannot) and the restarted daemon asked again. false: no root this way.
     */
    public boolean ensureRoot(long waitMs, Host.LineSink log) throws IOException {
        if ("0".equals(uid())) return true;
        String said = run("root:", 15_000).trim();
        log.line("adb root: " + (said.isEmpty() ? "(no answer)" : said));
        long end = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < end) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            try {
                if ("0".equals(uid())) return true;
            } catch (KeyNeeded k) {
                throw k;
            } catch (IOException e) {
                // the daemon is restarting
            }
        }
        return false;
    }

    /** a shell command line that starts SCRIPT with sh, apart from this connection (it goes on when the stream ends) */
    public static String detached(String script) {
        if (!script.matches("[A-Za-z0-9._/-]{1,200}")) throw new IllegalArgumentException("script path " + script);
        return "shell:nohup /system/bin/sh " + script + " </dev/null >/dev/null 2>&1 &";
    }

    // ------------------------------------------------------------------------------------------- the wire
    static void send(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte x : data) sum += x & 0xff;
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd).put(data);
        out.write(b.array());
        out.flush();
    }

    static Packet read(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] h = new byte[24];
        d.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.cmd = b.getInt();
        p.arg0 = b.getInt();
        p.arg1 = b.getInt();
        int len = b.getInt();
        b.getInt();   // checksum: not checked (protocol 1.0.32 and later)
        int magic = b.getInt();
        if (magic != ~p.cmd || len < 0 || len > MAX_DATA) throw new IOException("adb: bad packet");
        p.data = new byte[len];
        d.readFully(p.data);
        return p;
    }
}
