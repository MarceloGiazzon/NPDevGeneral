package com.npdev.kernel.security;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What to write instead of a refused reference. Both admission gates (generation and boot) end their message with one
 * of these, so a refusal always names the class and a way forward.
 */
public final class ExtensionRefusalHints {

    private static final String NOT_LISTED =
            "not something an extension may use, see docs/reference/PLUGIN_SANDBOX.md for what it may";

    private static final String CONTENT_AS_ARGUMENT =
            "an extension has no file access: take the content as a byte[] or String argument and return the result";

    private static final String NO_REFLECTION =
            "no reflection: call the method directly, and catch the specific exception type instead of asking for its class";

    private static final String CONFIGURATION_AS_ARGUMENT = "pass the configuration values as arguments";

    private static final String MACHINE = "an extension cannot read or manage the machine it runs on, remove it";

    private static final String NO_PROCESSES = "an extension cannot start, inspect or stop processes, remove it";

    private static final String LISTED_GUAVA =
            "this Guava class reaches files, reflection, the network or threads: use com.google.common.hash, base,"
                    + " collect, primitives or math";

    private static final String NO_PROVIDERS =
            "a provider would run inside the platform's own code for everyone, remove it";

    private static final String PARSE_BYTES =
            "parse the bytes you were given with DocumentBuilder.parse(InputStream) over a ByteArrayInputStream";

    private static final String BUILD_TEXT = "build the text with StringBuilder and return it";

    private static final String HASH =
            "hash with com.google.common.hash.Hashing (declare Guava as a library of the capability)";

    private static final String ONE_THREAD =
            "an extension method runs on one thread and returns: use plain collections and java.util.concurrent.atomic";

    /** First prefix that matches wins, so a narrower entry goes before a wider one. */
    private static final Map<String, String> BY_PREFIX = new LinkedHashMap<>();

