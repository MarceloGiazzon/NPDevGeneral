package com.npdev.kernel.security;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * B30: judges one class file against {@link ExtensionAllowList}. Everything the file names -- its parents, the types in
 * its declarations and annotations, every class, member, invokedynamic site and loadable constant of its pool -- has to
 * be the extension's own, listed, or something the compiler writes by itself.
 */
final class ExtensionAllowListCheck {

    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_NATIVE = 0x0100;
    private static final int ACC_ANNOTATION = 0x2000;

    private final ExtensionClassFile file;
    private final Set<String> ownClasses;
    /** Classes and members already reported, by this check or by the denylist before it. */
    private final Set<String> reported;
    private final Set<String> violations;

    ExtensionAllowListCheck(ExtensionClassFile file, Set<String> ownClasses, Set<String> reported, Set<String> violations) {
        this.file = file;
        this.ownClasses = ownClasses;
        this.reported = reported;
        this.violations = violations;
    }

    void run() throws IOException {
        checkDeclaredName();
        if ((file.access() & ACC_ANNOTATION) != 0) {
            violations.add("annotation type " + file.name() + " -- " + ExtensionAllowList.OWN_ANNOTATION_REFUSAL);
        }
        checkParents();
        Set<Integer> usedByBootstrapTable = checkBootstraps();
        checkConstants(usedByBootstrapTable);
        for (ExtensionClassFile.Declared member : file.declared()) {
            if ((member.access() & ACC_NATIVE) != 0) {
                violations.add("native method " + file.name() + "." + member.name()
                        + " -- an extension cannot carry native code, remove it");
            }
            if ((member.access() & ACC_STATIC) == 0 && member.name().equals("finalize")
                    && member.descriptor().equals("()V")) {
                violations.add("method " + file.name() + ".finalize() -- " + ExtensionAllowList.FINALIZER_REFUSAL);
            }
        }
        for (String descriptor : file.descriptors()) {
            checkDescriptor(descriptor);
        }
        // Whatever its access flags say: the component scan follows the annotations written on an annotation's class.
        for (String descriptor : file.annotationTypes()) {
            for (String type : ExtensionClassFile.typesIn(descriptor)) {
                if (isOwn(type)) {
                    violations.add("annotation " + type + " is one of the extension's own classes -- "
                            + ExtensionAllowList.OWN_ANNOTATION_REFUSAL);
                }
            }
        }
    }

    private void checkDeclaredName() {
        if (!ExtensionAllowList.mayBeDeclared(file.name())) {
            violations.add("class " + file.name() + " is declared in a package reserved for the platform or a library"
                    + " -- declare it in a package of your own (a controller in com.npdev.generated.plugin.<name>)");
        }
    }

    private void checkParents() {
        String parent = file.superName();
        if (parent != null) {
            checkType(parent);
            if (ExtensionAllowList.RESTRICTED_MEMBERS.containsKey(parent)) {
                violations.add("class " + parent + " may not be extended -- use the instance you are given");
            }
        }
        for (String implemented : file.interfaces()) {
            checkType(implemented);
        }
    }

    private Set<Integer> checkBootstraps() throws IOException {
        Set<Integer> used = new HashSet<>();
        for (ExtensionClassFile.Bootstrap bootstrap : file.bootstraps()) {
            used.add(bootstrap.handle());
            used.addAll(bootstrap.arguments());
            ExtensionClassFile.Constant handle = file.constant(bootstrap.handle());
            if (handle.tag() != ExtensionClassFile.METHOD_HANDLE) {
                throw new IOException("Broken bootstrap table in " + file.name());
            }
            ExtensionClassFile.MemberRef target = file.member(handle.second());
            if (handle.first() == ExtensionClassFile.REF_INVOKE_STATIC && isCompilerBootstrap(target)
                    && argumentsAreTheCompilers(target, bootstrap.arguments())) {
                continue;
            }
            if (!reported.contains(target.owner())) {
                violations.add("invokedynamic bootstrap " + target.owner() + "." + target.name()
                        + " is not one the Java compiler writes for string concatenation, records or switches"
                        + " -- call the method directly");
            }
        }
        return used;
    }

    private static boolean isCompilerBootstrap(ExtensionClassFile.MemberRef member) {
        return ExtensionAllowList.COMPILER_BOOTSTRAPS.getOrDefault(member.owner(), Set.of()).contains(member.name());
    }

    private boolean argumentsAreTheCompilers(ExtensionClassFile.MemberRef target, List<Integer> arguments)
            throws IOException {
        switch (target.owner()) {
            case "java/lang/invoke/StringConcatFactory" -> {
                for (int argument : arguments) {
                    int tag = file.constant(argument).tag();
                    if (tag != ExtensionClassFile.STRING && tag != ExtensionClassFile.INTEGER
                            && tag != ExtensionClassFile.FLOAT && tag != ExtensionClassFile.LONG
                            && tag != ExtensionClassFile.DOUBLE) {
                        return false;
                    }
                }
                return true;
            }
            case "java/lang/runtime/ObjectMethods" -> {
                // a record's equals/hashCode/toString: its own class, the component names, its own field getters
                if (arguments.size() < 2 || file.constant(arguments.get(0)).tag() != ExtensionClassFile.CLASS
                        || !file.className(arguments.get(0)).equals(file.name())
                        || file.constant(arguments.get(1)).tag() != ExtensionClassFile.STRING) {
                    return false;
                }
                for (int argument : arguments.subList(2, arguments.size())) {
                    ExtensionClassFile.Constant getter = file.constant(argument);
                    if (getter.tag() != ExtensionClassFile.METHOD_HANDLE
                            || getter.first() != ExtensionClassFile.REF_GET_FIELD
                            || !file.member(getter.second()).owner().equals(file.name())) {
                        return false;
                    }
                }
                return true;
            }
            default -> {
                // switch labels: classes, strings and ints
                for (int argument : arguments) {
                    int tag = file.constant(argument).tag();
                    if (tag != ExtensionClassFile.CLASS && tag != ExtensionClassFile.STRING
                            && tag != ExtensionClassFile.INTEGER) {
                        return false;
                    }
                }
                return true;
            }
        }
    }

