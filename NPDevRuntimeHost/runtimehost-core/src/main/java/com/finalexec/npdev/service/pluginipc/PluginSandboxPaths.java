package com.finalexec.npdev.service.pluginipc;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The host paths a sandboxed plugin child may READ -- an allowlist. Everything else (the app's {@code secrets/},
 * {@code data/}, {@code _ops/}, the user's home, other users' processes) is simply absent from the child's
 * filesystem view, which is what makes "the child cannot read the database password" a property of the mount
 * table instead of a list of files somebody remembered to forbid (rung 4 / S1: a deny-list forgets
 * {@code SUPER_USER_KEY.txt}, {@code _ops/resolved-db-plan.json} and whatever the next feature adds).
 *
 * <p>The system directories every dynamically linked process needs ({@code /usr}, the {@code /lib*} and
 * {@code /bin} links) are added by {@link PluginBwrapSandbox}, not listed here.</p>
 */
public record PluginSandboxPaths(List<Path> readOnly) {

    /** No extra path: only the system directories. A child JVM cannot start with this; for fixtures that run {@code /bin/sh}. */
    public static final PluginSandboxPaths NONE = new PluginSandboxPaths(List.of());

    public PluginSandboxPaths {
        readOnly = List.copyOf(readOnly);
    }

    /**
     * What a plugin child JVM needs in order to start and nothing more: its JDK (plus whatever the JDK's own symlinks
     * point at -- Debian/Ubuntu OpenJDK keeps {@code conf/} and {@code cacerts} under {@code /etc}), every classpath
     * entry (the entry itself, never its parent directory, so siblings such as the app's {@code secrets/} stay out), and
     * the {@code @argfile} the launcher reads before it has parsed a single flag.
     */
    static PluginSandboxPaths forChildJvm(Path javaHome, String classpath, Path argFile) {
        Set<Path> paths = new LinkedHashSet<>();
        if (javaHome != null) {
            addWithSymlinkTargets(paths, javaHome);
        }
        if (classpath != null) {
            for (String entry : classpath.split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    paths.add(Path.of(entry).toAbsolutePath().normalize());
                }
            }
        }
        if (argFile != null) {
            paths.add(argFile.toAbsolutePath().normalize());
        }
        List<Path> ordered = new ArrayList<>(paths);
        // Parents first: a child bind mounted before its parent would be hidden by the parent's own bind.
        ordered.sort(Comparator.comparingInt((Path p) -> p.getNameCount()).thenComparing(Path::toString));
        return new PluginSandboxPaths(ordered);
    }

    private static void addWithSymlinkTargets(Set<Path> into, Path root) {
        // The path the JVM was launched by (the process is started through it) AND its real location.
        into.add(root.toAbsolutePath().normalize());
        Path real;
        try {
            real = root.toRealPath();
        } catch (IOException unreadable) {
            return;
        }
        into.add(real);
        try (Stream<Path> walk = Files.walk(real, 4)) {
            walk.filter(p -> Files.isSymbolicLink(p)).forEach(link -> {
                try {
                    Path target = link.toRealPath();
                    if (!target.startsWith(real)) {
                        into.add(target);
                    }
                } catch (IOException danglingLink) {
                    // A dangling link inside the JDK points at nothing the JVM could read either.
                }
            });
        } catch (IOException | RuntimeException unreadableTree) {
            // The JDK directory itself is bound above; the targets of its links are a best-effort extension.
        }
    }
}
