package com.npdev.generator.assembly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.generator.emitters.GeneratedContentHash;
import com.npdev.generator.packs.PackAbiCompatibility;
import com.npdev.generator.packs.PackAbiManifest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

public final class FinalAppAssembler {

    private static final String DEFAULT_GENERATED_FOLDER_NAME = "npdev-generated";
    private static final int DELETE_RETRY_ATTEMPTS = 10;
    private static final long DELETE_RETRY_DELAY_MILLIS = 500L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Set<String> EXCLUDED_DIRECTORY_NAMES = Set.of(
            ".gradle",
            ".idea",
            ".git",
            "build",
            "libs",
            "out",
            "target",
            "node_modules",
            "runtime-data",
            "npdev-generated",
            "npdev-meta",
            // BT-1: runtimehost-core is the app-independent half of RuntimeHost's source tree
            // (scripts/proofs/classify_runtimehost_sources.py), split into its own independently
            // buildable Gradle project nested under NPDevRuntimeHost/ (see that module's build.gradle
            // header comment for why it can't be a multi-module subproject instead). It ships as a
            // precompiled jar (scripts/runtimehost/sync-runtimehost-libs.ps1 stages it beside every
            // other kernel/adapter jar), consumed via the SAME npdevRuntimeHostLibsDir fileTree
            // dependency in build.gradle.template -- so its SOURCE must never be copied into a
            // generated app at all, not merely excluded from compilation the way the manifest-driven
            // unsupported controller/service sources below are.
            "runtimehost-core"
    );
    private static final Set<String> EXCLUDED_FILE_NAMES = Set.of(
            ".DS_Store",
            "Thumbs.db",
            "npdev-build-info.properties",
            // F2 (FIRST_IMPRESSION_SPEC.md I3): maintainer-facing digests/policy about the
            // NPDevRuntimeHost TEMPLATE itself and this SOURCE REPO's own build-output-location
            // policy -- neither means anything in a generated app living outside this repo (its own
            // build/ dir is normal there), and NO_BUILD_ARTIFACTS.policy actively contradicts a
            // generated app's own docker/gradle build. README.md is handled separately (overwritten
            // post-copy by writeAppReadme, not excluded, since every app needs SOME README).
            "PROJECT_DIGEST.md",
            "MIGRATION_DIGEST.md",
            "NO_BUILD_ARTIFACTS.policy"
    );
    private static final List<String> UNSUPPORTED_RUNTIME_HOST_CONTROLLER_SOURCES = List.of(
            "com/finalexec/api/experimental/*.java"
    );
    private static final List<String> UNSUPPORTED_RUNTIME_HOST_SERVICE_SOURCES = List.of(
            "com/finalexec/npdev/service/experimental/*.java"
    );

    /**
     * PORT-1: the one directory under a FinalApp root that regeneration must not remove -- the app's
     * own database. Must stay in step with {@code UserDatabaseDefinitionLoader.DATA_ROOT_FOLDER},
     * which decides where the app and its {@code _ops} toolbox both look.
     *
     * <p>Twin-pair {@code app-data-root-anchor-three-seams} (token: npdev-app-data-root-anchor).
     * This SPARES the root the other two decide and resolve; a drift here is silent data loss on the
     * next regeneration.
     */
    private static final String PRESERVED_APP_DATA_DIRECTORY = "data";

    /**
     * Every directory and file in a FinalApp root that regeneration must not remove. {@code data} is
     * PORT-1's database (above); {@code logs} is MONITOR_PLAN D10's stdout archive; {@code secrets}
     * holds the operator-written {@code agent-proxy.env}, whose API key the generator cannot
     * reproduce and which nothing else on the machine has a copy of. {@code backups} holds the dumps
     * {@code deploy/backup.sh} and the compose backup service write, and {@code .env} / {@code .env.app} the settings a
     * person copies from {@code .env.example}, database password included.
     *
     * <p>Twin-pair {@code app-secrets-dir-spared-three-seams} (token: npdev-app-secrets-spared).
     * The PowerShell twins are {@code Build-NpdevApp.ps1}'s and {@code Build-ClaudeApp.ps1}'s
     * {@code $SparedInsideApp}. Those two run in the SAME build as this one, and this list is
     * applied second -- so a directory spared there and missing here is deleted anyway, with no
     * error and no sign that the PowerShell spare-list did nothing. That is not hypothetical:
     * {@code logs} was on the PowerShell list and absent here from D10 until this change, which is
     * why it is being added now rather than left as a separate item.
     */
    private static final Set<String> PRESERVED_APP_DIRECTORIES =
            Set.of(PRESERVED_APP_DATA_DIRECTORY, "logs", "secrets", "backups", ".env", ".env.app");

    public AssemblyResult assemble(Options options) throws IOException {
        Options normalized = options.normalized();
        validate(normalized);

        // Path A P5.3 (NPDEV_PATH_A_REALIGNMENT_PLAN.md): classify every owner the LAST generation
        // declared as file-addressable (untrustedExtensionAsset/javaHook) against what is actually on
        // disk right now, and capture the bytes of anything declared KeepCustom -- all BEFORE
        // deleteTree touches a single file, so a Block/AskUser conflict aborts with nothing destroyed.
        Map<String, byte[]> keepCustomContent = normalized.deleteBeforeMount() && Files.exists(normalized.finalAppRoot())
                ? resolveRegenerationConflicts(normalized)
                : Map.of();

        if (normalized.deleteBeforeMount() && Files.exists(normalized.finalAppRoot())) {
            ensureSafeDeleteTarget(normalized);
            keepSuperUserKey(normalized.finalAppRoot());
            deleteTree(normalized.finalAppRoot());
        }
        // PORT-1: an app's database now lives at <FinalApp>/data (app-relative, so a generated app
        // can be handed to someone else and still find it). deleteBeforeMount predates that and
        // would take the database with it on every regeneration -- which is not merely data loss, it
        // is data loss that leaves the schema-evolution tests green against a fresh database instead
        // of the existing one they exist to exercise. deleteTree() therefore spares exactly this one
        // directory; everything mounted afterwards is regenerated anyway.

        Files.createDirectories(normalized.finalAppRoot());

        CopyStats hostStats = copyTree(
                normalized.runtimeHostRoot(),
                normalized.finalAppRoot(),
                CopyMode.RUNTIME_HOST_BASE,
                normalized
        );
        materializeRootTemplate(normalized.runtimeHostRoot(), normalized.finalAppRoot(), "build.gradle");
        materializeRootTemplate(normalized.runtimeHostRoot(), normalized.finalAppRoot(), "settings.gradle");

        Path generatedMount = normalized.finalAppRoot().resolve(normalized.generatedFolderName());
        CopyStats generatedStats = copyTree(
                normalized.generatedArtifactRoot(),
                generatedMount,
                CopyMode.GENERATED_ARTIFACT,
                normalized
        );
        // P5.3: KeepCustom -- restore the pre-wipe bytes of every owner this build resolved as
        // "preserve", overwriting whatever the fresh copy above just wrote at the same relative path.
        restoreKeepCustomContent(generatedMount, keepCustomContent);

        int schemaRealizationCount = countSchemaRealizationArtifacts(generatedMount);
        writeAiBetaLocalProfile(normalized, generatedMount);
        writeSchemaRealizationManifest(normalized, schemaRealizationCount);
        writeAppReadme(normalized, generatedMount);
        // D1 (Cold Clone Audit 2026-08-28): stage the platform jars INTO the app before baking the
        // gradle.properties default, so the default can be the app-relative libs/npdev-runtime when
        // the copy succeeded -- that is what makes the app portable (see the method).
        boolean selfContainedLibs = stageRuntimeHostLibsIntoApp(normalized);
        appendRuntimeHostLibsDirDefault(normalized, selfContainedLibs);
        appendAppJavaVersionDefault(normalized);
        int webAssetsCopied = mountWebAssets(normalized);
        linkSealedPacks(normalized);

        return new AssemblyResult(
                normalized.finalAppRoot(),
                generatedMount,
                hostStats.filesCopied(),
                generatedStats.filesCopied(),
                schemaRealizationCount,
                webAssetsCopied
        );
    }