    static {
        BY_PREFIX.put("java/io/PrintStream", "use print, println, printf or format on System.out or System.err, or build"
                + " the text with StringBuilder");
        BY_PREFIX.put("java/io/", CONTENT_AS_ARGUMENT
                + " (java.io.ByteArrayInputStream and ByteArrayOutputStream are allowed)");
        BY_PREFIX.put("java/nio/file/", CONTENT_AS_ARGUMENT);
        BY_PREFIX.put("java/net/",
                "an extension has no network access: make the call with a capability declared in the model and pass the answer in");
        BY_PREFIX.put("java/lang/reflect/", NO_REFLECTION);
        BY_PREFIX.put("java/lang/Class", NO_REFLECTION);
        BY_PREFIX.put("java/lang/invoke/LambdaMetafactory",
                "lambdas and method references are not supported: write a loop or an anonymous class");
        BY_PREFIX.put("java/lang/invoke/", NO_REFLECTION);
        BY_PREFIX.put("javax/script/", "write the logic in Java or as model expressions");
        BY_PREFIX.put("sun/", "use the public java.* API");
        BY_PREFIX.put("jdk/", "use the public java.* API");
        BY_PREFIX.put("java/beans/", "read and write the fields or Map entries directly");
        BY_PREFIX.put("java/lang/management/", MACHINE);
        BY_PREFIX.put("javax/management/", MACHINE);
        BY_PREFIX.put("com/sun/management/", MACHINE);
        BY_PREFIX.put("java/util/logging/", "write with System.out.println, which goes to the app log");
        BY_PREFIX.put("java/lang/System$Logger", "write with System.out.println, which goes to the app log");
        BY_PREFIX.put("java/lang/System/Logger", "write with System.out.println, which goes to the app log");
        BY_PREFIX.put("java/util/zip/", "compression is not available to an extension, return the plain content");
        BY_PREFIX.put("java/util/jar/", "compression is not available to an extension, return the plain content");
        BY_PREFIX.put("java/sql/", "take the records as arguments and save them through the flow (ctx.saveMany or model steps)");
        BY_PREFIX.put("javax/sql/", "take the records as arguments and save them through the flow (ctx.saveMany or model steps)");
        BY_PREFIX.put("javax/naming/", CONFIGURATION_AS_ARGUMENT);
        BY_PREFIX.put("java/util/prefs/", CONFIGURATION_AS_ARGUMENT);
        BY_PREFIX.put("java/lang/Process", NO_PROCESSES);
        BY_PREFIX.put("java/lang/Runtime", NO_PROCESSES);
        BY_PREFIX.put("java/util/Formatter", "use String.format");
        BY_PREFIX.put("java/lang/System",
                "only System.out, System.err, currentTimeMillis, nanoTime, arraycopy, identityHashCode and lineSeparator");
        BY_PREFIX.put("java/lang/Thread", ONE_THREAD);
        BY_PREFIX.put("java/util/concurrent/", ONE_THREAD);
        BY_PREFIX.put("java/util/Timer", "an extension cannot schedule work: schedule it with a flow in the model");
        BY_PREFIX.put("java/util/ServiceLoader", "create the object with new");
        BY_PREFIX.put("java/util/Scanner", "split the String you were given (String.split or java.util.regex.Pattern)");
        BY_PREFIX.put("java/util/ResourceBundle", "pass the texts as arguments");
        BY_PREFIX.put("java/util/stream/", "streams are not available: write a loop");
        BY_PREFIX.put("java/util/spi/", NO_PROVIDERS);
        BY_PREFIX.put("java/text/spi/", NO_PROVIDERS);
        BY_PREFIX.put("java/nio/charset/spi/", NO_PROVIDERS);
        BY_PREFIX.put("java/nio/", "use String, byte[] and java.nio.charset.StandardCharsets");
        BY_PREFIX.put("java/security/", HASH);
        BY_PREFIX.put("javax/crypto/", HASH);
        BY_PREFIX.put("java/awt/", "an extension has no screen or clipboard; it may read an image with"
                + " ImageIO.read(InputStream) and read the pixels of the BufferedImage");
        BY_PREFIX.put("javax/imageio/", "read an image with ImageIO.read(new ByteArrayInputStream(bytes)), nothing else");
        BY_PREFIX.put("org/w3c/dom/ls/", BUILD_TEXT);
        BY_PREFIX.put("org/w3c/dom/bootstrap/", PARSE_BYTES);
        BY_PREFIX.put("org/w3c/dom/DOMConfiguration", PARSE_BYTES);
        BY_PREFIX.put("javax/xml/transform/", BUILD_TEXT);
        BY_PREFIX.put("javax/xml/", PARSE_BYTES);
        BY_PREFIX.put("org/xml/", PARSE_BYTES);
        BY_PREFIX.put("com/google/common/io/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/common/reflect/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/common/net/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/common/util/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/common/eventbus/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/common/cache/", LISTED_GUAVA);
        BY_PREFIX.put("com/google/", "only the listed Guava classes of hash, base, collect, primitives and math");
        BY_PREFIX.put("org/springframework/", "only the web annotations, ResponseEntity and its types, in a"
                + " plugin:java-controller class under com.npdev.generated.plugin");
        BY_PREFIX.put("com/fasterxml/", "return Maps and Lists, the platform writes the JSON");
        BY_PREFIX.put("org/slf4j/", "write with System.out.println, which goes to the app log");
        BY_PREFIX.put("com/finalexec/", "the platform's classes are not for extensions: use the arguments you were given");
        for (String platform : new String[] {"kernel/", "adapters/", "runtime/", "dsl/", "generator/", "generated/"}) {
            BY_PREFIX.put("com/npdev/" + platform,
                    "the platform's classes are not for extensions: use the arguments and the flow context");
        }
        BY_PREFIX.put("java/lang/ClassLoader", "create the object with new");
    }

    private ExtensionRefusalHints() {
    }

    /** The way forward for a refused class, given in internal form ({@code java/util/Formatter}). */
    public static String forClass(String internalName) {
        for (Map.Entry<String, String> entry : BY_PREFIX.entrySet()) {
            if (internalName.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return NOT_LISTED;
    }

    /** The way forward for a refused member of a class the extension may otherwise use. */
    public static String forMember(String internalOwner, String member) {
        if (member.equals("getInteger") || member.equals("getLong") || member.equals("getBoolean")) {
            return "it reads a system property: parse an argument instead (Integer.parseInt, Boolean.parseBoolean)";
        }
        if (member.equals("setDefault")) {
            return "it changes the default of every extension in the worker: pass the Locale or ZoneId to the call";
        }
        return forClass(internalOwner);
    }
}
