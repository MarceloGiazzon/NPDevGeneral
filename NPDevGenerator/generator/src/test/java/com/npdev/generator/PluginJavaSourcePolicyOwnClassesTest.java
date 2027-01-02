package com.npdev.generator;

import com.npdev.generator.emitters.PluginJavaSourcePolicy;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B30: an extension made of several files may use its own classes, and only its own. */
class PluginJavaSourcePolicyOwnClassesTest {

    private static final String PATH = "src/main/java/com/acme/plugin/Main.java";
    private static final Set<String> OWN = Set.of("com.acme.plugin.Main", "com.acme.plugin.Helper", "com.acme.util.Text");

    @Test
    void acceptsItsOwnClassesByNameByImportAndQualified() {
        String source = """
                package com.acme.plugin;

                import com.acme.util.Text;
                import com.acme.util.Text.Style;

                public final class Main {
                    public String run(Helper helper) {
                        Style style = Text.plain();
                        return Helper.name() + style + new com.acme.util.Text() + Helper.Inner.VALUE;
                    }
                }
                """;
        assertDoesNotThrow(() -> PluginJavaSourcePolicy.validatePluginJavaSource(source, PATH, false, OWN));
    }

    @Test
    void refusesAClassThatIsNotOneOfThem() {
        String source = """
                package com.acme.plugin;

                import com.acme.other.Stranger;

                public final class Main {
                    public void run() {
                        Stranger.go();
                    }
                }
                """;
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> PluginJavaSourcePolicy.validatePluginJavaSource(source, PATH, false, OWN));
        assertTrue(error.getMessage().contains("com.acme.other.Stranger"), error.getMessage());
    }

    @Test
    void aFlowClassDeclaresTheClassItsEntryNames() {
        String source = "public final class Other {\n}\n";
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> PluginJavaSourcePolicy
                .validatePluginJavaSource(source, "flow/Plan.java", true, Set.of("com.npdev.generated.trusted.Plan")));
        assertTrue(error.getMessage().contains("className"), error.getMessage());
    }

    @Test
    void namesTheClassesFromWhereTheFilesSit() {
        Path root = Path.of("src");
        assertEquals(Set.of("com.acme.Main", "com.acme.util.Text"), PluginJavaSourcePolicy.ownClassNames(root,
                List.of(root.resolve("com/acme/Main.java"), root.resolve("com/acme/util/Text.java"))));
    }
}