    /**
     * R10 (EXT-1, "custom-screen mount"): copies {@link Options#webAssetsRoot()}'s contents into
     * {@code <finalAppRoot>/src/main/resources/static} -- must land under the App module's OWN
     * {@code src/main/resources/static}, NOT under {@code npdev-generated/}, which
     * {@code StrictExecutionValidator} hashes at boot and refuses to start if any unexpected file
     * appears there (see {@code Build-NpdevApp.ps1}'s retired step 4b, which this replaces
     * byte-for-byte). A non-null {@code webAssetsRoot} that does not exist is a caller error (every
     * caller is expected to check {@code Test-Path}/{@code Files.isDirectory} itself before passing
     * the flag, same discipline {@code --runtimeHostTemplate} and every other explicit path option
     * here already requires) -- fails loud rather than silently mounting nothing.
     */
    // REG-167: reserved relative paths under static/ that the platform's own generated bundle
    // writes unconditionally (BusinessUiEmitter, InfoPageEmitter, ModelSurfaceEmitter, ErrorPagesEmitter -> error/) into the SAME
    // static/ tree mountWebAssets copies into -- see those classes' own literal path strings. Two of
    // the four reserved names are whole DIRECTORIES (npdev-business-ui/, npdev-workbench/) rather
    // than a fixed file list, because npdev-workbench/<panel>.html is emitted once per model panel
    // and so cannot be enumerated statically here.
    private static final Set<String> RESERVED_WEB_ASSET_FILES =
            Set.of("shell.js", "shell.css", "npdev-review.js", "npdev-xlsx.js", "npdev-i18n.js", "npdev-expr.js", "info.html", "info.json", "model-surface.html", "model-authoring.html",
                    "npdev-theme.js", "npdev-a11y.css", "npdev-display.js", "model-map.html",
                    "widget-catalog.html", "widget-catalog.json", "np-page.css", "np-page.js", "np-page-i18n.js");
    private static final Set<String> RESERVED_WEB_ASSET_DIRECTORIES = Set.of("npdev-business-ui", "npdev-workbench", "themes", "x", "npdev-model-map", "error");

    private static int mountWebAssets(Options options) throws IOException {
        if (options.webAssetsRoot() == null) {
            return 0;
        }
        requireDirectory(options.webAssetsRoot(), "Web assets root");
        requireNoReservedWebAssetCollision(options.webAssetsRoot());
        Path staticDir = options.finalAppRoot()
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("static");
        CopyStats stats = copyTree(options.webAssetsRoot(), staticDir, CopyMode.WEB_ASSETS, options);
        writeBrowserAiWebListing(options, staticDir.getParent());
        return stats.filesCopied();
    }

    /** Provenance file the relay writes beside the model (twin: npdev_relay_codepolicy.PROVENANCE_FILE). */
    private static final String BROWSER_AI_PROVENANCE_FILE = "browser-ai-code.json";
    /** Twin of BrowserAiWebCspFilter.LISTING_RESOURCE (runtimehost-core): the files that get a Content-Security-Policy. */
    private static final String BROWSER_AI_WEB_LISTING_RESOURCE = "npdev/browser-ai-web-files.txt";

