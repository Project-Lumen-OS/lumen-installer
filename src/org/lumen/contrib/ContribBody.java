// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.contrib;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/** The exact text a unit signs for one contribution event (context line, then one key=value per line in a fixed order).
 *  Nothing of the serial leaves the unit: the projector's key on the base (sh) is SHA-256 of "LUMEN-SPARK-V1|" + the
 *  sender's random report install id (idHash); the report server makes the same key from the dump's X-Lumen-Install
 *  (tools/stats/server/report_check.py spark_hash). */
public final class ContribBody {
    public static final String CONTEXT = "LUMEN-CONTRIB-V1";
    static final Pattern MODEL = Pattern.compile("[A-Z][0-9]{4}");
    static final Pattern VERSION = Pattern.compile("[0-9A-Za-z._-]{1,32}");
    static final Pattern REF = Pattern.compile("[0-9A-Za-z._-]{0,40}");
    static final Pattern NONCE = Pattern.compile("[0-9a-f]{16,32}");

    private ContribBody() {}

    /** The base's key of a sender: SHA-256 of "LUMEN-SPARK-V1|" + its random report install id (never the serial). */
    public static String idHash(String installId) {
        if (installId == null || installId.trim().isEmpty()) throw new IllegalArgumentException("no install id");
        return Hex.of(sha256(("LUMEN-SPARK-V1|" + installId.trim()).getBytes(StandardCharsets.UTF_8)));
    }

    public static byte[] build(Kind kind, String model, String version, String idHash, String ref, long time, String nonce) {
        require(MODEL, model, "model");
        require(VERSION, version, "version");
        require(REF, ref, "ref");
        require(NONCE, nonce, "nonce");
        if (idHash == null || !idHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("id hash");
        if (time < 0) throw new IllegalArgumentException("time");
        String s = CONTEXT + "\nkind=" + kind.wire + "\nmodel=" + model + "\nfw=" + version + "\nsh=" + idHash
                + "\nref=" + ref + "\nt=" + time + "\nn=" + nonce + "\n";
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static void require(Pattern p, String v, String what) {
        if (v == null || !p.matcher(v).matches()) throw new IllegalArgumentException(what);
    }

    static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
