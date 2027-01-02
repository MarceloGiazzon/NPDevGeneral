package com.npdev.generator.emitters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * B30: says at generation time what the app's own boot log says later ({@code PluginContainmentTierLog}): off Linux,
 * extension Java runs without an operating-system block on the network and on files. Only for an app that has
 * extension Java. It changes nothing: in production such an app still refuses to start without the Linux sandbox.
 */
public final class ExtensionContainmentWarning {

    /**
     * Stable text of the warning line. {@code NPDevCli} passes the line on when it captured the generator's output and
     * the Manager looks for it, to say the same in the person's language: change the three together.
     */
    public static final String MARKER = "B30:extension_java_without_os_sandbox";

    /** The class lists the emitters write for the app's boot gate: either one present means the app has extension Java. */
    private static final List<String> CLASS_LISTS = List.of(
            "src/main/resources/npdev/plugin-bytecode/plugin-owned-classes.txt",
            "src/main/resources/npdev/plugin-bytecode/trusted-owned-classes.txt");

    private ExtensionContainmentWarning() {
    }

    /**
     * @param generatedRoot the generator's output, after every emitter ran
     * @param osName        the {@code os.name} system property
     * @return the line to print, or nothing when the app has no extension Java or this is Linux
     */
    public static Optional<String> forGeneratedApp(Path generatedRoot, String osName) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.contains("linux") || CLASS_LISTS.stream().noneMatch(list -> Files.isRegularFile(generatedRoot.resolve(list)))) {
            return Optional.empty();
        }
        String system = os.startsWith("windows") ? "Windows" : os.startsWith("mac") ? "macOS" : "this operating system";
        return Optional.of("npdev generate app: WARNING " + MARKER + " -- this app has extension Java, and on " + system
                + " nothing at the operating-system level blocks that code from the network or from files: run here only"
                + " code whose source you trust. In production it needs Linux: a prod app with extension Java does not"
                + " start without the Linux sandbox. See docs/reference/PLUGIN_SANDBOX.md.");
    }
}
