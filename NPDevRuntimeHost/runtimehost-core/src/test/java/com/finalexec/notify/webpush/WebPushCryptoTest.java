package com.finalexec.notify.webpush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Web push encryption against RFC 8291 Appendix A, and the VAPID keys and signature (RFC 8292). */
class WebPushCryptoTest {

    private static final long NOW = 1_700_000_000L;

    private static byte[] b(String base64Url) {
        return Base64.getUrlDecoder().decode(base64Url);
    }

    @Test
    void theRfc8291ExampleComesOutByteForByte() throws Exception {
        byte[] plaintext = b("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24");
        byte[] asPublic = b("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8");
        byte[] asPrivate = b("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw");
        byte[] uaPublic = b("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4");
        byte[] salt = b("DGv6ra1nlYgDCS1FRnbzlw");
        byte[] auth = b("BTBZMqHH6r4Tts7J_aSIgg");
        byte[] header = b("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmY"
                + "WAmS6TlzAC8wEqKK6PBru3jl7A8");
        byte[] ciphertext = b("8pfeW0KbunFT06SuDKoJH9Ql87S1QUrdirN6GcG7sFz1y1sqLgVi1VhjVkHsUoEsbI_0LpXMuGvnzQ");

        byte[] body = WebPushCrypto.encrypt(plaintext, uaPublic, auth, WebPushCrypto.privateKey(asPrivate), asPublic,
                salt);

        byte[] expected = Arrays.copyOf(header, header.length + ciphertext.length);
        System.arraycopy(ciphertext, 0, expected, header.length, ciphertext.length);
        assertArrayEquals(expected, body);
    }

    @Test
    void eachMessageHasItsOwnKeyAndSaltAndOnlyTheDeviceCanReadIt() throws Exception {
        PushTestDevice device = new PushTestDevice();
        byte[] message = "approval waiting".getBytes(StandardCharsets.UTF_8);

        byte[] first = WebPushCrypto.encrypt(message, device.publicKeyBytes(), device.authBytes());
        byte[] second = WebPushCrypto.encrypt(message, device.publicKeyBytes(), device.authBytes());

        assertEquals("approval waiting", device.open(first));
        assertEquals("approval waiting", device.open(second));
        assertNotEquals(Base64.getEncoder().encodeToString(first), Base64.getEncoder().encodeToString(second));
        assertThrows(Exception.class, () -> new PushTestDevice().open(first), "another device must not read it");
    }

    @Test
    void keysFromABrowserAreCheckedBeforeUse() throws Exception {
        PushTestDevice device = new PushTestDevice();
        byte[] offCurve = device.publicKeyBytes();
        offCurve[64] ^= 1;

        assertThrows(InvalidKeyException.class, () -> WebPushCrypto.publicKey(offCurve));
        assertThrows(InvalidKeyException.class, () -> WebPushCrypto.publicKey(new byte[65]));
        assertThrows(InvalidKeyException.class, () -> WebPushCrypto.publicKey(new byte[] {4, 1, 2}));
        assertThrows(InvalidKeyException.class,
                () -> WebPushCrypto.encrypt(new byte[1], device.publicKeyBytes(), new byte[15]));
        assertThrows(IllegalArgumentException.class, () -> WebPushCrypto.encrypt(
                new byte[WebPushCrypto.MAX_PLAINTEXT + 1], device.publicKeyBytes(), device.authBytes()));
        assertEquals(4096, WebPushCrypto.encrypt(new byte[WebPushCrypto.MAX_PLAINTEXT], device.publicKeyBytes(),
                device.authBytes()).length, "the largest message is still one a push service takes");
    }

    @Test
    void theAuthorizationHeaderIsSignedWithTheKeyItNames(@TempDir Path folder) throws Exception {
        VapidKeys keys = VapidKeys.load("", "", folder.resolve("secrets/vapid.properties"));

        String header = keys.authorization("https://push.example.net", "mailto:owner@example.com", NOW);

        assertTrue(header.startsWith("vapid t="), header);
        assertTrue(header.endsWith(", k=" + keys.publicKey()), header);
        String[] jwt = header.substring("vapid t=".length(), header.indexOf(',')).split("\\.");
        Signature verify = Signature.getInstance("SHA256withECDSAinP1363Format");
        verify.initVerify(WebPushCrypto.publicKey(b(keys.publicKey())));
        verify.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verify.verify(b(jwt[2])), "the signature must verify with the public key");
        JsonNode claims = new ObjectMapper().readTree(b(jwt[1]));
        assertEquals("https://push.example.net", claims.get("aud").asText());
        assertEquals("mailto:owner@example.com", claims.get("sub").asText());
        long life = claims.get("exp").asLong() - NOW;
        assertTrue(life > 0 && life <= 24 * 3600, "RFC 8292 allows at most a day: " + life);
    }

    @Test
    void thePairIsKeptAndAWrongOneIsRefusedInsteadOfReplaced(@TempDir Path folder) throws Exception {
        Path file = folder.resolve("vapid.properties");
        VapidKeys made = VapidKeys.load(null, null, file);
        String written = Files.readString(file);

        assertEquals(made.publicKey(), VapidKeys.load(null, null, file).publicKey(), "same pair after a restart");

        Path other = folder.resolve("other.properties");
        VapidKeys second = VapidKeys.load(null, null, other);
        String otherPrivate = Files.readAllLines(other).stream().filter(l -> l.startsWith("privateKey="))
                .findFirst().orElseThrow().substring("privateKey=".length());
        // Configured keys win over the file, and must belong together.
        assertEquals(second.publicKey(), VapidKeys.load(second.publicKey(), otherPrivate, file).publicKey());
        assertThrows(InvalidKeyException.class, () -> VapidKeys.load(made.publicKey(), otherPrivate, file));
        assertThrows(InvalidKeyException.class, () -> VapidKeys.load(made.publicKey(), "", file));

        Files.writeString(file, "publicKey=" + made.publicKey() + "\n");
        assertThrows(InvalidKeyException.class, () -> VapidKeys.load(null, null, file));
        assertEquals("publicKey=" + made.publicKey() + "\n", Files.readString(file), "never overwritten");
        assertNotEquals(written, Files.readString(file));
    }
}
