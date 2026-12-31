package com.npdev.dsl.v1.validation;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Stands in for the dsl class of the same name in the converted validator. A generated app runs on Java, so a pattern is valid when
 * Java's {@code Pattern} compiles it, and the engine that comes with the converter accepts other things. This reads a pattern by
 * Java's grammar and only says yes or no; it never matches. The parity check asks both about thousands of patterns.
 *
 * <p>Not checked: whether the character named in {@code \N{...}} exists.
 */
public final class RegularExpressions {
    private static final int COMMENTS = 1;
    private static final int UNICODE_CLASSES = 2;
    private static final int NOT_ONE_CHARACTER = -1;
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    private static final Set<String> POSIX = Set.of("ALPHA", "LOWER", "UPPER", "SPACE", "PUNCT", "XDIGIT", "ALNUM", "CNTRL", "DIGIT",
            "BLANK", "GRAPH", "PRINT");
    private static Set<String> families;

    /** The pattern is refused. Its reason is not kept: the dsl's message shows the pattern itself. */
    private static final class Refused extends RuntimeException {
    }

    /** What Java adds up about the text a pattern can match, to refuse a look-behind with no longest match. */
    private static final class Size {
        private int counted;
        private int longest;
        private boolean limited = true;
        private boolean fixed = true;

        int total() {
            return counted + longest;
        }
    }

    /** A piece of the pattern: adds itself to the size of what stands before it. */
    private interface Piece {
        void measure(Size size);

        static Piece of(int longest) {
            return size -> size.longest += longest;
        }

        default Size alone() {
            Size size = new Size();
            measure(size);
            return size;
        }
    }

    private static final Piece BACK_REFERENCE = size -> size.limited = false;

    private final int[] text;
    private final int length;
    private final Set<String> groups = new HashSet<>();
    private int at;
    private int flags;
    /** Whether the piece just read is one character or class, whose endless repetition Java counts in its own way. */
    private boolean oneCharacter;

    private RegularExpressions(int[] text) {
        this.text = text;
        this.length = text.length;
    }

    public static boolean isValid(String regex) {
        RegularExpressions reader = new RegularExpressions(withoutQuotes(regex.codePoints().toArray()));
        try {
            reader.alternatives();
            return reader.at == reader.length;
        } catch (Refused refused) {
            return false;
        }
    }

    /** {@code \Q...\E} becomes the same characters, each one escaped. */
    private static int[] withoutQuotes(int[] text) {
        int start = 0;
        while (start < text.length - 1 && !(text[start] == '\\' && text[start + 1] == 'Q')) {
            start += text[start] == '\\' ? 2 : 1;
        }
        if (start >= text.length - 1) {
            return text;
        }
        int[] out = new int[start + 3 * (text.length - start) + 2];
        System.arraycopy(text, 0, out, 0, start);
        int size = start;
        boolean quoted = true;
        boolean first = true;
        for (int i = start + 2; i < text.length;) {
            int c = text[i++];
            if (c >= 128 || letter(c)) {
                out[size++] = c;
            } else if (digit(c)) {
                if (first) {
                    // Kept apart from an escape such as \1 just before the quote.
                    out[size++] = '\\';
                    out[size++] = 'x';
                    out[size++] = '3';
                }
                out[size++] = c;
            } else if (c != '\\') {
                if (quoted) {
                    out[size++] = '\\';
                }
                out[size++] = c;
            } else if (quoted) {
                if (i < text.length && text[i] == 'E') {
                    i++;
                    quoted = false;
                } else {
                    out[size++] = '\\';
                    out[size++] = '\\';
                }
            } else if (i < text.length && text[i] == 'Q') {
                i++;
                quoted = true;
                first = true;
                continue;
            } else {
                out[size++] = c;
                if (i < text.length) {
                    out[size++] = text[i++];
                }
            }
            first = false;
        }
        return java.util.Arrays.copyOf(out, size);
    }

    // ---- reading ------------------------------------------------------------------------------------------------------------

    private int raw(int index) {
        return index < length ? text[index] : 0;
    }

    private boolean has(int flag) {
        return (flags & flag) != 0;
    }

