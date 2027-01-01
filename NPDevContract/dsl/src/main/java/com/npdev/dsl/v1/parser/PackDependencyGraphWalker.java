package com.npdev.dsl.v1.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.pack.MinimalVersionSelector;
import com.npdev.dsl.v1.pack.NetworkPolicy;
import com.npdev.dsl.v1.pack.PackCache;
import com.npdev.dsl.v1.pack.PackCoordinate;
import com.npdev.dsl.v1.pack.PackLockFile;
import com.npdev.dsl.v1.pack.PackMigrationChain;
import com.npdev.dsl.v1.pack.PackMigrationChainSynthesizer;
import com.npdev.dsl.v1.pack.PackMigrationComposer;
import com.npdev.dsl.v1.pack.PackVersion;
import com.npdev.dsl.v1.pack.PackVersionConstraint;
import com.npdev.dsl.v1.pack.RemotePackFetcher;
import com.npdev.dsl.v1.validation.ValidationDiagnostic;
import com.npdev.dsl.v1.validation.ValidationSeverity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * PK-3: transitive pack dependency resolution -- a pack may itself declare {@code packs[]} (its
 * own dependencies), discovered recursively with packId-keyed cycle detection (a diamond, e.g.
 * {@code app->crm->user}, {@code app->billing->user}, is NOT a cycle -- only a back-edge to a
 * packId already on the CURRENT DFS path is) and DoS caps on both graph depth and total resolved
 * pack count.
 *
 * <p>Qualifier assignment (which namespace prefix a pack's own content is merged under) follows
 * one rule: a packId's qualifier is the app's own direct {@code as} alias iff it is a direct
 * app import; otherwise it is the pack's own real id. This mirrors PK-2's {@code
 * recordPhysicalQualifiers} precedent of deriving identity from a pack's own id, never an alias,
 * and is why a dependency's own hardcoded {@code realPackId::Name} cross-pack reference resolves
 * correctly with zero rewriting in the common (no-alias-collision) case: the dependency is always
 * merged under its own real id unless the app itself also directly, separately aliases it (the
 * {@code allowSideBySide} case, handled separately).
 *
 * <p>Sole call site: {@link ModelSourceResolver#resolvePacks}.
 */
final class PackDependencyGraphWalker {

    /** DoS guard (PK-3 "Breaks"): a pack dependency chain deeper than this is refused by name. */
    static final int MAX_PACK_DEPTH = 8;
    /** DoS guard (PK-3 "Breaks"): a graph resolving more distinct packs than this is refused. */
    static final int MAX_RESOLVED_PACKS = 200;

    private final ModelSourceResolver resolver;
    private final ModelSourceResolver.ResolutionState state;
    private final Path rootDirectory;
    private final String rootDslVersion;

    private final Map<String, ObjectNode> packNodeById = new LinkedHashMap<>();
    private final Map<String, Path> packFileById = new LinkedHashMap<>();
    private final Map<String, Set<String>> dependencyGraph = new LinkedHashMap<>();
    private final Map<String, String> qualifierById = new LinkedHashMap<>();
    private final Map<String, List<MinimalVersionSelector.Requirement>> requirementsByPackId = new LinkedHashMap<>();
    private final List<ModelSourceResolver.PackRequirementEntry> packRequirements = new ArrayList<>();
    /** PK-5: real packId -> the exact {@code packs[].from} coordinate it was resolved from, for
     *  every DIRECT import that used {@code from} instead of {@code $ref}. Empty for every packId
     *  resolved the pre-PK-5 way (local {@code $ref}, including every transitive dependency --
     *  {@code from} is direct-app-import-only in this slice; see {@link #defaultPackFile}'s own
     *  doc). Drives {@link #toLockEntries} / {@link #checkLock}'s sourcePath computation (a remote
     *  pack's file lives in the shared {@link PackCache}, which can be on a different filesystem
     *  root than the app -- {@link Path#relativize} across drive roots throws on Windows). */
    private final Map<String, String> fromByPackId = new LinkedHashMap<>();
    /** PACK-9: the path that first reached each packId (mirrors {@link #packRequirements}'s own
     *  path-recording, but for EVERY resolved pack, not just ones with a non-empty {@code requires})
     *  -- needed so a {@code role('logicalName')} refusal can name "via a -> b -> c" the same way the
     *  existing {@code requires.roles} presence refusal already does. */
    private final Map<String, List<String>> pathByPackId = new LinkedHashMap<>();
    /** The model's own direct imports by REAL pack id (never an alias; side-by-side copies excluded), filled by the first
     *  pass of {@link #run} before any discovery: a bare dependency of one pack resolves to a sibling import wherever it is
     *  listed in packs[] (order-independent), instead of only to ones already discovered. */
    private final Map<String, DirectImport> directImportByRealId = new LinkedHashMap<>();
    private boolean anyRemoteDirectImport = false;
    private final NetworkPolicy networkPolicy;
    /** PACK-9: the app's root {@code provides} object -- {@code null} for the CLI-only paths
     *  ({@code pack add}/{@code update}/{@code list}/{@code why}), whose own merged output is never
     *  consumed by their callers (see {@link #applyMigrationChains}'s doc for the same distinction).
     *  Non-null only for the real generate/validate path. */
    private final JsonNode provides;
    /** PACK-9: whether {@code role('logicalName')} tokens in a resolved pack's JSON should be
     *  rewritten (and an unbound one refused) during this run -- false for every CLI-only path, so
     *  {@code npdev pack add/update/list/why} never refuses over a binding its own throwaway merge
     *  result doesn't need. */
    private final boolean rewriteRoleBindings;

    private PackDependencyGraphWalker(
            ModelSourceResolver resolver,
            ModelSourceResolver.ResolutionState state,
            String rootDslVersion,
            NetworkPolicy networkPolicy,
            JsonNode provides,
            boolean rewriteRoleBindings
    ) {
        this.resolver = resolver;
        this.state = state;
        this.rootDirectory = state.rootDirectory;
        this.rootDslVersion = rootDslVersion;
        this.networkPolicy = networkPolicy;
        this.provides = provides;
        this.rewriteRoleBindings = rewriteRoleBindings;
    }

    static List<ModelSourceResolver.PackRequirementEntry> resolve(
            ModelSourceResolver resolver,
            ArrayNode packsNode,
            ObjectNode resolved,
            Path modelFile,
            ModelSourceResolver.ResolutionState state,
            JsonNode provides
    ) throws IOException {
        return resolve(resolver, packsNode, resolved, modelFile, state, true, provides);
    }

    /**
     * @param enforceLock false for the CLI's own pack add/update/why commands, which must be able
     *                    to run discovery+MVS BEFORE a lock exists (that's the whole point of
     *                    `add`/`update` -- they're what WRITES the lock in the first place) or
     *                    without caring about lock staleness at all (`why` is always a fresh live
     *                    computation, per the card's own spec). Every other caller (real model
     *                    resolution -- generation, validation) always enforces it.
     */
    static List<ModelSourceResolver.PackRequirementEntry> resolve(
            ModelSourceResolver resolver,
            ArrayNode packsNode,
            ObjectNode resolved,
            Path modelFile,
            ModelSourceResolver.ResolutionState state,
            boolean enforceLock,
            JsonNode provides
    ) throws IOException {
        String rootDslVersion = resolved.has("dslVersion")
                ? ModelSourceResolver.textOrBlank(resolved.get("dslVersion"))
                : ModelAst.DEFAULT_DSL_VERSION;
        // PK-5 step 2 ("Distribution", PACK-ROADMAP.md card PK-5): this is the ONLY call site
        // ModelSourceResolver.resolvePacks uses (the real generate/validate path), and
        // NetworkPolicy.DENIED is hardcoded here -- not threaded in from any caller -- so a future
        // edit cannot quietly reintroduce a fetch on this path without also having to change this
        // literal line. See NetworkPolicy's own doc for the full guarantee.
        PackDependencyGraphWalker walker =
                new PackDependencyGraphWalker(resolver, state, rootDslVersion, NetworkPolicy.DENIED, provides, true);
        walker.run(packsNode, resolved, modelFile, enforceLock);
        return walker.packRequirements;
    }

    /** CLI-only entry point (pack add/update/list/why): returns the walker instance itself, so the
     *  caller can pull lock entries / why-requirements / resolved packIds off it -- never enforces
     *  the lock (see {@link #resolve(ModelSourceResolver, ArrayNode, ObjectNode, Path, ModelSourceResolver.ResolutionState, boolean)}).
     *  {@code networkPolicy} is the caller's choice, unlike the real-resolution overload above --
     *  {@code pack add}/{@code update} pass {@link NetworkPolicy#ALLOWED} (they are the one phase
     *  that may fetch); {@code pack list}/{@code why} pass {@link NetworkPolicy#DENIED} (neither
     *  ever fetches -- they only read an existing lock or dry-run the local-file graph). */
    static PackDependencyGraphWalker resolveForCli(
            ModelSourceResolver resolver,
            ArrayNode packsNode,
            ObjectNode resolved,
            Path modelFile,
            ModelSourceResolver.ResolutionState state,
            NetworkPolicy networkPolicy
    ) throws IOException {
        String rootDslVersion = resolved.has("dslVersion")
                ? ModelSourceResolver.textOrBlank(resolved.get("dslVersion"))
                : ModelAst.DEFAULT_DSL_VERSION;
        PackDependencyGraphWalker walker =
                new PackDependencyGraphWalker(resolver, state, rootDslVersion, networkPolicy, null, false);
        walker.run(packsNode, resolved, modelFile, false);
        return walker;
    }

    /** CLI-only accessor (pack add/update/list/why): the graph {@link #run} just resolved, keyed
     *  by packId. Only meaningful after {@code run} has completed. */
    Map<String, PackLockFile.LockedPack> toLockEntries() throws IOException {
        Map<String, PackLockFile.LockedPack> entries = new LinkedHashMap<>();
        for (String packId : packNodeById.keySet()) {
            Path packFile = packFileById.get(packId);
            String version = ModelSourceResolver.textOrBlank(packNodeById.get(packId).get("version"));
            String from = fromByPackId.getOrDefault(packId, "");
            entries.put(packId, new PackLockFile.LockedPack(
                    version, digestFor(packFile, from), sourcePathFor(packFile, from), "", from));
        }
        return entries;
    }

    /** PK-5: a LOCAL pack's sourcePath is the app-relative path to its {@code $ref} file. A REMOTE
     *  pack's is relative to the {@link PackCache} root ({@link PackCache#lockSourcePath}) -- an
     *  absolute cache path names one user's home directory, so a committed lock carrying it only
     *  ever satisfied {@link #checkLock} on the machine that wrote it (REG-250). */
    private String sourcePathFor(Path packFile, String from) throws IOException {
        if (from.isEmpty()) {
            return rootDirectory.relativize(packFile).toString().replace('\\', '/');
        }
        return PackCache.lockSourcePath(digestFor(packFile, from).substring("sha256:".length()));
    }

    /**
     * PK-5 (post-review fix): a LOCAL pack's digest is (as before) {@link PackLockFile#sha256} over
     * its own {@code pack.json} bytes only. A REMOTE pack's digest MUST instead be the exact string
     * {@link PackCache} used as that entry's directory name -- which, since {@link PackCache#store}
     * now hashes the WHOLE fetched tree (post-review fix, not just {@code pack.json}), is no longer
     * the same value {@code PackLockFile.sha256(packFile)} would compute over the single cached
     * {@code pack.json} file. Recomputing a second, different hash here and writing THAT into
     * {@code npdev.lock} would desynchronize the lock's {@code digest} field from the cache
     * directory it is supposed to key into -- the DENIED-path lookup in {@link
     * #resolveRemotePackFile} would then try to {@code PackCache.read} a digest that names no real
     * cache entry. The one value guaranteed to always agree with the cache directory's own name,
     * with zero risk of drift and no extra tree walk, is the directory name itself:
     * {@code packFile}'s parent IS {@code <cacheRoot>/sha256/<digest>}, by construction of {@link
     * PackCache#entryDir}.
     */
    private String digestFor(Path packFile, String from) throws IOException {
        if (from.isEmpty()) {
            return PackLockFile.sha256(packFile);
        }
        Path entryDir = packFile.getParent();
        String hex = entryDir == null || entryDir.getFileName() == null ? "" : entryDir.getFileName().toString();
        return "sha256:" + hex;
    }

    /** CLI-only accessor ({@code npdev pack why}): every constraint any pack in the graph placed
     *  on {@code packId}, plus which one determined the final selection (the highest minimum). */
    List<MinimalVersionSelector.Requirement> requirementsFor(String packId) {
        return requirementsByPackId.getOrDefault(packId, List.of());
    }

    /** CLI-only accessor: every packId the graph resolved (for {@code npdev pack list}'s live
     *  dry-run when no lock exists yet). */
    Set<String> resolvedPackIds() {
        return packNodeById.keySet();
    }

    private record DirectImport(
            String path, Path packFile, ObjectNode packNode, String realPackId, String qualifier,
            boolean allowSideBySide, boolean hasAlias, String from) {
    }

    private void run(ArrayNode packsNode, ObjectNode resolved, Path modelFile, boolean enforceLock) throws IOException {
        Set<String> usedNamespaces = new LinkedHashSet<>();
        List<DirectImport> directImports = new ArrayList<>();

        int index = 0;
        for (JsonNode packRefNode : packsNode) {
            String path = "/packs/" + index;
            if (!packRefNode.isObject()) {
                throw ModelSourceResolver.error(modelFile, path, "Pack import must be a JSON object with $ref");
            }
            ObjectNode packRef = (ObjectNode) packRefNode;
            JsonNode refNode = packRef.get("$ref");
            JsonNode fromNode = packRef.get("from");
            boolean hasRef = refNode != null && refNode.isTextual() && !refNode.asText("").isBlank();
            boolean hasFrom = fromNode != null && fromNode.isTextual() && !fromNode.asText("").isBlank();
            if (hasRef == hasFrom) {
                throw ModelSourceResolver.error(modelFile, path, "Pack import must declare exactly one of "
                        + "'$ref' (a local file) or 'from' (a remote coordinate, PK-5) -- never both, never neither");
            }
            if (packRef.has("provides")) {
                throw ModelSourceResolver.error(modelFile, path + "/provides", ModelSourceResolver.MISPLACED_PROVIDES);
            }

            Path packFile;
            String fromCoordinate = "";
            if (hasRef) {
                packFile = ModelSourceResolver.resolvePackPath(refNode.asText(), modelFile, rootDirectory);
            } else {
                fromCoordinate = fromNode.asText().trim();
                packFile = resolveRemotePackFile(fromCoordinate, path, modelFile);
                anyRemoteDirectImport = true;
            }
            ObjectNode packNode = loadAndResolvePack(packFile, 1);
            String realPackId = ModelSourceResolver.textOrBlank(packNode.get("pack"));
            if (!fromCoordinate.isEmpty()) {
                fromByPackId.put(realPackId, fromCoordinate);
            }

            String qualifier = ModelSourceResolver.resolvePackNamespace(packRef, packNode, modelFile, packFile, path);
            String namespaceKey = qualifier.toLowerCase(Locale.ROOT);
            if (!usedNamespaces.add(namespaceKey)) {
                throw ModelSourceResolver.error(modelFile, path + "/as", "Duplicate pack namespace alias: " + qualifier);
            }
            boolean allowSideBySide = packRef.has("allowSideBySide") && packRef.get("allowSideBySide").asBoolean(false);
            DirectImport direct = new DirectImport(
                    path, packFile, packNode, realPackId, qualifier, allowSideBySide, packRef.has("as"), fromCoordinate);
            directImports.add(direct);
            if (!allowSideBySide) {
                directImportByRealId.putIfAbsent(realPackId, direct);
            }
            index++;
        }

        // Two passes on purpose: every direct import's own file/realPackId is resolved above
        // BEFORE any discovery runs, so the collision check below (an earlier direct import's own
        // transitive walk already having claimed this same real packId under a DIFFERENT file) is
        // decided the same way regardless of how deep that earlier walk went before reaching here.
        for (DirectImport direct : directImports) {
            if (packNodeById.containsKey(direct.realPackId())) {
                Path existingFile = packFileById.get(direct.realPackId());
                if (existingFile.equals(direct.packFile())) {
                    // Same physical file already resolved transitively -- a harmless direct
                    // re-declaration of what would have been pulled in anyway.
                    qualifierById.put(direct.realPackId(), direct.qualifier());
                    continue;
                }
                if (!direct.allowSideBySide()) {
                    throw ModelSourceResolver.error(modelFile, direct.path(), "Pack '" + direct.realPackId()
                            + "' is imported directly here (" + direct.packFile() + ") but a different file for "
                            + "the same pack id is already resolved elsewhere in this model's dependency graph ("
                            + existingFile + ") -- set allowSideBySide:true (with an explicit 'as' alias) on this "
                            + "import to tolerate this, or point both at the same file/version");
                }
                if (!direct.hasAlias()) {
                    throw ModelSourceResolver.error(modelFile, direct.path(), "allowSideBySide requires an "
                            + "explicit 'as' alias so this direct import stays distinguishable from the pack of "
                            + "the same id resolved elsewhere in the graph");
                }
                // A genuinely separate node: discover() is graph-key-agnostic (nothing inside it
                // re-derives its key from packNode's own "pack" field), so the alias can stand in
                // as the key with no further changes -- it can never collide with a REAL packId key
                // since dependency edges (packs[].pack) are always real ids, never aliases.
                discover(direct.qualifier(), direct.packNode(), direct.packFile(), 1, List.of("app", direct.qualifier()));
                qualifierById.put(direct.qualifier(), direct.qualifier());
                state.warnings.add(sideBySideWarning(modelFile, direct, existingFile));
                continue;
            }
            discover(direct.realPackId(), direct.packNode(), direct.packFile(), 1, List.of("app", direct.realPackId()));
            // D6: a direct app import's qualifier always wins, whether this pack was already
            // discovered transitively (via an earlier direct import's own dependency graph) or not.
            qualifierById.put(direct.realPackId(), direct.qualifier());
        }

        detectPackCycle(modelFile);
        selectVersions(modelFile);
        if (enforceLock) {
            checkLock(modelFile);
            applyMigrationChains(modelFile);
        }

        for (String packId : topologicalOrder()) {
            String qualifier = qualifierById.computeIfAbsent(packId, id -> id);
            ObjectNode packNode = packNodeById.get(packId);
            Path packFile = packFileById.get(packId);
            if (rewriteRoleBindings) {
                // PACK-9: expand any role('logicalName') token this pack's own JSON carries into the
                // app's bound concrete role name BEFORE the merge below copies its content into
                // `resolved` -- downstream (JsonModelParser onward) never sees the token, only the
                // literal it expands to (see PackRoleBindingRewriter's own doc).
                packNode = PackRoleBindingRewriter.rewrite(
                        packId, pathByPackId.getOrDefault(packId, List.of(packId)), packNode, provides, packFile);
            }
            Map<String, Map<String, String>> rewriteMaps = ModelSourceResolver.buildRewriteMaps(qualifier, packNode);
            ModelSourceResolver.mergePackConcepts(qualifier, packNode, resolved, packFile, rewriteMaps);
            ModelSourceResolver.mergePackNonConceptArrays(qualifier, packNode, resolved, packFile, rewriteMaps);
            ModelSourceResolver.recordPhysicalQualifiers(qualifier, packNode, packFile, state);
            // PACK-2 (ledger; PACK-ROADMAP.md card PK-1 steps 5-7): records which pack (id/version/
            // digest/sealedness) contributed every member just merged above, so JsonModelParser can
            // attach an OriginAst to each AST node. The digest reuses digestFor's existing local-vs-
            // remote branching (see its own doc) -- the exact same value toLockEntries() would write
            // to npdev.lock for this packId, never a second, independently-computed digest.
            ModelSourceResolver.recordOrigin(
                    qualifier, packNode, digestFor(packFile, fromByPackId.getOrDefault(packId, "")), state);
            // P4.1: this pack/context's own private/extensionPoints declarations, keyed by the same
            // qualifier -- resolveUnqualifiedReferences's GLOBAL pass (run by the caller, after every
            // pack/context in this model is merged) is the sole reader.
            ModelSourceResolver.recordVisibility(qualifier, packNode, state);
        }

        if (enforceLock) {
            checkSpecializationPinning(modelFile, resolved);
        }
    }

    /**
     * P3.4 (NPDEV_PATH_A_REALIGNMENT_PLAN.md Decision D3): a specialization whose resolved base
     * concept is pack-contributed stays PINNED by default to the pack version this app was last
     * successfully generated against ({@code npdev.lock}'s {@code migratedVersion} -- the exact
     * same field {@link #applyMigrationChains} already reads, never a second versioning mechanism).
     * The moment the pack's own declared {@code version} has moved since then, generation refuses
     * unless the specializing concept opts in with {@code "specializesFloat": true}.
     *
     * <p>Deliberately runs here (JSON-node layer, same as {@link #checkLock}/{@link
     * #applyMigrationChains}) rather than in {@code ModelResolver}: {@link
     * ModelSourceResolver.ResolutionState#originByQualifiedMemberName} -- populated by the {@code
     * recordOrigin} calls in the loop just above -- is the one place that already knows which pack
     * (if any) contributed a given qualified concept name, so no second lookup mechanism is needed
     * and the check runs before the (potentially expensive) full AST resolution.
     *
     * <p>Never called for {@code resolveForCli} (mirrors {@link #checkLock}/{@link
     * #applyMigrationChains}'s own {@code enforceLock}-only guard): a {@code pack add/update/why}
     * invocation's merge output is never consumed by its callers, so there is no reason to risk a
     * pinning refusal aborting it.
     */
    private void checkSpecializationPinning(Path modelFile, ObjectNode resolved) throws IOException {
        JsonNode conceptsNode = resolved.get("concepts");
        if (conceptsNode == null || !conceptsNode.isArray()) {
            return;
        }
        PackLockFile existingLock = PackLockFile.exists(rootDirectory) ? PackLockFile.read(rootDirectory) : null;
        Map<String, ModelSourceResolver.PackOrigin> conceptOrigins =
                state.originByQualifiedMemberName.getOrDefault("concepts", Map.of());

        for (JsonNode conceptNode : conceptsNode) {
            if (!conceptNode.isObject()) {
                continue;
            }
            ObjectNode concept = (ObjectNode) conceptNode;
            String specializesName = ModelSourceResolver.textOrBlank(concept.get("specializes"));
            if (specializesName.isBlank()) {
                continue;
            }
            boolean floats = concept.has("specializesFloat") && concept.get("specializesFloat").asBoolean(false);
            if (floats) {
                continue;
            }
            ModelSourceResolver.PackOrigin baseOrigin = conceptOrigins.get(specializesName);
            if (baseOrigin == null) {
                // Base isn't pack-contributed (an app's own root concept), or unresolved -- the
                // latter is already refused by ModelResolver's own BASE_NOT_FOUND check.
                continue;
            }
            String packId = baseOrigin.packId();
            ObjectNode packNode = packNodeById.get(packId);
            if (packNode == null) {
                continue;
            }
            String currentVersion = ModelSourceResolver.textOrBlank(packNode.get("version"));
            String migratedVersion = existingLock != null && existingLock.packs().containsKey(packId)
                    ? existingLock.packs().get(packId).migratedVersion()
                    : "";
            if (migratedVersion.isBlank() || migratedVersion.equals(currentVersion)) {
                // Never generated before (first-ever generate has nothing to drift from), or the
                // pack hasn't moved since the last successful generate -- nothing to refuse.
                continue;
            }
            String conceptName = ModelSourceResolver.textOrBlank(concept.get("name"));
            throw ModelSourceResolver.error(modelFile, "/concepts", "PARENT_VERSION_DRIFT: Concept '" + conceptName
                    + "' specializes '" + specializesName + "' from pack '" + packId + "', which has moved from "
                    + migratedVersion + " to " + currentVersion + " since this app was last generated -- "
                    + "specializations are pinned by default (Decision D3). Declare \"specializesFloat\": true on '"
                    + conceptName + "' to adopt the pack's new parent shape, or review the change and run "
                    + "'npdev generate' again once confirmed (the next successful generate re-pins to "
                    + currentVersion + ").");
        }
    }

    private ObjectNode loadAndResolvePack(Path packFile, int depth) throws IOException {
        ObjectNode rawPackNode = ModelSourceResolver.loadPackJson(packFile, state);
        String packDslVersion = ModelSourceResolver.textOrBlank(rawPackNode.get("dslVersion"));
        if (!rootDslVersion.isBlank() && !rootDslVersion.equals(packDslVersion)) {
            throw ModelSourceResolver.error(packFile, "/dslVersion", "Pack DSL version mismatch: root model uses "
                    + rootDslVersion + " but pack at " + packFile + " uses " + packDslVersion
                    + " -- checked transitively, not just for direct imports");
        }
        return resolver.resolvePackRoot(rawPackNode, packFile, state, depth, new ArrayDeque<>());
    }

    /**
     * PK-5 steps 1+2+4: resolves a DIRECT import's {@code from} coordinate to a local file WITHOUT
     * ever touching the network on the generate/validate path -- this is the whole two-phase
     * design ("Distribution", {@code PACK-ROADMAP.md} card PK-5 step 2).
     *
     * <p>When {@link #networkPolicy} is {@link NetworkPolicy#ALLOWED} (the CLI's {@code pack add}/
     * {@code update} only), actually fetches via {@link RemotePackFetcher} into the shared {@link
     * PackCache} and returns the freshly cached, digest-verified {@code pack.json}.
     *
     * <p>When DENIED (every other caller, including every real {@code npdev generate}/{@code
     * validate}), never calls {@link RemotePackFetcher} at all -- instead looks up {@code
     * npdev.lock} for an entry whose OWN recorded {@link PackLockFile.LockedPack#from} string
     * exactly matches this coordinate. (The packId isn't known yet at this point -- it lives
     * inside the very file this method is trying to locate -- so the coordinate string itself,
     * not the packId, has to be the lookup key.) Reads the match through {@link PackCache#read},
     * which re-verifies the cached bytes' digest on every call: a hard refusal, never a fetch, if
     * the lock has no matching entry or the cache entry is missing/corrupt.
     */
    private Path resolveRemotePackFile(String fromCoordinate, String path, Path modelFile) throws IOException {
        PackCoordinate coordinate;
        try {
            coordinate = PackCoordinate.parse(fromCoordinate);
        } catch (IllegalArgumentException malformed) {
            throw ModelSourceResolver.error(modelFile, path + "/from", malformed.getMessage());
        }

        PackCache cache = PackCache.atDefaultRoot();
        if (networkPolicy.isAllowed()) {
            RemotePackFetcher.FetchResult fetched = RemotePackFetcher.fetch(coordinate, networkPolicy, cache);
            ModelSourceResolver.recordRemotePack(fetched.packJson(), fromCoordinate, state);
            return fetched.packJson();
        }

        if (!PackLockFile.exists(rootDirectory)) {
            throw ModelSourceResolver.error(modelFile, path + "/from", "pack 'from: " + fromCoordinate
                    + "' has no " + PackLockFile.FILE_NAME + " entry (no lock file exists at all) -- run "
                    + "'npdev pack add' first; npdev generate never touches the network");
        }
        PackLockFile lock = PackLockFile.read(rootDirectory);
        for (Map.Entry<String, PackLockFile.LockedPack> entry : lock.packs().entrySet()) {
            PackLockFile.LockedPack locked = entry.getValue();
            if (fromCoordinate.equals(locked.from())) {
                String digest = locked.digest();
                String digestHex = digest.startsWith("sha256:") ? digest.substring("sha256:".length()) : digest;
                Path cached = cache.readOrSeedFromMirrors(digestHex, entry.getKey(), PackCache.configuredMirrors());
                ModelSourceResolver.recordRemotePack(cached, fromCoordinate, state);
                return cached;
            }
        }
        throw ModelSourceResolver.error(modelFile, path + "/from", "pack 'from: " + fromCoordinate
                + "' is not in " + PackLockFile.FILE_NAME + " -- run 'npdev pack add' first; npdev generate "
                + "never touches the network");
    }

    /** True when the model's own packs[] directly imports {@code packId} (not side by side) and that copy satisfies the
     *  dependent's version constraint (blank = any). */
    private boolean siblingSatisfies(String packId, String constraintText) {
        DirectImport sibling = directImportByRealId.get(packId);
        if (sibling == null) {
            return false;
        }
        if (constraintText.isBlank()) {
            return true;
        }
        try {
            return PackVersionConstraint.parse(constraintText)
                    .satisfies(PackVersion.parse(ModelSourceResolver.textOrBlank(sibling.packNode().get("version"))));
        } catch (IllegalArgumentException malformed) {
            return false; // the caller's own parse of this constraint reports it, by name
        }
    }

    /**
     * Default file-discovery convention for a transitive dependency (PK-3: "still local files
     * only", no registry yet): {@code <rootDirectory>/packs/<packId>/pack.json}. Safe to build
     * directly (no root-containment check needed the way {@code resolvePackPath} does for an
     * authored {@code $ref} string) because {@code packId} is already regex-validated
     * ({@code ^[a-z][a-z0-9_-]*$}, both by {@code pack.schema.json}'s own {@code packs[].pack}
     * pattern and by the dependency pack's own {@code pack} field) -- it cannot contain {@code /}
     * or {@code ..} path-traversal segments.
     */
    private Path defaultPackFile(String packId) {
        return rootDirectory.resolve("packs").resolve(packId).resolve("pack.json");
    }

    private void discover(String packId, ObjectNode packNode, Path packFile, int depth, List<String> pathToThisPack) throws IOException {
        if (packNodeById.containsKey(packId)) {
            return; // already discovered via another path -- a diamond, not a cycle by itself
        }
        if (depth > MAX_PACK_DEPTH) {
            throw ModelSourceResolver.error(packFile, "/packs", "Pack dependency graph exceeds the maximum depth ("
                    + MAX_PACK_DEPTH + ") at pack '" + packId + "' -- this is a denial-of-service guard, not a real "
                    + "limitation; flatten the dependency chain if you hit it legitimately");
        }
        packNodeById.put(packId, packNode);
        packFileById.put(packId, packFile);
        pathByPackId.put(packId, pathToThisPack);
        if (packNodeById.size() > MAX_RESOLVED_PACKS) {
            throw ModelSourceResolver.error(packFile, "/packs", "Pack dependency graph resolves more than "
                    + MAX_RESOLVED_PACKS + " distinct packs -- this is a denial-of-service guard, not a real limitation");
        }
        JsonNode requires = packNode.get("requires");
        if (requires != null && requires.isObject() && !requires.isEmpty()) {
            packRequirements.add(new ModelSourceResolver.PackRequirementEntry(packId, pathToThisPack, requires));
        }

        Set<String> children = new LinkedHashSet<>();
        JsonNode packsNode = packNode.get("packs");
        if (packsNode != null && packsNode.isArray()) {
            for (JsonNode dependency : packsNode) {
                if (dependency == null || !dependency.isObject()) {
                    continue; // schema already enforces shape; defensive only
                }
                String childPackId = ModelSourceResolver.textOrBlank(dependency.get("pack"));
                String constraintText = ModelSourceResolver.textOrBlank(dependency.get("version"));
                if (childPackId.isBlank()) {
                    continue;
                }
                children.add(childPackId);
                if (!constraintText.isBlank()) {
                    PackVersionConstraint constraint;
                    try {
                        constraint = PackVersionConstraint.parse(constraintText);
                    } catch (IllegalArgumentException malformed) {
                        throw ModelSourceResolver.error(packFile, "/packs", malformed.getMessage());
                    }
                    requirementsByPackId.computeIfAbsent(childPackId, id -> new ArrayList<>())
                            .add(new MinimalVersionSelector.Requirement(packId, pathToThisPack, constraint));
                }
                if (!packNodeById.containsKey(childPackId)) {
                    // PACK-8: a transitive dependency may now declare its own `from` (remote
                    // coordinate) or `$ref` (explicit local file), mirroring the app-level packRef
                    // pattern. When neither is present the pre-PACK-8 convention applies unchanged.
                    JsonNode childFromNode = dependency.get("from");
                    JsonNode childRefNode = dependency.get("$ref");
                    boolean hasChildFrom = childFromNode != null && childFromNode.isTextual() && !childFromNode.asText("").isBlank();
                    boolean hasChildRef = childRefNode != null && childRefNode.isTextual() && !childRefNode.asText("").isBlank();
                    if (hasChildFrom && hasChildRef) {
                        throw ModelSourceResolver.error(packFile, "/packs",
                                "Transitive pack '" + childPackId + "' declares both 'from' and '$ref' -- exactly one is allowed");
                    }
                    Path childFile;
                    String childFromCoordinate = "";
                    ObjectNode childNode = null;
                    if (hasChildFrom) {
                        childFromCoordinate = childFromNode.asText().trim();
                        String depPath = "/packs/" + childPackId + "/from";
                        childFile = resolveRemotePackFile(childFromCoordinate, depPath, packFile);
                    } else if (hasChildRef) {
                        childFile = ModelSourceResolver.resolvePackPath(childRefNode.asText(), packFile, rootDirectory);
                    } else if (siblingSatisfies(childPackId, constraintText)) {
                        // The model's own packs[] already imports this dependency at a version the dependent accepts: use
                        // THAT file, wherever it sits in the array. Without this a bare dependency resolved from the other
                        // direct imports only when they were listed BEFORE the pack that needs it, and otherwise fell
                        // through to packs/<id>/pack.json beside the model (c5-glm-1: 2 of 32 first drafts listed contacts,
                        // products, sales with sales first). A sibling at a version the dependent REFUSES is not bound here:
                        // the old path then reports the collision with its allowSideBySide remedy.
                        DirectImport sibling = directImportByRealId.get(childPackId);
                        childFile = sibling.packFile();
                        childFromCoordinate = sibling.from();
                        childNode = sibling.packNode();
                    } else {
                        childFile = defaultPackFile(childPackId);
                    }
                    if (childNode == null) {
                        childNode = loadAndResolvePack(childFile, depth + 1);
                    }
                    if (!childFromCoordinate.isEmpty()) {
                        fromByPackId.put(childPackId, childFromCoordinate);
                    }
                    List<String> childPath = new ArrayList<>(pathToThisPack);
                    childPath.add(childPackId);
                    discover(childPackId, childNode, childFile, depth + 1, childPath);
                }
            }
        }
        dependencyGraph.put(packId, children);
    }

    /** PK-3 MVS: for every packId at least one pack in the graph placed a constraint on, verify the
     *  one locally-available copy satisfies every such constraint (or refuse, naming every
     *  contributor). packIds reached only as someone's direct app import (no transitive
     *  requirement ever named them) have no requirements to check -- trivially fine. */
    private void selectVersions(Path modelFile) throws IOException {
        for (Map.Entry<String, List<MinimalVersionSelector.Requirement>> entry : requirementsByPackId.entrySet()) {
            String packId = entry.getKey();
            ObjectNode packNode = packNodeById.get(packId);
            if (packNode == null) {
                continue; // depth/fan-out cap already refused before this pack was ever recorded
            }
            PackVersion localVersion = PackVersion.parse(ModelSourceResolver.textOrBlank(packNode.get("version")));
            MinimalVersionSelector.Result result = MinimalVersionSelector.select(packId, entry.getValue(), localVersion);
            if (result instanceof MinimalVersionSelector.Refused refused) {
                throw ModelSourceResolver.error(modelFile, "/packs", refused.message());
            }
        }
    }

    private static ValidationDiagnostic sideBySideWarning(Path modelFile, DirectImport direct, Path existingFile) {
        return ModelSourceResolver.diagnostic(
                ValidationSeverity.WARNING,
                "PACK_SIDE_BY_SIDE_MAJOR_VERSIONS",
                "Pack '" + direct.realPackId() + "' resolves to two different files side by side: the direct "
                        + "import at " + direct.packFile() + " (aliased '" + direct.qualifier() + "') and "
                        + existingFile + " (resolved elsewhere in the graph, physical identity unaffected by the "
                        + "alias) -- confirm this is intentional.",
                modelFile,
                direct.path()
        );
    }

    /**
     * PK-3: "generation reads the lock, not the constraints". Only enforced when the resolved
     * graph actually has a transitive dependency (at least one pack declares its own {@code
     * packs[]}) -- every existing pack/app in this repo today has none, so this is a no-op for
     * all of them, matching the card's own "still local files only" v1 scope. When enforced: the
     * live discovery/MVS pass above (never the lock) is what actually picks versions and merges
     * content -- this method ONLY compares that live result against what's committed, refusing on
     * any drift rather than silently accepting a stale lock.
     */
    private void checkLock(Path modelFile) throws IOException {
        boolean anyTransitiveDependency = packNodeById.values().stream()
                .anyMatch(node -> node.get("packs") != null && node.get("packs").isArray() && !node.get("packs").isEmpty());
        // PK-5: a from-based direct import ALREADY required (inside resolveRemotePackFile, above,
        // called from run()'s per-packRef loop, well before this method) that npdev.lock exist and
        // contain a matching entry -- so by the time this runs, the lock is known to exist. This
        // extra pass adds defense-in-depth (the packId-SET-equality check below, resolvedVersion
        // drift) that resolveRemotePackFile's own narrower per-coordinate check doesn't cover.
        if (!anyTransitiveDependency && !anyRemoteDirectImport) {
            return;
        }
        if (!PackLockFile.exists(rootDirectory)) {
            throw ModelSourceResolver.error(modelFile, "/packs", "this model's pack graph has transitive "
                    + "dependencies but no " + PackLockFile.FILE_NAME + " exists -- run 'npdev pack add' or "
                    + "'npdev pack update'");
        }
        PackLockFile lock = PackLockFile.read(rootDirectory);
        if (!lock.packs().keySet().equals(packNodeById.keySet())) {
            throw ModelSourceResolver.error(modelFile, "/packs", PackLockFile.FILE_NAME + " is stale: its resolved "
                    + "pack set (" + lock.packs().keySet() + ") does not match the live graph ("
                    + packNodeById.keySet() + ") -- run 'npdev pack update'");
        }
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, PackLockFile.LockedPack> entry : lock.packs().entrySet()) {
            String packId = entry.getKey();
            PackLockFile.LockedPack locked = entry.getValue();
            ObjectNode packNode = packNodeById.get(packId);
            Path packFile = packFileById.get(packId);
            String liveVersion = ModelSourceResolver.textOrBlank(packNode.get("version"));
            String from = fromByPackId.getOrDefault(packId, "");
            String liveSourcePath;
            String liveDigest;
            try {
                liveSourcePath = sourcePathFor(packFile, from);
                liveDigest = digestFor(packFile, from);
            } catch (IOException unreadable) {
                stale.add(packId + " (its locked sourcePath " + locked.sourcePath() + " could not be read: "
                        + unreadable.getMessage() + ")");
                continue;
            }
            if (!locked.resolvedVersion().equals(liveVersion)
                    || !locked.sourcePath().equals(liveSourcePath)
                    || !locked.digest().equals(liveDigest)) {
                stale.add(packId + " (locked " + locked.resolvedVersion() + " @ " + locked.sourcePath()
                        + ", live " + liveVersion + " @ " + liveSourcePath + ")");
            }
        }
        if (!stale.isEmpty()) {
            throw ModelSourceResolver.error(modelFile, "/packs", PackLockFile.FILE_NAME + " is stale for: "
                    + String.join("; ", stale) + " -- run 'npdev pack update'");
        }
    }

    /**
     * PK-4 Stage D: for every resolved pack that declares a non-empty {@code migrations} chain,
     * composes whatever hops separate its last-generated version ({@code npdev.lock}'s
     * {@code migratedVersion}, or the pack's own current version if never generated before -- an
     * empty, correct no-op range) from its current version, and replaces {@link #packNodeById}'s
     * entry with a copy carrying the synthesized {@code renamedFrom} markers -- BEFORE the merge
     * loop in {@link #run} reads it. A pack with no migration chain at all (every pack in this repo
     * today) is completely untouched: {@code chain.hops()} is empty and this method skips it
     * entirely, matching PK-3's own "no packs[] = untouched" no-op regression discipline.
     *
     * <p>Only ever called with {@code enforceLock=true} (the real generate path) -- {@code
     * resolveForCli}'s own merge output is never consumed by its callers, so there is no reason to
     * risk a migration-chain refusal aborting a {@code pack add/update/why} invocation that never
     * needed the merged model in the first place.
     */
    private void applyMigrationChains(Path modelFile) throws IOException {
        PackLockFile existingLock = PackLockFile.exists(rootDirectory) ? PackLockFile.read(rootDirectory) : null;
        Map<String, PackLockFile.LockedPack> freshEntries = null;

        for (String packId : packNodeById.keySet()) {
            ObjectNode packNode = packNodeById.get(packId);
            PackMigrationChain chain = PackMigrationChain.parse(packNode.get("migrations"));
            if (chain.hops().isEmpty()) {
                continue;
            }

            PackVersion toVersion;
            try {
                toVersion = PackVersion.parse(ModelSourceResolver.textOrBlank(packNode.get("version")));
            } catch (IllegalArgumentException malformed) {
                throw ModelSourceResolver.error(modelFile, "/packs", "Pack '" + packId + "': " + malformed.getMessage());
            }
            String migratedVersionRaw = existingLock != null && existingLock.packs().containsKey(packId)
                    ? existingLock.packs().get(packId).migratedVersion()
                    : "";
            // Untracked (never generated before, or generated back when this pack had no migrations
            // key yet) does NOT mean "already current" -- that would silently skip replaying real
            // history for a pre-existing database sitting at the pack's original version, the exact
            // failure this card exists to prevent. The only version an untracked database could
            // possibly be at is the pack's own provably-first-ever version.
            //
            // REG-151: prefer the pack's own firstPublishedVersion anchor (pinned/immutable once
            // written by PackPublishGate.withFirstPublishedVersionAnchor) over
            // PackMigrationChain.earliestFromVersion() -- the latter is only correct while the
            // chain's OWN earliest hop is still present; a hand-edit that truncates/removes it (
            // bypassing the publish gate) would make earliestFromVersion() silently report a LATER,
            // wrong origin, and composition would under-compose without ever detecting the gap. The
            // anchor is independent of the chain's current content, so composing from it still finds
            // the (now-missing) earliest hop absent and correctly refuses via the same
            // PackMigrationComposer.compose refusal path the tracked case already relies on. Falls
            // back to earliestFromVersion() only for a pack published before this field existed and
            // not yet re-published since.
            String firstPublishedRaw = ModelSourceResolver.textOrBlank(packNode.get("firstPublishedVersion"));
            PackVersion fromVersion;
            if (!migratedVersionRaw.isBlank()) {
                fromVersion = PackVersion.parse(migratedVersionRaw);
            } else if (!firstPublishedRaw.isBlank()) {
                fromVersion = PackVersion.parse(firstPublishedRaw);
            } else {
                fromVersion = chain.earliestFromVersion();
            }

            PackMigrationComposer.Result result = PackMigrationComposer.compose(packId, chain, fromVersion, toVersion);
            if (result instanceof PackMigrationComposer.Refused refused) {
                throw ModelSourceResolver.error(modelFile, "/packs", refused.message());
            }
            PackMigrationComposer.ComposedRenames composed = ((PackMigrationComposer.Composed) result).renames();
            // PK-2 bakes a pack's own major version into every one of its concepts' physical table
            // names (recordPhysicalQualifiers, below) -- and since a rename is BREAKING (Stage A) and
            // BREAKING requires at least a major bump (Stage B), every rename-bearing hop ALSO crosses
            // a major-version boundary, which by itself changes the physical table name regardless of
            // whether any field/concept was renamed. A field-level renamedFrom alone is invisible to
            // the schema engine when the TABLE it lives on looks like an entirely different table.
            String oldPhysicalQualifier = fromVersion.major() != toVersion.major()
                    ? packId + "_v" + fromVersion.major()
                    : "";
            if (!composed.isEmpty() || !oldPhysicalQualifier.isBlank()) {
                packNodeById.put(packId,
                        PackMigrationChainSynthesizer.applyComposedRenames(packNode, composed, oldPhysicalQualifier));
            }

            // Kept current regardless of whether this run's composed range was empty -- a pack with
            // a chain but nothing new to replay (e.g. a same-version regenerate) still needs its
            // lock entry present so GeneratorMain's post-generate write has something to update.
            if (freshEntries == null) {
                freshEntries = toLockEntries();
            }
            state.migrationTrackedPacks.put(packId, freshEntries.get(packId));
        }
    }

    private void detectPackCycle(Path modelFile) throws IOException {
        Set<String> visited = new LinkedHashSet<>();
        Set<String> onStack = new LinkedHashSet<>();
        ArrayDeque<String> pathStack = new ArrayDeque<>();
        for (String start : dependencyGraph.keySet()) {
            if (!visited.contains(start)) {
                ModelSourceResolver.detectCycleFrom(start, dependencyGraph, visited, onStack, pathStack, cyclePath ->
                        ModelSourceResolver.error(modelFile, "/packs", "Pack dependency cycle detected: "
                                + String.join(" -> ", cyclePath)
                                + " -- a pack cannot (transitively) depend on itself"));
            }
        }
    }

    /** Dependency-first (children before their dependents) -- classic post-order DFS. The graph is
     *  already proven acyclic by {@link #detectPackCycle} before this ever runs. */
    private List<String> topologicalOrder() {
        List<String> order = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        for (String packId : packNodeById.keySet()) {
            topoVisit(packId, visited, order);
        }
        return order;
    }

    private void topoVisit(String packId, Set<String> visited, List<String> order) {
        if (!visited.add(packId)) {
            return;
        }
        for (String child : dependencyGraph.getOrDefault(packId, Set.of())) {
            topoVisit(child, visited, order);
        }
        order.add(packId);
    }
}
