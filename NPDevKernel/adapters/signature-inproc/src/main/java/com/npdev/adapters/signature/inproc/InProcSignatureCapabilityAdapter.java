package com.npdev.adapters.signature.inproc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;
import com.npdev.kernel.ports.SignatureCapability;
import com.npdev.kernel.ports.SignatureDocuments;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignaturePayload;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The built-in {@code signature} capability's dev/test adapter (REG-383): signs and verifies documents with
 * an Ed25519 key that lives in the app's own key directory (default {@code <app>/secrets/signature}, one
 * of the three directories regeneration never deletes). No external provider is needed.
 *
 * <ul>
 *   <li>{@code sign(document, signer?)} returns the detached signature map ({@link SignedDocument#toMap()});</li>
 *   <li>{@code verify(document, signature)} returns the verdict map ({@link SignatureVerdict#toMap()}):
 *       a changed document or an altered signature is {@code valid:false} with a reason, never an error.</li>
 * </ul>
 *
 * Keys: nothing is created until the first {@code sign}; then, if BOTH key files are absent, a pair is
 * generated; one file present without the other, or a file that cannot be read, is
 * {@code SIGNATURE_KEY_UNAVAILABLE} (a half-deleted pair is never silently replaced). Rotation: move the
 * old public key to {@code retired/<keyId>.pub.pem}; {@code verify} still honours it, {@code sign} uses the
 * current key. The actor and tenant come from the authenticated flow state, never from the call's arguments.
 *
 * <p>What this proves: the key holder (this app) signed exactly this content for this signer label at the
 * app clock's time. It carries no certificate and its time is the app clock's, not a trusted time; it says nothing about
 * legal standing. Other adapters (for example {@code signature-x509}, with a certificate) implement the same {@link SignatureCapability} port.</p>
 */
public final class InProcSignatureCapabilityAdapter implements CapabilityAdapter, SignatureCapability {

    static final String PRIVATE_KEY_FILE = "signing-key.pem";
    static final String PUBLIC_KEY_FILE = "signing-key.pub.pem";
    static final String RETIRED_DIR = "retired";
    private static final Pattern KEY_ID = Pattern.compile("[0-9a-f]{16}");
    private static final String DEFAULT_TENANT = "default";
    private static final Logger LOG = Logger.getLogger(InProcSignatureCapabilityAdapter.class.getName());

    private record Keys(PrivateKey privateKey, PublicKey publicKey, String keyId) {
    }

    private final Path keyDir;
    private final Clock clock;
    private Keys keys;

    public InProcSignatureCapabilityAdapter(Path keyDir) {
        this(keyDir, Clock.systemUTC());
    }

    public InProcSignatureCapabilityAdapter(Path keyDir, Clock clock) {
        this.keyDir = keyDir;
        this.clock = clock;
    }

    @Override
    public String adapterId() {
        return "signature-inproc";
    }

    @Override
    public String capability() {
        return "signature";
    }

    @Override
    public String capabilityType() {
        return "SignatureCapability";
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        try {
            switch (String.valueOf(call.operation())) {
                case "sign": {
                    SignaturePayload.SignArgs args = SignaturePayload.parseSign(call.args());
                    SignedDocument signed = sign(new SignatureRequest(
                            args.document(), args.signer(), actorOf(contextState), tenantOf(contextState)));
                    return CapabilityResult.success(signed.toMap());
                }
                case "verify": {
                    SignaturePayload.VerifyArgs args = SignaturePayload.parseVerify(call.args());
                    return CapabilityResult.success(verify(args.document(), args.signature(), tenantOf(contextState)).toMap());
                }
                default:
                    return CapabilityResult.failure(
                            "SIGNATURE_OPERATION_UNSUPPORTED",
                            "Unsupported signature operation: " + call.operation(),
                            CapabilityErrorKind.CONTRACT,
                            Map.of("operation", String.valueOf(call.operation())));
            }
        } catch (SignatureException e) {
            return CapabilityResult.failure(e.code(), e.getMessage(), e.kind(), e.details());
        }
    }

    @Override
    public SignedDocument sign(SignatureRequest request) {
        SignatureDocuments.Canonical document = SignatureDocuments.canonicalize(request.document());
        String actor = request.actor() == null ? "" : request.actor();
        boolean namedSigner = request.signer() != null && !request.signer().isBlank()
                && !SignatureDocuments.isUnresolvedReference(request.signer());
        String signer = SignatureDocuments.checkSigner(namedSigner ? request.signer() : actor);
        String tenant = request.tenantId() == null || request.tenantId().isBlank() ? DEFAULT_TENANT : request.tenantId();
        Keys current = currentKeys();
        String signedAt = clock.instant().toString();
        String digest = document.digestHex();
        byte[] message = SignatureDocuments.signingMessage(
                document.kind(), digest, signer, actor, tenant, signedAt, current.keyId());
        try {
            Signature signature = Signature.getInstance(SignedDocument.ED25519);
            signature.initSign(current.privateKey());
            signature.update(message);
            return new SignedDocument(
                    SignedDocument.ED25519,
                    current.keyId(),
                    document.kind(),
                    digest,
                    signer,
                    actor,
                    tenant,
                    signedAt,
                    Base64.getEncoder().encodeToString(signature.sign()));
        } catch (GeneralSecurityException e) {
            throw unavailable("the signing operation failed", e);
        }
    }

    @Override
    public SignatureVerdict verify(Object document, SignedDocument signed, String tenantId) {
        SignatureDocuments.Canonical canonical = SignatureDocuments.canonicalize(document);
        if (!SignedDocument.ED25519.equals(signed.algorithm())) {
            return SignatureVerdict.of(SignatureVerdict.ALGORITHM_UNSUPPORTED, signed);
        }
        PublicKey publicKey;
        try {
            publicKey = publicKeyFor(signed.keyId());
        } catch (UnreadableKeyException e) {
            // Fail closed (valid:false), but say why: a corrupt or unreadable key file must not look the same as
            // "this key was never ours" to the operator.
            LOG.warning("signature-inproc: public key '" + signed.keyId() + "' could not be read -- verifying as"
                    + " UNKNOWN_KEY (" + e.getCause().getClass().getSimpleName() + ")");
            return SignatureVerdict.of(SignatureVerdict.UNKNOWN_KEY, signed);
        }
        if (publicKey == null) {
            return SignatureVerdict.of(SignatureVerdict.UNKNOWN_KEY, signed);
        }
        if (!canonical.kind().equals(signed.kind()) || !canonical.digestHex().equals(signed.digest())) {
            return SignatureVerdict.of(SignatureVerdict.DIGEST_MISMATCH, signed);
        }
        byte[] message = SignatureDocuments.signingMessage(
                signed.kind(), signed.digest(), signed.signer(), signed.actor(), signed.tenant(), signed.signedAt(), signed.keyId());
        boolean good;
        try {
            Signature signature = Signature.getInstance(SignedDocument.ED25519);
            signature.initVerify(publicKey);
            signature.update(message);
            good = signature.verify(Base64.getDecoder().decode(signed.signature()));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            good = false;
        }
        if (!good) {
            return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE, signed);
        }
        String tenant = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : tenantId;
        if (!tenant.equals(signed.tenant())) {
            return SignatureVerdict.of(SignatureVerdict.TENANT_MISMATCH, signed);
        }
        return SignatureVerdict.of(SignatureVerdict.OK, signed);
    }

    /** The id of the key {@code sign} uses (creates the pair on first use, like {@code sign} does). */
    public String currentKeyId() {
        return currentKeys().keyId();
    }

    private static String actorOf(Map<String, Object> contextState) {
        Object actor = contextState == null ? null : contextState.get("actorId");
        return actor == null ? null : String.valueOf(actor).trim();
    }

    private static String tenantOf(Map<String, Object> contextState) {
        Object tenant = contextState == null ? null : contextState.get("tenantId");
        String text = tenant == null ? "" : String.valueOf(tenant).trim();
        return text.isBlank() ? DEFAULT_TENANT : text;
    }

    private synchronized Keys currentKeys() {
        if (keys == null) {
            keys = loadOrCreateKeys();
        }
        return keys;
    }

    private Keys loadOrCreateKeys() {
        Path privatePath = keyDir.resolve(PRIVATE_KEY_FILE);
        Path publicPath = keyDir.resolve(PUBLIC_KEY_FILE);
        boolean hasPrivate = Files.exists(privatePath);
        boolean hasPublic = Files.exists(publicPath);
        try {
            if (!hasPrivate && !hasPublic) {
                KeyPair pair = KeyPairGenerator.getInstance(SignedDocument.ED25519).generateKeyPair();
                Files.createDirectories(keyDir);
                writePem(privatePath, "PRIVATE KEY", pair.getPrivate().getEncoded(), true);
                writePem(publicPath, "PUBLIC KEY", pair.getPublic().getEncoded(), false);
                LOG.warning("signature-inproc: no signing key found in the key directory -- generated a new Ed25519 pair."
                        + " Documents signed under an earlier key verify only while that public key is kept in retired/.");
                return new Keys(pair.getPrivate(), pair.getPublic(), keyIdOf(pair.getPublic()));
            }
            if (!hasPrivate || !hasPublic) {
                throw unavailable("the key directory holds only one half of the signing key pair", null);
            }
            KeyFactory factory = KeyFactory.getInstance(SignedDocument.ED25519);
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(readPem(privatePath)));
            PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(readPem(publicPath)));
            return new Keys(privateKey, publicKey, keyIdOf(publicKey));
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw unavailable("the signing key cannot be read or created", e);
        }
    }

    /**
     * The public key for {@code keyId}, or {@code null} when the key was never ours (no such file, or a file whose
     * content is a different key). A key file that exists but cannot be read throws {@link UnreadableKeyException}
     * instead, so the caller can tell the two apart.
     */
    private PublicKey publicKeyFor(String keyId) {
        try {
            Keys current = currentKeysIfPresent();
            if (current != null && current.keyId().equals(keyId)) {
                return current.publicKey();
            }
            if (!KEY_ID.matcher(keyId).matches()) {
                return null;
            }
            Path retired = keyDir.resolve(RETIRED_DIR).resolve(keyId + ".pub.pem");
            if (!Files.isRegularFile(retired)) {
                return null;
            }
            PublicKey key = KeyFactory.getInstance(SignedDocument.ED25519)
                    .generatePublic(new X509EncodedKeySpec(readPem(retired)));
            return keyIdOf(key).equals(keyId) ? key : null;
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw new UnreadableKeyException(e);
        }
    }

    /** A key file exists but cannot be read or parsed: distinct from "this key was never ours". */
    private static final class UnreadableKeyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UnreadableKeyException(Exception cause) {
            super(cause);
        }
    }

    /** The current key if its files exist (verify must not mint a key just to say UNKNOWN_KEY). */
    private synchronized Keys currentKeysIfPresent() {
        if (keys == null && Files.exists(keyDir.resolve(PRIVATE_KEY_FILE)) && Files.exists(keyDir.resolve(PUBLIC_KEY_FILE))) {
            keys = loadOrCreateKeys();
        }
        return keys;
    }

    private static String keyIdOf(PublicKey key) {
        return SignatureDocuments.sha256Hex(key.getEncoded()).substring(0, 16);
    }

    private static SignatureException unavailable(String message, Exception cause) {
        SignatureException e = new SignatureException("SIGNATURE_KEY_UNAVAILABLE", message, CapabilityErrorKind.PERMANENT);
        if (cause != null) {
            e.initCause(cause);
        }
        return e;
    }

    private static byte[] readPem(Path path) throws IOException {
        StringBuilder body = new StringBuilder();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (!line.startsWith("-----")) {
                body.append(line.trim());
            }
        }
        return Base64.getDecoder().decode(body.toString());
    }

    private static void writePem(Path path, String label, byte[] der, boolean ownerOnly) throws IOException {
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        Files.writeString(path, "-----BEGIN " + label + "-----\n" + base64 + "\n-----END " + label + "-----\n", StandardCharsets.UTF_8);
        if (ownerOnly) {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) {
                // not a POSIX file system (Windows): the app directory's own ACL applies
            }
        }
    }
}