    private int peek() {
        if (has(COMMENTS)) {
            skipComments();
        }
        return raw(at);
    }

    private int next() {
        at++;
        return peek();
    }

    private int read() {
        int c = peek();
        at++;
        return c;
    }

    private int nextRaw() {
        return raw(++at);
    }

    private int escaped() {
        int c = raw(at + 1);
        at += 2;
        return c;
    }

    private void skipComments() {
        while (at < length && (space(raw(at)) || raw(at) == '#')) {
            if (raw(at) == '#') {
                while (at < length && !lineEnd(raw(at))) {
                    at++;
                }
            } else {
                at++;
            }
        }
    }

    // ---- the grammar --------------------------------------------------------------------------------------------------------

    private Piece alternatives() {
        List<Piece> all = new ArrayList<>();
        all.add(sequence());
        while (peek() == '|') {
            at++;
            all.add(sequence());
        }
        return all.size() == 1 ? all.get(0) : oneOf(all);
    }

    private static Piece oneOf(List<Piece> all) {
        return size -> {
            int longest = -1;
            for (Piece one : all) {
                Size alone = one.alone();
                longest = Math.max(longest, alone.total());
                size.limited &= alone.limited;
            }
            // Java starts counting again after a choice, which matters to the overflow check in times().
            size.counted += size.longest + longest;
            size.longest = 0;
            size.fixed = false;
        };
    }

    private Piece sequence() {
        List<Piece> all = new ArrayList<>();
        while (true) {
            int c = peek();
            oneCharacter = false;
            switch (c) {
                case '(':
                    all.add(group());
                    continue;
                case '[':
                    characterClass(true);
                    oneCharacter = true;
                    all.add(repeated(Piece.of(1)));
                    continue;
                case '\\':
                    int kind = nextRaw();
                    if (kind == 'p' || kind == 'P') {
                        family();
                        oneCharacter = true;
                        all.add(repeated(Piece.of(1)));
                    } else {
                        at--;
                        all.add(literals());
                    }
                    continue;
                case '^':
                case '$':
                    next();
                    all.add(repeated(Piece.of(0)));
                    continue;
                case '.':
                    next();
                    oneCharacter = true;
                    all.add(repeated(Piece.of(1)));
                    continue;
                case '|':
                case ')':
                    return whole(all);
                case '*':
                case '+':
                case '?':
                    throw new Refused();
                case 0:
                    if (at >= length) {
                        return whole(all);
                    }
                    all.add(literals());
                    continue;
                default:
                    all.add(literals());
            }
        }
    }

    private static Piece whole(List<Piece> all) {
        return size -> all.forEach(piece -> piece.measure(size));
    }

    /** A run of ordinary characters; when a repetition follows, it belongs to the last one only. */
    private Piece literals() {
        int count = 0;
        int last = -1;
        int c = peek();
        while (true) {
            if (c == '*' || c == '+' || c == '?' || c == '{') {
                if (count > 1) {
                    at = last;
                    count--;
                }
                break;
            }
            if (c == '$' || c == '.' || c == '^' || c == '(' || c == '[' || c == '|' || c == ')' || c == 0 && at >= length) {
                break;
            }
            if (c == '\\') {
                int kind = nextRaw();
                if (kind == 'p' || kind == 'P') {
                    // Only after other characters: sequence() has already taken a family that starts a piece.
                    at--;
                    break;
                }
                at--;
                last = at;
                Piece[] meaning = new Piece[1];
                if (escape(false, count == 0, false, meaning) == NOT_ONE_CHARACTER) {
                    if (count == 0) {
                        return repeated(meaning[0]);
                    }
                    at = last;
                    break;
                }
                count++;
                c = peek();
                continue;
            }
            last = at;
            count++;
            c = next();
        }
        oneCharacter = count == 1;
        return repeated(Piece.of(count));
    }

