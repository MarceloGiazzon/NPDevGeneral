package com.finalexec.npdev.service.pluginipc;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.validation.Schema;

/**
 * B30: the XML parser an extension gets. An extension may parse bytes it was handed, and the JDK's parser, left as it
 * is, would also read the files and addresses a DOCTYPE in those bytes names (XXE) -- a file and network access the
 * admission gate cannot see, since it happens inside the JDK. This factory refuses every DOCTYPE, turns schema,
 * XInclude and external access off, and ignores attempts to turn them back on.
 *
 * <p>{@link #install()} makes {@code DocumentBuilderFactory.newInstance()} return it for the whole worker process. The
 * extension allowlist admits only that way of getting a factory.
 */
public final class PluginSafeDocumentBuilderFactory extends DocumentBuilderFactory {

    private static final String FACTORY_PROPERTY = "javax.xml.parsers.DocumentBuilderFactory";
    private static final String DISALLOW_DOCTYPE = "http://apache.org/xml/features/disallow-doctype-decl";

    /** Public and without arguments: the JDK creates it by name. */
    public PluginSafeDocumentBuilderFactory() {
    }

    /** Called by the worker process before it loads any extension class. */
    static void install() {
        System.setProperty(FACTORY_PROPERTY, PluginSafeDocumentBuilderFactory.class.getName());
        // The same for any other XML processor in this process.
        System.setProperty("javax.xml.accessExternalDTD", "");
        System.setProperty("javax.xml.accessExternalSchema", "");
        System.setProperty("javax.xml.accessExternalStylesheet", "");
    }

    @Override
    public DocumentBuilder newDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory parser = DocumentBuilderFactory.newDefaultInstance();
        parser.setNamespaceAware(isNamespaceAware());
        parser.setIgnoringComments(isIgnoringComments());
        parser.setIgnoringElementContentWhitespace(isIgnoringElementContentWhitespace());
        parser.setCoalescing(isCoalescing());
        parser.setExpandEntityReferences(isExpandEntityReferences());
        parser.setValidating(false);
        parser.setXIncludeAware(false);
        parser.setFeature(DISALLOW_DOCTYPE, true);
        parser.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return parser.newDocumentBuilder();
    }

    /** Accepted and without effect: attributes are how external access and schemas are switched on. */
    @Override
    public void setAttribute(String name, Object value) {
        // the protections are fixed
    }

    @Override
    public Object getAttribute(String name) {
        throw new IllegalArgumentException("No parser attribute is available to an extension: " + name);
    }

    /** Accepted and without effect: every protection is already on. */
    @Override
    public void setFeature(String name, boolean value) {
        // the protections are fixed
    }

    @Override
    public boolean getFeature(String name) {
        return DISALLOW_DOCTYPE.equals(name) || XMLConstants.FEATURE_SECURE_PROCESSING.equals(name);
    }

    /** Accepted and without effect: XInclude pulls other documents in. */
    @Override
    public void setXIncludeAware(boolean state) {
        // the protections are fixed
    }

    @Override
    public boolean isXIncludeAware() {
        return false;
    }

    @Override
    public void setSchema(Schema schema) {
        // no schema: loading one reads whatever it imports
    }

    @Override
    public Schema getSchema() {
        return null;
    }
}
