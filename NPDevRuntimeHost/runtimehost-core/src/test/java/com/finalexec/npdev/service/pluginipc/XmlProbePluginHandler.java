package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Real-process stand-in for a plugin that parses the XML it is given, and tries to have the parser read the file that XML
 * names. Public and top-level for the same reason as {@link AuditLogEchoPluginHandler}: the worker creates it by name.
 */
public final class XmlProbePluginHandler implements CapabilityAdapter {

    public XmlProbePluginHandler(PluginIpcCallbackClient callbackClient) {
    }

    @Override
    public String adapterId() {
        return "auditlog-inproc";
    }

    @Override
    public String capability() {
        return "auditLog";
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        Map<String, Object> answer = new LinkedHashMap<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            answer.put("factory", factory.getClass().getName());
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "all");
            String xml = String.valueOf(((Map<?, ?>) call.args().get(0)).get("xml"));
            answer.put("text", factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))
                    .getDocumentElement().getTextContent());
        } catch (Exception refused) {
            answer.put("refused", String.valueOf(refused.getMessage()));
        }
        return CapabilityResult.success(answer);
    }
}
