package com.npdev.adapters.signature.x509;

import com.npdev.kernel.ports.SignatureVerdict;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1InputStream;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.ASN1Set;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSAttributes;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.cms.SignedData;
import org.bouncycastle.asn1.cms.Time;
import org.bouncycastle.asn1.ess.ESSCertID;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificate;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.IssuerSerial;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cms.CMSException;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.CMSSignerDigestMismatchException;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.SignerInfoGenerator;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.SignerInformationStore;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.DigestCalculatorProvider;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Set;

/**
 * The CAdES-B-B detached signature (REG-384): a CMS SignedData with NO embedded content, so a third-party verifier checks
 * it against the real file (a rendered PDF, for {@code kind=bytes}). It carries, as SIGNED attributes: the content type,
 * the message digest, the signing time, the signing-certificate-v2 reference (which pins the exact certificate), and the
 * NPDev envelope -- the same length-prefixed message {@code signature-inproc} signs (kind, digest, signer, actor, tenant,
 * time, key id) -- under an OID of NPDev's own, so the label, actor and tenant are covered by the signature exactly as
 * they are in the Ed25519 adapter. The signer's certificate and its intermediates travel inside the CMS.
 *
 * <p>The signing time is the app's own clock and is NOT a trusted time. With a time stamp authority configured, {@code sign} adds
 * the authority's RFC 3161 token over the signature value as an UNSIGNED attribute (CAdES-B-T, {@link Timestamps}); the signed
 * attributes, the envelope and the signature value are the same bytes with or without it.</p>
 *
 * <p>The same CMS is what a PAdES signature holds (slice 5, {@link Pades}): over a PDF's two signed byte ranges, as
 * {@link #signForPdf}, which leaves the signing time out of the CMS because a PDF carries it in its signature dictionary.</p>
 */
final class Cades {

    /** NPDev's own signed attribute: an arc under 2.25 (a UUID needs no registration), carrying the signing envelope. */
    static final ASN1ObjectIdentifier ENVELOPE_OID = new ASN1ObjectIdentifier("2.25.121265920805687206527069451990642248801");

    static final String ALGORITHM_PREFIX = "CAdES-B-B/";

    /** The label of a signature that carries a time stamp token. */
    static final String STAMPED_PREFIX = "CAdES-B-T/";

    private static final Set<ASN1ObjectIdentifier> ACCEPTED_DIGESTS = Set.of(
            NISTObjectIdentifiers.id_sha256, NISTObjectIdentifiers.id_sha384, NISTObjectIdentifiers.id_sha512);

    private Cades() {
    }

    /** Why a signature was refused, as a verdict reason ({@link SignatureVerdict}). */
    static final class Rejection extends Exception {
        private static final long serialVersionUID = 1L;
        private final String reason;

        Rejection(String reason, String detail) {
            super(detail);
            this.reason = reason;
        }

        String reason() {
            return reason;
        }
    }

    /**
     * A signature whose CMS is intact and whose envelope matches: the certificate that made it, the ones it carried and the
     * SignerInfo (whose unsigned attributes may hold a time stamp token for {@link Timestamps#validate}).
     */
    record Checked(X509Certificate signer, List<X509Certificate> carried, SignerInformation info) {
    }

    /** True for a label this adapter writes: {@code CAdES-B-B/...} (no time stamp) or {@code CAdES-B-T/...} (with one). */
    static boolean ours(String algorithm) {
        return algorithm != null && (algorithm.startsWith(ALGORITHM_PREFIX) || algorithm.startsWith(STAMPED_PREFIX));
    }

    static String algorithmLabel(X509Certificate certificate) {
        return algorithmLabel(certificate, false);
    }

    static String algorithmLabel(X509Certificate certificate, boolean stamped) {
        return (stamped ? STAMPED_PREFIX : ALGORITHM_PREFIX)
                + (certificate.getPublicKey() instanceof ECPublicKey ? "ECDSA-SHA256" : "RSA-SHA256");
    }

    static byte[] sign(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain, byte[] content, byte[] envelope,
                       Instant signingTime) throws GeneralSecurityException, OperatorCreationException, CMSException, IOException {
        return sign(key, leaf, chain, content, envelope, signingTime, false);
    }

    /**
     * The CAdES-B-T signature: the same CMS, then the authority's token over the SHA-256 of the signature value added as an
     * unsigned attribute. {@link Timestamps.Unavailable} (an IOException) when the authority gives no trusted token.
     */
    static byte[] signStamped(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain, byte[] content, byte[] envelope,
                              Instant signingTime, Timestamps.Client stamps)
            throws GeneralSecurityException, OperatorCreationException, CMSException, IOException {
        return stamped(generate(key, leaf, chain, content, envelope, signingTime, false), stamps);
    }

