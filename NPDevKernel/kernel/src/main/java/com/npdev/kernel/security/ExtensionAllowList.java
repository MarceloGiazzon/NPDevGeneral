package com.npdev.kernel.security;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * B30: what a third-party Java extension may use. This list is the admission rule of both gates; anything not on it is
 * refused, including what a later Java adds. It is a list of CLASSES, not packages: letting {@code java.util} in as a
 * whole would bring Formatter, Scanner, Timer and ServiceLoader with it. Names are in internal form
 * ({@code java/util/Map$Entry}).
 *
 * <p>Adding a class here is a security decision: read every method of it, and of its superclasses, for a way to a file,
 * another machine, a process, a thread, reflection or process-wide state. If only some members are safe, list them in
 * {@link #RESTRICTED_MEMBERS}.
 */
public final class ExtensionAllowList {

    /** Classes whose members an extension may use (some of them only partly, see the two maps below). */
    public static final Set<String> CLASSES = join(
            under("java/lang/",
                    "Object", "String", "StringBuilder", "StringBuffer", "CharSequence", "Character", "Character$Subset",
                    "Character$UnicodeBlock", "Character$UnicodeScript", "Byte", "Short", "Integer", "Long", "Float",
                    "Double", "Boolean", "Number", "Void", "Math", "StrictMath", "Enum", "Record", "Iterable",
                    "Comparable", "Runnable", "AutoCloseable", "Cloneable", "Appendable", "Readable", "System",
                    "Override", "Deprecated", "SuppressWarnings", "SafeVarargs", "FunctionalInterface",
                    "Throwable", "StackTraceElement", "Exception", "RuntimeException", "Error", "ArithmeticException",
                    "ArrayIndexOutOfBoundsException", "ArrayStoreException", "ClassCastException",
                    "CloneNotSupportedException", "EnumConstantNotPresentException", "IllegalArgumentException",
                    "IllegalStateException", "IllegalMonitorStateException", "IndexOutOfBoundsException",
                    "NegativeArraySizeException", "NullPointerException", "NumberFormatException", "SecurityException",
                    "StringIndexOutOfBoundsException", "UnsupportedOperationException", "InterruptedException",
                    "ReflectiveOperationException", "ClassNotFoundException", "NoSuchFieldError", "NoSuchMethodError",
                    "IncompatibleClassChangeError", "LinkageError", "AssertionError", "VirtualMachineError",
                    "OutOfMemoryError", "StackOverflowError", "InternalError", "ExceptionInInitializerError",
                    "NoClassDefFoundError", "MatchException"),
            under("java/lang/annotation/",
                    "Annotation", "Retention", "RetentionPolicy", "Target", "ElementType", "Documented", "Inherited",
                    "Repeatable"),
            under("java/util/",
                    "AbstractCollection", "AbstractList", "AbstractMap", "AbstractMap$SimpleEntry",
                    "AbstractMap$SimpleImmutableEntry", "AbstractQueue", "AbstractSequentialList", "AbstractSet",
                    "ArrayDeque", "ArrayList", "Arrays", "Base64", "Base64$Decoder", "Base64$Encoder", "BitSet",
                    "Calendar", "Calendar$Builder", "Collection", "Collections", "Comparator",
                    "ConcurrentModificationException", "Currency", "Date", "Deque", "DoubleSummaryStatistics",
                    "EnumMap", "EnumSet", "Enumeration", "GregorianCalendar", "HashMap", "HashSet", "Hashtable",
                    "HexFormat", "IdentityHashMap", "IllegalFormatException", "IllformedLocaleException",
                    "InputMismatchException", "IntSummaryStatistics", "Iterator", "LinkedHashMap", "LinkedHashSet",
                    "LinkedList", "List", "ListIterator", "Locale", "Locale$Builder", "Locale$Category",
                    "Locale$FilteringMode", "Locale$LanguageRange", "LongSummaryStatistics", "Map", "Map$Entry",
                    "NavigableMap", "NavigableSet", "NoSuchElementException", "Objects", "Optional", "OptionalDouble",
                    "OptionalInt", "OptionalLong", "PrimitiveIterator", "PrimitiveIterator$OfDouble",
                    "PrimitiveIterator$OfInt", "PrimitiveIterator$OfLong", "PriorityQueue", "Properties", "Queue",
                    "Random", "RandomAccess", "Set", "SimpleTimeZone", "SortedMap", "SortedSet", "SplittableRandom", "Stack",
                    "StringJoiner", "StringTokenizer", "TimeZone", "TreeMap", "TreeSet", "UUID", "Vector",
                    "WeakHashMap"),
            // Interfaces only: an anonymous Comparator or Function is how an extension does without lambdas.
            under("java/util/function/",
                    "BiConsumer", "BiFunction", "BiPredicate", "BinaryOperator", "BooleanSupplier", "Consumer",
                    "DoubleBinaryOperator", "DoubleConsumer", "DoubleFunction", "DoublePredicate", "DoubleSupplier",
                    "DoubleToIntFunction", "DoubleToLongFunction", "DoubleUnaryOperator", "Function",
                    "IntBinaryOperator", "IntConsumer", "IntFunction", "IntPredicate", "IntSupplier",
                    "IntToDoubleFunction", "IntToLongFunction", "IntUnaryOperator", "LongBinaryOperator",
                    "LongConsumer", "LongFunction", "LongPredicate", "LongSupplier", "LongToDoubleFunction",
                    "LongToIntFunction", "LongUnaryOperator", "ObjDoubleConsumer", "ObjIntConsumer",
                    "ObjLongConsumer", "Predicate", "Supplier", "ToDoubleBiFunction", "ToDoubleFunction",
                    "ToIntBiFunction", "ToIntFunction", "ToLongBiFunction", "ToLongFunction", "UnaryOperator"),
            under("java/util/regex/", "Pattern", "Matcher", "MatchResult", "PatternSyntaxException"),
            // Not the field updaters: they reach fields by name, which is reflection.
            under("java/util/concurrent/atomic/",
                    "AtomicBoolean", "AtomicInteger", "AtomicIntegerArray", "AtomicLong", "AtomicLongArray",
                    "AtomicMarkableReference", "AtomicReference", "AtomicReferenceArray", "AtomicStampedReference",
                    "DoubleAccumulator", "DoubleAdder", "LongAccumulator", "LongAdder"),
            under("java/time/",
                    "Clock", "DateTimeException", "DayOfWeek", "Duration", "Instant", "InstantSource", "LocalDate",
                    "LocalDateTime", "LocalTime", "Month", "MonthDay", "OffsetDateTime", "OffsetTime", "Period", "Year",
                    "YearMonth", "ZoneId", "ZoneOffset", "ZonedDateTime"),
            // The interfaces java.time's own signatures are written with (LocalDate.isBefore takes a ChronoLocalDate).
            under("java/time/chrono/",
                    "ChronoLocalDate", "ChronoLocalDateTime", "ChronoPeriod", "ChronoZonedDateTime", "Chronology",
                    "Era", "IsoChronology", "IsoEra"),
            under("java/time/format/",
                    "DateTimeFormatter", "DateTimeFormatterBuilder", "DateTimeParseException", "DecimalStyle",
                    "FormatStyle", "ResolverStyle", "SignStyle", "TextStyle"),
            under("java/time/temporal/",
                    "ChronoField", "ChronoUnit", "IsoFields", "JulianFields", "Temporal", "TemporalAccessor",
                    "TemporalAdjuster", "TemporalAdjusters", "TemporalAmount", "TemporalField", "TemporalQueries",
                    "TemporalQuery", "TemporalUnit", "UnsupportedTemporalTypeException", "ValueRange", "WeekFields"),
            under("java/math/", "BigDecimal", "BigInteger", "MathContext", "RoundingMode"),
            under("java/nio/charset/",
                    "CharacterCodingException", "Charset", "CharsetDecoder", "CharsetEncoder", "CoderResult",
                    "CodingErrorAction", "IllegalCharsetNameException", "MalformedInputException", "StandardCharsets",
                    "UnmappableCharacterException", "UnsupportedCharsetException"),
            under("java/text/",
                    "BreakIterator", "CharacterIterator", "ChoiceFormat", "CollationElementIterator", "CollationKey",
                    "Collator", "CompactNumberFormat", "DateFormat", "DateFormat$Field", "DateFormatSymbols",
                    "DecimalFormat", "DecimalFormatSymbols", "FieldPosition", "Format", "Format$Field",
                    "MessageFormat", "Normalizer", "Normalizer$Form", "NumberFormat", "NumberFormat$Field",
                    "NumberFormat$Style", "ParseException", "ParsePosition", "RuleBasedCollator", "SimpleDateFormat",
                    "StringCharacterIterator"),
            // The in-memory streams, System.out/err's type, and the two exceptions the listed parsers declare.
            under("java/io/",
                    "ByteArrayInputStream", "ByteArrayOutputStream", "InputStream", "OutputStream", "PrintStream",
                    "IOException", "UncheckedIOException"),
            // The core DOM only. Not org/w3c/dom/ls (writes and fetches by URI), not org/w3c/dom/bootstrap, and not
            // DOMConfiguration (normalizeDocument with a schema-location fetches it).
            under("org/w3c/dom/",
                    "Attr", "CDATASection", "CharacterData", "Comment", "DOMException", "DOMImplementation", "Document",
                    "DocumentFragment", "DocumentType", "Element", "Entity", "EntityReference", "NamedNodeMap", "Node",
                    "NodeList", "Notation", "ProcessingInstruction", "Text", "TypeInfo", "UserDataHandler"),
            under("org/xml/sax/", "SAXException", "SAXParseException"),
            under("javax/xml/", "XMLConstants"),
            // The worker process swaps in a parser factory that refuses DOCTYPE, so nothing outside the bytes given
            // is ever read (PluginSafeDocumentBuilderFactory).
            under("javax/xml/parsers/",
                    "DocumentBuilder", "DocumentBuilderFactory", "FactoryConfigurationError",
                    "ParserConfigurationException"),
            under("javax/imageio/", "ImageIO"),
            under("java/awt/image/", "BufferedImage"),
            // ---- libraries: the platform's short list. Guava's value-only classes, nothing of io, reflect, net,
            // util/concurrent, eventbus or cache.
            under("com/google/common/hash/",
                    "Funnel", "Funnels", "HashCode", "HashFunction", "Hasher", "Hashing", "PrimitiveSink"),
            under("com/google/common/base/",
                    "Ascii", "CaseFormat", "CharMatcher", "Charsets", "Joiner", "Joiner$MapJoiner", "MoreObjects",
                    "MoreObjects$ToStringHelper", "Objects", "Optional", "Preconditions", "Splitter",
                    "Splitter$MapSplitter", "Strings", "Verify"),
            under("com/google/common/collect/",
                    "ArrayListMultimap", "BiMap", "HashBasedTable", "HashBiMap", "HashMultimap", "HashMultiset",
                    "ImmutableList", "ImmutableList$Builder", "ImmutableMap", "ImmutableMap$Builder", "ImmutableSet",
                    "ImmutableSet$Builder", "ImmutableSortedMap", "ImmutableSortedSet", "Iterables", "Iterators",
                    "LinkedHashMultimap", "ListMultimap", "Lists", "Maps", "Multimap", "Multiset", "Ordering", "Range",
                    "RangeMap", "RangeSet", "SetMultimap", "Sets", "Sets$SetView", "Table", "Table$Cell",
                    "TreeBasedTable", "TreeMultimap", "TreeRangeMap", "TreeRangeSet"),
            under("com/google/common/primitives/",
                    "Booleans", "Bytes", "Chars", "Doubles", "Floats", "Ints", "Longs", "Shorts"),
            under("com/google/common/math/",
                    "BigDecimalMath", "BigIntegerMath", "DoubleMath", "IntMath", "LongMath", "PairedStats",
                    "Quantiles", "Stats"),
            // The one piece of the generated app an extension is written against: a flow's context.
            under("com/npdev/generated/trusted/", "NPDevProcedureContext")
    );

    /**
     * Usable only by a class in {@link #CONTROLLER_PACKAGE}. Anywhere else the generated app's component scan could turn
     * an annotated class into a live bean of the app's own process (a controller advice sees every request); the
     * controller package is the one the scan leaves out.
     */
    public static final Set<String> CONTROLLER_CLASSES = join(
            under("org/springframework/web/bind/annotation/",
                    "DeleteMapping", "GetMapping", "PatchMapping", "PathVariable", "PostMapping", "PutMapping",
                    "RequestBody", "RequestHeader", "RequestMapping", "RequestMethod", "RequestParam", "ResponseBody",
                    "ResponseStatus", "RestController"),
            under("org/springframework/http/",
                    "HttpHeaders", "HttpStatus", "HttpStatusCode", "MediaType", "ResponseEntity",
                    "ResponseEntity$BodyBuilder", "ResponseEntity$HeadersBuilder")
    );

    /** Where a mounted controller lives; FinalExecApplication's component scan excludes it. */
    public static final String CONTROLLER_PACKAGE = "com/npdev/generated/plugin/";

    /** Named as a type (a parameter, a class literal, a cast) without being able to call anything on it. */
    public static final Set<String> TYPE_ONLY_CLASSES = Set.of(
            "java/lang/Class",
            // the compiler lists these as inner-class metadata of any string concatenation
            "java/lang/invoke/MethodHandles",
            "java/lang/invoke/MethodHandles$Lookup",
            // the owners of the bootstraps below: the constant pool names them as classes
            "java/lang/invoke/StringConcatFactory",
            "java/lang/runtime/ObjectMethods",
            "java/lang/runtime/SwitchBootstraps"
    );

    /**
     * The invokedynamic bootstraps the compiler emits by itself: string concatenation, record methods and pattern
     * switches. Nothing else may sit in a class file's bootstrap table -- in particular not LambdaMetafactory.
     */
    public static final Map<String, Set<String>> COMPILER_BOOTSTRAPS = Map.of(
            "java/lang/invoke/StringConcatFactory", Set.of("makeConcatWithConstants", "makeConcat"),
            "java/lang/runtime/ObjectMethods", Set.of("bootstrap"),
            "java/lang/runtime/SwitchBootstraps", Set.of("typeSwitch", "enumSwitch")
    );

    /**
     * Classes of which only the listed members may be used: a bare name admits every overload, a name with a descriptor
     * only that one. They may not be extended either (a subclass would inherit the rest).
     */
    public static final Map<String, Set<String>> RESTRICTED_MEMBERS = Map.of(
            "java/lang/System", UntrustedExtensionBytecodeInspector.ALLOWED_SYSTEM_MEMBERS,
            "java/io/PrintStream", Set.of("print", "println", "printf", "format"),
            "javax/imageio/ImageIO", Set.of("read(Ljava/io/InputStream;)Ljava/awt/image/BufferedImage;"),
            "java/awt/image/BufferedImage", Set.of("getWidth()I", "getHeight()I", "getRGB", "getType()I"),
            "javax/xml/parsers/DocumentBuilderFactory", Set.of(
                    "newInstance()Ljavax/xml/parsers/DocumentBuilderFactory;", "newDocumentBuilder", "setNamespaceAware",
                    "isNamespaceAware", "setFeature", "setAttribute", "setIgnoringComments",
                    "setIgnoringElementContentWhitespace", "setCoalescing", "setExpandEntityReferences"),
            "javax/xml/parsers/DocumentBuilder", Set.of(
                    "parse(Ljava/io/InputStream;)Lorg/w3c/dom/Document;", "newDocument", "isNamespaceAware", "reset",
                    "getDOMImplementation")
    );

    /** Members refused on otherwise usable classes. */
    public static final Set<String> DENIED_MEMBERS = join(
            UntrustedExtensionBytecodeInspector.FORBIDDEN_MEMBERS,
            // work on the shared fork-join threads
            under("java/util/Arrays.", "parallelSort", "parallelPrefix", "parallelSetAll"),
            // change what every other extension in the same worker sees
            List.of("java/util/Locale.setDefault", "java/util/TimeZone.setDefault",
                    "java/util/SimpleTimeZone.setDefault")
    );

    /**
     * Static methods refused whatever class they are called through: a subclass of the extension's own inherits them,
     * and the compiled call then names that subclass.
     */
    public static final Set<String> DENIED_STATIC_SIGNATURES = Set.of("setDefault(Ljava/util/TimeZone;)V");

    /**
     * An extension declares no annotation type. Spring's component scan reads annotations on annotations, so one of its
     * own carrying a web annotation makes any class that wears it a live part of the app's own process. Nothing else
     * could read it: an extension has no reflection.
     */
    public static final String OWN_ANNOTATION_REFUSAL =
            "an extension cannot declare its own annotations: remove it (nothing in an extension can read one)";

    /** finalize() runs later, on the JVM's finalizer thread, outside the call and its time limit. */
    public static final String FINALIZER_REFUSAL =
            "finalize() runs on another thread after the call has returned: remove it";

    /** The package the generator writes a flow's class into. Only a flow's class may sit there. */
    public static final String FLOW_PACKAGE_PREFIX = "com/npdev/generated/trusted/";

    /**
     * An extension's own classes may not sit where platform or library classes do. The app's own classes come before its
     * libraries on the classpath, so such a class REPLACES the library's one in the app's process, where its static code
     * runs with no sandbox and no allowlist on what the library calls would do. These are the package roots of the
     * generated app's classpath; {@code PluginBytecodeBootGate} also refuses any class that exists twice.
     */
    public static final List<String> RESERVED_PACKAGES = List.of(
            // the JDK
            "java/", "javax/", "jdk/", "sun/", "com/sun/", "netscape/", "org/ietf/jgss/", "org/w3c/", "org/xml/",
            // the platform
            "com/finalexec/", "com/npdev/kernel/", "com/npdev/adapters/", "com/npdev/runtime/", "com/npdev/dsl/",
            "com/npdev/generator/", "com/npdev/cli/", "com/npdev/core/", "com/npdev/test/",
            // the generated app's libraries
            "com/google/", "com/fasterxml/", "com/ethlo/", "com/jayway/", "com/microsoft/", "com/mysql/",
            "com/networknt/", "com/nimbusds/", "com/openhtmltopdf/", "com/zaxxer/", "jakarta/", "ch/qos/",
            "de/rototor/", "io/micrometer/", "io/netty/", "io/prometheus/", "microsoft/", "mssql/", "net/bytebuddy/",
            "software/amazon/", "aj/org/", "kotlin/", "lombok/",
            "org/HdrHistogram/", "org/LatencyUtils/", "org/antlr/", "org/aopalliance/", "org/apache/", "org/aspectj/",
            "org/attoparser/", "org/bouncycastle/", "org/checkerframework/", "org/eclipse/", "org/flywaydb/",
            "org/glassfish/", "org/h2/", "org/hibernate/", "org/jboss/", "org/jspecify/", "org/postgresql/",
            "org/reactivestreams/", "org/slf4j/", "org/springframework/", "org/thymeleaf/", "org/unbescape/",
            "org/yaml/"
    );

    private ExtensionAllowList() {
    }

    /** Whether the members of this class may be used by {@code usingClass} (own classes are the caller's business). */
    public static boolean allows(String internalName, String usingClass) {
        return CLASSES.contains(internalName)
                || (usingClass.startsWith(CONTROLLER_PACKAGE) && CONTROLLER_CLASSES.contains(internalName));
    }

    /**
     * Whether an extension may declare a class with this name. Compared without case: on Windows and macOS
     * {@code com/npdev/Generated/X.java} is written over the generated {@code com/npdev/generated/X.java}.
     */
    public static boolean mayBeDeclared(String internalName) {
        String folded = internalName.toLowerCase(Locale.ROOT);
        for (String reserved : RESERVED_PACKAGES) {
            if (folded.startsWith(reserved.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        if (folded.startsWith("com/npdev/generated/")) {
            // the controller package, and the package the generator itself writes a flow's class into
            return internalName.startsWith(CONTROLLER_PACKAGE) || internalName.startsWith(FLOW_PACKAGE_PREFIX);
        }
        return true;
    }

    private static Set<String> under(String prefix, String... names) {
        Set<String> result = new LinkedHashSet<>();
        for (String name : names) {
            result.add(prefix + name);
        }
        return result;
    }

    @SafeVarargs
    private static Set<String> join(Collection<String>... groups) {
        Set<String> result = new LinkedHashSet<>();
        for (Collection<String> group : groups) {
            result.addAll(group);
        }
        return Set.copyOf(result);
    }
}
