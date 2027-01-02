package com.npdev.kernel.security;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The parts of a class file the admission gate judges: the constant pool, the class's own name and parents, what it
 * declares, its bootstrap table and every type named by a descriptor, a generic signature or an annotation.
 */
final class ExtensionClassFile {

    static final int INTEGER = 3;
    static final int FLOAT = 4;
    static final int LONG = 5;
    static final int DOUBLE = 6;
    static final int CLASS = 7;
    static final int STRING = 8;
    static final int FIELD_REF = 9;
    static final int METHOD_REF = 10;
    static final int INTERFACE_METHOD_REF = 11;
    static final int NAME_AND_TYPE = 12;
    static final int METHOD_HANDLE = 15;
    static final int METHOD_TYPE = 16;
    static final int DYNAMIC = 17;
    static final int INVOKE_DYNAMIC = 18;

    static final int REF_GET_FIELD = 1;
    static final int REF_INVOKE_STATIC = 6;

    private static final int MAGIC = 0xCAFEBABE;

    /** One constant-pool slot: its tag, up to two indexes (or a kind and an index), and the text of a Utf8 slot. */
    record Constant(int tag, int first, int second, String text) {
    }

    record Declared(String name, String descriptor, int access) {
    }

    record Bootstrap(int handle, List<Integer> arguments) {
    }

    record MemberRef(String owner, String name, String descriptor) {
    }

    private final List<Constant> pool = new ArrayList<>();
    private final List<Declared> declared = new ArrayList<>();
    private final List<Bootstrap> bootstraps = new ArrayList<>();
    private final Set<String> descriptors = new LinkedHashSet<>();
    private final Set<String> annotationTypes = new LinkedHashSet<>();
    private String name = "";
    private String superName;
    private int access;
    private final List<String> interfaces = new ArrayList<>();

    List<Constant> pool() {
        return pool;
    }

    List<Declared> declared() {
        return declared;
    }

    List<Bootstrap> bootstraps() {
        return bootstraps;
    }

    /** Descriptors and signatures of what the class declares, plus annotation types and their values. */
    Set<String> descriptors() {
        return descriptors;
    }

    /** Descriptors of every annotation worn by the class, its members or their parameters. */
    Set<String> annotationTypes() {
        return annotationTypes;
    }

    String name() {
        return name;
    }

    /** The class's own access flags (JVMS 4.1). */
    int access() {
        return access;
    }

    String superName() {
        return superName;
    }

    List<String> interfaces() {
        return interfaces;
    }

    /** Every Utf8 constant. */
    List<String> texts() {
        List<String> texts = new ArrayList<>();
        for (Constant constant : pool) {
            if (constant != null && constant.text() != null) {
                texts.add(constant.text());
            }
        }
        return texts;
    }

    /** The name of every CONSTANT_Class (an array type keeps its descriptor form). */
    Set<String> classNames() throws IOException {
        Set<String> names = new LinkedHashSet<>();
        for (int index = 1; index < pool.size(); index++) {
            if (pool.get(index) != null && pool.get(index).tag() == CLASS) {
                names.add(className(index));
            }
        }
        return names;
    }

    /** Every field, method and interface-method reference. */
    List<MemberRef> memberRefs() throws IOException {
        List<MemberRef> refs = new ArrayList<>();
        for (int index = 1; index < pool.size(); index++) {
            Constant constant = pool.get(index);
            if (constant != null && (constant.tag() == FIELD_REF || constant.tag() == METHOD_REF
                    || constant.tag() == INTERFACE_METHOD_REF)) {
                refs.add(member(index));
            }
        }
        return refs;
    }

    Constant constant(int index) throws IOException {
        if (index <= 0 || index >= pool.size() || pool.get(index) == null) {
            throw new IOException("Broken constant pool index " + index + " in " + name);
        }
        return pool.get(index);
    }

    String utf8(int index) throws IOException {
        String text = constant(index).text();
        if (text == null) {
            throw new IOException("Constant " + index + " is not text in " + name);
        }
        return text;
    }

