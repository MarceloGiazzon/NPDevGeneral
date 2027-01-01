package com.npdev.validator.portable;

import org.teavm.jso.JSExport;

/**
 * The entry class of the one-file build (-Pcombined): the validator's exports and the change exports, so both share one copy of
 * the converted Java. Every method only passes the call on.
 */
public final class PortableCombined {
    private PortableCombined() {
    }

    public static void main(String[] args) {
        // The converter needs a main class; everything happens through the exports below.
    }

    // The validator's calls (js/host.js of portable-validator).

    @JSExport
    public static void clear() {
        PortableValidator.clear();
    }

    @JSExport
    public static void putText(String path, String text, String realPath) {
        PortableValidator.putText(path, text, realPath);
    }

    @JSExport
    public static void putBytes(String path, String base64, String realPath) {
        PortableValidator.putBytes(path, base64, realPath);
    }

    @JSExport
    public static void putDirectory(String path, String childNames, String realPath) {
        PortableValidator.putDirectory(path, childNames, realPath);
    }

    @JSExport
    public static void putMissing(String path) {
        PortableValidator.putMissing(path);
    }

    @JSExport
    public static void setProperty(String name, String value) {
        System.setProperty(name, value);
    }

    @JSExport
    public static String run(String modelPath) {
        return PortableValidator.run(modelPath);
    }

    @JSExport
    public static String graph(String modelPath) {
        return PortableValidator.graph(modelPath);
    }

    @JSExport
    public static String lock(String modelPath) {
        return PortableValidator.lock(modelPath);
    }

    @JSExport
    public static String compose(String modelPath) {
        return PortableValidator.compose(modelPath);
    }

    // The change calls (js/host.js here).

    @JSExport
    public static void clearSides() {
        PortableChange.clearSides();
    }

    @JSExport
    public static void usePackCache(String folder) {
        PortableChange.usePackCache(folder);
    }

    @JSExport
    public static void putSideText(String path, String text) {
        PortableChange.putSideText(path, text);
    }

    @JSExport
    public static void putSideDirectory(String path, String childNames) {
        PortableChange.putSideDirectory(path, childNames);
    }

    @JSExport
    public static void putSideMissing(String path) {
        PortableChange.putSideMissing(path);
    }

    @JSExport
    public static String migrationDiff(String baseline, String current) {
        return PortableChange.migrationDiff(baseline, current);
    }

    @JSExport
    public static String authorDiffGate(String previous, String submitted, String manifest) {
        return PortableChange.authorDiffGate(previous, submitted, manifest);
    }

    @JSExport
    public static String xref(String model) {
        return PortableChange.xref(model);
    }

    @JSExport
    public static String packDiff(String oldPack, String newPack) {
        return PortableChange.packDiff(oldPack, newPack);
    }

    @JSExport
    public static String conceptNames(String model) {
        return PortableChange.conceptNames(model);
    }
}
