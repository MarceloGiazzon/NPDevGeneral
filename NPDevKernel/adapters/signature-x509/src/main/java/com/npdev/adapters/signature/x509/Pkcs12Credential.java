package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.ports.SignatureDocuments;
import com.npdev.kernel.ports.SignatureException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The signing credential: one private key and its certificate chain, read from a PKCS#12 file (REG-384). Loaded on first
 * use and again whenever the file (or the password file) changes, so renewing the certificate needs no restart. A
 * credential that cannot be used is {@code SIGNATURE_KEY_UNAVAILABLE}, never a guess: no file, no password, a wrong
 * password, a file that is not PKCS#12, or a file holding more than one key.
 */
final class Pkcs12Credential {

    /** What a successful load returns. {@code chain} starts with {@code certificate}. */
    record Loaded(PrivateKey privateKey, X509Certificate certificate, List<X509Certificate> chain, String keyId) {
    }

    private final X509Settings settings;
    private Loaded cached;
    private String cachedStamp;

    Pkcs12Credential(X509Settings settings) {
        this.settings = settings;
    }

    /** True when a certificate file is present at the configured place (it may still be unusable). */
    boolean configured() {
        return Files.isRegularFile(settings.pkcs12File());
    }

    synchronized Loaded load() {
        String stamp = stamp();
        if (cached != null && stamp.equals(cachedStamp)) {
            return cached;
        }
        Loaded loaded = read();
        cached = loaded;
        cachedStamp = stamp;
        return loaded;
    }

    private String stamp() {
        try {
            String text = Files.getLastModifiedTime(settings.pkcs12File()).toMillis() + ":" + Files.size(settings.pkcs12File());
            if (settings.passwordFile() != null && Files.isRegularFile(settings.passwordFile())) {
                text += "/" + Files.getLastModifiedTime(settings.passwordFile()).toMillis();
            }
            return text + "/" + (blank(settings.environmentPassword()) ? "file" : "env");
        } catch (IOException e) {
            throw unavailable("the certificate file does not exist or cannot be read", e);
        }
    }

    private Loaded read() {
        char[] password = password();
        try (InputStream in = Files.newInputStream(settings.pkcs12File())) {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(in, password);
            String alias = onlyKeyAlias(store);
            Key key = store.getKey(alias, password);
            Certificate[] raw = store.getCertificateChain(alias);
            if (!(key instanceof PrivateKey privateKey) || raw == null || raw.length == 0) {
                throw unavailable("the certificate file holds no private key with a certificate chain", null);
            }
            List<X509Certificate> chain = new ArrayList<>();
            for (Certificate certificate : raw) {
                if (!(certificate instanceof X509Certificate x509)) {
                    throw unavailable("the certificate file holds a chain that is not X.509", null);
                }
                chain.add(x509);
            }
            X509Certificate leaf = chain.get(0);
            return new Loaded(privateKey, leaf, Collections.unmodifiableList(chain), keyIdOf(leaf));
        } catch (IOException e) {
            if (e.getCause() instanceof UnrecoverableKeyException) {
                throw unavailable("the certificate password is wrong", e);
            }
            throw unavailable("the certificate file cannot be read as PKCS#12", e);
        } catch (GeneralSecurityException e) {
            throw unavailable("the certificate file cannot be opened", e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static String onlyKeyAlias(KeyStore store) throws GeneralSecurityException {
        String found = null;
        for (String alias : Collections.list(store.aliases())) {
            if (store.isKeyEntry(alias)) {
                if (found != null) {
                    throw unavailable("the certificate file holds more than one private key; keep exactly one", null);
                }
                found = alias;
            }
        }
        if (found == null) {
            throw unavailable("the certificate file holds no private key", null);
        }
        return found;
    }

    /** The environment variable wins; else the password file; a blank password is never accepted. */
    private char[] password() {
        String fromEnvironment = settings.environmentPassword();
        if (!blank(fromEnvironment)) {
            return fromEnvironment.toCharArray();
        }
        Path file = settings.passwordFile();
        if (file == null || !Files.isRegularFile(file)) {
            throw unavailable("no certificate password: set " + X509Settings.PASSWORD_ENVIRONMENT_VARIABLE
                    + " or provide the password file", null);
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int end = text.length();
            while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
                end--;
            }
            String password = text.substring(0, end);
            if (password.isBlank()) {
                throw unavailable("the certificate password file is empty", null);
            }
            return password.toCharArray();
        } catch (IOException e) {
            throw unavailable("the certificate password file cannot be read", e);
        }
    }

    /** The first 16 hex characters of the certificate's SHA-256 fingerprint: the {@code keyId} of every signature it makes. */
    static String keyIdOf(X509Certificate certificate) {
        try {
            return SignatureDocuments.sha256Hex(certificate.getEncoded()).substring(0, 16);
        } catch (GeneralSecurityException e) {
            throw unavailable("the certificate cannot be encoded", e);
        }
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    static SignatureException unavailable(String message, Exception cause) {
        SignatureException e = new SignatureException("SIGNATURE_KEY_UNAVAILABLE", message, CapabilityErrorKind.PERMANENT);
        if (cause != null) {
            e.initCause(cause);
        }
        return e;
    }
}
