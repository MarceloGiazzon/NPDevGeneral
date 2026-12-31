package com.fasterxml.jackson.databind.node;
public final class BooleanNode extends com.fasterxml.jackson.databind.JsonNode {
    public static final BooleanNode TRUE = new BooleanNode(true), FALSE = new BooleanNode(false); private final boolean v; private BooleanNode(boolean v) { this.v = v; }
    public static BooleanNode valueOf(boolean b) { return b ? TRUE : FALSE; }
    @Override public boolean isBoolean() { return true; } @Override public boolean booleanValue() { return v; } @Override public boolean asBoolean(boolean d) { return v; }
    @Override public String asText() { return v ? "true" : "false"; } @Override public int asInt(int d) { return v ? 1 : 0; }
}
