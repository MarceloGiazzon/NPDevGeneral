package org.teavm.classlib.java.security;

import java.io.ByteArrayOutputStream;

/**
 * SHA-256 (FIPS 180-4) for the converted validator. The converter's Java library has no {@code java.security.MessageDigest};
 * a class with this package and the {@code T} prefix is what it uses in that place, so the dsl code stays untouched.
 */
public class TMessageDigest {
    private static final int[] K = {
            0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
            0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
            0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
            0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};
    private static final int[] H = {
            0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};

    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    public static TMessageDigest getInstance(String algorithm) throws TNoSuchAlgorithmException {
        if (!"SHA-256".equalsIgnoreCase(algorithm)) {
            throw new TNoSuchAlgorithmException(algorithm + " MessageDigest not available");
        }
        return new TMessageDigest();
    }

    public void update(byte input) {
        pending.write(input);
    }

    public void update(byte[] input) {
        pending.write(input, 0, input.length);
    }

    public byte[] digest(byte[] input) {
        update(input);
        return digest();
    }

    public byte[] digest() {
        byte[] message = pending.toByteArray();
        pending.reset();
        int padded = ((message.length + 8) / 64 + 1) * 64;
        byte[] b = new byte[padded];
        System.arraycopy(message, 0, b, 0, message.length);
        b[message.length] = (byte) 0x80;
        long bits = (long) message.length * 8;
        for (int i = 0; i < 8; i++) {
            b[padded - 1 - i] = (byte) (bits >>> (8 * i));
        }
        int[] h = H.clone();
        int[] w = new int[64];
        for (int o = 0; o < padded; o += 64) {
            block(b, o, h, w);
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) {
            out[i] = (byte) (h[i / 4] >>> (24 - 8 * (i % 4)));
        }
        return out;
    }

    private static void block(byte[] b, int o, int[] h, int[] w) {
        for (int i = 0; i < 16; i++) {
            int p = o + 4 * i;
            w[i] = (b[p] & 255) << 24 | (b[p + 1] & 255) << 16 | (b[p + 2] & 255) << 8 | (b[p + 3] & 255);
        }
        for (int i = 16; i < 64; i++) {
            int x = w[i - 15];
            int y = w[i - 2];
            w[i] = w[i - 16] + (rotate(x, 7) ^ rotate(x, 18) ^ x >>> 3) + w[i - 7] + (rotate(y, 17) ^ rotate(y, 19) ^ y >>> 10);
        }
        int[] a = h.clone();
        for (int i = 0; i < 64; i++) {
            int t1 = a[7] + (rotate(a[4], 6) ^ rotate(a[4], 11) ^ rotate(a[4], 25)) + (a[4] & a[5] ^ ~a[4] & a[6]) + K[i] + w[i];
            int t2 = (rotate(a[0], 2) ^ rotate(a[0], 13) ^ rotate(a[0], 22)) + (a[0] & a[1] ^ a[0] & a[2] ^ a[1] & a[2]);
            System.arraycopy(a, 0, a, 1, 7);
            a[4] += t1;
            a[0] = t1 + t2;
        }
        for (int i = 0; i < 8; i++) {
            h[i] += a[i];
        }
    }

    private static int rotate(int x, int n) {
        return x >>> n | x << (32 - n);
    }
}