    /**
     * The CMS of a PAdES signature (REG-384 slice 5): the same detached CMS over {@code content} (the PDF's signed byte ranges),
     * with the same signed attributes except the signing time, which a PDF carries in its signature dictionary ({@code /M}) and
     * which PAdES leaves out of the CMS. With {@code stamps} it is the B-T form: the authority's token over the signature value.
     */
    static byte[] signForPdf(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain, byte[] content, byte[] envelope,
                             Timestamps.Client stamps)
            throws GeneralSecurityException, OperatorCreationException, CMSException, IOException {
        CMSSignedData generated = generate(key, leaf, chain, content, envelope, null, false);
        return stamps == null ? generated.getEncoded(ASN1Encoding.DER) : stamped(generated, stamps);
    }

    private static byte[] stamped(CMSSignedData generated, Timestamps.Client stamps) throws CMSException, IOException {
        SignerInformation signer = generated.getSignerInfos().getSigners().iterator().next();
        Timestamps.Stamp stamp = stamps.stamp(signer.getSignature());
        ASN1EncodableVector unsigned = new ASN1EncodableVector();
        unsigned.add(new Attribute(Timestamps.TOKEN_ATTRIBUTE, new DERSet(ContentInfo.getInstance(stamp.token()))));
        SignerInformation stamped = SignerInformation.replaceUnsignedAttributes(signer, new AttributeTable(unsigned));
        return CMSSignedData.replaceSigners(generated, new SignerInformationStore(stamped)).getEncoded(ASN1Encoding.DER);
    }

    /** {@code attached=true} embeds the content in the CMS: never produced by the adapter, only by a test proving it is refused. */
    static byte[] sign(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain, byte[] content, byte[] envelope,
                       Instant signingTime, boolean attached)
            throws GeneralSecurityException, OperatorCreationException, CMSException, IOException {
        return generate(key, leaf, chain, content, envelope, signingTime, attached).getEncoded(ASN1Encoding.DER);
    }

