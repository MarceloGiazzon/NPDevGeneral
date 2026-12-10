package com.finalexec.npdev.service.pluginipc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The Linux network/filesystem sandbox of the plugin child, built on bubblewrap ({@code bwrap}) -- rung 4 / S1.
 *
 * <p><b>Why not {@code systemd-run --scope --property=PrivateNetwork=yes ...} (SEC-10's mechanism):</b> measured on a
 * real GitHub-hosted Ubuntu runner (.github/workflows/linux-sandbox-proof.yml, run 48486109136) that command never
 * launches -- {@code Unknown assignment: PrivateNetwork=yes}, because a scope unit only takes resource-control
 * properties. The SERVICE-unit alternative runs but, on the runner's default settings (AppArmor restricting
 * unprivileged user namespaces), ignores the properties <i>silently</i> -- same network namespace, every action
 * allowed -- and leaves an orphan unit when its client is killed. bubblewrap isolates for real on those same default
 * settings, gives the child its own PID namespace (so the host's {@code /proc/<pid>/environ} is not even listed) and
 * dies with its parent ({@code --die-with-parent}). Resource ceilings stay with {@code systemd-run --scope}, which
 * does work, composed outside it by {@link PluginLinuxCgroupResourceLimiter}.</p>
 *
 * <p><b>The probe never trusts an exit code.</b> {@link #probeBinary()} runs a shell INSIDE the sandbox and asks it
 * what it sees (no home, a read-only root, no network interface but {@code lo}); only a probe that ran and reported
 * all three counts. An exit code alone cannot tell "refused" from "never launched", which is how the first
 * measurement of this very mechanism got a false positive.</p>
 */
final class PluginBwrapSandbox {

    private static final Logger LOG = Logger.getLogger(PluginBwrapSandbox.class.getName());

    /** System directories every dynamically linked program needs. Symlinks (merged /usr) are recreated as symlinks. */
    private static final List<String> SYSTEM_DIRECTORIES = List.of("/usr", "/bin", "/sbin", "/lib", "/lib32", "/lib64", "/libx32");
    /** Single files the JVM/dynamic linker read at startup. */
    private static final List<String> SYSTEM_FILES = List.of("/etc/ld.so.cache", "/etc/localtime");

    /**
     * Runs inside the sandbox: exit 0 only if (1) the root is read-only, (2) the home directory is not there,
     * (3) the only network interface is loopback. {@code wc -l} of /proc/net/dev is 2 header lines plus one per interface.
     */
    private static final String PROBE_SCRIPT =
            "touch /npdev-sandbox-probe 2>/dev/null && exit 11; "
                    + "[ ! -e /home ] || exit 12; "
                    + "[ \"$(wc -l < /proc/net/dev)\" -le 3 ] || exit 13; "
                    + "exit 0";

    private PluginBwrapSandbox() {
    }

    /**
     * The bwrap argv prefix followed by {@code command}. Order matters: the new root is a tmpfs bwrap builds from the
     * mounts below, and {@code --remount-ro /} comes last so the synthetic root itself is read-only.
     */
    static List<String> wrap(String bwrapBinary, PluginSandboxPaths paths, List<String> command) {
        List<String> argv = new ArrayList<>();
        argv.add(bwrapBinary);
        // PID namespace: the child cannot see (let alone read) the host process's /proc/<pid>/environ -- same UID would
        // otherwise allow it. No --unshare-cgroup on purpose: the JVM's container-aware heap sizing reads the cgroup
        // path from /proc/self/cgroup and must find the host-visible one.
        argv.addAll(List.of("--unshare-user", "--unshare-ipc", "--unshare-pid", "--unshare-net", "--unshare-uts"));
        argv.addAll(List.of("--die-with-parent", "--new-session", "--cap-drop", "ALL"));
        argv.addAll(List.of("--dev", "/dev", "--proc", "/proc"));
        for (String directory : SYSTEM_DIRECTORIES) {
            Path path = Path.of(directory);
            if (Files.isSymbolicLink(path)) {
                try {
                    argv.addAll(List.of("--symlink", Files.readSymbolicLink(path).toString(), directory));
                } catch (IOException unreadable) {
                    LOG.log(Level.FINE, "Could not read the link target of " + directory, unreadable);
                }
            } else if (Files.isDirectory(path)) {
                argv.addAll(List.of("--ro-bind", directory, directory));
            }
        }
        for (String file : SYSTEM_FILES) {
            argv.addAll(List.of("--ro-bind-try", file, file));
        }
        // The JVM's container support finds its memory ceiling under /sys/fs/cgroup.
        argv.addAll(List.of("--ro-bind-try", "/sys/fs/cgroup", "/sys/fs/cgroup"));
        for (Path path : paths.readOnly()) {
            argv.addAll(List.of("--ro-bind-try", path.toString(), path.toString()));
        }
        argv.addAll(List.of("--remount-ro", "/", "--chdir", "/", "--"));
        argv.addAll(command);
        return argv;
    }

    /**
     * The absolute path of a {@code bwrap} that has just PROVEN, from inside, that it isolates on this host -- or
     * {@code null} (with one WARNING saying what to fix) when it is missing or the proof failed.
     */
    static String probeBinary() {
        String binary = locateBinary();
        if (binary == null) {
            LOG.log(Level.WARNING, "bubblewrap (bwrap) is not installed -- plugin children will run WITHOUT the network/"
                    + "filesystem sandbox. Install it (e.g. `apt install bubblewrap`). Memory/CPU ceilings, the classpath "
                    + "restriction and the classloader denylist are unaffected.");
            return null;
        }
        List<String> argv = wrap(binary, PluginSandboxPaths.NONE, List.of("/bin/sh", "-c", PROBE_SCRIPT));
        try {
            Process probe = new ProcessBuilder(argv).redirectErrorStream(true).start();
            boolean exited = probe.waitFor(10, TimeUnit.SECONDS);
            if (!exited) {
                probe.destroyForcibly();
            }
            String output = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (exited && probe.exitValue() == 0) {
                return binary;
            }
            LOG.log(Level.WARNING, "bubblewrap is installed ({0}) but the isolation probe did not pass "
                    + "(exit {1}{2}) -- plugin children will run WITHOUT the network/filesystem sandbox. Typical causes: "
                    + "unprivileged user namespaces disabled (sysctl user.max_user_namespaces=0 or "
                    + "kernel.unprivileged_userns_clone=0), or an AppArmor policy that restricts them "
                    + "(kernel.apparmor_restrict_unprivileged_userns=1 without a bwrap profile), or a container without them.",
                    new Object[]{binary, exited ? Integer.toString(probe.exitValue()) : "timeout",
                            output.isEmpty() ? "" : ": " + output.substring(0, Math.min(300, output.length()))});
            return null;
        } catch (IOException | InterruptedException probeFailure) {
            if (probeFailure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.log(Level.WARNING, "the bubblewrap isolation probe could not run -- treating the OS sandbox as unavailable",
                    probeFailure);
            return null;
        }
    }

    private static String locateBinary() {
        List<String> candidates = new ArrayList<>();
        String pathVariable = System.getenv("PATH");
        if (pathVariable != null) {
            for (String directory : pathVariable.split(java.io.File.pathSeparator)) {
                if (!directory.isBlank()) {
                    candidates.add(directory + "/bwrap");
                }
            }
        }
        candidates.add("/usr/bin/bwrap");
        candidates.add("/bin/bwrap");
        for (String candidate : candidates) {
            Path path = Path.of(candidate);
            if (Files.isRegularFile(path) && Files.isExecutable(path)) {
                return path.toAbsolutePath().toString();
            }
        }
        return null;
    }
}
