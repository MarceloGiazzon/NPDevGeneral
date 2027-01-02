package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30: an extension may parse XML only because the parser it gets reads nothing but the bytes handed to it. The first test
 * is the reason (the JDK's parser reads the file a document names), the others are the block.
 */
class PluginSafeDocumentBuilderFactoryTest {

    private static final String PROPERTY = "javax.xml.parsers.DocumentBuilderFactory";

    @TempDir
    Path tempRoot;

    @Test
    void theJdkParserReadsTheFileADocumentNames() throws Exception {
        String text = parse(DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder(), documentNamingASecret());

        assertEquals("TOPSECRET", text, "if this stops being true the factory below is no longer needed");
    }

    @Test
    void theInstalledFactoryRefusesItWhateverTheCallerSets() throws Exception {
        String before = System.getProperty(PROPERTY);
        try {
            PluginSafeDocumentBuilderFactory.install();
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            assertInstanceOf(PluginSafeDocumentBuilderFactory.class, factory);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "all");
            factory.setXIncludeAware(true);
            factory.setValidating(true);
            String secret = documentNamingASecret();

            SAXException refused = assertThrows(SAXException.class, () -> parse(factory.newDocumentBuilder(), secret));

            assertTrue(refused.getMessage().contains("DOCTYPE"), refused.getMessage());
            assertThrows(SAXException.class, () -> parse(factory.newDocumentBuilder(),
                    "<!DOCTYPE r SYSTEM \"http://127.0.0.1:1/x.dtd\"><r/>"));
            factory.setNamespaceAware(true);
            assertEquals("ok", parse(factory.newDocumentBuilder(), "<n:r xmlns:n=\"urn:x\">ok</n:r>"));
        } finally {
            restore(before);
        }
    }

    @Test
    void theWorkerProcessGivesAnExtensionThatParser() throws Exception {
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(XmlProbePluginHandler.class.getName(),
                System.getProperty("java.class.path"), PluginProcessResourceLimits.NONE)) {
            CapabilityCall call = new CapabilityCall("auditLog", "AuditLogCapability", "auditlog-inproc", "append",
                    List.of(Map.of("xml", documentNamingASecret())));

            CapabilityResult result = child.invoke(
                    PluginIpcDeadlineTest.hostSession(new PluginIpcDeadlineTest.InMemoryAuditLogStore()),
                    PluginIpcDeadlineTest.contribution(), call, Map.of(), null, Duration.ofSeconds(60));

            assertTrue(result.ok(), String.valueOf(result));
            Map<?, ?> answer = (Map<?, ?>) result.value();
            assertEquals(PluginSafeDocumentBuilderFactory.class.getName(), answer.get("factory"));
            assertFalse(String.valueOf(answer).contains("TOPSECRET"), String.valueOf(answer));
            assertTrue(String.valueOf(answer.get("refused")).contains("DOCTYPE"), String.valueOf(answer));
        }
    }

    private String documentNamingASecret() throws IOException {
        Path secret = Files.writeString(tempRoot.resolve("secret.txt"), "TOPSECRET");
        return "<!DOCTYPE r [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]><r>&x;</r>";
    }

    private static String parse(DocumentBuilder builder, String xml) throws SAXException, IOException {
        return builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))
                .getDocumentElement().getTextContent();
    }

    private static void restore(String before) {
        if (before == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, before);
        }
        System.clearProperty("javax.xml.accessExternalDTD");
        System.clearProperty("javax.xml.accessExternalSchema");
        System.clearProperty("javax.xml.accessExternalStylesheet");
    }
}
