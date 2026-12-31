package com.fasterxml.jackson.databind.node;
public final class TextNode extends com.fasterxml.jackson.databind.JsonNode {
    private final String v; public TextNode(String v) { this.v = v; } public static TextNode valueOf(String v) { return new TextNode(v); }
    @Override public boolean isTextual() { return true; } @Override public String asText() { return v; } @Override public String textValue() { return v; }
    @Override public boolean asBoolean(boolean d) { String t = v.trim(); return t.equals("true") || (!t.equals("false") && d); }
    @Override public int asInt(int d) { try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return d; } }
    @Override public long asLong(long d) { try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { return d; } }
    @Override public double asDouble(double d) { try { return Double.parseDouble(v.trim()); } catch (NumberFormatException e) { return d; } }
    @Override public boolean equals(Object o) { return o instanceof TextNode t && t.v.equals(v); } @Override public int hashCode() { return v.hashCode(); }
}
