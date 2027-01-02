package com.npdev.generator.emitters.pluginsource.policy;

import com.npdev.kernel.security.ExtensionAllowList;
import com.npdev.kernel.security.ExtensionRefusalHints;
import com.npdev.kernel.security.UntrustedExtensionBytecodeInspector;
import com.sun.source.tree.AssertTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreeScanner;

import javax.lang.model.element.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The source half of the allowlist ({@link ExtensionAllowList}, the same list the boot gate judges the compiled classes
 * by). It runs after {@link PluginJavaSourcePolicyVisitor}, on one compilation unit, and refuses at generation what the
 * source alone can tell: an import or a name that is not listed, a member outside a class's short list, lambdas,
 * {@code assert}, native methods, and declarations the boot gate could not inspect.
 *
 * <p>The source is parsed, not attributed, so the type of an expression is unknown here. What only the compiled class
 * shows (a method of a variable declared with {@code var}, a type returned by a listed method) is refused at boot.
 */
public final class PluginJavaSourceAllowListVisitor extends TreeScanner<Void, Void> {

    private static final String FLOW_PACKAGE = "com.npdev.generated.trusted";
    private static final String SOURCE_ROOT = "src/main/java/";
    private static final Set<String> PACKAGE_ROOTS = Set.of("java", "javax", "jdk", "sun", "com", "org", "jakarta");
    /** Methods of Object: compiled against Object whatever the receiver, so a restricted class does not lose them. */
    private static final Set<String> OBJECT_METHODS = Set.of("getClass", "toString", "hashCode", "equals");

    private final List<String> violations;
    private final Set<String> ownClassNames;
    private final Set<String> declaredNames = new LinkedHashSet<>();
    private final Map<String, String> imports = new HashMap<>();
    private final List<String> wildcards = new ArrayList<>();
    /** Variables whose declared type is a restricted class, by name. */
    private final Map<String, String> restrictedVariables = new HashMap<>();
    private String packageName = "";
    private String usingClass = "";
    private final Set<String> reported = new LinkedHashSet<>();

    /**
     * @param violations    where refusals go; a class the denylist already reported is not reported twice
     * @param ownClassNames the extension's own classes, dotted
     */
    public PluginJavaSourceAllowListVisitor(List<String> violations, Set<String> ownClassNames) {
        this.violations = violations;
        this.ownClassNames = ownClassNames;
    }

    /** Checks one compilation unit. {@code relativePath} is where the emitter writes it. */
    public void check(CompilationUnitTree unit, String relativePath, boolean flowClass) {
        packageName = unit.getPackageName() != null ? unit.getPackageName().toString() : flowClass ? FLOW_PACKAGE : "";
        checkTopLevelTypes(unit, relativePath == null ? "" : relativePath.replace('\\', '/'), flowClass);
        collectDeclaredNames(unit);
        for (ImportTree importTree : unit.getImports()) {
            checkImport(importTree);
        }
        for (Tree type : unit.getTypeDecls()) {
            scan(type, null);
        }
    }

    // ---- declarations

    private void checkTopLevelTypes(CompilationUnitTree unit, String relativePath, boolean flowClass) {
        List<String> names = new ArrayList<>();
        for (Tree type : unit.getTypeDecls()) {
            if (type instanceof ClassTree declared) {
                names.add(declared.getSimpleName().toString());
            }
        }
        if (names.isEmpty()) {
            return;
        }
        String first = packageName.isEmpty() ? names.get(0) : packageName + "." + names.get(0);
        usingClass = first.replace('.', '/');
        if (names.size() > 1) {
            violations.add("a second top-level class in one file (" + names.get(1) + ") -- the boot gate inspects the"
                    + " class named after each file: give " + names.get(1) + " its own file or nest it");
        }
        if (relativePath.startsWith(SOURCE_ROOT) && relativePath.endsWith(".java")) {
            String expected = relativePath.substring(SOURCE_ROOT.length(), relativePath.length() - ".java".length());
            if (!expected.equals(usingClass)) {
                violations.add("class " + first + " does not match its file " + relativePath + " -- the package must be"
                        + " the folder and the class the file name, or the boot gate cannot inspect it");
            }
        } else if (flowClass && !ownClassNames.isEmpty() && !ownClassNames.contains(first)) {
            violations.add("class " + names.get(0) + " is not the flow's declared class -- name it as the entry's className");
        }
        if (!ExtensionAllowList.mayBeDeclared(usingClass)) {
            violations.add("class " + first + " is declared in a package reserved for the platform or a library -- declare"
                    + " it in a package of your own (a controller in com.npdev.generated.plugin.<name>)");
        } else if (!flowClass && usingClass.startsWith(ExtensionAllowList.FLOW_PACKAGE_PREFIX)) {
            violations.add("class " + first + " is declared in the package the generator writes flow classes and its own"
                    + " code into -- declare it in a package of your own");
        }
    }

