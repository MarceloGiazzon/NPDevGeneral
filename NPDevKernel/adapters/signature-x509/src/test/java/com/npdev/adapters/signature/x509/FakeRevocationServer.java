package com.npdev.adapters.signature.x509;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.X509CRLHolder;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509v2CRLBuilder;
import org.bouncycastle.cert.ocsp.BasicOCSPResp;
import org.bouncycastle.cert.ocsp.CertificateID;
import org.bouncycastle.cert.ocsp.CertificateStatus;
import org.bouncycastle.cert.ocsp.OCSPReq;
import org.bouncycastle.cert.ocsp.OCSPRespBuilder;
import org.bouncycastle.cert.ocsp.Req;
import org.bouncycastle.cert.ocsp.RespID;
import org.bouncycastle.cert.ocsp.RevokedStatus;
import org.bouncycastle.cert.ocsp.UnknownStatus;
import org.bouncycastle.cert.ocsp.jcajce.JcaBasicOCSPRespBuilder;
import org.bouncycastle.operator.DigestCalculator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A fake OCSP responder and CRL publisher on the loopback interface (REG-384 slice 2), one {@link Authority} per CA, each
 * with the behaviours a real one shows on a bad day: down, garbage, an enormous body, a hang, a redirect, an answer signed by a
 * stranger, an answer for another certificate, a stale answer, a delegated responder.
 */
final class FakeRevocationServer implements AutoCloseable {

    enum Behaviour { NORMAL, DOWN, GARBAGE, HUGE, HANG, REDIRECT }

    private final HttpServer server;
    private final Instant now;

    FakeRevocationServer(Instant now) throws IOException {
        this.now = now;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.start();
    }

    String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** One CA's responder at {@code /ocsp/<name>} and CRL at {@code /crl/<name>.crl}. */
    Authority authority(TestPki.Ca ca, String name) {
        Authority authority = new Authority(ca, name);
        server.createContext("/ocsp/" + name, exchange -> authority.serve(exchange, true, false));
        server.createContext("/crl/" + name + ".crl", exchange -> authority.serve(exchange, false, false));
        // where a REDIRECT points: a perfectly good answer, so a client that follows redirects would be given one
        server.createContext("/ocsp/" + name + "-real", exchange -> authority.serve(exchange, true, true));
        server.createContext("/crl/" + name + "-real.crl", exchange -> authority.serve(exchange, false, true));
        return authority;
    }

    @Override
    public void close() {
        server.stop(0);
        ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
    }

    final class Authority {
        private final TestPki.Ca ca;
        private final String name;
        final AtomicInteger ocspHits = new AtomicInteger();
        final AtomicInteger crlHits = new AtomicInteger();
        private final Map<BigInteger, Date> revoked = new HashMap<>();
        private final Map<BigInteger, Integer> reasons = new HashMap<>();
        private final Set<BigInteger> unknown = new HashSet<>();
        Behaviour ocsp = Behaviour.NORMAL;
        Behaviour crl = Behaviour.NORMAL;
        KeyPair ocspSigner;                       // null = the CA's own key
        List<X509Certificate> ocspCertificates;   // embedded in the answer (a delegated responder's certificate)
        KeyPair crlSigner;                        // null = the CA's own key
        Duration ocspStartsBefore = Duration.ofHours(1);   // thisUpdate = now - this
        Duration ocspValidFor = Duration.ofDays(1);        // nextUpdate = thisUpdate + this
        Duration crlStartsBefore = Duration.ofHours(1);
        Duration crlValidFor = Duration.ofDays(1);
        boolean answerForAnotherSerial;
        boolean crlWithDeltaIndicator;

        Authority(TestPki.Ca ca, String name) {
            this.ca = ca;
            this.name = name;
        }

        String ocspUrl() {
            return base() + "/ocsp/" + name;
        }

        String crlUrl() {
            return base() + "/crl/" + name + ".crl";
        }

        void revoke(X509Certificate certificate) {
            revoked.put(certificate.getSerialNumber(), Date.from(now.minusSeconds(3600)));
        }

        /** Revoked at {@code when} for {@code reason} (a CRLReason code: 1 keyCompromise, 5 cessationOfOperation ...). */
        void revoke(X509Certificate certificate, Instant when, int reason) {
            revoked.put(certificate.getSerialNumber(), Date.from(when));
            reasons.put(certificate.getSerialNumber(), reason);
        }

        void forgetRevocations() {
            revoked.clear();
            reasons.clear();
            unknown.clear();
        }

        void declareUnknown(X509Certificate certificate) {
            unknown.add(certificate.getSerialNumber());
        }

