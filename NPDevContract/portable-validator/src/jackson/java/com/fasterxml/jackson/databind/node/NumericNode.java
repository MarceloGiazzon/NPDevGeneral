package com.fasterxml.jackson.databind.node;
import java.math.*;
public final class NumericNode extends com.fasterxml.jackson.databind.JsonNode {
    private final Number v; public NumericNode(Number v) { this.v = v; }
    private boolean fp() { return v instanceof Double || v instanceof Float || v instanceof BigDecimal; }
    @Override public boolean isNumber() { return true; } @Override public boolean isIntegralNumber() { return !fp(); } @Override public boolean isFloatingPointNumber() { return fp(); }
    @Override public boolean isInt() { return v instanceof Integer; } @Override public boolean isLong() { return v instanceof Long; }
    @Override public boolean canConvertToInt() { return v.doubleValue() >= Integer.MIN_VALUE && v.doubleValue() <= Integer.MAX_VALUE; }
    @Override public boolean canConvertToLong() { return v.doubleValue() >= Long.MIN_VALUE && v.doubleValue() <= Long.MAX_VALUE; }
    @Override public String asText() { return v.toString(); } @Override public Number numberValue() { return v; }
    @Override public int intValue() { return v.intValue(); } @Override public int asInt(int d) { return v.intValue(); }
    @Override public long longValue() { return v.longValue(); } @Override public long asLong(long d) { return v.longValue(); }
    @Override public double doubleValue() { return v.doubleValue(); } @Override public double asDouble(double d) { return v.doubleValue(); }
    @Override public boolean asBoolean(boolean d) { return v.intValue() != 0; }
    @Override public BigDecimal decimalValue() { return v instanceof BigDecimal b ? b : new BigDecimal(v.toString()); }
    @Override public boolean equals(Object o) { return o instanceof NumericNode n && n.v.equals(v); } @Override public int hashCode() { return v.hashCode(); }
}
