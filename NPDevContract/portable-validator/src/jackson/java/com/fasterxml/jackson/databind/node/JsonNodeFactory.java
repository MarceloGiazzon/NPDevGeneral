package com.fasterxml.jackson.databind.node;
public final class JsonNodeFactory {
    public static final JsonNodeFactory instance = new JsonNodeFactory();
    public ObjectNode objectNode() { return new ObjectNode(this); } public ArrayNode arrayNode() { return new ArrayNode(this); }
    public TextNode textNode(String t) { return new TextNode(t); } public BooleanNode booleanNode(boolean b) { return BooleanNode.valueOf(b); }
    public NullNode nullNode() { return NullNode.instance; } public NumericNode numberNode(int v) { return new NumericNode(v); }
    public NumericNode numberNode(long v) { return new NumericNode(v); } public NumericNode numberNode(double v) { return new NumericNode(v); }
}
