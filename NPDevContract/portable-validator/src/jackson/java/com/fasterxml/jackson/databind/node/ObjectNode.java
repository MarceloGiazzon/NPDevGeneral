package com.fasterxml.jackson.databind.node;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
public final class ObjectNode extends JsonNode {
    private final Map<String, JsonNode> m = new LinkedHashMap<>(); public ObjectNode(JsonNodeFactory f) { }
    private static JsonNode nn(JsonNode n) { return n == null ? NullNode.instance : n; }
    @Override public boolean isObject() { return true; } @Override public int size() { return m.size(); } @Override public JsonNode get(String k) { return m.get(k); }
    @Override public Iterator<JsonNode> elements() { return m.values().iterator(); } @Override public Iterator<String> fieldNames() { return m.keySet().iterator(); }
    @Override public Iterator<Map.Entry<String, JsonNode>> fields() { return m.entrySet().iterator(); } @Override public Set<Map.Entry<String, JsonNode>> properties() { return m.entrySet(); }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T set(String k, JsonNode n) { m.put(k, nn(n)); return (T) this; }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T setAll(ObjectNode o) { m.putAll(o.m); return (T) this; }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T setAll(Map<String, ? extends JsonNode> o) { m.putAll(o); return (T) this; }
    public JsonNode replace(String k, JsonNode n) { return m.put(k, nn(n)); } public JsonNode remove(String k) { return m.remove(k); }
    @SuppressWarnings("unchecked") public <T extends JsonNode> T without(String k) { m.remove(k); return (T) this; }
    public ObjectNode remove(Collection<String> ks) { ks.forEach(m::remove); return this; }
    public ObjectNode removeAll() { m.clear(); return this; } public ObjectNode retain(Collection<String> ks) { m.keySet().retainAll(ks); return this; }
    public ObjectNode put(String k, String v) { m.put(k, v == null ? NullNode.instance : new TextNode(v)); return this; }
    public ObjectNode put(String k, boolean v) { m.put(k, BooleanNode.valueOf(v)); return this; } public ObjectNode put(String k, Boolean v) { m.put(k, v == null ? NullNode.instance : BooleanNode.valueOf(v)); return this; }
    public ObjectNode put(String k, int v) { m.put(k, new NumericNode(v)); return this; } public ObjectNode put(String k, long v) { m.put(k, new NumericNode(v)); return this; } public ObjectNode put(String k, double v) { m.put(k, new NumericNode(v)); return this; }
    private ObjectNode num(String k, Number v) { m.put(k, v == null ? NullNode.instance : new NumericNode(v)); return this; }
    public ObjectNode put(String k, Integer v) { return num(k, v); } public ObjectNode put(String k, Long v) { return num(k, v); } public ObjectNode put(String k, Double v) { return num(k, v); } public ObjectNode put(String k, java.math.BigDecimal v) { return num(k, v); }
    public ObjectNode putNull(String k) { m.put(k, NullNode.instance); return this; }
    public ObjectNode putObject(String k) { ObjectNode o = new ObjectNode(null); m.put(k, o); return o; } public ArrayNode putArray(String k) { ArrayNode a = new ArrayNode(null); m.put(k, a); return a; }
    public ArrayNode withArray(String k) { return m.get(k) instanceof ArrayNode a ? a : putArray(k); }
    @SuppressWarnings("unchecked") @Override public <T extends JsonNode> T deepCopy() { ObjectNode o = new ObjectNode(null); m.forEach((k, v) -> o.m.put(k, v.deepCopy())); return (T) o; }
    @Override public boolean equals(Object o) { return o instanceof ObjectNode n && n.m.equals(m); } @Override public int hashCode() { return m.hashCode(); }
}
