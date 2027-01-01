import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;

/**
 * The expected answers: runs the real CLI entry points (from npdev-ai-tools.jar, real Jackson) on every case and writes what
 * each printed. One JVM for all of them, so System.exit is turned into an exception.
 *
 * <p>java -Djava.security.manager=allow -cp npdev-ai-tools.jar ExpectedChange.java cases.json answers.ndjson
 */
public class ExpectedChange {
    static final class Ended extends SecurityException {
    }

    @SuppressWarnings("removal")
    public static void main(String[] args) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode cases = mapper.readTree(Files.readAllBytes(Path.of(args[0])));
        PrintStream out = System.out;
        PrintStream err = System.err;
        System.setSecurityManager(new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
            }

            @Override
            public void checkPermission(Permission permission, Object context) {
            }

            @Override
            public void checkExit(int status) {
                // Only the entry points under test may not end the JVM; the launcher ends it normally after main returns.
                for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                    if (frame.getClassName().startsWith("com.npdev.")) {
                        throw new Ended();
                    }
                }
            }
        });
        try (BufferedWriter writer = Files.newBufferedWriter(Path.of(args[1]), StandardCharsets.UTF_8)) {
            for (JsonNode one : cases) {
                List<String> given = new ArrayList<>();
                one.get("args").forEach(a -> given.add(a.asText()));
                String[] arguments = given.toArray(new String[0]);
                ByteArrayOutputStream printed = new ByteArrayOutputStream();
                ByteArrayOutputStream complained = new ByteArrayOutputStream();
                ObjectNode answer = mapper.createObjectNode();
                answer.put("id", one.get("id").asText());
                String problem = null;
                System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
                System.setErr(new PrintStream(complained, true, StandardCharsets.UTF_8));
                try {
                    switch (one.get("tool").asText()) {
                        case "migrationDiff" -> com.npdev.generator.schemaevolution.ModelChangeClassifierMain.main(arguments);
                        case "authorDiffGate" -> com.npdev.generator.authoring.AuthoringDiffGateMain.main(arguments);
                        case "xref" -> com.npdev.dsl.v1.cli.ModelXrefMain.main(arguments);
                        case "packDiff" -> com.npdev.dsl.v1.cli.PackDiffMain.main(arguments);
                        default -> throw new IllegalArgumentException("unknown tool");
                    }
                } catch (Ended ended) {
                    // The report, when there is one, is already printed.
                } catch (Exception failure) {
                    problem = String.valueOf(failure.getMessage());
                } finally {
                    System.setOut(out);
                    System.setErr(err);
                }
                String said = printed.toString(StandardCharsets.UTF_8);
                int start = said.indexOf('{');
                if (problem == null && start < 0) {
                    problem = complained.toString(StandardCharsets.UTF_8).strip();
                }
                if (problem != null) {
                    answer.put("problem", problem);
                } else {
                    answer.set("report", mapper.readTree(said.substring(start, said.lastIndexOf('}') + 1)));
                }
                writer.write(mapper.writeValueAsString(answer));
                writer.write('\n');
            }
        }
        new PrintWriter(out, true).println("answered " + cases.size());
    }
}