    /**
     * D14 F6: the static URL paths of the web files a browser AI wrote and the owner accepted
     * ({@code browser-ai-code.json}, beside the author's {@code web/} directory): script-bearing kinds only
     * (html/htm/js/mjs/svg). A hand-written page is never listed. Empty when there is no provenance file.
     */
    static List<String> browserAiWebPaths(Path webAssetsRoot) throws IOException {
        Path provenance = webAssetsRoot.toAbsolutePath().normalize().resolveSibling(BROWSER_AI_PROVENANCE_FILE);
        if (!Files.isRegularFile(provenance)) {
            return List.of();
        }
        JsonNode files = OBJECT_MAPPER.readTree(Files.readString(provenance, StandardCharsets.UTF_8)).path("files");
        Set<String> paths = new java.util.TreeSet<>();
        for (JsonNode entry : files) {
            String path = entry.path("path").asText("").replace('\\', '/');
            String lower = path.toLowerCase(Locale.ROOT);
            if (path.startsWith("web/") && path.length() > 4 && !path.contains("..")
                    && (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".html")
                    || lower.endsWith(".htm") || lower.endsWith(".svg"))) {
                paths.add("/" + path.substring(4));
            }
        }
        return List.copyOf(paths);
    }

    private static void writeBrowserAiWebListing(Options options, Path resourcesDir) throws IOException {
        Path listing = resourcesDir.resolve(BROWSER_AI_WEB_LISTING_RESOURCE);
        List<String> paths = browserAiWebPaths(options.webAssetsRoot());
        if (paths.isEmpty()) {
            Files.deleteIfExists(listing); // a regeneration after "remove-code" must not keep a stale listing
            return;
        }
        Files.createDirectories(listing.getParent());
        Files.writeString(listing, String.join("\n", paths) + "\n", StandardCharsets.UTF_8);
    }

    /**
     * REG-167: refuse loudly, before copying anything, if an author's web/ directory contains a
     * file at the same relative path as one of the platform's own reserved static/ names --
     * previously this silently mounted the colliding file and let Gradle's resource-merge order
     * decide the winner (undefined by contract), which could as easily clobber the platform's
     * shell.js/info.html as the author's own asset.
     */
    private static void requireNoReservedWebAssetCollision(Path webAssetsRoot) throws IOException {
        List<String> collisions = new ArrayList<>();
        Files.walkFileTree(webAssetsRoot, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String relative = webAssetsRoot.relativize(file).toString().replace('\\', '/');
                String topLevel = relative.contains("/") ? relative.substring(0, relative.indexOf('/')) : relative;
                if (RESERVED_WEB_ASSET_FILES.contains(relative) || RESERVED_WEB_ASSET_DIRECTORIES.contains(topLevel)) {
                    collisions.add(relative);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (!collisions.isEmpty()) {
            throw new IOException(
                    "Web assets root contains file(s) colliding with reserved platform-generated static/ names "
                            + "(reserved files: " + RESERVED_WEB_ASSET_FILES + "; reserved directories: "
                            + RESERVED_WEB_ASSET_DIRECTORIES + "): " + collisions
                            + " -- rename the author-supplied file(s) or remove the collision");
        }
    }

    /**
     * BUILD-2 (BT-2's own "the linking" follow-on, ledger item BUILD-2): links each of {@code
     * options.sealedPackLinks()}'s pre-built sealed pack jars (see {@code
     * com.npdev.generator.packs.SealedPackJarBuilder}) into the assembled app -- WITHOUT this app
     * ever generating that pack's own entity/repository/controller sources. Two things happen, both
     * skipped entirely (zero cost, zero files touched) when the list is empty, which is every existing
     * caller today (GeneratorMain, every sample/AppGen app):
     *
     * <ol>
     *   <li>The jar is copied into {@code <finalAppRoot>/libs/sealed-packs/}, after refusing (via the
     *       ALREADY-shipped {@link PackAbiCompatibility#checkLinkable}) to link a jar built against an
     *       incompatible kernel ABI -- a named build-time failure, not a runtime {@code
     *       NoSuchMethodError} discovered later.</li>
     *   <li>A companion {@code @Configuration} class, {@code
     *       src/main/java/com/finalexec/config/SealedPackLinkageConfig.java}, is generated with an
     *       {@code @EntityScan}/{@code @ComponentScan} naming every linked pack's own namespace
     *       ({@code com.npdev.pack.<packId>.v<major>}, see {@link PackAbiManifest#packageName()}).
     *       This lives under {@code com.finalexec}, which {@code FinalExecApplication}'s own {@code
     *       @ComponentScan(basePackages = {"com.finalexec", ...})} already covers -- so Spring
     *       auto-detects this generated configuration with NO edit to {@code
     *       FinalExecApplication.java} needed for any number of linked packs.</li>
     * </ol>
     *
     * <p><b>What this does NOT do (an honest, named limitation, not a silent gap).</b> This method
     * only performs the ASSEMBLY-time half of linking -- copying the jar and wiring Spring to find its
     * classes. It does not, by itself, stop the app's own generation pipeline from ALSO emitting that
     * pack's entity/repository sources (that is {@code GeneratorFacade}'s {@code linkedSealedPacks}
     * parameter's job, upstream of assembly -- see {@code LinkedSealedPack}) -- a caller that links a
     * pack's jar here without ALSO excluding that pack's ENTITY at generation time would get both: the
     * jar's entity class under {@code com.npdev.pack.<id>.v<major>} AND the app's own duplicate entity
     * under {@code com.npdev.generated.entities}, with no shared identity between them (harmless to
     * compile, since the packages/class names differ, but not what "linking instead of generating"
     * means). The pack's DTO/service/controller sources ARE still generated by the app either way --
     * that is what makes a linked concept reachable over HTTP at all.
     */
    private static void linkSealedPacks(Options options) throws IOException {
        List<SealedPackLink> links = options.sealedPackLinks();
        if (links.isEmpty()) {
            return;
        }

        // Validate (existence, ABI compatibility) for EVERY link before copying or writing anything --
        // one incompatible jar among several must refuse cleanly with nothing partially staged, not
        // leave whichever links were already copied sitting in the assembled app.
        Map<SealedPackLink, PackAbiManifest> manifestsByLink = new LinkedHashMap<>();
        for (SealedPackLink link : links) {
            if (link == null || link.jarFile() == null || !Files.isRegularFile(link.jarFile())) {
                throw new IOException("Sealed pack link for '" + (link == null ? "?" : link.packId())
                        + "' names a jar that does not exist: " + (link == null ? null : link.jarFile()));
            }
            PackAbiManifest manifest = readSealedPackManifest(link.jarFile());
            PackAbiCompatibility.checkLinkable(manifest);
            manifestsByLink.put(link, manifest);
        }

        Path sealedPackJarsDir = options.finalAppRoot().resolve("libs").resolve("sealed-packs");
        Files.createDirectories(sealedPackJarsDir);

        List<String> packagesToScan = new ArrayList<>();
        for (Map.Entry<SealedPackLink, PackAbiManifest> entry : manifestsByLink.entrySet()) {
            PackAbiManifest manifest = entry.getValue();
            Path destination = sealedPackJarsDir.resolve(manifest.packId() + "-" + manifest.packVersion() + ".jar");
            Files.copy(entry.getKey().jarFile(), destination, StandardCopyOption.REPLACE_EXISTING);
            packagesToScan.add(manifest.packageName());
        }

        writeSealedPackLinkageConfig(options, packagesToScan);
    }

    private static PackAbiManifest readSealedPackManifest(Path jarFile) throws IOException {
        try (JarFile jar = new JarFile(jarFile.toFile())) {
            JarEntry entry = jar.getJarEntry("META-INF/npdev-pack.properties");
            if (entry == null) {
                throw new IOException("Jar " + jarFile + " has no META-INF/npdev-pack.properties -- "
                        + "not a sealed pack jar (see com.npdev.generator.packs.SealedPackJarBuilder)");
            }
            try (InputStream in = jar.getInputStream(entry)) {
                return PackAbiManifest.readFrom(in);
            }
        }
    }

    private static void writeSealedPackLinkageConfig(Options options, List<String> packagesToScan) throws IOException {
        // Sorted + de-duplicated: deterministic generated output regardless of the caller's own list
        // order, same discipline as every other emitted manifest in this class.
        List<String> sortedPackages = packagesToScan.stream().distinct().sorted().toList();

        StringBuilder basePackages = new StringBuilder();
        for (int i = 0; i < sortedPackages.size(); i++) {
            if (i > 0) {
                basePackages.append(", ");
            }
            basePackages.append('"').append(sortedPackages.get(i)).append('"');
        }

        String source = "package com.finalexec.config;\n"
                + "\n"
                + "import org.springframework.boot.autoconfigure.domain.EntityScan;\n"
                + "import org.springframework.context.annotation.ComponentScan;\n"
                + "import org.springframework.context.annotation.Configuration;\n"
                + "\n"
                + "/**\n"
                + " * BUILD-2 (npdev generate app): generated -- do not hand-edit. Extends Spring's\n"
                + " * component/entity scanning to every sealed pack jar this app links (see\n"
                + " * libs/sealed-packs/), instead of this app generating that pack's own sources.\n"
                + " * Auto-detected: this class lives under com.finalexec, already covered by\n"
                + " * FinalExecApplication's own @ComponentScan -- no edit to that file is needed.\n"
                + " */\n"
                + "@Configuration\n"
                + "@EntityScan(basePackages = {" + basePackages + "})\n"
                + "@ComponentScan(basePackages = {" + basePackages + "})\n"
                + "public class SealedPackLinkageConfig {\n"
                + "}\n";

        Path destination = options.finalAppRoot()
                .resolve("src").resolve("main").resolve("java")
                .resolve("com").resolve("finalexec").resolve("config")
                .resolve("SealedPackLinkageConfig.java");
        Files.createDirectories(destination.getParent());
        Files.writeString(destination, source, StandardCharsets.UTF_8);
    }

    /**
     * BUILD-2: one entry in {@link Options#sealedPackLinks()} -- a pre-built sealed pack jar (from
     * {@code com.npdev.generator.packs.SealedPackJarBuilder}) this app should link instead of
     * generating that pack's own sources. {@code packId} is informational (used only in error
     * messages) -- the jar's own {@code META-INF/npdev-pack.properties} is the source of truth for
     * the pack id actually written into the assembled app.
     */
    public record SealedPackLink(String packId, Path jarFile) {
    }

    private static void validate(Options options) throws IOException {
        requireDirectory(options.runtimeHostRoot(), "RuntimeHost template root");
        requireDirectory(options.generatedArtifactRoot(), "Generated artifact root");

        Path buildTemplate = options.runtimeHostRoot().resolve("build.gradle.template");
        Path legacyBuild = options.runtimeHostRoot().resolve("build.gradle");
        if (!Files.exists(buildTemplate) && !Files.exists(legacyBuild)) {
            throw new IOException("RuntimeHost template root must contain build.gradle.template: " + buildTemplate);
        }

        Path finalRoot = options.finalAppRoot();
        if (finalRoot == null) {
            throw new IOException("Final app root not provided");
        }
        if (pathsOverlap(finalRoot, options.runtimeHostRoot())) {
            throw new IOException("Final app root must not overlap RuntimeHost template root: " + finalRoot);
        }
        if (pathsOverlap(finalRoot, options.generatedArtifactRoot())) {
            throw new IOException("Final app root must not overlap generated artifact root: " + finalRoot);
        }
    }

    private static void requireDirectory(Path path, String label) throws IOException {
        if (path == null) {
            throw new IOException(label + " not provided");
        }
        if (!Files.isDirectory(path)) {
            throw new IOException(label + " not found: " + path);
        }
    }

    private static void ensureSafeDeleteTarget(Options options) throws IOException {
        Path finalRoot = options.finalAppRoot();
        if (isSameOrAncestor(finalRoot, options.runtimeHostRoot())) {
            throw new IOException("Refusing to delete a final app root that contains RuntimeHost template root: " + finalRoot);
        }
        if (isSameOrAncestor(finalRoot, options.generatedArtifactRoot())) {
            throw new IOException("Refusing to delete a final app root that contains generated artifact root: " + finalRoot);
        }
        if (finalRoot.getParent() == null) {
            throw new IOException("Refusing to delete filesystem root: " + finalRoot);
        }
    }

    private static boolean isSameOrAncestor(Path maybeAncestor, Path child) {
        return child.equals(maybeAncestor) || child.startsWith(maybeAncestor);
    }

    private static boolean pathsOverlap(Path left, Path right) {
        return left.equals(right) || left.startsWith(right) || right.startsWith(left);
    }

    /**
     * Delete the FinalApp tree, sparing the directories regeneration cannot reproduce.
     *
     * <p>PORT-1: {@code <FinalApp>/data} is where every generated app keeps its database now that the
     * path is app-relative rather than an absolute path from the authoring machine. {@code logs} and
     * {@code secrets} joined it for the same reason (see {@link #PRESERVED_APP_DIRECTORIES}).
     * Everything else here is emitted output.
     *
     * <p>Consequence, stated rather than left to be discovered: this method no longer guarantees the
     * root is gone, so the "still exists" retry now asks whether anything BUT the spared directories
     * survived.
     */
    private static void deleteTree(Path root) throws IOException {
        List<Path> preserved = preservedPaths(root);
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= DELETE_RETRY_ATTEMPTS; attempt++) {
            try (var stream = Files.walk(root)) {
                var paths = stream
                        .filter(path -> !isPreserved(preserved, path))
                        .sorted((left, right) -> right.compareTo(left))
                        .toList();
                boolean anyPreservedExists = preserved.stream().anyMatch(Files::exists);
                for (Path path : paths) {
                    if (path.equals(root) && anyPreservedExists) {
                        continue;
                    }
                    deletePathWithRetry(path);
                }
            }
            if (!Files.exists(root) || onlyPreservedDirectoriesRemain(root, preserved)) {
                return;
            }

            lastFailure = new IOException("Delete target still exists after attempt " + attempt + ": " + root);
            if (attempt < DELETE_RETRY_ATTEMPTS) {
                sleepBeforeRetry(root, attempt, lastFailure);
            }
        }

        throw lastFailure;
    }

    /**
     * An earlier version wrote the Super User key to the app's root ({@code Start-App} then moved it to {@code _ops/}),
     * both of which the wipe removes, and the database keeps only its hash. Move it into {@code secrets/} first; a key
     * already there is the current one and stays.
     */
    private static void keepSuperUserKey(Path finalAppRoot) throws IOException {
        Path kept = finalAppRoot.resolve("secrets").resolve("SUPER_USER_KEY.txt");
        if (Files.exists(kept)) {
            return;
        }
        for (Path earlier : List.of(finalAppRoot.resolve("SUPER_USER_KEY.txt"),
                finalAppRoot.resolve("_ops").resolve("SUPER_USER_KEY.txt"))) {
            if (Files.isRegularFile(earlier)) {
                Files.createDirectories(kept.getParent());
                Files.move(earlier, kept);
                return;
            }
        }
    }

    private static List<Path> preservedPaths(Path root) {
        return PRESERVED_APP_DIRECTORIES.stream().sorted().map(root::resolve).toList();
    }

    private static boolean isPreserved(List<Path> preserved, Path candidate) {
        return preserved.stream().anyMatch(candidate::startsWith);
    }

    private static boolean onlyPreservedDirectoriesRemain(Path root, List<Path> preserved) throws IOException {
        try (var entries = Files.list(root)) {
            return entries.allMatch(preserved::contains);
        }
    }

    private static final String EXTENSION_INVENTORY_RELATIVE_PATH =
            "src/main/resources/npdev/extension-inventory.json";

    /**
     * Path A P5.3: one {@code untrustedExtensionAsset}/{@code javaHook} entry from a generation's
     * extension-inventory.json ({@code ExtensionInventoryEmitter}, P0.3/P5.2/P5.3), reduced to exactly
     * what a regeneration-conflict decision needs. Entries with an empty {@code generatedPaths} (every
     * {@code inProcessController}/{@code pluginPackage} entry, and any owner the generator could not
     * resolve a real path for) are filtered out before this record is ever constructed -- see {@link
     * #readExtensionInventory}.
     */
    private record InventoryOwner(String owner, List<String> generatedPaths, String contentHash,
            boolean provenanceDeclared, String regenerationIntent) {
    }

    /**
     * Path A P5.3: reads an extension-inventory.json written by {@code ExtensionInventoryEmitter} and
     * keeps only the entries this class can act on -- ones with at least one {@code generatedPaths}
     * entry. Never throws on an absent or unreadable file (no previous generation, or an inventory
     * predating P5.3's {@code generatedPaths} field): returns {@code List.of()}, the same "nothing to
     * compare against" signal a first-ever generation produces.
     */
    private static List<InventoryOwner> readExtensionInventory(Path inventoryJsonPath) {
        if (!Files.isRegularFile(inventoryJsonPath)) {
            return List.of();
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(inventoryJsonPath.toFile());
            List<InventoryOwner> owners = new ArrayList<>();
            for (JsonNode entry : root.path("entries")) {
                String owner = entry.path("owner").asText("");
                List<String> generatedPaths = new ArrayList<>();
                for (JsonNode path : entry.path("generatedPaths")) {
                    generatedPaths.add(path.asText());
                }
                if (owner.isEmpty() || generatedPaths.isEmpty()) {
                    continue;
                }
                String contentHash = entry.hasNonNull("contentHash") ? entry.path("contentHash").asText() : null;
                JsonNode provenanceNode = entry.path("provenance");
                boolean declared = provenanceNode.path("declared").asBoolean(false);
                String regenerationIntent = declared ? provenanceNode.path("regenerationIntent").asText(null) : null;
                owners.add(new InventoryOwner(owner, List.copyOf(generatedPaths), contentHash, declared, regenerationIntent));
            }
            return owners;
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Path A P5.3: the regeneration-conflict-outcome step (NPDEV_PATH_A_REALIGNMENT_PLAN.md P5.3;
     * docs/architecture/NPDEV_BOX_OBJECT_TRUTH_VISION.md's Promotion Workflow -- "the generator must
     * never silently overwrite protected human-authored resources", allowed outcomes KeepCustom /
     * ReplaceGenerated / AskUser / Block). Runs BEFORE {@link #deleteTree} touches anything.
     *
     * <p>For every owner the LAST generation recorded as file-addressable, recomputes today's hash of
     * those same paths under the CURRENT generated mount (still on disk, about to be wiped) and
     * compares it to what was recorded as generated then. The drift BASELINE (generatedPaths + hash)
     * comes from that last generation's own inventory; the provenance DECISION is read from the FRESH
     * inventory this run just wrote to {@code generatedArtifactRoot} (today's {@code
     * customization-provenance.json}, already joined in by {@code ExtensionInventoryEmitter}) -- so an
     * intent declared for the first time takes effect on the very regeneration that follows declaring
     * it, rather than one generation later:
     *
     * <ul>
     *   <li>Hash unchanged -- nothing to protect; regenerates normally (this is also the path taken
     *       for every owner nobody ever customized).</li>
     *   <li>Hash changed, no {@code customization-provenance.json} record for the owner (in the FRESH
     *       inventory) -- undeclared drift (a hand-edit with no declared intent). Outcome:
     *       <b>Block</b>.</li>
     *   <li>Hash changed, {@code regenerationIntent=preserve} -- outcome <b>KeepCustom</b>: the current
     *       bytes are captured here and restored over the fresh copy by {@link
     *       #restoreKeepCustomContent} after assembly completes.</li>
     *   <li>Hash changed, {@code regenerationIntent=replace} -- outcome <b>ReplaceGenerated</b>: an
     *       explicit "fine to overwrite" declaration; no special handling, falls through to the normal
     *       wipe-and-copy.</li>
     *   <li>Hash changed, {@code regenerationIntent=ask} (or an unrecognized value) -- nobody is at a
     *       terminal to ask during an unattended build (Build-NpdevApp.ps1/Build-ClaudeApp.ps1 run
     *       headless). Outcome: <b>AskUser</b>, realized here as the same hard failure as Block, so the
     *       build stops rather than silently guessing -- the two are reported with different messages so
     *       the fix is obvious (declare an intent vs. resolve a standing "ask").</li>
     * </ul>
     *
     * <p>Any Block/AskUser conflict throws {@link IOException} naming every offending owner in one
     * message, before a single file is deleted -- resolving all of them takes one rerun, not one per
     * conflict.
     *
     * @return the pre-wipe bytes of every KeepCustom owner's generated paths, to be restored by {@link
     *         #restoreKeepCustomContent} once the fresh copy has landed. Empty when there is nothing to
     *         preserve (including: no previous generation ever ran).
     */
    private static Map<String, byte[]> resolveRegenerationConflicts(Options options) throws IOException {
        Path generatedMount = options.finalAppRoot().resolve(options.generatedFolderName());
        List<InventoryOwner> previousOwners = readExtensionInventory(generatedMount.resolve(EXTENSION_INVENTORY_RELATIVE_PATH));
        if (previousOwners.isEmpty()) {
            return Map.of();
        }
        // The provenance DECISION is read from the FRESH inventory (just written to
        // generatedArtifactRoot this run, from today's customization-provenance.json), never the
        // stale one above -- otherwise an intent a user declares for the first time would never take
        // effect on the very regeneration that follows declaring it (the previous inventory predates
        // the declaration by construction). previousOwners above supplies only the drift baseline
        // (generatedPaths + the hash of what was generated last time), which is a property of the
        // LAST run and correctly stays sourced from there.
        Map<String, InventoryOwner> freshByOwner = new LinkedHashMap<>();
        for (InventoryOwner fresh : readExtensionInventory(
                options.generatedArtifactRoot().resolve(EXTENSION_INVENTORY_RELATIVE_PATH))) {
            freshByOwner.put(fresh.owner(), fresh);
        }

        List<String> blocked = new ArrayList<>();
        Map<String, byte[]> keepCustomContent = new LinkedHashMap<>();

        for (InventoryOwner previous : previousOwners) {
            String currentHash = GeneratedContentHash.of(generatedMount, previous.generatedPaths());
            boolean unchanged = currentHash != null && currentHash.equals(previous.contentHash());
            if (unchanged) {
                continue;
            }
            InventoryOwner fresh = freshByOwner.get(previous.owner());
            boolean provenanceDeclared = fresh != null && fresh.provenanceDeclared();
            if (!provenanceDeclared) {
                blocked.add("owner '" + previous.owner() + "' (" + previous.generatedPaths()
                        + ") has undeclared changes -- no customization-provenance.json entry declares an intent "
                        + "for it. Add one (regenerationIntent: preserve|replace) or revert the file(s), then "
                        + "regenerate again.");
                continue;
            }
            String intent = fresh.regenerationIntent();
            if ("preserve".equals(intent)) {
                for (String relativePath : previous.generatedPaths()) {
                    Path file = generatedMount.resolve(relativePath).normalize();
                    if (Files.isRegularFile(file)) {
                        keepCustomContent.put(relativePath, Files.readAllBytes(file));
                    }
                }
            } else if ("replace".equals(intent)) {
                // ReplaceGenerated: an explicit "fine to overwrite" declaration -- normal wipe-and-copy.
                continue;
            } else if ("ask".equals(intent)) {
                blocked.add("owner '" + previous.owner() + "' (" + previous.generatedPaths()
                        + ") declares regenerationIntent=ask -- resolve it to preserve or replace in "
                        + "customization-provenance.json, then regenerate again.");
            } else {
                blocked.add("owner '" + previous.owner() + "' (" + previous.generatedPaths()
                        + ") declares an unrecognized regenerationIntent '" + intent + "'.");
            }
        }

        if (!blocked.isEmpty()) {
            throw new IOException("Regeneration blocked by " + blocked.size()
                    + " unresolved customization conflict(s) under " + generatedMount + ":\n"
                    + String.join("\n", blocked));
        }
        return keepCustomContent;
    }

    /** Path A P5.3: the other half of {@link #resolveRegenerationConflicts}'s KeepCustom outcome --
     *  writes the pre-wipe bytes captured there back over the fresh copy, at the same relative paths
     *  under the just-assembled {@code generatedMount}. A no-op (as it is for every caller that never
     *  customized anything) when {@code keepCustomContent} is empty. */
    private static void restoreKeepCustomContent(Path generatedMount, Map<String, byte[]> keepCustomContent) throws IOException {
        for (Map.Entry<String, byte[]> restored : keepCustomContent.entrySet()) {
            Path file = generatedMount.resolve(restored.getKey()).normalize();
            Files.createDirectories(file.getParent());
            Files.write(file, restored.getValue(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
    }

    private static void deletePathWithRetry(Path path) throws IOException {
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= DELETE_RETRY_ATTEMPTS; attempt++) {
            try {
                Files.deleteIfExists(path);
                return;
            } catch (IOException ex) {
                lastFailure = ex;
                if (attempt >= DELETE_RETRY_ATTEMPTS) {
                    break;
                }
                sleepBeforeRetry(path, attempt, ex);
            }
        }
        throw lastFailure;
    }

    private static void sleepBeforeRetry(Path path, int attempt, IOException ex) throws IOException {
        try {
            Thread.sleep(DELETE_RETRY_DELAY_MILLIS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            IOException wrapped = new IOException(
                    "Interrupted while retrying delete for " + path + " after attempt " + attempt,
                    interrupted
            );
            wrapped.addSuppressed(ex);
            throw wrapped;
        }
    }

    private static CopyStats copyTree(Path sourceRoot, Path destinationRoot, CopyMode mode, Options options)
            throws IOException {
        Files.createDirectories(destinationRoot);
        CopyStats stats = new CopyStats();

        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(sourceRoot) && shouldSkipDirectory(sourceRoot, dir, mode, options)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }

                Path destination = destinationRoot.resolve(sourceRoot.relativize(dir).toString()).normalize();
                Files.createDirectories(destination);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (shouldSkipFile(sourceRoot, file, mode)) {
                    return FileVisitResult.CONTINUE;
                }

                Path relative = sourceRoot.relativize(file);
                Path destination = destinationRoot.resolve(relative.toString()).normalize();
                Files.createDirectories(destination.getParent());
                Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING);
                stats.incrementFilesCopied();
                return FileVisitResult.CONTINUE;
            }
        });

        return stats;
    }

    private static boolean shouldSkipDirectory(Path sourceRoot, Path dir, CopyMode mode, Options options) {
        Path relative = sourceRoot.relativize(dir);
        String name = dir.getFileName().toString();
        if (EXCLUDED_DIRECTORY_NAMES.contains(name)) {
            return true;
        }
        if (name.equals(options.generatedFolderName()) || name.equals(options.metaFolderName())) {
            return true;
        }
        return mode == CopyMode.GENERATED_ARTIFACT && isGeneratedMigrationArtifactPath(relative);
    }

    private static boolean shouldSkipFile(Path sourceRoot, Path file, CopyMode mode) {
        Path relative = sourceRoot.relativize(file);
        String fileName = file.getFileName().toString();
        String lower = fileName.toLowerCase(Locale.ROOT);

        if (EXCLUDED_FILE_NAMES.contains(fileName)
                || lower.endsWith(".log")
                || lower.endsWith(".tmp")
                || lower.endsWith(".bak")
                || lower.endsWith(".iml")) {
            return true;
        }

        if (mode == CopyMode.RUNTIME_HOST_BASE && relative.getNameCount() == 1) {
            return fileName.equals("build.gradle")
                    || fileName.equals("build.gradle.template")
                    || fileName.equals("settings.gradle.template");
        }

        if (mode == CopyMode.RUNTIME_HOST_BASE
                && (isUnsupportedRuntimeHostControllerSource(relative)
                || isUnsupportedRuntimeHostServiceSource(relative))) {
            return true;
        }

        return mode == CopyMode.GENERATED_ARTIFACT && isGeneratedMigrationArtifactPath(relative);
    }

    private static boolean isUnsupportedRuntimeHostControllerSource(Path relative) {
        String normalized = relative.toString().replace('\\', '/');
        String prefix = "src/main/java/";
        if (!normalized.startsWith(prefix)) {
            return false;
        }
        String javaSource = normalized.substring(prefix.length());
        for (String pattern : UNSUPPORTED_RUNTIME_HOST_CONTROLLER_SOURCES) {
            if (matchesGlob(javaSource, pattern)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnsupportedRuntimeHostServiceSource(Path relative) {
        String normalized = relative.toString().replace('\\', '/');
        String prefix = "src/main/java/";
        if (!normalized.startsWith(prefix)) {
            return false;
        }
        String javaSource = normalized.substring(prefix.length());
        for (String pattern : UNSUPPORTED_RUNTIME_HOST_SERVICE_SOURCES) {
            if (matchesGlob(javaSource, pattern)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesGlob(String value, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int index = 0; index < pattern.length(); index++) {
            char ch = pattern.charAt(index);
            if (ch == '*') {
                regex.append(".*");
            } else {
                regex.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        return value.matches(regex.toString());
    }

    private static boolean isGeneratedMigrationArtifactPath(Path relative) {
        String normalized = relative.toString().replace('\\', '/');
        // SER-P9.1: the db/migration-plans/ entry was here to stop stale residue from the dead
        // com.finalexec.npdev.migration.* lineage leaking into freshly assembled apps; that lineage
        // is deleted now, so there is nothing left to skip it for.
        return normalized.startsWith("src/main/resources/db/migration/")
                || normalized.startsWith("src/main/resources/db/schema-snapshots/");
    }

    private static void materializeRootTemplate(Path sourceRoot, Path destinationRoot, String fileName) throws IOException {
        Path template = sourceRoot.resolve(fileName + ".template");
        Path legacy = sourceRoot.resolve(fileName);
        Path source = Files.exists(template) ? template : legacy;
        if (!Files.exists(source)) {
            return;
        }

        Files.copy(source, destinationRoot.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
    }

    private static int countSchemaRealizationArtifacts(Path generatedMount) throws IOException {
        Path realizationDir = generatedMount
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("db")
                .resolve("schema-realization");
        if (!Files.isDirectory(realizationDir)) {
            return 0;
        }
        try (var stream = Files.walk(realizationDir)) {
            return (int) stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sql")
                            || path.getFileName().toString().endsWith(".json"))
                    .count();
        }
    }

    /**
     * F2 (FIRST_IMPRESSION_SPEC.md I3): the bulk {@code copyTree} of {@code runtimeHostRoot} at the
     * top of {@link #assemble} carries README.md along with it -- the app a newcomer generates ships
     * with NPDevRuntimeHost's OWN maintainer-facing README ("Provide the template runtime shell that
     * hosts assembled NPDev applications...", byte-identical), not a word about the app itself.
     * Overwrites it, after that copy, with one derived from the compiled model that actually shipped
     * ({@code compiled-model.json} -- unlike the AI-beta-scenario-only {@code model.json}
     * {@link #writeAiBetaLocalProfile} reads, this file is written for every generated app, see
     * {@code GeneratorMainMigrationPlanCliTest}). A plain {@code README.md.template} next to
     * {@code build.gradle.template} (this class's existing convention, via
     * {@link #materializeRootTemplate}) cannot do this: that mechanism is a byte-for-byte copy with
     * no placeholder substitution, and the DoD needs the namespace/version to actually appear.
     */
    private static void writeAppReadme(Options options, Path generatedMount) throws IOException {
        Path compiledModel = generatedMount
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("npdev")
                .resolve("compiled-model.json");
        if (!Files.isRegularFile(compiledModel)) {
            return;
        }

        var root = OBJECT_MAPPER.readTree(compiledModel.toFile());
        String namespace = text(root, "namespace");
        String version = text(root, "version");
        String dslVersion = text(root, "dslVersion");
        String title = namespace.isBlank() ? "NPDev Generated App" : namespace;

        String readme = "# " + title + "\n"
                + "\n"
                + "Generated by NPDev from the model `" + namespace + "`"
                + (version.isBlank() ? "" : " (model version `" + version + "`)")
                + (dslVersion.isBlank() ? "" : ", DSL `" + dslVersion + "`") + ".\n"
                + "**This directory is generated output -- to pick up a model change, re-run\n"
                + "`npdev generate app` against the updated model rather than hand-editing files here.**\n"
                + "\n"
                + "## Run it\n"
                + "\n"
                + "**Build the jar first, whichever way you run the app** -- the generated `Dockerfile`\n"
                + "packages an already-built jar, it does not run Gradle inside the image:\n"
                + "\n"
                + "```sh\n"
                + "./gradlew bootJar\n"
                + "```\n"
                + "\n"
                + "**Then use the launcher -- it provisions a real admin API key for you:**\n"
                + "\n"
                + "```sh\n"
                + "_ops/Run-FinalApp.ps1     # Windows (pwsh)\n"
                + "_ops/run-final-app.sh     # Linux/macOS\n"
                + "```\n"
                + "\n"
                + "On first run this writes a random per-app key to `secrets/api-key.env` and prints it\n"
                + "once (that value is `X-Api-Key` for every `/api/**` call); every later run reuses it.\n"
                + "Open http://localhost:8080 (see `docker-compose.yml`'s `ports:` mapping if you changed\n"
                + "the port at generation time -- it varies per generated app).\n"
                + "\n"
                + "**Escape hatch -- running the jar directly.** The launcher is what provisions the key;\n"
                + "skip it and there is none. Target `prod` (the `dev` profile ships no key of its own,\n"
                + "and an un-profiled boot fails closed by design), and pass one explicitly -- run the\n"
                + "launcher once first to create `secrets/api-key.env`, then:\n"
                + "\n"
                + "```sh\n"
                + "export $(grep NPDEV_AUTH_API_KEYS secrets/api-key.env)\n"
                + "java -jar build/libs/FinalExec-0.1.0.jar --spring.profiles.active=prod\n"
                + "```\n"
                + "\n"
                + "or in Docker:\n"
                + "\n"
                + "```sh\n"
                + "cp .env.example .env    # fill in what it leaves empty (an API-key app: NPDEV_AUTH_APIKEYS)\n"
                + "docker compose up\n"
                + "```\n"
                + "\n"
                + "## Where things are\n"
                + "\n"
                + "- **Admin UI** -- the generated CRUD admin UI is served from the app root (`/`).\n"
                + "- **REST API** -- generated endpoints live under `/api/**`.\n"
                + "- **Login / bootstrap** -- `POST /api/auth/login` mints a session token; the Super User\n"
                + "  bootstrap key is written to `secrets/SUPER_USER_KEY.txt` on first boot; a rebuild keeps\n"
                + "  `secrets/`.\n"
                + "\n"
                + "## Database\n"
                + "\n"
                + "Starts against an embedded dev/test engine by default (no separate database container).\n"
                + "To deploy against Postgres instead (a separate container, durable across restarts),\n"
                + "regenerate this app with `db.engine=Postgres` in `db.definition.json` -- see\n"
                + "`docs/DEPLOYMENT.md` in the NPDev platform repository this app was generated from.\n";

        Files.writeString(options.finalAppRoot().resolve("README.md"), readme);
    }

    /**
     * The staged NPDev platform jars ({@code runtimehost-libs}) this machine will build the app
     * against -- resolved the SAME way {@code scripts/npdev-common.ps1}'s
     * {@code Get-NPDevRuntimeHostLibsDir} does (env var override, else {@code <this repo's
     * parent>/Build/runtimehost-libs}). Single home for the three consumers here
     * ({@link #stageRuntimeHostLibsIntoApp}, {@link #appendRuntimeHostLibsDirDefault}, and the
     * copy that both read), so they cannot drift apart -- the REG-128/REG-144 lesson applied one
     * level tighter.
     */
    private static Path resolveRuntimeHostLibsDir(Options options) {
        String resolved = env.apply("NPDEV_RUNTIMEHOST_LIBS_DIR");
        if (resolved == null || resolved.isBlank()) {
            String buildRoot = env.apply("NPDEV_BUILD_ROOT");
            if (buildRoot != null && !buildRoot.isBlank()) {
                resolved = Path.of(buildRoot).resolve("runtimehost-libs").toString();
            } else {
                Path repoRoot = options.runtimeHostRoot().toAbsolutePath().normalize().getParent();
                resolved = (repoRoot == null ? Path.of(".") : repoRoot.resolveSibling("Build"))
                        .resolve("runtimehost-libs").toString();
            }
        }
        return Path.of(resolved).toAbsolutePath().normalize();
    }

    /**
     * Package-private seam for the env reads this class makes, so tests can pin
     * {@code NPDEV_RUNTIMEHOST_LIBS_DIR} without reflection over JDK internals. A plain static
     * function field -- the same shape {@code scripts/quality/check-*.py} tests swap
     * ({@code shutil.which}); production callers are unaffected (it is assigned once at class
     * load to {@link System#getenv}).
     */
    static java.util.function.Function<String, String> env =
            System::getenv;

    /**
     * D1 (Cold Clone Audit 2026-08-28): copy the staged NPDev platform jars into the app's OWN
     * {@code libs/npdev-runtime/}, so the app carries what it needs to build -- the app then builds
     * on a machine that has no NPDev clone, no {@code Build/runtimehost-libs}, nothing staged at
     * all. Same assembly-time pattern {@link #linkSealedPacks} already uses (copy into the app,
     * prefer the app-local copy at build time), applied to the runtime libs rather than only to
     * sealed packs.
     *
     * <p>Only the jars AND their manifest are copied -- nothing else from the staging dir (no
     * scripts, no README); the manifest is what {@code verifyNpdevRuntimeHostLibs} in the assembled
     * app's build.gradle reads to know which jars are required, so it must travel with them.
     *
     * @return true when the app now carries its own copy (the staging dir existed and had jars),
     *         false when there was nothing to copy (setup never run) -- the caller bakes the old
     *         absolute-path default in that case, and the app keeps today's behavior (you must run
     *         {@code npdev setup} first).
     */
    private static boolean stageRuntimeHostLibsIntoApp(Options options) throws IOException {
        Path runtimeHostLibsDir = resolveRuntimeHostLibsDir(options);
        if (!Files.isDirectory(runtimeHostLibsDir)) {
            return false;
        }
        List<Path> jars;
        try (var stream = Files.list(runtimeHostLibsDir)) {
            jars = stream
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        if (jars.isEmpty()) {
            return false;
        }
        Path manifest = runtimeHostLibsDir.resolve("runtimehost-libs-manifest.json");
        // RUN-34: requiredStagedJars is the authoritative set of jars the CURRENT source tree
        // produces -- sync-runtimehost-libs.ps1 derives it from the freshly built outputs and, by
        // design, never deletes the stale jars a module rename leaves behind in the cache (they are
        // only ever reported under the sync report's externalOrMissing, never removed). Copying
        // every cache jar verbatim therefore stages old + new copies of the same classes
        // (dsl-0.1.0.jar beside npdev-dsl-0.1.0.jar) into the app, and Gradle resolves the
        // duplicate nondeterministically -- scattered "cannot find symbol" compile errors that
        // masquerade as intermittent staleness. Filter the copy by the manifest. When the manifest
        // is absent, keep the legacy copy-everything behavior: verifyNpdevRuntimeHostLibs in the
        // assembled build already fails loud about that case, and this method's own warning below
        // names it.
        com.fasterxml.jackson.databind.node.ObjectNode manifestNode = null;
        Set<String> requiredJarNames = null;
        if (Files.isRegularFile(manifest)) {
            manifestNode = (com.fasterxml.jackson.databind.node.ObjectNode) OBJECT_MAPPER.readTree(manifest.toFile());
            Set<String> required = new LinkedHashSet<>();
            for (JsonNode entry : manifestNode.path("requiredStagedJars")) {
                if (entry.isTextual() && !entry.asText().isBlank()) {
                    required.add(entry.asText());
                }
            }
            if (!required.isEmpty()) {
                requiredJarNames = required;
            }
        }

        boolean manifestCopied = false;
        Path appOwnedLibsDir = options.finalAppRoot().resolve("libs").resolve("npdev-runtime");
        Files.createDirectories(appOwnedLibsDir);

        Set<String> namesToStage = new LinkedHashSet<>();
        for (Path jar : jars) {
            String name = jar.getFileName().toString();
            if (requiredJarNames == null || requiredJarNames.contains(name)) {
                namesToStage.add(name);
            }
        }

        // RUN-34 (destination half): the app-owned dir can also carry jars from a PREVIOUS
        // generation -- the deleteBeforeMount=false regeneration path reuses it, so a jar that is
        // no longer staged (module renamed/removed upstream) would otherwise sit beside the current
        // one forever. Remove anything there that is not about to be (re)staged, so even a clean
        // source cache cannot leave a stale duplicate behind.
        try (var stream = Files.list(appOwnedLibsDir)) {
            for (Path stale : stream
                    .filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .filter(Files::isRegularFile)
                    .toList()) {
                if (!namesToStage.contains(stale.getFileName().toString())) {
                    Files.deleteIfExists(stale);
                }
            }
        }

        for (Path jar : jars) {
            if (namesToStage.contains(jar.getFileName().toString())) {
                Files.copy(jar, appOwnedLibsDir.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (manifestNode != null) {
            // PORT-1 (Cold Clone Audit follow-up, 2026-08-28): sync-runtimehost-libs.ps1's manifest
            // carries a "sourceDiscoveredJars" field with the ABSOLUTE build-machine path each jar
            // was copied from -- meaningful provenance where the manifest normally lives (the
            // staging cache, never shipped anywhere), but verifyNpdevRuntimeHostLibs in
            // build.gradle.template reads ONLY requiredStagedJars (jar names, no paths). Copying the
            // manifest verbatim into the app baked the generating machine's own path into a file
            // meant to travel with the app -- exactly the portability leak D1 exists to close.
            // Strip it before the copy; the app-owned manifest keeps every field the build actually
            // reads.
            manifestNode.remove("sourceDiscoveredJars");
            OBJECT_MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValue(appOwnedLibsDir.resolve(manifest.getFileName()).toFile(), manifestNode);
            manifestCopied = true;
        }
        // 50 jars / ~6.9 MB per the audit's measurement; a warning (not a failure) if the manifest
        // did not travel -- the build's verify task will fail loudly and name it if it matters.
        if (!manifestCopied) {
            System.out.println("npdev generate app: WARNING -- staged runtimehost-libs had no "
                    + "runtimehost-libs-manifest.json; the app's self-contained copy will fail "
                    + "verifyNpdevRuntimeHostLibs until the manifest is present.");
        }
        System.out.println("npdev generate app: staged " + namesToStage.size() + " NPDev platform jar(s) "
                + "into the app at libs/npdev-runtime/ -- this app now builds without the staging "
                + "directory (" + runtimeHostLibsDir + ")");
        return true;
    }

    /**
     * REG-128 / N2 (FIRST_IMPRESSION_PLAN.md I8): {@code resolveNpdevRuntimeLibsDir} in the
     * materialized {@code build.gradle} (see {@code NPDevRuntimeHost/build.gradle.template}) walks
     * UP from the assembled app's own directory looking for a sibling {@code .npdev-root} marker --
     * a heuristic that only works when the assembled app happens to sit nested under (or beside) the
     * source repo it was generated from. An app assembled anywhere else (the common case: {@code
     * --output} deliberately points OUTSIDE this repo, per this README's own Quickstart) never finds
     * the marker and falls through to a nonsensical relative fallback, so {@code ./gradlew bootJar}
     * cannot find the platform jars even after {@code sync-runtimehost-libs.ps1 -BuildLocalJars} ran
     * successfully.
     *
     * <p>Appends (never overwrites -- {@code NPDevRuntimeHost/gradle.properties}'s own REG-10
     * comment explains why the checked-in template must never carry a hardcoded path) a resolved
     * {@code npdevRuntimeHostLibsDir} default to the assembled app's {@code gradle.properties},
     * computed the SAME way {@code scripts/npdev-common.ps1}'s {@code Get-NPDevRuntimeHostLibsDir}
     * does (env var override, else {@code <this repo's parent>/Build/runtimehost-libs}) -- so a
     * freshly generated app finds the jars {@code sync-runtimehost-libs.ps1}'s OWN default just
     * wrote, with no manual step. Because this always bakes a value into {@code gradle.properties},
     * and {@code providers.gradleProperty()} can't tell "explicit -P" apart from "read from the
     * properties file", a build-time {@code NPDEV_RUNTIMEHOST_LIBS_DIR} env var override would be
     * permanently shadowed by this generation-time default -- REG-137 fixed this by having the
     * template check the env var BEFORE the gradle property. An explicit
     * {@code -PnpdevRuntimeHostLibsDir=...} passed to a later {@code gradlew} invocation still wins
     * whenever no env var is set.
     *
     * <p>D1 (Cold Clone Audit 2026-08-28): when {@code stageRuntimeHostLibsIntoApp} succeeded, the
     * baked default is the APP-RELATIVE {@code libs/npdev-runtime} instead of the absolute staging
     * path -- the app carries its jars, so it must not point at a directory that only exists on the
     * machine that generated it. Gradle resolves a relative value against the app root, and an
     * explicit env var / {@code -P} still wins over it (REG-137's precedence is untouched); the
     * packaged-app proof tests pass {@code -P} at boot and are unaffected. When there was nothing to
     * copy (setup never run on the generating machine), the legacy absolute default is baked and the
     * app keeps today's "run npdev setup first" behavior.
     */
    private static void appendRuntimeHostLibsDirDefault(Options options, boolean selfContainedLibs) throws IOException {
        Path repoRoot = options.runtimeHostRoot().toAbsolutePath().normalize().getParent();
        if (repoRoot == null) {
            return;
        }
        // D1: prefer the app-relative home when the copy succeeded (the app owns its jars).
        String propertyValue = selfContainedLibs
                ? "libs/npdev-runtime"
                : resolveRuntimeHostLibsDir(options).toString().replace('\\', '/');

        Path gradleProperties = options.finalAppRoot().resolve("gradle.properties");
        String appended = "\n# npdev generate app (REG-128): resolved default for this machine/session --\n"
                + "# an explicit -PnpdevRuntimeHostLibsDir=... on the gradlew command line still wins.\n"
                + "npdevRuntimeHostLibsDir=" + propertyValue + "\n";
        Files.writeString(
                gradleProperties, appended, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND
        );
    }

    /**
     * deps-and-java/PLAN.md W1.4: append-only, mirroring {@link #appendRuntimeHostLibsDirDefault}'s
     * own convention (REG-128) -- always bakes the resolved value in, even when it is the same 17
     * the template's own fallback would already pick, so gradle.properties is never ambiguous about
     * what level a given generated app actually targets.
     */
    private static void appendAppJavaVersionDefault(Options options) throws IOException {
        Path gradleProperties = options.finalAppRoot().resolve("gradle.properties");
        String appended = "\n# npdev generate app (deps-and-java/PLAN.md W1.4): this app's own Gradle toolchain level --\n"
                + "# from config.json's build.javaVersion (default 17 when absent).\n"
                + "npdevAppJavaVersion=" + options.javaVersion() + "\n";
        Files.writeString(
                gradleProperties, appended, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND
        );
    }

    private static void writeAiBetaLocalProfile(Options options, Path generatedMount) throws IOException {
        Path generatedModel = generatedMount
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("npdev")
                .resolve("model.json");
        if (!Files.isRegularFile(generatedModel)) {
            return;
        }

        var root = OBJECT_MAPPER.readTree(generatedModel.toFile());
        var metadata = root.path("metadata");
        String scenarioId = text(metadata, "scenarioId");
        // R7 Stage A (fail closed, SEC-1): this list used to start pre-seeded with the same
        // "api-dev"/"dev-key" ADMIN pair RuntimeApiKeyAuthFilter's own removed static fallback
        // granted -- a second, independent copy of the identical hole in a different generated file.
        // It now only ever encodes genuinely-declared metadata.auth.testUsers[] entries.
        List<ApiKeyMapping> mappings = new ArrayList<>();

        for (var userNode : metadata.path("auth").path("testUsers")) {
            String userId = text(userNode, "userId");
            String tenantId = text(userNode, "tenantId");
            if (userId.isBlank() || tenantId.isBlank()) {
                continue;
            }
            List<String> roles = new ArrayList<>();
            for (var roleNode : userNode.path("roles")) {
                String role = roleNode.asText("").trim();
                if (!role.isBlank()) {
                    roles.add(role);
                }
            }
            if (!roles.isEmpty()) {
                String apiKey = "ai-" + slug(scenarioId) + "-" + slug(userId);
                mappings.add(new ApiKeyMapping(apiKey, tenantId, userId, List.copyOf(roles)));
            }
        }
        if (mappings.isEmpty()) {
            return;
        }

        String encodedMappings = encodeMappings(mappings);
        StringBuilder yaml = new StringBuilder();
        yaml.append("# Generated by NPDevGenerator for expanded Beta 0 local smoke evidence.\n");
        yaml.append("npdev:\n");
        yaml.append("  auth:\n");
        yaml.append("    mode: apikey\n");
        yaml.append("    api-keys: \"").append(escapeYamlDoubleQuoted(encodedMappings)).append("\"\n");
        yaml.append("  security:\n");
        yaml.append("    apiKey:\n");
        yaml.append("      required: true\n");
        yaml.append("    encodedMappings: \"").append(escapeYamlDoubleQuoted(encodedMappings)).append("\"\n");
        yaml.append("    apiKeys:\n");
        for (ApiKeyMapping mapping : mappings) {
            yaml.append("      ").append(mapping.apiKey()).append(":\n");
            yaml.append("        actor: ").append(mapping.actorId()).append("\n");
            yaml.append("        tenant: ").append(mapping.tenantId()).append("\n");
            yaml.append("        roles: [").append(String.join(", ", mapping.roles())).append("]\n");
        }

        Path destination = options.finalAppRoot()
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("application-ai-beta-local.yml");
        Files.createDirectories(destination.getParent());
        Files.writeString(destination, yaml.toString());
    }

    private static String encodeMappings(List<ApiKeyMapping> mappings) {
        List<String> encoded = new ArrayList<>();
        for (ApiKeyMapping mapping : mappings) {
            encoded.add(mapping.apiKey() + "=" + mapping.tenantId() + ":" + mapping.actorId() + ":"
                    + String.join("|", mapping.roles()));
        }
        return String.join(";", encoded);
    }

    private static String text(com.fasterxml.jackson.databind.JsonNode node, String fieldName) {
        var value = node == null ? null : node.get(fieldName);
        return value == null || value.isNull() ? "" : value.asText("").trim();
    }

    private static String slug(String value) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        normalized = normalized.replaceAll("^-+|-+$", "");
        return normalized.isBlank() ? "user" : normalized;
    }

    private static String escapeYamlDoubleQuoted(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void writeSchemaRealizationManifest(
            Options options,
            int schemaRealizationSqlCount
    ) throws IOException {
        Path destination = schemaRealizationManifestPath(options);
        Files.createDirectories(destination.getParent());

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("manifestVersion", "1.0.0");
        manifest.put("surfaceName", "NPDev Schema Realization Support");
        manifest.put("surfaceType", "schema-realization");
        manifest.put("supportStatus", "supported");
        manifest.put("deliveryMode", "recreate-style-app");
        manifest.put("supportedWorkflow", List.of("validate", "compile", "generate", "assemble", "build", "run", "verify"));
        manifest.put("schemaRealizationEnabled", true);
        manifest.put("upgradeManagementSupported", false);
        manifest.put("upgradeManagementStatus", "unsupported");
        manifest.put("canonicalRuntimeSchemaSqlPath", "src/main/resources/db/schema-realization");
        manifest.put("businessSchemaRealizationSqlFilePattern", "V*__npdev_schema_realization.sql");
        manifest.put("schemaRealizationSqlCount", schemaRealizationSqlCount);
        manifest.put("runtimeSchemaSqlPattern", "V*.sql");
        // Insertion-ordered, not Map.of(...): java.util.Map.of produces an ImmutableCollections.MapN
        // whose iteration order is randomized per-JVM by ImmutableCollections.SALT. Jackson serializes
        // maps in iteration order, so a Map.of here made this manifest's two storageBoundary keys emit
        // in a run-to-run varying order -- the sole source of GATE-DET-1's byte-nondeterminism.
        Map<String, Object> storageBoundary = new LinkedHashMap<>();
        storageBoundary.put("runtimeTables", "NPDev execution, audit, trace, scheduling, and reliability data");
        storageBoundary.put("businessTables", "Generated model concept data");
        manifest.put("storageBoundary", storageBoundary);
        manifest.put("generatedArtifactMount", options.generatedFolderName());
        manifest.put("internalAnalysisArtifacts", List.of());
        manifest.put(
                "notes",
                List.of(
                        "Repeatable schema SQL supports recreate-style app realization.",
                        "Stateful upgrade management remains outside the supported public NPDev path."
                )
        );

        OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValue(destination.toFile(), manifest);
    }

    private static Path schemaRealizationManifestPath(Options options) {
        return options.finalAppRoot()
                .resolve("src")
                .resolve("main")
                .resolve("resources")
                .resolve("npdev")
                .resolve("support")
                .resolve("schema-realization.manifest.json");
    }

    private enum CopyMode {
        RUNTIME_HOST_BASE,
        GENERATED_ARTIFACT,
        /** R10 (EXT-1, "custom-screen mount"): author-supplied companion web assets (hand-written
         *  HTML/CSS/JS screens). Gets only the generic {@link #EXCLUDED_DIRECTORY_NAMES}/
         *  {@link #EXCLUDED_FILE_NAMES} filtering that every copy mode already applies -- none of
         *  {@link #RUNTIME_HOST_BASE}'s controller/service-source exclusions or
         *  {@link #GENERATED_ARTIFACT}'s migration-artifact skip apply to a plain asset tree. */
        WEB_ASSETS
    }

    private record ApiKeyMapping(String apiKey, String tenantId, String actorId, List<String> roles) {
        ApiKeyMapping {
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    private static final class CopyStats {
        private int filesCopied;

        int filesCopied() {
            return filesCopied;
        }

        void incrementFilesCopied() {
            filesCopied++;
        }
    }

    public record Options(
            Path runtimeHostRoot,
            Path generatedArtifactRoot,
            Path finalAppRoot,
            Path canonicalMigrationsDir,
            String generatedFolderName,
            String metaFolderName,
            boolean deleteBeforeMount,
            /** deps-and-java/PLAN.md W1.3/W1.4: the generated app's own Gradle toolchain level
             *  (config.json's build.javaVersion, already validated against {17,21} by the caller).
             *  Platform modules never read this -- only the assembled app's own gradle.properties. */
            int javaVersion,
            /**
             * R10 (EXT-1, "custom-screen mount"). Optional: a directory of author-supplied,
             * hand-written screens (HTML/CSS/JS -- {@code capability.plugin.json}'s sibling
             * convention for a raw asset tree with no model-side declaration at all). Null means
             * "no companion web assets for this app" -- zero behavior change for every caller that
             * doesn't pass one. When present, its contents are copied into
             * {@code <finalAppRoot>/src/main/resources/static}, served same-origin at
             * {@code http://localhost:<port>/<file>} (no CORS, static is exempt from the API-key
             * filter) -- the exact mechanism {@code Build-NpdevApp.ps1}'s retired step 4b used to
             * perform in PowerShell, moved here so every caller (Build-NpdevApp.ps1,
             * Build-ClaudeApp.ps1, {@code npdev generate app}) gets the identical result instead of
             * each maintaining its own copy.
             */
            Path webAssetsRoot,
            /**
             * BUILD-2 (BT-2's own "the linking" follow-on): pre-built sealed pack jars to link into
             * this app instead of generating their sources -- see {@link #linkSealedPacks(Options)}.
             * Empty (never null after {@link #normalized()}) for every caller that doesn't pass one --
             * zero behavior change, same opt-in discipline {@link #webAssetsRoot} already established.
             */
            List<SealedPackLink> sealedPackLinks
    ) {
        /**
         * Backward-compatible constructor for every caller written before {@link #sealedPackLinks}
         * existed (GeneratorMain, every existing test) -- delegates with an empty link list, so none
         * of them need editing for this record to grow a tenth component.
         */
        public Options(
                Path runtimeHostRoot,
                Path generatedArtifactRoot,
                Path finalAppRoot,
                Path canonicalMigrationsDir,
                String generatedFolderName,
                String metaFolderName,
                boolean deleteBeforeMount,
                int javaVersion,
                Path webAssetsRoot
        ) {
            this(runtimeHostRoot, generatedArtifactRoot, finalAppRoot, canonicalMigrationsDir,
                    generatedFolderName, metaFolderName, deleteBeforeMount, javaVersion, webAssetsRoot,
                    List.of());
        }

        Options normalized() {
            return new Options(
                    normalize(runtimeHostRoot),
                    normalize(generatedArtifactRoot),
                    normalize(finalAppRoot),
                    canonicalMigrationsDir == null ? null : normalize(canonicalMigrationsDir),
                    normalizeName(generatedFolderName, DEFAULT_GENERATED_FOLDER_NAME),
                    normalizeName(metaFolderName, "npdev-meta"),
                    deleteBeforeMount,
                    javaVersion <= 0 ? 17 : javaVersion,
                    webAssetsRoot == null ? null : normalize(webAssetsRoot),
                    sealedPackLinks == null ? List.of() : List.copyOf(sealedPackLinks)
            );
        }

        private static Path normalize(Path path) {
            if (path == null) {
                return null;
            }
            return path.toAbsolutePath().normalize();
        }

        private static String normalizeName(String value, String fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            return value.trim();
        }
    }

    public record AssemblyResult(
            Path finalAppRoot,
            Path generatedMount,
            int runtimeHostFilesCopied,
            int generatedFilesCopied,
            int schemaRealizationArtifactsCopied,
            int webAssetsFilesCopied
    ) {
    }
}