    String className(int index) throws IOException {
        Constant constant = constant(index);
        if (constant.tag() != CLASS) {
            throw new IOException("Constant " + index + " is not a class in " + name);
        }
        return utf8(constant.first());
    }

    MemberRef member(int index) throws IOException {
        Constant ref = constant(index);
        if (ref.tag() != FIELD_REF && ref.tag() != METHOD_REF && ref.tag() != INTERFACE_METHOD_REF) {
            throw new IOException("Constant " + index + " is not a member reference in " + name);
        }
        Constant nameAndType = constant(ref.second());
        return new MemberRef(className(ref.first()), utf8(nameAndType.first()), utf8(nameAndType.second()));
    }

    static ExtensionClassFile read(InputStream source, String displayName) throws IOException {
        ExtensionClassFile file = new ExtensionClassFile();
        try (DataInputStream data = new DataInputStream(source)) {
            if (data.readInt() != MAGIC) {
                throw new IOException("Not a Java class file: " + displayName);
            }
            data.readUnsignedShort();
            data.readUnsignedShort();
            file.readPool(data, displayName);
            file.access = data.readUnsignedShort();
            file.name = file.className(data.readUnsignedShort());
            int superIndex = data.readUnsignedShort();
            file.superName = superIndex == 0 ? null : file.className(superIndex);
            for (int i = data.readUnsignedShort(); i > 0; i--) {
                file.interfaces.add(file.className(data.readUnsignedShort()));
            }
            file.readDeclared(data); // fields
            file.readDeclared(data); // methods
            file.readAttributes(data);
        }
        return file;
    }

    private void readPool(DataInputStream data, String displayName) throws IOException {
        int count = data.readUnsignedShort();
        pool.add(null); // pool indices are 1-based
        while (pool.size() < count) {
            int tag = data.readUnsignedByte();
            switch (tag) {
                case 1 -> pool.add(new Constant(tag, 0, 0, data.readUTF()));
                case INTEGER, FLOAT -> {
                    data.readInt();
                    pool.add(new Constant(tag, 0, 0, null));
                }
                case LONG, DOUBLE -> {
                    data.readLong();
                    pool.add(new Constant(tag, 0, 0, null));
                    pool.add(null); // long and double take two slots
                }
                case CLASS, STRING, METHOD_TYPE, 19, 20 -> pool.add(new Constant(tag, data.readUnsignedShort(), 0, null));
                case FIELD_REF, METHOD_REF, INTERFACE_METHOD_REF, NAME_AND_TYPE, DYNAMIC, INVOKE_DYNAMIC ->
                        pool.add(new Constant(tag, data.readUnsignedShort(), data.readUnsignedShort(), null));
                case METHOD_HANDLE -> pool.add(new Constant(tag, data.readUnsignedByte(), data.readUnsignedShort(), null));
                default -> throw new IOException("Unsupported constant pool tag " + tag + " in " + displayName);
            }
        }
    }

    private void readDeclared(DataInputStream data) throws IOException {
        for (int i = data.readUnsignedShort(); i > 0; i--) {
            int access = data.readUnsignedShort();
            String memberName = utf8(data.readUnsignedShort());
            String descriptor = utf8(data.readUnsignedShort());
            declared.add(new Declared(memberName, descriptor, access));
            descriptors.add(descriptor);
            readAttributes(data);
        }
    }

    private void readAttributes(DataInputStream data) throws IOException {
        for (int i = data.readUnsignedShort(); i > 0; i--) {
            String attribute = utf8(data.readUnsignedShort());
            byte[] body = new byte[data.readInt()];
            data.readFully(body);
            readAttribute(attribute, new DataInputStream(new ByteArrayInputStream(body)));
        }
    }

