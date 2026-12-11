package com.npdev.adapters.signature.x509;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1GeneralizedTime;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cmp.PKIFailureInfo;
import org.bouncycastle.asn1.cmp.PKIStatus;
import org.bouncycastle.asn1.cmp.PKIStatusInfo;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSAttributes;
import org.bouncycastle.asn1.cms.Time;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.tsp.MessageImprint;
import org.bouncycastle.asn1.tsp.TSTInfo;
import org.bouncycastle.asn1.tsp.TimeStampResp;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.IssuerSerial;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.SignerInfoGenerator;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder;
import org.bouncycastle.operator.DigestCalculator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.bouncycastle.tsp.TimeStampRequest;
import org.bouncycastle.tsp.TimeStampRequestGenerator;
import org.bouncycastle.tsp.TimeStampResponseGenerator;
import org.bouncycastle.tsp.TimeStampTokenGenerator;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A fake RFC 3161 time stamp authority on the loopback interface (REG-384 slice 3), with the behaviours a real one shows on a
 * bad day: down, garbage, an enormous body, a hang, a redirect, a refusal, an answer to ANOTHER request (wrong nonce, wrong
 * imprint). It can also hand out a token directly ({@link #tokenFor}), with no HTTP, so a test can build a signature that
 * carries exactly the token it wants to put in front of {@code verify}.
 */
final class FakeTsaServer implements AutoCloseable {

    enum Behaviour { NORMAL, DOWN, GARBAGE, HUGE, HANG, REDIRECT, REJECT, WRONG_NONCE, OTHER_IMPRINT }

    private static final AtomicLong SERIAL = new AtomicLong(5000);

    private final HttpServer server;
    final AtomicInteger hits = new AtomicInteger();
    /** The nonce of every request that reached the authority, in order. */
    final java.util.List<BigInteger> nonces = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile Behaviour behaviour = Behaviour.NORMAL;
    volatile Instant genTime;
    volatile TestPki.Leaf unit;
    volatile boolean embedCertificates = true;
    /** Build the token by hand, with none of Bouncy Castle's own checks of the unit certificate (so a bad unit can be served). */
    volatile boolean raw;
    volatile String lastContentType = "";
    volatile String lastAccept = "";
    volatile String lastMethod = "";

    FakeTsaServer(Instant genTime, TestPki.Leaf unit) throws IOException {
        this.genTime = genTime;
        this.unit = unit;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/tsa", exchange -> serve(exchange, false));
        // where a REDIRECT points: a perfectly good answer, so a client that follows redirects would be given one
        this.server.createContext("/tsa-real", exchange -> serve(exchange, true));
        this.server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/tsa";
    }

    void reset(Instant genTime, TestPki.Leaf unit) {
        this.behaviour = Behaviour.NORMAL;
        this.genTime = genTime;
        this.unit = unit;
        this.embedCertificates = true;
        this.raw = false;
        this.hits.set(0);
        this.nonces.clear();
        this.lastContentType = "";
        this.lastAccept = "";
        this.lastMethod = "";
    }

    @Override
    public void close() {
        server.stop(0);
        ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
    }

    // ---------------------------------------------------------------------------------------------- a token, no HTTP

    /** The DER of a token over {@code signatureValue} (its imprint is the digest {@code algorithm} of it), exactly as {@code unit} would issue it. */
    static byte[] tokenFor(byte[] signatureValue, TestPki.Leaf unit, Instant genTime, ASN1ObjectIdentifier algorithm, boolean embed) {
        try {
            String digestName = algorithm.equals(TSPAlgorithms.SHA1) ? "SHA-1" : "SHA-256";
            TimeStampRequestGenerator requests = new TimeStampRequestGenerator();
            requests.setCertReq(embed);
            TimeStampRequest request = requests.generate(algorithm, MessageDigest.getInstance(digestName).digest(signatureValue),
                    BigInteger.valueOf(7));
            return generator(unit, embed).generate(request, BigInteger.valueOf(SERIAL.incrementAndGet()), Date.from(genTime))
                    .getTimeStampToken().getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A token built WITHOUT {@code TimeStampTokenGenerator}, which refuses a unit certificate that is not a proper time stamping
     * one: a hand-made TSTInfo signed as CMS (content type id-ct-TSTInfo, signing-certificate-v2 as the signed reference), so a
     * test can put in front of {@code verify} a token a careless or hostile authority would issue.
     */
    static byte[] rawToken(byte[] imprint, ASN1ObjectIdentifier algorithm, BigInteger nonce, TestPki.Leaf unit, Instant genTime) {
        try {
            TSTInfo info = new TSTInfo(new ASN1ObjectIdentifier("1.2.3.4.5"), new MessageImprint(new AlgorithmIdentifier(algorithm), imprint),
                    new ASN1Integer(SERIAL.incrementAndGet()), new ASN1GeneralizedTime(Date.from(genTime)), null, null,
                    new ASN1Integer(nonce), null, null);
            byte[] certHash = MessageDigest.getInstance("SHA-256").digest(unit.cert().getEncoded());
            IssuerSerial issuerSerial = new IssuerSerial(
                    new GeneralNames(new GeneralName(X500Name.getInstance(unit.cert().getIssuerX500Principal().getEncoded()))),
                    new ASN1Integer(unit.cert().getSerialNumber()));
            SigningCertificateV2 reference = new SigningCertificateV2(
                    new ESSCertIDv2(new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), certHash, issuerSerial));
            ASN1EncodableVector signed = new ASN1EncodableVector();
            signed.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(reference)));
            // the default generator would write the machine's clock here, and BC insists it agrees with genTime
            signed.add(new Attribute(CMSAttributes.signingTime, new DERSet(new Time(Date.from(genTime)))));
            JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
            builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(signed)));
            SignerInfoGenerator signerInfo = builder.build(
                    new JcaContentSignerBuilder("SHA256withRSA").build(unit.keys().getPrivate()), unit.cert());
            CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
            generator.addSignerInfoGenerator(signerInfo);
            generator.addCertificates(new JcaCertStore(unit.chain()));
            CMSSignedData data = generator.generate(
                    new CMSProcessableByteArray(PKCSObjectIdentifiers.id_ct_TSTInfo, info.getEncoded(ASN1Encoding.DER)), true);
            return data.getEncoded(ASN1Encoding.DER);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The same, for a signature value: SHA-256 imprint. */
    static byte[] rawTokenFor(byte[] signatureValue, TestPki.Leaf unit, Instant genTime) {
        try {
            return rawToken(MessageDigest.getInstance("SHA-256").digest(signatureValue), TSPAlgorithms.SHA256, BigInteger.valueOf(7), unit, genTime);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static TimeStampResponseGenerator generator(TestPki.Leaf unit, boolean embed) throws Exception {
        DigestCalculator sha256 = new JcaDigestCalculatorProviderBuilder().build()
                .get(new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256));
        SignerInfoGenerator signerInfo = new JcaSimpleSignerInfoGeneratorBuilder()
                .build("SHA256withRSA", unit.keys().getPrivate(), unit.cert());
        TimeStampTokenGenerator tokens = new TimeStampTokenGenerator(signerInfo, sha256, new ASN1ObjectIdentifier("1.2.3.4.5"));
        if (embed) {
            tokens.addCertificates(new JcaCertStore(unit.chain()));
        }
        return new TimeStampResponseGenerator(tokens, TSPAlgorithms.ALLOWED);
    }

    // ---------------------------------------------------------------------------------------------- HTTP

    private void serve(HttpExchange exchange, boolean redirectTarget) throws IOException {
        try {
            hits.incrementAndGet();
            lastMethod = exchange.getRequestMethod();
            lastContentType = String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastAccept = String.valueOf(exchange.getRequestHeaders().getFirst("Accept"));
            Behaviour current = redirectTarget ? Behaviour.NORMAL : behaviour;
            switch (current) {
                case DOWN -> exchange.sendResponseHeaders(503, -1);
                case REDIRECT -> {
                    exchange.getResponseHeaders().add("Location", url() + "-real");
                    exchange.sendResponseHeaders(302, -1);
                }
                case GARBAGE -> respond(exchange, "this is not a time stamp reply".getBytes());
                case HUGE -> respond(exchange, new byte[2 * 1024 * 1024]);
                case HANG -> {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.sendResponseHeaders(503, -1);
                }
                default -> respond(exchange, answer(current, new TimeStampRequest(exchange.getRequestBody().readAllBytes())));
            }
        } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
        } finally {
            exchange.close();
        }
    }

    private byte[] answer(Behaviour current, TimeStampRequest request) throws Exception {
        nonces.add(request.getNonce());
        if (raw) {
            byte[] token = rawToken(request.getMessageImprintDigest(), request.getMessageImprintAlgOID(), request.getNonce(), unit, genTime);
            return new TimeStampResp(new PKIStatusInfo(PKIStatus.granted), ContentInfo.getInstance(token)).getEncoded(ASN1Encoding.DER);
        }
        TimeStampResponseGenerator responses = generator(unit, embedCertificates);
        if (current == Behaviour.REJECT) {
            return responses.generateFailResponse(PKIStatus.REJECTION, PKIFailureInfo.badAlg, "refused").getEncoded();
        }
        TimeStampRequest answered = request;
        if (current == Behaviour.WRONG_NONCE || current == Behaviour.OTHER_IMPRINT) {
            TimeStampRequestGenerator other = new TimeStampRequestGenerator();
            other.setCertReq(true);
            byte[] imprint = current == Behaviour.OTHER_IMPRINT
                    ? MessageDigest.getInstance("SHA-256").digest("something else".getBytes())
                    : request.getMessageImprintDigest();
            BigInteger nonce = current == Behaviour.WRONG_NONCE ? request.getNonce().add(BigInteger.ONE) : request.getNonce();
            answered = other.generate(TSPAlgorithms.SHA256, imprint, nonce);
        }
        return responses.generate(answered, BigInteger.valueOf(SERIAL.incrementAndGet()), Date.from(genTime)).getEncoded();
    }

    private static void respond(HttpExchange exchange, byte[] body) throws IOException {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }
}
