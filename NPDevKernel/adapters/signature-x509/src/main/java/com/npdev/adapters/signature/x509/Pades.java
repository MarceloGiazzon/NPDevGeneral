package com.npdev.adapters.signature.x509;

import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureVerdict;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.ExternalSigningSupport;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions;
import org.bouncycastle.asn1.ASN1InputStream;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PAdES: a signature written INTO a PDF (REG-384 slice 5), on PDFBox 2.0.x. It is the only class that touches PDF structure;
 * the CMS itself is {@link Cades}'s, the same detached CMS as everywhere, laid over the PDF's two signed byte ranges.
 *
 * <p><b>Sealing.</b> {@link #seal} adds ONE signature field to a PDF as an incremental update (every byte of the original
 * stays where it was, so a viewer that showed the original shows the same pages), reserves room for the CMS, hands the signed
 * bytes to the caller to sign, and writes the CMS into the reserved room. The result is read back and checked before it is
 * returned. A PDF that already carries a signature is refused: a second signature would leave the first covering a prefix of
 * the file, which {@link #extract} cannot judge.</p>
 *
 * <p><b>Reading.</b> {@link #extract} finds the signature of a PDF and the bytes it covers, and refuses everything it cannot
 * judge on its own: more than one signature (a counter-signature, a document time stamp), an encrypted file, a sub-filter
 * other than the detached CAdES / PKCS#7 ones. The two checks that matter for security: the signed ranges must reach the END
 * of the file (an incremental update appended after signing is a different document), and the bytes the ranges leave out must
 * be exactly the {@code /Contents} string the PDF parser sees (a signature-wrapping attack points the ranges at one hex string
 * and the reader at another). Nothing here says whether the signer is trusted: that is {@link ChainValidator}'s job.</p>
 *
 * <p><b>Not validated by anyone else yet.</b> The {@code PAdES-B-B} / {@code PAdES-B-T} labels name the format this code writes;
 * no PDF viewer and no external validator (the ITI's, for one) has opened a file it produced, only PDFBox and openssl have.</p>
 */
final class Pades {

    /** The label of a PAdES signature with no time stamp ({@code PAdES-B-B/RSA-SHA256}). */
    static final String LABEL_BB = "PAdES-B-B/";

    /** The label of a PAdES signature that carries an RFC 3161 time stamp token. */
    static final String LABEL_BT = "PAdES-B-T/";

    static final String SUB_FILTER_PADES = "ETSI.CAdES.detached";
    static final String SUB_FILTER_PKCS7 = "adbe.pkcs7.detached";

    private static final String PDF_TYPE = "application/pdf";

    /** Room kept in the signature for the CMS beyond the certificate chain (attributes, signature value, algorithm identifiers). */
    private static final int BASE_RESERVE = 4096;

    /** Extra room for a time stamp token and the authority's own certificates. */
    private static final int TOKEN_RESERVE = 24 * 1024;

    private Pades() {
    }

    static boolean ours(String algorithm) {
        return algorithm != null && (algorithm.startsWith(LABEL_BB) || algorithm.startsWith(LABEL_BT));
    }

    static String algorithmLabel(X509Certificate certificate, boolean stamped) {
        String cades = Cades.algorithmLabel(certificate, stamped);
        return (stamped ? LABEL_BT : LABEL_BB) + cades.substring(cades.indexOf('/') + 1);
    }

    /** A document the model passes as a PDF: a map with {@code contentBase64} whose {@code contentType} is {@code application/pdf}. */
    static boolean isPdf(Object document) {
        if (!(document instanceof Map<?, ?> map) || !(map.get("contentBase64") instanceof CharSequence)) {
            return false;
        }
        if (!(map.get("contentType") instanceof CharSequence type)) {
            return false;
        }
        String mime = type.toString();
        int semicolon = mime.indexOf(';');
        return PDF_TYPE.equals((semicolon < 0 ? mime : mime.substring(0, semicolon)).trim().toLowerCase(Locale.ROOT));
    }

    /** How much room to reserve for the CMS of a signature made with this chain. */
    static int reserveFor(List<X509Certificate> chain, boolean stamped) throws CertificateEncodingException {
        int total = BASE_RESERVE + (stamped ? TOKEN_RESERVE : 0);
        for (X509Certificate certificate : chain) {
            total += certificate.getEncoded().length;
        }
        return total;
    }

    /** Makes the CMS over the PDF's signed bytes. */
    interface CmsFactory {
        byte[] create(byte[] signedContent) throws Exception;
    }

    /** A signed PDF, the bytes its signature covers, and the CMS that sits in it. */
    record Sealed(byte[] pdf, byte[] signedContent, byte[] cms) {
    }

    private static final class TooSmall extends Exception {
        private static final long serialVersionUID = 1L;
        private final int needed;

        TooSmall(int needed) {
            super("the signature needs " + needed + " bytes");
            this.needed = needed;
        }
    }

    /**
     * Signs {@code pdf}. {@code reserve} bytes are kept for the CMS; when the CMS turns out larger (a time stamp authority with a
     * long chain) the PDF is prepared again with room for it, once. {@link SignatureException} (SIGNATURE_ARGS_INVALID) for a
     * document that is not a PDF this adapter can sign; whatever {@code cms} throws is passed on untouched.
     */
    static Sealed seal(byte[] pdf, String signerName, Instant signingTime, int reserve, CmsFactory cms) throws Exception {
        int size = reserve;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return sealOnce(pdf, signerName, signingTime, size, cms);
            } catch (TooSmall tooSmall) {
                size = tooSmall.needed + 1024;
            }
        }
        throw new IOException("the signature does not fit the room reserved for it in the PDF");
    }

    private static Sealed sealOnce(byte[] pdf, String signerName, Instant signingTime, int size, CmsFactory factory) throws Exception {
        PDDocument document = load(pdf);
        try (document; SignatureOptions options = new SignatureOptions()) {
            if (document.isEncrypted()) {
                throw SignatureException.args("the PDF is encrypted: an encrypted PDF cannot be signed here");
            }
            if (!document.getSignatureDictionaries().isEmpty()) {
                throw SignatureException.args("the PDF already carries a signature: signing it again would be a second signature "
                        + "that this adapter cannot verify");
            }
            PDSignature signature = new PDSignature();
            signature.setFilter(PDSignature.FILTER_ADOBE_PPKLITE);
            signature.setSubFilter(COSName.getPDFName(SUB_FILTER_PADES));
            signature.setName(signerName);
            signature.setSignDate(GregorianCalendar.from(signingTime.atZone(ZoneOffset.UTC)));
            options.setPreferredSignatureSize(size);
            document.addSignature(signature, options);

            ByteArrayOutputStream out = new ByteArrayOutputStream(pdf.length + size * 2 + 4096);
            ExternalSigningSupport external = document.saveIncrementalForExternalSigning(out);
            byte[] content = external.getContent().readAllBytes();
            byte[] cms = factory.create(content);
            if (cms.length > size) {
                throw new TooSmall(cms.length);
            }
            external.setSignature(cms);
            byte[] signed = out.toByteArray();
            checkReadBack(signed, content, cms);
            return new Sealed(signed, content, cms);
        }
    }

    /** What was written must read back as exactly what was signed: one signature, the same CMS, the same bytes, ending at the file's end. */
    private static void checkReadBack(byte[] signed, byte[] content, byte[] cms) throws IOException {
        try {
            Embedded back = extract(signed);
            if (!Arrays.equals(back.cms(), cms) || !Arrays.equals(back.signedContent(), content)) {
                throw new IOException("the signed PDF does not read back as what was signed");
            }
        } catch (Cades.Rejection e) {
            throw new IOException("the signed PDF cannot be read back: " + e.getMessage(), e);
        }
    }

    /** The one signature of a PDF: its CMS, the bytes it covers, how it is filed and the signing time its dictionary names. */
    record Embedded(byte[] cms, byte[] signedContent, String subFilter, String claimedSigningTime) {
    }

    /**
     * The signature of {@code pdf}, or why it cannot be judged: a {@link Cades.Rejection} whose reason is {@code BAD_SIGNATURE}
     * (not a readable PDF, no signature, a signature that is not what it says), {@code DIGEST_MISMATCH} (the signature does not
     * reach the end of the file: something was added after it) or {@code ALGORITHM_UNSUPPORTED} (a layout this adapter does not
     * judge).
     */
    static Embedded extract(byte[] pdf) throws Cades.Rejection {
        try (PDDocument document = load(pdf)) {
            if (document.isEncrypted()) {
                throw new Cades.Rejection(SignatureVerdict.ALGORITHM_UNSUPPORTED, "an encrypted PDF is not judged here");
            }
            List<PDSignature> found = document.getSignatureDictionaries();
            if (found.isEmpty()) {
                throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the PDF carries no signature");
            }
            if (found.size() > 1) {
                throw new Cades.Rejection(SignatureVerdict.ALGORITHM_UNSUPPORTED,
                        "the PDF carries " + found.size() + " signatures: only a PDF with exactly one is judged");
            }
            return embedded(pdf, found.get(0));
        } catch (SignatureException e) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the document is not a readable PDF");
        } catch (IOException | RuntimeException | StackOverflowError e) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature of the PDF cannot be read");
        }
    }

    private static Embedded embedded(byte[] pdf, PDSignature signature) throws Cades.Rejection {
        String subFilter = signature.getSubFilter();
        if (!SUB_FILTER_PADES.equals(subFilter) && !SUB_FILTER_PKCS7.equals(subFilter)) {
            throw new Cades.Rejection(SignatureVerdict.ALGORITHM_UNSUPPORTED,
                    "the PDF signature is filed as '" + subFilter + "': only a detached CAdES or PKCS#7 one is judged");
        }
        int[] range = signature.getByteRange();
        if (range == null || range.length != 4 || range[0] != 0 || range[1] < 0 || range[2] < 0 || range[3] < 0) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the PDF signature has no valid byte range");
        }
        long first = range[1];
        long second = range[2];
        long length = range[3];
        if (second < first + 2 || second + length > pdf.length) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the PDF signature's byte range does not fit the file");
        }
        if (second + length != pdf.length) {
            // bytes after the signed range: an incremental update that the signature never saw (or a second signature)
            throw new Cades.Rejection(SignatureVerdict.DIGEST_MISMATCH, "the file continues after the part the signature covers");
        }
        byte[] gap = hexString(pdf, (int) first, (int) second);
        if (!Arrays.equals(gap, signature.getContents())) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE,
                    "the bytes the signature leaves out are not the signature the PDF names");
        }
        byte[] cms = derPrefix(gap);
        byte[] content = new byte[(int) (first + length)];
        System.arraycopy(pdf, 0, content, 0, (int) first);
        System.arraycopy(pdf, (int) second, content, (int) first, (int) length);
        String claimed = "";
        try {
            if (signature.getSignDate() != null) {
                claimed = signature.getSignDate().toInstant().toString();
            }
        } catch (RuntimeException e) {
            claimed = "";
        }
        return new Embedded(cms, content, subFilter, claimed);
    }

    /** The bytes of the hexadecimal string {@code <...>} that fills {@code pdf[from, to)} exactly; PDF white space inside it is ignored. */
    private static byte[] hexString(byte[] pdf, int from, int to) throws Cades.Rejection {
        if (pdf[from] != '<' || pdf[to - 1] != '>') {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the bytes the signature leaves out are not a hexadecimal string");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((to - from) / 2);
        int pending = -1;
        for (int i = from + 1; i < to - 1; i++) {
            int c = pdf[i];
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\f' || c == 0) {
                continue;
            }
            int digit = Character.digit(c, 16);
            if (digit < 0 || c > 'f') {
                throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the bytes the signature leaves out hold more than a signature");
            }
            if (pending < 0) {
                pending = digit;
            } else {
                out.write(pending << 4 | digit);
                pending = -1;
            }
        }
        if (pending >= 0) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature's hexadecimal string has an odd length");
        }
        return out.toByteArray();
    }

    /** The ASN.1 object at the start of {@code padded}, with only zero padding after it (the room a signer reserves and does not fill). */
    private static byte[] derPrefix(byte[] padded) throws Cades.Rejection {
        ByteArrayInputStream in = new ByteArrayInputStream(padded);
        try (ASN1InputStream asn1 = new ASN1InputStream(in, padded.length)) {
            if (asn1.readObject() == null) {
                throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the PDF holds no signature value");
            }
        } catch (IOException | RuntimeException e) {
            throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the PDF's signature value is not a CMS signature");
        }
        int used = padded.length - in.available();
        for (int i = used; i < padded.length; i++) {
            if (padded[i] != 0) {
                throw new Cades.Rejection(SignatureVerdict.BAD_SIGNATURE, "the signature value is followed by data");
            }
        }
        return Arrays.copyOf(padded, used);
    }

    /** The common name of a certificate's subject (the whole subject when it has none): what a viewer shows as the signer. */
    static String nameOf(X509Certificate certificate) {
        try {
            RDN[] names = X500Name.getInstance(certificate.getSubjectX500Principal().getEncoded()).getRDNs(BCStyle.CN);
            if (names.length > 0) {
                return IETFUtils.valueToString(names[0].getFirst().getValue());
            }
        } catch (RuntimeException e) {
            // fall through to the whole subject
        }
        return certificate.getSubjectX500Principal().getName();
    }

    private static PDDocument load(byte[] pdf) {
        try {
            return PDDocument.load(pdf);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            throw SignatureException.args("the document says it is a PDF, but it is not a PDF that can be read");
        }
    }
}
