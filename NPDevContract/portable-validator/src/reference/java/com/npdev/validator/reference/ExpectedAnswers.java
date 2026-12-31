package com.npdev.validator.reference;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.cli.ModelValidatorMain;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.resolution.ModelResolver;
import com.npdev.dsl.v1.xref.ReferenceIndex;
import com.npdev.dsl.v1.xref.SemanticGraphJson;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Asks the real Java validator about every parity model and writes one JSON line per answer:
 * {@code {"id", "model": path, "cache": path or null, "expected": report, "graph": what points at what, "composed": the
 * model with its other files put in}}; the last two are null for a model that cannot be read, and are not asked about the damaged copies.
 *
 * <p>Arguments: output file, work folder, broken copies per model, then the sources -- a folder of recorded models
 * (one subfolder with a {@code model.txt} for each) or a folder searched for {@code model.json}.
 */
public final class ExpectedAnswers {
    // Escaped, because a finding may quote half of an emoji, and half an emoji cannot be written as UTF-8.
    private static final ObjectMapper JSON = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private static final int LARGEST_TO_BREAK = 400_000;
    private static final String TEARS = "{}[],:\"\\'tfnu0123-+.eE \n\t\u0001\u00e9\ufeff/#";
    private static final List<String> REGULAR_EXPRESSIONS = List.of("^[A-Z]{2}\\d{3}$", "(open", "close)", "[a-z", "a{2", "a{3,1}", "*a",
            "a**", "a++b", "a*+", "(?<name>x)\\k<name>", "(?<1a>x)", "\\k<none>", "(?i)abc", "(?i:abc)", "(?=a)(?!b)(?<=c)(?<!d)", "(?>a|b)",
            "\\p{L}+", "\\p{Lu}", "\\p{IsLatin}", "\\p{Nope}", "\\P{Alpha}", "[a-z&&[^b]]", "[[:alpha:]]", "\\R", "\\h", "\\X", "\\Qa.b\\E",
            "\\x41", "\\u0041", "\\x{1F600}", "\\c", "\\y", "\\", "a|", "|", "", "()", "(?:)", "[]", "[^]", "[]a]", "[z-a]", "\\1", "(a)\\2",
            "^\\+?[0-9 ()-]{8,20}$", "[\\w.+-]+@[\\w-]+\\.[\\w.]+", "\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}", "(?x) a b", "(?z)a", "\\Z\\z\\A\\b\\B\\G");

    private static final String[] REGEX_PARTS = ("a b - 1 {2} {2,} {1,3} {3,1} { } , ? * + ?? *+ ++ | ( ) (?: (?= (?! (?<= (?<! (?> (?<n> (?<m> (?i) (?x) (?-i) "
            + "(?i: (?U) [ ] [^ && - a-z z-a & [ab] [a-z] [^0-9] \\d \\w \\S \\h \\v \\b \\B \\A \\z \\R \\X \\1 \\2 \\k<n> \\Q \\E \\\\ \\ "
            + "\\n \\t \\. \\- \\] \\x41 \\x4 \\x{1F600} \\u0041 \\u00 \\012 \\0 \\cA \\p{L} \\p{Lu} \\pL \\P{IsLatin} \\p{InGreek} \\p{Alpha} \\p{Nope} "
            + "\\p{script=Latn} \\p{L \\b{g} \\b{g \\y . ^ $ # \u00e9 \ud83d\ude00 (ab) (a|b) (a+) = ! < > :").split(" ");

    private ExpectedAnswers() {
    }

    private record Case(String id, Path model, Path cache) {
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ENGLISH);
        Path output = Path.of(args[0]);
        Path work = Path.of(args[1]);
        int copies = Integer.parseInt(args[2]);
        Path noCache = Files.createDirectories(work.resolve("empty-cache"));

        List<Case> cases = regularExpressions(work, 1000 * copies);
        cases.addAll(references(work));
        for (int i = 3; i < args.length; i++) {
            Path source = Path.of(args[i]).toAbsolutePath().normalize();
            cases.addAll(recorded(source));
            try (Stream<Path> walk = Files.walk(source)) {
                walk.filter(p -> p.getFileName().toString().equals("model.json") && !p.toString().contains("files"))
                        .sorted().forEach(p -> cases.add(new Case(source.relativize(p).toString(), p, null)));
            }
        }

