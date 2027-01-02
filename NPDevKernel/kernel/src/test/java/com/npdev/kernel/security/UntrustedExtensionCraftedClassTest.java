package com.npdev.kernel.security;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30: class files javac does not write. The gate judges the compiled form, so a hand-made class must not reach a method
 * handle through a dynamic constant, a loadable handle or a bootstrap of its own.
 */
class UntrustedExtensionCraftedClassTest {

    private static final int REF_GET_FIELD = 1;
    private static final int REF_INVOKE_VIRTUAL = 5;
    private static final int REF_INVOKE_STATIC = 6;
    private static final String CONCAT = "java/lang/invoke/StringConcatFactory";
    private static final String CONCAT_DESCRIPTOR = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;";

    private final UntrustedExtensionBytecodeInspector inspector = new UntrustedExtensionBytecodeInspector();

    @Test
    void acceptsAConcatenationAsTheCompilerWritesIt() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_STATIC,
                bytes.methodRef(CONCAT, "makeConcatWithConstants", CONCAT_DESCRIPTOR));
        bytes.bootstrap(handle, bytes.string("a\u0001"));
        bytes.invokeDynamic(0, "makeConcatWithConstants", "(Ljava/lang/String;)Ljava/lang/String;");
        List<String> violations = violations(bytes);
        assertTrue(violations.isEmpty(), "" + violations);
    }

    @Test
    void refusesALoadableMethodHandle() throws IOException {
        ClassBytes bytes = new ClassBytes();
        bytes.methodHandle(REF_INVOKE_STATIC, bytes.methodRef("java/lang/Math", "abs", "(I)I"));
        refused(bytes, "method handle constant");
    }

    @Test
    void refusesADynamicConstant() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_STATIC, bytes.methodRef("java/lang/invoke/ConstantBootstraps", "invoke",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;"
                        + "[Ljava/lang/Object;)Ljava/lang/Object;"));
        int target = bytes.methodHandle(REF_INVOKE_STATIC, bytes.methodRef("java/lang/Math", "abs", "(I)I"));
        bytes.bootstrap(handle, target);
        bytes.dynamic(0, "value", "Ljava/lang/Object;");
        refused(bytes, "dynamic constant");
    }

    @Test
    void refusesABootstrapOfTheClassItself() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_STATIC, bytes.methodRef("evil/Own", "bootstrap", "()V"));
        bytes.bootstrap(handle);
        bytes.invokeDynamic(0, "run", "()V");
        refused(bytes, "invokedynamic bootstrap");
    }

    @Test
    void refusesACompilerBootstrapCalledWithArgumentsTheCompilerNeverPasses() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_STATIC,
                bytes.methodRef(CONCAT, "makeConcatWithConstants", CONCAT_DESCRIPTOR));
        bytes.bootstrap(handle, bytes.string("a"), bytes.clazz("java/lang/String"));
        bytes.invokeDynamic(0, "makeConcatWithConstants", "()Ljava/lang/String;");
        refused(bytes, "invokedynamic bootstrap");
    }

    @Test
    void refusesARecordBootstrapThatReadsAnotherClass() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_STATIC,
                bytes.methodRef("java/lang/runtime/ObjectMethods", "bootstrap", "()V"));
        int getter = bytes.methodHandle(REF_GET_FIELD, bytes.fieldRef("java/lang/Integer", "value", "I"));
        bytes.bootstrap(handle, bytes.clazz("evil/Own"), bytes.string("value"), getter);
        bytes.invokeDynamic(0, "toString", "(Levil/Own;)Ljava/lang/String;");
        refused(bytes, "invokedynamic bootstrap");
    }

    @Test
    void refusesACompilerBootstrapReachedAnotherWay() throws IOException {
        ClassBytes bytes = new ClassBytes();
        int handle = bytes.methodHandle(REF_INVOKE_VIRTUAL,
                bytes.methodRef(CONCAT, "makeConcatWithConstants", CONCAT_DESCRIPTOR));
        bytes.bootstrap(handle, bytes.string("a"));
        bytes.invokeDynamic(0, "makeConcatWithConstants", "()Ljava/lang/String;");
        refused(bytes, "invokedynamic bootstrap");
    }

    private void refused(ClassBytes bytes, String expected) throws IOException {
        List<String> violations = violations(bytes);
        assertTrue(violations.stream().anyMatch(v -> v.contains(expected)), "expected " + expected + ", got " + violations);
    }

    private List<String> violations(ClassBytes bytes) throws IOException {
        return inspector.inspect(new ByteArrayInputStream(bytes.build("evil/Own")), "evil/Own.class").violations();
    }

    /** Just enough of a class file: a constant pool, a class with no members, and a bootstrap table. */
    private static final class ClassBytes {
        private final ByteArrayOutputStream poolBytes = new ByteArrayOutputStream();
        private final DataOutputStream pool = new DataOutputStream(poolBytes);
        private final List<int[]> bootstraps = new ArrayList<>();
        private int next = 1;

        int utf8(String text) throws IOException {
            pool.writeByte(1);
            pool.writeUTF(text);
            return next++;
        }

        int clazz(String name) throws IOException {
            return single(7, utf8(name));
        }

        int string(String value) throws IOException {
            return single(8, utf8(value));
        }

        int methodRef(String owner, String name, String descriptor) throws IOException {
            return pair(10, clazz(owner), pair(12, utf8(name), utf8(descriptor)));
        }

        int fieldRef(String owner, String name, String descriptor) throws IOException {
            return pair(9, clazz(owner), pair(12, utf8(name), utf8(descriptor)));
        }

        int methodHandle(int kind, int reference) throws IOException {
            pool.writeByte(15);
            pool.writeByte(kind);
            pool.writeShort(reference);
            return next++;
        }

        int dynamic(int bootstrap, String name, String descriptor) throws IOException {
            return pair(17, bootstrap, pair(12, utf8(name), utf8(descriptor)));
        }

        int invokeDynamic(int bootstrap, String name, String descriptor) throws IOException {
            return pair(18, bootstrap, pair(12, utf8(name), utf8(descriptor)));
        }

        void bootstrap(int handle, int... arguments) {
            int[] entry = new int[arguments.length + 1];
            entry[0] = handle;
            System.arraycopy(arguments, 0, entry, 1, arguments.length);
            bootstraps.add(entry);
        }

        byte[] build(String name) throws IOException {
            int thisClass = clazz(name);
            int superClass = clazz("java/lang/Object");
            int attribute = utf8("BootstrapMethods");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            DataOutputStream table = new DataOutputStream(body);
            table.writeShort(bootstraps.size());
            for (int[] entry : bootstraps) {
                table.writeShort(entry[0]);
                table.writeShort(entry.length - 1);
                for (int i = 1; i < entry.length; i++) {
                    table.writeShort(entry[i]);
                }
            }
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(result);
            out.writeInt(0xCAFEBABE);
            out.writeShort(0);
            out.writeShort(61);
            out.writeShort(next);
            out.write(poolBytes.toByteArray());
            out.writeShort(0x21);
            out.writeShort(thisClass);
            out.writeShort(superClass);
            out.writeShort(0); // interfaces
            out.writeShort(0); // fields
            out.writeShort(0); // methods
            out.writeShort(1); // attributes
            out.writeShort(attribute);
            out.writeInt(body.size());
            out.write(body.toByteArray());
            return result.toByteArray();
        }

        private int single(int tag, int first) throws IOException {
            pool.writeByte(tag);
            pool.writeShort(first);
            return next++;
        }

        private int pair(int tag, int first, int second) throws IOException {
            pool.writeByte(tag);
            pool.writeShort(first);
            pool.writeShort(second);
            return next++;
        }
    }
}
