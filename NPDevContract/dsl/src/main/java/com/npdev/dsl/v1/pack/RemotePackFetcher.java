package com.npdev.dsl.v1.pack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * PK-5 steps 1+2+4 ("Distribution", {@code PACK-ROADMAP.md} card PK-5): fetches a {@link
 * PackCoordinate} into the local content-addressed {@link PackCache}. The ONLY call site allowed to
 * invoke {@link #fetch} with {@link NetworkPolicy#ALLOWED} is {@code PackAddMain}/{@code
 * PackUpdateMain} (via {@code PackDependencyGraphWalker}'s CLI entry point) -- the real generate/
 * validate path never calls this class at all, which is the stronger of the two guarantees the card
 * asks for ("a future edit cannot quietly reintroduce a fetch"); {@link NetworkPolicy#requireAllowed}
 * is the mechanical backstop for the weaker case (some future caller passing the wrong policy).
 *
 * <p><b>Git substrate: fully implemented, real, and live-verified</b> ({@code
 * RemotePackFetcherGitLiveTest}) -- shells out to the system {@code git} binary
 * ({@code git clone --branch <tag> --depth 1}, partial and sparse when the pack is a subdirectory: see
 * {@link #checkOut}), which is already a hard runtime dependency of this repository's own tooling.
 * {@code file://} is a first-class transport (not a test-only shim) precisely because it lets the whole
 * two-phase fetch->cache->offline-read pipeline be proven end to end with a real {@code git clone} and zero
 * network I/O.
 *
 * <p><b>OCI substrate: fully implemented</b> -- uses a minimal OCI Distribution API v2 HTTP client
 * ({@link OciDistributionClient}) built on {@code java.net.http.HttpClient}, with Bearer token
 * authentication (the realm/service/scope challenge-response dance), HTTPS and a SHA-256 digest check of what is
 * received (see that class). The blob format is a zip file containing the pack tree. Verified end-to-end against a test-only fake registry
 * ({@code FakeOciRegistry}) that exercises the full fetch->cache->offline-read pipeline.
 */
public final class RemotePackFetcher {

    private RemotePackFetcher() {
    }

    public record FetchResult(String digestHex, Path packJson) {
    }

    public static FetchResult fetch(PackCoordinate coordinate, NetworkPolicy policy, PackCache cache) throws IOException {
        policy.requireAllowed("fetch pack from " + describe(coordinate));

        if (coordinate instanceof GitCoordinate git) {
            return fetchGit(git, cache);
        }
        if (coordinate instanceof OciCoordinate oci) {
            return fetchOci(oci, cache);
        }
        throw new IllegalStateException("unreachable: unknown PackCoordinate implementation " + coordinate.getClass());
    }

    private static String describe(PackCoordinate coordinate) {
        return coordinate.raw();
    }

    private static FetchResult fetchGit(GitCoordinate git, PackCache cache) throws IOException {
        Path tempClone = Files.createTempDirectory("npdev-pack-fetch-");
        try {
            checkOut(git, tempClone);

            Path packSourceDir = git.subpath().isEmpty() ? tempClone : tempClone.resolve(git.subpath());
            if (!Files.isDirectory(packSourceDir)) {
                throw new IOException("git coordinate's subpath does not exist after clone: '" + git.subpath()
                        + "' under " + git.fullUrl() + "@" + git.tag());
            }
            if (!Files.isRegularFile(packSourceDir.resolve("pack.json"))) {
                throw new IOException("git coordinate resolves to a directory with no pack.json: " + packSourceDir);
            }

            String digestHex = cache.store(packSourceDir);
            Path verifiedPackJson = cache.read(digestHex);
            return new FetchResult(digestHex, verifiedPackJson);
        } finally {
            PackCache.deleteTree(tempClone);
        }
    }

    /** {@code file://} URLs (including the Windows-drive-letter shape {@code file:///D:/x/y}) round
     *  trip through {@link URI}/{@link Path} more reliably than manual string surgery on the leading
     *  slash a Windows path picks up after {@code file://}. */
    private static String filePathFor(GitCoordinate git) throws IOException {
        try {
            return Path.of(new URI(git.fullUrl())).toString();
        } catch (URISyntaxException | IllegalArgumentException malformed) {
            throw new IOException("git+file:// coordinate is not a valid local path: " + git.fullUrl(), malformed);
        }
    }

    /**
     * Clones {@code git} at its tag into {@code dest} with only what the coordinate needs: for a pack inside a
     * repository, a shallow partial clone whose checkout is that directory (plus the files of its parent directories,
     * which git's sparse checkout always includes). A catalog repository holds every pack and its web site; none of
     * that is read. The cache digest covers the pack's own directory alone, so what else is on disk cannot change it.
     * A server without partial clone support ignores the filter and sends the whole shallow tree.
     */
    static void checkOut(GitCoordinate git, Path dest) throws IOException {
        String source = "file".equals(git.transport()) ? filePathFor(git) : git.fullUrl();
        String subpath = git.subpath().isEmpty()
                ? "" : Path.of(git.subpath()).normalize().toString().replace('\\', '/');
        List<String> clone = new ArrayList<>(List.of("clone", "--quiet", "--branch", git.tag(), "--depth", "1"));
        if (!subpath.isEmpty()) {
            clone.addAll(List.of("--filter=blob:none", "--sparse"));
        }
        clone.addAll(List.of(source, dest.toString()));
        runGit("clone", source + "@" + git.tag(), clone);
        refuseLinks(dest, subpath, source + "@" + git.tag());
        if (!subpath.isEmpty()) {
            runGit("sparse-checkout", source + "@" + git.tag(),
                    List.of("-C", dest.toString(), "sparse-checkout", "set", "--", subpath));
        }
    }

    /** A link as {@code git ls-files --stage} lists it: mode 120000, object, stage, tab, path. */
    private static final Pattern STAGED_LINK = Pattern.compile("120000 [0-9a-f]+ [0-3]\t(.+)\\z", Pattern.DOTALL);

    /**
     * A link in a pack points wherever its author chose, so copying the pack into the cache could read any file of this
     * computer: a pack holds plain files only. Judged by what git recorded, which also holds where a checkout writes a
     * link as a plain file. A link inside the pack's directory or on the way to it refuses the fetch; one elsewhere in
     * the same repository is not this pack's business.
     */
    private static void refuseLinks(Path clone, String subpath, String what) throws IOException {
        String listed = runGit("ls-files", what, List.of("-C", clone.toString(), "ls-files", "--stage", "-z"));
        String pack = subpath.isEmpty() ? "" : (subpath + "/").toLowerCase(Locale.ROOT);
        for (String entry : listed.split("\0")) {
            Matcher link = STAGED_LINK.matcher(entry);
            if (!link.find()) {
                continue;
            }
            String path = (link.group(1) + "/").toLowerCase(Locale.ROOT);
            if (path.startsWith(pack) || pack.startsWith(path)) {
                throw new IOException("the pack at " + what + " contains a link ('" + link.group(1)
                        + "'), which is refused: a pack holds plain files only");
            }
        }
    }

    /** Runs git with line-ending conversion off: the digest is over the committed bytes, so an {@code npdev.lock}
     *  written on Windows ({@code core.autocrlf=true} by default) holds on Linux and the other way round. Returns what
     *  git printed. */
    private static String runGit(String verb, String what, List<String> arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.autocrlf=false", "-c", "core.eol=lf"));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException cannotStart) {
            throw new IOException("could not start 'git': " + cannotStart.getMessage(), cannotStart);
        }
        String output;
        try {
            output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            boolean finished = process.waitFor(120, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("git " + verb + " timed out after 120s for " + what);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("git " + verb + " was interrupted: " + what, interrupted);
        }
        if (process.exitValue() != 0) {
            throw new IOException("git " + verb + " failed (exit " + process.exitValue() + ") for " + what
                    + ": " + output.trim());
        }
        return output;
    }

    private static FetchResult fetchOci(OciCoordinate oci, PackCache cache) throws IOException {
        String registryBaseUrl = OciDistributionClient.baseUrlFor(oci.registry());
        OciDistributionClient client = new OciDistributionClient();

        String manifestJson = client.fetchManifest(registryBaseUrl, oci.repository(), oci.reference());
        ObjectMapper mapper = new ObjectMapper();
        JsonNode manifest = mapper.readTree(manifestJson);
        JsonNode layers = manifest.get("layers");
        if (layers == null || !layers.isArray() || layers.isEmpty()) {
            throw new IOException("OCI manifest has no layers: " + oci);
        }
        String layerDigest = layers.get(0).get("digest").asText();

        byte[] blob = client.fetchBlob(registryBaseUrl, oci.repository(), layerDigest);

        Path tempExtract = Files.createTempDirectory("npdev-pack-oci-");
        try {
            extractZip(blob, tempExtract);

            Path packJson = tempExtract.resolve("pack.json");
            if (!Files.isRegularFile(packJson)) {
                throw new IOException("OCI blob does not contain a pack.json at its root: " + oci);
            }

            String digestHex = cache.store(tempExtract);
            Path verifiedPackJson = cache.read(digestHex);
            return new FetchResult(digestHex, verifiedPackJson);
        } finally {
            PackCache.deleteTree(tempExtract);
        }
    }

    private static void extractZip(byte[] zipData, Path destDir) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipData))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path outPath = destDir.resolve(entry.getName()).normalize();
                if (!outPath.startsWith(destDir)) {
                    throw new IOException("zip entry outside target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    Files.createDirectories(outPath.getParent());
                    Files.copy(zis, outPath);
                }
                zis.closeEntry();
            }
        }
    }
}