    private static CMSSignedData generate(PrivateKey key, X509Certificate leaf, List<X509Certificate> chain, byte[] content,
                                          byte[] envelope, Instant signingTime, boolean attached)
            throws GeneralSecurityException, OperatorCreationException, CMSException, IOException {
        String algorithm = leaf.getPublicKey() instanceof ECPublicKey ? "SHA256withECDSA" : "SHA256withRSA";
        ContentSigner signer = new JcaContentSignerBuilder(algorithm).build(key);
        DigestCalculatorProvider digests = new JcaDigestCalculatorProviderBuilder().build();

        ASN1EncodableVector attributes = new ASN1EncodableVector();
        if (signingTime != null) {
            attributes.add(new Attribute(CMSAttributes.signingTime, new DERSet(new Time(Date.from(signingTime)))));
        }
        attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(signingCertificate(leaf))));
        attributes.add(new Attribute(ENVELOPE_OID, new DERSet(new DEROctetString(envelope))));

        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(digests);
        builder.setSignedAttributeGenerator(signingTime == null
                ? new WithoutSigningTime(new AttributeTable(attributes))
                : new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        SignerInfoGenerator generator = builder.build(signer, leaf);

        CMSSignedDataGenerator signed = new CMSSignedDataGenerator();
        signed.addSignerInfoGenerator(generator);
        signed.addCertificates(new JcaCertStore(chain));
        return signed.generate(new CMSProcessableByteArray(content), attached);
    }

    /** Bouncy Castle adds a signing time of its own when the table has none; PAdES wants none (the time is in the PDF's /M). */
    private static final class WithoutSigningTime extends DefaultSignedAttributeTableGenerator {
        WithoutSigningTime(AttributeTable attributes) {
            super(attributes);
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        protected java.util.Hashtable createStandardAttributeTable(java.util.Map parameters) {
            java.util.Hashtable table = super.createStandardAttributeTable(parameters);
            table.remove(CMSAttributes.signingTime);
            return table;
        }
    }

    private static SigningCertificateV2 signingCertificate(X509Certificate leaf) throws GeneralSecurityException {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
        IssuerSerial issuerSerial = new IssuerSerial(
                new GeneralNames(new GeneralName(X500Name.getInstance(leaf.getIssuerX500Principal().getEncoded()))),
                new org.bouncycastle.asn1.ASN1Integer(leaf.getSerialNumber()));
        return new SigningCertificateV2(new ESSCertIDv2(new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), hash, issuerSerial));
    }

    /**
     * Everything about the signature itself, nothing about trust: the CMS parses and carries no content of its own, has
     * exactly one signer whose certificate it carries, the signature and message digest check against {@code content},
     * the signing-certificate reference matches that certificate, and the envelope equals {@code expectedEnvelope}.
     */
    static Checked check(byte[] cms, byte[] content, byte[] expectedEnvelope, String expectedKeyId) throws Rejection {
        CMSSignedData data;
        try {
            requireDetached(cms);
            data = new CMSSignedData(new CMSProcessableByteArray(content), cms);
        } catch (CMSException | IOException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature is not a detached CMS signature");
        }
        Collection<SignerInformation> signers = data.getSignerInfos().getSigners();
        if (signers.size() != 1) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature must have exactly one signer");
        }
        SignerInformation signer = signers.iterator().next();
        if (!ACCEPTED_DIGESTS.contains(signer.getDigestAlgorithmID().getAlgorithm())) {
            throw new Rejection(SignatureVerdict.ALGORITHM_UNSUPPORTED, "the signature's digest is weaker than SHA-256");
        }
        List<X509Certificate> carried = carriedCertificates(data);
        X509Certificate certificate = signerCertificate(data, signer);
        try {
            if (!signer.verify(new JcaSimpleSignerInfoVerifierBuilder().build(certificate))) {
                throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature does not match the document");
            }
        } catch (CMSException | OperatorCreationException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature could not be verified");
        }
        AttributeTable signed = signer.getSignedAttributes();
        if (signed == null) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature has no signed attributes");
        }
        requireSigningCertificate(signed, certificate);
        byte[] envelope = single(signed, ENVELOPE_OID);
        if (!MessageDigest.isEqual(envelope, expectedEnvelope)) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signed envelope is not the one in the signature record");
        }
        if (!Pkcs12Credential.keyIdOf(certificate).equals(expectedKeyId)) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the key id is not the signer certificate's");
        }
        return new Checked(certificate, carried, signer);
    }

    /** A signature made outside the app: who signed (their certificate and what came with it) and the time the signer wrote in it. */
    record External(X509Certificate signer, List<X509Certificate> carried, String claimedSigningTime, SignerInformation info) {
    }

    /**
     * The same checks as {@link #check} for a signature somebody else made (REG-384 slice 4), minus the one that cannot apply:
     * there is no NPDev envelope. It must be a DETACHED CMS with exactly one signer whose certificate it carries, SIGNED
     * ATTRIBUTES (CAdES-BES: no attributes means no signed reference to the certificate), a digest of SHA-256 or stronger,
     * and a signed reference naming that certificate (signing-certificate-v2, or v1 which hashes with SHA-1 only to NAME the
     * certificate). Another document than the one signed is {@code DIGEST_MISMATCH}, a broken signature
     * {@code BAD_SIGNATURE}. Nothing here says whether the certificate is trusted; that is the chain's job.
     */
    static External checkExternal(byte[] cms, byte[] content) throws Rejection {
        CMSSignedData data;
        try {
            requireDetached(cms);
            data = new CMSSignedData(new CMSProcessableByteArray(content), cms);
        } catch (CMSException | IOException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature is not a detached CMS signature");
        }
        Collection<SignerInformation> signers = data.getSignerInfos().getSigners();
        if (signers.size() != 1) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature must have exactly one signer");
        }
        SignerInformation signer = signers.iterator().next();
        if (!ACCEPTED_DIGESTS.contains(signer.getDigestAlgorithmID().getAlgorithm())) {
            throw new Rejection(SignatureVerdict.ALGORITHM_UNSUPPORTED, "the signature's digest is weaker than SHA-256");
        }
        AttributeTable signed = signer.getSignedAttributes();
        if (signed == null) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature has no signed attributes");
        }
        List<X509Certificate> carried = carriedCertificates(data);
        X509Certificate certificate = signerCertificate(data, signer);
        try {
            if (!signer.verify(new JcaSimpleSignerInfoVerifierBuilder().build(certificate))) {
                throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature does not match the document");
            }
        } catch (CMSSignerDigestMismatchException e) {
            throw new Rejection(SignatureVerdict.DIGEST_MISMATCH, "the document is not the one that was signed");
        } catch (CMSException | OperatorCreationException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature could not be verified");
        }
        requireNamedCertificate(signed, certificate);
        return new External(certificate, carried, signingTimeOf(signed), signer);
    }

    /** CAdES: a signed reference must name the very certificate that verified the signature (v2 first, then the older v1). */
    private static void requireNamedCertificate(AttributeTable signed, X509Certificate certificate) throws Rejection {
        if (signed.get(PKCSObjectIdentifiers.id_aa_signingCertificateV2) != null) {
            requireSigningCertificate(signed, certificate);
            return;
        }
        if (signed.get(PKCSObjectIdentifiers.id_aa_signingCertificate) == null) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature does not name its certificate");
        }
        try {
            ESSCertID[] ids = SigningCertificate.getInstance(
                    singleValue(signed, PKCSObjectIdentifiers.id_aa_signingCertificate)).getCerts();
            byte[] expected = MessageDigest.getInstance("SHA-1").digest(certificate.getEncoded());
            if (ids.length < 1 || !MessageDigest.isEqual(ids[0].getCertHash(), expected)) {
                throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signed certificate reference does not name the signer");
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signed certificate reference cannot be read");
        }
    }

    /** What the signer wrote as the signing time, or "" -- the signer's word, never a trusted time. */
    private static String signingTimeOf(AttributeTable signed) {
        try {
            Attribute attribute = signed.get(CMSAttributes.signingTime);
            if (attribute == null || attribute.getAttrValues().size() != 1) {
                return "";
            }
            return Time.getInstance(attribute.getAttrValues().getObjectAt(0)).getDate().toInstant().toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** An encapsulated content would let the CMS vouch for a different document than the one the record names. */
    private static void requireDetached(byte[] cms) throws IOException, CMSException {
        try (ASN1InputStream in = new ASN1InputStream(new ByteArrayInputStream(cms))) {
            ASN1Primitive root = in.readObject();
            ContentInfo info = ContentInfo.getInstance(root);
            if (!PKCSObjectIdentifiers.signedData.equals(info.getContentType())) {
                throw new CMSException("not a SignedData");
            }
            if (SignedData.getInstance(info.getContent()).getEncapContentInfo().getContent() != null) {
                throw new CMSException("the signature carries its own content");
            }
        }
    }

    private static List<X509Certificate> carriedCertificates(CMSSignedData data) throws Rejection {
        List<X509Certificate> out = new ArrayList<>();
        JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
        try {
            for (X509CertificateHolder holder : data.getCertificates().getMatches(null)) {
                out.add(converter.getCertificate(holder));
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "a certificate in the signature cannot be read");
        }
        return out;
    }

    private static X509Certificate signerCertificate(CMSSignedData data, SignerInformation signer) throws Rejection {
        Collection<X509CertificateHolder> matches = data.getCertificates().getMatches(signer.getSID());
        if (matches.isEmpty()) {
            throw new Rejection(SignatureVerdict.UNKNOWN_KEY, "the signature does not carry the signer's certificate");
        }
        try {
            return new JcaX509CertificateConverter().getCertificate(matches.iterator().next());
        } catch (GeneralSecurityException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signer's certificate cannot be read");
        }
    }

    /** CAdES: the signed signing-certificate-v2 must name the very certificate that verified the signature. */
    private static void requireSigningCertificate(AttributeTable signed, X509Certificate certificate) throws Rejection {
        ASN1Encodable value = singleValue(signed, PKCSObjectIdentifiers.id_aa_signingCertificateV2);
        try {
            ESSCertIDv2[] ids = SigningCertificateV2.getInstance(value).getCerts();
            byte[] expected = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            boolean named = ids.length >= 1
                    && NISTObjectIdentifiers.id_sha256.equals(ids[0].getHashAlgorithm().getAlgorithm())
                    && MessageDigest.isEqual(ids[0].getCertHash(), expected);
            if (!named) {
                throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signed certificate reference does not name the signer");
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signed certificate reference cannot be read");
        }
    }

    private static byte[] single(AttributeTable signed, ASN1ObjectIdentifier oid) throws Rejection {
        try {
            return ASN1OctetString.getInstance(singleValue(signed, oid)).getOctets();
        } catch (RuntimeException e) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature's envelope attribute is malformed");
        }
    }

    private static ASN1Encodable singleValue(AttributeTable signed, ASN1ObjectIdentifier oid) throws Rejection {
        Attribute attribute = signed.get(oid);
        ASN1Set values = attribute == null ? null : attribute.getAttrValues();
        if (values == null || values.size() != 1) {
            throw new Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature lacks the signed attribute " + oid);
        }
        return values.getObjectAt(0);
    }
}
