package com.npdev.dsl.v1.pack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PK-5 steps 1+2+3+4: a REAL, LIVE proof of the git substrate -- an actual local git repository on
 * disk, cloned by the real {@code git} binary via {@code git+file://}, with zero network I/O. This
 * is the live-fetch proof the task's own scope explicitly recommends in place of touching a real
 * registry: {@code file://} exercises the exact same {@link RemotePackFetcher}/{@link PackCache}
 * code path a {@code git+https://} fetch would, the only difference being the transport git itself
 * uses underneath -- so this genuinely proves the fetch->digest->cache pipeline end to end, not just
 * the coordinate grammar (which {@code PackCoordinateTest} already covers in isolation).
 *
 * <p>Requires a real {@code git} binary on PATH -- already a hard dependency of this repository's
 * own tooling and CI (checkout itself needs it), so no new environment requirement is introduced.
 */
class RemotePackFetcherGitLiveTest {

    @TempDir
    Path work;

    @Test
    void fetchesAPackFromTheRepoRoot() throws Exception {
        Path repo = initRepo(work.resolve("repo-root"));
        Files.writeString(repo.resolve("pack.json"), "{\"pack\":\"identity\",\"version\":\"2.1.0\"}");
        commitAndTag(repo, "v2.1.0");

        PackCache cache = new PackCache(work.resolve("cache"));
        RemotePackFetcher.FetchResult result = RemotePackFetcher.fetch(
                PackCoordinate.parse(fileCoordinate(repo, "", "v2.1.0")), NetworkPolicy.ALLOWED, cache);

        assertEquals("{\"pack\":\"identity\",\"version\":\"2.1.0\"}", Files.readString(result.packJson()));
        assertTrue(cache.has(result.digestHex()));
    }

    @Test
    void fetchesAPackFromASubpathInsideAMonorepo() throws Exception {
        Path repo = initRepo(work.resolve("monorepo"));
        Files.createDirectories(repo.resolve("packs").resolve("billing"));
        Files.writeString(repo.resolve("packs").resolve("billing").resolve("pack.json"),
                "{\"pack\":\"billing\",\"version\":\"1.0.0\"}");
        // Also add a decoy file at the repo root so a wrong (root-not-subpath) resolution would be
        // caught immediately by a missing/incorrect pack.json.
        Files.writeString(repo.resolve("README.md"), "not a pack");
        commitAndTag(repo, "v1.0.0");

        PackCache cache = new PackCache(work.resolve("cache"));
        RemotePackFetcher.FetchResult result = RemotePackFetcher.fetch(
                PackCoordinate.parse(fileCoordinate(repo, "packs/billing", "v1.0.0")), NetworkPolicy.ALLOWED, cache);

        assertEquals("{\"pack\":\"billing\",\"version\":\"1.0.0\"}", Files.readString(result.packJson()));
    }

    @Test
    void checksOutOnlyThePackDirectoryOfAMonorepo() throws Exception {
        Path repo = initRepo(work.resolve("monorepo-partial"));
        Files.createDirectories(repo.resolve("packs/billing/fragments"));
        Files.createDirectories(repo.resolve("packs/other"));
        Files.createDirectories(repo.resolve("site"));
        Files.writeString(repo.resolve("packs/billing/pack.json"), "{\"pack\":\"billing\",\"version\":\"1.0.0\"}");
        Files.writeString(repo.resolve("packs/billing/fragments/concepts.json"), "[]");
        Files.writeString(repo.resolve("packs/other/pack.json"), "{\"pack\":\"other\",\"version\":\"1.0.0\"}");
        Files.writeString(repo.resolve("site/index.html"), "a large published site");
        commitAndTag(repo, "billing-1.0.0");

        Path clone = work.resolve("clone");
        RemotePackFetcher.checkOut((GitCoordinate) PackCoordinate.parse(
                fileCoordinate(repo, "packs/billing", "billing-1.0.0")), clone);

        assertTrue(Files.isRegularFile(clone.resolve("packs/billing/pack.json")));
        assertTrue(Files.isRegularFile(clone.resolve("packs/billing/fragments/concepts.json")));
        assertFalse(Files.exists(clone.resolve("packs/other")), "another pack's files were checked out");
        assertFalse(Files.exists(clone.resolve("site")), "the site was checked out");
    }

    /** An npdev.lock must hold on every machine: the digest is over the bytes as committed, not as a checkout with
     *  {@code core.autocrlf=true} (Git for Windows' default) would rewrite them. */
    @Test
    void theDigestIsOverTheCommittedBytesNotTheCheckoutLineEndings() throws Exception {
        Path repo = initRepo(work.resolve("monorepo-eol"));
        Path pack = Files.createDirectories(repo.resolve("packs/billing"));
        Files.writeString(pack.resolve("pack.json"), "{\n  \"pack\": \"billing\",\n  \"version\": \"1.0.0\"\n}\n");
        commitAndTag(repo, "billing-1.0.0");

        String committed = new PackCache(work.resolve("expected")).store(pack);
        RemotePackFetcher.FetchResult fetched = RemotePackFetcher.fetch(
                PackCoordinate.parse(fileCoordinate(repo, "packs/billing", "billing-1.0.0")),
                NetworkPolicy.ALLOWED, new PackCache(work.resolve("cache")));

        assertEquals(committed, fetched.digestHex());
    }

    @Test
    void aSubpathThatIsNotInTheRepoIsNamed() throws Exception {
        Path repo = initRepo(work.resolve("repo-nosubpath"));
        Files.writeString(repo.resolve("pack.json"), "{\"pack\":\"identity\",\"version\":\"1.0.0\"}");
        commitAndTag(repo, "v1.0.0");

        PackCoordinate coordinate = PackCoordinate.parse(fileCoordinate(repo, "packs/nothing", "v1.0.0"));
        IOException failure = assertThrows(IOException.class,
                () -> RemotePackFetcher.fetch(coordinate, NetworkPolicy.ALLOWED, new PackCache(work.resolve("cache"))));
        assertTrue(failure.getMessage().contains("subpath does not exist"), failure.getMessage());
    }

    /** A link in a pack would copy whatever it points at on this computer into the cache and the app. The link is written
     *  into git's index directly, so this needs no right to create links and also holds where git checks one out as a
     *  plain file. */
    @Test
    void aPackFolderThatHoldsALinkIsRefused() throws Exception {
        Path repo = initRepo(work.resolve("monorepo-link"));
        Files.createDirectories(repo.resolve("packs/billing"));
        Files.writeString(repo.resolve("packs/billing/pack.json"), "{\"pack\":\"billing\",\"version\":\"1.0.0\"}");
        commitLinksAndTag(repo, "v1", "../../../secret", "packs/billing/notes.md");

        IOException inside = assertThrows(IOException.class, () -> fetch(repo, "packs/billing", "v1"));
        assertTrue(inside.getMessage().contains("contains a link")
                && inside.getMessage().contains("packs/billing/notes.md"), inside.getMessage());
    }

    @Test
    void aLinkOnTheWayToThePackIsRefusedAndOneElsewhereIsNot() throws Exception {
        Path repo = initRepo(work.resolve("monorepo-link-elsewhere"));
        Files.createDirectories(repo.resolve("packs/billing"));
        Files.writeString(repo.resolve("packs/billing/pack.json"), "{\"pack\":\"billing\",\"version\":\"1.0.0\"}");
        commitLinksAndTag(repo, "v1", "packs", "shortcut");

        assertEquals("{\"pack\":\"billing\",\"version\":\"1.0.0\"}",
                Files.readString(fetch(repo, "packs/billing", "v1").packJson()));
        IOException through = assertThrows(IOException.class, () -> fetch(repo, "shortcut/billing", "v1"));
        assertTrue(through.getMessage().contains("contains a link"), through.getMessage());
    }

    private RemotePackFetcher.FetchResult fetch(Path repo, String subpath, String tag) throws IOException {
        return RemotePackFetcher.fetch(PackCoordinate.parse(fileCoordinate(repo, subpath, tag)), NetworkPolicy.ALLOWED,
                new PackCache(work.resolve("cache")));
    }

    private static void commitLinksAndTag(Path repo, String tag, String target, String link)
            throws IOException, InterruptedException {
        run(repo, "git", "add", "-A");
        Path holder = Files.writeString(repo.resolve(".git").resolve("link-target"), target);
        String blob = run(repo, "git", "hash-object", "-w", "--no-filters", holder.toString()).trim();
        run(repo, "git", "update-index", "--add", "--cacheinfo", "120000," + blob + "," + link);
        run(repo, "git", "-c", "user.name=npdev-test", "-c", "user.email=npdev-test@example.com",
                "commit", "--quiet", "-m", "pk5-test-fixture");
        run(repo, "git", "tag", tag);
    }

    @Test
    void refetchingTheSameTagIsByteIdenticalAndReusesTheSameCacheEntry() throws Exception {
        Path repo = initRepo(work.resolve("repo-repeat"));
        Files.writeString(repo.resolve("pack.json"), "{\"pack\":\"identity\",\"version\":\"3.0.0\"}");
        commitAndTag(repo, "v3.0.0");

        PackCache cache = new PackCache(work.resolve("cache"));
        String coordinate = fileCoordinate(repo, "", "v3.0.0");
        RemotePackFetcher.FetchResult first = RemotePackFetcher.fetch(PackCoordinate.parse(coordinate), NetworkPolicy.ALLOWED, cache);
        RemotePackFetcher.FetchResult second = RemotePackFetcher.fetch(PackCoordinate.parse(coordinate), NetworkPolicy.ALLOWED, cache);

        assertEquals(first.digestHex(), second.digestHex());
        assertEquals(Files.readString(first.packJson()), Files.readString(second.packJson()));
    }

    @Test
    void deniedPolicyRefusesBeforeAnyGitProcessRuns() throws Exception {
        Path repo = initRepo(work.resolve("repo-denied"));
        Files.writeString(repo.resolve("pack.json"), "{\"pack\":\"identity\",\"version\":\"1.0.0\"}");
        commitAndTag(repo, "v1.0.0");

        PackCache cache = new PackCache(work.resolve("cache"));
        PackCoordinate coordinate = PackCoordinate.parse(fileCoordinate(repo, "", "v1.0.0"));
        assertThrows(NetworkPolicyViolationException.class,
                () -> RemotePackFetcher.fetch(coordinate, NetworkPolicy.DENIED, cache));
    }

    @Test
    void fetchingATagThatDoesNotExistFailsCleanly() throws Exception {
        Path repo = initRepo(work.resolve("repo-badtag"));
        Files.writeString(repo.resolve("pack.json"), "{\"pack\":\"identity\",\"version\":\"1.0.0\"}");
        commitAndTag(repo, "v1.0.0");

        PackCache cache = new PackCache(work.resolve("cache"));
        PackCoordinate coordinate = PackCoordinate.parse(fileCoordinate(repo, "", "v9.9.9-does-not-exist"));
        IOException failure = assertThrows(IOException.class,
                () -> RemotePackFetcher.fetch(coordinate, NetworkPolicy.ALLOWED, cache));
        assertTrue(failure.getMessage().contains("git clone failed"), failure.getMessage());
    }

    private static String fileCoordinate(Path repo, String subpath, String tag) {
        String uri = repo.toUri().toString();
        if (uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        return "git+" + uri + (subpath.isEmpty() ? "" : "//" + subpath) + "@" + tag;
    }

    private static Path initRepo(Path dir) throws IOException, InterruptedException {
        Files.createDirectories(dir);
        run(dir, "git", "-c", "user.name=npdev-test", "-c", "user.email=npdev-test@example.com",
                "init", "--quiet", "--initial-branch=main");
        return dir;
    }

    private static void commitAndTag(Path repo, String tag) throws IOException, InterruptedException {
        run(repo, "git", "-c", "user.name=npdev-test", "-c", "user.email=npdev-test@example.com", "add", "-A");
        run(repo, "git", "-c", "user.name=npdev-test", "-c", "user.email=npdev-test@example.com",
                "commit", "--quiet", "-m", "pk5-test-fixture");
        run(repo, "git", "tag", tag);
    }

    private static String run(Path cwd, String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IOException("command failed: " + List.of(command) + "\n" + output);
        }
        return output;
    }
}
