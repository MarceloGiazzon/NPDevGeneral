package com.npdev.validator.portable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.cli.ModelValidatorMain;
import com.npdev.dsl.v1.pack.NetworkPolicy;
import com.npdev.dsl.v1.pack.PackLockFile;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.resolution.ModelResolver;
import com.npdev.dsl.v1.xref.ReferenceIndex;
import com.npdev.dsl.v1.xref.SemanticGraphJson;
import org.teavm.jso.JSExport;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

/**
 * What the generated JavaScript exports. {@code host.js} drives it: hand over files, run, and answer the paths it still
 * needs until the report comes out. The report is the one {@link ModelValidatorMain} writes.
 */
public final class PortableValidator {
    private static final HostFiles FILES = new HostFiles();

    private PortableValidator() {
    }

    public static void main(String[] args) {
        // The converter needs a main class; everything happens through the exports below.
    }

    @JSExport
    public static void clear() {
        FILES.clear();
    }

    @JSExport
    public static void putText(String path, String text, String realPath) {
        FILES.put(path, text.getBytes(StandardCharsets.UTF_8), null, realPath);
    }

    @JSExport
    public static void putBytes(String path, String base64, String realPath) {
        FILES.put(path, Base64.getDecoder().decode(base64), null, realPath);
    }

    /** Child names one per line; no file system allows a line break and a slash both, and pack files never hold one. */
    @JSExport
    public static void putDirectory(String path, String childNames, String realPath) {
        FILES.put(path, null, childNames.isEmpty() ? new String[0] : childNames.split("\n"), realPath);
    }

    @JSExport
    public static void putMissing(String path) {
        FILES.put(path, null, null, path);
    }

    @JSExport
    public static void setProperty(String name, String value) {
        System.setProperty(name, value);
    }

    /** {@code {"needs": path}} or {@code {"report": {...}}}. */
    @JSExport
    public static String run(String modelPath) {
        VirtualFileSystemProvider.setInstance(FILES);
        ObjectNode answer = new ObjectMapper().createObjectNode();
        try {
            answer.set("report", ModelValidatorMain.validate(Path.of(modelPath)));
        } catch (HostFiles.Needed needed) {
            answer.put("needs", needed.path);
        }
        return answer.toString();
    }

    /**
     * What points at what in the model: {@code {"needs": path}}, {@code {"graph": {...}}} or {@code {"problem": text}}. The graph
     * is the {@code npdev/semantic-graph.json} the generator writes into an app (its SemanticGraphEmitter).
     */
    @JSExport
    public static String graph(String modelPath) {
        VirtualFileSystemProvider.setInstance(FILES);
        ObjectNode answer = new ObjectMapper().createObjectNode();
        try {
            ModelAst model = new ModelResolver().resolve(new JsonModelParser().parse(Path.of(modelPath))).modelAst();
            String name = model.getNamespace() == null ? "" : model.getNamespace();
            answer.set("graph", SemanticGraphJson.toJson(name, ReferenceIndex.build(model)));
        } catch (HostFiles.Needed needed) {
            answer.put("needs", needed.path);
        } catch (Exception unreadable) {
            answer.put("problem", String.valueOf(unreadable.getMessage()));
        }
        return answer.toString();
    }

    /** The npdev.lock that `npdev pack update` would write for local packs: {@code {"needs": path}}, {@code {"lock": text}} or {@code {"problem": text}}. */
    @JSExport
    public static String lock(String modelPath) {
        VirtualFileSystemProvider.setInstance(FILES);
        ObjectNode answer = new ObjectMapper().createObjectNode();
        try {
            answer.put("lock", PackLockFile.of(new ModelSourceResolver().resolvePackGraphForCli(Path.of(modelPath), NetworkPolicy.DENIED)
                    .lockEntries()).text());
        } catch (HostFiles.Needed needed) {
            answer.put("needs", needed.path);
        } catch (Exception unreadable) {
            answer.put("problem", String.valueOf(unreadable.getMessage()));
        }
        return answer.toString();
    }

    /** The model with its fragments, modules and packs put in: {@code {"needs": path}}, {@code {"model": {...}}} or {@code {"problem": text}}. */
    @JSExport
    public static String compose(String modelPath) {
        VirtualFileSystemProvider.setInstance(FILES);
        ObjectNode answer = new ObjectMapper().createObjectNode();
        try {
            answer.set("model", new ModelSourceResolver().resolve(Path.of(modelPath)).resolvedRoot());
        } catch (HostFiles.Needed needed) {
            answer.put("needs", needed.path);
        } catch (Exception unreadable) {
            answer.put("problem", String.valueOf(unreadable.getMessage()));
        }
        return answer.toString();
    }
}
