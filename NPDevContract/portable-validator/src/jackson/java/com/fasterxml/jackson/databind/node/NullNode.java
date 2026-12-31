package com.fasterxml.jackson.databind.node;
public final class NullNode extends com.fasterxml.jackson.databind.JsonNode {
    public static final NullNode instance = new NullNode(); public static NullNode getInstance() { return instance; }
    @Override public boolean isNull() { return true; } @Override public String asText() { return "null"; }
}
