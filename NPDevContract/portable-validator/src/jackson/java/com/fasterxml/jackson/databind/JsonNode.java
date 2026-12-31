package com.fasterxml.jackson.databind;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.util.*;
public abstract class JsonNode implements Iterable<JsonNode> {
    public JsonNodeType getNodeType() {
        return isObject() ? JsonNodeType.OBJECT : isArray() ? JsonNodeType.ARRAY : isTextual() ? JsonNodeType.STRING : isNumber() ? JsonNodeType.NUMBER
                : isBoolean() ? JsonNodeType.BOOLEAN : isNull() ? JsonNodeType.NULL : JsonNodeType.MISSING;
    }
    public boolean isObject() { return false; }
    public boolean isArray() { return false; }
    public boolean isTextual() { return false; }
    public boolean isNumber() { return false; }
    public boolean isBoolean() { return false; }
    public boolean isNull() { return false; }
    public boolean isMissingNode() { return false; }
    public boolean isContainerNode() { return isObject() || isArray(); }
    public boolean isValueNode() { return !isContainerNode() && !isMissingNode(); }
    public boolean isIntegralNumber() { return false; }
    public boolean isInt() { return false; }
    public boolean isLong() { return false; }
    public boolean isFloatingPointNumber() { return false; }
    public boolean canConvertToInt() { return false; }
    public boolean canConvertToLong() { return false; }
    public int size() { return 0; }
    public boolean isEmpty() { return size() == 0; }
    public JsonNode get(String n) { return null; }
    public JsonNode get(int i) { return null; }
    public JsonNode path(String n) { JsonNode v = get(n); return v == null ? MissingNode.getInstance() : v; }
    public JsonNode path(int i) { JsonNode v = get(i); return v == null ? MissingNode.getInstance() : v; }
    public boolean has(String n) { return get(n) != null; }
    public boolean has(int i) { return get(i) != null; }
    public boolean hasNonNull(String n) { JsonNode v = get(n); return v != null && !v.isNull(); }
    public JsonNode findValue(String n) {
        JsonNode own = get(n); if (own != null) return own;
        for (JsonNode c : this) { JsonNode f = c.findValue(n); if (f != null) return f; }
        return null;
    }
    public JsonNode at(String ptr) {
        JsonNode c = this; if (ptr.isEmpty()) return c;
        for (String s : ptr.substring(1).split("/", -1)) {
            s = s.replace("~1", "/").replace("~0", "~");
            if (c.isArray()) { try { c = c.path(Integer.parseInt(s)); } catch (NumberFormatException e) { return MissingNode.getInstance(); } }
            else c = c.path(s);
        }
        return c;
    }
    public String asText() { return ""; }
    public String asText(String d) { return isMissingNode() || isNull() ? d : asText(); }
    public String textValue() { return null; }
    public boolean asBoolean() { return asBoolean(false); }
    public boolean asBoolean(boolean d) { return d; }
    public boolean booleanValue() { return false; }
    public int asInt() { return asInt(0); }
    public int asInt(int d) { return d; }
    public int intValue() { return 0; }
    public long asLong() { return asLong(0L); }
    public long asLong(long d) { return d; }
    public long longValue() { return 0L; }
    public double asDouble() { return asDouble(0d); }
    public double asDouble(double d) { return d; }
    public double doubleValue() { return 0d; }
    public BigDecimal decimalValue() { return BigDecimal.ZERO; }
    public Number numberValue() { return null; }
    public Iterator<JsonNode> elements() { return Collections.emptyIterator(); }
    public Iterator<String> fieldNames() { return Collections.emptyIterator(); }
    public Iterator<Map.Entry<String, JsonNode>> fields() { return Collections.emptyIterator(); }
    public Set<Map.Entry<String, JsonNode>> properties() { return Collections.emptySet(); }
    @Override public Iterator<JsonNode> iterator() { return elements(); }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T deepCopy() { return (T) this; }
    @Override public String toString() { return Json.write(this, false); }
    public String toPrettyString() { return Json.write(this, true); }
}
