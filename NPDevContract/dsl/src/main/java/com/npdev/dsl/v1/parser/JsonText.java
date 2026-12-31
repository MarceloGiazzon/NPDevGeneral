package com.npdev.dsl.v1.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Reads JSON the author wrote and, when it is broken, says where in words for the author. The reading is Jackson's; the text of
 * the error is this class's, so it names no Jackson class and the JavaScript and Python validators
 * ({@code NPDevContract/portable-validator}, converted from this code) give the same one.
 */
public final class JsonText {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEEPEST = 1000;
    private static final char BOM = 0xFEFF;

    /** The text is not JSON. The message is for the author: what was found, at which line and column, and what belongs there. */
    public static final class Invalid extends IOException {
        Invalid(String message) {
            super(message);
        }
    }

    private static final class Problem extends RuntimeException {
        Problem(String message) {
            super(message);
        }
    }

    private final String text;
    private int at;

    private JsonText(String text) {
        this.text = text;
    }

    public static JsonNode read(byte[] bytes) throws Invalid {
        try {
            return MAPPER.readTree(bytes);
        } catch (IOException refused) {
            String decoded;
            try {
                decoded = decode(bytes);
            } catch (CharacterCodingException notText) {
                throw new Invalid("Unexpected bytes: the file is not UTF-8 text; save it as UTF-8");
            }
            throw invalid(decoded);
        }
    }

    public static JsonNode read(String text) throws Invalid {
        try {
            return MAPPER.readTree(text);
        } catch (IOException refused) {
            throw invalid(text);
        }
    }

    private static Invalid invalid(String text) {
        String problem = problem(text);
        return new Invalid(problem != null ? problem : "Unexpected size: a number or a name in it is too long to read");
    }

    /** UTF-8, or UTF-16 when the first two bytes show it, as Jackson does. */
    public static String decode(byte[] bytes) throws CharacterCodingException {
        Charset charset = StandardCharsets.UTF_8;
        if (bytes.length >= 2) {
            int first = bytes[0] & 0xFF;
            int second = bytes[1] & 0xFF;
            if (first == 0xFE && second == 0xFF || first == 0 && second != 0) {
                charset = StandardCharsets.UTF_16BE;
            } else if (first == 0xFF && second == 0xFE || first != 0 && second == 0) {
                charset = StandardCharsets.UTF_16LE;
            }
        }
        String text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        // Jackson looks for the mark only in a file of four bytes or more.
        return bytes.length >= 4 && text.charAt(0) == BOM ? text.substring(1) : text;
    }

    /**
     * What is wrong with the first JSON value in the text, or null. The grammar is Jackson's default one: strict JSON, and whatever
     * follows the first value is ignored.
     */
    public static String problem(String text) {
        JsonText reader = new JsonText(text);
        try {
            reader.space();
            if (reader.at < text.length()) {
                boolean number = text.charAt(reader.at) == '-' || digit(text.charAt(reader.at));
                reader.value(1, "a value");
                if (number && reader.at < text.length() && " \t\r\n".indexOf(text.charAt(reader.at)) < 0) {
                    throw reader.unexpected("the end of the file");
                }
            }
            return null;
        } catch (Problem problem) {
            return problem.getMessage();
        }
    }

    private void value(int depth, String expected) {
        space();
        char c = here(expected);
        if (c == '{' || c == '[') {
            if (depth > DEEPEST) {
                throw unexpected("at most " + DEEPEST + " levels of nesting");
            }
            at++;
            if (c == '{') {
                object(depth);
            } else {
                array(depth);
            }
        } else if (c == '"') {
            string();
        } else if (c == '-' || digit(c)) {
            number();
        } else if (c == 't') {
            word("true", expected);
        } else if (c == 'f') {
            word("false", expected);
        } else if (c == 'n') {
            word("null", expected);
        } else {
            throw unexpected(expected);
        }
    }

    private void object(int depth) {
        space();
        if (here("a name in double quotes or '}'") == '}') {
            at++;
            return;
        }
        while (true) {
            space();
            if (here("a name in double quotes") != '"') {
                throw unexpected("a name in double quotes");
            }
            string();
            space();
            if (here("':'") != ':') {
                throw unexpected("':'");
            }
            at++;
            value(depth + 1, "a value");
            if (!another('}')) {
                return;
            }
        }
    }

    private void array(int depth) {
        space();
        if (here("a value or ']'") == ']') {
            at++;
            return;
        }
        do {
            value(depth + 1, "a value");
        } while (another(']'));
    }

    private boolean another(char end) {
        String expected = "',' or '" + end + "'";
        space();
        char c = here(expected);
        if (c != ',' && c != end) {
            throw unexpected(expected);
        }
        at++;
        return c == ',';
    }

    private void string() {
        at++;
        while (true) {
            char c = here("'\"' to close the text");
            if (c == '"') {
                at++;
                return;
            }
            if (c < ' ') {
                throw unexpected("text on one line, with \\n for a line break and \\t for a tab");
            }
            at++;
            if (c == '\\') {
                char escaped = here("the rest of the escape");
                if (escaped == 'u') {
                    for (int i = 0; i < 4; i++) {
                        at++;
                        if (Character.digit(here("four hexadecimal digits after \\u"), 16) < 0 || text.charAt(at) > 'f') {
                            throw unexpected("four hexadecimal digits after \\u");
                        }
                    }
                } else if ("\"\\/bfnrt".indexOf(escaped) < 0) {
                    throw unexpected("one of \" \\ / b f n r t u after a backslash");
                }
                at++;
            }
        }
    }

    private void number() {
        if (text.charAt(at) == '-') {
            at++;
        }
        if (here("a digit") == '0') {
            at++;
            if (at < text.length() && digit(text.charAt(at))) {
                throw unexpected("a number without a leading zero");
            }
        } else {
            digits();
        }
        if (next('.')) {
            digits();
        }
        if (next('e') || next('E')) {
            if (!next('+')) {
                next('-');
            }
            digits();
        }
    }

    private void digits() {
        if (!digit(here("a digit"))) {
            throw unexpected("a digit");
        }
        while (at < text.length() && digit(text.charAt(at))) {
            at++;
        }
    }

    private void word(String word, String expected) {
        char after = at + word.length() < text.length() ? text.charAt(at + word.length()) : ' ';
        if (!text.startsWith(word, at) || after >= '0' && Character.isJavaIdentifierPart(after)) {
            throw unexpected(expected);
        }
        at += word.length();
    }

    private boolean next(char c) {
        boolean found = at < text.length() && text.charAt(at) == c;
        if (found) {
            at++;
        }
        return found;
    }

    private static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }

    private void space() {
        while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) {
            at++;
        }
    }

    private char here(String expected) {
        if (at >= text.length()) {
            throw new Problem("Unexpected end of the file" + place() + ": expected " + expected);
        }
        return text.charAt(at);
    }

    private Problem unexpected(String expected) {
        char c = text.charAt(at);
        String found;
        if (c == '\n' || c == '\r') {
            found = "line break";
        } else if (c < ' ' || c == BOM || Character.isSurrogate(c)) {
            String hex = Integer.toHexString(c);
            found = "character U+" + "0000".substring(hex.length()) + hex.toUpperCase(java.util.Locale.ROOT);
        } else {
            found = "'" + c + "'";
        }
        return new Problem("Unexpected " + found + place() + ": expected " + expected);
    }

    private String place() {
        int line = 1;
        int start = 0;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                start = i + 1;
            }
        }
        return " at line " + line + ", column " + (at - start + 1);
    }
}
