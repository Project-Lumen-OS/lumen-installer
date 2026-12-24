// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer.test;

import org.lumen.installer.core.AdbShell;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A stock adbd on 127.0.0.1 for the host tests of core/AdbShell, speaking the adb wire protocol: CNXN (or AUTH when it
 * wants a key), one OPEN per connection, the output as WRTE (each acknowledged with OKAY), then CLSE. Services:
 * "shell:id -u" (0 when root, else 2000), "root:" (a userdebug daemon says so and goes away, the next connection is
 * root; with rootAllowed false it answers like a user firmware and stays), any other "shell:..." is only recorded.
 */
final class FakeAdbd implements AutoCloseable {
    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f, CLSE = 0x45534c43,
            WRTE = 0x45545257;
    final ServerSocket server;
    final List<String> services = Collections.synchronizedList(new ArrayList<>());
    volatile boolean root, rootAllowed = true, wantsKey;
    private final Thread thread;

    FakeAdbd() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        thread = new Thread(this::serve, "fake-adbd");
        thread.setDaemon(true);
        thread.start();
    }

    int port() { return server.getLocalPort(); }

    AdbShell client() { return new AdbShell("127.0.0.1", port(), 3000); }

    private void serve() {
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                one(s);
            } catch (IOException e) {
                // the client went away, or the server closed
            }
        }
    }

    private void one(Socket s) throws IOException {
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        int[] h = read(in);
        if (h[0] != CNXN) return;
        if (wantsKey) {
            send(out, AUTH, 1, 0, new byte[20]);
            read(in);   // whatever the client says, it gets no shell
            return;
        }
        send(out, CNXN, 0x01000001, 4096, "device::ro.product.name=fake;".getBytes(StandardCharsets.US_ASCII));
        int[] open = read(in);
        if (open[0] != OPEN) return;
        String service = new String(last, StandardCharsets.UTF_8).replace("\0", "");
        services.add(service);
        int local = open[1], remote = 7;
        send(out, OKAY, remote, local, new byte[0]);
        String answer = "";
        if (service.equals("shell:id -u")) answer = root ? "0\n" : "2000\n";
        else if (service.equals("root:")) answer = !rootAllowed ? "adbd cannot run as root in production builds\n"
                : root ? "adbd is already running as root\n" : "restarting adbd as root\n";
        if (!answer.isEmpty()) {
            send(out, WRTE, remote, local, answer.getBytes(StandardCharsets.UTF_8));
            read(in);   // its OKAY
        }
        if (service.equals("root:") && rootAllowed && !root) {
            root = true;
            return;     // the daemon restarts: the connection just ends
        }
        send(out, CLSE, remote, local, new byte[0]);
    }

    private byte[] last = new byte[0];

    private int[] read(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] h = new byte[24];
        d.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = b.getInt(), a0 = b.getInt(), a1 = b.getInt(), len = b.getInt();
        b.getInt();
        if (b.getInt() != ~cmd) throw new IOException("bad magic");
        last = new byte[len];
        d.readFully(last);
        return new int[] { cmd, a0, a1 };
    }

    private static void send(OutputStream out, int cmd, int a0, int a1, byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte x : data) sum += x & 0xff;
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(~cmd).put(data);
        out.write(b.array());
        out.flush();
    }

    @Override public void close() throws IOException { server.close(); }
}
