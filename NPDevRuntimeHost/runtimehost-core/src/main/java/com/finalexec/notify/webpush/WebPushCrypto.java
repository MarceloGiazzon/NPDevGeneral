package com.finalexec.notify.webpush;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Web Push message encryption (RFC 8291) over the {@code aes128gcm} content coding (RFC 8188), with the JDK's own
 * ECDH P-256, HMAC-SHA-256 (the two HKDF steps) and AES-128-GCM. One record per message. Proven against the RFC 8291
 * Appendix A test vector ({@code WebPushCryptoTest}).
 */
final class WebPushCrypto {

    static final int PUBLIC_KEY_BYTES = 65;
    static final int PRIVATE_KEY_BYTES = 32;
    static final int AUTH_BYTES = 16;
    static final int SALT_BYTES = 16;
    private static final int RECORD_SIZE = 4096;
    private static final int HEADER_BYTES = SALT_BYTES + 4 + 1 + PUBLIC_KEY_BYTES;
    /** Push services take a body of at most 4096 bytes: header, one delimiter byte and a 16 byte tag come out of it. */
    static final int MAX_PLAINTEXT = 4096 - HEADER_BYTES - 1 - 16;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ECParameterSpec P256 = p256();

    private WebPushCrypto() {
    }

    /** A fresh ephemeral key and salt for each message, as the RFC requires. */
    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret) throws GeneralSecurityException {
        KeyPair ephemeral = generateKeyPair();
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return encrypt(plaintext, uaPublic, authSecret, ephemeral.getPrivate(),
                encode((ECPublicKey) ephemeral.getPublic()), salt);
    }

    /** The whole request body: header ({@code salt, record size, key id length, as_public}) plus the sealed record. */
    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret, PrivateKey asPrivate, byte[] asPublic,
                          byte[] salt) throws GeneralSecurityException {
        if (plaintext.length > MAX_PLAINTEXT) {
            throw new IllegalArgumentException("push payload too large: " + plaintext.length + " bytes");
        }
        if (authSecret == null || authSecret.length != AUTH_BYTES) {
            throw new InvalidKeyException("the auth secret must be " + AUTH_BYTES + " bytes");
        }
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(asPrivate);
        agreement.doPhase(publicKey(uaPublic), true);
        byte[] ecdhSecret = agreement.generateSecret();

        byte[] prkKey = hmac(authSecret, ecdhSecret);
        byte[] ikm = hmac(prkKey, concat(ascii("WebPush: info"), new byte[] {0}, uaPublic, asPublic, new byte[] {1}));
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, concat(ascii("Content-Encoding: aes128gcm"), new byte[] {0, 1})), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, concat(ascii("Content-Encoding: nonce"), new byte[] {0, 1})), 12);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] record = Arrays.copyOf(plaintext, plaintext.length + 1);
        record[plaintext.length] = 2; // the delimiter of the last (here: only) record
        byte[] sealed = cipher.doFinal(record);

        return ByteBuffer.allocate(HEADER_BYTES + sealed.length)
                .put(salt).putInt(RECORD_SIZE).put((byte) asPublic.length).put(asPublic).put(sealed).array();
    }

    static KeyPair generateKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return generator.generateKeyPair();
    }

    /** An uncompressed P-256 point, checked to be ON the curve: the browser supplies it, so it is not trusted. */
    static ECPublicKey publicKey(byte[] point) throws GeneralSecurityException {
        if (point == null || point.length != PUBLIC_KEY_BYTES || point[0] != 4) {
            throw new InvalidKeyException("not an uncompressed P-256 public key");
        }
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(point, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(point, 33, 65));
        BigInteger p = ((ECFieldFp) P256.getCurve().getField()).getP();
        BigInteger left = y.multiply(y).mod(p);
        BigInteger right = x.pow(3).add(P256.getCurve().getA().multiply(x)).add(P256.getCurve().getB()).mod(p);
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0 || !left.equals(right)) {
            throw new InvalidKeyException("the public key is not a point on P-256");
        }
        return (ECPublicKey) KeyFactory.getInstance("EC")
                .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), P256));
    }

    static ECPrivateKey privateKey(byte[] scalar) throws GeneralSecurityException {
        if (scalar == null || scalar.length != PRIVATE_KEY_BYTES) {
            throw new InvalidKeyException("a P-256 private key is " + PRIVATE_KEY_BYTES + " bytes");
        }
        BigInteger s = new BigInteger(1, scalar);
        if (s.signum() == 0 || s.compareTo(P256.getOrder()) >= 0) {
            throw new InvalidKeyException("the private key is out of range");
        }
        return (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(s, P256));
    }

    static byte[] encode(ECPublicKey key) {
        byte[] out = new byte[PUBLIC_KEY_BYTES];
        out[0] = 4;
        fixed(key.getW().getAffineX(), out, 1);
        fixed(key.getW().getAffineY(), out, 33);
        return out;
    }

    static byte[] encode(ECPrivateKey key) {
        byte[] out = new byte[PRIVATE_KEY_BYTES];
        fixed(key.getS(), out, 0);
        return out;
    }

    static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** base64url with or without padding; throws IllegalArgumentException on anything else. */
    static byte[] fromBase64Url(String text) {
        return Base64.getUrlDecoder().decode(text);
    }

    static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static void fixed(BigInteger value, byte[] out, int offset) {
        byte[] bytes = value.toByteArray();
        int from = Math.max(0, bytes.length - 32);
        int length = bytes.length - from;
        System.arraycopy(bytes, from, out, offset + 32 - length, length);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        ByteBuffer out = ByteBuffer.allocate(length);
        for (byte[] part : parts) {
            out.put(part);
        }
        return out.array();
    }

    private static ECParameterSpec p256() {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            return parameters.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this Java runtime has no P-256", e);
        }
    }
}
