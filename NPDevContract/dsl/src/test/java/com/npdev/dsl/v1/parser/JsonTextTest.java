package com.npdev.dsl.v1.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

class JsonTextTest {
    private static String problem(String text) {
        return assertThrows(JsonText.Invalid.class, () -> JsonText.read(text)).getMessage();
    }

    @Test
    void saysWhereAndWhatBelongsThere() {
        assertEquals("Unexpected '\"' at line 2, column 8: expected ',' or '}'", problem("{\"a\": 1,\n \"b\": 2\"c\": 3}"));
        assertEquals("Unexpected '}' at line 1, column 9: expected a name in double quotes", problem("{\"a\": 1,}"));
        assertEquals("Unexpected ']' at line 1, column 4: expected a value", problem("[1,]"));
        assertEquals("Unexpected end of the file at line 1, column 7: expected ',' or '}'", problem("{\"a\":1"));
        assertEquals("Unexpected 'n' at line 1, column 2: expected a name in double quotes", problem("{name: 1}"));
        assertEquals("Unexpected line break at line 1, column 8: expected text on one line, with \\n for a line break and \\t for a tab",
                problem("{\"a\":\"b\n\"}"));
    }

    @Test
    void aFileThatIsNotTextIsNamedAsThat() {
        IOException refused = assertThrows(JsonText.Invalid.class, () -> JsonText.read(new byte[] {'{', '"', (byte) 0xE9, '"', '}'}));
        assertEquals("Unexpected bytes: the file is not UTF-8 text; save it as UTF-8", refused.getMessage());
    }

    /** The error reader has its own grammar; it must refuse exactly what Jackson refuses. */
    @Test
    void agreesWithJacksonAboutWhatIsJson() throws IOException {
        String[] parts = {"{", "}", "[", "]", ",", ":", "\"a\"", "\"", "\\", "\\n", "\\" + "u0041", "\\x", "1", "0", "01", "-", "-1", ".5", "1.5",
                "1.", "1e5", "1e", "+", "true", "truex", "false", "null", "nul", " ", "\n", "\t", "\1", "\u00e9", "\uFEFF", "/", "#", "'a'", "NaN"};
        String[] starts = {"", "{\"k\":", "[1,", "{\"k\":[", "\""};
        String[] ends = {"", "}", "]", "]}", "\""};
        ObjectMapper jackson = new ObjectMapper();
        Random random = new Random(1);
        for (int i = 0; i < 60_000; i++) {
            StringBuilder mixture = new StringBuilder(starts[random.nextInt(starts.length)]);
            for (int more = random.nextInt(6); more > 0; more--) {
                mixture.append(parts[random.nextInt(parts.length)]);
            }
            String text = mixture.append(ends[random.nextInt(ends.length)]).toString();
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            boolean accepted;
            try {
                jackson.readTree(bytes);
                accepted = true;
            } catch (IOException refused) {
                accepted = false;
            }
            String found = JsonText.problem(JsonText.decode(bytes));
            assertEquals(accepted, found == null, text + " -> " + found);
        }
    }
}