    /**
     * The character an escape stands for, or {@link #NOT_ONE_CHARACTER} for a class, a position, a back reference... whose size goes
     * into {@code meaning}.
     */
    private int escape(boolean inClass, boolean used, boolean rangeFollows, Piece[] meaning) {
        int c = escaped();
        Piece size = Piece.of(1);
        boolean single = true;
        switch (c) {
            case '0':
                return octal();
            case '1': case '2': case '3': case '4': case '5': case '6': case '7': case '8': case '9':
                refuseIf(inClass);
                size = BACK_REFERENCE;
                single = false;
                break;
            case 'A': case 'B': case 'G': case 'Z': case 'z':
                refuseIf(inClass);
                size = Piece.of(0);
                single = false;
                break;
            case 'b':
                refuseIf(inClass);
                if (used && peek() == '{' && raw(at + 1) == 'g') {
                    at += 2;
                    refuseIf(read() != '}');
                }
                size = Piece.of(0);
                single = false;
                break;
            case 'D': case 'H': case 'S': case 'V': case 'W': case 'd': case 'h': case 's': case 'w':
                break;
            case 'v':
                if (rangeFollows) {
                    return 0x0B;
                }
                break;
            case 'N':
                refuseIf(read() != '{');
                while (read() != '}') {
                    refuseIf(at >= length);
                }
                return 'N';
            case 'R':
                refuseIf(inClass);
                size = Piece.of(2);
                single = false;
                break;
            case 'X':
                refuseIf(inClass);
                size = Piece.of(0);
                single = false;
                break;
            case 'a':
                return 0x07;
            case 'e':
                return 0x1B;
            case 'f':
                return '\f';
            case 'n':
                return '\n';
            case 'r':
                return '\r';
            case 't':
                return '\t';
            case 'c':
                refuseIf(at >= length);
                return read() ^ 64;
            case 'k':
                refuseIf(inClass || read() != '<');
                refuseIf(!groups.contains(groupName(read())));
                size = BACK_REFERENCE;
                single = false;
                break;
            case 'u':
                return unicode();
            case 'x':
                return hexadecimal();
            default:
                refuseIf(letter(c));
                return c;
        }
        if (!inClass) {
            oneCharacter = single;
            meaning[0] = size;
        }
        return NOT_ONE_CHARACTER;
    }

    private void characterClass(boolean closes) {
        int c = next();
        if (c == '^' && raw(at - 1) == '[') {
            c = next();
        }
        boolean empty = true;
        while (true) {
            if (c == '[') {
                characterClass(true);
                empty = false;
                c = peek();
                continue;
            }
            if (c == '&') {
                c = next();
                if (c == '&') {
                    c = next();
                    boolean right = false;
                    while (c != ']' && c != '&') {
                        if (c == '[') {
                            characterClass(true);
                        } else {
                            at--;
                            characterClass(false);
                        }
                        right = true;
                        c = peek();
                    }
                    refuseIf(empty && !right);
                    empty = false;
                    continue;
                }
                at--;
            } else if (c == 0) {
                refuseIf(at >= length);
            } else if (c == ']' && !empty) {
                if (closes) {
                    next();
                }
                return;
            }
            range();
            empty = false;
            c = peek();
        }
    }

    private void range() {
        int from = peek();
        if (from == '\\') {
            int kind = nextRaw();
            if (kind == 'p' || kind == 'P') {
                family();
                return;
            }
            boolean rangeFollows = raw(at + 1) == '-';
            at--;
            from = escape(true, true, rangeFollows, null);
            if (from == NOT_ONE_CHARACTER) {
                return;
            }
        } else {
            next();
        }
        if (peek() != '-') {
            return;
        }
        int end = raw(at + 1);
        if (end == '[' || end == ']') {
            return;
        }
        next();
        int to = peek();
        if (to == '\\') {
            to = escape(true, false, true, null);
        } else {
            next();
        }
        refuseIf(to < from);
    }

    /** {@code \pL} or <code>\p{Name}</code>; the cursor is on the p. */
    private void family() {
        int c = next();
        String name;
        if (c != '{') {
            name = character(raw(at));
            read();
        } else {
            next();
            int start = at;
            while (at < length && raw(at) != '}') {
                at++;
            }
            refuseIf(at >= length || at == start);
            name = new String(text, start, at - start);
            at++;
        }
        refuseIf(!known(name));
    }

