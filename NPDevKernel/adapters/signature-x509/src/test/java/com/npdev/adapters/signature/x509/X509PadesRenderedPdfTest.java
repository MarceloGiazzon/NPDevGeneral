package com.npdev.adapters.signature.x509;

import com.npdev.adapters.documentrender.inproc.DocumentRenderInProcAdapter;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-384 slice 5, end to end: the PDF the real renderer ({@code document-render-inproc}, openhtmltopdf on PDFBox) writes is signed
 * AS IT COMES OUT of {@code documentRender}, and what comes back is read again by PDFBox. Both adapters share ONE PDFBox on this
 * classpath: the 2.0.37 that Gradle resolves over the 2.0.24 the renderer asks for -- the version a generated app runs.
 */
class X509PadesRenderedPdfTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void thePdfTheRendererWritesIsSignedAsItIsAndStillReadsAsTheSameDocument() throws Exception {
        assertEquals("2.0.37", org.apache.pdfbox.util.Version.getVersion(), "the PDFBox every adapter of an app shares");

        CapabilityResult rendered = new DocumentRenderInProcAdapter().invoke(new CapabilityCall(
                "documentRender", "DocumentRenderCapability", "document-render-inproc", "render",
                new ArrayList<Object>(List.of("<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE html>"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>Receita</title></head>"
                        + "<body><h1>Receita 42</h1><p>Tomar duas vezes ao dia</p></body></html>"))), Map.of());
        assertTrue(rendered.ok(), () -> String.valueOf(rendered));
        Object document = rendered.value();
        byte[] original = Base64.getDecoder().decode((String) ((Map<?, ?>) document).get("contentBase64"));

        TestPki.Ca root = TestPki.root("Render Test Root", NOW.minus(3650, ChronoUnit.DAYS), NOW.plus(3650, ChronoUnit.DAYS));
        TestPki.Leaf clinic = TestPki.signer(root, "Clinica Alfa", NOW.minus(365, ChronoUnit.DAYS), NOW.plus(365, ChronoUnit.DAYS));
        X509SignatureCapabilityAdapter adapter = adapter(clinic, root);

        SignedDocument signed = adapter.sign(new SignatureRequest(document, "Clinica Alfa", "dr.souza", "t1"));
        assertEquals("PAdES-B-B/RSA-SHA256", signed.algorithm());
        byte[] pdf = Base64.getDecoder().decode((String) signed.artifact().get("contentBase64"));

        SignatureVerdict verdict = adapter.verify(signed.artifact(), signed, "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("ADVANCED", verdict.level());
        assertEquals("Clinica Alfa", verdict.signer());

        try (PDDocument before = PDDocument.load(original); PDDocument after = PDDocument.load(pdf)) {
            assertEquals(before.getNumberOfPages(), after.getNumberOfPages());
            String text = new PDFTextStripper().getText(after);
            assertTrue(text.contains("Receita 42") && text.contains("Tomar duas vezes ao dia"), text);
            assertEquals(new PDFTextStripper().getText(before), text, "signing changed nothing a reader sees");
            assertEquals(1, after.getSignatureDictionaries().size());
            assertNotNull(after.getSignatureDictionaries().get(0).getContents());
        }
    }

    private X509SignatureCapabilityAdapter adapter(TestPki.Leaf leaf, TestPki.Ca root) throws IOException {
        Path home = Files.createDirectories(dir.resolve("home"));
        TestPki.writePfx(home.resolve("certificate.pfx"), "pw", leaf);
        Files.writeString(home.resolve("certificate.pass"), "pw");
        Path trust = Files.createDirectories(home.resolve("trust"));
        TestPki.writePem(trust.resolve("root.crt"), root.cert());
        return new X509SignatureCapabilityAdapter(new X509Settings(home.resolve("certificate.pfx"), home.resolve("certificate.pass"),
                null, trust, RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF)), CLOCK);
    }
}
