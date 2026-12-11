package com.npdev.adapters.signature.x509;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The trust anchors of one app: every certificate in the trust directory (REG-384). The directory decides which
 * roots THIS APP trusts (for example roots the operator downloaded from ICP-Brasil, a certificate taken from an EU trusted list
 * or a private CA): the adapter has no list of its own and makes no claim about any jurisdiction. A file named like a certificate that holds none, and a directory
 * that cannot be listed, are {@code SIGNATURE_KEY_UNAVAILABLE} -- loud, like a half-present key pair, so an anchor the
 * operator meant to add is never silently missing (files with other names, such as a README, are not looked at). The
 * directory is re-read when a file in it changes.
 *
 * <p><b>The folder is the classification</b> (slice 4). A certificate directly in the trust directory is a
 * {@link Jurisdiction#GENERAL} anchor; one in the {@code icp-brasil/} subfolder is an ICP-Brasil root, one in the
 * {@code eu/} subfolder an anchor taken from an EU trusted list. All three are trusted alike for the chain; the folder only
 * decides how a verdict may NAME the signature ({@link SignatureLevels}). The operator, not the adapter, says which roots
 * are ICP-Brasil: a certificate that is in two folders is refused, and any other subfolder is not read.</p>
 *
 * <p><b>Time stamp authorities</b> (slice 3). A certificate in the {@code tsa/} subfolder is trusted ONLY to vouch for a time
 * stamp token, never as the root of a signer's chain: the anchors above also vouch for tokens (an ICP-Brasil root issues the
 * certificates of the accredited time stamp authorities, from the author's knowledge), but a free authority's root put in {@code tsa/} does not become
 * a root for signatures. {@link #anchors()} are the signers' anchors, {@link #timestampAnchors()} those plus the {@code tsa/} ones.</p>
 */
final class TrustStore {

    /** Which folder an anchor was found in; the only thing that can make a verdict claim a qualified level. */
    enum Jurisdiction { GENERAL, ICP_BRASIL, EU, TIMESTAMP }

    static final String ICP_BRASIL_FOLDER = "icp-brasil";
    static final String EU_FOLDER = "eu";
    static final String TIMESTAMP_FOLDER = "tsa";

    private static final List<String> EXTENSIONS = List.of(".crt", ".cer", ".pem", ".der");

    private final Path directory;
    private Map<X509Certificate, Jurisdiction> cached = Map.of();
    private List<X509Certificate> cachedAnchors = List.of();
    private List<X509Certificate> cachedTimestampAnchors = List.of();
    private String cachedStamp = "";

    TrustStore(Path directory) {
        this.directory = directory;
    }

    /** The roots and pinned certificates a SIGNER's chain may end at (everything but the {@code tsa/} folder). */
    synchronized List<X509Certificate> anchors() {
        refresh();
        return cachedAnchors;
    }

    /** What may vouch for a time stamp token: the signers' anchors plus the certificates in {@code tsa/}. */
    synchronized List<X509Certificate> timestampAnchors() {
        refresh();
        return cachedTimestampAnchors;
    }

    /** The jurisdiction folder the anchor came from; anything not in the trust directory (the app's own certificate) is GENERAL. */
    synchronized Jurisdiction jurisdictionOf(X509Certificate anchor) {
        refresh();
        return cached.getOrDefault(anchor, Jurisdiction.GENERAL);
    }

    private void refresh() {
        if (directory == null || !Files.isDirectory(directory)) {
            cached = Map.of();
            cachedAnchors = List.of();
            cachedTimestampAnchors = List.of();
            cachedStamp = "";
            return;
        }
        Map<Jurisdiction, List<Path>> files = new LinkedHashMap<>();
        files.put(Jurisdiction.GENERAL, certificateFiles(directory));
        files.put(Jurisdiction.ICP_BRASIL, certificateFiles(directory.resolve(ICP_BRASIL_FOLDER)));
        files.put(Jurisdiction.EU, certificateFiles(directory.resolve(EU_FOLDER)));
        files.put(Jurisdiction.TIMESTAMP, certificateFiles(directory.resolve(TIMESTAMP_FOLDER)));
        String stamp = stampOf(files);
        if (stamp.equals(cachedStamp)) {
            return;
        }
        Map<X509Certificate, Jurisdiction> loaded = new LinkedHashMap<>();
        for (Map.Entry<Jurisdiction, List<Path>> folder : files.entrySet()) {
            for (Path file : folder.getValue()) {
                for (X509Certificate certificate : parse(file)) {
                    Jurisdiction earlier = loaded.putIfAbsent(certificate, folder.getKey());
                    if (earlier != null && earlier != folder.getKey()) {
                        throw Pkcs12Credential.unavailable("the certificate in '" + file.getFileName() + "' is in two trust folders ("
                                + earlier.name().toLowerCase(Locale.ROOT) + " and " + folder.getKey().name().toLowerCase(Locale.ROOT)
                                + "): an anchor belongs to exactly one jurisdiction", null);
                    }
                }
            }
        }
        cached = Collections.unmodifiableMap(loaded);
        cachedTimestampAnchors = List.copyOf(loaded.keySet());
        List<X509Certificate> signerAnchors = new ArrayList<>();
        for (Map.Entry<X509Certificate, Jurisdiction> entry : loaded.entrySet()) {
            if (entry.getValue() != Jurisdiction.TIMESTAMP) {
                signerAnchors.add(entry.getKey());
            }
        }
        cachedAnchors = List.copyOf(signerAnchors);
        cachedStamp = stamp;
    }

    private static List<Path> certificateFiles(Path folder) {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(folder)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isRegularFile(entry) && EXTENSIONS.stream().anyMatch(name::endsWith)) {
                    files.add(entry);
                }
            }
        } catch (IOException e) {
            throw Pkcs12Credential.unavailable("the trust directory cannot be listed", e);
        }
        Collections.sort(files);
        return files;
    }

    private static String stampOf(Map<Jurisdiction, List<Path>> folders) {
        StringBuilder stamp = new StringBuilder();
        for (Map.Entry<Jurisdiction, List<Path>> folder : folders.entrySet()) {
            stamp.append(folder.getKey()).append('{');
            for (Path file : folder.getValue()) {
                try {
                    stamp.append(file.getFileName()).append(':').append(Files.size(file)).append(':')
                            .append(Files.getLastModifiedTime(file).toMillis()).append(';');
                } catch (IOException e) {
                    stamp.append(file.getFileName()).append(":unreadable;");
                }
            }
            stamp.append('}');
        }
        return stamp.toString();
    }

    private static List<X509Certificate> parse(Path file) {
        String name = file.getFileName().toString();
        try (InputStream in = Files.newInputStream(file)) {
            List<X509Certificate> out = new ArrayList<>();
            for (java.security.cert.Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                if (certificate instanceof X509Certificate x509) {
                    out.add(x509);
                }
            }
            if (out.isEmpty()) {
                throw Pkcs12Credential.unavailable("the trust file '" + name + "' holds no certificate", null);
            }
            return out;
        } catch (IOException | CertificateException e) {
            throw Pkcs12Credential.unavailable("the trust file '" + name + "' cannot be read as a certificate", e);
        }
    }
}