    private void readAttribute(String attribute, DataInputStream body) throws IOException {
        switch (attribute) {
            case "Signature" -> descriptors.add(utf8(body.readUnsignedShort()));
            case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" -> readAnnotations(body);
            case "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                for (int i = body.readUnsignedByte(); i > 0; i--) {
                    readAnnotations(body);
                }
            }
            case "AnnotationDefault" -> readElementValue(body, 0);
            case "Record" -> {
                for (int i = body.readUnsignedShort(); i > 0; i--) {
                    body.readUnsignedShort();
                    descriptors.add(utf8(body.readUnsignedShort()));
                    readAttributes(body);
                }
            }
            case "BootstrapMethods" -> {
                for (int i = body.readUnsignedShort(); i > 0; i--) {
                    int handle = body.readUnsignedShort();
                    List<Integer> arguments = new ArrayList<>();
                    for (int j = body.readUnsignedShort(); j > 0; j--) {
                        arguments.add(body.readUnsignedShort());
                    }
                    bootstraps.add(new Bootstrap(handle, arguments));
                }
            }
            default -> {
                // code, line numbers and debug tables name nothing that is not in the constant pool
            }
        }
    }

    private void readAnnotations(DataInputStream body) throws IOException {
        for (int i = body.readUnsignedShort(); i > 0; i--) {
            readAnnotation(body, 0);
        }
    }

    private void readAnnotation(DataInputStream body, int depth) throws IOException {
        String type = utf8(body.readUnsignedShort());
        annotationTypes.add(type);
        descriptors.add(type);
        for (int i = body.readUnsignedShort(); i > 0; i--) {
            body.readUnsignedShort();
            readElementValue(body, depth);
        }
    }

    private void readElementValue(DataInputStream body, int depth) throws IOException {
        if (depth > 16) {
            throw new IOException("Annotation nested too deeply in " + name);
        }
        int tag = body.readUnsignedByte();
        switch (tag) {
            case 'e' -> {
                descriptors.add(utf8(body.readUnsignedShort()));
                body.readUnsignedShort();
            }
            case 'c' -> descriptors.add(utf8(body.readUnsignedShort()));
            case '@' -> readAnnotation(body, depth + 1);
            case '[' -> {
                for (int i = body.readUnsignedShort(); i > 0; i--) {
                    readElementValue(body, depth + 1);
                }
            }
            default -> body.readUnsignedShort();
        }
    }

    /** Class names (internal form) named by a descriptor or a generic signature. */
    static Set<String> typesIn(String descriptor) {
        Set<String> types = new LinkedHashSet<>();
        new SignatureReader(descriptor, types).read();
        return types;
    }

    /** Walks the descriptor/signature grammar of JVMS 4.7.9.1, so a type variable or parameter name is never a class. */
    private static final class SignatureReader {
        private final String text;
        private final Set<String> types;
        private int at;

        private SignatureReader(String text, Set<String> types) {
            this.text = text;
            this.types = types;
        }

        private void read() {
            if (peek() == '<') { // formal type parameters: <Name:Bound:Bound...>
                at++;
                while (at < text.length() && peek() != '>') {
                    while (at < text.length() && peek() != ':') {
                        at++;
                    }
                    while (peek() == ':') {
                        at++;
                        if (peek() == 'L' || peek() == 'T' || peek() == '[') {
                            type();
                        }
                    }
                }
                at++;
            }
            while (at < text.length()) {
                char next = peek();
                if (next == '(' || next == ')' || next == '^') {
                    at++;
                } else {
                    type();
                }
            }
        }

        private void type() {
            char kind = text.charAt(at++);
            if (kind == 'T') {
                while (at < text.length() && text.charAt(at++) != ';') {
                    // a type variable's name
                }
            } else if (kind == 'L') {
                classType();
            }
            // '[' is followed by its element type, which the caller's loop reads; base types are one letter
        }

        private void classType() {
            StringBuilder className = new StringBuilder();
            while (at < text.length()) {
                char next = text.charAt(at++);
                if (next == ';') {
                    break;
                }
                if (next == '<') {
                    types.add(className.toString());
                    while (at < text.length() && peek() != '>') {
                        if (peek() == '*' || peek() == '+' || peek() == '-') {
                            at++;
                        } else {
                            type();
                            while (at < text.length() && text.charAt(at - 1) == '[') {
                                type();
                            }
                        }
                    }
                    at++;
                } else if (next == '.') {
                    className.append('$'); // Outer<..>.Inner
                } else {
                    className.append(next);
                }
            }
            types.add(className.toString());
        }

        private char peek() {
            return at < text.length() ? text.charAt(at) : 0;
        }
    }
}
