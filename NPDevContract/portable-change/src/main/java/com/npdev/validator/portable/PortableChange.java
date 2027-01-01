package com.npdev.validator.portable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.cli.ModelXrefMain;
import com.npdev.dsl.v1.cli.PackDiffMain;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.generator.authoring.AuthoringDiffGateMain;
import com.npdev.generator.schemaevolution.ModelChangeClassifierMain;
import org.teavm.jso.JSExport;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.file.Path;

/**
 * What the generated JavaScript exports about a change. Each question runs the CLI's own Java entry point on the files that
 * {@code host.js} hands over, and returns what it prints: {@code {"needs": path}}, {@code {"report": {...}}} or
 * {@code {"problem": text}}.
 */
public final class PortableChange {
    private static final String NO_PACK_CACHE = "/no-pack-cache";
    private static String packCache = NO_PACK_CACHE;
    private static boolean filesInstalled;

    private interface Entry {
        void run() throws Exception;
    }

    private PortableChange() {
    }

    /**
     * The files of this run only: no pack cache of the machine and no mirrors, as the validator's host does.
     *
     * <p>The sides of a change are put in the validator's own file system, because the converted Java has only one: TeaVM keeps
     * the first one it is given, and in the one-file build the validator and these tools share the Java. The validator installs
     * it when it is asked something, so it is asked once about a file that is not there.
     */
    private static void open() {
        if (!filesInstalled) {
            PortableValidator.graph("/nothing-here/model.json");
            filesInstalled = true;
        }
        System.setProperty("npdev.pack.cache.root", packCache);
        System.setProperty("npdev.pack.mirrors", "");
    }

    public static void main(String[] args) {
        // The converter needs a main class; everything happens through the exports below.
    }

    @JSExport
    public static void clearSides() {
        PortableValidator.clear();
        packCache = NO_PACK_CACHE;
    }

    /** Where the files of packs that came with the sides are (.npdev-packs/, as the online service fills it). */
    @JSExport
    public static void usePackCache(String folder) {
        packCache = folder;
    }

    @JSExport
    public static void putSideText(String path, String text) {
        PortableValidator.putText(path, text, path);
    }

    /** Child names one per line. */
    @JSExport
    public static void putSideDirectory(String path, String childNames) {
        PortableValidator.putDirectory(path, childNames, path);
    }

    @JSExport
    public static void putSideMissing(String path) {
        PortableValidator.putMissing(path);
    }

    /** {@code npdev migration diff}; an empty baseline is a fresh install. */
    @JSExport
    public static String migrationDiff(String baseline, String current) {
        return ask(() -> ModelChangeClassifierMain.main(baseline.isEmpty()
                ? new String[] {"--current", current}
                : new String[] {"--current", current, "--baseline", baseline}));
    }

    /** {@code npdev author diff-gate}; an empty manifest path means no manifest, which the gate reports itself. */
    @JSExport
    public static String authorDiffGate(String previous, String submitted, String manifest) {
        return ask(() -> AuthoringDiffGateMain.main(manifest.isEmpty()
                ? new String[] {"--previous", previous, "--submitted", submitted}
                : new String[] {"--previous", previous, "--submitted", submitted, "--manifest", manifest}));
    }

    /** The reference index {@code npdev impact} reads its "who uses this" from. */
    @JSExport
    public static String xref(String model) {
        return ask(() -> ModelXrefMain.main(new String[] {model}));
    }

    /** {@code npdev pack diff}. */
    @JSExport
    public static String packDiff(String oldPack, String newPack) {
        return ask(() -> PackDiffMain.main(new String[] {oldPack, newPack}));
    }

    /** The names of the model's concepts once its other files are put in: {@code {"report": {"concepts": [...]}}}. */
    @JSExport
    public static String conceptNames(String model) {
        open();
        ObjectNode answer = new ObjectMapper().createObjectNode();
        try {
            ObjectNode report = answer.putObject("report");
            ArrayNode names = report.putArray("concepts");
            for (JsonNode concept : new ModelSourceResolver().resolve(Path.of(model)).resolvedRoot().path("concepts")) {
                if (concept.path("name").isTextual()) {
                    names.add(concept.path("name").asText());
                }
            }
        } catch (HostFiles.Needed needed) {
            answer.removeAll();
            answer.put("needs", needed.path);
        } catch (Exception unreadable) {
            answer.removeAll();
            answer.put("problem", String.valueOf(unreadable.getMessage()));
        }
        return answer.toString();
    }

    private static String ask(Entry entry) {
        open();
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode answer = mapper.createObjectNode();
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        ByteArrayOutputStream complained = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(printed, true, "UTF-8"));
            System.setErr(new PrintStream(complained, true, "UTF-8"));
            try {
                entry.run();
            } catch (Exit.Signal ended) {
                // The report, when there is one, is already printed.
            } finally {
                System.setOut(out);
                System.setErr(err);
            }
            String said = printed.toString("UTF-8");
            int start = said.indexOf('{');
            if (start < 0) {
                answer.put("problem", complained.toString("UTF-8").strip());
            } else {
                answer.set("report", mapper.readTree(said.substring(start, said.lastIndexOf('}') + 1)));
            }
        } catch (HostFiles.Needed needed) {
            answer.put("needs", needed.path);
        } catch (UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        } catch (Exception unreadable) {
            answer.put("problem", String.valueOf(unreadable.getMessage()));
        }
        return answer.toString();
    }
}