        Set<String> seen = new LinkedHashSet<>();
        cases.removeIf(one -> !seen.add(one.model().toString()));
        // The pack cache is a setting of the whole process: models with their own cache go one at a time, the others together.
        List<Case> shared = cases.stream().filter(one -> one.cache() == null).toList();
        List<Case> own = cases.stream().filter(one -> one.cache() != null).toList();
        System.setProperty("npdev.pack.cache.root", noCache.toString());
        List<String> lines = new ArrayList<>(shared.parallelStream().flatMap(one -> answers(one, noCache, work, copies).stream()).toList());
        for (Case one : own) {
            System.setProperty("npdev.pack.cache.root", one.cache().toString());
            lines.addAll(answers(one, one.cache(), work, copies));
        }
        Files.write(output, lines);
        System.out.println(lines.size() + " answers from " + cases.size() + " models");
    }

    private static List<String> answers(Case one, Path cache, Path work, int copies) {
        try {
            List<String> lines = new ArrayList<>();
            lines.add(answer(one.id(), one.model(), cache, true));
            broken(lines, one, cache, work, copies);
            return lines;
        } catch (IOException problem) {
            throw new UncheckedIOException(problem);
        }
    }

    private static List<Case> recorded(Path source) throws IOException {
        List<Case> cases = new ArrayList<>();
        try (Stream<Path> folders = Files.list(source)) {
            for (Path folder : folders.sorted().toList()) {
                Path pointer = folder.resolve("model.txt");
                if (Files.isRegularFile(pointer)) {
                    Path cache = folder.resolve("cache");
                    cases.add(new Case("test-" + folder.getFileName(), folder.resolve(Files.readString(pointer)).normalize(),
                            Files.isDirectory(cache) ? cache : null));
                }
            }
        }
        return cases;
    }

    private static String answer(String id, Path model, Path cache, boolean withGraph) throws IOException {
        ObjectNode line = JSON.createObjectNode();
        line.put("id", id);
        line.put("model", model.toString());
        line.put("cache", cache.toString());
        line.set("expected", ModelValidatorMain.validate(model));
        if (withGraph) {
            line.set("graph", graph(model));
            line.set("composed", composed(model));
        }
        return JSON.writeValueAsString(line);
    }

    private static JsonNode graph(Path path) {
        try {
            ModelAst model = new ModelResolver().resolve(new JsonModelParser().parse(path)).modelAst();
            return SemanticGraphJson.toJson(model.getNamespace() == null ? "" : model.getNamespace(), ReferenceIndex.build(model));
        } catch (Exception unreadable) {
            return JsonNodeFactory.instance.nullNode();
        }
    }

    private static JsonNode composed(Path path) {
        try {
            return new ModelSourceResolver().resolve(path).resolvedRoot();
        } catch (Exception unreadable) {
            return JsonNodeFactory.instance.nullNode();
        }
    }

    /**
     * Copies of a model with one or two things wrong. Each copy stands beside nothing: a model that names other files keeps
     * naming them, and "file not found" is then the expected answer in every language.
     */
    private static void broken(List<String> lines, Case one, Path cache, Path work, int copies) throws IOException {
        if (copies == 0 || Files.size(one.model()) > LARGEST_TO_BREAK) {
            return;
        }
        JsonNode model;
        try {
            model = JSON.readTree(Files.readAllBytes(one.model()));
        } catch (IOException notJson) {
            return;
        }
        if (!model.isObject()) {
            return;
        }
        Random random = new Random(one.id().hashCode());
        for (int copy = 0; copy < copies; copy++) {
            JsonNode damaged = model.deepCopy();
            for (int times = 1 + random.nextInt(2); times > 0; times--) {
                damage(damaged, random);
            }
            Path place = Files.createDirectories(work.resolve("broken").resolve(Integer.toHexString(one.id().hashCode())).resolve("" + copy));
            Path file = place.resolve("model.json");
            Files.writeString(file, damaged.toString());
            lines.add(answer(one.id() + " broken " + copy, file, cache, false));

            Path torn = Files.createDirectories(place.resolve("text")).resolve("model.json");
            Files.writeString(torn, torn(model, random));
            lines.add(answer(one.id() + " torn " + copy, torn, cache, false));
        }
    }

    /** The model's text with one character lost, added or changed, or the end missing: mostly no longer JSON. */
    private static String torn(JsonNode model, Random random) {
        String text = random.nextBoolean() ? model.toPrettyString() : model.toString();
        int at = random.nextInt(text.length());
        String added = String.valueOf(TEARS.charAt(random.nextInt(TEARS.length())));
        return switch (random.nextInt(4)) {
            case 0 -> text.substring(0, at);
            case 1 -> text.substring(0, at) + text.substring(at + 1);
            case 2 -> text.substring(0, at) + added + text.substring(at + 1);
            default -> text.substring(0, at) + added + text.substring(at);
        };
    }

    /** Which regular expressions are valid depends on the engine: a fixed list, one per kind of syntax, then random mixtures. */
    private static List<Case> regularExpressions(Path work, int mixtures) throws IOException {
        List<String> all = new ArrayList<>(REGULAR_EXPRESSIONS);
        Random random = new Random(7);
        for (int i = 0; i < mixtures; i++) {
            StringBuilder mixture = new StringBuilder();
            for (int parts = 1 + random.nextInt(7); parts > 0; parts--) {
                mixture.append(REGEX_PARTS[random.nextInt(REGEX_PARTS.length)]);
            }
            all.add(mixture.toString());
        }
        List<Case> cases = new ArrayList<>();
        for (int from = 0; from < all.size(); from += 50) {
            Path file = Files.createDirectories(work.resolve("regex").resolve("" + cases.size())).resolve("model.json");
            ObjectNode model = JSON.createObjectNode().put("namespace", "parity").put("dslVersion", "3.0.0").put("version", "1.0");
            ArrayNode types = model.putArray("domainTypes");
            for (String regex : all.subList(from, Math.min(from + 50, all.size()))) {
                types.addObject().put("name", "Code" + types.size()).put("baseType", "string")
                        .putObject("validation").put("type", "string").put("regex", regex);
            }
            model.putArray("concepts").addObject().put("name", "Thing").putArray("fields").addObject().put("name", "code").put("type", "string");
            Files.writeString(file, model.toString());
            cases.add(new Case("regex " + cases.size(), file, null));
        }
        return cases;
    }

    /** Paths that Windows and Linux read differently. */
    private static List<Case> references(Path work) throws IOException {
        List<Case> cases = new ArrayList<>();
        for (String ref : List.of("parts/thing.json", "parts\\thing.json", "./parts/thing.json", "parts/../parts/thing.json", "parts//thing.json",
                "/parts/thing.json", "\\parts\\thing.json", "C:/parts/thing.json", "C:parts/thing.json", "../thing.json", "parts/none.json",
                "parts/th*ng.json", "parts /thing.json", "parts/thing.json ", "parts/thing.JSON", "parts", "parts/thing.json/x.json", "a\u0000.json")) {
            for (String kind : List.of("concepts", "packs")) {
                Path folder = Files.createDirectories(work.resolve("reference").resolve("" + cases.size()));
                Files.writeString(Files.createDirectories(folder.resolve("parts")).resolve("thing.json"),
                        "{\"name\": \"Thing\", \"fields\": [{\"name\": \"code\", \"type\": \"string\"}]}");
                ObjectNode model = JSON.createObjectNode().put("namespace", "parity").put("dslVersion", "3.0.0").put("version", "1.0");
                model.putArray(kind).addObject().put("$ref", ref);
                Files.writeString(folder.resolve("model.json"), model.toString());
                cases.add(new Case("reference " + kind + " " + ref, folder.resolve("model.json"), null));
            }
        }
        return cases;
    }

    private static void damage(JsonNode root, Random random) {
        List<JsonNode> containers = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        collect(root, containers, texts);
        JsonNode place = containers.get(random.nextInt(containers.size()));
        if (place.isEmpty()) {
            return;
        }
        int at = random.nextInt(place.size());
        JsonNode[] wrong = {JsonNodeFactory.instance.numberNode(-1), JsonNodeFactory.instance.numberNode(2.5),
                JsonNodeFactory.instance.booleanNode(true), JsonNodeFactory.instance.nullNode(), JsonNodeFactory.instance.textNode(""),
                JsonNodeFactory.instance.textNode("Nope Nope"), JsonNodeFactory.instance.textNode("\u00e7\ud83d\ude00\n"),
                JsonNodeFactory.instance.objectNode(), JsonNodeFactory.instance.arrayNode()};
        JsonNode replacement = random.nextInt(3) == 0 || texts.isEmpty()
                ? wrong[random.nextInt(wrong.length)].deepCopy()
                : JsonNodeFactory.instance.textNode(texts.get(random.nextInt(texts.size())));
        int action = random.nextInt(4);
        if (place instanceof ArrayNode array) {
            switch (action) {
                case 0 -> array.remove(at);
                case 1 -> array.add(array.get(at).deepCopy());
                default -> array.set(at, replacement);
            }
            return;
        }
        ObjectNode object = (ObjectNode) place;
        Iterator<String> names = object.fieldNames();
        String name = names.next();
        for (; at > 0; at--) {
            name = names.next();
        }
        switch (action) {
            case 0 -> object.remove(name);
            case 1 -> object.set(name + "X", object.get(name).deepCopy());
            default -> object.set(name, replacement);
        }
    }

    private static void collect(JsonNode node, List<JsonNode> containers, List<String> texts) {
        if (node.isTextual()) {
            texts.add(node.asText());
        }
        if (node.isContainerNode()) {
            containers.add(node);
            for (JsonNode child : node) {
                collect(child, containers, texts);
            }
        }
    }
}