    private void collectDeclaredNames(CompilationUnitTree unit) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitClass(ClassTree node, Void unused) {
                if (!node.getSimpleName().isEmpty()) {
                    declaredNames.add(node.getSimpleName().toString());
                }
                return super.visitClass(node, unused);
            }

            @Override
            public Void visitTypeParameter(TypeParameterTree node, Void unused) {
                declaredNames.add(node.getName().toString());
                return super.visitTypeParameter(node, unused);
            }
        }.scan(unit.getTypeDecls(), null);
    }

    // ---- imports

    private void checkImport(ImportTree node) {
        String qualified = node.getQualifiedIdentifier().toString();
        boolean wildcard = qualified.endsWith(".*");
        String name = wildcard ? qualified.substring(0, qualified.length() - 2) : qualified;
        if (node.isStatic()) {
            int dot = name.lastIndexOf('.');
            String owner = wildcard ? name : name.substring(0, Math.max(dot, 0));
            String member = wildcard ? "*" : name.substring(dot + 1);
            if (!isUsable(owner)) {
                refuseClass(owner);
            } else if (wildcard && restrictedMembers(owner) != null) {
                violations.add("static import " + qualified + " -- import only the members you use");
            } else if (!wildcard) {
                checkMember(owner, member);
            }
            return;
        }
        if (wildcard) {
            if (isPackage(name)) {
                wildcards.add(name);
                if (!name.startsWith("java.") && !name.startsWith("javax.") && !name.startsWith("org.w3c.")
                        && !name.startsWith("org.xml.") && !isOwnPackage(name)) {
                    violations.add("wildcard import " + qualified + " -- import the classes of a library one by one");
                }
            } else if (!isUsable(name)) {
                refuseClass(name); // the nested classes of one class
            }
            return;
        }
        imports.put(name.substring(name.lastIndexOf('.') + 1), name);
        if (!isUsable(name)) {
            refuseClass(name);
        }
    }

    /** Whether a wildcard names a package rather than a class (packages are lower case by convention). */
    private static boolean isPackage(String name) {
        String last = name.substring(name.lastIndexOf('.') + 1);
        return !last.isEmpty() && Character.isLowerCase(last.charAt(0));
    }

    private boolean isOwnPackage(String name) {
        return ownClassNames.stream().anyMatch(own -> own.startsWith(name + "."));
    }

    // ---- names

    @Override
    public Void visitIdentifier(IdentifierTree node, Void unused) {
        String name = node.getName().toString();
        if (!name.isEmpty() && Character.isUpperCase(name.charAt(0)) && !declaredNames.contains(name)
                && !imports.containsKey(name)) {
            String resolved = resolve(name);
            if (resolved != null && !isUsable(resolved)) {
                refuseClass(resolved);
            }
        }
        return super.visitIdentifier(node, unused);
    }

    /** The JDK class a simple name means, through java.lang or a wildcard import; null when it is not one. */
    private String resolve(String simpleName) {
        if (ownClassNames.contains(packageName + "." + simpleName)) {
            return null;
        }
        if (existsInJdk("java.lang." + simpleName)) {
            return "java.lang." + simpleName;
        }
        for (String wildcard : wildcards) {
            if (existsInJdk(wildcard + "." + simpleName)) {
                return wildcard + "." + simpleName;
            }
        }
        return null;
    }

    private static boolean existsInJdk(String binaryName) {
        try {
            Class.forName(binaryName, false, ClassLoader.getPlatformClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ex) {
            return false;
        }
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
        String qualifiedClass = classOfQualifiedName(node.toString());
        if (qualifiedClass != null && !isUsable(qualifiedClass)) {
            refuseClass(qualifiedClass);
        }
        checkSelectedMember(node);
        return super.visitMemberSelect(node, unused);
    }

    /** {@code java.util.Map.Entry} out of {@code java.util.Map.Entry.comparingByKey}; null when no class is named. */
    private static String classOfQualifiedName(String text) {
        String[] parts = text.split("\\.");
        if (parts.length < 2 || !PACKAGE_ROOTS.contains(parts[0]) || text.indexOf('(') >= 0 || text.indexOf('<') >= 0) {
            return null;
        }
        StringBuilder name = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isEmpty() && Character.isUpperCase(parts[i].charAt(0))) {
                name.append('.').append(parts[i]);
                for (int j = i + 1; j < parts.length && existsInJdk(name + "$" + parts[j]); j++) {
                    name.append('$').append(parts[j]);
                }
                return name.toString().replace('$', '.');
            }
            name.append('.').append(parts[i]);
        }
        return null;
    }

    private void checkSelectedMember(MemberSelectTree node) {
        String qualifier = node.getExpression().toString();
        String member = node.getIdentifier().toString();
        if (member.equals("class")) {
            return;
        }
        if (qualifier.equals("System.out") || qualifier.equals("System.err")
                || qualifier.equals("java.lang.System.out") || qualifier.equals("java.lang.System.err")) {
            checkMember("java.io.PrintStream", member);
            return;
        }
        String variableType = restrictedVariables.get(qualifier.startsWith("this.") ? qualifier.substring(5) : qualifier);
        if (variableType != null) {
            checkMember(variableType, member);
            return;
        }
        String owner = qualifiedOwner(qualifier);
        // System is the denylist visitor's, which has reported it already.
        if (owner != null && !owner.equals("java.lang.System")) {
            checkMember(owner, member);
        }
    }

    /** The class a qualifier names, when it names one: a simple name or a qualified one. */
    private String qualifiedOwner(String qualifier) {
        if (qualifier.indexOf('.') < 0) {
            if (qualifier.isEmpty() || !Character.isUpperCase(qualifier.charAt(0)) || declaredNames.contains(qualifier)) {
                return null;
            }
            String imported = imports.get(qualifier);
            return imported != null ? imported : resolve(qualifier);
        }
        return classOfQualifiedName(qualifier);
    }

    /** A member of a usable class: refused when the class is restricted and does not list it, or the member is denied. */
    private void checkMember(String owner, String member) {
        Set<String> listed = restrictedMembers(owner);
        String internal = owner.replace('.', '/');
        if (UntrustedExtensionBytecodeInspector.FORBIDDEN_MEMBERS.contains(internal + "." + member)) {
            return; // the denylist visitor's
        }
        boolean outsideList = listed != null && !OBJECT_METHODS.contains(member)
                && listed.stream().noneMatch(entry -> entry.equals(member) || entry.startsWith(member + "("));
        if (outsideList || ExtensionAllowList.DENIED_MEMBERS.contains(internal + "." + member)) {
            report(owner + "." + member, "method " + owner + "." + member + " is not on the list -- "
                    + ExtensionRefusalHints.forMember(internal, member));
        }
    }

    private static Set<String> restrictedMembers(String dottedClass) {
        return ExtensionAllowList.RESTRICTED_MEMBERS.get(dottedClass.replace('.', '/'));
    }

    @Override
    public Void visitVariable(VariableTree node, Void unused) {
        // a "var" has no type here: forget what another variable of the same name was (the boot gate checks the member)
        Tree type = node.getType();
        String owner = type == null ? null : qualifiedOwner(type.toString());
        if (owner != null && restrictedMembers(owner) != null) {
            restrictedVariables.put(node.getName().toString(), owner);
        } else {
            restrictedVariables.remove(node.getName().toString());
        }
        return super.visitVariable(node, unused);
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void unused) {
        String owner = qualifiedOwner(node.getIdentifier().toString());
        if (owner != null && restrictedMembers(owner) != null && !owner.equals("java.io.PrintStream")) {
            report("new " + owner, "constructor of " + owner + " is not on the list -- "
                    + ExtensionRefusalHints.forClass(owner.replace('.', '/')));
        }
        return super.visitNewClass(node, unused);
    }

    @Override
    public Void visitClass(ClassTree node, Void unused) {
        if (node.getKind() == Tree.Kind.ANNOTATION_TYPE) {
            report("annotation " + node.getSimpleName(), "annotation type " + node.getSimpleName() + " -- "
                    + ExtensionAllowList.OWN_ANNOTATION_REFUSAL);
        }
        if (node.getExtendsClause() != null) {
            String owner = qualifiedOwner(node.getExtendsClause().toString());
            if (owner != null && restrictedMembers(owner) != null && !owner.equals("java.io.PrintStream")) {
                report("extends " + owner, "superclass " + owner + " may not be extended -- use the instance you are given");
            }
        }
        return super.visitClass(node, unused);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
        // the one restricted factory method has overloads that take a class loader or a class name
        String select = node.getMethodSelect().toString();
        if (select.endsWith("DocumentBuilderFactory.newInstance") && !node.getArguments().isEmpty()) {
            report(select, "method " + select + " with arguments is not on the list -- call newInstance() without any");
        }
        return super.visitMethodInvocation(node, unused);
    }

    // ---- constructs the boot gate refuses in compiled form

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) {
        report("lambda", "lambda -- lambdas and method references are not supported: write a loop or an anonymous class");
        return super.visitLambdaExpression(node, unused);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void unused) {
        report("method reference", "method reference " + node.getQualifierExpression() + "::" + node.getName()
                + " -- lambdas and method references are not supported: write a loop or an anonymous class");
        return super.visitMemberReference(node, unused);
    }

    @Override
    public Void visitAssert(AssertTree node, Void unused) {
        report("assert", "assert -- it asks for the class of your class: throw an IllegalStateException instead");
        return super.visitAssert(node, unused);
    }

    @Override
    public Void visitMethod(MethodTree node, Void unused) {
        if (node.getModifiers().getFlags().contains(Modifier.NATIVE)) {
            report("native " + node.getName(), "native method " + node.getName()
                    + " -- an extension cannot carry native code, remove it");
        }
        if (node.getName().contentEquals("finalize") && node.getParameters().isEmpty()
                && !node.getModifiers().getFlags().contains(Modifier.STATIC)) {
            report("finalize", "method finalize() -- " + ExtensionAllowList.FINALIZER_REFUSAL);
        }
        return super.visitMethod(node, unused);
    }

    // ---- shared

    private boolean isUsable(String dotted) {
        String[] parts = dotted.split("\\.");
        // java.util.Map.Entry may be java/util/Map$Entry: try the nesting from the right
        for (int nested = 0; nested < parts.length; nested++) {
            String candidate = String.join("/", List.of(parts).subList(0, parts.length - nested));
            for (int i = parts.length - nested; i < parts.length; i++) {
                candidate = candidate + "$" + parts[i];
            }
            String own = candidate.replace('/', '.');
            int dollar = own.indexOf('$');
            if (ownClassNames.contains(dollar < 0 ? own : own.substring(0, dollar))
                    || ExtensionAllowList.allows(candidate, usingClass)
                    || (candidate.equals("java/lang/Class"))) {
                return true;
            }
        }
        return false;
    }

    private void refuseClass(String dotted) {
        String simple = dotted.substring(dotted.lastIndexOf('.') + 1);
        // the denylist visitor names JDK classes by their simple name; a library's Files is not java.nio.file.Files
        boolean jdk = dotted.startsWith("java.") || dotted.startsWith("javax.");
        boolean already = violations.stream()
                .anyMatch(text -> text.contains(dotted + " ") || (jdk && text.contains(" " + simple + " --")));
        if (!already) {
            report(dotted, "class " + dotted + " is not on the list of classes an extension may use -- "
                    + ExtensionRefusalHints.forClass(dotted.replace('.', '/')));
        }
    }

    private void report(String key, String message) {
        if (reported.add(key)) {
            violations.add(message);
        }
    }
}
