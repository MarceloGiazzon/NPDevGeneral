package com.finalexec.notify.webpush;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * The browser's side, for tests: its subscription keys and the RFC 8291 DECRYPTION, written separately from the code
 * under test (only the point encoding is shared).
 */
final class PushTestDevice {

    private final KeyPair keys;
    private final byte[] publicKey;
    private final byte[] auth = new byte[16];

    PushTestDevice() throws GeneralSecurityException {
        keys = WebPushCrypto.generateKeyPair();
        publicKey = WebPushCrypto.encode((ECPublicKey) keys.getPublic());
        new SecureRandom().nextBytes(auth);
    }

    byte[] publicKeyBytes() {
        return publicKey.clone();
    }

    byte[] authBytes() {
        return auth.clone();
    }

    String p256dh() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(publicKey);
    }

    String auth() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(auth);
    }

    String open(byte[] body) throws Exception {
        byte[] salt = Arrays.copyOfRange(body, 0, 16);
        int keyLength = body[20] & 0xff;
        byte[] sender = Arrays.copyOfRange(body, 21, 21 + keyLength);
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(keys.getPrivate());
        agreement.doPhase(WebPushCrypto.publicKey(sender), true);

        byte[] prkKey = hmac(auth, agreement.generateSecret());
        byte[] ikm = hmac(prkKey, join(text("WebPush: info\0"), publicKey, sender, new byte[] {1}));
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, text("Content-Encoding: aes128gcm\0\1")), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, text("Content-Encoding: nonce\0\1")), 12);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] record = cipher.doFinal(body, 21 + keyLength, body.length - 21 - keyLength);
        if (record[record.length - 1] != 2) {
            throw new IllegalStateException("not a final record");
        }
        return new String(record, 0, record.length - 1, StandardCharsets.UTF_8);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
