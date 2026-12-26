package com.finalexec.notify.webpush;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * The application's VAPID key pair (RFC 8292): the identity it shows a push service, and the key browsers bind their
 * subscription to. The private half never leaves this class: it is not served, logged or put in any message.
 *
 * <p>Order: the pair given by configuration (environment variables), else the key file, else a new pair written to the
 * key file. An unreadable or unmatched pair stops web push with an error instead of being replaced: new keys would
 * silently invalidate every subscription.</p>
 */
final class VapidKeys {

    private static final Logger LOG = Logger.getLogger(VapidKeys.class.getName());
    private static final String ALGORITHM = "SHA256withECDSAinP1363Format";
    private static final long LIFETIME_SECONDS = 12 * 3600L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ECPrivateKey privateKey;
    private final String publicText;
    private final String keyId;

    private VapidKeys(ECPrivateKey privateKey, byte[] publicKey) throws GeneralSecurityException {
        this.privateKey = privateKey;
        this.publicText = WebPushCrypto.base64Url(publicKey);
        this.keyId = WebPushCrypto.base64Url(MessageDigest.getInstance("SHA-256").digest(publicKey)).substring(0, 16);
    }

    /** The public key, base64url, as {@code PushManager.subscribe} takes it. */
    String publicKey() {
        return publicText;
    }

    /** Short fingerprint of the public key, stored with each subscription. */
    String keyId() {
        return keyId;
    }

    /** The {@code Authorization} header for one push service; {@code audience} is that service's origin. */
    String authorization(String audience, String contact, long nowSeconds) throws GeneralSecurityException {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", audience);
        claims.put("exp", nowSeconds + LIFETIME_SECONDS);
        if (contact != null && !contact.isBlank()) {
            claims.put("sub", contact);
        }
        String head = segment(Map.of("typ", "JWT", "alg", "ES256")) + "." + segment(claims);
        Signature signature = Signature.getInstance(ALGORITHM);
        signature.initSign(privateKey);
        signature.update(head.getBytes(StandardCharsets.US_ASCII));
        return "vapid t=" + head + "." + WebPushCrypto.base64Url(signature.sign()) + ", k=" + publicText;
    }

    static VapidKeys of(String publicText, String privateText) throws GeneralSecurityException {
        byte[] publicBytes;
        byte[] privateBytes;
        try {
            publicBytes = WebPushCrypto.fromBase64Url(publicText.trim());
            privateBytes = WebPushCrypto.fromBase64Url(privateText.trim());
        } catch (IllegalArgumentException notBase64) {
            throw new InvalidKeyException("the VAPID keys must be base64url text");
        }
        ECPublicKey publicKey = WebPushCrypto.publicKey(publicBytes);
        ECPrivateKey privateKey = WebPushCrypto.privateKey(privateBytes);
        // A pair that does not belong together is refused by every push service, invisibly to the person.
        byte[] probe = "npdev".getBytes(StandardCharsets.US_ASCII);
        Signature sign = Signature.getInstance(ALGORITHM);
        sign.initSign(privateKey);
        sign.update(probe);
        Signature verify = Signature.getInstance(ALGORITHM);
        verify.initVerify(publicKey);
        verify.update(probe);
        if (!verify.verify(sign.sign())) {
            throw new InvalidKeyException("the VAPID public and private keys do not belong together");
        }
        return new VapidKeys(privateKey, publicBytes);
    }

    static VapidKeys load(String configuredPublic, String configuredPrivate, Path keyFile)
            throws IOException, GeneralSecurityException {
        boolean hasPublic = configuredPublic != null && !configuredPublic.isBlank();
        boolean hasPrivate = configuredPrivate != null && !configuredPrivate.isBlank();
        if (hasPublic || hasPrivate) {
            if (!hasPublic || !hasPrivate) {
                throw new InvalidKeyException("set BOTH NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY and "
                        + "NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY, or neither");
            }
            return of(configuredPublic, configuredPrivate);
        }
        if (!Files.exists(keyFile)) {
            create(keyFile);
        }
        Properties stored = new Properties();
        try (var reader = Files.newBufferedReader(keyFile, StandardCharsets.UTF_8)) {
            stored.load(reader);
        }
        String publicText = stored.getProperty("publicKey");
        String privateText = stored.getProperty("privateKey");
        if (publicText == null || privateText == null) {
            throw new InvalidKeyException("no publicKey/privateKey in " + keyFile.toAbsolutePath()
                    + " (delete it to make a new pair; every device then has to subscribe again)");
        }
        return of(publicText, privateText);
    }

    /** Written beside the target and moved into place, so two starting instances agree on one pair. */
    private static void create(Path keyFile) throws IOException, GeneralSecurityException {
        KeyPair pair = WebPushCrypto.generateKeyPair();
        String content = "# NPDev web push (VAPID) keys. Secret: do not share or commit.\n"
                + "publicKey=" + WebPushCrypto.base64Url(WebPushCrypto.encode((ECPublicKey) pair.getPublic())) + "\n"
                + "privateKey=" + WebPushCrypto.base64Url(WebPushCrypto.encode((ECPrivateKey) pair.getPrivate())) + "\n";
        Path folder = keyFile.toAbsolutePath().getParent();
        Files.createDirectories(folder);
        Path draft = Files.createTempFile(folder, "vapid", ".tmp"); // owner-only on a POSIX file system
        try {
            Files.writeString(draft, content, StandardCharsets.UTF_8);
            Files.move(draft, keyFile.toAbsolutePath());
            LOG.warning("web push: made a new key pair in " + keyFile.toAbsolutePath()
                    + ". Keep that file: without it every device has to subscribe again. A host that loses its disk "
                    + "needs NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY and NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY instead.");
        } catch (FileAlreadyExistsException another) {
            LOG.fine("web push: the key file was made by another instance");
        } finally {
            Files.deleteIfExists(draft);
        }
    }

    private static String segment(Map<String, ?> part) {
        try {
            return WebPushCrypto.base64Url(JSON.writeValueAsBytes(part));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
