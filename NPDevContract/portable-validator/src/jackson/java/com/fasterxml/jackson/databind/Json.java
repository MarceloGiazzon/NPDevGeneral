package com.fasterxml.jackson.databind;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.*;
import com.npdev.dsl.v1.parser.JsonText;
import java.math.*;
import java.util.*;
/** Small strict JSON reader/writer standing in for Jackson's tree API. */
public final class Json {
    private final String s; private int i;
    private Json(String s) { this.s = s; }
    public static JsonNode read(String s) throws JsonProcessingException {
        String problem = JsonText.problem(s); if (problem != null) throw new JsonProcessingException(problem);
        Json p = new Json(s); p.ws(); if (p.i >= s.length()) return MissingNode.getInstance();
        JsonNode n = p.value(); return n;
    }
    private JsonProcessingException err(String m) { return new JsonProcessingException(m + " at offset " + i); }
    private void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
    private JsonNode value() throws JsonProcessingException {
        ws(); if (i >= s.length()) throw err("Unexpected end-of-input");
        char c = s.charAt(i);
        if (c == '{') {
            i++; ObjectNode o = JsonNodeFactory.instance.objectNode(); ws();
            if (peek('}')) { i++; return o; }
            while (true) { ws(); if (!peek('"')) throw err("Expected a field name"); String k = str(); ws(); need(':'); o.set(k, value()); ws(); if (peek(',')) { i++; continue; } need('}'); return o; }
        }
        if (c == '[') {
            i++; ArrayNode a = JsonNodeFactory.instance.arrayNode(); ws();
            if (peek(']')) { i++; return a; }
            while (true) { a.add(value()); ws(); if (peek(',')) { i++; continue; } need(']'); return a; }
        }
        if (c == '"') return TextNode.valueOf(str());
        if (s.startsWith("true", i)) { i += 4; return BooleanNode.TRUE; }
        if (s.startsWith("false", i)) { i += 5; return BooleanNode.FALSE; }
        if (s.startsWith("null", i)) { i += 4; return NullNode.instance; }
        int b = i; boolean fp = false;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) { if (".eE".indexOf(s.charAt(i)) >= 0) fp = true; i++; }
        if (b == i) throw err("Unexpected character '" + c + "'");
        String t = s.substring(b, i);
        if (fp) return new NumericNode(Double.valueOf(t));
        BigInteger v = new BigInteger(t);
        if (v.bitLength() < 32) return new NumericNode(v.intValue());
        return new NumericNode(v.bitLength() < 64 ? (Number) v.longValue() : v);
    }
    private boolean peek(char c) { return i < s.length() && s.charAt(i) == c; }
    private void need(char c) throws JsonProcessingException { if (!peek(c)) throw err("Expected '" + c + "'"); i++; }
    private String str() throws JsonProcessingException {
        StringBuilder b = new StringBuilder(); i++;
        while (true) {
            if (i >= s.length()) throw err("Unexpected end-of-input in a string");
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            char e = s.charAt(i++);
            switch (e) { case 'n': b.append('\n'); break; case 't': b.append('\t'); break; case 'r': b.append('\r'); break;
                case 'b': b.append('\b'); break; case 'f': b.append('\f'); break;
                case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break; default: b.append(e); }
        }
    }
    public static JsonNode tree(Object v) {
        if (v == null) return NullNode.instance;
        if (v instanceof JsonNode n) return n;
        if (v instanceof String t) return TextNode.valueOf(t);
        if (v instanceof Boolean b) return b ? BooleanNode.TRUE : BooleanNode.FALSE;
        if (v instanceof Number n) return new NumericNode(n);
        if (v instanceof Map<?, ?> m) { ObjectNode o = JsonNodeFactory.instance.objectNode(); m.forEach((k, x) -> o.set(String.valueOf(k), tree(x))); return o; }
        if (v instanceof Iterable<?> l) { ArrayNode a = JsonNodeFactory.instance.arrayNode(); for (Object x : l) a.add(tree(x)); return a; }
        return TextNode.valueOf(v.toString());
    }
    public static Object plain(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return null;
        if (n.isObject()) { Map<String, Object> m = new LinkedHashMap<>(); for (var e : n.properties()) m.put(e.getKey(), plain(e.getValue())); return m; }
        if (n.isArray()) { List<Object> l = new ArrayList<>(); for (JsonNode x : n) l.add(plain(x)); return l; }
        if (n.isTextual()) return n.asText(); if (n.isBoolean()) return n.booleanValue(); return n.numberValue();
    }
    public static String write(JsonNode n, boolean pretty) { StringBuilder b = new StringBuilder(); w(n, b, pretty, 0); return b.toString(); }
    private static void nl(StringBuilder b, boolean p, int d) { if (p) { b.append('\n'); for (int k = 0; k < d; k++) b.append("  "); } }
    private static void w(JsonNode n, StringBuilder b, boolean p, int d) {
        if (n.isObject()) { b.append('{'); boolean f = true; for (var e : n.properties()) { if (!f) b.append(','); f = false; nl(b, p, d + 1); q(e.getKey(), b); b.append(p ? " : " : ":"); w(e.getValue(), b, p, d + 1); } if (!f) nl(b, p, d); b.append('}'); }
        else if (n.isArray()) { b.append('['); boolean f = true; for (JsonNode x : n) { if (!f) b.append(','); f = false; w(x, b, p, d); } b.append(']'); }
        else if (n.isTextual()) q(n.asText(), b); else if (n.isNull() || n.isMissingNode()) b.append("null"); else b.append(n.asText());
    }
    private static void q(String t, StringBuilder b) {
        b.append('"');
        for (int k = 0; k < t.length(); k++) { char c = t.charAt(k);
            switch (c) { case '"': b.append("\\\""); break; case '\\': b.append("\\\\"); break; case '\n': b.append("\\n"); break; case '\r': b.append("\\r"); break; case '\t': b.append("\\t"); break;
                default: if (c < 32) { String h = Integer.toHexString(c); b.append("\\u").append("0000", 0, 4 - h.length()).append(h); } else b.append(c); } }
        b.append('"');
    }
}