    private boolean known(String name) {
        int equals = name.indexOf('=');
        if (equals >= 0) {
            String value = name.substring(equals + 1);
            switch (name.substring(0, equals).toLowerCase(Locale.ENGLISH)) {
                case "sc":
                case "script":
                    return listed("script " + value.toUpperCase(Locale.ENGLISH));
                case "blk":
                case "block":
                    return listed("block " + value.toUpperCase(Locale.ROOT));
                case "gc":
                case "general_category":
                    return listed("family " + value);
                default:
                    return false;
            }
        }
        if (name.startsWith("In")) {
            return listed("block " + name.substring(2).toUpperCase(Locale.ROOT));
        }
        if (name.startsWith("Is")) {
            String rest = name.substring(2);
            String upper = rest.toUpperCase(Locale.ROOT);
            return listed("property " + upper) || listed("family " + rest) || listed("script " + upper);
        }
        return has(UNICODE_CLASSES) && POSIX.contains(name.toUpperCase(Locale.ENGLISH)) || listed("family " + name);
    }

    /** The names Java knows, written by the build from the Java it runs on. */
    private static boolean listed(String entry) {
        if (families == null) {
            try (InputStream in = RegularExpressions.class.getResourceAsStream("/npdev/regex-families.txt")) {
                families = new HashSet<>(java.util.Arrays.asList(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }
        return families.contains(entry);
    }

    private Piece group() {
        int saved = flags;
        int c = next();
        boolean behind = false;
        boolean looks = false;
        boolean atomic = false;
        if (c == '?') {
            c = escaped();
            switch (c) {
                case ':':
                    break;
                case '>':
                    atomic = true;
                    break;
                case '=':
                case '!':
                    looks = true;
                    break;
                case '<':
                    c = read();
                    if (c == '=' || c == '!') {
                        looks = true;
                        behind = true;
                    } else {
                        refuseIf(!groups.add(groupName(c)));
                    }
                    break;
                case '$':
                case '@':
                    throw new Refused();
                default:
                    at--;
                    readFlags();
                    c = read();
                    if (c == ')') {
                        return Piece.of(0);
                    }
                    refuseIf(c != ':');
            }
        }
        Piece inside = alternatives();
        refuseIf(behind && !inside.alone().limited);
        refuseIf(read() != ')');
        flags = saved;
        oneCharacter = false;
        return repeatedGroup(looks ? Piece.of(0) : atomic ? atomic(inside) : inside);
    }

    /** Java does not look into {@code (?>...)} when it asks whether a group always matches the same way. */
    private static Piece atomic(Piece inside) {
        return size -> {
            boolean fixed = size.fixed;
            inside.measure(size);
            size.fixed = fixed;
        };
    }

    private String groupName(int c) {
        refuseIf(!letter(c));
        StringBuilder name = new StringBuilder();
        do {
            name.appendCodePoint(c);
            c = read();
        } while (letter(c) || digit(c));
        refuseIf(c != '>');
        return name.toString();
    }

    private void readFlags() {
        boolean on = true;
        for (int c = peek();; c = next()) {
            if (c == '-' && on) {
                on = false;
                continue;
            }
            int flag = c == 'x' ? COMMENTS : c == 'U' ? UNICODE_CLASSES : 0;
            if (flag == 0 && "imsduc".indexOf(c) < 0 || c == 0) {
                return;
            }
            flags = on ? flags | flag : flags & ~flag;
        }
    }

    private enum Manner { GREEDY, LAZY, POSSESSIVE }

    private record Repetition(int least, int most, Manner manner) {
    }

    private Piece repeated(Piece piece) {
        boolean single = oneCharacter;
        Repetition repetition = repetition();
        if (repetition == null) {
            return piece;
        }
        if (repetition.least == 0 && repetition.most == 1) {
            return size -> {
                piece.measure(size);
                size.fixed = false;
            };
        }
        if (single && repetition.most == NO_LIMIT && repetition.manner == Manner.GREEDY) {
            return size -> {
                size.longest += NO_LIMIT;
                size.fixed = false;
            };
        }
        return times(piece, repetition);
    }

    private Piece repeatedGroup(Piece piece) {
        Repetition repetition = repetition();
        if (repetition == null) {
            return piece;
        }
        if (repetition.manner == Manner.POSSESSIVE) {
            return repetition.least == 0 && repetition.most == 1 ? size -> {
                piece.measure(size);
                size.fixed = false;
            } : times(piece, repetition);
        }
        if (repetition.least == 0 && repetition.most == 1) {
            return oneOf(List.of(piece, Piece.of(0)));
        }
        if (piece.alone().fixed) {
            return times(piece, repetition);
        }
        return size -> {
            size.limited = false;
            size.fixed = false;
        };
    }

    private static Piece times(Piece piece, Repetition repetition) {
        return size -> {
            Size one = piece.alone();
            int before = size.longest;
            size.longest = one.total() * repetition.most + before;
            // Java's only test for "no limit" is that this sum overflowed.
            size.limited &= one.limited && size.longest >= before;
            size.fixed &= one.fixed && repetition.least == repetition.most;
        };
    }

    /** {@code ? * + {n} {n,} {n,m}}, each possibly lazy or possessive; null when none stands here. */
    private Repetition repetition() {
        int c = peek();
        int least;
        int most;
        switch (c) {
            case '?':
                least = 0;
                most = 1;
                break;
            case '*':
                least = 0;
                most = NO_LIMIT;
                break;
            case '+':
                least = 1;
                most = NO_LIMIT;
                break;
            case '{':
                c = escaped();
                at--;
                refuseIf(!digit(c));
                least = number();
                c = read();
                if (c == ',') {
                    if (peek() == '}') {
                        most = NO_LIMIT;
                    } else {
                        refuseIf(!digit(peek()));
                        most = number();
                    }
                    c = read();
                } else {
                    most = least;
                }
                refuseIf(c != '}' || most < least);
                at--;
                break;
            default:
                return null;
        }
        c = next();
        if (c == '?' || c == '+') {
            next();
        }
        return new Repetition(least, most, c == '?' ? Manner.LAZY : c == '+' ? Manner.POSSESSIVE : Manner.GREEDY);
    }

    private int number() {
        long value = 0;
        while (digit(peek())) {
            value = value * 10 + read() - '0';
            refuseIf(value > Integer.MAX_VALUE);
        }
        return (int) value;
    }

    private int octal() {
        int first = read();
        refuseIf(first < '0' || first > '7');
        int value = first - '0';
        for (int more = first <= '3' ? 2 : 1; more > 0; more--) {
            int c = read();
            if (c < '0' || c > '7') {
                at--;
                break;
            }
            value = value * 8 + c - '0';
        }
        return value;
    }

    private int hexadecimal() {
        int c = read();
        if (c == '{' && hex(peek()) >= 0) {
            int value = 0;
            while (hex(c = read()) >= 0) {
                value = value * 16 + hex(c);
                refuseIf(value > Character.MAX_CODE_POINT);
            }
            refuseIf(c != '}');
            return value;
        }
        int second = hex(c) < 0 ? -1 : hex(read());
        refuseIf(second < 0);
        return hex(c) * 16 + second;
    }

    private int unicode() {
        int value = fourDigits();
        if (value >= 0xD800 && value <= 0xDBFF) {
            int before = at;
            if (read() == '\\' && read() == 'u') {
                int low = fourDigits();
                if (low >= 0xDC00 && low <= 0xDFFF) {
                    return 0x10000 + ((value - 0xD800) << 10) + low - 0xDC00;
                }
            }
            at = before;
        }
        return value;
    }

    private int fourDigits() {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int digit = hex(read());
            refuseIf(digit < 0);
            value = value * 16 + digit;
        }
        return value;
    }

    private static void refuseIf(boolean wrong) {
        if (wrong) {
            throw new Refused();
        }
    }

    private static String character(int c) {
        return new String(new int[] {c}, 0, 1);
    }

    private static boolean letter(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean digit(int c) {
        return c >= '0' && c <= '9';
    }

    private static int hex(int c) {
        return digit(c) ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    private static boolean space(int c) {
        return c == ' ' || c >= '\t' && c <= '\r';
    }

    private static boolean lineEnd(int c) {
        return c == '\n' || c == '\r' || c == 0x85 || c == 0x2028 || c == 0x2029;
    }
}
