package com.npdev.adapters.signature.x509;

import com.npdev.kernel.ports.SignatureVerdict;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.asn1.x509.CertificatePolicies;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.PolicyInformation;
import org.bouncycastle.asn1.x509.qualified.ETSIQCObjectIdentifiers;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;

import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What a verdict may CALL a signature (REG-384 slice 4): a classification of the signer's certificate and of the anchor its
 * chain ended at, never a legal opinion. It is only asked of a chain that is already trusted, so a name here can never lift
 * an untrusted signature.
 *
 * <ul>
 *   <li>{@code ICP_BRASIL_CHAIN}: the anchor is in the operator's {@code icp-brasil/} folder AND the certificate carries an
 *       ICP-Brasil certificate policy (an OID under {@value #ICP_BRASIL_POLICY_ARC}). A private CA whose certificate happens
 *       to carry such an OID, but whose root was not put in that folder, is only {@code ADVANCED}.</li>
 *   <li>{@code EU_QUALIFIED_CHAIN}: the anchor is in the operator's {@code eu/} folder AND the certificate says it is a qualified
 *       certificate (QcCompliance), for electronic signatures (QcType esign, when a type is stated), whose key is on a
 *       qualified signature creation device (QcSSCD).</li>
 *   <li>{@code ADVANCED}: any other trusted chain, including the app's own pinned certificate. Whether anybody accepts
 *       it as an "advanced" signature is for them to decide; this code makes no claim about it.</li>
 * </ul>
 *
 * When a certificate's statements cannot be read, the answer is the LOWER level: a doubt never raises a signature.
 * The ICP-Brasil policy arc is from the author's knowledge of DOC-ICP-04 and is NOT confirmed against any real ICP-Brasil certificate.
 */
final class SignatureLevels {

    static final String ICP_BRASIL_POLICY_ARC = "2.16.76.1.2.";

    private static final Logger LOG = Logger.getLogger(SignatureLevels.class.getName());

    private SignatureLevels() {
    }

    static String classify(X509Certificate signer, TrustStore.Jurisdiction anchorFolder) {
        if (anchorFolder == TrustStore.Jurisdiction.ICP_BRASIL && carriesIcpBrasilPolicy(signer)) {
            return SignatureVerdict.LEVEL_ICP_BRASIL_CHAIN;
        }
        if (anchorFolder == TrustStore.Jurisdiction.EU && isQualifiedForSignatures(signer)) {
            return SignatureVerdict.LEVEL_EU_QUALIFIED_CHAIN;
        }
        return SignatureVerdict.LEVEL_ADVANCED;
    }

    private static boolean carriesIcpBrasilPolicy(X509Certificate certificate) {
        try {
            Extension extension = new JcaX509CertificateHolder(certificate).getExtension(Extension.certificatePolicies);
            if (extension == null) {
                return false;
            }
            for (PolicyInformation policy : CertificatePolicies.getInstance(extension.getParsedValue()).getPolicyInformation()) {
                if (policy.getPolicyIdentifier().getId().startsWith(ICP_BRASIL_POLICY_ARC)) {
                    return true;
                }
            }
            return false;
        } catch (CertificateEncodingException | RuntimeException e) {
            return unreadable("certificate policies", certificate, e);
        }
    }

    private static boolean isQualifiedForSignatures(X509Certificate certificate) {
        try {
            Extension extension = new JcaX509CertificateHolder(certificate).getExtension(Extension.qCStatements);
            if (extension == null) {
                return false;
            }
            Set<ASN1ObjectIdentifier> statements = new HashSet<>();
            Set<ASN1ObjectIdentifier> types = new HashSet<>();
            for (ASN1Encodable item : ASN1Sequence.getInstance(extension.getParsedValue())) {
                ASN1Sequence statement = ASN1Sequence.getInstance(item);
                ASN1ObjectIdentifier id = ASN1ObjectIdentifier.getInstance(statement.getObjectAt(0));
                statements.add(id);
                if (ETSIQCObjectIdentifiers.id_etsi_qcs_QcType.equals(id) && statement.size() > 1) {
                    for (ASN1Encodable type : ASN1Sequence.getInstance(statement.getObjectAt(1))) {
                        types.add(ASN1ObjectIdentifier.getInstance(type));
                    }
                }
            }
            boolean typeOk = types.isEmpty() || types.contains(ETSIQCObjectIdentifiers.id_etsi_qct_esign);
            return statements.contains(ETSIQCObjectIdentifiers.id_etsi_qcs_QcCompliance)
                    && statements.contains(ETSIQCObjectIdentifiers.id_etsi_qcs_QcSSCD)
                    && typeOk;
        } catch (CertificateEncodingException | RuntimeException e) {
            return unreadable("qualified-certificate statements", certificate, e);
        }
    }

    /** An extension that cannot be read lowers the level (never raises it) and is said so, so the operator can look at the certificate. */
    private static boolean unreadable(String what, X509Certificate certificate, Exception e) {
        LOG.log(Level.WARNING, "signature-x509: the " + what + " of '" + certificate.getSubjectX500Principal().getName()
                + "' cannot be read; the signature is classified one level lower", e);
        return false;
    }
}
