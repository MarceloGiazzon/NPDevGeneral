package com.npdev.generator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.npdev.generator.emitters.PluginJavaSourcePolicy;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** B30, what the review of the allowlist found: the source half of each refusal, and one false refusal. */
class PluginJavaSourcePolicyReviewTest {

    @Test
    void anAnnotationTypeOfItsOwnIsRefused() {
        refused("annotation type Live", "com/npdev/generated/plugin/p/Live", """
                package com.npdev.generated.plugin.p;

                @org.springframework.web.bind.annotation.RestController
                public @interface Live {
                }
                """);
        refused("annotation type Inner", "com/acme/Outer", """
                package com.acme;

                public class Outer {
                    @interface Inner {
                    }
                }
                """);
    }

    @Test
    void aPluginClassInTheFlowPackageIsRefusedAndAFlowClassThereIsNot() {
        refused("flow classes", "com/npdev/generated/trusted/GeneratedActionRegistry", """
                package com.npdev.generated.trusted;

                public class GeneratedActionRegistry {
                }
                """);
        assertDoesNotThrow(() -> PluginJavaSourcePolicy.validatePluginJavaSource(
                "public final class Plan {\n}\n", "flow/Plan.java", true,
                Set.of("com.npdev.generated.trusted.Plan")));
    }

    @Test
    void aClassInALibraryPackageIsRefused() {
        refused("reserved for the platform or a library", "org/slf4j/LoggerFactory", """
                package org.slf4j;

                public class LoggerFactory {
                }
                """);
        refused("reserved for the platform or a library", "com/npdev/Generated/runtime/config/Swap", """
                package com.npdev.Generated.runtime.config;

                public class Swap {
                }
                """);
    }

    @Test
    void aFinalizerIsRefused() {
        refused("finalize()", "com/acme/Late", """
                package com.acme;

                public class Late {
                    protected void finalize() {
                    }
                }
                """);
    }

    @Test
    void aVarMayReuseTheNameOfAPrintStreamOfAnotherMethod() {
        assertDoesNotThrow(() -> validate("com/acme/Names", """
                package com.acme;

                import java.io.PrintStream;

                public class Names {
                    public void first() {
                        PrintStream out = System.out;
                        out.println("a");
                    }

                    public String second() {
                        var out = new StringBuilder();
                        out.append("b");
                        return out.toString();
                    }
                }
                """));
    }

    private static void validate(String name, String source) {
        PluginJavaSourcePolicy.validatePluginJavaSource(
                source, "src/main/java/" + name + ".java", false, Set.of(name.replace('/', '.')));
    }

    private static void refused(String expected, String name, String source) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> validate(name, source));
        assertTrue(refused.getMessage().contains(expected), "expected " + expected + ", got " + refused.getMessage());
    }
}
