// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.privacy;

import java.util.Locale;

/**
 * The one value of a projector's serial that ever leaves the projector: the "unit", 16 bits of a slow hash.
 *
 * <p>Why not the serial or a plain hash of it (docs/privacy/UNIT_ID.md): the projectors' serials are 12 characters of A-Z0-9
 * with fixed letters and a structured issue, so the candidates of one model are far fewer than the format allows;
 * SHA-256 of a candidate costs nanoseconds on a GPU, and a plain hash (salted with a public salt or not) is turned back
 * into the serial by trying them all. Two layers stop that:
 * <ol>
 * <li>scrypt (RFC 7914, N = 2^15, r = 8, p = 1: 32 MiB, 66 ms on one desktop core and longer on a projector, run
 *     once and kept by the caller) makes every guess cost memory and time instead of nanoseconds;</li>
 * <li>only 16 bits of the result are sent: 65,536 buckets per model, so a bucket stands for thousands of possible
 *     serials of the model and even a finished enumeration names no single projector. Counting needs no more: with a
 *     few hundred projectors per model two of them share a bucket rarely (about n^2 / 2^17 pairs: 0.2 for 160 units of
 *     a model, 30 for 2,000), and the server keys every count by model and unit.</li>
 * </ol>
 * The server stores only its own keyed hash of model and unit (tools/stats/server/lumen_stats.py), never this value.
 */
public final class UnitId {
    private UnitId() {}

    public static final String SALT = "LUMEN-UNIT-V1";
    public static final int N = 1 << 15, R = 8, P = 1;
    /** bits of the scrypt result that are sent: 4 hex digits */
    public static final int BITS = 16;

    /**
     * The unit of a serial: 4 lower-case hex digits, "" when the projector reports no real serial (empty, "unknown",
     * the generic 0123456789ABCDEF of development boards). Costs one scrypt run: call it off the main thread, once.
     */
    public static String of(String serial) {
        String s = normal(serial);
        if (s.isEmpty()) return "";
        byte[] d = Scrypt.derive(s, SALT, N, R, P, 32);
        return hex(d, BITS / 8);
    }

    /** The serial as it is hashed: trimmed, upper case; "" for none. */
    public static String normal(String serial) {
        String s = serial == null ? "" : serial.trim().toUpperCase(Locale.ROOT);
        if (s.equals("UNKNOWN") || s.equals("0123456789ABCDEF") || s.chars().distinct().count() < 3) return "";
        return s;
    }

    /** Is this a unit value as of() makes it (the shape a receiver accepts). */
    public static boolean valid(String unit) {
        return unit != null && unit.matches("[0-9a-f]{" + (BITS / 4) + "}");
    }

    static String hex(byte[] b, int bytes) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < bytes; i++) s.append(String.format(Locale.ROOT, "%02x", b[i] & 0xff));
        return s.toString();
    }
}
