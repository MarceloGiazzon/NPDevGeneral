package com.fasterxml.jackson.databind.node;
public final class MissingNode extends com.fasterxml.jackson.databind.JsonNode {
    private static final MissingNode I = new MissingNode(); public static MissingNode getInstance() { return I; }
    @Override public boolean isMissingNode() { return true; }
}
