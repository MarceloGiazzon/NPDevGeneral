package com.fasterxml.jackson.databind.node;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
public final class ArrayNode extends JsonNode {
    private final List<JsonNode> l = new ArrayList<>(); public ArrayNode(JsonNodeFactory f) { }
    private static JsonNode nn(JsonNode n) { return n == null ? NullNode.instance : n; }
    @Override public boolean isArray() { return true; } @Override public int size() { return l.size(); }
    @Override public JsonNode get(int i) { return i >= 0 && i < l.size() ? l.get(i) : null; } @Override public Iterator<JsonNode> elements() { return l.iterator(); }
    public ArrayNode add(JsonNode n) { l.add(nn(n)); return this; } public ArrayNode add(String s) { return add(s == null ? NullNode.instance : new TextNode(s)); }
    public ArrayNode add(int v) { return add(new NumericNode(v)); } public ArrayNode add(long v) { return add(new NumericNode(v)); } public ArrayNode add(double v) { return add(new NumericNode(v)); } public ArrayNode add(boolean b) { return add(BooleanNode.valueOf(b)); }
    public ObjectNode addObject() { ObjectNode o = new ObjectNode(null); l.add(o); return o; } public ArrayNode addArray() { ArrayNode a = new ArrayNode(null); l.add(a); return a; }
    public ArrayNode addAll(ArrayNode o) { l.addAll(o.l); return this; } public ArrayNode addAll(Collection<? extends JsonNode> o) { l.addAll(o); return this; }
    public JsonNode set(int i, JsonNode n) { return l.set(i, nn(n)); } public JsonNode remove(int i) { return l.remove(i); } public ArrayNode removeAll() { l.clear(); return this; }
    public ArrayNode insert(int i, JsonNode n) { l.add(i, nn(n)); return this; }
    @SuppressWarnings("unchecked") @Override public <T extends JsonNode> T deepCopy() { ArrayNode a = new ArrayNode(null); for (JsonNode n : l) a.l.add(n.deepCopy()); return (T) a; }
    @Override public boolean equals(Object o) { return o instanceof ArrayNode a && a.l.equals(l); } @Override public int hashCode() { return l.hashCode(); }
}
