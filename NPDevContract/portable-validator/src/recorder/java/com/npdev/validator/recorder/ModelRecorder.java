package com.npdev.validator.recorder;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;

import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

/**
 * A Java agent for the dsl's test run: keeps a copy of every model a test parses, so the parity check asks the JavaScript and
 * Python validators about the same models. A new rule with a Java test is then covered in the other languages by itself.
 *
 * <p>One folder per model, named by its content: {@code model.txt} (the model's path inside {@code files/}, or the full path
 * of a file that belongs to the repository), {@code files/} (a copy of the temporary folder the test wrote) and
 * {@code cache/} (a copy of the pack cache, when the test sets one).
 */
public final class ModelRecorder {
    private static final long LARGEST_FOLDER = 20_000_000;
    private static Path target;

    private ModelRecorder() {
    }

    public static void premain(String outputFolder, Instrumentation instrumentation) throws Exception {
        target = Files.createDirectories(Path.of(outputFolder));
        new AgentBuilder.Default()
                .type(named("com.npdev.dsl.v1.parser.JsonModelParser"))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(FromFile.class).on(named("parse").and(takesArguments(1)).and(takesArgument(0, Path.class))))
                        .visit(Advice.to(FromTree.class).on(named("parse").and(takesArguments(1))
                                .and(takesArgument(0, named("com.fasterxml.jackson.databind.JsonNode"))))))
                .type(named("com.npdev.dsl.v1.parser.ModelSourceResolver"))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(FromFile.class).on(named("resolve").and(takesArgument(0, Path.class)))))
                .installOn(instrumentation);
    }

    public static final class FromFile {
        @Advice.OnMethodEnter
        static void enter(@Advice.Argument(0) Path model) {
            ModelRecorder.file(model);
        }
    }

    public static final class FromTree {
        @Advice.OnMethodEnter
        static void enter(@Advice.Argument(0) Object model) {
            ModelRecorder.tree(model);
        }
    }

    public static void tree(Object model) {
        if (model != null) {
            store("files/model.json", null, null, null, model.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    public static void file(Path model) {
        try {
            if (model == null || !Files.isRegularFile(model)) {
                return;
            }
            Path real = model.toRealPath();
            Path temporary = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            String cache = System.getProperty("npdev.pack.cache.root");
            Path cacheFolder = cache == null || !Files.isDirectory(Path.of(cache)) ? null : Path.of(cache).toRealPath();
            if (!real.startsWith(temporary)) {
                store(real.toString(), null, null, cacheFolder, new byte[0]);
                return;
            }
            Path inside = temporary.relativize(real);
            boolean loose = inside.getNameCount() == 1;
            Path folder = loose ? null : temporary.resolve(inside.getName(0));
            store("files/" + (loose ? "model.json" : folder.relativize(real).toString().replace('\\', '/')), folder,
                    temporary, cacheFolder, loose ? Files.readAllBytes(real) : new byte[0]);
        } catch (Exception problem) {
            note(problem);
        }
    }

    private static synchronized void store(String model, Path folder, Path temporary, Path cache, byte[] single) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(model.getBytes(StandardCharsets.UTF_8));
            digest.update(single);
            List<Path> files = filesUnder(folder);
            for (Path file : files) {
                digest.update(folder.relativize(file).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
                digest.update(Files.readAllBytes(file));
            }
            Path place = target.resolve(HexFormat.of().formatHex(digest.digest(), 0, 10));
            if (Files.exists(place)) {
                return;
            }
            Files.createDirectories(place);
            for (Path file : files) {
                copy(folder, file, place.resolve("files"));
            }
            if (single.length > 0) {
                Files.createDirectories(place.resolve("files"));
                Files.write(place.resolve("files/model.json"), single);
            }
            if (cache != null) {
                for (Path file : filesUnder(cache)) {
                    copy(cache, file, place.resolve("cache"));
                }
            }
            Files.writeString(place.resolve("model.txt"), model);
        } catch (Exception problem) {
            note(problem);
        }
    }

    private static List<Path> filesUnder(Path folder) throws Exception {
        if (folder == null) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(folder)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            long size = 0;
            for (Path file : files) {
                size += Files.size(file);
            }
            if (size > LARGEST_FOLDER) {
                throw new IllegalStateException("too large to record: " + folder);
            }
            return files;
        }
    }

    private static void copy(Path from, Path file, Path to) throws Exception {
        Path copy = to.resolve(from.relativize(file).toString());
        Files.createDirectories(copy.getParent());
        Files.copy(file, copy);
    }

    /** Recording must never change a test's result; what could not be kept is written down and reported by the parity check. */
    private static void note(Exception problem) {
        try {
            Files.writeString(target.resolve("not-recorded.log"), problem + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // nothing left to tell
        }
    }
}
