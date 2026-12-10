package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S1 -- the shape of the bubblewrap command, on any OS (the argv builder is pure; what the command DOES is
 * proven on a real Linux runner by {@link PluginLinuxSandboxProofTest}).
 */
class PluginBwrapSandboxTest {

    private static final List<String> CHILD = List.of("/jdk/bin/java", "-cp", "/app/classes", "Main", "arg");

    @Test
    void theChildCommandFollowsTheDoubleDashUnchangedAndIsTheLastThing() {
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", PluginSandboxPaths.NONE, CHILD);

        int separator = argv.lastIndexOf("--");
        assertTrue(separator > 0, "bwrap needs a -- before the command");
        assertEquals(CHILD, argv.subList(separator + 1, argv.size()));
        assertEquals("/usr/bin/bwrap", argv.get(0));
    }

    @Test
    void everyIsolationFlagThatTheProofDependsOnIsPresent() {
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", PluginSandboxPaths.NONE, CHILD);

        for (String flag : List.of("--unshare-user", "--unshare-ipc", "--unshare-pid", "--unshare-net", "--unshare-uts",
                "--die-with-parent", "--new-session", "--proc", "--dev")) {
            assertTrue(argv.contains(flag), () -> "missing " + flag + " in " + argv);
        }
        int dropAll = argv.indexOf("--cap-drop");
        assertTrue(dropAll >= 0 && "ALL".equals(argv.get(dropAll + 1)), "capabilities must be dropped: " + argv);
    }

    @Test
    void theCgroupNamespaceIsDeliberatelyNotUnsharedSoTheJvmCanFindItsMemoryCeiling() {
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", PluginSandboxPaths.NONE, CHILD);

        assertFalse(argv.contains("--unshare-cgroup"));
        assertFalse(argv.contains("--unshare-cgroup-try"));
        assertFalse(argv.contains("--unshare-all"), "--unshare-all would also unshare the cgroup namespace");
    }

    @Test
    void theHomeDirectoryAndTheRestOfTheHostAreNeverBoundImplicitly() {
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", PluginSandboxPaths.NONE, CHILD);

        // An allowlist: a root bind would expose secrets/, data/, ~/.ssh ...
        for (int i = 0; i + 2 < argv.size(); i++) {
            if (argv.get(i).startsWith("--") && argv.get(i).contains("bind") && "/".equals(argv.get(i + 1))) {
                throw new AssertionError("the host root must never be bound wholesale: " + argv);
            }
        }
        assertFalse(argv.contains("/home"));
        assertFalse(argv.contains("/etc"), "/etc is bound file by file, never as a directory");
    }

    @Test
    void eachAllowedPathIsBoundReadOnlyAtItsOwnLocationAndNothingIsWritable() {
        Path jar = Path.of("/app/lib/kernel.jar");
        Path classes = Path.of("/app/build/classes");
        List<String> argv = PluginBwrapSandbox.wrap(
                "/usr/bin/bwrap", new PluginSandboxPaths(List.of(jar, classes)), CHILD);

        for (Path allowed : List.of(jar, classes)) {
            int at = argv.indexOf(allowed.toString());
            assertTrue(at > 0, () -> allowed + " missing from " + argv);
            assertEquals("--ro-bind-try", argv.get(at - 1));
            assertEquals(allowed.toString(), argv.get(at + 1), "bound at the same path the JVM will use");
        }
        assertFalse(argv.contains("--bind"), "no writable bind may exist: " + argv);
        assertFalse(argv.contains("--bind-try"));
        assertFalse(argv.contains("--tmpfs"), "a writable scratch area would be a place to hide data");
    }

    @Test
    void theRootIsRemountedReadOnlyAfterEveryBindSoNothingMountedLaterCanBeWritable() {
        Path jar = Path.of("/app/lib/kernel.jar");
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", new PluginSandboxPaths(List.of(jar)), CHILD);

        int remount = argv.indexOf("--remount-ro");
        assertTrue(remount > 0, "root must be remounted read-only: " + argv);
        assertEquals("/", argv.get(remount + 1));
        assertTrue(remount > argv.indexOf(jar.toString()), "the remount must come after the last bind");
        assertTrue(remount < argv.lastIndexOf("--"));
    }

    @Test
    void systemDirectoriesAreBoundOrLinkedOnlyWhereTheyExistOnThisHost() {
        List<String> argv = PluginBwrapSandbox.wrap("/usr/bin/bwrap", PluginSandboxPaths.NONE, CHILD);

        if (Files.isDirectory(Path.of("/usr")) && !Files.isSymbolicLink(Path.of("/usr"))) {
            int at = argv.indexOf("/usr");
            assertTrue(at > 0 && "--ro-bind".equals(argv.get(at - 1)), "/usr must be bound read-only: " + argv);
        }
        if (Files.isSymbolicLink(Path.of("/bin"))) {
            assertTrue(argv.contains("--symlink"), "a merged-usr /bin must be recreated as a symlink: " + argv);
        }
    }
}
