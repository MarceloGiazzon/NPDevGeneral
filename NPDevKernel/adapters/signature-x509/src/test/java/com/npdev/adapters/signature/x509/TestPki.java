package com.npdev.adapters.signature.x509;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AuthorityInformationAccess;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.X509ObjectIdentifiers;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** A throw-away PKI for tests (REG-384): generated in memory, never a real certificate, never written outside a temp dir. */
final class TestPki {

    private static final AtomicLong SERIAL = new AtomicLong(1000);

    private TestPki() {
    }

    /** A certificate authority: its key pair, its certificate, and the chain from itself up to (and including) its root. */
    record Ca(KeyPair keys, X509Certificate cert, List<X509Certificate> chain) {
    }

    /** An end-entity: its key pair, its certificate, and the chain starting with itself. */
    record Leaf(KeyPair keys, X509Certificate cert, List<X509Certificate> chain) {
    }

    static KeyPair rsa(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static KeyPair ec() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static Ca root(String name, Instant from, Instant to) {
        KeyPair keys = rsa(2048);
        X509Certificate cert = build(name, keys, name, keys, from, to, caExtensions(), null);
        return new Ca(keys, cert, List.of(cert));
    }

    static Ca intermediate(Ca issuer, String name, Instant from, Instant to) {
        return intermediate(issuer, name, from, to, List.of());
    }

    static Ca intermediate(Ca issuer, String name, Instant from, Instant to, List<Extension> extra) {
        KeyPair keys = rsa(2048);
        List<Extension> extensions = new ArrayList<>(caExtensions());
        extensions.addAll(extra);
        X509Certificate cert = build(name, keys, subjectOf(issuer.cert()), issuer.keys(), from, to, extensions, issuer.cert());
        List<X509Certificate> chain = new ArrayList<>();
        chain.add(cert);
        chain.addAll(issuer.chain());
        return new Ca(keys, cert, chain);
    }

    /** A normal signing certificate: digitalSignature + nonRepudiation, emailProtection, not a CA. */
    static Leaf signer(Ca issuer, String name, Instant from, Instant to) {
        return leaf(issuer, name, rsa(2048), from, to,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation),
                new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection});
    }

    static Leaf leaf(Ca issuer, String name, KeyPair keys, Instant from, Instant to, KeyUsage usage, KeyPurposeId[] purposes) {
        return leaf(issuer, name, keys, from, to, usage, purposes, List.of());
    }

    static Leaf leaf(Ca issuer, String name, KeyPair keys, Instant from, Instant to, KeyUsage usage, KeyPurposeId[] purposes,
                     List<Extension> extra) {
        List<Extension> extensions = new ArrayList<>(extra);
        extensions.add(new Extension(Extension.basicConstraints, true, bytes(new BasicConstraints(false))));
        if (usage != null) {
            extensions.add(new Extension(Extension.keyUsage, true, bytes(usage)));
        }
        if (purposes != null) {
            extensions.add(new Extension(Extension.extendedKeyUsage, false, bytes(new ExtendedKeyUsage(purposes))));
        }
        X509Certificate cert = build(name, keys, subjectOf(issuer.cert()), issuer.keys(), from, to, extensions, issuer.cert());
        List<X509Certificate> chain = new ArrayList<>();
        chain.add(cert);
        chain.addAll(issuer.chain());
        return new Leaf(keys, cert, chain);
    }

    /**
     * A time stamping unit (RFC 3161): digitalSignature, and an extended key usage that is CRITICAL when {@code critical} and names
     * {@code purposes} (a real unit has exactly id-kp-timeStamping; a test may add another or drop the criticality).
     */
    static Leaf timeStampingUnit(Ca issuer, String name, KeyPair keys, Instant from, Instant to, boolean critical, KeyPurposeId... purposes) {
        List<Extension> extensions = new ArrayList<>();
        extensions.add(new Extension(Extension.extendedKeyUsage, critical, bytes(new ExtendedKeyUsage(purposes))));
        return leaf(issuer, name, keys, from, to, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation), null, extensions);
    }

    static Leaf timeStampingUnit(Ca issuer, String name, Instant from, Instant to) {
        return timeStampingUnit(issuer, name, rsa(2048), from, to, true, KeyPurposeId.id_kp_timeStamping);
    }

    /** Authority Information Access naming an OCSP responder. */
    static Extension ocspAddress(String url) {
        return new Extension(Extension.authorityInfoAccess, false, bytes(new AuthorityInformationAccess(
                X509ObjectIdentifiers.id_ad_ocsp, new GeneralName(GeneralName.uniformResourceIdentifier, url))));
    }

    /** CRL Distribution Points naming one CRL. */
    static Extension crlAddress(String url) {
        return new Extension(Extension.cRLDistributionPoints, false, bytes(new CRLDistPoint(new DistributionPoint[] {
                new DistributionPoint(new DistributionPointName(
                        new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, url))), null, null)})));
    }

    /** A self-signed end-entity certificate (the development case: no CA at all). */
    static Leaf selfSigned(String name, Instant from, Instant to) {
        KeyPair keys = rsa(2048);
        List<Extension> extensions = new ArrayList<>();
        extensions.add(new Extension(Extension.keyUsage, true, bytes(new KeyUsage(KeyUsage.digitalSignature))));
        X509Certificate cert = build(name, keys, name, keys, from, to, extensions, null);
        return new Leaf(keys, cert, List.of(cert));
    }

    /** The CA's own certificate dressed as a "leaf": a CA key must not be accepted for signing documents. */
    static Leaf asLeaf(Ca ca) {
        return new Leaf(ca.keys(), ca.cert(), ca.chain());
    }

    private static List<Extension> caExtensions() {
        List<Extension> extensions = new ArrayList<>();
        extensions.add(new Extension(Extension.basicConstraints, true, bytes(new BasicConstraints(true))));
        extensions.add(new Extension(Extension.keyUsage, true, bytes(new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign))));
        return extensions;
    }

    private static byte[] bytes(org.bouncycastle.asn1.ASN1Encodable value) {
        try {
            return value.toASN1Primitive().getEncoded("DER");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String subjectOf(X509Certificate certificate) {
        return certificate.getSubjectX500Principal().getName();
    }

    private static X509Certificate build(String subject, KeyPair subjectKeys, String issuer, KeyPair issuerKeys, Instant from,
                                         Instant to, List<Extension> extensions, X509Certificate issuerCertificate) {
        try {
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    new X500Name(issuer.contains("=") ? issuer : "CN=" + issuer),
                    BigInteger.valueOf(SERIAL.incrementAndGet()),
                    Date.from(from), Date.from(to),
                    new X500Name(subject.contains("=") ? subject : "CN=" + subject),
                    subjectKeys.getPublic());
            JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.subjectKeyIdentifier, false, utils.createSubjectKeyIdentifier(subjectKeys.getPublic()));
            if (issuerCertificate != null) {
                builder.addExtension(Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(issuerCertificate));
            }
            for (Extension extension : extensions) {
                builder.addExtension(extension.getExtnId(), extension.isCritical(), extension.getParsedValue());
            }
            String algorithm = issuerKeys.getPublic().getAlgorithm().equals("EC") ? "SHA256withECDSA" : "SHA256withRSA";
            return new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder(algorithm).build(issuerKeys.getPrivate())));
        } catch (Exception e) {
            throw new IllegalStateException("test PKI could not build '" + subject + "'", e);
        }
    }

    /** Writes a PKCS#12 holding the leaf's key under its chain (leaf first). */
    static void writePfx(Path file, String password, Leaf leaf) {
        writePfx(file, password, leaf, leaf.chain());
    }

    static void writePfx(Path file, String password, Leaf leaf, List<X509Certificate> chain) {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("signer", leaf.keys().getPrivate(), password.toCharArray(), chain.toArray(new Certificate[0]));
            try (OutputStream out = Files.newOutputStream(file)) {
                store.store(out, password.toCharArray());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes a PKCS#12 with two key entries (the adapter must refuse it as ambiguous). */
    static void writeTwoKeyPfx(Path file, String password, Leaf first, Leaf second) {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("one", first.keys().getPrivate(), password.toCharArray(), first.chain().toArray(new Certificate[0]));
            store.setKeyEntry("two", second.keys().getPrivate(), password.toCharArray(), second.chain().toArray(new Certificate[0]));
            try (OutputStream out = Files.newOutputStream(file)) {
                store.store(out, password.toCharArray());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void writePem(Path file, X509Certificate certificate) {
        try {
            String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(certificate.getEncoded());
            Files.writeString(file, "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
