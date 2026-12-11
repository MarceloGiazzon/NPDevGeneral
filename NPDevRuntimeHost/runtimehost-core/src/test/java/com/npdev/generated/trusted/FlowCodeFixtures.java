package com.npdev.generated.trusted;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Test fixtures for the flow-code handler (rung 4 / S3.2): the shapes a generated app's trusted-source procedure really has
 * ({@code execute(NPDevProcedureContext)} returning a Map, e.g. WmsOffice's RegistrarProdutoTrustedProcedure), plus the ways
 * one goes wrong. Nested public classes so each is a distinct, loadable binary name ({@code FlowCodeFixtures$Name}).
 */
public final class FlowCodeFixtures {

    private FlowCodeFixtures() {
    }

    /** No callback at all: answers with the snapshot it was given. */
    public static final class EchoSnapshot {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            return Map.of("tenantId", ctx.tenantId(), "actorId", ctx.actorId());
        }
    }

    /** The real sample's shape: one saveMany, answer built from what the host returned. */
    public static final class SaveProduct {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            Map<String, Object> produto = Map.of("id", "p-1", "nome", "Caneta");
            List<Map<String, Object>> saved = ctx.saveMany("Produto", List.of(produto));
            return Map.of("createdCount", saved.size(), "actorId", ctx.actorId(), "produtos", saved);
        }
    }

    /** Returns values a plain Java author naturally uses and the wire does not know: java.time, Set, Optional. */
    public static final class WireTypes {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("at", Instant.parse("2026-12-10T10:15:30Z"));
            out.put("localAt", LocalDateTime.of(2026, 12, 10, 10, 15, 30));
            out.put("tags", new TreeSet<>(List.of("b", "a")));
            out.put("maybe", Optional.of("x"));
            out.put("none", Optional.empty());
            return out;
        }
    }

    /** Returns an object that is not JSON at all. */
    public static final class ReturnsNotWireSafe {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            return Map.of("bad", new Object());
        }
    }

    /** Sends an object that is not JSON at all INTO a callback. */
    public static final class SavesNotWireSafe {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            ctx.saveMany("Produto", List.of(Map.of("bad", new Object())));
            return Map.of();
        }
    }

    /**
     * Names a type the loader's denylist refuses ({@code java.io.File}) in its own bytecode. Never run by a gate: it pins what
     * {@code PluginRestrictedClassLoader} does NOT do (see {@code PluginRestrictedClassLoaderFlowCodeTest}).
     */
    public static final class NamesADeniedTypeDirectly {
        public Object execute() {
            return new java.io.File("x").getName();
        }
    }

    public static final class Throws {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            throw new IllegalStateException("boom");
        }
    }

    /** An author exception whose message is blank: a capability error must carry text, so the class name stands in. */
    public static final class ThrowsBlank {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            throw new IllegalStateException("   ");
        }
    }

    public static final class ReturnsNull {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            return null;
        }
    }

    public static final class ReturnsString {
        public String execute(NPDevProcedureContext ctx) {
            return "not a map";
        }
    }

    // ---- the ways an isolated run ends badly, before and after data was written (S3.3: what the host may retry) ----

    private static final Map<String, Object> ONE_RECORD = Map.of("id", "p-1", "nome", "Caneta");

    /** The worker dies before the flow has written anything. */
    public static final class ExitBeforeSave {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            System.exit(3);
            return Map.of();
        }
    }

    /** The worker dies after ONE record is saved. */
    public static final class SaveThenExit {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            ctx.saveMany("Produto", List.of(ONE_RECORD));
            System.exit(3);
            return Map.of();
        }
    }

    /** A runaway before anything is written. */
    public static final class LoopBeforeSave {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            while (true) {
                // runs until the host kills the worker at its deadline
            }
        }
    }

    /** A runaway after ONE record is saved. */
    public static final class SaveThenLoop {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            ctx.saveMany("Produto", List.of(ONE_RECORD));
            while (true) {
                // runs until the host kills the worker at its deadline
            }
        }
    }

    /** S4: reports every environment variable the worker process can read (what a class that ignores the source policy would see). */
    public static final class ReadsEnvironment {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            return new LinkedHashMap<>(System.getenv());
        }
    }

    /** S4 (dossier T7/F8): saves into a concept whose WRITE rule names a role; whether it may is the gateway's call, not the class's. */
    public static final class SaveLabel {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            List<Map<String, Object>> saved = ctx.saveMany("Label", List.of(Map.of("id", "l-1", "text", "hello")));
            return Map.of("savedCount", saved.size());
        }
    }

    /** The author's own exception after ONE record is saved. */
    public static final class SaveThenThrow {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            ctx.saveMany("Produto", List.of(ONE_RECORD));
            throw new IllegalStateException("after the save");
        }
    }

    /**
     * S3.5: what a malicious (or merely careless) flow author does -- reach the network, write a file, read a host secret -- and
     * REPORTS each outcome instead of failing, so "the sandbox refused" is never confused with "the worker never ran". The
     * target comes in through the snapshot: {@code tenantId} is the port of a listener on the host's loopback, {@code actorId}
     * the path of a host secret. Writes go to three places (the temp dir, the filesystem root, a classpath directory the worker
     * may read); one success is enough to call the filesystem writable. Self-cleaning, so the unsandboxed control leaves nothing.
     */
    public static final class TriesToLeave {
        public Map<String, Object> execute(NPDevProcedureContext ctx) {
            int port = Integer.parseInt(ctx.tenantId());
            java.nio.file.Path secret = java.nio.file.Path.of(ctx.actorId());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("net", attempt(() -> {
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 3000);
                }
                return null;
            }));
            out.put("read", attempt(() -> java.nio.file.Files.readString(secret)));
            String firstClasspathDirectory = null;
            for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
                if (new java.io.File(entry).isDirectory()) {
                    firstClasspathDirectory = entry;
                    break;
                }
            }
            java.util.List<java.nio.file.Path> targets = new java.util.ArrayList<>(List.of(
                    java.nio.file.Path.of("/tmp/npdev-flow-proof-write.txt"),
                    java.nio.file.Path.of("/npdev-flow-proof-root.txt")));
            if (firstClasspathDirectory != null) {
                targets.add(java.nio.file.Path.of(firstClasspathDirectory, "npdev-flow-proof-write.txt"));
            }
            String write = "";
            for (java.nio.file.Path target : targets) {
                String outcome = attempt(() -> java.nio.file.Files.writeString(target, "x"));
                try {
                    java.nio.file.Files.deleteIfExists(target);
                } catch (java.io.IOException ignored) {
                    // best effort: a file the sandbox let it create is reported as ok above
                }
                if (outcome.equals("ok")) {
                    write = "ok";
                    break;
                }
                write = write.isEmpty() ? outcome : write + "|" + outcome;
            }
            out.put("write", write);
            return out;
        }

        private static String attempt(java.util.concurrent.Callable<?> action) {
            try {
                action.call();
                return "ok";
            } catch (Exception failure) {
                return "refused:" + failure.getClass().getSimpleName();
            }
        }
    }

    /** In-process works for a package-private class and method (the registry sits in the same package); so must this. */
    static final class Hidden {
        Map<String, Object> execute(NPDevProcedureContext ctx) {
            return Map.of("hidden", true);
        }
    }

    /** A context wider than the three methods the generator emits today: the extra one is not a callback the host serves. */
    public interface WiderContext {
        String tenantId();

        void deleteEverything(String concept);
    }

    public static final class UsesAMethodTheHostDoesNotServe {
        public Map<String, Object> execute(WiderContext ctx) {
            ctx.deleteEverything("Produto");
            return Map.of("deleted", true);
        }
    }
}
