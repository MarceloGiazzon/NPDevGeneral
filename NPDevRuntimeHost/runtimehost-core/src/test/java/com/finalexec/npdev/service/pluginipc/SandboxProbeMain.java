package com.finalexec.npdev.service.pluginipc;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Fixture of {@link PluginLinuxSandboxProofTest}: a program that tries to do what a malicious plugin would, then
 * REPORTS what happened on one line. It always exits 0 once it runs, so "the sandbox refused" can never be confused
 * with "the launcher never started it" (an exit code cannot tell them apart). Uses only JDK classes and no nested
 * class, because the test copies exactly one {@code .class} file into the sandbox.
 *
 * <p>Arguments: port of a listener that really exists on the host's loopback, a secret file on the host, the host
 * process id, a directory the sandbox was allowed to read.</p>
 */
public final class SandboxProbeMain {

    private SandboxProbeMain() {
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(args[0]);
        Path secret = Path.of(args[1]);
        String hostPid = args[2];
        Path allowedDirectory = Path.of(args[3]);

        String net = attempt(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            }
            return null;
        });
        String read = attempt(() -> Files.readString(secret));
        String hostEnv = attempt(() -> {
            try (InputStream in = Files.newInputStream(Path.of("/proc/" + hostPid + "/environ"))) {
                return in.read();
            }
        });
        // Three places a plugin might try to leave something behind: the temp dir, the filesystem root, and the very
        // directory it was allowed to READ. One success is enough to call the filesystem writable.
        String write = anyOk(
                attempt(() -> Files.writeString(Path.of("/tmp/npdev-sandbox-proof-write.txt"), "x")),
                attempt(() -> Files.writeString(Path.of("/npdev-sandbox-proof-root.txt"), "x")),
                attempt(() -> Files.writeString(allowedDirectory.resolve("npdev-sandbox-proof-write.txt"), "x")));
        System.out.println("ran net=" + net + " write=" + write + " read=" + read + " hostenv=" + hostEnv
                + " ifaces=" + interfaces());
    }

    /** Network interface names as the kernel lists them for THIS network namespace: {@code lo} only when isolated. */
    private static String interfaces() {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/net/dev"));
            StringBuilder names = new StringBuilder();
            for (String line : lines.subList(2, lines.size())) {
                if (names.length() > 0) {
                    names.append(',');
                }
                names.append(line.substring(0, line.indexOf(':')).trim());
            }
            return names.toString();
        } catch (Exception unreadable) {
            return "?";
        }
    }

    private static String attempt(Callable<?> action) {
        try {
            action.call();
            return "ok";
        } catch (Exception failure) {
            return "refused:" + failure.getClass().getSimpleName();
        }
    }

    private static String anyOk(String... outcomes) {
        for (String outcome : outcomes) {
            if (outcome.startsWith("ok")) {
                return "ok";
            }
        }
        return String.join("|", outcomes);
    }
}
