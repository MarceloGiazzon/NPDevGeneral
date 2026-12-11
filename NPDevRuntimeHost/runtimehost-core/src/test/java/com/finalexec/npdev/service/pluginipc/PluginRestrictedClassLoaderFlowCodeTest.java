package com.finalexec.npdev.service.pluginipc;

import com.npdev.generated.trusted.FlowCodeFixtures;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.2 -- the loader exception that lets a flow's author class load in the sandboxed child: by EXACT listed name, only
 * under the trusted package, and without weakening anything else the loader refuses. Each denial is paired with the same name
 * loading once listed, so a denial cannot be an artefact of a class that was never loadable.
 */
class PluginRestrictedClassLoaderFlowCodeTest {

    private static final String ECHO = FlowCodeFixtures.EchoSnapshot.class.getName();
    private static final String THROWS = FlowCodeFixtures.Throws.class.getName();
    private static final ClassLoader PARENT = PluginRestrictedClassLoaderFlowCodeTest.class.getClassLoader();

    @Test
    void aTrustedPackageClassIsDeniedWithoutTheListAndLoadsOnceItIsListed() throws Exception {
        ClassNotFoundException denied = assertThrows(ClassNotFoundException.class,
                () -> new PluginRestrictedClassLoader(PARENT).loadClass(ECHO));
        assertTrue(denied.getMessage().contains("B30"), denied.getMessage());

        Class<?> loaded = new PluginRestrictedClassLoader(PARENT, Set.of(ECHO)).loadClass(ECHO);

        assertEquals(FlowCodeFixtures.EchoSnapshot.class, loaded);
    }

    @Test
    void listingOneClassDoesNotOpenItsSiblingsInTheSamePackage() throws Exception {
        PluginRestrictedClassLoader loader = new PluginRestrictedClassLoader(PARENT, Set.of(ECHO));

        assertEquals(FlowCodeFixtures.EchoSnapshot.class, loader.loadClass(ECHO));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass(THROWS));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.npdev.generated.trusted.GeneratedActionRegistry"));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.npdev.generated.runtime.service.KernelFacade"));
    }

    @Test
    void aListDoesNotWeakenTheExistingDenylist() throws Exception {
        PluginRestrictedClassLoader loader = new PluginRestrictedClassLoader(PARENT, Set.of(ECHO));

        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("java.io.File"));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("java.net.Socket"));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("java.lang.ProcessBuilder"));
        assertThrows(ClassNotFoundException.class, () -> loader.loadClass("com.finalexec.config.ModelHolder"));
        assertEquals(String.class, loader.loadClass("java.lang.String"), "positive control: ordinary classes still load");
    }

    /**
     * PINNED LIMIT (rung 4 / S3.2, decided in S4): this loader only vets the names it is ASKED for, then lets its parent define
     * the class -- so a listed class's own references (here {@code java.io.File}) resolve in the parent and are not restricted.
     * A loader that defined the class itself would catch that (S4 experiment, JDK 17: {@code NoClassDefFoundError: java/io/File}),
     * but it only re-checks what the generation-time source policy and bytecode inspector already refuse, and it makes the
     * manifest's class list a link-time contract (a nested record needed its enclosing class loadable). Not wired; the OS sandbox
     * is the wall. If someone hardens the loader this test fails on purpose: update docs/reference/PLUGIN_SANDBOX.md with it.
     */
    @Test
    void aListedClassIsDefinedByTheParentSoItsOwnReferencesAreNotRestrictedByThisLoader() throws Exception {
        String name = FlowCodeFixtures.NamesADeniedTypeDirectly.class.getName();
        Class<?> loaded = new PluginRestrictedClassLoader(PARENT, Set.of(name)).loadClass(name);

        assertSame(PARENT, loaded.getClassLoader(), "the parent defines the class, not the restricted loader");
        Object instance = loaded.getDeclaredConstructor().newInstance();
        assertEquals("x", loaded.getMethod("execute").invoke(instance),
                "the class's own reference to java.io.File resolved unchecked");
        // the same type asked for BY NAME through this loader is refused: the veto is real, just not on the class's own links
        assertThrows(ClassNotFoundException.class, () -> new PluginRestrictedClassLoader(PARENT, Set.of(name)).loadClass("java.io.File"));
    }

    @Test
    void aNameOutsideTheTrustedPackageCannotBeListedAtAll() {
        for (String outside : new String[] {
                "java.io.File", "java.lang.Runtime", "com.finalexec.config.ModelHolder", "com.npdev.kernel.CapabilityCall",
                "com.npdev.generated.plugin.InvoiceTotals", "com.npdev.generated.runtime.KernelFacade",
                "com.npdev.generated.trusted.", "com.npdev.generated.trusted..X", "com.npdev.generated.trusted/X"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new PluginRestrictedClassLoader(PARENT, Set.of(outside)), outside);
        }
        // positive control: a nested class of the trusted package IS a listable name
        new PluginRestrictedClassLoader(PARENT, Set.of(ECHO));
    }

    @Test
    void isTrustedFlowCodeClassNameAcceptsOnlyTheGeneratedTrustedPackage() {
        assertTrue(PluginRestrictedClassLoader.isTrustedFlowCodeClassName("com.npdev.generated.trusted.RegistrarProdutoTrustedProcedure"));
        assertTrue(PluginRestrictedClassLoader.isTrustedFlowCodeClassName("com.npdev.generated.trusted.Outer$Inner"));
        assertFalse(PluginRestrictedClassLoader.isTrustedFlowCodeClassName("com.npdev.generated.trustedx.Foo"));
        assertFalse(PluginRestrictedClassLoader.isTrustedFlowCodeClassName("com.npdev.generated.trusted.sub.."));
        assertFalse(PluginRestrictedClassLoader.isTrustedFlowCodeClassName(null));
        assertFalse(PluginRestrictedClassLoader.isTrustedFlowCodeClassName(""));
    }

    @Test
    void theDenyDecisionForTheTrustedPackageIsUnchangedWhenNothingIsListed() {
        // the static decision is untouched by S3.2: a flow class is let through by the instance list, never by isDenied
        assertTrue(PluginRestrictedClassLoader.isDenied("com/npdev/generated/trusted/RegistrarProdutoTrustedProcedure"));
        assertFalse(PluginRestrictedClassLoader.isDenied("com/npdev/generated/plugin/InvoiceTotals"));
    }
}