        /** Back to a healthy responder with no revocations (the PKI is shared by many tests). */
        void reset() {
            ocspHits.set(0);
            crlHits.set(0);
            revoked.clear();
            reasons.clear();
            unknown.clear();
            ocsp = Behaviour.NORMAL;
            crl = Behaviour.NORMAL;
            ocspSigner = null;
            ocspCertificates = null;
            crlSigner = null;
            ocspStartsBefore = Duration.ofHours(1);
            ocspValidFor = Duration.ofDays(1);
            crlStartsBefore = Duration.ofHours(1);
            crlValidFor = Duration.ofDays(1);
            answerForAnotherSerial = false;
            crlWithDeltaIndicator = false;
        }

        void serve(HttpExchange exchange, boolean isOcsp, boolean redirectTarget) throws IOException {
            try {
                (isOcsp ? ocspHits : crlHits).incrementAndGet();
                Behaviour behaviour = redirectTarget ? Behaviour.NORMAL : (isOcsp ? ocsp : crl);
                switch (behaviour) {
                    case DOWN -> exchange.sendResponseHeaders(503, -1);
                    case REDIRECT -> {
                        exchange.getResponseHeaders().add("Location", isOcsp ? ocspUrl() + "-real" : base() + "/crl/" + name + "-real.crl");
                        exchange.sendResponseHeaders(302, -1);
                    }
                    case GARBAGE -> respond(exchange, "this is not a revocation answer".getBytes());
                    case HUGE -> respond(exchange, new byte[2 * 1024 * 1024]);
                    case HANG -> {
                        sleepQuietly(5000);
                        exchange.sendResponseHeaders(503, -1);
                    }
                    default -> respond(exchange, isOcsp ? ocspAnswer(exchange.getRequestBody().readAllBytes()) : crlAnswer());
                }
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        }

        private void respond(HttpExchange exchange, byte[] body) throws IOException {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }

        private void sleepQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private byte[] ocspAnswer(byte[] requestBytes) throws Exception {
            OCSPReq request = new OCSPReq(requestBytes);
            Req first = request.getRequestList()[0];
            CertificateID asked = first.getCertID();
            BigInteger serial = asked.getSerialNumber();
            DigestCalculator sha1 = new JcaDigestCalculatorProviderBuilder().build().get(RespID.HASH_SHA1);
            CertificateID answered = answerForAnotherSerial
                    ? new CertificateID(sha1, new JcaX509CertificateHolder(ca.cert()), serial.add(BigInteger.ONE))
                    : asked;
            CertificateStatus status = CertificateStatus.GOOD;
            if (revoked.containsKey(serial)) {
                status = new RevokedStatus(revoked.get(serial), reasons.getOrDefault(serial, CRLReason.keyCompromise));
            } else if (unknown.contains(serial)) {
                status = new UnknownStatus();
            }
            KeyPair signer = ocspSigner != null ? ocspSigner : ca.keys();
            Date thisUpdate = Date.from(now.minus(ocspStartsBefore));
            Date nextUpdate = Date.from(now.minus(ocspStartsBefore).plus(ocspValidFor));
            JcaBasicOCSPRespBuilder builder = new JcaBasicOCSPRespBuilder(signer.getPublic(), sha1);
            builder.addResponse(answered, status, thisUpdate, nextUpdate);
            List<X509CertificateHolder> embedded = new ArrayList<>();
            if (ocspCertificates != null) {
                for (X509Certificate certificate : ocspCertificates) {
                    embedded.add(new JcaX509CertificateHolder(certificate));
                }
            }
            BasicOCSPResp basic = builder.build(
                    new JcaContentSignerBuilder("SHA256withRSA").build(signer.getPrivate()),
                    embedded.toArray(new X509CertificateHolder[0]), Date.from(now));
            return new OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, basic).getEncoded();
        }

        private byte[] crlAnswer() throws Exception {
            KeyPair signer = crlSigner != null ? crlSigner : ca.keys();
            Date thisUpdate = Date.from(now.minus(crlStartsBefore));
            JcaX509v2CRLBuilder builder = new JcaX509v2CRLBuilder(ca.cert(), thisUpdate);
            builder.setNextUpdate(Date.from(now.minus(crlStartsBefore).plus(crlValidFor)));
            for (Map.Entry<BigInteger, Date> entry : revoked.entrySet()) {
                builder.addCRLEntry(entry.getKey(), entry.getValue(), reasons.getOrDefault(entry.getKey(), CRLReason.keyCompromise));
            }
            if (crlWithDeltaIndicator) {
                builder.addExtension(Extension.deltaCRLIndicator, true, new ASN1Integer(1));
            }
            X509CRLHolder holder = builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(signer.getPrivate()));
            return holder.getEncoded();
        }
    }
}