    private void checkConstants(Set<Integer> usedByBootstrapTable) throws IOException {
        List<ExtensionClassFile.Constant> pool = file.pool();
        for (int index = 1; index < pool.size(); index++) {
            ExtensionClassFile.Constant constant = pool.get(index);
            if (constant == null) {
                continue;
            }
            switch (constant.tag()) {
                case ExtensionClassFile.CLASS -> checkClassConstant(file.utf8(constant.first()));
                case ExtensionClassFile.FIELD_REF, ExtensionClassFile.METHOD_REF,
                        ExtensionClassFile.INTERFACE_METHOD_REF -> checkMember(file.member(index));
                case ExtensionClassFile.INVOKE_DYNAMIC ->
                        checkDescriptor(file.utf8(file.constant(constant.second()).second()));
                case ExtensionClassFile.METHOD_TYPE -> checkDescriptor(file.utf8(constant.first()));
                case ExtensionClassFile.DYNAMIC -> violations.add("dynamic constant in " + file.name()
                        + " -- the compiler writes none for a plain extension (in a pattern switch, switch on the enum"
                        + " value itself rather than on qualified enum constants)");
                case ExtensionClassFile.METHOD_HANDLE -> {
                    if (!usedByBootstrapTable.contains(index)) {
                        violations.add("method handle constant in " + file.name() + " -- call the method directly");
                    }
                }
                default -> {
                    // numbers and text name no class
                }
            }
        }
    }

    private void checkClassConstant(String name) {
        if (name.startsWith("[")) {
            checkDescriptor(name);
        } else {
            checkType(name);
        }
    }

    private void checkMember(ExtensionClassFile.MemberRef member) {
        String owner = member.owner();
        if (owner.startsWith("[")) {
            checkDescriptor(owner); // clone() and length of an array
            return;
        }
        if (isCompilerBootstrap(member)) {
            return; // reachable only through the bootstrap table: calling one takes a Lookup, which nothing hands out
        }
        String key = owner + "." + member.name();
        // A static method reached through a subclass carries the subclass as its owner, the extension's own included.
        if (ExtensionAllowList.DENIED_STATIC_SIGNATURES.contains(member.name() + member.descriptor())) {
            report(key, "method " + key + member.descriptor() + " is not on the list -- "
                    + ExtensionRefusalHints.forMember(owner, member.name()));
        }
        if (!isOwn(owner)) {
            if (!ExtensionAllowList.allows(owner, file.name())) {
                report(owner, ExtensionAllowList.TYPE_ONLY_CLASSES.contains(owner)
                        ? "method " + key + " -- " + ExtensionRefusalHints.forClass(owner)
                        : notListed(owner));
                return; // the class is refused: its descriptor would only repeat it
            }
            Set<String> members = ExtensionAllowList.RESTRICTED_MEMBERS.get(owner);
            if (members != null && !members.contains(member.name())
                    && !members.contains(member.name() + member.descriptor())) {
                report(key, "method " + key + member.descriptor() + " is not on the list -- "
                        + ExtensionRefusalHints.forMember(owner, member.name()));
            }
            if (ExtensionAllowList.DENIED_MEMBERS.contains(key)) {
                report(key, "method " + key + " is not on the list -- " + ExtensionRefusalHints.forMember(owner, member.name()));
            }
        }
        checkDescriptor(member.descriptor());
    }

    private void checkDescriptor(String descriptor) {
        for (String type : ExtensionClassFile.typesIn(descriptor)) {
            checkType(type);
        }
    }

    private void checkType(String name) {
        if (!isOwn(name) && !ExtensionAllowList.allows(name, file.name())
                && !ExtensionAllowList.TYPE_ONLY_CLASSES.contains(name)) {
            report(name, notListed(name));
        }
    }

    private static String notListed(String name) {
        return "class " + name + " is not on the list of classes an extension may use -- "
                + ExtensionRefusalHints.forClass(name);
    }

    /** One of the extension's classes: a listed one, this one, or a class nested in either. */
    private boolean isOwn(String name) {
        if (!ExtensionAllowList.mayBeDeclared(name)) {
            return false;
        }
        String self = file.name();
        String outer = outermost(self);
        if (name.equals(self) || name.equals(outer) || name.startsWith(outer + "$") || ownClasses.contains(name)) {
            return true;
        }
        for (int at = name.indexOf('$', name.lastIndexOf('/') + 1); at > 0; at = name.indexOf('$', at + 1)) {
            if (ownClasses.contains(name.substring(0, at))) {
                return true;
            }
        }
        return false;
    }

    private static String outermost(String name) {
        int at = name.indexOf('$', name.lastIndexOf('/') + 2);
        return at < 0 ? name : name.substring(0, at);
    }

    private void report(String key, String message) {
        if (reported.add(key)) {
            violations.add(message);
        }
    }
}
