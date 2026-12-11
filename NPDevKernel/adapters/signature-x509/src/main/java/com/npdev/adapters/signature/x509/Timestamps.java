package com.npdev.adapters.signature.x509;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TSPException;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponse;
import org.bouncycastle.tsp.TimeStampToken;
import org.bouncycastle.tsp.TimeStampTokenInfo;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * RFC 3161 time stamps (REG-384 slice 3): the client {@code sign} uses to turn a CAdES-B-B signature into a CAdES-B-T one, and
 * the check {@code verify} applies to the token a signature carries.
 *
 * <p><b>What a token proves.</b> A time stamp authority (TSA) signed "this exact hash existed at this moment". The hash is the
 * SHA-256 of the signature value of the signer (RFC 3126 / CAdES: {@code id-aa-signatureTimeStampToken}, an UNSIGNED attribute
 * of the SignerInfo). So the token proves the signature existed at {@code genTime}; it does not prove who signed.</p>
 *
 * <p><b>What {@link #validate} answers</b> (never an exception):</p>
 * <ul>
 *   <li>{@code NONE} -- the signature carries no token; the app clock decides, as in B-B;</li>
 *   <li>{@code TRUSTED} -- the token belongs to this signature, the unit that issued it is a time stamp unit (critical
 *       timeStamping-only extended key usage, valid at {@code genTime}, strong key) and its chain ends at an anchor of
 *       {@link TrustStore#timestampAnchors()}; {@code genTime} is a TRUSTED time;</li>
 *   <li>{@code UNTRUSTED} -- a well-formed token whose authority is not trusted here (an unknown root, no certificate to check,
 *       a weak key): ignored, like no token, but reported so the operator can see why a B-T signature gave no trusted time;</li>
 *   <li>{@code INVALID} -- a token that cannot be what it claims: it does not hash THIS signature (a token taken from another
 *       one), is damaged, comes from a certificate that is not a time stamp unit, is dated in the future, or is repeated.</li>
 * </ul>
 */
final class Timestamps {

    /** CAdES-T: the token travels in the SignerInfo's unsigned attributes. */
    static final ASN1ObjectIdentifier TOKEN_ATTRIBUTE = PKCSObjectIdentifiers.id_aa_signatureTimeStampToken;

    /** A token cannot be dated further ahead of the app clock than a clock may reasonably drift. */
    private static final Duration SKEW = Duration.ofMinutes(5);

    /** The imprint algorithms a token may use; SHA-1 would let a collision stand in for the signature. */
    private static final Map<ASN1ObjectIdentifier, String> IMPRINTS = Map.of(
            NISTObjectIdentifiers.id_sha256, "SHA-256",
            NISTObjectIdentifiers.id_sha384, "SHA-384",
            NISTObjectIdentifiers.id_sha512, "SHA-512");

    private Timestamps() {
    }

    enum Kind { NONE, TRUSTED, UNTRUSTED, INVALID }

    /** The outcome of checking a token: what it is, the moment it vouches for (only when TRUSTED) and a developer-facing reason. */
    record Result(Kind kind, Instant genTime, String detail) {
        static final Result NONE = new Result(Kind.NONE, null, "no timestamp token");

        static Result trusted(Instant genTime) {
            return new Result(Kind.TRUSTED, genTime, "trusted");
        }

        static Result untrusted(String detail) {
            return new Result(Kind.UNTRUSTED, null, detail);
        }

        static Result invalid(String detail) {
            return new Result(Kind.INVALID, null, detail);
        }

        boolean trusted() {
            return kind == Kind.TRUSTED;
        }
    }

    /** A token the authority issued and this adapter accepted: its encoding (a CMS ContentInfo) and the time it vouches for. */
    record Stamp(byte[] token, Instant genTime) {
    }

    /** The authority did not give a usable, trusted token: signing must not go on as if it had. */
    static final class Unavailable extends IOException {
        private static final long serialVersionUID = 1L;

        Unavailable(String message) {
            super(message);
        }

        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ------------------------------------------------------------------------------------------------------ verify

    /** Judges the token (if any) in the unsigned attributes of this signer, with {@code anchors} as the authorities it may trust. */
    static Result validate(SignerInformation signer, List<X509Certificate> anchors, Instant now) {
        AttributeTable unsigned = signer.getUnsignedAttributes();
        if (unsigned == null) {
            return Result.NONE;
        }
        ASN1EncodableVector attributes = unsigned.getAll(TOKEN_ATTRIBUTE);
        if (attributes.size() == 0) {
            return Result.NONE;
        }
        if (attributes.size() != 1) {
            return Result.invalid("the signature carries more than one timestamp token");
        }
        TimeStampToken token;
        try {
            Attribute attribute = Attribute.getInstance(attributes.get(0));
            if (attribute.getAttrValues().size() != 1) {
                return Result.invalid("the timestamp attribute does not hold exactly one token");
            }
            token = new TimeStampToken(ContentInfo.getInstance(attribute.getAttrValues().getObjectAt(0)));
        } catch (TSPException | IOException | RuntimeException e) {
            return Result.invalid("the timestamp token cannot be read");
        }
        return evaluate(token, signer.getSignature(), anchors, now);
    }

    /** Is {@code token} an honest, trusted statement about {@code signatureValue}? */
    static Result evaluate(TimeStampToken token, byte[] signatureValue, List<X509Certificate> anchors, Instant now) {
        try {
            TimeStampTokenInfo info = token.getTimeStampInfo();
            String digestName = IMPRINTS.get(info.getHashAlgorithm().getAlgorithm());
            if (digestName == null) {
                return Result.invalid("the token's imprint is not SHA-256 or stronger");
            }
            byte[] expected = MessageDigest.getInstance(digestName).digest(signatureValue);
            if (!MessageDigest.isEqual(expected, info.getMessageImprintDigest())) {
                return Result.invalid("the token does not stamp this signature");
            }
            Instant genTime = info.getGenTime().toInstant();
            if (genTime.isAfter(now.plus(SKEW))) {
                return Result.invalid("the token is dated in the future");
            }
            List<X509Certificate> carried = carried(token);
            X509Certificate unit = unitOf(token, carried, anchors);
            if (unit == null) {
                return Result.untrusted("the time stamp unit's certificate is neither in the token nor an anchor");
            }
            try {
                // BC: the signature, the signed certificate reference, the unit's validity AT genTime, and a CRITICAL
                // extended key usage that allows time stamping and nothing else
                token.validate(new JcaSimpleSignerInfoVerifierBuilder().build(unit));
            } catch (TSPException | OperatorCreationException | RuntimeException e) {
                return Result.invalid("the token was not issued by a valid time stamp unit");
            }
            if (!CertificatePolicy.strongEnough(unit)) {
                return Result.untrusted("the time stamp unit's key is too weak");
            }
            ChainValidator.Outcome chain = ChainValidator.validate(unit, carried, anchors, genTime);
            return chain.result() == ChainValidator.Result.TRUSTED
                    ? Result.trusted(genTime)
                    : Result.untrusted("the time stamp unit's chain does not end at a trusted time stamp authority");
        } catch (GeneralSecurityException | RuntimeException e) {
            return Result.invalid("the timestamp token cannot be checked");
        }
    }

    private static List<X509Certificate> carried(TimeStampToken token) throws CertificateException {
        List<X509Certificate> out = new ArrayList<>();
        JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
        for (X509CertificateHolder holder : token.getCertificates().getMatches(null)) {
            out.add(converter.getCertificate(holder));
        }
        return out;
    }

    /** The certificate that signed the token: the one it carries, or else an anchor the operator pinned as the unit itself. */
    private static X509Certificate unitOf(TimeStampToken token, List<X509Certificate> carried, List<X509Certificate> anchors)
            throws CertificateException {
        List<X509Certificate> candidates = new ArrayList<>(carried);
        candidates.addAll(anchors);
        for (X509Certificate candidate : candidates) {
            if (token.getSID().match(new JcaX509CertificateHolder(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------------ sign

    /** The client {@code sign} uses: asks one authority for a token over a signature value and refuses anything it cannot trust. */
    static final class Client {

        private final URI url;
        private final RevocationFetcher fetcher;
        private final Supplier<List<X509Certificate>> anchors;
        private final Clock clock;
        private final SecureRandom random = new SecureRandom();

        Client(TimestampSettings settings, Supplier<List<X509Certificate>> anchors, Clock clock) {
            this.url = settings.url();
            this.fetcher = new RevocationFetcher(settings.timeout(), settings.maxResponseBytes());
            this.anchors = anchors;
            this.clock = clock;
        }

        /**
         * A token for {@code signatureValue}, already checked exactly as {@code verify} will check it later (so a signature is never
         * issued as B-T when it would verify as untrusted). Anything less -- no answer, a refusal, a reply to another request, a
         * token for something else, an authority nobody here trusts -- is {@link Unavailable}.
         */
        Stamp stamp(byte[] signatureValue) throws Unavailable {
            byte[] imprint;
            try {
                imprint = MessageDigest.getInstance("SHA-256").digest(signatureValue);
            } catch (GeneralSecurityException e) {
                throw new Unavailable("SHA-256 is not available", e);
            }
            BigInteger nonce = new BigInteger(63, random).add(BigInteger.ONE);
            TimeStampRequestGenerator generator = new TimeStampRequestGenerator();
            generator.setCertReq(true);
            TimeStampRequest request = generator.generate(TSPAlgorithms.SHA256, imprint, nonce);
            byte[] answer;
            try {
                answer = fetcher.postTimestamp(url, request.getEncoded());
            } catch (IOException e) {
                throw new Unavailable("the time stamp authority gave no answer (" + e.getMessage() + ")", e);
            }
            TimeStampToken token;
            try {
                TimeStampResponse response = new TimeStampResponse(answer);
                int status = response.getStatus();
                if (status != 0 && status != 1) {   // granted, granted with modifications
                    throw new Unavailable("the time stamp authority refused the request (status " + status + ")");
                }
                response.validate(request);
                token = response.getTimeStampToken();
                if (token == null) {
                    throw new Unavailable("the time stamp authority's answer holds no token");
                }
            } catch (TSPException | IOException | RuntimeException e) {
                if (e instanceof Unavailable unavailable) {
                    throw unavailable;
                }
                throw new Unavailable("the time stamp authority's answer is not a valid reply to the request", e);
            }
            Result result = evaluate(token, signatureValue, anchors.get(), clock.instant());
            if (!result.trusted()) {
                throw new Unavailable("the time stamp was refused: " + result.detail()
                        + (result.kind() == Kind.UNTRUSTED ? " (put the authority's certificate in the trust directory's tsa/ folder)" : ""));
            }
            try {
                return new Stamp(token.getEncoded(), result.genTime());
            } catch (IOException e) {
                throw new Unavailable("the time stamp token cannot be encoded", e);
            }
        }
    }
}
