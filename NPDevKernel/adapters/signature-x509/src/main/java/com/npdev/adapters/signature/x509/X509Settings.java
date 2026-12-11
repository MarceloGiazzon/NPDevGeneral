package com.npdev.adapters.signature.x509;

import java.nio.file.Path;

/**
 * Where the {@code signature-x509} adapter finds its secrets (REG-384). Nothing here ever comes from the model: the
 * certificate, its password and the trust anchors live under the app's {@code secrets/signature} directory (one of the
 * three directories regeneration never deletes) or in the environment.
 *
 * @param pkcs12File          the {@code .pfx}/{@code .p12} holding ONE private key and its certificate chain
 * @param passwordFile        a file whose content is the .pfx password (a trailing line break is ignored)
 * @param environmentPassword the value of {@link #PASSWORD_ENVIRONMENT_VARIABLE}; when not blank it wins over the file
 * @param trustDir            a directory of {@code .crt/.cer/.pem/.der} certificates that are trusted roots or pinned certificates
 * @param revocation          whether and how revoked certificates are looked for ({@link RevocationSettings}); SOFT by default
 * @param timestamp           whether {@code sign} asks a time stamp authority for an RFC 3161 token ({@link TimestampSettings}); none by default
 * @param pdf                 what {@code sign} does with a PDF: write a PAdES signature into it (default) or a detached CMS ({@link PdfFormat})
 */
public record X509Settings(Path pkcs12File, Path passwordFile, String environmentPassword, Path trustDir,
                           RevocationSettings revocation, TimestampSettings timestamp, PdfFormat pdf) {

    public static final String PASSWORD_ENVIRONMENT_VARIABLE = "NPDEV_SIGNATURE_PASSWORD";

    public X509Settings {
        revocation = revocation == null ? RevocationSettings.defaults() : revocation;
        timestamp = timestamp == null ? TimestampSettings.none() : timestamp;
        pdf = pdf == null ? PdfFormat.PADES : pdf;
    }

    /** The settings of slice 3, a PDF signed as PAdES. */
    public X509Settings(Path pkcs12File, Path passwordFile, String environmentPassword, Path trustDir,
                        RevocationSettings revocation, TimestampSettings timestamp) {
        this(pkcs12File, passwordFile, environmentPassword, trustDir, revocation, timestamp, PdfFormat.PADES);
    }

    /** The settings of slice 2, with no time stamp. */
    public X509Settings(Path pkcs12File, Path passwordFile, String environmentPassword, Path trustDir, RevocationSettings revocation) {
        this(pkcs12File, passwordFile, environmentPassword, trustDir, revocation, TimestampSettings.none(), PdfFormat.PADES);
    }

    /** The settings of slice 1, with the default revocation policy. */
    public X509Settings(Path pkcs12File, Path passwordFile, String environmentPassword, Path trustDir) {
        this(pkcs12File, passwordFile, environmentPassword, trustDir, RevocationSettings.defaults(), TimestampSettings.none(),
                PdfFormat.PADES);
    }

    public X509Settings withRevocation(RevocationSettings other) {
        return new X509Settings(pkcs12File, passwordFile, environmentPassword, trustDir, other, timestamp, pdf);
    }

    public X509Settings withTimestamp(TimestampSettings other) {
        return new X509Settings(pkcs12File, passwordFile, environmentPassword, trustDir, revocation, other, pdf);
    }

    public X509Settings withPdf(PdfFormat other) {
        return new X509Settings(pkcs12File, passwordFile, environmentPassword, trustDir, revocation, timestamp, other);
    }

    /** The default layout under one directory: {@code certificate.pfx}, {@code certificate.pass}, {@code trust/}. */
    public static X509Settings inDirectory(Path directory, String environmentPassword) {
        return new X509Settings(
                directory.resolve("certificate.pfx"),
                directory.resolve("certificate.pass"),
                environmentPassword,
                directory.resolve("trust"),
                RevocationSettings.defaults(),
                TimestampSettings.none(),
                PdfFormat.PADES);
    }

    /** A record's own toString would print the password. */
    @Override
    public String toString() {
        return "X509Settings[pkcs12File=" + pkcs12File + ", passwordFile=" + passwordFile
                + ", environmentPassword=" + (environmentPassword == null || environmentPassword.isBlank() ? "unset" : "set")
                + ", trustDir=" + trustDir + ", revocation=" + revocation.mode()
                + ", timestamp=" + (timestamp.enabled() ? timestamp.url().getHost() : "none") + ", pdf=" + pdf + "]";
    }
}
