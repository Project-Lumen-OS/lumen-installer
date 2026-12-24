// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.installer;

import java.io.IOException;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.lumen.contrib.Reply;
import org.lumen.contrib.Transport;

/** The calls of the Sparks card (lumen-contrib Contrib: pair, earn, mine) behind the switch "No contact with Lumen
 *  servers" (Engine.noContact), asked again before every call: while it is on no call leaves the app (an IOException,
 *  which Contrib takes as offline). Plain Java, so the host tests run it against a local receiver (LiTests "no
 *  contact"). */
public final class NoContactTransport implements Transport {
    private final Transport net;
    private final BooleanSupplier noContact;

    public NoContactTransport(Transport net, BooleanSupplier noContact) {
        this.net = net;
        this.noContact = noContact;
    }

    @Override public Reply get(String url) throws IOException {
        cut(url);
        return net.get(url);
    }

    @Override public Reply post(String url, byte[] body, Map<String, String> headers) throws IOException {
        cut(url);
        return net.post(url, body, headers);
    }

    private void cut(String url) throws IOException {
        if (noContact.getAsBoolean()) throw new IOException("no contact with Lumen servers: " + url);
    }
}
