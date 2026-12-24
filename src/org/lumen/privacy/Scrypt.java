// SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
package org.lumen.privacy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * scrypt (RFC 7914) in plain Java: PBKDF2-HMAC-SHA256 with one round around the memory-hard ROMix of Salsa20/8.
 * Android has no scrypt API and the stock side of Lumen OS Live runs on old stock systems, so this is the one copy
 * every Lumen client uses (UnitId). The server derives the same value with Python's hashlib.scrypt
 * (tools/stats/server/lumen_stats.py unit_of); both are pinned to the RFC 7914 test vectors and to UnitId's own vector.
 */
public final class Scrypt {
    private Scrypt() {}

    /** scrypt(P, S, N, r, p, dkLen); N a power of two above 1, r and p at least 1. */
    public static byte[] derive(byte[] pass, byte[] salt, int n, int r, int p, int dkLen) {
        if (n < 2 || (n & (n - 1)) != 0) throw new IllegalArgumentException("N must be a power of 2 above 1");
        if (r < 1 || p < 1 || dkLen < 1) throw new IllegalArgumentException("r, p and dkLen must be positive");
        int block = 128 * r;
        byte[] b = pbkdf2(pass, salt, p * block);
        int[] v = new int[32 * r * n];
        int[] x = new int[32 * r];
        int[] y = new int[32 * r];
        int[] t = new int[16];
        for (int i = 0; i < p; i++) smix(b, i * block, r, n, v, x, y, t);
        return pbkdf2(pass, b, dkLen);
    }

    /** UTF-8 convenience for text inputs. */
    public static byte[] derive(String pass, String salt, int n, int r, int p, int dkLen) {
        return derive(pass.getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.UTF_8), n, r, p, dkLen);
    }

    /** ROMix of one 128*r byte block of b at off, in place. */
    static void smix(byte[] b, int off, int r, int n, int[] v, int[] x, int[] y, int[] t) {
        int words = 32 * r;
        for (int k = 0; k < words; k++) x[k] = le32(b, off + 4 * k);
        for (int i = 0; i < n; i++) {
            System.arraycopy(x, 0, v, i * words, words);
            blockMix(x, y, r, t);
            System.arraycopy(y, 0, x, 0, words);
        }
        for (int i = 0; i < n; i++) {
            int j = x[(2 * r - 1) * 16] & (n - 1);
            for (int k = 0; k < words; k++) x[k] ^= v[j * words + k];
            blockMix(x, y, r, t);
            System.arraycopy(y, 0, x, 0, words);
        }
        for (int k = 0; k < words; k++) put32(b, off + 4 * k, x[k]);
    }

    /** BlockMix_salsa20/8: y gets the even results first, then the odd ones (RFC 7914 section 4). */
    static void blockMix(int[] b, int[] y, int r, int[] t) {
        System.arraycopy(b, (2 * r - 1) * 16, t, 0, 16);
        for (int i = 0; i < 2 * r; i++) {
            for (int k = 0; k < 16; k++) t[k] ^= b[i * 16 + k];
            salsa8(t);
            System.arraycopy(t, 0, y, ((i & 1) == 0 ? i / 2 : r + i / 2) * 16, 16);
        }
    }

    /** The Salsa20/8 core over 16 words, in place (RFC 7914 section 3). */
    static void salsa8(int[] b) {
        int x0 = b[0], x1 = b[1], x2 = b[2], x3 = b[3], x4 = b[4], x5 = b[5], x6 = b[6], x7 = b[7];
        int x8 = b[8], x9 = b[9], x10 = b[10], x11 = b[11], x12 = b[12], x13 = b[13], x14 = b[14], x15 = b[15];
        for (int i = 0; i < 8; i += 2) {
            x4 ^= rotl(x0 + x12, 7); x8 ^= rotl(x4 + x0, 9); x12 ^= rotl(x8 + x4, 13); x0 ^= rotl(x12 + x8, 18);
            x9 ^= rotl(x5 + x1, 7); x13 ^= rotl(x9 + x5, 9); x1 ^= rotl(x13 + x9, 13); x5 ^= rotl(x1 + x13, 18);
            x14 ^= rotl(x10 + x6, 7); x2 ^= rotl(x14 + x10, 9); x6 ^= rotl(x2 + x14, 13); x10 ^= rotl(x6 + x2, 18);
            x3 ^= rotl(x15 + x11, 7); x7 ^= rotl(x3 + x15, 9); x11 ^= rotl(x7 + x3, 13); x15 ^= rotl(x11 + x7, 18);
            x1 ^= rotl(x0 + x3, 7); x2 ^= rotl(x1 + x0, 9); x3 ^= rotl(x2 + x1, 13); x0 ^= rotl(x3 + x2, 18);
            x6 ^= rotl(x5 + x4, 7); x7 ^= rotl(x6 + x5, 9); x4 ^= rotl(x7 + x6, 13); x5 ^= rotl(x4 + x7, 18);
            x11 ^= rotl(x10 + x9, 7); x8 ^= rotl(x11 + x10, 9); x9 ^= rotl(x8 + x11, 13); x10 ^= rotl(x9 + x8, 18);
            x12 ^= rotl(x15 + x14, 7); x13 ^= rotl(x12 + x15, 9); x14 ^= rotl(x13 + x12, 13); x15 ^= rotl(x14 + x13, 18);
        }
        b[0] += x0; b[1] += x1; b[2] += x2; b[3] += x3; b[4] += x4; b[5] += x5; b[6] += x6; b[7] += x7;
        b[8] += x8; b[9] += x9; b[10] += x10; b[11] += x11; b[12] += x12; b[13] += x13; b[14] += x14; b[15] += x15;
    }

    static int rotl(int v, int n) { return (v << n) | (v >>> (32 - n)); }

    static int le32(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
    }

    static void put32(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >>> 8); b[o + 2] = (byte) (v >>> 16); b[o + 3] = (byte) (v >>> 24);
    }

    /** PBKDF2-HMAC-SHA256 with one iteration, the only count scrypt uses. */
    static byte[] pbkdf2(byte[] pass, byte[] salt, int len) {
        byte[] out = new byte[len];
        byte[] msg = Arrays.copyOf(salt, salt.length + 4);
        for (int i = 1, pos = 0; pos < len; i++, pos += 32) {
            msg[salt.length] = (byte) (i >>> 24); msg[salt.length + 1] = (byte) (i >>> 16);
            msg[salt.length + 2] = (byte) (i >>> 8); msg[salt.length + 3] = (byte) i;
            byte[] u = hmac(pass, msg);
            System.arraycopy(u, 0, out, pos, Math.min(32, len - pos));
        }
        return out;
    }

    /** HMAC-SHA256 (RFC 2104) over MessageDigest: also takes the empty key that javax.crypto refuses. */
    static byte[] hmac(byte[] key, byte[] msg) {
        MessageDigest d = sha256();
        byte[] k = key.length > 64 ? d.digest(key) : key;
        byte[] ipad = new byte[64], opad = new byte[64];
        for (int i = 0; i < 64; i++) {
            byte kb = i < k.length ? k[i] : 0;
            ipad[i] = (byte) (kb ^ 0x36);
            opad[i] = (byte) (kb ^ 0x5c);
        }
        d.reset();
        d.update(ipad);
        byte[] inner = d.digest(msg);
        d.update(opad);
        return d.digest(inner);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
